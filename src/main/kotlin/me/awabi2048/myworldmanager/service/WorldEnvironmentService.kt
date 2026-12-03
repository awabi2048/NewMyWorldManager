package me.awabi2048.myworldmanager.service

import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.api.MyWorldManagerApi
import me.awabi2048.myworldmanager.api.service.ApiWorldEnvironmentService
import me.awabi2048.myworldmanager.model.WorldData
import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.GameMode
import org.bukkit.GameRules
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import java.util.UUID

class WorldEnvironmentService(private val plugin: MyWorldManager) : ApiWorldEnvironmentService {

    private val gravityKey = NamespacedKey("myworldmanager", "env_gravity")
    private val scaleKey = NamespacedKey("myworldmanager", "env_scale")

    override fun applyAll(worldUuid: UUID): Boolean {
        val worldData = plugin.worldConfigRepository.findByUuid(worldUuid) ?: return false
        if (worldData.isAdminManaged) return false
        val world = resolveWorld(worldData) ?: return false
        return applyAll(world, worldData)
    }

    fun applyAll(world: World): Boolean {
        val worldData = plugin.worldConfigRepository.findByWorldName(world.name) ?: return false
        if (worldData.isAdminManaged) return false
        return applyAll(world, worldData)
    }

    fun applyAll(world: World, worldData: WorldData): Boolean {
        if (worldData.isAdminManaged) return true
        applyWeather(world, worldData)
        applyTime(world, worldData)
        applyAttributes(world, worldData)
        applyFlight(world, worldData)
        applyWorldSettings(world, worldData)
        return true
    }

    override fun applyWeather(worldUuid: UUID): Boolean {
        val worldData = plugin.worldConfigRepository.findByUuid(worldUuid) ?: return false
        if (worldData.isAdminManaged) return false
        val world = resolveWorld(worldData) ?: return false
        applyWeather(world, worldData)
        return true
    }

    fun applyWeather(world: World): Boolean {
        val worldData = plugin.worldConfigRepository.findByWorldName(world.name) ?: return false
        if (worldData.isAdminManaged) return false
        applyWeather(world, worldData)
        return true
    }

    override fun applyTime(worldUuid: UUID): Boolean {
        val worldData = plugin.worldConfigRepository.findByUuid(worldUuid) ?: return false
        if (worldData.isAdminManaged) return false
        val world = resolveWorld(worldData) ?: return false
        applyTime(world, worldData)
        return true
    }

    fun applyTime(world: World): Boolean {
        val worldData = plugin.worldConfigRepository.findByWorldName(world.name) ?: return false
        if (worldData.isAdminManaged) return false
        applyTime(world, worldData)
        return true
    }

    override fun applyAttributes(worldUuid: UUID): Boolean {
        val worldData = plugin.worldConfigRepository.findByUuid(worldUuid) ?: return false
        if (worldData.isAdminManaged) return false
        val world = resolveWorld(worldData) ?: return false
        applyAttributes(world, worldData)
        return true
    }

    override fun applyFlight(worldUuid: UUID): Boolean {
        val worldData = plugin.worldConfigRepository.findByUuid(worldUuid) ?: return false
        if (worldData.isAdminManaged) return false
        val world = resolveWorld(worldData) ?: return false
        applyFlight(world, worldData)
        return true
    }

    fun resetAttributes(entity: Entity) {
        if (entity !is LivingEntity) return
        // 自キーのmodifierのみ除去し、他システム（カスタムMOBやガリバー系等）が設定したbaseValueは維持する。
        entity.getAttribute(Attribute.GRAVITY)?.let { attr ->
            attr.modifiers.filter { it.key == gravityKey }.forEach { attr.removeModifier(it.key) }
        }
        clearScaleModifier(entity)
    }

    fun applyAttributes(entity: Entity, worldName: String) {
        if (entity !is LivingEntity) return
        val worldData = plugin.worldConfigRepository.findByWorldName(worldName) ?: return
        if (worldData.isAdminManaged) return
        // 重力はワールド物理として全LivingEntityへ適用する。
        applyGravity(entity, worldData.gravityValue)
        if (entity is Player) {
            // scaleの環境設定はプレイヤー専用。Mob等の固有サイズを環境設定で上書きしない。
            applyScale(entity, worldData.fixedScale)
        } else {
            // 旧実装が残した自キーmodifierだけを掃除し、エンティティ固有のbaseValueは変更しない。
            clearScaleModifier(entity)
        }
    }

    fun applyFlight(player: Player, worldName: String): Boolean {
        val worldData = plugin.worldConfigRepository.findByWorldName(worldName) ?: return false
        if (worldData.isAdminManaged) return false
        MyWorldManagerApi.syncWorldPlayerState(player, worldData)
        return true
    }

    fun computeFlightAllowed(player: Player, worldName: String): Boolean? {
        if (player.gameMode == GameMode.CREATIVE || player.gameMode == GameMode.SPECTATOR) return true
        return plugin.worldConfigRepository.findByWorldName(worldName)?.takeUnless { it.isAdminManaged }?.allowFlight
    }

    private fun applyWeather(world: World, worldData: WorldData) {
        val weather = worldData.fixedWeather
        if (weather == null) {
            world.setGameRule(GameRules.ADVANCE_WEATHER, true)
            world.weatherDuration = 0
            world.thunderDuration = 0
            return
        }

        // 天候固定はイベントキャンセルではなく、バニラの天候進行停止と明示適用で成立させる。
        world.setGameRule(GameRules.ADVANCE_WEATHER, false)
        when (weather) {
            "CLEAR" -> {
                world.setStorm(false)
                world.setThundering(false)
                world.weatherDuration = Int.MAX_VALUE
            }
            "RAIN" -> {
                world.setStorm(true)
                world.setThundering(false)
                world.weatherDuration = Int.MAX_VALUE
                world.thunderDuration = 0
            }
            "THUNDER" -> {
                world.setStorm(true)
                world.setThundering(true)
                world.weatherDuration = Int.MAX_VALUE
                world.thunderDuration = Int.MAX_VALUE
            }
        }
    }

    private fun applyTime(world: World, worldData: WorldData) {
        val fixedTime = worldData.fixedTime
        if (fixedTime != null) {
            world.time = fixedTime
            world.setGameRule(GameRules.ADVANCE_TIME, false)
        } else {
            world.setGameRule(GameRules.ADVANCE_TIME, true)
        }
    }

    private fun applyAttributes(world: World, worldData: WorldData) {
        world.entities.forEach { entity ->
            if (entity !is LivingEntity) return@forEach

            // 重力はワールド物理として全LivingEntityへ適用する。
            applyGravity(entity, worldData.gravityValue)
            if (entity is Player) {
                // scaleの環境設定はプレイヤー専用。既存MobのSCALEには触れない。
                applyScale(entity, worldData.fixedScale)
            } else {
                // 旧バージョン由来の環境scaleだけを除去し、固有のbaseValueを保持する。
                clearScaleModifier(entity)
            }
        }
    }

    private fun applyFlight(world: World, worldData: WorldData) {
        world.players.forEach { player -> MyWorldManagerApi.syncWorldPlayerState(player, worldData) }
    }

    private fun applyWorldSettings(world: World, worldData: WorldData) {
        if (worldData.sourceWorld == "CONVERT" && !world.name.startsWith("my_world.")) return
        val center = worldData.borderCenterPos
        if (center != null) {
            world.worldBorder.setCenter(center.x, center.z)
        }
        val restoredBorderSize = worldData.latestBorderExpansionRecord()?.newSize
            ?: worldData.borderExpansionLevel.takeIf { it >= 0 }?.let { level ->
                Math.scalb(plugin.config.getDouble("expansion.initial_size", 500.0), level)
            }
        if (restoredBorderSize != null && restoredBorderSize > 0.0) {
            world.worldBorder.size = restoredBorderSize
        }
        world.difficulty = Difficulty.PEACEFUL
        world.setGameRule(GameRules.SPAWN_MOBS, false)
    }

    private fun applyGravity(entity: LivingEntity, gravity: Double?) {
        val attr = entity.getAttribute(Attribute.GRAVITY) ?: return
        attr.modifiers.filter { it.key == gravityKey }.forEach { attr.removeModifier(it.key) }
        // baseValueは他システムの初期値を維持し、環境差分だけをmodifierで表現する。
        if (gravity != null && gravity != DEFAULT_GRAVITY) {
            attr.addModifier(AttributeModifier(gravityKey, gravity - DEFAULT_GRAVITY, AttributeModifier.Operation.ADD_NUMBER))
        }
    }

    private fun applyScale(entity: LivingEntity, scale: Double?) {
        val attr = entity.getAttribute(Attribute.SCALE) ?: return
        clearScaleModifier(entity)
        // baseValueは他システムの初期値を維持し、環境scaleだけをmodifierで合成する。
        // ADD_SCALAR(scale - 1) により、baseValue × 環境scaleとして適用される。
        if (scale != null && scale != DEFAULT_SCALE) {
            attr.addModifier(AttributeModifier(scaleKey, scale - DEFAULT_SCALE, AttributeModifier.Operation.ADD_SCALAR))
        }
    }

    private fun clearScaleModifier(entity: LivingEntity) {
        entity.getAttribute(Attribute.SCALE)?.let { attr ->
            attr.modifiers.filter { it.key == scaleKey }.forEach { attr.removeModifier(it.key) }
        }
    }

    private fun resolveWorld(worldData: WorldData): World? {
        return Bukkit.getWorld(plugin.worldService.getWorldFolderName(worldData))
    }

    companion object {
        private const val DEFAULT_GRAVITY = 0.08
        private const val DEFAULT_SCALE = 1.0
    }
}
