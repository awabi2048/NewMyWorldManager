@file:Suppress("DEPRECATION")
package me.awabi2048.myworldmanager.listener

import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.block.Block
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerRespawnEvent
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import java.util.UUID

class SpawnListenerRespawnTest {
    private fun world(name: String): World = mock(World::class.java).also {
        `when`(it.name).thenReturn(name)
        `when`(it.uid).thenReturn(UUID.randomUUID())
        `when`(it.minHeight).thenReturn(-64)
        `when`(it.maxHeight).thenReturn(320)
        `when`(it.spawnLocation).thenReturn(Location(it, 0.5, 70.0, 0.5))
        val border = mock(WorldBorder::class.java)
        `when`(border.center).thenReturn(Location(it, 0.0, 70.0, 0.0))
        `when`(border.size).thenReturn(1000.0)
        `when`(border.isInside(any(Location::class.java))).thenReturn(true)
        `when`(it.worldBorder).thenReturn(border)
    }
    private fun data(owner: UUID) = WorldData(
        UUID.randomUUID(), ManagedDimension.OVERWORLD, "Lobby", "", Material.GRASS_BLOCK,
        "CONVERT", "2099-01-01", owner, customWorldName = "lobby"
    )
    private fun event(player: Player, world: World) = PlayerRespawnEvent(player, Location(world, 1.0, 70.0, 2.0), false)
    private fun runRole(role: String) {
        val lobby = world("lobby"); val resource = world("resource-normal")
        val id = UUID.randomUUID()
        val player = mock(Player::class.java)
        `when`(player.uniqueId).thenReturn(id)
        `when`(player.world).thenReturn(resource)
        val wd = data(if (role == "owner") id else UUID.randomUUID())
        if (role == "member") wd.members.add(id)
        if (role == "moderator") wd.moderators.add(id)
        val member = Location(null, 10.25, 80.0, -20.75, 32f, 12f)
        val guest = Location(null, 30.25, 90.0, 40.75, 64f, -12f)
        wd.spawnPosMember = member; wd.spawnPosGuest = guest
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName("lobby")).thenReturn(wd)
        val e = event(player, lobby)
        assertDoesNotThrow { SpawnListener(repo).onRespawn(e) }
        val expected = if (role == "guest") guest else member
        assertSame(lobby, e.respawnLocation.world)
        assertEquals(expected.x, e.respawnLocation.x)
        assertEquals(expected.y, e.respawnLocation.y)
        assertEquals(expected.z, e.respawnLocation.z)
        assertEquals(expected.yaw, e.respawnLocation.yaw)
        assertEquals(expected.pitch, e.respawnLocation.pitch)
        assertNull(expected.world, "Do not modify or re-save the serialized location")
        assertNotSame(expected, e.respawnLocation)
        verify(repo).findByWorldName("lobby")
        verify(repo).findByWorldName("resource-normal")
    }
    @Test fun `owner respawning from resource world resolves saved null world`() = runRole("owner")
    @Test fun `member saved spawn is resolved`() = runRole("member")
    @Test fun `moderator saved spawn is resolved`() = runRole("moderator")
    @Test fun `guest saved spawn is resolved`() = runRole("guest")
    @Test fun `missing configured spawn preserves server selected respawn`() {
        val lobby = world("lobby"); val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id)
        `when`(player.world).thenReturn(lobby)
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName("lobby")).thenReturn(data(id))
        val e = event(player, lobby)
        val before = e.respawnLocation.clone()
        SpawnListener(repo).onRespawn(e)
        assertEquals(before, e.respawnLocation)
    }
    @Test fun `nonfinite coordinates preserve server respawn`() {
        val lobby = world("lobby"); val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id)
        `when`(player.world).thenReturn(lobby)
        val wd = data(id).also { it.spawnPosMember = Location(null, Double.NaN, 64.0, 0.0) }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName("lobby")).thenReturn(wd)
        val e = event(player, lobby)
        val before = e.respawnLocation.clone()
        SpawnListener(repo).onRespawn(e)
        assertEquals(before, e.respawnLocation)
    }
    @Test fun `valid explicit world is preserved and location is cloned`() {
        val lobby = world("lobby"); val explicit = world("target")
        val saved = Location(explicit, -10.25, 90.5, 20.75, 40f, 50f)
        val resolved = RespawnLocationResolver.resolve(saved, lobby)!!
        assertSame(explicit, resolved.world)
        assertEquals(saved, resolved)
        assertNotSame(saved, resolved)
    }
    @Test fun `unmanaged respawn world remains unchanged`() {
        val lobby = world("unmanaged"); val player = mock(Player::class.java)
        `when`(player.world).thenReturn(lobby)
        val repo = mock(WorldConfigRepository::class.java)
        val e = event(player, lobby); val before = e.respawnLocation.clone()
        SpawnListener(repo).onRespawn(e)
        assertEquals(before, e.respawnLocation)
    }

    @Test fun `death in managed world uses its member spawn instead of root respawn`() {
        val managed = world("my_world.test"); val root = world("world")
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id); `when`(player.world).thenReturn(managed)
        val wd = data(id).also { it.spawnPosMember = Location(null, 8.25, 80.0, -3.5, 90f, 5f) }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(wd)
        val e = event(player, root)
        SpawnListener(repo).onRespawn(e)
        assertSame(managed, e.respawnLocation.world)
        assertEquals(8.25, e.respawnLocation.x)
        assertEquals(90f, e.respawnLocation.yaw)
        verify(repo, never()).findByWorldName(root.name)
    }

    @Test fun `recorded death world survives another plugin moving player before respawn`() {
        val managed = world("my_world.test"); val root = world("world")
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id); `when`(player.world).thenReturn(managed)
        val wd = data(UUID.randomUUID()).also { it.spawnPosGuest = Location(null, 4.0, 75.0, 6.0) }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(wd)
        val listener = SpawnListener(repo)
        val death = mock(PlayerDeathEvent::class.java)
        `when`(death.entity).thenReturn(player)
        listener.onDeath(death)
        `when`(player.world).thenReturn(root)
        val e = event(player, root)
        listener.onRespawn(e)
        assertSame(managed, e.respawnLocation.world)
        assertEquals(4.0, e.respawnLocation.x)
        // A subsequent respawn must not reuse the earlier death world's record.
        val next = event(player, root)
        listener.onRespawn(next)
        assertSame(root, next.respawnLocation.world)
    }

    @Test fun `out of border configured spawn falls back to safe surface within border`() {
        val managed = world("my_world.test")
        `when`(managed.worldBorder.size).thenReturn(20.0)
        `when`(managed.getHighestBlockYAt(anyInt(), anyInt())).thenReturn(69)
        val solid = mock(Block::class.java); val air = mock(Block::class.java)
        `when`(solid.type).thenReturn(Material.STONE); `when`(air.type).thenReturn(Material.AIR)
        `when`(solid.isSolid).thenReturn(true); `when`(air.isEmpty).thenReturn(true)
        `when`(managed.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer {
            if (it.getArgument<Int>(1) == 69) solid else air
        }
        val saved = Location(managed, 500.0, 70.0, 500.0, 45f, 10f)
        val resolved = RespawnBorderSafety.resolve(saved, managed)!!
        assertEquals(0.5, resolved.x); assertEquals(0.5, resolved.z)
        assertEquals(70.0, resolved.y); assertEquals(45f, resolved.yaw)
        assertEquals(500.0, saved.x, "Do not alter the configured spawn")
    }

    @Test fun `border safety preserves valid configured spawn without reading terrain`() {
        val managed = world("my_world.test")
        val saved = Location(managed, 4.25, 90.5, -3.25)
        assertEquals(saved, RespawnBorderSafety.resolve(saved, managed))
        verify(managed, never()).getHighestBlockYAt(anyInt(), anyInt())
    }

    @Test fun `end portal return is not redirected to the death world`() {
        val managed = world("my_world.end"); val root = world("world")
        val player = mock(Player::class.java)
        `when`(player.world).thenReturn(managed); `when`(player.uniqueId).thenReturn(UUID.randomUUID())
        val repo = mock(WorldConfigRepository::class.java)
        val e = PlayerRespawnEvent(player, root.spawnLocation, false, false, false, PlayerRespawnEvent.RespawnReason.END_PORTAL)
        SpawnListener(repo).onRespawn(e)
        assertSame(root, e.respawnLocation.world)
        verifyNoInteractions(repo)
    }

    @Test fun `guest dying in managed world gets guest spawn even if server selects root`() {
        val managed = world("my_world.test"); val root = world("world")
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id); `when`(player.world).thenReturn(managed)
        val wd = data(UUID.randomUUID()).also {
            it.spawnPosMember = Location(null, 10.0, 80.0, 10.0)
            it.spawnPosGuest = Location(null, -4.0, 75.0, -6.0)
        }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(wd)
        val e = event(player, root)
        SpawnListener(repo).onRespawn(e)
        assertSame(managed, e.respawnLocation.world)
        assertEquals(-4.0, e.respawnLocation.x)
    }

    @Test fun `missing managed spawn does not send player back outside border`() {
        val managed = world("my_world.test"); val root = world("world")
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id); `when`(player.world).thenReturn(managed)
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(data(id))
        val e = event(player, root)
        SpawnListener(repo).onRespawn(e)
        assertEquals(managed.spawnLocation, e.respawnLocation)
    }

    @Test fun `unsafe outside spawn with no surface uses root fallback instead of repeating death`() {
        val managed = world("my_world.empty"); val root = world("world")
        `when`(managed.worldBorder.size).thenReturn(20.0)
        `when`(managed.getHighestBlockYAt(anyInt(), anyInt())).thenReturn(-65)
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id); `when`(player.world).thenReturn(managed)
        val wd = data(id).also { it.spawnPosMember = Location(null, 500.0, 70.0, 500.0) }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(wd)
        val warnings = mutableListOf<String>()
        val e = event(player, managed)
        SpawnListener(repo, { listOf(root) }, { warnings.add(it) }).onRespawn(e)
        assertEquals(root.spawnLocation, e.respawnLocation)
        assertEquals(1, warnings.size)
        assertNull(wd.spawnPosMember!!.world)
        assertEquals(500.0, wd.spawnPosMember!!.x)
    }

    @Test fun `spawn on border edge is moved inward so player body is not outside`() {
        val managed = world("my_world.test")
        `when`(managed.worldBorder.size).thenReturn(20.0)
        `when`(managed.getHighestBlockYAt(anyInt(), anyInt())).thenReturn(69)
        val solid = mock(Block::class.java); val air = mock(Block::class.java)
        `when`(solid.type).thenReturn(Material.STONE); `when`(air.type).thenReturn(Material.AIR)
        `when`(solid.isSolid).thenReturn(true); `when`(air.isEmpty).thenReturn(true)
        `when`(managed.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer {
            if (it.getArgument<Int>(1) == 69) solid else air
        }
        val resolved = RespawnBorderSafety.resolve(Location(managed, 10.0, 70.0, 0.0), managed)!!
        assertTrue(resolved.x < 9.0)
    }

    private fun checkPersonalSpawn(bed: Boolean, anchor: Boolean, x: Double = 4.5,
        missing: Boolean = false, resourceDeath: Boolean = false, guest: Boolean = false,
        otherWorld: Boolean = false, expectedPersonal: Boolean = true) {
        val managed = world("my_world.test"); val resource = world("resource")
        `when`(managed.worldBorder.size).thenReturn(40.0)
        val player = mock(Player::class.java); val id = UUID.randomUUID()
        `when`(player.uniqueId).thenReturn(id)
        `when`(player.world).thenReturn(if (resourceDeath) resource else managed)
        val wd = data(if (guest) UUID.randomUUID() else id).also {
            it.spawnPosMember = Location(null, -4.0, 80.0, -6.0)
            it.spawnPosGuest = Location(null, -8.0, 75.0, -9.0)
        }
        val repo = mock(WorldConfigRepository::class.java)
        `when`(repo.findByWorldName(managed.name)).thenReturn(wd)
        val selected = Location(if (otherWorld) resource else managed, x, 70.0, 3.5, 35f, 10f)
        val e = PlayerRespawnEvent(player, selected, bed, anchor, missing, PlayerRespawnEvent.RespawnReason.DEATH)
        SpawnListener(repo).onRespawn(e)
        if (expectedPersonal) {
            assertSame(selected.world, e.respawnLocation.world)
            assertEquals(selected, e.respawnLocation)
            verify(managed, never()).getHighestBlockYAt(anyInt(), anyInt())
        } else {
            assertSame(managed, e.respawnLocation.world)
            assertEquals(if (guest) -8.0 else -4.0, e.respawnLocation.x)
        }
        assertNull(wd.spawnPosMember!!.world)
        assertNull(wd.spawnPosGuest!!.world)
    }

    @Test fun `valid bed inside border takes priority over MWM spawn`() = checkPersonalSpawn(true, false)
    @Test fun `valid anchor inside border takes priority over MWM spawn`() = checkPersonalSpawn(false, true)
    @Test fun `guest valid bed also takes priority`() = checkPersonalSpawn(true, false, guest = true)
    @Test fun `bed outside border falls back to member spawn`() =
        checkPersonalSpawn(true, false, x = 100.0, expectedPersonal = false)
    @Test fun `anchor outside border falls back to guest spawn`() =
        checkPersonalSpawn(false, true, x = 100.0, guest = true, expectedPersonal = false)
    @Test fun `missing respawn block falls back to MWM spawn`() =
        checkPersonalSpawn(true, false, missing = true, expectedPersonal = false)
    @Test fun `regular server spawn is not treated as personal spawn`() =
        checkPersonalSpawn(false, false, expectedPersonal = false)
    @Test fun `valid bed in another world takes priority over managed death world`() =
        checkPersonalSpawn(true, false, otherWorld = true)
    @Test fun `resource death preserves valid bed in managed respawn world`() =
        checkPersonalSpawn(true, false, resourceDeath = true)
    @Test fun `resource death with bed outside managed border falls back to MWM spawn`() =
        checkPersonalSpawn(true, false, x = 100.0, resourceDeath = true, expectedPersonal = false)
    @Test fun `resource death without bed keeps managed destination MWM spawn`() =
        checkPersonalSpawn(false, false, resourceDeath = true, expectedPersonal = false)
}
