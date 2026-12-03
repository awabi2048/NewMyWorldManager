package me.awabi2048.myworldmanager.integration

import java.util.UUID
import java.util.logging.Logger
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.*
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.mvplugins.multiverse.core.MultiverseCoreApi

class MultiverseAdminRegistrationTest {
    private fun data(mode: WorldConversionMode? = WorldConversionMode.ADMIN) = WorldData(
        UUID.randomUUID(), ManagedDimension.OVERWORLD, "おあげ神社", "", Material.STONE,
        "CONVERT", "2999-12-31", UUID.randomUUID(), customWorldName = "OageShrine",
        worldKey = "minecraft:oageshrine", conversionMode = mode,
    )

    @Test fun `admin and legacy registrations are preserved by name or key`() {
        for (mode in listOf(WorldConversionMode.ADMIN, null)) {
            val admin = data(mode)
            assertFalse(MultiverseWorldExclusionService.shouldRemoveRegistration("OageShrine", null, listOf(admin)))
            assertFalse(MultiverseWorldExclusionService.shouldRemoveRegistration("oageshrine", admin.worldKey, listOf(admin)))
        }
    }

    @Test fun `explicit admin wins even with standard MyWorld name`() {
        val id = UUID.randomUUID()
        val name = "my_world.$id"
        val admin = data().copy(uuid = id, customWorldName = name, worldKey = "minecraft:$name")
        assertFalse(MultiverseWorldExclusionService.shouldRemoveRegistration(name, admin.worldKey, listOf(admin)))
        assertTrue(MultiverseWorldExclusionService.shouldRemoveRegistration(name, null, emptyList()))
    }

    @Test fun `actual cleanup preserves admin root and unrelated Multiverse registration`() {
        val plugin = mock(MyWorldManager::class.java)
        val repository = mock(WorldConfigRepository::class.java)
        val server = mock(Server::class.java)
        val manager = mock(PluginManager::class.java)
        val multiverse = mock(Plugin::class.java)
        `when`(plugin.server).thenReturn(server)
        `when`(server.pluginManager).thenReturn(manager)
        `when`(manager.getPlugin("Multiverse-Core")).thenReturn(multiverse)
        `when`(multiverse.isEnabled).thenReturn(true)
        `when`(plugin.logger).thenReturn(Logger.getLogger("multiverse-admin-test"))
        val admin = data()
        val normalId = UUID.randomUUID()
        val normalName = "my_world.$normalId"
        val normal = data(WorldConversionMode.NORMAL).copy(uuid = normalId, customWorldName = null, worldKey = "minecraft:$normalName")
        val root = data(WorldConversionMode.NORMAL).copy(customWorldName = "world", worldKey = "minecraft:overworld")
        `when`(repository.findAll()).thenReturn(listOf(admin, normal, root))
        val api = MultiverseCoreApi.get().manager
        api.worlds.clear(); api.saves = 0; api.touchedBukkitWorld = false
        api.worlds.addAll(listOf(
            MultiverseCoreApi.World("OageShrine", admin.worldKey),
            MultiverseCoreApi.World(normalName, normal.worldKey),
            MultiverseCoreApi.World("world", root.worldKey),
            MultiverseCoreApi.World("unrelated", "minecraft:unrelated"),
        ))
        mockStatic(Bukkit::class.java).use {
            val service = MultiverseWorldExclusionService(plugin, repository)
            val cleanup = MultiverseWorldExclusionService::class.java.getDeclaredMethod("removeManagedWorldRegistrations")
                .apply { isAccessible = true }
            cleanup.invoke(service)
            assertEquals(listOf("OageShrine", "world", "unrelated"), api.worlds.map { world -> world.name })
            assertEquals(1, api.saves)
            assertFalse(api.touchedBukkitWorld)
            cleanup.invoke(service)
            assertEquals(1, api.saves, "Repeated cleanup must not remove the admin at the next startup/load")
        }
    }
}
