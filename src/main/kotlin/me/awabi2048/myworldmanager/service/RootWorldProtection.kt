package me.awabi2048.myworldmanager.service

import java.io.File
import java.util.Properties
import org.bukkit.Bukkit
import org.bukkit.World
import me.awabi2048.myworldmanager.model.WorldData

/** Root worlds remain protected even if they have accidentally been registered with MWM. */
object RootWorldProtection {
    @Volatile private var primaryWorldUid: java.util.UUID? = null
    private val levelName: String by lazy {
        val properties = Properties()
        val file = listOf(File("server.properties"))
            .firstOrNull { it.isFile }
        if (file != null) runCatching { file.inputStream().use { properties.load(it) } }
        properties.getProperty("level-name", "world").trim().ifEmpty { "world" }
    }

    internal fun matches(name: String, key: String, root: String): Boolean =
        name in setOf(root, "${root}_nether", "${root}_the_end") ||
            key in setOf("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end")

    fun isRoot(world: World): Boolean {
        if (matches(world.name, world.key.toString(), levelName)) return true
        val primary = primaryWorldUid ?: Bukkit.getWorlds().firstOrNull()?.uid?.also { primaryWorldUid = it }
        return primary != null && primary == world.uid
    }

    fun isProtected(data: WorldData): Boolean {
        if (data.isAdminManaged) return true
        val name = data.customWorldName ?: data.worldKey.substringAfter(':')
        if (matches(name, data.worldKey, levelName)) return true
        return runCatching { Bukkit.getWorld(org.bukkit.NamespacedKey.fromString(data.worldKey) ?: return false)?.let(::isRoot) == true }.getOrDefault(false)
    }
}
