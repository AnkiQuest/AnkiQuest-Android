// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The companion apps around AnkiQuest, from their GitHub `nightly` releases: each adopted
 * repository (Infra's fork-adopt) publishes the same release, `AnkiQuest-<Name>-nightly-<abi>.apk`
 * per ABI plus `-universal`, replaced on every push to its `master`.
 */
class AnkiquestEcosystemTest {
    /** A recorded answer of GitHub's `/releases/tags/nightly`, shortened to what the parsing reads. */
    private val release =
        """
        {
          "tag_name": "nightly",
          "name": "Nightly (5756d1b)",
          "body": "Build of 5756d1b26634eaa3efebda89e445b374af4aec74 from master, built 2026-12-09 19:08 UTC.",
          "assets": [
            {"name":"AnkiQuest-Hoshi-nightly-arm64-v8a.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk","size":100},
            {"name":"AnkiQuest-Hoshi-nightly-universal.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-universal.apk","size":200},
            {"name":"AnkiQuest-Hoshi-nightly-x86_64.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-x86_64.apk","size":300},
            {"name":"SHA256SUMS.txt","browser_download_url":"https://example.test/sums.txt","size":400}
          ]
        }
        """.trimIndent()

    @Test
    fun `every companion app names its repository, package and nightly apk prefix`() {
        val apps = AnkiquestEcosystem.apps()
        val ids = apps.map { it.id }
        assertEquals(
            listOf("hoshi", "microreview", "ankiblock", "wear", "garmanki", "ankiconnect", "mcp"),
            ids,
            "the catalog lists every app that works with AnkiQuest, in a stable order",
        )
        assertTrue(apps.all { it.packageName.startsWith("org.ankiquest.") }, "packages follow the fork's namespace")
        assertEquals(ids.size, apps.map { it.packageName }.toSet().size, "no package is listed twice")
        assertTrue(apps.all { it.apkPrefix.startsWith("AnkiQuest-") && it.apkPrefix.endsWith("-nightly-") })
        assertTrue(apps.all { it.repository.first() !in 'A'..'Z' || it.repository.length > 1 })
    }

    @Test
    fun `the nightly of a repository is found from its GitHub path`() {
        val hoshi = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        assertEquals("Hoshi-Reader-Android", hoshi.repository)
        assertEquals("org.ankiquest.hoshi", hoshi.packageName)
        assertEquals("https://api.github.com/repos/AnkiQuest/Hoshi-Reader-Android/releases/tags/nightly", hoshi.nightlyUrl)
        assertEquals("https://github.com/AnkiQuest/Hoshi-Reader-Android/releases", hoshi.releasesUrl)
    }

    @Test
    fun `the nightly offers the device's apk, or the universal one`() {
        val app = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        val arm64 = assertNotNull(AnkiquestEcosystem.nightly(release, listOf("arm64-v8a", "x86"), app))
        assertEquals(
            "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk",
            arm64.apkUrl,
        )
        assertEquals("AnkiQuest-Hoshi-nightly-arm64-v8a.apk", arm64.apkName)
        assertEquals(100, arm64.apkSize)
        val universal = assertNotNull(AnkiquestEcosystem.nightly(release, listOf("mips"), app))
        assertEquals(
            "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-universal.apk",
            universal.apkUrl,
        )
        assertEquals("AnkiQuest-Hoshi-nightly-universal.apk", universal.apkName)
    }

    @Test
    fun `a release without the app's apk is not a nightly`() {
        val app = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        assertNull(AnkiquestEcosystem.nightly("{}", listOf("arm64-v8a"), app))
        val other =
            JSONObject(release).apply {
                put("assets", listOf("AnkiQuest-Wear-nightly-universal.apk").map { name -> JSONObject().put("name", name) })
            }
        assertNull(AnkiquestEcosystem.nightly(other.toString(), listOf("arm64-v8a"), app))
    }

    @Test
    fun `only the selected app's nightly can supply an apk`() {
        val app = AnkiquestEcosystem.apps().first()
        val invalidReleases =
            listOf(
                release.replace("github.com", "example.test"),
                release.replace("/Hoshi-Reader-Android/", "/AnkiBlock/"),
                release.replace("\"nightly\"", "\"stable\""),
                release.replace("\"size\":100", "\"size\":0"),
            )
        for (invalid in invalidReleases) {
            assertNull(AnkiquestEcosystem.nightly(invalid, listOf("arm64-v8a"), app))
        }
    }

    @Test
    fun `the nightly names the commit it was built from`() {
        val app = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release, listOf("arm64-v8a"), app))
        assertEquals("5756d1b", nightly.commit, "the release name's short commit")
        assertEquals("2026-12-09 19:08 UTC", nightly.builtAt, "the body's build time")
    }
}
