// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Asset
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Installed
import com.ichi2.anki.ankiquest.AnkiquestEcosystemScreen.Action
import com.ichi2.anki.ankiquest.AnkiquestUpdater.Source
import com.ichi2.testutils.AndroidTest
import com.ichi2.testutils.targetContext
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The companion apps screen: what its rows say and offer, and how a nightly is read and an
 * APK downloaded.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestEcosystemScreenTest : AndroidTest {
    /** 64 lowercase hex digits around [head], like a SHA-256. */
    private fun hash(head: String): String = head.padEnd(64, '0')

    private val arm64 = hash("a1")
    private val universal = hash("b2")

    /** A recorded answer of GitHub's `/releases/tags/nightly`, as AnkiquestEcosystemTest keeps it. */
    private val release =
        """
        {
          "tag_name": "nightly",
          "name": "Nightly (5756d1b)",
          "body": "Build of 5756d1b26634eaa3efebda89e445b374af4aec74 from master, built 2026-12-09 19:08 UTC.",
          "assets": [
            {"name": "AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "browser_download_url": "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "size": 100, "digest": "sha256:$arm64"},
            {"name": "AnkiQuest-Hoshi-nightly-universal.apk", "browser_download_url": "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-universal.apk", "size": 200, "digest": "sha256:$universal"}
          ]
        }
        """.trimIndent()

    private lateinit var server: HttpServer

    @Before
    fun prepare() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
    }

    @After
    fun stop() {
        server.stop(0)
    }

    /** Serves [body] for every request; the nightly URL is a parameter, so this can stand in for GitHub. */
    private fun serve(body: () -> String) {
        server.createContext("/") { exchange ->
            val bytes = body().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun hoshi() = AnkiquestEcosystem.apps().first { it.id == "hoshi" }

    @Test
    fun `every app is shown under its name, with what it is for and what it needs`() {
        val apps = AnkiquestEcosystem.apps()
        val names = apps.map { AnkiquestEcosystem.displayName(it) }
        assertEquals(listOf("Hoshi", "Micro Review", "AnkiBlock", "Wear", "GarmAnki", "AnkiConnect", "AnkiDroid MCP"), names)
        assertTrue(names.zipWithNext().all { (a, b) -> a != b }, "every row says which app it is")
        for (app in apps) {
            assertTrue(targetContext.getString(AnkiquestEcosystemScreen.about(app)).isNotBlank(), "${app.id} says what it is for")
            val needs = AnkiquestEcosystemScreen.needs(app)
            val setup = AnkiquestEcosystemScreen.setup(app)
            assertTrue(needs != null || setup != null, "${app.id} says what it needs or what to set up")
            needs?.let { assertTrue(targetContext.getString(it).isNotBlank(), "${app.id} names what it needs") }
            setup?.let { assertTrue(targetContext.getString(it).isNotBlank(), "${app.id} names the setting to change") }
        }
        // The one app that needs a plain warning carries it; the others carry none.
        assertEquals(R.string.ankiquest_ecosystem_warn_mcp, AnkiquestEcosystemScreen.warn(apps.first { it.id == "mcp" }))
        assertTrue(apps.filter { it.id != "mcp" }.all { AnkiquestEcosystemScreen.warn(it) == null })
        // The one app with both a thing and a setting has both.
        val wear = apps.first { it.id == "wear" }
        assertTrue(AnkiquestEcosystemScreen.needs(wear) != null && AnkiquestEcosystemScreen.setup(wear) != null)
    }

    @Test
    fun `the buttons each state offers`() {
        val installed = Installed("1.0", 1_700_000_000_000, hash("a1"))
        val nightly = AnkiquestEcosystem.Nightly(emptyList(), null)
        val upToDate =
            AnkiquestEcosystem.State.UpToDate(
                nightly =
                    AnkiquestEcosystem.Nightly(
                        listOf(AnkiquestEcosystem.Asset("a", "u", 1, null)),
                        null,
                    ),
                installed = installed,
            )
        val expected =
            listOf(
                AnkiquestEcosystem.State.NotInstalled(null) to Action.INSTALL,
                AnkiquestEcosystem.State.Checking(installed) to null,
                upToDate to null,
                AnkiquestEcosystem.State.UpdateAvailable(nightly, installed) to Action.UPDATE,
                AnkiquestEcosystem.State.LatestUnknown(installed) to Action.RETRY,
            )
        for ((state, action) in expected) {
            assertEquals(action, AnkiquestEcosystemScreen.action(state, Source.GITHUB), "$state")
        }

        // A build without the GitHub updater installs nothing; every settled state offers the
        // releases page instead, and a check under way offers nothing.
        assertEquals(Action.OPEN_RELEASES, AnkiquestEcosystemScreen.action(AnkiquestEcosystem.State.NotInstalled(null), Source.NONE))
        assertNull(AnkiquestEcosystemScreen.action(AnkiquestEcosystem.State.Checking(installed), Source.NONE))
        assertEquals(Action.OPEN_RELEASES, AnkiquestEcosystemScreen.action(upToDate, Source.NONE))
        assertEquals(
            Action.OPEN_RELEASES,
            AnkiquestEcosystemScreen.action(AnkiquestEcosystem.State.UpdateAvailable(nightly, installed), Source.NONE),
        )
        assertEquals(
            Action.OPEN_RELEASES,
            AnkiquestEcosystemScreen.action(AnkiquestEcosystem.State.LatestUnknown(installed), Source.NONE),
        )

        // Only the installed apps can be opened; none of the companions is on this test device.
        for (app in AnkiquestEcosystem.apps()) {
            assertNull(AnkiquestEcosystemInstalls.openIntent(targetContext, app))
            assertNull(AnkiquestEcosystemInstalls.installed(targetContext, app))
        }
    }

    @Test
    fun `the nightly is fetched from the app's url`() {
        serve { release }
        val url = "http://127.0.0.1:${server.address.port}/nightly"
        val nightly = runBlocking { AnkiquestEcosystemInstalls.fetch(hoshi(), url) }
        assertEquals(
            listOf("AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "AnkiQuest-Hoshi-nightly-universal.apk"),
            nightly?.assets?.map { it.name },
        )
        assertEquals(setOf(hash("a1"), hash("b2")), nightly?.digests)
    }

    @Test
    fun `a failed fetch leaves nothing to install`() {
        serve { "not json" }
        val url = "http://127.0.0.1:${server.address.port}/nightly"
        assertNull(runBlocking { AnkiquestEcosystemInstalls.fetch(hoshi(), url) })
    }

    @Test
    fun `a failed check is not kept for an hour`() {
        var body = "not json"
        serve { body }
        val url = "http://127.0.0.1:${server.address.port}/nightly"
        val mcp = AnkiquestEcosystem.apps().first { it.id == "mcp" }

        assertNull(runBlocking { AnkiquestEcosystemInstalls.nightly(mcp, force = true, url) }, "the first check fails")
        body = mcpRelease()
        assertNotNull(
            runBlocking { AnkiquestEcosystemInstalls.nightly(mcp, force = false, url) },
            "a failure is not what the hour keeps: the next open checks again",
        )
    }

    /** The recorded hoshi release, as mcp's repository would publish it. */
    private fun mcpRelease(): String =
        release
            .replace("AnkiQuest-Hoshi-nightly-", "AnkiQuest-Android-MCP-nightly-")
            .replace("Hoshi-Reader-Android", "ankidroid-mcp")

    @Test
    fun `a cancelled download leaves no partial file`() {
        val body = "a".repeat(4 * 64 * 1024)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { output ->
                var written = 0
                while (written < body.length) {
                    output.write(body.toByteArray(), written, 1024)
                    written += 1024
                    Thread.sleep(20)
                }
            }
        }
        val asset =
            Asset(
                name = "AnkiQuest-Hoshi-nightly-arm64-v8a.apk",
                url = "http://127.0.0.1:${server.address.port}/nightly.apk",
                size = body.length.toLong(),
                digest = null,
            )
        val partial = File(File(targetContext.cacheDir, "ankiquest"), "${asset.name}.part")
        val paused = CompletableDeferred<Unit>()
        val job =
            CoroutineScope(Dispatchers.IO).launch {
                AnkiquestEcosystemInstalls.download(targetContext, hoshi(), asset) {
                    paused.complete(Unit)
                    delay(60_000)
                }
            }
        runBlocking { withTimeout(5_000) { paused.await() } }
        assertTrue(partial.exists(), "the download has begun")

        job.cancel()
        runBlocking { withTimeout(5_000) { job.join() } }
        assertFalse(partial.exists(), "a cancelled download leaves no file behind")
    }

    @Test
    fun `a download whose hash does not match is refused`() {
        val apk = "a".repeat(1000)
        serve { apk }
        val asset =
            Asset(
                name = "AnkiQuest-Hoshi-nightly-arm64-v8a.apk",
                url = "http://127.0.0.1:${server.address.port}/nightly.apk",
                size = apk.length.toLong(),
                digest = "9".repeat(64),
            )
        assertFailsWith<Exception> {
            runBlocking { AnkiquestEcosystemInstalls.download(targetContext, hoshi(), asset) }
        }
        // A refused download leaves nothing behind that a later install could mistake for it.
        val cache = File(targetContext.cacheDir, "ankiquest")
        assertTrue(cache.listFiles()?.none { it.name.startsWith("AnkiQuest-Hoshi") } ?: true, "the refused apk is deleted")
        assertFalse(File(cache, asset.name).exists())
    }

    @Test
    fun `a file's sha256 is read as lowercase hex`() {
        val file = File(targetContext.cacheDir, "hash.txt").apply { writeText("hello") }
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", runBlocking { ApkDownload.sha256(file) })
        file.delete()
    }
}
