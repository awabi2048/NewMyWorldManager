package me.awabi2048.myworldmanager.service

import com.awabi2048.ccsystem.api.localization.generated.CommonKeys
import com.awabi2048.ccsystem.api.localization.generated.MyworldMessagesKeys

import com.awabi2048.ccsystem.CCSystem

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.*
import java.util.logging.Level
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.api.MyWorldManagerApi
import me.awabi2048.myworldmanager.api.event.MwmDailyMaintenanceCompletedEvent
import me.awabi2048.myworldmanager.api.event.MwmWorldCreatedEvent
import me.awabi2048.myworldmanager.api.event.MwmWorldDeletedEvent
import me.awabi2048.myworldmanager.api.event.MwmWorldWarpedEvent
import me.awabi2048.myworldmanager.api.event.MwmWarpReason
import me.awabi2048.myworldmanager.api.service.ManagedWorldCreationRequest
import me.awabi2048.myworldmanager.api.service.WorldPointBillingMode
import me.awabi2048.myworldmanager.api.service.ApiWorldSnapshot
import me.awabi2048.myworldmanager.api.service.WorldOperation
import me.awabi2048.myworldmanager.api.service.WorldOperationLease
import me.awabi2048.myworldmanager.api.service.WorldLoadBlocks
import me.awabi2048.myworldmanager.model.WorldData
import me.awabi2048.myworldmanager.model.ManagedDimension
import me.awabi2048.myworldmanager.migration.WorldDirectoryResolver
import me.awabi2048.myworldmanager.migration.WorldDirectoryState
import me.awabi2048.myworldmanager.repository.PlayerStatsRepository
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import me.awabi2048.myworldmanager.session.WorldCreationType
import me.awabi2048.myworldmanager.session.WorldSpawnCoordinates
import me.awabi2048.myworldmanager.util.WorldNameValidation
import me.awabi2048.myworldmanager.util.WorldRuntimePolicies
import me.awabi2048.myworldmanager.util.WorldCreationChecks
import me.awabi2048.myworldmanager.util.SeedSpawnSafety
import me.awabi2048.myworldmanager.util.WorldWarpId
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.WorldType
import org.bukkit.command.CommandSender
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

class WorldService(
        private val plugin: MyWorldManager,
        private val repository: WorldConfigRepository,
        private val playerStatsRepository: PlayerStatsRepository
) {
    /** UUIDを持たない外部ワールドでも、同じキーのロードを同時実行しないための短期ロックです。 */
    private val keyedWorldLoads = ConcurrentHashMap.newKeySet<NamespacedKey>()
    /** ロード待ちを含む、プレイヤーごとのワープ実行中状態です。 */
    private val warpRequestGate = WarpRequestGate()

    /**
     * 作成中（キュー待ち中を含む）のプレイヤー集合です。
     * 公開 API 経由で別スレッドから提出される場合もあるためスレッドセーフにし、
     * 判定は add の戻り値で原子的に行います。contains 後の add は行いません。
     */
    private val creatingWorlds = ConcurrentHashMap.newKeySet<String>()

    /**
     * 生成全体をサーバー全体で1件ずつ直列化するパイプラインです。
     * テンプレートの非同期コピーも許可の範囲に含め、ディスク競合も抑止します。
     */
    private val creationPipeline = WorldCreationPipeline(
        isMainThread = { Bukkit.isPrimaryThread() },
        canDispatch = { plugin.isEnabled },
        dispatchOnMain = { runnable -> Bukkit.getScheduler().runTask(plugin, runnable) },
    )
    private val expansionInitialSizeConfigKey = listOf("expansion", "initial_size").joinToString(".")

    private fun resolveSeed(seedInput: String?): Long? {
        val normalized = seedInput?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return normalized.toLongOrNull() ?: normalized.hashCode().toLong()
    }

    enum class ConversionMode {
        NORMAL,
        ADMIN
    }

    /**
     * ワールドの作成処理を行う
     *
     * @param player 作成者
     * @param worldName ワールド名（表示名）
     * @param seed シード値（nullならランダム）
     * @param environment 環境設定（NORMAL, NETHER, THE_END）
     * @param generator ジェネレーター設定（nullならデフォルト）
     * @param worldType ワールドタイプ（NORMAL, FLATなど）
     * @return 作成成功ならtrue
     */
    fun createWorld(
            player: Player,
            worldName: String,
            seed: String?,
            environment: org.bukkit.World.Environment,
            generator: String? = null,
            worldType: WorldType = WorldType.NORMAL,
             initialSpawn: WorldSpawnCoordinates? = null,
             cost: Int = 0,
             billingMode: WorldPointBillingMode = WorldPointBillingMode.STANDARD
    ): Boolean {
        // 同一プレイヤーの多重作成を抑止する。判定は add の戻り値で原子的に行う。
        val creationKey = player.uniqueId.toString()
        if (!creatingWorlds.add(creationKey)) {
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS))
            return false
        }
        // サーバー全体の直列化。同期版は即時実行のみであり、使用中は待ち行列に入れず false で返す。
        // キュー経由の実行が必要な呼出は generateWorld を使用する。
        val permit = creationPipeline.tryAcquire()
        if (permit == null) {
            creatingWorlds.remove(creationKey)
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS))
            return false
        }
        try {
            return executeSeedCreation(player, worldName, seed, environment, generator, worldType, initialSpawn, cost, billingMode)
        } finally {
            creatingWorlds.remove(creationKey)
            permit.release()
        }
    }

    /**
     * シード・ランダム生成の実体。上限・名前・フォルダー確認から Bukkit 生成・確定までを行う。
     * 直列化パイプラインの許可内で実行されること。キュー待ち後の再検証を兼ねるため、
     * 判定系はここに置き、呼出側では行わない。
     * 作成中フラグと許可の解放は呼出側が担い、ここでは行わない。
     */
    private fun executeSeedCreation(
            player: Player,
            worldName: String,
            seed: String?,
            environment: org.bukkit.World.Environment,
            generator: String? = null,
            worldType: WorldType = WorldType.NORMAL,
            initialSpawn: WorldSpawnCoordinates? = null,
            cost: Int = 0,
            billingMode: WorldPointBillingMode = WorldPointBillingMode.STANDARD
    ): Boolean {
        // 移行待ちのプレイヤーデータを持つ場合は、作成自体が直接操作にあたるため事前に拒否する
        try {
            plugin.playerStatsRepository.ensureWritableForOperation(player.uniqueId)
        } catch (failure: IllegalStateException) {
            if (me.awabi2048.myworldmanager.util.MigrationFeedback.isMigrationRequired(failure)) {
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_MIGRATION_OPERATION_REQUIRED))
                plugin.logger.warning("World creation rejected for ${player.uniqueId} due to pending player data migration: ${failure.message}")
                return false
            }
            throw failure
        }
        val chargedCost = billableCost(cost, billingMode)

        if (!WorldCreationChecks.checkLimits(plugin, player, player.uniqueId) ||
                !WorldCreationChecks.check(player, type = WorldCreationType.SEED.takeIf { seed != null } ?: WorldCreationType.RANDOM)) {
            return false
        }

        plugin.worldValidator.validateName(worldName).let { result ->
            if (result is WorldNameValidation.Failure) {
                player.sendMessage(plugin.languageManager.getComponent(player, result.messageKey, result.placeholders))
                return false
            }
        }
        if (repository.hasDisplayNameConflict(player.uniqueId, worldName)) {
            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_NAME_DUPLICATE))
            return false
        }

        val uuid = generateUniqueWorldUuid()
        val worldFolderName = "my_world.${uuid}"

        // Paper 26 ではカスタムワールド実体が world/dimensions/minecraft 配下に置かれるため、両方を確認する。
        if (Bukkit.getWorld(worldFolderName) != null ||
                        worldFolderExists(worldFolderName)
        ) {
            player.sendMessage(
                    plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_ALREADY_EXISTS)
            )
            return false
        }

        // 非同期でワールド作成（BukkitのWorldCreatorはメインスレッドで呼ぶ必要があるため、
        // 直列化パイプラインの許可内でそのまま実行する。

        try {
            val dimension = ManagedDimension.fromBukkit(environment)
            val creator = plugin.managedWorldCreatorFactory.create(
                NamespacedKey.minecraft(worldFolderName),
                dimension
            )
            creator.type(worldType)

            val resolvedSeed = resolveSeed(seed)
            if (resolvedSeed != null) {
                creator.seed(resolvedSeed)
            } else {
                // ランダムシードはデフォルトで適用されるので設定不要
            }

            if (generator != null) {
                // generatorの指定形式: "PluginName:GeneratorID" など
                creator.generator(generator)
            }

            // 構造物生成の有無などはWorldTypeやserver.propertiesに依存するが、
            // 必要に応じて creator.generateStructures(boolean) を設定可能。
            // 今回はデフォルト（true）とする。

            val world = plugin.server.createWorld(creator)

            if (world == null) {
                player.sendMessage(
                        plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_FAILED)
                )
                return false
            }
            plugin.managedWorldCreatorFactory.requireMatchingDimension(world, dimension)

            val effectiveInitialSpawn = if (dimension == ManagedDimension.END) {
                prepareGeneratedEndWorld(world)
                initialSpawn ?: findRandomSafeEndSpawn(world)
            } else {
                initialSpawn
            }

            if (MyWorldManagerApi.isWorldPointEconomyEnabled() &&
                playerStatsRepository.findByUuid(player.uniqueId).worldPoint < chargedCost
            ) {
                throw IllegalStateException("Insufficient world points at creation commit")
            }
            finalizeWorldCreation(
                player, uuid, worldName, worldFolderName, world, dimension,
                chargedCost, "None", effectiveInitialSpawn, seed != null
            )
            return true
        } catch (e: Exception) {
            if (e is IllegalStateException && me.awabi2048.myworldmanager.util.MigrationFeedback.isMigrationRequired(e)) {
                plugin.logger.warning("World creation rejected for ${player.name} due to migration: ${e.message}")
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_MIGRATION_OPERATION_REQUIRED))
                repository.delete(uuid)
                cleanupFailedCreatedWorld(worldFolderName, preferredActiveWorldDirectory(worldFolderName))
                return false
            }
            plugin.logger.log(Level.SEVERE, "Failed to create world: $worldName", e)
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_INTERNAL_ERROR))
            repository.delete(uuid)
            cleanupFailedCreatedWorld(worldFolderName, preferredActiveWorldDirectory(worldFolderName))
            return false
        }
    }

    /**
     * アドオン固有ジェネレーター用の共通作成パイプライン。
     * アドオンは生成設定と必須初期化だけを渡し、成功確定はMWMが行う。
     */
    fun createManagedWorld(request: ManagedWorldCreationRequest): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        val player = Bukkit.getPlayer(request.ownerUuid)
        if (player == null) {
            future.complete(false)
            return future
        }
        val chargedCost = billableCost(request.cost, request.billingMode)
        val creationType = when (request.type) {
            me.awabi2048.myworldmanager.api.extension.WorldCreationType.TEMPLATE -> WorldCreationType.TEMPLATE
            me.awabi2048.myworldmanager.api.extension.WorldCreationType.SEED -> WorldCreationType.SEED
            me.awabi2048.myworldmanager.api.extension.WorldCreationType.RANDOM -> WorldCreationType.RANDOM
        }
        if (!WorldCreationChecks.checkLimits(plugin, player, request.ownerUuid) ||
            !WorldCreationChecks.check(player, type = creationType)
        ) {
            future.complete(false)
            return future
        }
        plugin.worldValidator.validateName(request.worldName).let { result ->
            if (result is WorldNameValidation.Failure) {
                player.sendMessage(plugin.languageManager.getComponent(player, result.messageKey, result.placeholders))
                future.complete(false)
                return future
            }
        }
        if (repository.hasDisplayNameConflict(request.ownerUuid, request.worldName)) {
            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_NAME_DUPLICATE))
            future.complete(false)
            return future
        }
        val creationKey = player.uniqueId.toString()
        if (!creatingWorlds.add(creationKey)) {
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS))
            future.complete(false)
            return future
        }
        // 直列化パイプラインに提出する。上限・名前の事前判定は提出時に行い、
        // ポイント残高は確定直前に本体側で再確認する。
        val result = creationPipeline.submit(
            request.ownerUuid,
            onQueued = {
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_CREATION_PROCESSING))
            },
            task = { permit ->
                try {
                    future.complete(executeManagedCreation(player, request, chargedCost, creationType))
                } catch (error: Exception) {
                    plugin.logger.log(Level.SEVERE, "Failed to create managed world: ${request.worldName}", error)
                    player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_INTERNAL_ERROR))
                    future.complete(false)
                } finally {
                    creatingWorlds.remove(creationKey)
                    permit.release()
                }
            },
            onFailure = {
                creatingWorlds.remove(creationKey)
                future.complete(false)
            },
        )
        if (result != WorldCreationPipeline.SubmitResult.STARTED &&
            result != WorldCreationPipeline.SubmitResult.QUEUED
        ) {
            rejectCreationSubmission(player, creationKey, future)
        }
        return future
    }

    /**
     * アドオン生成の実体。Bukkit 生成・アドオン初期化・確定までを行う。
     * 直列化パイプラインの許可内で実行されること。
     * 既知の拒否（上限・フォルダー競合）は文言通知のうえ false を返し、
     * 予期せぬ失敗は例外で呼出側へ伝える。
     */
    private fun executeManagedCreation(
        player: Player,
        request: ManagedWorldCreationRequest,
        chargedCost: Int,
        creationType: WorldCreationType,
    ): Boolean {
        // キュー待ち中に上限へ達している場合があるため、実行時にも再判定する。
        if (!WorldCreationChecks.checkLimits(plugin, player, request.ownerUuid) ||
            !WorldCreationChecks.check(player, type = creationType)
        ) {
            return false
        }
        val uuid = generateUniqueWorldUuid()
        val folderName = "my_world.$uuid"
        if (Bukkit.getWorld(folderName) != null || worldFolderExists(folderName)) {
            // 採番直後の UUID が衝突した場合のみ到達する。
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_ALREADY_EXISTS))
            return false
        }
        try {
            val dimension = ManagedDimension.fromBukkit(request.environment)
            val creator = plugin.managedWorldCreatorFactory.create(
                NamespacedKey.minecraft(folderName),
                dimension
            )
                .type(request.worldType)
                .generateStructures(request.generateStructures)
            request.generator?.let(creator::generator)
            val world = plugin.server.createWorld(creator)
                ?: error("Bukkit returned null while creating managed world")
            plugin.managedWorldCreatorFactory.requireMatchingDimension(world, dimension)
            if (dimension == ManagedDimension.END) {
                prepareGeneratedEndWorld(world)
            }
            request.initializeWorld(world)
            if (MyWorldManagerApi.isWorldPointEconomyEnabled() &&
                playerStatsRepository.findByUuid(player.uniqueId).worldPoint < chargedCost
            ) {
                error("Insufficient world points at creation commit")
            }
            val spawn = request.initialSpawn?.let {
                WorldSpawnCoordinates(it.x, it.y, it.z)
            }
            finalizeWorldCreation(
                player,
                uuid,
                request.worldName,
                folderName,
                world,
                dimension,
                chargedCost,
                request.sourceId,
                spawn
            )
            return true
        } catch (error: Exception) {
            repository.delete(uuid)
            cleanupFailedCreatedWorld(folderName, preferredActiveWorldDirectory(folderName))
            throw error
        }
    }

    private fun prepareGeneratedEndWorld(world: org.bukkit.World) {
        removeEndBossEntities(world)
        hideEndDragonBossBar(world)
        Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            removeEndBossEntities(world)
            hideEndDragonBossBar(world)
        }, 20L)
    }

    private fun removeEndBossEntities(world: org.bukkit.World) {
        world.entities
                .filter { it.type == EntityType.ENDER_DRAGON || it.type == EntityType.END_CRYSTAL }
                .forEach { it.remove() }
    }

    private fun hideEndDragonBossBar(world: org.bukkit.World) {
        // End生成直後はドラゴン本体を消してもボスバーだけ残ることがあるため、BossBattle側も明示的に閉じる。
        world.enderDragonBattle?.bossBar?.let { bossBar ->
            bossBar.removeAll()
            bossBar.isVisible = false
        }
    }

    private fun findRandomSafeEndSpawn(world: org.bukkit.World): WorldSpawnCoordinates? {
        val random = java.util.concurrent.ThreadLocalRandom.current()
        repeat(160) {
            val radius = Math.sqrt(random.nextDouble()) * 15.0
            val angle = random.nextDouble(0.0, Math.PI * 2.0)
            val x = Math.round(Math.cos(angle) * radius).toInt()
            val z = Math.round(Math.sin(angle) * radius).toInt()
            val safe = findSafeSurfaceLocation(world, x, z)
            if (safe != null) {
                return WorldSpawnCoordinates(safe.blockX, safe.blockY, safe.blockZ)
            }
        }
        val spawn = world.spawnLocation
        return WorldSpawnCoordinates(spawn.blockX, spawn.blockY.coerceIn(1, 255), spawn.blockZ)
    }

    private fun findSafeSurfaceLocation(world: org.bukkit.World, x: Int, z: Int): Location? {
        world.getChunkAt(x shr 4, z shr 4).load()
        val y = world.getHighestBlockYAt(x, z) + 1
        if (!isSafeStandingLocation(world, x, y, z)) return null
        return Location(world, x + 0.5, y.toDouble(), z + 0.5)
    }

    private fun isSafeStandingLocation(world: org.bukkit.World, x: Int, y: Int, z: Int): Boolean {
        if (y <= world.minHeight + 1 || y >= world.maxHeight - 2) return false
        val floor = world.getBlockAt(x, y - 1, z)
        val feet = world.getBlockAt(x, y, z)
        val head = world.getBlockAt(x, y + 1, z)
        return !floor.type.isAir &&
                floor.type.isSolid &&
                feet.type.isAir &&
                head.type.isAir
    }

    private fun validateSeedSpawn(player: Player, worldData: WorldData, world: org.bukkit.World): Boolean {
        if (!worldData.seedSpecified || worldData.seedSpawnValidated) return true
        val requested = worldData.spawnPosMember ?: world.spawnLocation
        val requestedPosition = SeedSpawnSafety.Position(requested.blockX, requested.blockY, requested.blockZ)
        val radius = plugin.config.getInt("creation.seed_spawn_search_radius", 16).coerceAtLeast(0)
        val sameXzSafeY = (world.minHeight + 1 until world.maxHeight - 1)
            .filter { isSafeStandingLocation(world, requestedPosition.x, it, requestedPosition.z) }
        val surroundingSafe = (-radius..radius).flatMap { dx ->
            (-radius..radius).mapNotNull { dz ->
                if (dx == 0 && dz == 0) return@mapNotNull null
                findSafeSurfaceLocation(world, requestedPosition.x + dx, requestedPosition.z + dz)?.let {
                    SeedSpawnSafety.Position(it.blockX, it.blockY, it.blockZ)
                }
            }
        }
        val chosen = SeedSpawnSafety.choose(
            requestedPosition,
            isSafeStandingLocation(world, requestedPosition.x, requestedPosition.y, requestedPosition.z),
            sameXzSafeY,
            surroundingSafe
        ) ?: run {
            if (plugin.teleportFailureNotifier.send(player, worldData.uuid.toString(), "unsafe_spawn", plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_SEED_SPAWN_SAFE_LOCATION_NOT_FOUND))) {
                plugin.logger.warning("シード指定ワールド ${worldData.uuid} の安全な初回スポーン地点を見つけられませんでした")
            }
            return false
        }

        if (chosen != requestedPosition) {
            plugin.logger.warning("シード指定ワールド ${worldData.uuid} の危険なスポーンを ${chosen.x},${chosen.y},${chosen.z} に補正しました")
            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_SEED_SPAWN_CORRECTED, mapOf("x" to chosen.x, "y" to chosen.y, "z" to chosen.z)))
            val corrected = Location(world, chosen.x + 0.5, chosen.y.toDouble(), chosen.z + 0.5, requested.yaw, requested.pitch)
            worldData.spawnPosMember = corrected
            world.setSpawnLocation(chosen.x, chosen.y, chosen.z)
        }
        worldData.seedSpawnValidated = true
        repository.save(worldData)
        return true
    }

    private fun finalizeWorldCreation(
            player: Player,
            uuid: UUID,
            worldName: String,
            worldFolderName: String,
            world: org.bukkit.World,
            dimension: ManagedDimension,
            cost: Int,
            templateId: String,
            initialSpawn: WorldSpawnCoordinates? = null,
            seedSpecified: Boolean = false
    ) {
        // 要求値と実際のBukkit環境が一致しないワールドは、永続データへコミットしません。
        plugin.managedWorldCreatorFactory.requireMatchingDimension(world, dimension)
        val now = java.time.LocalDateTime.now()
        val formatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val expireDate =
                java.time.LocalDate.now()
                        .plusDays(
                                plugin.config.getLong(
                                        "default_expiration.initial_days",
                                        30
                                )
                        )

        // World と永続データの基準地点を先に揃え、初回ワープやボーダー中心だけがずれないようにする。
        if (initialSpawn != null) {
            world.setSpawnLocation(initialSpawn.x, initialSpawn.y, initialSpawn.z)
        }

        // 初期ワールドボーダーの設定
        val initialSize = plugin.config.getDouble(expansionInitialSizeConfigKey, 500.0)
        val initialCenter = world.spawnLocation
        // スポーン位置とボーダー中心はブロック中央(x.5, z.5)で統一する。
        // setSpawnLocationは整数APIのため標準スポーン自体は整数のまま、MWM管理値とボーダー中心だけを中央化する。
        // これにより作成直後の初回ワープ・再起動後の読込・リスポーンで着地位置が変わらない。
        val centeredSpawn = Location(world, initialCenter.x + 0.5, initialCenter.y, initialCenter.z + 0.5)

        val border = world.worldBorder
        border.center = centeredSpawn
        border.size = initialSize

        val worldData =
                WorldData(
                        uuid = uuid,
                        dimension = dimension,
                        name = worldName,
                        description = "My World",
                        icon = org.bukkit.Material.GRASS_BLOCK,
                        sourceWorld = "template:$templateId",
                        expireDate = expireDate.toString(),
                        owner = player.uniqueId,
                        members = mutableListOf(),
                        moderators = mutableListOf(),
                        publishLevel = me.awabi2048.myworldmanager.model.PublishLevel.PRIVATE,
                        spawnPosMember = centeredSpawn,
                        borderCenterPos = centeredSpawn,
                        borderExpansionLevel = 0,
                        cumulativePoints = cost,
                        isArchived = false,
                        customWorldName = worldFolderName,
                        createdAt = now.format(formatter),
                        seedSpecified = seedSpecified,
                        seedSpawnValidated = !seedSpecified
                )

        var pointsCharged = false
        try {
            repository.save(worldData)
            if (cost > 0 && MyWorldManagerApi.isWorldPointEconomyEnabled()) {
                val remaining = playerStatsRepository.adjustWorldPoints(player.uniqueId, -cost).worldPoint
                pointsCharged = true
                player.sendMessage(
                    plugin.languageManager.getMessage(
                        player,
                        MyworldMessagesKeys.MESSAGES_TEMPLATE_CREATION_COST_PAID,
                        mapOf("cost" to cost, "remaining" to remaining)
                    )
                )
            }

            Bukkit.getPluginManager().callEvent(
                    MwmWorldCreatedEvent(
                            worldUuid = worldData.uuid,
                            worldName = worldData.name,
                            ownerUuid = worldData.owner,
                            ownerName = player.name,
                            templateName = templateId,
                            createdAt = worldData.createdAt
                    )
            )

            player.sendMessage(
                    plugin.languageManager.getMessage(
                            player,
                            MyworldMessagesKeys.MESSAGES_WORLD_CREATION_SUCCESS,
                            mapOf("world" to worldName)
                    )
            )

            teleportToWorld(player, uuid)
        } catch (e: Exception) {
            repository.delete(uuid)
            if (pointsCharged) {
                runCatching { playerStatsRepository.adjustWorldPoints(player.uniqueId, cost) }
                    .onFailure {
                        plugin.logger.log(Level.SEVERE, "Failed to refund creation cost for ${player.uniqueId}", it)
                    }
            }
            if (e is IllegalStateException && me.awabi2048.myworldmanager.util.MigrationFeedback.isMigrationRequired(e)) {
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_MIGRATION_OPERATION_REQUIRED))
                plugin.logger.warning("World creation finalize rejected for ${player.uniqueId} due to migration: ${e.message}")
                return
            }
            throw e
        }

        runCatching {
            plugin.macroManager.execute(
                "on_world_create",
                mapOf(
                    "owner" to player.name,
                    "world_uuid" to uuid.toString(),
                    "world_name" to worldName,
                    "template_name" to templateId
                )
            )
        }.onFailure {
            plugin.logger.log(Level.SEVERE, "World creation macro failed after commit: $worldName", it)
        }
    }

    /**
     * ワールドの生成処理（async互換用）。
     * 直列化パイプラインに提出し、使用中は待ち行列で順番を待つ。完了は Future で通知される。
     */
    fun generateWorld(
            ownerUuid: UUID,
            worldName: String,
            seed: String?,
             cost: Int,
             initialSpawn: WorldSpawnCoordinates? = null,
             environment: org.bukkit.World.Environment = org.bukkit.World.Environment.NORMAL,
             billingMode: WorldPointBillingMode = WorldPointBillingMode.STANDARD
    ): java.util.concurrent.CompletableFuture<Boolean> {
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        val player = Bukkit.getPlayer(ownerUuid)
        if (player == null) {
            future.complete(false)
            return future
        }
        // 同一プレイヤーの多重作成を抑止する。キュー待ち中も保持され、完了時に解放される。
        val creationKey = player.uniqueId.toString()
        if (!creatingWorlds.add(creationKey)) {
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS))
            future.complete(false)
            return future
        }
        val result = creationPipeline.submit(
            ownerUuid,
            onQueued = {
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_CREATION_PROCESSING))
            },
            task = { permit ->
                try {
                    // キュー待ち中にログアウトしている場合があるため、実行時点で取り直す。
                    val current = Bukkit.getPlayer(ownerUuid)
                    if (current == null) {
                        future.complete(false)
                    } else {
                        future.complete(
                            executeSeedCreation(
                                current,
                                worldName,
                                seed,
                                environment,
                                initialSpawn = initialSpawn,
                                cost = cost,
                                billingMode = billingMode
                            )
                        )
                    }
                } catch (error: Exception) {
                    plugin.logger.log(java.util.logging.Level.SEVERE, "Failed to create world: $worldName", error)
                    player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_INTERNAL_ERROR))
                    future.complete(false)
                } finally {
                    creatingWorlds.remove(creationKey)
                    permit.release()
                }
            },
            onFailure = {
                creatingWorlds.remove(creationKey)
                future.complete(false)
            },
        )
        if (result != WorldCreationPipeline.SubmitResult.STARTED &&
            result != WorldCreationPipeline.SubmitResult.QUEUED
        ) {
            rejectCreationSubmission(player, creationKey, future)
        }
        return future
    }

    /** ワールドの作成処理（テンプレート用、async互換用） */
    fun createWorld(
            templateId: String,
             ownerUuid: UUID,
             worldName: String,
             cost: Int,
             billingMode: WorldPointBillingMode = WorldPointBillingMode.STANDARD
     ): java.util.concurrent.CompletableFuture<Boolean> {
        val chargedCost = billableCost(cost, billingMode)
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        val player = Bukkit.getPlayer(ownerUuid)
        if (player == null) {
            future.complete(false)
            return future
        }

        if (!WorldCreationChecks.checkLimits(plugin, player, ownerUuid) ||
                !WorldCreationChecks.check(player, type = WorldCreationType.TEMPLATE)) {
            future.complete(false)
            return future
        }

        plugin.worldValidator.validateName(worldName).let { result ->
            if (result is WorldNameValidation.Failure) {
                player.sendMessage(plugin.languageManager.getComponent(player, result.messageKey, result.placeholders))
                future.complete(false)
                return future
            }
        }
        if (repository.hasDisplayNameConflict(ownerUuid, worldName)) {
            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_NAME_DUPLICATE))
            future.complete(false)
            return future
        }

        val template = plugin.templateRepository.findById(templateId)
        if (template == null) {
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_PREVIEW_TEMPLATE_NOT_FOUND))
            future.complete(false)
            return future
        }
        when (plugin.templateRepository.validationIssue(template)) {
            me.awabi2048.myworldmanager.repository.TemplateRepository.ValidationIssue.MISSING_DIRECTORY -> {
                player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_TEMPLATE_DIRECTORY_MISSING))
                future.complete(false)
                return future
            }
            me.awabi2048.myworldmanager.repository.TemplateRepository.ValidationIssue.MISSING_ORIGIN -> {
                player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_TEMPLATE_ORIGIN_MISSING))
                future.complete(false)
                return future
            }
            null -> Unit
        }
        val currentStats = playerStatsRepository.findByUuid(ownerUuid)
        if (currentStats.worldPoint < chargedCost) {
            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_CREATION_INSUFFICIENT_POINTS))
            future.complete(false)
            return future
        }

        // 同一プレイヤーの多重作成を抑止する。キュー待ち中も保持され、完了時に解放される。
        val creationKey = player.uniqueId.toString()
        if (!creatingWorlds.add(creationKey)) {
            player.sendMessage(
                    plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS)
            )
            future.complete(false)
            return future
        }
        // 直列化パイプラインに提出する。許可は非同期コピーを含む生成全体を覆う。
        val result = creationPipeline.submit(
            ownerUuid,
            onQueued = {
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_CREATION_PROCESSING))
            },
            task = { permit ->
                try {
                    executeTemplateCreation(player, ownerUuid, template, worldName, chargedCost, creationKey, permit, future)
                } catch (error: Exception) {
                    plugin.logger.log(Level.SEVERE, "Failed to schedule template copy: ${template.id}", error)
                    player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_INTERNAL_ERROR))
                    endTemplateCreation(creationKey, permit, future, false)
                }
            },
            onFailure = {
                creatingWorlds.remove(creationKey)
                future.complete(false)
            },
        )
        if (result != WorldCreationPipeline.SubmitResult.STARTED &&
            result != WorldCreationPipeline.SubmitResult.QUEUED
        ) {
            rejectCreationSubmission(player, creationKey, future)
        }
        return future
    }

    /**
     * テンプレート生成の実体。UUID 採番・フォルダー確認・非同期コピー・メインスレッドでの読込を行う。
     * 直列化パイプラインの許可内で開始され、許可は読込完了（成功・失敗を問わず）まで保持される。
     * すべての完了経路で [endTemplateCreation] をちょうど一度呼ぶこと。
     */
    private fun executeTemplateCreation(
            player: Player,
            ownerUuid: UUID,
            template: me.awabi2048.myworldmanager.model.TemplateData,
            worldName: String,
            chargedCost: Int,
            creationKey: String,
            permit: WorldCreationPipeline.Permit,
            future: java.util.concurrent.CompletableFuture<Boolean>
    ) {
        val uuid = generateUniqueWorldUuid()
        val worldFolderName = "my_world.${uuid}"

        if (Bukkit.getWorld(worldFolderName) != null ||
                        worldFolderExists(worldFolderName)
        ) {
            player.sendMessage(
                    plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_ALREADY_EXISTS)
            )
            endTemplateCreation(creationKey, permit, future, false)
            return
        }

        val templateFolder = plugin.worldDirectoryResolver.inspect(template.path)?.existingPath?.toFile()
        if (templateFolder == null || !templateFolder.exists() || !templateFolder.isDirectory) {
            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_TEMPLATE_DIRECTORY_MISSING))
            endTemplateCreation(creationKey, permit, future, false)
            return
        }

        val targetFolder = preferredActiveWorldDirectory(worldFolderName)

        // フォルダのコピー (非同期スレッドで実行)
        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            try {
                // 手動での再帰的コピー (session.lock 等を避けるため)
                templateFolder.walkTopDown().forEach { file ->
                    val relativePath = file.relativeTo(templateFolder).path.replace('\\', '/')
                    val targetFile = File(targetFolder, relativePath)

                    // スキップするファイル/ディレクトリ
                    if (file.name == "session.lock" ||
                            file.name == "uid.dat" ||
                            relativePath.equals("data/paper/metadata.dat", ignoreCase = true)
                    ) {
                        return@forEach
                    }

                    if (file.isDirectory) {
                        targetFile.mkdirs()
                    } else {
                        file.copyTo(targetFile, overwrite = true)
                    }
                }

                // ワールドの読み込みはメインスレッドで行う
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    try {
                        val creator = plugin.managedWorldCreatorFactory.create(
                            NamespacedKey.minecraft(worldFolderName),
                            template.dimension
                        )
                        val world = plugin.server.createWorld(creator)

                        if (world == null) {
                            player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_FAILED))
                            endTemplateCreation(creationKey, permit, future, false)
                            cleanupFailedTemplateWorld(worldFolderName, targetFolder)
                            return@Runnable
                        }

                        val origin = template.originLocation!!
                        val initialSpawn = WorldSpawnCoordinates(origin.blockX, origin.blockY, origin.blockZ)
                        val latestStats = playerStatsRepository.findByUuid(ownerUuid)
                        if (latestStats.worldPoint < chargedCost) {
                            cleanupFailedTemplateWorld(worldFolderName, targetFolder)
                            player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_CREATION_INSUFFICIENT_POINTS))
                            endTemplateCreation(creationKey, permit, future, false)
                            return@Runnable
                        }
                        plugin.managedWorldCreatorFactory.requireMatchingDimension(world, template.dimension)
                        if (template.dimension == ManagedDimension.END) {
                            prepareGeneratedEndWorld(world)
                        }
                        finalizeWorldCreation(
                            player, uuid, worldName, worldFolderName, world, template.dimension,
                            chargedCost, template.id, initialSpawn
                        )
                        endTemplateCreation(creationKey, permit, future, true)
                    } catch (e: Exception) {
                        plugin.logger.log(Level.SEVERE, "Failed to load copied world: $worldName", e)
                        player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_INTERNAL_ERROR))
                        repository.delete(uuid)
                        endTemplateCreation(creationKey, permit, future, false)
                        cleanupFailedTemplateWorld(worldFolderName, targetFolder)
                    }
                })
            } catch (e: Exception) {
                plugin.logger.log(Level.SEVERE, "Failed to copy template: ${template.id}", e)
                try {
                    Bukkit.getScheduler().runTask(plugin, Runnable {
                        player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_TEMPLATE_COPY_FAILED))
                        endTemplateCreation(creationKey, permit, future, false)
                        cleanupFailedTemplateWorld(worldFolderName, targetFolder)
                    })
                } catch (scheduleFailure: Exception) {
                    // 無効化競合などでメインスレッドへ戻せない場合はここで確定させる。
                    plugin.logger.log(Level.SEVERE, "Failed to report template copy failure: ${template.id}", scheduleFailure)
                    endTemplateCreation(creationKey, permit, future, false)
                    cleanupFailedTemplateWorld(worldFolderName, targetFolder)
                }
            }
        })
    }

    /**
     * ワールドの読み込みを行う
     * @param worldUuid ワールドUUID
     * @return 読み込み成功ならtrue
     */
    fun loadWorld(worldUuid: UUID): Boolean {
        return loadWorldDetailed(worldUuid).isSuccess
    }

    /**
     * 管理対象ワールドを状態診断付きでロードします。
     * 呼び出し元が移行待ちと実際のロード障害を区別できるよう、Booleanへ変換する前の結果を返します。
     */
    fun loadWorldDetailed(worldUuid: UUID): WorldLoadResult {
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            return WorldLoadResult.failure(WorldLoadFailure.MIGRATION_REQUIRED)
        }
        // 復元失敗などで安全な世代が保証できないワールドは、半分置換された
        // ディレクトリをロード・編集できないよう入口で拒否します。
        if (WorldLoadBlocks.reason(worldUuid) != null) {
            return WorldLoadResult.failure(WorldLoadFailure.OPERATION_LOCKED)
        }
        val lease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.LOAD)
            ?: return WorldLoadResult.failure(WorldLoadFailure.OPERATION_LOCKED)
        return try {
            loadWorldUnlocked(worldUuid)
        } finally {
            lease.close()
        }
    }

    /**
     * UUIDを持たない外部ポータルも、管理対象ワールドと同じディレクトリ診断を通してロードします。
     */
    fun loadWorldByKey(worldKey: String): WorldLoadResult {
        val key = NamespacedKey.fromString(worldKey)
            ?: return WorldLoadResult.failure(WorldLoadFailure.INVALID_KEY)
        val worldData = repository.findByWorldKey(key.toString())
        return if (worldData != null) {
            loadWorldDetailed(worldData.uuid)
        } else {
            if (!keyedWorldLoads.add(key)) {
                WorldLoadResult.failure(WorldLoadFailure.OPERATION_LOCKED)
            } else {
                try {
                    loadWorldKeyUnlocked(key, null)
                } finally {
                    keyedWorldLoads.remove(key)
                }
            }
        }
    }

    private fun loadWorldUnlocked(worldUuid: UUID): WorldLoadResult {
        val worldData = repository.findByUuid(worldUuid)
            ?: return WorldLoadResult.failure(WorldLoadFailure.DIRECTORY_MISSING)
        if (worldData.isAdminManaged) {
            val loaded = Bukkit.getWorld(NamespacedKey.fromString(worldData.worldKey) ?: return WorldLoadResult.failure(WorldLoadFailure.INVALID_KEY))
                ?: worldData.customWorldName?.let(Bukkit::getWorld)
            if (loaded == null) {
                plugin.logger.warning("[AdminWorld] External world is not loaded: key=${worldData.worldKey} originalName=${worldData.customWorldName}; restore its external manager registration. No world will be generated.")
                return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
            }
            if (worldData.customWorldName != null && worldData.customWorldName != loaded.name) {
                plugin.logger.warning("[AdminWorld] Runtime name mismatch: key=${worldData.worldKey} expected=${worldData.customWorldName} actual=${loaded.name}; check Multiverse read-only.legacy-world-name. No directory will be renamed.")
                return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
            }
            return WorldLoadResult.success(loaded, false)
        }
        val key = NamespacedKey.fromString(worldData.worldKey)
            ?: return WorldLoadResult.failure(WorldLoadFailure.INVALID_KEY)
        return loadWorldKeyUnlocked(key, worldData)
    }

    private fun loadWorldKeyUnlocked(key: NamespacedKey, worldData: WorldData?): WorldLoadResult {
        // 隔離されたメタデータは repository.findByWorldKey が null になるため、
        // UUID形式の管理ワールドキーを先に確認し、キー経由ロードの迂回を防ぎます。
        WorldDirectoryResolver.parseWorldUuid(key.key)?.let { worldUuid ->
            if (plugin.worldMigrationService.isPending(worldUuid)) {
                return WorldLoadResult.failure(WorldLoadFailure.MIGRATION_REQUIRED)
            }
        }
        val dimension = worldData?.dimension ?: plugin.templateRepository.findByWorldKey(key)?.dimension
        val resolution = plugin.worldDirectoryResolver.inspect(key)
        val directoryFailure = WorldLoadDirectoryPolicy.rejectionFor(resolution.state)
        if (directoryFailure != null) {
            plugin.logger.warning(
                "World load rejected before Bukkit load: key=$key state=${resolution.state} " +
                    "reason=$directoryFailure"
            )
            return WorldLoadResult.failure(directoryFailure)
        }
        Bukkit.getWorld(key)?.let { loaded ->
            if (dimension != null) {
                try {
                    plugin.managedWorldCreatorFactory.requireMatchingDimension(loaded, dimension)
                } catch (error: IllegalStateException) {
                    plugin.logger.log(Level.SEVERE, "Loaded world has a mismatched dimension: key=$key", error)
                    return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
                }
            }
            if (worldData != null) {
                plugin.worldEnvironmentService.applyAll(loaded, worldData)
            } else {
                plugin.worldEnvironmentService.applyAll(loaded)
            }
            return WorldLoadResult.success(loaded, false)
        }

        if (!Bukkit.isPrimaryThread()) {
            plugin.logger.severe("World load rejected outside the primary server thread: key=$key")
            return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
        }

        if (dimension == null) {
            plugin.logger.severe("World load rejected because no persisted dimension is available: key=$key")
            return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
        }

        return try {
            val world = plugin.server.createWorld(plugin.managedWorldCreatorFactory.create(key, dimension))
                ?: return WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
            plugin.managedWorldCreatorFactory.requireMatchingDimension(world, dimension)
            if (worldData != null && dimension == ManagedDimension.END) {
                prepareGeneratedEndWorld(world)
            }
            if (worldData != null) {
                plugin.worldEnvironmentService.applyAll(world, worldData)
                repository.save(worldData)
            } else {
                plugin.worldEnvironmentService.applyAll(world)
            }

            WorldLoadResult.success(world, true)
        } catch (e: Exception) {
            plugin.logger.log(Level.SEVERE, "Failed to load world after directory diagnosis: $key", e)
            WorldLoadResult.failure(WorldLoadFailure.BUKKIT_LOAD_FAILED)
        }
    }

    /** ワールドのアンロードを行う */
    fun unloadWorld(worldUuid: UUID, save: Boolean = true): Boolean {
        val lease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.UNLOAD)
            ?: return false
        return try {
            unloadWorldUnlocked(worldUuid, save)
        } finally {
            lease.close()
        }
    }

    private fun unloadWorldUnlocked(worldUuid: UUID, save: Boolean): Boolean {
        if (repository.findByUuid(worldUuid)?.let(RootWorldProtection::isProtected) == true) {
            plugin.logger.warning("Protected root/admin world: $worldUuid; use registration unlink instead of destructive operations.")
            return false
        }
        val worldData = repository.findByUuid(worldUuid) ?: return false
        val folderName = getWorldFolderName(worldData)
        val world = Bukkit.getWorld(folderName) ?: return true // すでにアンロードされている

        // プレイヤーがいる場合はロビー等に退避させる処理が必要
        if (world.players.isNotEmpty()) {
            val lobby = Bukkit.getWorlds().firstOrNull() // 暫定的に最初のワールド（通常はメインワールド）
            if (lobby != null) {
                for (p in world.players) {
                    p.teleport(getEvacuationLocation())
                    p.sendMessage(
                            plugin.languageManager.getMessage(
                                    p,
                                    MyworldMessagesKeys.MESSAGES_WORLD_UNLOADING_EVACUATION
                            )
                    )
                }
            }
        }

        return plugin.server.unloadWorld(world, save)
    }

    fun unloadWorldForMaintenance(
        worldUuid: UUID,
        save: Boolean,
        lease: WorldOperationLease? = null
    ): CompletableFuture<Boolean> {
        if (repository.findByUuid(worldUuid)?.let(RootWorldProtection::isProtected) == true) return CompletableFuture.completedFuture(false)
        if (lease != null) {
            if (lease.worldUuid != worldUuid || !MyWorldManagerApi.isWorldOperationLeaseActive(lease)) {
                return CompletableFuture.completedFuture(false)
            }
            return unloadWorldAfterEvacuation(worldUuid, save)
        }
        val ownLease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.UNLOAD)
            ?: return CompletableFuture.completedFuture(false)
        return unloadWorldAfterEvacuation(worldUuid, save).whenComplete { _, _ -> ownLease.close() }
    }

    /**
     * ディスク複製のためにワールドの書き込みを一時停止するスナップショットを取得します。
     *
     * メインスレッドで呼び出してください。空のロード済みワールドはアンロードして
     * 書き込み主体を消し、在室ワールドは自動保存を停止した上で `save(true)` の
     * 同期 flush で書き込みを出し切ります。close 時に元の状態（ロード済み・
     * 自動保存有効）へ戻します。
     *
     * [lease] を渡す場合は呼び出し側が対象ワールドの作業ロックを保持済みである
     * ことを確認します。null の場合はロック取得を要求しません（未ロード等の
     * 副作用が小さい経路向け）。ロード中ワールドの静止には呼び出し側のロックを
     * 必須とし、他操作との同時実行を防ぎます。
     */
    fun beginWorldSnapshot(worldUuid: UUID, lease: WorldOperationLease?): ApiWorldSnapshot {
        val worldData = repository.findByUuid(worldUuid)
            ?: return FailedWorldSnapshot(worldUuid, "world data missing: $worldUuid")
        if (lease != null &&
            (lease.worldUuid != worldUuid || !MyWorldManagerApi.isWorldOperationLeaseActive(lease))
        ) {
            return FailedWorldSnapshot(worldUuid, "operation lease is not active: $worldUuid")
        }
        val dir = runCatching { getWorldDirectory(worldData) }
            .getOrElse { return FailedWorldSnapshot(worldUuid, it.message ?: "world directory unavailable") }
        val folderName = getWorldFolderName(worldData)
        val world = Bukkit.getWorld(folderName)
            ?: return ManagedWorldSnapshot(
                worldUuid = worldUuid,
                worldDirectory = dir,
                baselineModifiedMillis = ManagedWorldSnapshot.newestModifiedMillis(dir),
                quiescentCheck = { Bukkit.getWorld(folderName) == null },
                restoreAction = {},
            )
        if (lease == null) {
            // ロード中ワールドの静止はアンロードまたは自動保存停止を伴うため、
            // 呼び出し側の作業ロックで他操作との同時実行を防ぎます。
            return FailedWorldSnapshot(worldUuid, "operation lease is required for a loaded world: $worldUuid")
        }
        return if (world.players.isEmpty() && !RootWorldProtection.isProtected(worldData)) {
            beginUnloadedSnapshot(worldUuid, dir, folderName, world)
        } else {
            beginOnlineSnapshot(worldUuid, dir, world)
        }
    }

    /** 無人ワールドはアンロードして書き込み主体を消し、close で再ロードして元の状態へ戻します。 */
    private fun beginUnloadedSnapshot(
        worldUuid: UUID,
        dir: File,
        folderName: String,
        world: org.bukkit.World,
    ): ApiWorldSnapshot {
        val unloaded = plugin.server.unloadWorld(world, true)
        if (!unloaded || Bukkit.getWorld(folderName) != null) {
            return FailedWorldSnapshot(worldUuid, "world could not be unloaded: $folderName")
        }
        return ManagedWorldSnapshot(
            worldUuid = worldUuid,
            worldDirectory = dir,
            baselineModifiedMillis = ManagedWorldSnapshot.newestModifiedMillis(dir),
            quiescentCheck = { Bukkit.getWorld(folderName) == null },
            restoreAction = {
                runOnMain {
                    // スナップショット保持中にワールドが削除された場合は再ロードしません。
                    if (repository.findByUuid(worldUuid) != null) {
                        runCatching { loadWorldUnlocked(worldUuid) }
                            .onFailure {
                                plugin.logger.warning(
                                    "Failed to reload world after snapshot: $worldUuid (${it.message})"
                                )
                            }
                    }
                }
            },
        )
    }

    /**
     * 在室ワールドはアンロードできないため、自動保存を止めて同期 flush で書き込みを
     * 出し切ります。チャンクのアンロード保存は残るため、複製中の新規書き込みは
     * mtime で検出します。
     */
    private fun beginOnlineSnapshot(
        worldUuid: UUID,
        dir: File,
        world: org.bukkit.World,
    ): ApiWorldSnapshot {
        world.isAutoSave = false
        runCatching { world.save(true) }.getOrElse { error ->
            world.isAutoSave = true
            return FailedWorldSnapshot(worldUuid, "world save failed: ${error.message}")
        }
        return ManagedWorldSnapshot(
            worldUuid = worldUuid,
            worldDirectory = dir,
            baselineModifiedMillis = ManagedWorldSnapshot.newestModifiedMillis(dir),
            quiescentCheck = { !world.isAutoSave },
            restoreAction = { runOnMain { world.isAutoSave = true } },
        )
    }

    /** close は非同期スレッドからも呼ばれるため、ワールド状態の復元は必ずメインスレッドで行います。 */
    private fun runOnMain(action: () -> Unit) {
        if (Bukkit.isPrimaryThread()) {
            action()
        } else {
            Bukkit.getScheduler().runTask(plugin, Runnable(action))
        }
    }

    private fun unloadWorldAfterEvacuation(worldUuid: UUID, save: Boolean): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        val worldData = repository.findByUuid(worldUuid)
        if (worldData == null) {
            future.complete(false)
            return future
        }

        val folderName = getWorldFolderName(worldData)
        val world = Bukkit.getWorld(folderName)
        if (world == null) {
            future.complete(true)
            return future
        }

        val players = world.players.toList()
        if (players.isEmpty()) {
            future.complete(plugin.server.unloadWorld(world, save))
            return future
        }

        val evacuationLocation = getEvacuationLocation()
        evacuationLocation.chunk.load()

        for (player in players) {
            if (!player.isOnline || player.world.name != folderName) continue
            player.teleport(evacuationLocation)
            player.sendMessage(
                    plugin.languageManager.getMessage(
                            player,
                            MyworldMessagesKeys.MESSAGES_WORLD_UNLOADING_EVACUATION
                    )
            )
        }

        val waitTicks =
                plugin.config.getLong("world_unload.evacuation_wait_ticks", 5L).coerceAtLeast(1L)
        Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            val currentWorld = Bukkit.getWorld(folderName)
            if (currentWorld == null) {
                future.complete(true)
                return@Runnable
            }

            if (currentWorld.players.isNotEmpty()) {
                plugin.logger.warning(
                        "[MyWorldManager] Failed to unload $folderName: players remain after evacuation."
                )
                future.complete(false)
                return@Runnable
            }

            future.complete(plugin.server.unloadWorld(currentWorld, save))
        }, waitTicks)

        return future
    }

    /** ワールドフォルダ名を取得する（my_world.UUID または customWorldName） */
    fun getWorldFolderName(worldData: WorldData): String {
        return worldData.customWorldName ?: NamespacedKey.fromString(worldData.worldKey)?.key
            ?: throw IllegalStateException("Invalid world_key for ${worldData.uuid}: ${worldData.worldKey}")
    }

    fun getWorldDirectory(worldData: WorldData): File {
        // アーカイブ済みでも、メタデータや依存データが移行待ちなら通常の
        // バックアップ・復元・同期経路から物理ディレクトリを公開しません。
        // 移行処理だけが、専用の内部経路で対象を扱います。
        check(!plugin.worldMigrationService.isPending(worldData.uuid)) {
            "World directory is unavailable until migration completes: ${worldData.uuid}"
        }
        val folderName = getWorldFolderName(worldData)
        if (worldData.isArchived) {
            return File(File(plugin.dataFolder.parentFile.parentFile, "archived_worlds"), folderName)
        }
        return resolveWorldDirectory(folderName)
    }

    fun getWorldCreationDirectory(worldData: WorldData): File =
            preferredActiveWorldDirectory(getWorldFolderName(worldData))

    fun getWorldCreationDirectory(folderName: String): File =
            preferredActiveWorldDirectory(folderName)

    fun resolveWorldDirectory(folderName: String): File =
            resolveExistingWorldDirectory(folderName)
                    ?: throw IllegalStateException("Existing world directory is not uniquely resolvable: $folderName")

    private fun resolveExistingWorldDirectory(folderName: String): File? =
            plugin.worldDirectoryResolver.inspect(folderName)?.existingPath?.toFile()

    private fun preferredActiveWorldDirectory(folderName: String): File {
        return com.awabi2048.ccsystem.CCSystem.getAPI()
                .getWorldDirectoryService()
                .creationDirectory(NamespacedKey.minecraft(folderName))
                .toFile()
    }

    private fun worldFolderExists(folderName: String): Boolean =
            plugin.worldDirectoryResolver.inspect(folderName)?.state
                    ?.let { it != WorldDirectoryState.MISSING } == true

    private fun generateUniqueWorldUuid(): UUID {
        val usedWarpIds = repository.findAll().mapTo(mutableSetOf()) { WorldWarpId.of(it.uuid) }
        // 隔離中のUUIDも予約済みとして扱い、移行前データへ新規ワールドを重ねません。
        repository.quarantinedWorlds().mapNotNull { it.uuid }
            .forEach { usedWarpIds += WorldWarpId.of(it) }
        repeat(100) {
            val uuid = UUID.randomUUID()
            val folderName = "my_world.$uuid"
            if (WorldWarpId.of(uuid) !in usedWarpIds &&
                    Bukkit.getWorld(folderName) == null &&
                    !worldFolderExists(folderName)
            ) {
                return uuid
            }
        }
        error("Unable to allocate unique MyWorld warp id after 100 attempts")
    }

    /**
     * プレイヤーを指定されたワールドにテレポートさせます。
     *
     * 成功表示などの後処理は、要求受付時ではなく実際の [Player.teleport] 成功後に行う必要が
     * あります。戻り値はワープ要求を受け付けたかどうかであり、遅延中の重複要求はfalseです。
     */
    fun teleportToWorld(
            player: Player,
            worldUuid: UUID,
            location: Location? = null,
            runMacro: Boolean = true,
            reason: MwmWarpReason = MwmWarpReason.DIRECT,
            closeInventoryOnLoad: Boolean = true,
            afterTeleported: (() -> Unit)? = null
    ): Boolean {
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            if (plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "load_MIGRATION_REQUIRED", plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_MIGRATION_REQUIRED))) {
                plugin.logger.info("World warp rejected because migration is pending: $worldUuid")
            }
            return false
        }
        if (MyWorldManagerApi.getActiveWorldOperation(worldUuid) != null) {
            if (plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "load_OPERATION_LOCKED", plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_OPERATION_LOCKED))) {
                plugin.logger.info("World warp rejected while operation ${MyWorldManagerApi.getActiveWorldOperation(worldUuid)} is active: $worldUuid")
            }
            return false
        }
        val worldData = repository.findByUuid(worldUuid) ?: return false
        val worldKey = NamespacedKey.fromString(worldData.worldKey) ?: run {
            plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "load_INVALID_KEY", WorldLoadFailure.INVALID_KEY.message(plugin, player))
            return false
        }
        val needsLoad = Bukkit.getWorld(worldKey) == null
        var world = Bukkit.getWorld(worldKey)
        // ロード待ちの間も元のポータル処理は継続するため、Player.teleport直前ではなく要求受付時に予約します。
        val lease = warpRequestGate.tryAcquire(player.uniqueId, worldUuid) ?: return false

        if (needsLoad) {
            try {
                if (closeInventoryOnLoad) {
                    CCSystem.getAPI().getMenuRuntimeService().close(player)
                }
                val loadResult = loadWorldDetailed(worldUuid)
                if (!loadResult.isSuccess) {
                    val failure = loadResult.failure ?: WorldLoadFailure.BUKKIT_LOAD_FAILED
                    plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "load_${failure.name}", failure.message(plugin, player))
                    warpRequestGate.release(lease)
                    return false
                }
                // ロードに失敗した試行では開始案内を出さず、ポータル上の連続試行でも通知を増やしません。
                player.sendMessage(plugin.languageManager.getMessage(player, MyworldMessagesKeys.MESSAGES_WORLD_LOADING))
                world = loadResult.world
            } catch (failure: Throwable) {
                warpRequestGate.release(lease)
                throw failure
            }
        }

        val targetWorld = world ?: run {
            plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "load_BUKKIT_LOAD_FAILED", plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_LOAD_FAILED))
            warpRequestGate.release(lease)
            return false
        }

        try {
            plugin.worldEnvironmentService.applyAll(targetWorld, worldData)
        } catch (failure: Throwable) {
            warpRequestGate.release(lease)
            throw failure
        }

        val seedSpawnValid = try {
            validateSeedSpawn(player, worldData, targetWorld)
        } catch (failure: Throwable) {
            warpRequestGate.release(lease)
            throw failure
        }
        if (!seedSpawnValid) {
            warpRequestGate.release(lease)
            return false
        }

        val targetLoc = try {
            // スポーン地点の決定
            val selectedLoc =
                    location
                            ?: if (worldData.spawnPosMember != null &&
                                            (worldData.owner == player.uniqueId ||
                                                    worldData.members.contains(player.uniqueId) ||
                                                    worldData.moderators.contains(player.uniqueId))
                            ) {
                                worldData.spawnPosMember!!
                            } else if (worldData.spawnPosGuest != null) {
                                worldData.spawnPosGuest!!
                            } else {
                                targetWorld.spawnLocation
                            }

            // 再ロード後の保存済みLocationは停止済みの古いWorldを保持している場合があるため、現在のWorldへ差し替える。
            // 保存済みLocationは古いWorld参照を持つことがあるため、現在ロード済みのWorldへ差し替える。
            val selectedTargetLoc = selectedLoc.clone()
            selectedTargetLoc.world = targetWorld

            // スポーン/ポータル/個別指定がボーダー外に出ている場合でも、保存値は変えずに中央の安全地点へ逃がす。
            resolveBorderSafeWarpLocation(targetWorld, selectedTargetLoc)
        } catch (failure: Throwable) {
            warpRequestGate.release(lease)
            throw failure
        }

        val executeTeleport = Runnable {
            // 失敗時も必ずLeaseを解放し、次回の正当なワープを妨げないようにします。
            // 解放は完了経路ごとに一度だけ実行されるため、経路間で二重解放しません。
            fun finishWarp(success: Boolean, cause: String?) {
                try {
                    if (success) {
                        plugin.soundManager.playTeleportSound(player)

                        Bukkit.getPluginManager().callEvent(
                                MwmWorldWarpedEvent(
                                        playerUuid = player.uniqueId,
                                        playerName = player.name,
                                        worldUuid = worldUuid,
                                        toLocation = targetLoc.clone(),
                                        reason = reason
                                )
                        )

                        // マクロ実行
                        if (runMacro) {
                            plugin.macroManager.execute(
                                    "on_world_warp",
                                    mapOf("player" to player.name, "world_uuid" to worldUuid.toString())
                            )
                        }
                    } else {
                        if (plugin.teleportFailureNotifier.send(player, worldUuid.toString(), "teleport_failed", plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_TELEPORT_FAILED))) plugin.logger.warning(
                            "World teleport did not complete: player=${player.uniqueId} world=$worldUuid " +
                                "reason=$reason cause=$cause " +
                                "target=${targetLoc.world?.name}(${targetLoc.blockX},${targetLoc.blockY},${targetLoc.blockZ}) " +
                                "current=${player.world.name}(${player.location.blockX},${player.location.blockY},${player.location.blockZ})"
                        )
                    }
                } finally {
                    warpRequestGate.release(lease)
                }

                // Leaseを解放してから呼び出し元の後処理を実行します。後処理から次のワープを開始できます。
                if (success) {
                    afterTeleported?.invoke()
                }
            }

            when {
                !player.isOnline -> warpRequestGate.release(lease)
                // ロード待機中にアンロードされた場合は、成功後処理を実行しません。
                Bukkit.getWorld(targetWorld.key) == null -> finishWarp(false, "world_missing_at_teleport")
                player.teleport(targetLoc) -> finishWarp(true, null)
                // Chiyogamiはワールドごとに独立スレッドを持つため、ロード直後の同期
                // teleportは対象チャンク未ロードやスレッド境界で拒否されることがあります。
                // PaperのteleportAsyncはチャンク読み込みとスレッド移行を安全に扱えるため、
                // 同期teleportの失敗時だけフォールバックとして使います。join()はサーバー
                // スレッドと完了スレッドの待ち合わせでデッドロックするため使用せず、
                // 完了処理はコールバックへ切り離して非ブロッキングにします。
                else -> {
                    val pending = runCatching {
                        player.teleportAsync(targetLoc)
                            .orTimeout(WARP_ASYNC_TELEPORT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                    }.getOrElse { failure ->
                        plugin.logger.log(
                            java.util.logging.Level.WARNING,
                            "World teleport async fallback could not be scheduled: world=$worldUuid",
                            failure,
                        )
                        null
                    }
                    if (pending == null) {
                        finishWarp(false, "teleport_async_scheduling_failed")
                        return@Runnable
                    }
                    pending.whenComplete { asyncCompleted, failure ->
                        Bukkit.getScheduler().runTask(plugin, Runnable {
                            finishWarp(
                                success = failure == null && asyncCompleted == true,
                                cause = if (failure != null) "teleport_async_failed" else "teleport_rejected",
                            )
                        })
                    }
                }
            }
        }

        if (needsLoad) {
            val waitTicks = plugin.config.getLong("warp.load_wait_ticks", 10L).coerceAtLeast(0L)
            try {
                Bukkit.getScheduler().runTaskLater(plugin, executeTeleport, waitTicks)
            } catch (failure: Throwable) {
                warpRequestGate.release(lease)
                throw failure
            }
            return true
        }

        executeTeleport.run()
        return true

        // 最終アクセス日時の更新などはaccessControlListener等で行うのが良いかもしれないが、
        // 明示的にここで更新する手もある。
    }

    /** プラグイン停止時に、実行されなくなった遅延ワープの予約を破棄します。 */
    fun clearPendingWarpRequests() {
        warpRequestGate.clear()
    }

    /** プラグイン停止時に、待ち行列に残った生成要求を破棄します。 */
    fun clearPendingCreations() {
        creationPipeline.shutdown()
        creatingWorlds.clear()
    }

    /**
     * テンプレート生成の完了確定。作成中フラグの除去・許可の解放・Future の完了を
     * ちょうど一度だけ行う。許可の解放自体も冪等だが、Future の二重完了を避けるため
     * 各完了経路からはこのヘルパーを一度だけ呼ぶこと。
     */
    private fun endTemplateCreation(
        creationKey: String,
        permit: WorldCreationPipeline.Permit,
        future: java.util.concurrent.CompletableFuture<Boolean>,
        success: Boolean,
    ) {
        creatingWorlds.remove(creationKey)
        permit.release()
        future.complete(success)
    }

    /**
     * 待ち行列の上限超過・シャットダウンなどで提出を受け付けなかった場合の後始末。
     * 新規言語キーを増やさないため、文言は作成中エラーを再利用する。
     */
    private fun rejectCreationSubmission(
        player: Player,
        creationKey: String,
        future: java.util.concurrent.CompletableFuture<Boolean>,
    ) {
        creatingWorlds.remove(creationKey)
        player.sendMessage(plugin.languageManager.getMessage(player, CommonKeys.ERROR_WORLD_CREATION_IN_PROGRESS))
        future.complete(false)
    }

    /** プレイヤーの既存のワールドデータをすべて削除してリセットする（デバッグ用・管理者用） */
    fun teleportToWorldKeepingInventory(
            player: Player,
            worldUuid: UUID,
            reason: MwmWarpReason,
            afterTeleported: Runnable?
    ) {
        // 外部アドオンからは Kotlin の Function0 をシグネチャに出さず、JAR間のクラスローダ衝突を避ける。
        teleportToWorld(
                player = player,
                worldUuid = worldUuid,
                location = null,
                runMacro = true,
                reason = reason,
                closeInventoryOnLoad = false,
                afterTeleported = { afterTeleported?.run() }
        )
    }

    private fun resolveBorderSafeWarpLocation(world: org.bukkit.World, target: Location): Location {
        if (world.worldBorder.isInside(target)) {
            return target
        }

        return findSafeBorderCenterLocation(world) ?: run {
            val center = world.worldBorder.center
            val x = Math.round(center.x).toInt()
            val z = Math.round(center.z).toInt()
            val y = (world.getHighestBlockYAt(x, z) + 1).coerceIn(world.minHeight + 1, world.maxHeight - 2)
            Location(world, x + 0.5, y.toDouble(), z + 0.5)
        }
    }

    private fun findSafeBorderCenterLocation(world: org.bukkit.World): Location? {
        val center = world.worldBorder.center
        val centerX = Math.round(center.x).toInt()
        val centerZ = Math.round(center.z).toInt()

        for (radius in 0..12) {
            for (dx in -radius..radius) {
                for (dz in -radius..radius) {
                    if (radius != 0 && kotlin.math.abs(dx) != radius && kotlin.math.abs(dz) != radius) continue
                    val x = centerX + dx
                    val z = centerZ + dz
                    val safe = findSafeSurfaceLocation(world, x, z) ?: continue
                    if (world.worldBorder.isInside(safe)) {
                        return safe
                    }
                }
            }
        }

        return null
    }

    fun resetPlayerData(player: Player) {
        val worlds = repository.findAll().filter { it.owner == player.uniqueId }
        for (world in worlds) {
            deleteWorld(world.uuid)
        }
    }

    /** ワールドをアーカイブから戻す */
    fun unarchiveWorld(worldUuid: UUID): java.util.concurrent.CompletableFuture<Boolean> {
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            plugin.logger.info("World restore rejected because migration is pending: $worldUuid")
            future.complete(false)
            return future
        }
        val operationLease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.RESTORE)
        if (operationLease == null) {
            future.complete(false)
            return future
        }
        future.whenComplete { _, _ -> operationLease.close() }
        val worldData = repository.findByUuid(worldUuid)
        if (worldData == null) {
            future.complete(false)
            return future
        }

        val folderName = getWorldFolderName(worldData)
        val archiveFolder = File(plugin.dataFolder.parentFile.parentFile, "archived_worlds")
        val archivedFile = File(archiveFolder, folderName)
        val targetFile = preferredActiveWorldDirectory(folderName)
        val activeResolution = plugin.worldDirectoryResolver.inspect(folderName)
        if (activeResolution == null || activeResolution.state != WorldDirectoryState.MISSING) {
            plugin.logger.warning(
                "World restore rejected because the active directory state is " +
                        "${activeResolution?.state ?: "UNSAFE"}: $folderName"
            )
            future.complete(false)
            return future
        }

        if (!isSafeArchiveDirectory(archiveFolder, archivedFile)) {
            plugin.logger.warning("World restore rejected because the archived directory is missing or unsafe: $archivedFile")
            future.complete(false)
            return future
        }
        targetFile.parentFile?.mkdirs()
        if (!archivedFile.renameTo(targetFile)) {
            plugin.logger.severe("Failed to move world directory from archive: $folderName")
            future.complete(false)
            return future
        }

        worldData.isArchived = false
        // 期限をリセット
        val initialDays = plugin.config.getLong("default_expiration.initial_days", 90)
        worldData.expireDate = java.time.LocalDate.now().plusDays(initialDays).toString()

        repository.save(worldData)
        future.complete(true)
        return future
    }

    private fun billableCost(cost: Int, billingMode: WorldPointBillingMode): Int {
        return WorldPointBillingPolicy.billableCost(
            cost,
            billingMode,
            MyWorldManagerApi.isWorldPointEconomyEnabled()
        )
    }

    private fun cleanupFailedTemplateWorld(worldFolderName: String, targetFolder: File) {
        cleanupFailedCreatedWorld(worldFolderName, targetFolder)
    }

    private fun cleanupFailedCreatedWorld(worldFolderName: String, targetFolder: File) {
        val loaded = Bukkit.getWorld(NamespacedKey.minecraft(worldFolderName))
        if (loaded != null) {
            plugin.server.unloadWorld(loaded, false)
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            runCatching {
                if (targetFolder.exists()) {
                    targetFolder.deleteRecursively()
                }
            }.onFailure {
                plugin.logger.log(Level.WARNING, "作成失敗後のワールドフォルダ削除に失敗しました: $worldFolderName", it)
            }
        })
    }

    private fun isSafeArchiveDirectory(archiveFolder: File, archivedFile: File): Boolean {
        val archiveRoot = archiveFolder.toPath().toAbsolutePath().normalize()
        val archivedPath = archivedFile.toPath().toAbsolutePath().normalize()
        if (!archivedPath.startsWith(archiveRoot) ||
            !Files.isDirectory(archiveRoot, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(archivedPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return false
        }

        var current = archivedPath
        while (true) {
            if (Files.isSymbolicLink(current)) return false
            if (current == archiveRoot) return true
            current = current.parent ?: return false
        }
    }

    /** ワールドを完全に削除する */
    fun deleteWorld(worldUuid: UUID, caller: CommandSender? = null): java.util.concurrent.CompletableFuture<Boolean> {
        if (repository.findByUuid(worldUuid)?.let(RootWorldProtection::isProtected) == true) {
            plugin.logger.warning("Protected root/admin world: $worldUuid; use registration unlink instead of destructive operations.")
            return CompletableFuture.completedFuture(false)
        }
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            plugin.logger.info("World deletion rejected because migration is pending: $worldUuid")
            future.complete(false)
            return future
        }
        val operationLease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.DELETE)
        if (operationLease == null) {
            future.complete(false)
            return future
        }
        future.whenComplete { _, _ -> operationLease.close() }
        val guardTarget = repository.findByUuid(worldUuid)
        if (guardTarget == null) {
            future.complete(false)
            return future
        }
        val guardRejection =
                MyWorldManagerApi.getWorldDeleteGuards()
                        .firstNotNullOfOrNull { guard -> guard.canDelete(guardTarget, caller) }
        if (guardRejection != null) {
            plugin.logger.info(
                    "World deletion rejected by registered guard for ${guardTarget.uuid}: $guardRejection"
            )
            caller?.sendMessage(guardRejection)
            future.complete(false)
            return future
        }
        unloadWorldAfterEvacuation(worldUuid, false).whenComplete { unloaded, unloadError ->
            if (unloadError != null) {
                plugin.logger.log(Level.SEVERE, "Failed to unload world before deletion: $worldUuid", unloadError)
                future.completeExceptionally(unloadError)
                return@whenComplete
            }
            if (!unloaded) {
                future.complete(false)
                return@whenComplete
            }

            val worldData = repository.findByUuid(worldUuid)
            if (worldData == null) {
                future.complete(false)
                return@whenComplete
            }

            val refundRate = plugin.config.getDouble("critical_settings.refund_percentage", 0.5)
            val refund = if (MyWorldManagerApi.isWorldPointEconomyEnabled()) {
                (worldData.cumulativePoints * refundRate).toInt()
            } else {
                0
            }

            val folderName = getWorldFolderName(worldData)
            val archiveFolder = File(plugin.dataFolder.parentFile.parentFile, "archived_worlds")
            val folder: File? = if (worldData.isArchived) {
                File(archiveFolder, folderName)
            } else {
                when (val resolution = plugin.worldDirectoryResolver.inspect(folderName)) {
                    null -> {
                        future.complete(false)
                        return@whenComplete
                    }
                    else -> when (resolution.state) {
                        WorldDirectoryState.CURRENT,
                        WorldDirectoryState.LEGACY -> resolution.existingPath?.toFile()
                        WorldDirectoryState.MISSING -> null
                        WorldDirectoryState.CONFLICT,
                        WorldDirectoryState.UNSAFE -> {
                            future.complete(false)
                            return@whenComplete
                        }
                    }
                }
            }

            val quarantinedFolder = folder?.takeIf(File::exists)?.let { quarantineWorldDirectory(it, worldUuid) }
            if (folder != null && folder.exists() && quarantinedFolder == null) {
                future.complete(false)
                return@whenComplete
            }

            var refunded = false
            if (refund > 0 && !worldData.deletionRefundApplied) {
                try {
                    playerStatsRepository.adjustWorldPoints(worldData.owner, refund)
                    refunded = true
                    worldData.deletionRefundApplied = true
                    repository.save(worldData)
                } catch (error: Exception) {
                    if (refunded) {
                        runCatching {
                            playerStatsRepository.adjustWorldPoints(worldData.owner, -refund)
                        }.onFailure {
                            plugin.logger.log(
                                Level.SEVERE,
                                "Failed to compensate deletion refund for ${worldData.uuid}",
                                it
                            )
                        }
                    }
                    plugin.logger.log(Level.SEVERE, "Failed to commit deletion refund for ${worldData.uuid}", error)
                    restoreQuarantinedWorldDirectory(quarantinedFolder, folder)
                    future.complete(false)
                    return@whenComplete
                }
            }

            try {
                repository.delete(worldUuid)
            } catch (error: Exception) {
                if (refunded) {
                    runCatching { playerStatsRepository.adjustWorldPoints(worldData.owner, -refund) }
                        .onFailure { plugin.logger.log(Level.SEVERE, "Failed to compensate deletion refund for ${worldData.uuid}", it) }
                    worldData.deletionRefundApplied = false
                    runCatching { repository.save(worldData) }
                        .onFailure { plugin.logger.log(Level.SEVERE, "Failed to restore deletion refund state for ${worldData.uuid}", it) }
                }
                restoreQuarantinedWorldDirectory(quarantinedFolder, folder)
                plugin.logger.log(Level.SEVERE, "Failed to delete world metadata for ${worldData.uuid}", error)
                future.complete(false)
                return@whenComplete
            }
            removeQuarantinedWorldDirectory(quarantinedFolder)
            runCatching { reduceOwnerSlotOnDeleteIfEnabled(worldData.owner) }
                .onFailure { plugin.logger.log(Level.SEVERE, "Failed to reduce owner slot after deleting ${worldData.uuid}", it) }
            runCatching {
                Bukkit.getPluginManager().callEvent(
                    MwmWorldDeletedEvent(
                            worldUuid = worldUuid,
                            worldName = folderName,
                            ownerUuid = worldData.owner,
                            participantUuids = (worldData.members + worldData.moderators + worldData.owner).toSet(),
                            refundPoints = refund,
                            wasArchived = worldData.isArchived
                    )
                )
            }.onFailure { plugin.logger.log(Level.SEVERE, "World deletion event failed for ${worldData.uuid}", it) }
            runCatching {
                plugin.macroManager.execute(
                    "on_world_delete",
                    mapOf("world_uuid" to worldUuid.toString())
                )
            }.onFailure { plugin.logger.log(Level.SEVERE, "World deletion macro failed for ${worldData.uuid}", it) }
            future.complete(true)
        }
        return future
    }

    fun deleteWorldForMaintenance(
        worldUuid: UUID,
        lease: WorldOperationLease? = null,
    ): java.util.concurrent.CompletableFuture<Boolean> {
        if (repository.findByUuid(worldUuid)?.let(RootWorldProtection::isProtected) == true) return CompletableFuture.completedFuture(false)
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            plugin.logger.info("Maintenance deletion rejected because migration is pending: $worldUuid")
            future.complete(false)
            return future
        }
        val operationLease = if (lease != null) {
            // Maintenance deletion may share the archive lease held by Chanpon,
            // or use its own DELETE lease.  Reject unrelated leases so a caller
            // cannot accidentally authorize destructive deletion with a BACKUP,
            // LOAD, or another non-destructive operation lease.
            if (
                lease.worldUuid != worldUuid ||
                lease.operation !in setOf(WorldOperation.ARCHIVE, WorldOperation.DELETE) ||
                !MyWorldManagerApi.isWorldOperationLeaseActive(lease)
            ) {
                future.complete(false)
                return future
            }
            lease
        } else {
            MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.DELETE)
                ?: run {
                    future.complete(false)
                    return future
                }
        }
        if (operationLease !== lease) {
            future.whenComplete { _, _ -> operationLease.close() }
        }
        unloadWorldAfterEvacuation(worldUuid, false).whenComplete { unloaded, unloadError ->
            if (unloadError != null) {
                plugin.logger.log(Level.SEVERE, "Failed to unload world before deletion: $worldUuid", unloadError)
                future.completeExceptionally(unloadError)
                return@whenComplete
            }
            if (!unloaded) {
                future.complete(false)
                return@whenComplete
            }

            val worldData = repository.findByUuid(worldUuid)
            if (worldData == null) {
                future.complete(false)
                return@whenComplete
            }

            val folderName = getWorldFolderName(worldData)
            val archiveFolder = File(plugin.dataFolder.parentFile.parentFile, "archived_worlds")
            val folder = if (worldData.isArchived) {
                File(archiveFolder, folderName)
            } else {
                resolveExistingWorldDirectory(folderName) ?: run {
                    future.complete(false)
                    return@whenComplete
                }
            }

            val quarantinedFolder = folder.takeIf(File::exists)?.let { quarantineWorldDirectory(it, worldUuid) }
            if (folder.exists() && quarantinedFolder == null) {
                future.complete(false)
                return@whenComplete
            }

            try {
                repository.delete(worldUuid)
            } catch (error: Exception) {
                restoreQuarantinedWorldDirectory(quarantinedFolder, folder)
                plugin.logger.log(Level.SEVERE, "Failed to delete world metadata for maintenance deletion ${worldData.uuid}", error)
                future.complete(false)
                return@whenComplete
            }
            removeQuarantinedWorldDirectory(quarantinedFolder)
            runCatching { reduceOwnerSlotOnDeleteIfEnabled(worldData.owner) }
                .onFailure { plugin.logger.log(Level.SEVERE, "Failed to reduce owner slot after deleting ${worldData.uuid}", it) }
            runCatching {
                Bukkit.getPluginManager().callEvent(
                    MwmWorldDeletedEvent(
                            worldUuid = worldUuid,
                            worldName = folderName,
                            ownerUuid = worldData.owner,
                            participantUuids = (worldData.members + worldData.moderators + worldData.owner).toSet(),
                            refundPoints = 0,
                            wasArchived = worldData.isArchived
                    )
                )
            }.onFailure { plugin.logger.log(Level.SEVERE, "World deletion event failed for ${worldData.uuid}", it) }
            runCatching {
                plugin.macroManager.execute(
                    "on_world_delete",
                    mapOf("world_uuid" to worldUuid.toString())
                )
            }.onFailure { plugin.logger.log(Level.SEVERE, "World deletion macro failed for ${worldData.uuid}", it) }
            future.complete(true)
        }
        return future
    }

    private fun quarantineWorldDirectory(folder: File, worldUuid: UUID): File? {
        val parent = folder.parentFile ?: return null
        val quarantine = File(parent, ".${folder.name}.delete-$worldUuid-${System.nanoTime()}")
        return quarantine.takeIf { folder.renameTo(it) }
    }

    private fun restoreQuarantinedWorldDirectory(quarantined: File?, original: File?) {
        if (quarantined == null || original == null || !quarantined.exists()) return
        if (original.exists() || !quarantined.renameTo(original)) {
            plugin.logger.severe("Failed to restore quarantined world directory: $quarantined -> $original")
        }
    }

    private fun removeQuarantinedWorldDirectory(quarantined: File?) {
        if (quarantined != null && quarantined.exists() && !quarantined.deleteRecursively()) {
            plugin.logger.warning("Deleted world metadata but could not remove quarantined directory: $quarantined")
        }
    }

    private fun reduceOwnerSlotOnDeleteIfEnabled(ownerUuid: UUID) {
        if (!MyWorldManagerApi.isWorldSlotSystemEnabled()) {
            return
        }
        if (!WorldRuntimePolicies.reduceOwnerSlotOnDelete(plugin.config)) {
            return
        }

        val ownerStats = playerStatsRepository.findByUuid(ownerUuid)
        if (ownerStats.unlockedWorldSlot <= 0) {
            return
        }

        ownerStats.unlockedWorldSlot--
        playerStatsRepository.save(ownerStats)
    }

    /** ワールドをアーカイブする */
    fun archiveWorld(
            worldUuid: UUID,
            isAutomaticTransition: Boolean = false
    ): java.util.concurrent.CompletableFuture<Boolean> {
        if (repository.findByUuid(worldUuid)?.let(RootWorldProtection::isProtected) == true) return CompletableFuture.completedFuture(false)
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        if (plugin.worldMigrationService.isPending(worldUuid)) {
            plugin.logger.info("World archive rejected because migration is pending: $worldUuid")
            future.complete(false)
            return future
        }
        val operationLease = MyWorldManagerApi.tryAcquireWorldOperation(worldUuid, WorldOperation.ARCHIVE)
        if (operationLease == null) {
            future.complete(false)
            return future
        }
        future.whenComplete { _, _ -> operationLease.close() }
        val worldData = repository.findByUuid(worldUuid)
        if (worldData == null) {
            future.complete(false)
            return future
        }

        unloadWorldAfterEvacuation(worldUuid, true).whenComplete { unloaded, unloadError ->
            if (unloadError != null) {
                plugin.logger.log(Level.SEVERE, "Failed to unload world before archive: $worldUuid", unloadError)
                future.completeExceptionally(unloadError)
                return@whenComplete
            }
            if (!unloaded) {
                future.complete(false)
                return@whenComplete
            }

            val folderName = getWorldFolderName(worldData)
            val archiveFolder = File(plugin.dataFolder.parentFile.parentFile, "archived_worlds")
            if (!archiveFolder.exists()) archiveFolder.mkdirs()

            val sourceFile = resolveExistingWorldDirectory(folderName) ?: run {
                future.complete(false)
                return@whenComplete
            }
            val targetFile = File(archiveFolder, folderName)

            if (sourceFile.exists() && !sourceFile.renameTo(targetFile)) {
                plugin.logger.severe("Failed to move world directory to archive: $folderName")
                future.complete(false)
                return@whenComplete
            }

            try {
                worldData.isArchived = true
                worldData.archivedAt = java.time.LocalDate.now().toString()
                worldData.archiveTransitionType = if (isAutomaticTransition) "AUTO" else "MANUAL"
                repository.save(worldData)
            } catch (error: Exception) {
                if (targetFile.exists() && !targetFile.renameTo(sourceFile)) {
                    plugin.logger.severe("Failed to restore world directory after archive metadata failure: $folderName")
                }
                plugin.logger.log(Level.SEVERE, "Failed to save archive metadata for $worldUuid", error)
                future.complete(false)
                return@whenComplete
            }
            future.complete(true)
        }
        return future
    }

    /** ワールドを変換する */
    fun convertWorld(
            world: org.bukkit.World,
            owner: UUID,
            mode: me.awabi2048.myworldmanager.service.WorldService.ConversionMode
    ): java.util.concurrent.CompletableFuture<UUID?> {
        return convertWorldDetailed(world, owner, mode).thenApply { it.uuid }
    }

    fun convertWorldDetailed(
        world: org.bukkit.World, owner: UUID, mode: ConversionMode
    ): CompletableFuture<WorldConversionResult> {
        val future = CompletableFuture<WorldConversionResult>()
        val action = Runnable {
            try { future.complete(WorldConversionService(plugin).convert(world, owner, mode)) }
            catch (error: Exception) {
                plugin.logger.log(Level.SEVERE, "World conversion dispatch failed", error)
                future.complete(WorldConversionResult(reason = "変換処理に失敗しました。コンソールを確認してください。"))
            }
        }
        if (Bukkit.isPrimaryThread()) action.run()
        else try { Bukkit.getScheduler().runTask(plugin, action) }
        catch (error: Exception) { future.complete(WorldConversionResult(reason = "変換処理を開始できませんでした。")) }
        return future
    }

    /** ワールドをエクスポートする */
    fun exportWorld(worldUuid: UUID): java.util.concurrent.CompletableFuture<java.io.File?> {
        val future = java.util.concurrent.CompletableFuture<java.io.File?>()
        // 簡易実装
        future.complete(null)
        return future
    }

    /** アナウンスメッセージをプレイヤーに送信する */
    fun sendAnnouncementMessage(
            player: Player,
            worldData: me.awabi2048.myworldmanager.model.WorldData
    ) {
        for (message in worldData.announcementMessages) {
            player.sendMessage(me.awabi2048.myworldmanager.util.ColorConverter.toComponent(message))
        }
    }

    /** テンプレートワールドのチャンクを事前読み込みする */
    fun preloadTemplateChunks() {
        // 簡易実装
    }

    /** 日次のデータ更新処理を行う */
    fun updateDailyData(): Map<String, Int> {
        val worlds = repository.findAll()
        var updatedCount = 0
        var archivedCount = 0

        val today = java.time.LocalDate.now()
        val dateFormatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")

        for (worldData in worlds) {
            if (plugin.worldMigrationService.isPending(worldData.uuid)) {
                plugin.logger.warning("Skipping daily maintenance for migration-pending world: ${worldData.uuid}")
                continue
            }
            // 訪問者統計の更新
            val visitors = worldData.recentVisitors
            // サイズ調整（足りない場合は0で埋める、多すぎる場合は切り詰める）
            while (visitors.size < 7) visitors.add(0, 0)
            if (visitors.size > 7) {
                val sub = visitors.subList(visitors.size - 7, visitors.size)
                visitors.clear()
                visitors.addAll(sub)
            }

            // 6 -> 破棄, 5 -> 6, ..., 0 -> 1
            for (i in 6 downTo 1) {
                visitors[i] = visitors[i - 1]
            }
            // 今日のカウントをリセット
            visitors[0] = 0

            repository.save(worldData)
            updatedCount++

            // 期限切れワールドのアーカイブ（訪問統計等の日次処理とは独立して抑止可能）
            if (WorldRuntimePolicies.isExpirationArchiveEnabled() && !worldData.isArchived && !RootWorldProtection.isProtected(worldData)) {
                try {
                    val expireDate = java.time.LocalDate.parse(worldData.expireDate, dateFormatter)
                    if (expireDate.isBefore(today)) {
                        archiveWorld(worldData.uuid, true)
                        archivedCount++
                    }
                } catch (e: Exception) {
                    plugin.logger.warning("Failed to parse expireDate for world ${worldData.uuid}: ${worldData.expireDate}")
                }
            }
        }

        // マクロ実行
        plugin.macroManager.execute("on_daily_maintenance", emptyMap())

        Bukkit.getPluginManager().callEvent(
                MwmDailyMaintenanceCompletedEvent(
                        executedDate = today,
                        updatedCount = updatedCount,
                        archivedCount = archivedCount,
                        totalWorlds = worlds.size
                )
        )

        return mapOf(
            "updated" to updatedCount,
            "archived" to archivedCount
        )
    }

    /** 避難先ロケーションを取得する ロビーワールドが見つからない場合はメインワールドのスポーン地点 */
    fun getEvacuationLocation(): Location {
        MyWorldManagerApi.getEvacuationLocationOverride()?.let { return it }

        val lobbyName = plugin.config.getString("lobby_world_name", "world")
        var lobby = Bukkit.getWorld(lobbyName!!)
        if (lobby == null) {
            lobby = Bukkit.getWorlds().firstOrNull()
        }
        return lobby?.spawnLocation ?: Bukkit.getWorlds()[0].spawnLocation
    }

    private companion object {
        /**
         * 非同期テレポートフォールバックの完了待ち上限です。Chiyogamiのワールド別
         * スレッドで完了コールバックが戻らない場合でも、Leaseが永久に滞留して
         * 以降のワープ要求を阻塞ないよう、失敗として閉じます。
         */
        const val WARP_ASYNC_TELEPORT_TIMEOUT_SECONDS: Long = 10L
    }
}
