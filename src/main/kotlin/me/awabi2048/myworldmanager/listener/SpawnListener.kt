package me.awabi2048.myworldmanager.listener

import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** MWMの保存スポーンを死亡元ワールドに基づいて適用する。 */
class SpawnListener(
    private val repository: WorldConfigRepository,
    private val fallbackWorlds: () -> List<World> = { Bukkit.getWorlds().take(1) },
    private val warn: (String) -> Unit = { Bukkit.getLogger().warning("[MyWorldManager] $it") }
) : Listener {
    private val deathWorlds = mutableMapOf<UUID, World>()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onDeath(event: PlayerDeathEvent) {
        deathWorlds[event.entity.uniqueId] = event.entity.world
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        deathWorlds.remove(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onRespawn(event: PlayerRespawnEvent) {
        val player = event.player
        val deathWorld = deathWorlds.remove(player.uniqueId)
        // エンド帰還は死亡ではないため、通常の帰還先を維持する。
        if (event.respawnReason == PlayerRespawnEvent.RespawnReason.END_PORTAL) return
        val selected = event.respawnLocation
        val origin = deathWorld ?: player.world
        val originData = repository.findByWorldName(origin.name)
        val world = if (originData != null) origin else selected.world ?: return
        val data = originData ?: repository.findByWorldName(world.name) ?: return
        // ベッド・アンカーが使用可能で、復活先ワールドのボーダーに
        // 収まる場合はサーバーが選んだ復活位置をそのまま優先する。
        // 別ワールドに登録されたベッド・アンカーも同じ条件で扱う。
        if ((event.isBedSpawn || event.isAnchorSpawn) && !event.isMissingRespawnBlock &&
            selected.world?.let { RespawnBorderSafety.isValid(selected, it) } == true) return
        val isMember = player.uniqueId == data.owner ||
            player.uniqueId in data.members || player.uniqueId in data.moderators
        val configured = if (isMember) data.spawnPosMember else data.spawnPosGuest
        val requested = RespawnLocationResolver.resolve(configured, world)?.apply { this.world = world }
            ?: selected.takeIf { it.world?.uid == world.uid }
            ?: world.spawnLocation
        val safe = RespawnBorderSafety.resolve(requested, world)
            ?: fallbackWorlds().asSequence().filter { it.uid != world.uid }
                .mapNotNull { RespawnBorderSafety.resolve(it.spawnLocation, it) }.firstOrNull()
        if (safe != null) {
            event.respawnLocation = safe
            if (safe.world?.uid != world.uid || safe.distanceSquaredIfSameWorld(requested) > 0.001) {
                warn("Respawn corrected for ${player.uniqueId}: ${world.name} -> ${safe.world?.name} (${safe.x}, ${safe.y}, ${safe.z})")
            }
        } else {
            // 極端に狭いボーダーや全域が奈落の場合にも、ボーダー外の座標へは戻さない。
            val center = world.worldBorder.center
            event.respawnLocation = Location(world, center.x,
                requested.y.takeIf { it.isFinite() }?.coerceIn(world.minHeight + 1.0, world.maxHeight - 2.0)
                    ?: (world.minHeight + 1.0), center.z)
            warn("No safe respawn surface found in ${world.name}; inspect its spawn and border settings immediately")
        }
    }

    private fun Location.distanceSquaredIfSameWorld(other: Location): Double =
        if (world?.uid == other.world?.uid) distanceSquared(other) else Double.POSITIVE_INFINITY
}

internal object RespawnLocationResolver {
    fun resolve(configured: Location?, managedWorld: World): Location? {
        if (configured == null) return null
        if (!configured.x.isFinite() || !configured.y.isFinite() || !configured.z.isFinite() ||
            !configured.yaw.isFinite() || !configured.pitch.isFinite()) return null
        val savedWorld = runCatching { configured.world }.getOrNull()
        return configured.clone().also { it.world = savedWorld ?: managedWorld }
    }
}

internal object RespawnBorderSafety {
    fun isValid(location: Location, world: World): Boolean =
        inside(location, world) && location.y >= world.minHeight + 1 && location.y < world.maxHeight - 1 &&
            location.yaw.isFinite() && location.pitch.isFinite()

    fun resolve(requested: Location, world: World): Location? {
        if (isValid(requested, world)) return requested.clone()
        val spawn = world.spawnLocation
        // 保存スポーンがボーダー外の場合のみ、標準スポーンと中心付近で安全な足場を探す。
        val center = world.worldBorder.center
        for (base in listOf(spawn, center)) {
            for (radius in 0..4) for (dx in -radius..radius) for (dz in -radius..radius) {
                if (radius != 0 && abs(dx) != radius && abs(dz) != radius) continue
                val x = floor(base.x).toInt() + dx
                val z = floor(base.z).toInt() + dz
                val candidate = Location(world, x + 0.5, 0.0, z + 0.5,
                    requested.yaw.takeIf { it.isFinite() } ?: 0f, requested.pitch.takeIf { it.isFinite() } ?: 0f)
                if (!inside(candidate, world)) continue
                val y = world.getHighestBlockYAt(x, z) + 1
                if (y < world.minHeight + 1 || y >= world.maxHeight - 1) continue
                val floor = world.getBlockAt(x, y - 1, z)
                val feet = world.getBlockAt(x, y, z)
                val head = world.getBlockAt(x, y + 1, z)
                if (!floor.isSolid || floor.type.name in setOf("MAGMA_BLOCK", "CAMPFIRE", "SOUL_CAMPFIRE", "CACTUS") ||
                    !feet.isEmpty || !head.isEmpty) continue
                candidate.y = y.toDouble()
                return candidate
            }
        }
        return null
    }

    private fun inside(location: Location, world: World): Boolean {
        if (location.world?.uid != world.uid || !location.x.isFinite() || !location.y.isFinite() || !location.z.isFinite()) return false
        val border = world.worldBorder
        val center = border.center
        val half = border.size / 2.0
        val margin = min(1.0, half / 2.0)
        return location.x >= center.x - half + margin && location.x <= center.x + half - margin &&
            location.z >= center.z - half + margin && location.z <= center.z + half - margin && border.isInside(location)
    }
}
