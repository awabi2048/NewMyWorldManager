package me.awabi2048.myworldmanager.repository

import me.awabi2048.myworldmanager.MyWorldManager
import me.awabi2048.myworldmanager.api.service.ApiMigrationParticipantState
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger

class FavoritePersistenceTest {
    @TempDir lateinit var root: Path

    @Test fun `new favorite with date only never makes current player file migration pending`() {
        val plugin = mock(MyWorldManager::class.java)
        `when`(plugin.dataFolder).thenReturn(root.toFile())
        `when`(plugin.logger).thenReturn(Logger.getLogger("favorite-persistence-test"))
        `when`(plugin.config).thenReturn(YamlConfiguration())
        val repository = PlayerStatsRepository(plugin)
        val player = UUID.randomUUID(); val world = UUID.randomUUID()
        val stats = repository.findByUuid(player)
        stats.worldPoint = 5815; stats.unlockedWorldSlot = 3
        stats.favoriteWorlds[world] = "2026-01-02"
        stats.visitedWorlds[world] = "2026-01-02"
        repository.save(stats)
        assertEquals(ApiMigrationParticipantState.CURRENT, repository.migrationParticipant.statusFor(player)!!.state)
        val stored = YamlConfiguration().apply { load(this@FavoritePersistenceTest.root.resolve("playerdata/$player.yml").toFile()) }
        assertEquals("2026-01-02T00:00:00", stored.getString("favorite_worlds.$world"))
        assertEquals("2026-01-02", stored.getString("visited_worlds.$world"))
        // A second login/save must remain possible; this is where the old writer failed.
        repository.uncache(player)
        val reloaded = repository.findByUuid(player)
        assertEquals(5815, reloaded.worldPoint); assertEquals(3, reloaded.unlockedWorldSlot)
        reloaded.worldPoint += 5
        assertDoesNotThrow { repository.save(reloaded) }
        repository.uncache(player)
        assertEquals(5820, repository.findByUuid(player).worldPoint)
    }
}
