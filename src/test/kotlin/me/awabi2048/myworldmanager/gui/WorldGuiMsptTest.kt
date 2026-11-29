package me.awabi2048.myworldmanager.gui

import com.awabi2048.ccsystem.core.world.WorldDirectoryServiceImpl
import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.migration.WorldDirectoryResolver
import me.awabi2048.myworldmanager.model.ManagedDimension
import me.awabi2048.myworldmanager.model.WorldData
import me.awabi2048.myworldmanager.util.LanguageManager
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Answers
import org.mockito.Mockito
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import world.chiyogami.chiyogamilib.ChiyogamiLib
import world.chiyogami.chiyogamilib.ServerType

class WorldGuiMsptTest {
    @TempDir lateinit var root: Path

    @Test fun `missing world does not abort entry rendering`() = renderUnavailableWorld(false, false)
    @Test fun `conflicting directories do not abort entry rendering`() = renderUnavailableWorld(true, false)
    @Test fun `archived world without active directory does not abort entry rendering`() = renderUnavailableWorld(false, true)

    private fun renderUnavailableWorld(conflict: Boolean, archived: Boolean) {
        val uuid = UUID.randomUUID()
        val folder = "my_world.$uuid"
        if (conflict) {
            Files.createDirectories(root.resolve(folder))
            Files.createDirectories(root.resolve("world/dimensions/minecraft/$folder"))
        }
        val plugin = Mockito.mock(MyWorldManager::class.java)
        val language = Mockito.mock(LanguageManager::class.java) { call ->
            if (call.method.returnType == String::class.java) "unavailable"
            else Answers.RETURNS_DEFAULTS.answer(call)
        }
        Mockito.`when`(plugin.languageManager).thenReturn(language)
        Mockito.`when`(plugin.worldDirectoryResolver)
            .thenReturn(WorldDirectoryResolver(WorldDirectoryServiceImpl(root, "world")))
        // Exercise the actual entry value renderer without registering a Bukkit menu.
        val gui = Mockito.mock(WorldGui::class.java, Answers.CALLS_REAL_METHODS)
        WorldGui::class.java.getDeclaredField("plugin").apply { isAccessible = true }.set(gui, plugin)
        val data = WorldData(uuid, ManagedDimension.OVERWORLD, "test", "", Material.STONE,
            "world", "2099-01-01", uuid, isArchived = archived)
        val player = Mockito.mock(Player::class.java)
        Mockito.mockStatic(Bukkit::class.java).use {
            Mockito.mockStatic(ChiyogamiLib::class.java).use { chiyogami ->
                chiyogami.`when`<ServerType> { ChiyogamiLib.getServerType() }.thenReturn(ServerType.CHIYOGAMI)
                val render = WorldGui::class.java.getDeclaredMethod("buildMsptValue", Player::class.java, WorldData::class.java)
                render.isAccessible = true
                assertNotNull(render.invoke(gui, player, data))
                Mockito.verify(plugin, Mockito.never()).worldService
            }
        }
    }
}
