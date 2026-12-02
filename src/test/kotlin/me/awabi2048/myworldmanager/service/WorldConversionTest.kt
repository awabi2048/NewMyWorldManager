package me.awabi2048.myworldmanager.service

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.migration.WorldDirectoryResolver
import me.awabi2048.myworldmanager.model.*
import me.awabi2048.myworldmanager.repository.WorldConfigRepository
import org.bukkit.*
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*

class WorldConversionTest {
    @Suppress("UNCHECKED_CAST")
    private fun <T> arg(): T { org.mockito.ArgumentMatchers.any<T>(); return null as T }
    @Suppress("UNCHECKED_CAST")
    private fun <T> arg(type: Class<T>): T { org.mockito.ArgumentMatchers.any(type); return null as T }
    @TempDir lateinit var root: Path
    private val plugin = mock(MyWorldManager::class.java)
    private val repository = mock(WorldConfigRepository::class.java)
    private val world = mock(World::class.java)
    private val manager = mock(PluginManager::class.java)
    private val logger = Logger.getLogger("conversion-test")
    private val owner = UUID.randomUUID()
    private val worldId = UUID.randomUUID()

    private fun configure() {
        `when`(plugin.worldConfigRepository).thenReturn(repository)
        `when`(plugin.logger).thenReturn(logger)
        `when`(plugin.config).thenReturn(YamlConfiguration())
        `when`(plugin.dataFolder).thenReturn(root.resolve("plugin").toFile())
        `when`(world.uid).thenReturn(worldId)
        `when`(world.name).thenReturn("external")
        `when`(world.key).thenReturn(NamespacedKey.minecraft("external"))
        `when`(world.environment).thenReturn(World.Environment.NORMAL)
        `when`(world.spawnLocation).thenReturn(Location(world, -12.5, 70.0, 5.5, 90f, 0f))
    }

    @Test fun `admin registers actual world key and exact spawn without touching world`() {
        configure()
        `when`(world.name).thenReturn("world")
        `when`(world.key).thenReturn(NamespacedKey.minecraft("overworld"))
        var saved: WorldData? = null
        doAnswer { saved = it.arguments[0] as WorldData; null }.`when`(repository).save(arg(WorldData::class.java))
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
        b.`when`<World> { Bukkit.getWorld(worldId) }.thenReturn(world)
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.ADMIN)
            assertNotNull(result.uuid)
            val data = requireNotNull(saved)
            assertEquals("minecraft:overworld", data.worldKey)
            assertEquals("world", data.customWorldName)
            assertEquals(owner, data.owner)
            assertTrue(data.isAdminManaged)
            assertEquals(-12.5, data.spawnPosGuest!!.x)
            verify(world, never()).save()
            verify(world, never()).setDifficulty(arg())
            b.verify({ Bukkit.unloadWorld(world, true) }, never())
        }
    }

    @Test fun `duplicate external name is rejected even when legacy key differs`() {
        configure()
        val old = data().copy(customWorldName = "external", worldKey = "minecraft:old")
        `when`(repository.findAll()).thenReturn(listOf(old))
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            b.`when`<World> { Bukkit.getWorld(worldId) }.thenReturn(world)
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.ADMIN)
            assertNull(result.uuid)
            assertTrue(result.reason!!.contains("既に"))
            verify(repository, never()).save(arg())
        }
    }

    @Test fun `save error returns useful reason without changing world`() {
        configure()
        doThrow(IllegalStateException("disk full")).`when`(repository).save(arg())
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            b.`when`<World> { Bukkit.getWorld(worldId) }.thenReturn(world)
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.ADMIN)
            assertNull(result.uuid)
            assertEquals("disk full", result.reason)
            verify(world, never()).save()
        }
    }

    @Test fun `normal refuses root before saving or unloading`() {
        configure()
        `when`(world.key).thenReturn(NamespacedKey.minecraft("overworld"))
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            b.`when`<World> { Bukkit.getWorld(worldId) }.thenReturn(world)
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.NORMAL)
            assertTrue(result.reason!!.contains("ルート"))
            verify(repository, never()).save(arg())
            verify(world, never()).save()
        }
    }

    @Test fun `normal rejects saved Multiverse registration even when plugin is disabled`() {
        configure()
        val folder = Files.createDirectories(root.resolve("Multiverse-Core"))
        Files.writeString(folder.resolve("worlds.yml"), "worlds:\n  external:\n    seed: 123\n")
        mockStatic(Bukkit::class.java).use { b ->
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            b.`when`<World> { Bukkit.getWorld(worldId) }.thenReturn(world)
            b.`when`<PluginManager> { Bukkit.getPluginManager() }.thenReturn(manager)
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.NORMAL)
            assertTrue(result.reason!!.contains("保存済み"))
            verify(world, never()).save()
            verify(repository, never()).save(arg())
        }
    }

    @Test fun `normal conversion moves existing data and persists registration`() = normalConversion(false)
    @Test fun `normal load failure rolls directory back and does not publish metadata`() = normalConversion(true)

    private fun normalConversion(failLoad: Boolean) {
        configure()
        val source = Files.createDirectories(root.resolve("external"))
        Files.writeString(source.resolve("level.dat"), "existing terrain marker")
        `when`(world.worldFolder).thenReturn(source.toFile())
        val resolver = mock(WorldDirectoryResolver::class.java)
        val factory = mock(ManagedWorldCreatorFactory::class.java)
        val service = mock(WorldService::class.java)
        val env = mock(WorldEnvironmentService::class.java)
        val creator = mock(WorldCreator::class.java)
        val rollbackCreator = mock(WorldCreator::class.java)
        val targetWorld = mock(World::class.java)
        `when`(targetWorld.uid).thenReturn(worldId)
        `when`(plugin.worldDirectoryResolver).thenReturn(resolver)
        `when`(plugin.managedWorldCreatorFactory).thenReturn(factory)
        `when`(plugin.worldService).thenReturn(service)
        `when`(plugin.worldEnvironmentService).thenReturn(env)
        `when`(service.getEvacuationLocation()).thenReturn(Location(mock(World::class.java), 0.0, 80.0, 0.0))
        var target: Path? = null
        doAnswer {
            val key = it.arguments[0] as NamespacedKey
            if (key == world.key) source else root.resolve("dimensions/minecraft/${key.key}").also { path -> target = path }
        }.`when`(resolver).creationDirectory(arg(NamespacedKey::class.java))
        `when`(factory.create(arg(NamespacedKey::class.java), arg(ManagedDimension::class.java))).thenReturn(creator)
        `when`(factory.conversionRollback(world.key, ManagedDimension.OVERWORLD, 0L)).thenReturn(rollbackCreator)
        doAnswer { requireNotNull(target).toFile() }.`when`(targetWorld).worldFolder
        var saved: WorldData? = null
        doAnswer { saved = it.arguments[0] as WorldData; null }.`when`(repository).save(arg())
        mockStatic(Bukkit::class.java).use { b ->
            var sourceLoaded = true
            b.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            b.`when`<World?> { Bukkit.getWorld(worldId) }.thenAnswer { if (sourceLoaded) world else null }
            b.`when`<PluginManager> { Bukkit.getPluginManager() }.thenReturn(manager)
            b.`when`<java.io.File> { Bukkit.getWorldContainer() }.thenReturn(root.toFile())
            b.`when`<Boolean> { Bukkit.unloadWorld(world, true) }.thenAnswer { sourceLoaded = false; true }
            b.`when`<World?> { Bukkit.createWorld(creator) }.thenReturn(if (failLoad) null else targetWorld)
            b.`when`<World?> { Bukkit.createWorld(rollbackCreator) }.thenAnswer { sourceLoaded = true; world }
            val result = WorldConversionService(plugin).convert(world, owner, WorldService.ConversionMode.NORMAL)
            if (failLoad) {
                assertNull(result.uuid)
                assertNull(saved)
                assertEquals("existing terrain marker", Files.readString(source.resolve("level.dat")))
                assertTrue(sourceLoaded)
            } else {
                assertNotNull(result.uuid, result.reason)
                assertFalse(Files.exists(source))
                assertEquals("existing terrain marker", Files.readString(requireNotNull(target).resolve("level.dat")))
                assertEquals(WorldConversionMode.NORMAL, saved!!.conversionMode)
                assertFalse(saved!!.isAdminManaged)
                assertEquals(targetWorld, saved!!.spawnPosMember!!.world)
            }
        }
    }

    private fun data() = WorldData(UUID.randomUUID(), ManagedDimension.OVERWORLD, "legacy", "", Material.STONE,
        "CONVERT", "2999-12-31", owner)

    @Test fun `explicit modes and legacy admin survive serialization`() {
        for (mode in WorldConversionMode.entries) {
            val original = data().copy(conversionMode = mode)
            val values = original.serialize().filterValues { it != null }.mapValues { it.value!! }
            val copy = WorldData.deserialize(values)
            assertEquals(mode, copy.conversionMode)
            assertEquals(mode == WorldConversionMode.ADMIN, copy.isAdminManaged)
        }
        assertTrue(data().copy(customWorldName = "world").isAdminManaged)
        assertFalse(data().copy(customWorldName = "my_world.${UUID.randomUUID()}").isAdminManaged)
        assertFalse(data().copy(customWorldName = "world", conversionMode = WorldConversionMode.NORMAL).isAdminManaged)
    }

    @Test fun `root family remains protected even with renamed main world`() {
        assertTrue(RootWorldProtection.matches("hub", "custom:hub", "hub"))
        assertTrue(RootWorldProtection.matches("hub_nether", "custom:nether", "hub"))
        assertTrue(RootWorldProtection.matches("anything", "minecraft:overworld", "hub"))
        assertFalse(RootWorldProtection.matches("my_world.test", "minecraft:my_world.test", "hub"))
    }

    @Test fun `root and admin metadata cannot enter destructive services`() {
        configure()
        val stats = mock(me.awabi2048.myworldmanager.repository.PlayerStatsRepository::class.java)
        val service = WorldService(plugin, repository, stats)
        for (data in listOf(data().copy(worldKey = "minecraft:overworld"),
                data().copy(conversionMode = WorldConversionMode.ADMIN))) {
            `when`(repository.findByUuid(data.uuid)).thenReturn(data)
            assertFalse(service.deleteWorld(data.uuid).join())
            assertFalse(service.archiveWorld(data.uuid).join())
            assertFalse(service.deleteWorldForMaintenance(data.uuid).join())
            assertFalse(service.unloadWorldForMaintenance(data.uuid, true).join())
        }
        verify(plugin, never()).worldMigrationService
    }

    @Test fun `admin environment application never touches world or plugin`() {
        val service = WorldEnvironmentService(plugin)
        val data = data().copy(conversionMode = WorldConversionMode.ADMIN)
        assertTrue(service.applyAll(world, data))
        verifyNoInteractions(plugin, world)
    }
}
