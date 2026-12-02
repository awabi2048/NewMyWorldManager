package me.awabi2048.myworldmanager.service

import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.*
import org.bukkit.configuration.serialization.ConfigurationSerialization
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*

class ConvertedWorldRepositoryTest {
    @TempDir lateinit var root: Path

    @Test fun `legacy admin alias resolves actual main world key after disk reload`() {
        val plugin = mock(MyWorldManager::class.java)
        `when`(plugin.dataFolder).thenReturn(root.toFile())
        `when`(plugin.logger).thenReturn(Logger.getLogger("repository-conversion-test"))
        ConfigurationSerialization.registerClass(WorldData::class.java)
        val repository = WorldConfigRepository(plugin)
        val data = WorldData(UUID.randomUUID(), ManagedDimension.OVERWORLD, "スポーン広場", "", Material.STONE,
            "CONVERT", "2999-12-31", UUID.randomUUID(), customWorldName = "world", worldKey = "minecraft:world")
        repository.save(data)
        repository.loadAll()
        val world = mock(World::class.java)
        `when`(world.name).thenReturn("world")
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<World> { Bukkit.getWorld(NamespacedKey.minecraft("overworld")) }.thenReturn(world)
            val found = repository.findByWorldKey("minecraft:overworld")
            assertEquals(data.uuid, found?.uuid)
            assertEquals(data.owner, found?.owner)
            assertEquals("スポーン広場", found?.name)
            // A lookup must not silently rewrite the old saved key.
            assertEquals("minecraft:world", found?.worldKey)
            assertEquals(data.uuid, repository.findByWorldName("world")?.uuid)
            val conflicting = data.copy(uuid = UUID.randomUUID(), customWorldName = null,
                worldKey = "minecraft:overworld", conversionMode = WorldConversionMode.NORMAL)
            repository.save(conflicting)
            assertNull(repository.findByWorldKey("minecraft:overworld"))
        }
    }

    @Test fun `automatic unload never queries registered root or legacy admin for unloading`() {
        val plugin = mock(MyWorldManager::class.java)
        val repository = mock(WorldConfigRepository::class.java)
        `when`(plugin.config).thenReturn(YamlConfiguration())
        `when`(plugin.worldConfigRepository).thenReturn(repository)
        val primary = mock(World::class.java)
        val admin = mock(World::class.java)
        `when`(primary.name).thenReturn("renamed-root")
        `when`(primary.key).thenReturn(NamespacedKey.minecraft("overworld"))
        `when`(primary.uid).thenReturn(UUID.randomUUID())
        `when`(admin.name).thenReturn("hub2")
        `when`(admin.key).thenReturn(NamespacedKey.minecraft("hub2"))
        `when`(admin.uid).thenReturn(UUID.randomUUID())
        val data = WorldData(UUID.randomUUID(), ManagedDimension.OVERWORLD, "hub2", "", Material.STONE,
            "CONVERT", "2999-12-31", UUID.randomUUID(), customWorldName = "hub2")
        `when`(repository.findByWorldName("hub2")).thenReturn(data)
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<List<World>> { Bukkit.getWorlds() }.thenReturn(listOf(primary, admin))
            val service = WorldUnloadService(plugin)
            val check = WorldUnloadService::class.java.getDeclaredMethod("checkWorlds").apply { isAccessible = true }
            repeat(2) { check.invoke(service) }
            verify(repository, never()).findByWorldName("renamed-root")
            verify(primary, never()).getPlayers()
            verify(admin, never()).getPlayers()
            b.verify({ Bukkit.unloadWorld(primary, true) }, never())
            b.verify({ Bukkit.unloadWorld(admin, true) }, never())
        }
    }
}
