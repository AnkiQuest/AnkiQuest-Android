// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.gradle

import com.sun.net.httpserver.HttpServer
import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Tests for [AnkiquestArt] */
class AnkiquestArtTest {
    @TempDir
    lateinit var dir: File

    /** A zip with [entries] (name to text), as Art's exporter writes it. */
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((name, text) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun asset(bytes: ByteArray) = AnkiquestArt.Asset(AnkiquestArt.DEFAULT_REPOSITORY, "art-11", AnkiquestArt.DRAWABLES, AnkiquestArt.sha256(bytes))

    private val release =
        zip(
            "drawable-nodpi/" to "",
            "drawable-nodpi/aki_face.webp" to "aki",
            "drawable-nodpi/bluma_streak.webp" to "bluma",
            "LICENSE-Anki-tan.md" to "licence",
        )

    @Test
    fun `the pin names the tag and the zip's hash`() {
        val sha = "a".repeat(64)
        val asset = AnkiquestArt.drawables("""{"tag": "art-11", "assets": {"android-drawables.zip": "$sha"}}""")
        assertEquals(AnkiquestArt.Asset("AnkiQuest/AnkiQuest-Art", "art-11", "android-drawables.zip", sha), asset)
        assertEquals("https://github.com/AnkiQuest/AnkiQuest-Art/releases/download/art-11/android-drawables.zip", asset.url.toString())
    }

    @Test
    fun `the release comes from the repository the pin names`() {
        val sha = "a".repeat(64)
        val pin = { repository: String ->
            """{"repository": $repository, "tag": "art-24", "assets": {"android-drawables.zip": "$sha"}}"""
        }
        val moved = AnkiquestArt.drawables(pin("\"AnkiQuest/ankiquest.github.io\""))
        assertEquals("https://github.com/AnkiQuest/ankiquest.github.io/releases/download/art-24/android-drawables.zip", moved.url.toString())
        for (repository in listOf("\"Other/repo\"", "\"AnkiQuest/\"", "\"AnkiQuest/../x\"", "\"AnkiQuest/a?b\"", "1")) {
            assertThrows<GradleException> { AnkiquestArt.drawables(pin(repository)) }
        }
    }

    @Test
    fun `a pin without a tag or hash fails`() {
        assertThrows<GradleException> { AnkiquestArt.drawables("""{"tag": "--help", "assets": {}}""") }
        assertThrows<GradleException> { AnkiquestArt.drawables("""{"tag": "art-11", "assets": {}}""") }
        assertThrows<GradleException> { AnkiquestArt.drawables("""{"tag": "art-11", "assets": {"android-drawables.zip": "abc"}}""") }
    }

    @Test
    fun `this repository pins android-drawables zip`() {
        val pin = File("../${AnkiquestArt.PIN}").readText()
        assertTrue(AnkiquestArt.drawables(pin).sha256.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `a download with another hash fails the build and is not cached`() {
        val cache = dir.resolve("cache")
        val pinned = asset(release)
        val error = assertThrows<GradleException> { AnkiquestArt.fetch(pinned, cache) { zip("drawable-nodpi/aki_face.webp" to "other") } }
        assertTrue(error.message!!.contains("ankiquest-art.json says ${pinned.sha256}"), error.message)
        assertFalse(cache.resolve(pinned.sha256).exists())
    }

    @Test
    fun `a download with the pinned hash is cached and used offline`() {
        val cache = dir.resolve("cache")
        val pinned = asset(release)
        val first = AnkiquestArt.fetch(pinned, cache) { release }
        assertEquals(cache.resolve(pinned.sha256), first)
        val second = AnkiquestArt.fetch(pinned, cache) { error("downloaded although cached") }
        assertTrue(second.readBytes().contentEquals(release))
    }

    @Test
    fun `a prefetched file in the cache folder is used`() {
        val cache = dir.resolve("prefetched").apply { mkdirs() }
        val pinned = asset(release)
        cache.resolve(pinned.sha256).writeBytes(release)
        AnkiquestArt.fetch(pinned, cache) { error("downloaded although prefetched") }
    }

    @Test
    fun `a damaged cached file is downloaded again`() {
        val cache = dir.resolve("cache").apply { mkdirs() }
        val pinned = asset(release)
        cache.resolve(pinned.sha256).writeText("damaged")
        val file = AnkiquestArt.fetch(pinned, cache) { release }
        assertTrue(file.readBytes().contentEquals(release))
    }

    // GitHub redirects the stable release URL to a short-lived URL for the actual bytes.
    private fun withReleaseServer(
        status: Int,
        refreshWorks: Boolean,
        onRequest: () -> Unit = {},
        verify: (URI, List<URI>) -> Unit,
    ) {
        val requests = CopyOnWriteArrayList<URI>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val uri = it.requestURI
                onRequest()
                requests.add(uri)
                if (uri.path == "/missing") {
                    it.sendResponseHeaders(404, -1)
                } else if (uri.path == "/release") {
                    val parameters = uri.rawQuery.orEmpty().split('&')
                    val refreshed = parameters.any { query -> query.startsWith("refresh=") && query != "refresh=old" }
                    val target = if (refreshWorks && refreshed) "/fresh" else "/expired"
                    it.responseHeaders.add("Location", target)
                    it.sendResponseHeaders(302, -1)
                } else if (uri.path == "/fresh" || (uri.path == "/transient" && requests.size > 1)) {
                    it.sendResponseHeaders(200, release.size.toLong())
                    it.responseBody.write(release)
                } else {
                    it.sendResponseHeaders(status, -1)
                }
            }
        }
        server.start()
        try {
            verify(URI("http://127.0.0.1:${server.address.port}/release"), requests)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an expired redirect is renewed from the pinned release and cached by hash`() {
        withReleaseServer(618, refreshWorks = true) { url, requests ->
            val pinned = asset(release)
            val file = AnkiquestArt.fetch(pinned, dir) { downloadRelease(url) }
            assertEquals(pinned.sha256, file.name)
            assertTrue(file.readBytes().contentEquals(release))
            assertEquals(listOf("/release", "/expired", "/release", "/fresh"), requests.map { it.path })
            assertNull(requests.first().rawQuery)
            assertTrue(requests[2].rawQuery.isNotBlank())
        }
    }

    @Test
    fun `renewing the redirect preserves the release query and replaces its refresh parameter`() {
        withReleaseServer(618, refreshWorks = true) { url, requests ->
            val queried = URI("$url?name=a%26b&refresh=old")
            assertTrue(downloadRelease(queried).contentEquals(release))
            assertEquals(listOf("/release", "/expired", "/release", "/fresh"), requests.map { it.path })
            assertEquals("name=a%26b&refresh=old", requests.first().rawQuery)
            assertTrue(requests[2].rawQuery.matches(Regex("name=a%26b&refresh=[0-9a-f-]+")))
        }
    }

    @Test
    fun `a missing release fails without following a redirect`() {
        withReleaseServer(618, refreshWorks = true) { url, requests ->
            val missing = url.resolve("/missing")
            val failure = assertThrows<IOException> { downloadRelease(missing) }
            assertTrue(failure.message.orEmpty().contains("HTTP 404"))
            assertEquals(listOf("/missing"), requests.map { it.path })
        }
    }

    @Test
    fun `a timeout rate limit or server error is retried once at the original URL`() {
        for (status in listOf(408, 429, 503)) {
            val requestTimes = CopyOnWriteArrayList<Long>()
            withReleaseServer(status, refreshWorks = false, onRequest = { requestTimes.add(System.nanoTime()) }) { url, requests ->
                val source = url.resolve("/transient?asset=poses")
                assertTrue(downloadRelease(source).contentEquals(release))
                assertEquals(listOf("/transient?asset=poses", "/transient?asset=poses"), requests.map { it.toString() })
                assertTrue(TimeUnit.NANOSECONDS.toMillis(requestTimes[1] - requestTimes[0]) >= 900, "HTTP $status was retried too soon")
            }
        }
    }

    @Test
    fun `an interrupted response body is downloaded again`() {
        // Close in the middle of a chunk so the real HTTP client fails while reading the body.
        ServerSocket().use { server ->
            server.bind(InetSocketAddress("127.0.0.1", 0))
            val paths =
                CompletableFuture.supplyAsync {
                    (1..2).map { attempt ->
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            val path = reader.readLine().split(' ')[1]
                            while (reader.readLine().isNotEmpty()) {
                                // Read the request headers before closing the connection.
                            }
                            val out = socket.getOutputStream()
                            if (attempt == 1) {
                                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n10\r\na".toByteArray())
                            } else {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${release.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(release)
                            }
                            path
                        }
                    }
                }
            val url = URI("http://127.0.0.1:${server.localPort}/release")
            assertTrue(downloadRelease(url).contentEquals(release))
            assertEquals(listOf("/release", "/release"), paths.get())
        }
    }

    @Test
    fun `a missing release or a second failure stops the download`() {
        for ((status, attempts) in listOf(404 to 1, 408 to 2, 429 to 2, 503 to 2, 618 to 2)) {
            withReleaseServer(status, refreshWorks = false) { url, requests ->
                val pinned = asset(release)
                assertThrows<IOException> { AnkiquestArt.fetch(pinned, dir) { downloadRelease(url) } }
                assertEquals(attempts, requests.count { it.path == "/release" })
                assertFalse(dir.resolve(pinned.sha256).exists())
            }
        }
    }

    @Test
    fun `the drawables are unpacked into drawable-nodpi`() {
        val zip = dir.resolve("art.zip").apply { writeBytes(release) }
        val res = dir.resolve("res")
        res.resolve("drawable-nodpi/stale.webp").apply { parentFile.mkdirs() }.writeText("old")

        assertEquals(listOf("aki_face", "bluma_streak"), AnkiquestArt.unpack(zip, res, setOf("aki_face", "bluma_streak")))
        assertEquals(setOf("aki_face.webp", "bluma_streak.webp"), res.resolve("drawable-nodpi").list()!!.toSet())
        assertEquals("aki", res.resolve("drawable-nodpi/aki_face.webp").readText())
        assertEquals(listOf("drawable-nodpi"), res.list()!!.toList())
    }

    @Test
    fun `an entry outside drawable-nodpi fails`() {
        for (name in listOf("../evil.webp", "drawable-nodpi/../x.webp", "run.sh", "drawable-nodpi/sub/a.webp", "drawable-nodpi/Aki.webp")) {
            val zip = dir.resolve("bad.zip").apply { writeBytes(zip(name to "x")) }
            assertThrows<GradleException>(name) { AnkiquestArt.unpack(zip, dir.resolve("res"), setOf("aki_face")) }
        }
        assertFalse(dir.resolve("evil.webp").exists())
    }

    @Test
    fun `a zip without drawables fails`() {
        val zip = dir.resolve("empty.zip").apply { writeBytes(zip("LICENSE-Anki-tan.md" to "licence")) }
        assertThrows<GradleException> { AnkiquestArt.unpack(zip, dir.resolve("res"), setOf("aki_face")) }
    }

    @Test
    fun `only the wanted drawables are unpacked, and a missing one fails`() {
        val zip = dir.resolve("art.zip").apply { writeBytes(zip("drawable-nodpi/aki_face.webp" to "aki", "drawable-nodpi/aki_sad.webp" to "sad")) }
        val res = dir.resolve("res")
        assertEquals(listOf("aki_face"), AnkiquestArt.unpack(zip, res, setOf("aki_face")))
        assertEquals(listOf("aki_face.webp"), res.resolve("drawable-nodpi").list()!!.toList())
        assertThrows<GradleException> { AnkiquestArt.unpack(zip, res, setOf("aki_face", "aki_icon")) }
    }
}
