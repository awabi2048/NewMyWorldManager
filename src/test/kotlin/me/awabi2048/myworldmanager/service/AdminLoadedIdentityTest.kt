package me.awabi2048.myworldmanager.service

import java.util.UUID
import java.util.logging.Logger
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.PlayerStatsRepository
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*

class AdminLoadedIdentityTest {
    private fun load(runtimeName: String?): WorldLoadResult {
        val plugin = mock(MyWorldManager::class.java)
        val repository = mock(WorldConfigRepository::class.java)
        val stats = mock(PlayerStatsRepository::class.java)
        `when`(plugin.logger).thenReturn(Logger.getLogger("admin-identity-test"))
        val data = WorldData(UUID.randomUUID(), ManagedDimension.OVERWORLD, "おあげ神社", "", Material.STONE,
            "CONVERT", "2999-12-31", UUID.randomUUID(), customWorldName = "OageShrine",
            worldKey = "minecraft:oageshrine", conversionMode = WorldConversionMode.ADMIN)
        `when`(repository.findByUuid(data.uuid)).thenReturn(data)
        val world = runtimeName?.let { name -> mock(World::class.java).also { `when`(it.name).thenReturn(name) } }
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<World?> { Bukkit.getWorld(NamespacedKey.minecraft("oageshrine")) }.thenReturn(world)
            val service = WorldService(plugin, repository, stats)
            val load = WorldService::class.java.getDeclaredMethod("loadWorldUnlocked", UUID::class.java)
                .apply { isAccessible = true }
            val result = load.invoke(service, data.uuid) as WorldLoadResult
            verify(plugin, never()).managedWorldCreatorFactory
            return result
        }
    }

    @Test fun `original runtime name with lowercase key is accepted`() {
        assertTrue(load("OageShrine").isSuccess)
    }

    @Test fun `lowercase imported runtime name is not mistaken for missing saved metadata`() {
        assertEquals(WorldLoadFailure.BUKKIT_LOAD_FAILED, load("oageshrine").failure)
    }

    @Test fun `unloaded external world is not generated or renamed`() {
        assertEquals(WorldLoadFailure.BUKKIT_LOAD_FAILED, load(null).failure)
    }

    @Test fun `Paper creator can preserve original runtime name and lowercase key independently`() {
        val key = NamespacedKey.minecraft("oageshrine")
        val unsafe = mock(UnsafeValues::class.java)
        `when`(unsafe.mainLevelName).thenReturn("world")
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<UnsafeValues> { Bukkit.getUnsafe() }.thenReturn(unsafe)
            val creator = WorldCreator.ofNameAndKey("OageShrine", key)
            assertEquals("OageShrine", creator.name())
            assertEquals(key, creator.key())
        }
    }
}
