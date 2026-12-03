package me.awabi2048.myworldmanager.service

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import com.awabi2048.ccsystem.api.world.WorldDirectoryService
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.migration.WorldDirectoryResolver
import me.awabi2048.myworldmanager.migration.WorldDirectoryResolution
import me.awabi2048.myworldmanager.migration.WorldDirectoryState
import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.TemplateRepository
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*

class DirectoryStartupCompatibilityTest {
    @TempDir lateinit var root: Path

    private fun data(mode: WorldConversionMode?) = WorldData(
        UUID.randomUUID(), ManagedDimension.OVERWORLD, "おあげ神社", "", Material.STONE,
        "CONVERT", "2999-12-31", UUID.randomUUID(), customWorldName = "OageShrine",
        worldKey = "minecraft:oageshrine", conversionMode = mode,
    )

    private fun checkDirectory(data: WorldData, resolver: WorldDirectoryResolver) {
        val plugin = mock(MyWorldManager::class.java)
        val worlds = mock(WorldConfigRepository::class.java)
        val templates = mock(TemplateRepository::class.java)
        `when`(plugin.dataFolder).thenReturn(root.resolve("plugins/MyWorldManager").toFile())
        `when`(plugin.logger).thenReturn(Logger.getLogger("directory-startup-test"))
        `when`(plugin.worldDirectoryResolver).thenReturn(resolver)
        `when`(worlds.findAll()).thenReturn(listOf(data))
        `when`(templates.missingTemplates).thenReturn(mutableListOf())
        assertDoesNotThrow { DirectoryManager(plugin, worlds, templates).checkDirectories() }
    }

    @Test fun `startup does not resolve or alter explicit admin uppercase folder`() {
        val resolver = mock(WorldDirectoryResolver::class.java)
        val folder = Files.createDirectory(root.resolve("OageShrine"))
        Files.writeString(folder.resolve("level.dat"), "original")
        checkDirectory(data(WorldConversionMode.ADMIN), resolver)
        verifyNoInteractions(resolver)
        assertEquals("original", Files.readString(folder.resolve("level.dat")))
        Files.list(root).use { assertEquals(listOf("OageShrine"), it.map { path -> path.fileName.toString() }.toList()) }
    }

    @Test fun `startup excludes legacy admin uppercase folder too`() {
        val resolver = mock(WorldDirectoryResolver::class.java)
        checkDirectory(data(null), resolver)
        verifyNoInteractions(resolver)
    }

    @Test fun `normal world uses persisted namespace instead of guessing from folder`() {
        val resolver = mock(WorldDirectoryResolver::class.java)
        val folder = Files.createDirectory(root.resolve("existing"))
        val key = NamespacedKey.fromString("custom:managed")!!
        `when`(resolver.inspect(key)).thenReturn(WorldDirectoryResolution(WorldDirectoryState.CURRENT, null, folder))
        val world = data(WorldConversionMode.NORMAL).copy(customWorldName = null, worldKey = key.toString())
        checkDirectory(world, resolver)
        verify(resolver).inspect(key)
        verify(resolver, never()).inspect("my_world.${world.uuid}")
    }

    @Test fun `invalid directory labels return no resolution without normalizing names`() {
        val service = mock(WorldDirectoryService::class.java)
        val resolver = WorldDirectoryResolver(service)
        for (name in listOf("OageShrine", "with space", "おあげ神社", "bad:name", "../outside")) {
            assertNull(assertDoesNotThrow<WorldDirectoryResolution?> { resolver.inspect(name) })
        }
        verifyNoInteractions(service)
    }
}
