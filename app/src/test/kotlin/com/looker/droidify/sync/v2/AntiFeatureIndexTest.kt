package com.looker.droidify.sync.v2

import com.looker.droidify.sync.v2.model.localizedAntiFeatureReason
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AntiFeatureIndexTest {
    @Test
    fun `Forkgram shows the advertising note from its repository APK`() {
        val snapshot = requireNotNull(javaClass.getResourceAsStream("/forkgram-index-v2.json"))
            .use { readAntiFeatureIndex(it) }
        val reasons = snapshot.packages.getValue("org.forkgram.messenger")
            .getValue("d057423dd8650c03c0a61f8424846ff20d8922563e636b48cd6aa32a0f994c16")
        assertEquals(
            "Displays advertisements in channels, bot chats, and search",
            reasons.getValue("Ads").localizedAntiFeatureReason("en-US"),
        )
    }

    @Test
    fun `reads APK specific reasons from an F-Droid repository fixture`() {
        val snapshot = requireNotNull(javaClass.getResourceAsStream("/fdroid_index_v2.json"))
            .use { readAntiFeatureIndex(it) }
        val versions = snapshot.packages.getValue("ademar.bitac")
        val features = versions.getValue("3f8f31a5b92bf8fa14decd4169fe0642792cea5a12361424d23c05410e5201f5")
        assertEquals(
            "App connects to blockchain.info.",
            features.getValue("NonFreeNet").localizedAntiFeatureReason("fr-CA"),
        )
    }

    @Test
    fun `diff updates removes and preserves the correct version and language`() {
        val full = """
            {
              "repo": {"timestamp": 10},
              "packages": {
                "app": {"versions": {
                  "first": {"antiFeatures": {"Tracking": {"en-US": "Old", "es": "Antiguo"}}},
                  "removed": {"antiFeatures": {"Ads": {}}}
                }},
                "removed.app": {"versions": {"hash": {"antiFeatures": {"Ads": {}}}}}
              }
            }
        """.trimIndent()
        val diff = """
            {
              "repo": {"timestamp": 20},
              "packages": {
                "app": {"versions": {
                  "first": {"antiFeatures": {"Tracking": {"en-US": "New"}}},
                  "removed": null,
                  "latest": {"antiFeatures": {"NonFreeNet": {"en-US": "Server required"}}}
                }},
                "removed.app": null
              }
            }
        """.trimIndent()
        val initial = full.byteInputStream().use { readAntiFeatureIndex(it) }
        val updated = diff.byteInputStream().use { readAntiFeatureIndex(it, initial) }
        assertEquals(20L, updated.timestamp)
        assertFalse("removed.app" in updated.packages)
        val versions = updated.packages.getValue("app")
        assertFalse("removed" in versions)
        assertEquals("New", versions.getValue("first").getValue("Tracking")["en-US"])
        assertEquals("Antiguo", versions.getValue("first").getValue("Tracking")["es"])
        assertEquals("Server required", versions.getValue("latest").getValue("NonFreeNet")["en-US"])
        assertNull(versions.getValue("latest")["Tracking"])
    }

    @Test
    fun `reason localization uses preferred language then English`() {
        val reason = mapOf("en-US" to "English", "es" to "Español", "de" to " ")
        assertEquals("Español", reason.localizedAntiFeatureReason("es-MX,en-US"))
        assertEquals("English", reason.localizedAntiFeatureReason("de-DE,fr"))
        assertNull(emptyMap<String, String>().localizedAntiFeatureReason("en-US"))
    }
}
