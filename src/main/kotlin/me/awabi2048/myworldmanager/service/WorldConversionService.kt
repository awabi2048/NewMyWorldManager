package me.awabi2048.myworldmanager.service

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.Properties
import java.util.logging.Level
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.api.MyWorldManagerApi
import me.awabi2048.myworldmanager.api.service.WorldOperation
import me.awabi2048.myworldmanager.model.*
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World


data class WorldConversionResult(val uuid: UUID? = null, val reason: String? = null)

/** Runs on the primary thread. Admin registration never saves or alters the external world. */
class WorldConversionService(private val plugin: MyWorldManager) {
    fun convert(world: World, owner: UUID, mode: WorldService.ConversionMode): WorldConversionResult {
        val repository = plugin.worldConfigRepository
        try {
            check(Bukkit.isPrimaryThread()) { "変換はサーバーのメインスレッドで実行してください。" }
            check(Bukkit.getWorld(world.uid) === world) { "対象ワールドは既にアンロードされています。" }
            check(repository.findAll().none {
                it.worldKey == world.key.toString() || it.customWorldName == world.name ||
                    (it.customWorldName == null && it.worldKey.substringAfter(':') == world.name)
            }) { "このワールドは既にMWMへ登録されています。登録データの確認・修復を行ってください。" }
            check(repository.quarantinedWorlds().none {
                it.worldKey == world.key.toString() || it.customWorldName == world.name
            }) { "このワールドの登録データは移行待ちです。先に移行状態を確認してください。" }
            val id = UUID.randomUUID()
            val lease = MyWorldManagerApi.tryAcquireWorldOperation(id, WorldOperation.CREATE)
                ?: error("別の操作が実行中です。")
            lease.use {
                return if (mode == WorldService.ConversionMode.ADMIN) {
                    repository.save(metadata(world, owner, id, WorldConversionMode.ADMIN, world.key.toString()))
                    plugin.logger.info("[WorldConversion] ADMIN registered ${world.name} key=${world.key} uuid=$id owner=$owner")
                    WorldConversionResult(id)
                } else convertNormal(world, owner, id)
            }
        } catch (error: Exception) {
            plugin.logger.log(Level.WARNING, "[WorldConversion] $mode failed: world=${world.name} key=${world.key} owner=$owner", error)
            return WorldConversionResult(reason = error.message ?: "予期しないエラーです。コンソールを確認してください。")
        }
    }

    internal fun metadata(world: World, owner: UUID, id: UUID, mode: WorldConversionMode, key: String): WorldData {
        val admin = mode == WorldConversionMode.ADMIN
        val spawn = world.spawnLocation.clone()
        return WorldData(
            uuid = id, dimension = ManagedDimension.fromBukkit(world.environment),
            name = world.name, description = "", icon = Material.GRASS_BLOCK,
            sourceWorld = "CONVERT", expireDate = if (admin) "2999-12-31" else
                java.time.LocalDate.now().plusDays(plugin.config.getLong("default_expiration.initial_days", 90).coerceAtLeast(1)).toString(),
            owner = owner, publishLevel = if (admin) PublishLevel.PUBLIC else PublishLevel.PRIVATE,
            spawnPosGuest = spawn.clone(), spawnPosMember = spawn.clone(),
            borderExpansionLevel = if (admin) -1 else 0,
            borderCenterPos = if (admin) null else spawn.clone().also { it.x = spawn.blockX.toDouble(); it.z = spawn.blockZ.toDouble() },
            customWorldName = if (admin) world.name else null, worldKey = key,
            notificationEnabled = !admin, conversionMode = mode,
        )
    }

    private fun convertNormal(world: World, owner: UUID, id: UUID): WorldConversionResult {
        check(!RootWorldProtection.isRoot(world)) { "ルートワールドはnormal変換できません。adminモードで登録してください。" }
        check(world.name != plugin.config.getString("lobby_world_name", "world")) { "退避先ワールドはnormal変換できません。" }
        // Do not silently remove a foreign plugin's registration or guess at its versioned API.
        check(Bukkit.getPluginManager().getPlugin("Multiverse-Core")?.isEnabled != true) {
            "Multiverse-Core稼働中のnormal変換には対応していません。adminモードを使用するか、バックアップ後にMultiverseの登録を解除し、停止してから実行してください。"
        }
        // Disabled plugins still reload their saved registrations at the next restart.
        for (folder in listOf("Multiverse-Core", "multiverse-core")) {
            val file = java.io.File(plugin.dataFolder.parentFile, "$folder/worlds.yml")
            if (!file.isFile) continue
            val config = org.bukkit.configuration.file.YamlConfiguration().apply { load(file) }
            val worlds = config.getConfigurationSection("worlds")
                ?: error("Multiverseの保存済み登録を判定できません。adminモードを使用してください。")
            check(world.name !in worlds.getKeys(false) && world.key.toString() !in worlds.getKeys(false)) {
                "Multiverseに保存済みの登録が残っています。登録を解除してからnormal変換してください。"
            }
        }
        check(world.generator == null && world.biomeProvider == null) { "独自ジェネレーター／バイオームプロバイダーのワールドはadminモードを使用してください。" }
        val key = NamespacedKey.minecraft("my_world.$id")
        val source = world.worldFolder.toPath().toAbsolutePath().normalize()
        val target = plugin.worldDirectoryResolver.creationDirectory(key).toAbsolutePath().normalize()
        val container = Bukkit.getWorldContainer().toPath().toRealPath()
        check(source.startsWith(container) && target.startsWith(container) && source != target &&
            !target.startsWith(source) && !source.startsWith(target)) { "変換元または変換先が安全な配置ではありません。" }
        requireSafePath(source, container)
        requireSafePath(target, container)
        check(Files.isRegularFile(source.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) { "level.datを確認できません。" }
        check(!Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Bukkit.getWorld(key) == null) { "変換先が既に存在します。" }
        // Build/validate all metadata before teleporting anyone or unloading the source.
        val data = metadata(world, owner, id, WorldConversionMode.NORMAL, key.toString())
        val originalKey = world.key
        check(plugin.worldDirectoryResolver.creationDirectory(originalKey).toAbsolutePath().normalize() == source) { "元ワールドの配置が現行Paper形式ではありません。adminモードを使用してください。" }
        val originalName = world.name
        val originalUid = world.uid
        val originalSeed = world.seed
        val oldSpawn = world.spawnLocation.clone()
        val evacuation = plugin.worldService.getEvacuationLocation()
        check(evacuation.world != null && evacuation.world != world) { "別ワールドの退避先を用意してください。" }
        val journal = plugin.dataFolder.toPath().resolve("conversion-journals/$id.properties")
        Files.createDirectories(journal.parent)
        val record = Properties().apply {
            setProperty("source", source.toString()); setProperty("target", target.toString())
            setProperty("original_name", originalName); setProperty("original_key", world.key.toString())
            setProperty("mwm_uuid", id.toString())
        }
        fun stage(value: String) {
            record.setProperty("stage", value)
            val temporary = journal.resolveSibling("$id.properties.tmp")
            Files.newOutputStream(temporary).use { record.store(it, "MWM normal conversion recovery record; never delete world directories automatically") }
            java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
            try {
                Files.move(temporary, journal, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, journal, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        stage("PREPARED")
        for (player in world.players.toList()) check(player.teleport(evacuation)) { "プレイヤーを退避できませんでした。" }
        check(world.players.isEmpty()) { "対象ワールドにプレイヤーが残っています。" }
        world.save()
        check(Bukkit.unloadWorld(world, true)) { "ワールドをアンロードできませんでした。" }
        var moved = false
        var registered = false
        try {
            stage("UNLOADED")
            Files.createDirectories(target.parent)
            check(Files.getFileStore(source) == Files.getFileStore(target.parent)) { "異なるドライブへの移動には対応していません。" }
            Files.move(source, target)
            moved = true
            stage("MOVED")
            val converted = Bukkit.createWorld(plugin.managedWorldCreatorFactory.create(key, data.dimension))
                ?: error("移行先のワールドをロードできませんでした。")
            check(converted.uid == originalUid && converted.worldFolder.toPath().toAbsolutePath().normalize() == target) {
                "ロードされたワールドが変換先と一致しません。"
            }
            data.spawnPosMember = org.bukkit.Location(converted, oldSpawn.x, oldSpawn.y, oldSpawn.z, oldSpawn.yaw, oldSpawn.pitch)
            data.spawnPosGuest = data.spawnPosMember?.clone()
            data.borderCenterPos = data.borderCenterPos?.also { it.world = converted }
            plugin.worldConfigRepository.save(data)
            registered = true
            plugin.worldEnvironmentService.applyAll(converted, data)
            stage("COMMITTED")
            plugin.logger.info("[WorldConversion] NORMAL committed $originalName -> $key uuid=$id recovery=$journal")
            return WorldConversionResult(id)
        } catch (error: Exception) {
            if (registered) {
                // Metadata + world already form a valid new registration. Never undo a published world.
                plugin.logger.log(Level.SEVERE, "[WorldConversion] Registration committed but finalization failed: $id; $journal", error)
                return WorldConversionResult(id, "登録は完了しましたが、設定の適用または復旧記録の更新に失敗しました。コンソールを確認してください。")
            }
            val loaded = Bukkit.getWorld(key)
            val canRestore = loaded == null || (loaded.players.isEmpty() && Bukkit.unloadWorld(loaded, true))
            if (moved && canRestore && !Files.exists(source)) {
                runCatching { Files.move(target, source); moved = false }
                    .onFailure { error.addSuppressed(it) }
            }
            var restored = !moved
            if (!moved && Bukkit.getWorld(originalUid) == null) {
                runCatching {
                    val original = Bukkit.createWorld(plugin.managedWorldCreatorFactory.conversionRollback(originalKey, data.dimension, originalSeed))
                    check(original?.uid == originalUid) { "元ワールドの再ロードを確認できませんでした。" }
                }.onFailure { restored = false; error.addSuppressed(it) }
            }
            runCatching { stage(if (restored) "ROLLED_BACK" else "RECOVERY_REQUIRED") }.onFailure { error.addSuppressed(it) }
            throw IllegalStateException("normal変換に失敗しました。復旧記録: $journal。元／移行先フォルダーを削除しないでください。", error)
        }
    }

    private fun requireSafePath(path: Path, container: Path) {
        var current: Path? = path
        while (current != null && current != container) {
            check(!Files.isSymbolicLink(current)) { "シンボリックリンクを含む保存先には変換できません。" }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                check(current.toRealPath().startsWith(container)) { "実際の保存先がサーバーのワールド保存領域外です。" }
            }
            current = current.parent
        }
    }
}
