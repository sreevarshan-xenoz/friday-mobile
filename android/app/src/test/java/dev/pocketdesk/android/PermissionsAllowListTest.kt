package dev.pocketdesk.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The app's manifest may only name permissions listed, with a reason, in
 * `app/permissions.allow`: a new one cannot be added without saying why, and
 * a listed one that is gone must leave the list.
 */
class PermissionsAllowListTest {
    private val android = "http://schemas.android.com/apk/res/android"

    /** Gradle runs unit tests in the module's folder (`android/app`). */
    private fun manifestPermissions(): Set<String> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val names = sortedSetOf<String>()
        val all = doc.getElementsByTagName("*")
        for (i in 0 until all.length) {
            val e = all.item(i) as Element
            if (e.tagName == "uses-permission") {
                names += e.getAttributeNS(android, "name")
            } else if (e.hasAttributeNS(android, "permission")) {
                names += e.getAttributeNS(android, "permission")
            }
        }
        return names
    }

    private fun allowList(): Map<String, String> =
        File("permissions.allow").readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val parts = line.split("|", limit = 2)
                parts[0].trim() to parts.getOrElse(1) { "" }.trim()
            }

    @Test
    fun theManifestNamesExactlyTheListedPermissions() {
        val manifest = manifestPermissions()
        val allowed = allowList().keys
        assertEquals(
            "Permissions in the manifest but not in permissions.allow (add one with a reason): ${manifest - allowed}",
            emptySet<String>(),
            manifest - allowed,
        )
        assertEquals(
            "Permissions in permissions.allow but not in the manifest (remove them): ${allowed - manifest}",
            emptySet<String>(),
            allowed - manifest,
        )
    }

    @Test
    fun everyListedPermissionHasAReason() {
        val bare = allowList().filterValues { it.isEmpty() }.keys
        assertTrue("Listed with no reason: $bare", bare.isEmpty())
    }
}
