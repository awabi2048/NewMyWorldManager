package me.awabi2048.myworldmanager.service

import org.bukkit.NamespacedKey
import org.bukkit.World
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*

class PortalWorldIdentityTest {
    @Test fun `loaded mixed case name uses actual key without changing world name`() {
        val world = mock(World::class.java)
        `when`(world.key).thenReturn(NamespacedKey.minecraft("oageshrine"))
        var queried: String? = null
        val key = PortalWorldIdentity.resolve("OageShrine", { queried = it; world }, { error("not needed") })
        assertEquals("OageShrine", queried)
        assertEquals("minecraft:oageshrine", key)
        verify(world).key
        verifyNoMoreInteractions(world)
    }

    @Test fun `unloaded mixed case name resolves only through existing registration`() {
        assertEquals("minecraft:oageshrine", PortalWorldIdentity.resolve("OageShrine", { null }, { "minecraft:oageshrine" }))
        assertNull(PortalWorldIdentity.resolve("OageShrine", { null }, { null }))
    }

    @Test fun `unload and display key paths retain namespace and never reinterpret keys as names`() {
        assertEquals("custom:shrine", PortalWorldIdentity.resolve("custom:shrine", { error("not needed") }, { error("not needed") }))
        assertNull(PortalWorldIdentity.resolve("minecraft:OageShrine", { error("not needed") }, { error("not needed") }))
    }
}
