// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The companion apps around AnkiQuest, from their GitHub `nightly` releases: each adopted
 * repository (Infra's fork-adopt) publishes the same release, `AnkiQuest-<Name>-nightly-<abi>.apk`
 * per ABI plus `-universal`, replaced on every push to its `master`.
 */
class AnkiquestEcosystemTest {
    /** 64 lowercase hex digits around [head], like a SHA-256. */
    private fun hash(head: String): String = head.padEnd(64, '0')

    /** A recorded answer of GitHub's `/releases/tags/nightly`, with the given asset digests. */
    private fun release(
        arm64: String = hash("a1"),
        universal: String = hash("b2"),
        x86: String = hash("c3"),
    ): String =
        """
        {
          "tag_name": "nightly",
          "name": "Nightly (5756d1b)",
          "body": "Build of 5756d1b26634eaa3efebda89e445b374af4aec74 from master, built 2026-12-09 19:08 UTC.",
          "assets": [
            {"name":"AnkiQuest-Hoshi-nightly-arm64-v8a.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk","size":100,"digest":"sha256:$arm64"},
            {"name":"AnkiQuest-Hoshi-nightly-universal.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-universal.apk","size":200,"digest":"sha256:$universal"},
            {"name":"AnkiQuest-Hoshi-nightly-x86_64.apk","browser_download_url":"https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-x86_64.apk","size":300,"digest":"sha256:$x86"},
            {"name":"SHA256SUMS.txt","browser_download_url":"https://example.test/sums.txt","size":400}
          ]
        }
        """.trimIndent()

    private fun app(): AnkiquestEcosystem.App = AnkiquestEcosystem.apps().first { it.id == "hoshi" }

    @Test
    fun `every companion app names its upstream project, repository, package and nightly apk prefix`() {
        val apps = AnkiquestEcosystem.apps()
        val ids = apps.map { it.id }
        assertEquals(
            listOf("hoshi", "microreview", "ankiblock", "wear", "garmanki", "ankiconnect", "mcp"),
            ids,
            "the catalog lists every app that works with AnkiQuest, in a stable order",
        )
        // The upstream projects the facts table lists, one per app, in catalog order.
        assertEquals(
            listOf(
                "HuangAntimony/Hoshi-Reader-Android",
                "BenoitMarchand/Micro_Review_for_AnkiDroid",
                "TrimeraDev/AnkiBlock",
                "wlky/AnkiDroid-Wear",
                "sypianski/garmanki",
                "KamWithK/AnkiconnectAndroid",
                "ankimcp/ankidroid-mcp",
            ),
            apps.map { it.upstream },
        )
        assertTrue(apps.all { it.packageName.startsWith("org.ankiquest.") }, "packages follow the fork's namespace")
        assertEquals(ids.size, apps.map { it.packageName }.toSet().size, "no package is listed twice")
        assertTrue(apps.all { it.apkPrefix.startsWith("AnkiQuest-") && it.apkPrefix.endsWith("-nightly-") })
    }

    @Test
    fun `every catalog app is named after its project`() {
        val names = AnkiquestEcosystem.apps().map { AnkiquestEcosystem.displayName(it) }
        assertEquals(listOf("Hoshi", "Micro Review", "AnkiBlock", "Wear", "GarmAnki", "AnkiConnect", "AnkiDroid MCP"), names)
        assertTrue(names.zipWithNext().all { (a, b) -> a != b }, "every row says which app it is")
    }

    @Test
    fun `an app links its repository, its upstream and its fork`() {
        val hoshi = app()
        assertEquals("Hoshi-Reader-Android", hoshi.repository)
        assertEquals("https://api.github.com/repos/AnkiQuest/Hoshi-Reader-Android/releases/tags/nightly", hoshi.nightlyUrl)
        assertEquals("https://github.com/AnkiQuest/Hoshi-Reader-Android/releases", hoshi.releasesUrl)
        assertEquals("https://github.com/HuangAntimony/Hoshi-Reader-Android", hoshi.upstreamUrl)
        assertEquals("https://github.com/AnkiQuest/Hoshi-Reader-Android", hoshi.sourceUrl)
    }

    @Test
    fun `an asset's digest is read as bare lowercase hex`() {
        val hex = hash("a1")
        assertEquals(hex, AnkiquestEcosystem.digest("sha256:$hex"))
        assertEquals(hex, AnkiquestEcosystem.digest("sha256:" + hex.uppercase()))
        assertNull(AnkiquestEcosystem.digest("md5:$hex"))
        assertNull(AnkiquestEcosystem.digest("sha256:${hex.dropLast(1)}"))
        assertNull(AnkiquestEcosystem.digest(""))
    }

    @Test
    fun `the nightly carries every apk with its digest, and when it was built`() {
        val app = app()
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release(), app))
        assertEquals(
            listOf("arm64-v8a", "universal", "x86_64"),
            nightly.assets.map { it.name.removePrefix(app.apkPrefix).removeSuffix(".apk") },
        )
        assertEquals(hash("b2"), nightly.assets[1].digest)
        assertEquals(setOf(hash("a1"), hash("b2"), hash("c3")), nightly.digests)
        assertEquals("2026-12-09 19:08 UTC", nightly.builtAt, "the body's build time")
    }

    @Test
    fun `the apk to download is the device's, or the universal one`() {
        val app = app()
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release(), app))
        val arm64 = assertNotNull(AnkiquestEcosystem.asset(nightly, app, listOf("arm64-v8a", "x86")))
        assertEquals("AnkiQuest-Hoshi-nightly-arm64-v8a.apk", arm64.name)
        assertEquals(100, arm64.size)
        assertEquals(
            "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk",
            arm64.url,
        )
        val universal = assertNotNull(AnkiquestEcosystem.asset(nightly, app, listOf("mips")))
        assertEquals("AnkiQuest-Hoshi-nightly-universal.apk", universal.name)
    }

    @Test
    fun `only the selected app's valid apks make a nightly`() {
        val app = app()
        assertNull(AnkiquestEcosystem.nightly("{}", app))
        val other =
            JSONObject(release()).apply {
                put("assets", listOf("AnkiQuest-Wear-nightly-universal.apk").map { name -> JSONObject().put("name", name) })
            }
        assertNull(AnkiquestEcosystem.nightly(other.toString(), app))
        val invalidReleases =
            listOf(
                release().replace("github.com", "example.test"),
                release().replace("/Hoshi-Reader-Android/", "/AnkiBlock/"),
                release().replace("\"nightly\"", "\"stable\""),
            )
        for (invalid in invalidReleases) {
            assertNull(AnkiquestEcosystem.nightly(invalid, app))
        }

        // A broken asset is skipped; the release still offers its other APKs.
        val broken = assertNotNull(AnkiquestEcosystem.nightly(release().replace("\"size\":100", "\"size\":0"), app))
        assertEquals(listOf("universal", "x86_64"), broken.assets.map { it.name.removePrefix(app.apkPrefix).removeSuffix(".apk") })
    }

    @Test
    fun `an installed apk with any abi's digest is up to date`() {
        val app = app()
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release(), app))
        for (digest in listOf(hash("a1"), hash("b2"), hash("c3"))) {
            val state = AnkiquestEcosystem.compared(installed(digest), nightly)
            assertIs<AnkiquestEcosystem.State.UpToDate>(state)
            assertEquals(nightly, state.nightly)
        }
    }

    @Test
    fun `an installed apk no digest names has an update`() {
        val app = app()
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release(), app))
        val state = AnkiquestEcosystem.compared(installed(hash("9f")), nightly)
        assertIs<AnkiquestEcosystem.State.UpdateAvailable>(state)
        assertEquals(nightly, state.nightly)
    }

    @Test
    fun `without digests the newest build is unknown`() {
        val app = app()
        val withoutDigests = release().replace(Regex("\"digest\":\"sha256:[0-9a-f]+\""), "\"digest\":null")
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(withoutDigests, app))
        assertTrue(nightly.digests.isEmpty())
        assertIs<AnkiquestEcosystem.State.LatestUnknown>(AnkiquestEcosystem.compared(installed(hash("a1")), nightly))
        assertIs<AnkiquestEcosystem.State.LatestUnknown>(AnkiquestEcosystem.compared(installed(null), nightly))
        assertIs<AnkiquestEcosystem.State.LatestUnknown>(AnkiquestEcosystem.compared(installed(hash("a1")), null))
    }

    @Test
    fun `rows are ordered updates, installed, rest, catalog order within each group`() {
        val apps = AnkiquestEcosystem.apps()

        fun row(
            id: String,
            state: AnkiquestEcosystem.State,
        ) = AnkiquestEcosystem.Row(apps.first { it.id == id }, state)

        val installed = installed(hash("a1"))
        val nightly = assertNotNull(AnkiquestEcosystem.nightly(release(), app()))
        val rows =
            listOf(
                row("mcp", AnkiquestEcosystem.State.NotInstalled(null)),
                row("hoshi", AnkiquestEcosystem.State.LatestUnknown(installed)),
                row("ankiblock", AnkiquestEcosystem.State.UpToDate(nightly, installed)),
                row("wear", AnkiquestEcosystem.State.UpdateAvailable(nightly, installed)),
                row("garmanki", AnkiquestEcosystem.State.Checking(installed)),
                row("ankiconnect", AnkiquestEcosystem.State.UpdateAvailable(nightly, installed)),
                row("microreview", AnkiquestEcosystem.State.NotInstalled(nightly)),
            )
        val ordered = AnkiquestEcosystem.ordered(rows)
        assertEquals(listOf("wear", "ankiconnect", "hoshi", "ankiblock", "garmanki", "mcp", "microreview"), ordered.map { it.app.id })
        assertEquals(2, AnkiquestEcosystem.updates(ordered))
    }

    private fun installed(digest: String?) = AnkiquestEcosystem.Installed("1.0", 1_700_000_000_000, digest)
}
