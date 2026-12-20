// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.R
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The companion apps screen: what it lists, what it offers, and how it reads the nightlies. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestEcosystemScreenTest {
    /** A recorded answer of GitHub's `/releases/tags/nightly`, as AnkiquestEcosystemTest keeps it. */
    private val release =
        """
        {
          "tag_name": "nightly",
          "name": "Nightly (5756d1b)",
          "body": "Build of 5756d1b26634eaa3efebda89e445b374af4aec74 from master, built 2026-12-09 19:08 UTC.",
          "assets": [
            {"name": "AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "browser_download_url": "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "size": 100},
            {"name": "AnkiQuest-Hoshi-nightly-universal.apk", "browser_download_url": "https://github.com/AnkiQuest/Hoshi-Reader-Android/releases/download/nightly/AnkiQuest-Hoshi-nightly-universal.apk", "size": 200}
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

    @Test
    fun `the screen lists every app with its installed state`() {
        val rows = AnkiquestEcosystemScreen.rows(installed = { it == "org.ankiquest.hoshi" })
        assertEquals(AnkiquestEcosystem.apps().map { it.id }, rows.map { it.app.id })
        assertEquals(listOf(true, false, false, false, false, false, false), rows.map { it.installed })
    }

    @Test
    fun `an installed app is offered an update, an absent one an install`() {
        val rows = AnkiquestEcosystemScreen.rows(installed = { false })
        assertEquals(R.string.ankiquest_ecosystem_install, AnkiquestEcosystemScreen.actionLabel(rows.first()))
        assertEquals(
            R.string.ankiquest_ecosystem_update,
            AnkiquestEcosystemScreen.actionLabel(rows.first().let { it.copy(installed = true) }),
        )
    }

    @Test
    fun `every app is shown under its name`() {
        val names = AnkiquestEcosystemScreen.rows(installed = { false }).map { AnkiquestEcosystemScreen.displayName(it.app) }
        assertEquals(listOf("Hoshi", "Micro Review", "AnkiBlock", "Wear", "GarmAnki", "AnkiConnect", "AnkiDroid MCP"), names)
        assertTrue(names.zipWithNext().all { (a, b) -> a != b }, "every row says which app it is")
    }

    @Test
    fun `the screen fetches the app's nightly from its url`() {
        serve { release }
        val hoshi = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        val url = "http://127.0.0.1:${server.address.port}/nightly"
        val nightly = runBlocking { AnkiquestEcosystemScreen.fetchNightly(hoshi, abis = listOf("arm64-v8a"), url = url) }
        assertEquals("AnkiQuest-Hoshi-nightly-arm64-v8a.apk", nightly?.apkName)
        assertEquals("5756d1b", nightly?.commit)
    }

    @Test
    fun `a failed fetch leaves nothing to install`() {
        serve { "not json" }
        val hoshi = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        val url = "http://127.0.0.1:${server.address.port}/nightly"
        val nightly = runBlocking { AnkiquestEcosystemScreen.fetchNightly(hoshi, abis = listOf("arm64-v8a"), url = url) }
        assertNull(nightly)
    }
}
