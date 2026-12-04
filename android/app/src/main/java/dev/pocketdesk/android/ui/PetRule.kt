package dev.pocketdesk.android.ui

import dev.pocketdesk.android.HostStore
import org.json.JSONObject

/**
 * The desktop pet card on Home: parses the computer's `kdeconnect.pocketdesk.pet`
 * answer, maps its kind to a plain emoji or letter, and decides when the card
 * is shown. Kept apart from Android so every rule is unit-tested.
 */
object PetRule {
    data class PetLook(
        val kind: String,
        val mood: String,
        val line: String,
        val bond: Int,
        val energy: Int,
    )

    /**
     * Parse the computer's pet reply; returns null when the pet is hidden
     * (pet feature off, private mode on, still an egg) or the JSON is invalid.
     */
    fun parse(json: String): PetLook? = runCatching {
        val obj = JSONObject(json)
        if (obj.optBoolean("hidden", false) || obj.optBoolean("off", false)) return null
        val kind = obj.optString("kind", "").trim()
        val mood = obj.optString("mood", "").trim()
        if (kind.isEmpty() || mood.isEmpty()) return null
        PetLook(
            kind = kind,
            mood = mood,
            line = obj.optString("line", "").trim(),
            bond = obj.optInt("bond", 0).coerceIn(0, 100),
            energy = obj.optInt("energy", 0).coerceIn(0, 100),
        )
    }.getOrNull()

    /** A plain emoji for built-in pets, or the first uppercase letter for a custom one. */
    fun mark(kind: String): String = when (kind.trim().lowercase()) {
        "cookie", "mote" -> "☁️"
        "ferro" -> "🦊"
        "iris" -> "🛸"
        "bolt" -> "🐱"
        "kiri" -> "🐦"
        "nox" -> "🦋"
        else -> kind.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "🐾"
    }

    /** Display name for the pet kind (capitalized). */
    fun displayName(kind: String): String {
        val clean = kind.trim()
        if (clean.isEmpty()) return ""
        return clean.replaceFirstChar { it.uppercaseChar() }
    }

    /** Whether Home should show the pet card. */
    fun shouldShow(hasHost: Boolean, look: PetLook?): Boolean = hasHost && look != null

    /** Pick the saved host to ask for the pet: the linked peer if saved, else the first host. */
    fun targetHost(hosts: List<HostStore.Host>, linkedPeer: Pair<String, Int>?): HostStore.Host? {
        if (hosts.isEmpty()) return null
        if (linkedPeer != null) {
            hosts.firstOrNull { it.address == linkedPeer.first && it.controlPort == linkedPeer.second }
                ?.let { return it }
        }
        return hosts.first()
    }
}
