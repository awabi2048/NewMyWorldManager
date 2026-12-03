package me.awabi2048.myworldmanager.service

import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.listener.PortalDisplayLifecycleListener
import me.awabi2048.myworldmanager.listener.WorldStatusListener
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*

class PortalLifecycleKeyTest {
    @Test fun `join and world change pass actual keys for mixed case names`() {
        val plugin = mock(MyWorldManager::class.java)
        val manager = mock(PortalManager::class.java)
        val world = mock(World::class.java)
        val old = mock(World::class.java)
        val player = mock(Player::class.java)
        `when`(plugin.portalManager).thenReturn(manager)
        `when`(player.world).thenReturn(world)
        `when`(world.name).thenReturn("OageShrine")
        `when`(world.key).thenReturn(NamespacedKey.minecraft("oageshrine"))
        `when`(old.key).thenReturn(NamespacedKey.minecraft("overworld"))
        `when`(player.uniqueId).thenReturn(java.util.UUID.randomUUID())
        val join = mock(PlayerJoinEvent::class.java)
        val change = mock(PlayerChangedWorldEvent::class.java)
        `when`(join.player).thenReturn(player)
        `when`(change.player).thenReturn(player)
        `when`(change.from).thenReturn(old)
        val listener = PortalDisplayLifecycleListener(plugin)
        listener.onJoin(join)
        listener.onWorldChange(change)
        verify(manager).refreshWorldDisplayLifecycle("minecraft:oageshrine")
        verify(manager).refreshWorldDisplayLifecycle("minecraft:overworld", "minecraft:oageshrine")
    }

    @Test fun `unload cleans visual cache by actual key after world is no longer discoverable`() {
        val plugin = mock(MyWorldManager::class.java)
        val manager = mock(PortalManager::class.java)
        val world = mock(World::class.java)
        val event = mock(WorldUnloadEvent::class.java)
        `when`(plugin.portalManager).thenReturn(manager)
        `when`(world.name).thenReturn("OageShrine")
        `when`(world.key).thenReturn(NamespacedKey.minecraft("oageshrine"))
        `when`(event.world).thenReturn(world)
        WorldStatusListener(plugin).onWorldUnload(event)
        verify(manager).cleanupWorld("minecraft:oageshrine")
        UnloadedWorldRegistry.unregister("OageShrine")
    }
}
