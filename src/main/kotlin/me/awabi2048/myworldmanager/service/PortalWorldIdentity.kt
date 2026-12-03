package me.awabi2048.myworldmanager.service

import org.bukkit.NamespacedKey
import org.bukkit.World

/** A runtime name may contain uppercase characters; it must never be used as a resource key. */
internal object PortalWorldIdentity {
    fun resolve(identifier: String, loaded: (String) -> World?, registeredKey: (String) -> String?): String? {
        if (':' in identifier) return NamespacedKey.fromString(identifier)?.toString()
        loaded(identifier)?.let { return it.key.toString() }
        registeredKey(identifier)?.let { return NamespacedKey.fromString(it)?.toString() }
        return NamespacedKey.fromString("minecraft:$identifier")?.toString()
    }
}
