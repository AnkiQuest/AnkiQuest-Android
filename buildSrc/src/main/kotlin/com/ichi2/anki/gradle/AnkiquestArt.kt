// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.gradle

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * The companion pictures of the Art release that `ankiquest-art.json` pins. No picture of a
 * companion is committed: every build takes the release's `android-drawables.zip`, checks it
 * against the pinned SHA-256 and unpacks its drawables into generated resources. The release comes
 * from the repository the pin names; a pin from before it named one means AnkiQuest-Art.
 *
 * Assets are cached by SHA-256 in a folder (one file per asset, named by its hash), so a build works
 * offline after the first one. The F-Droid recipe and CI fill that folder before building.
 */
object AnkiquestArt {
    const val PIN = "ankiquest-art.json"
    const val DRAWABLES = "android-drawables.zip"
    const val NODPI = "drawable-nodpi"

    /** The repository of a pin that names none: AnkiQuest-Art published every release before. */
    const val DEFAULT_REPOSITORY = "AnkiQuest/AnkiQuest-Art"

    /** `AnkiQuest/<name>`, so the pin can't point a download anywhere else. */
    private val REPOSITORY = Regex("AnkiQuest/[A-Za-z0-9_-][A-Za-z0-9._-]*")
    private val TAG = Regex("art-[1-9][0-9]*")
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** A drawable of the zip: a flat name in `drawable-nodpi/`. */
    private val DRAWABLE = Regex("$NODPI/([a-z][a-z0-9_]{0,63})\\.webp")

    /** Other entries the zip may have: its folder and the licence files, which the app does not read. */
    private val OTHER = Regex("$NODPI/|LICENSE-[A-Za-z-]+\\.md")

    /** One pinned asset: release [tag] of [repository], file [name], its [sha256]. */
    data class Asset(
        val repository: String,
        val tag: String,
        val name: String,
        val sha256: String,
    ) {
        val url: URI get() = URI("https://github.com/$repository/releases/download/$tag/$name")
    }

    /** The pinned `android-drawables.zip` in the text of `ankiquest-art.json`. */
    fun drawables(pin: String): Asset = assets(pin)[DRAWABLES] ?: throw GradleException("$PIN pins no SHA-256 for $DRAWABLES")

    /** Every asset [pin] (the text of `ankiquest-art.json`) names with a SHA-256, by file name. */
    fun assets(pin: String): Map<String, Asset> {
        val json = JsonSlurper().parseText(pin) as? Map<*, *> ?: throw GradleException("$PIN is not a JSON object")
        val tag = json["tag"] as? String
        if (tag == null || !TAG.matches(tag)) {
            throw GradleException("$PIN names no art-<N> tag")
        }
        val repository = json["repository"] ?: DEFAULT_REPOSITORY
        if (repository !is String || !REPOSITORY.matches(repository)) {
            throw GradleException("$PIN names an invalid repository $repository")
        }
        val hashes = (json["assets"] as? Map<*, *>).orEmpty()
        return hashes.entries
            .mapNotNull { (name, hash) ->
                val sha256 = (hash as? String)?.takeIf { SHA256.matches(it) } ?: return@mapNotNull null
                Asset(repository, tag, name as String, sha256)
            }.associateBy { it.name }
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * [asset] from [cache], or from [download] when the cache lacks it or holds other bytes. Bytes
     * that do not have the pinned SHA-256 fail the build and are never cached.
     */
    fun fetch(
        asset: Asset,
        cache: File,
        download: (URI) -> ByteArray = ::downloadRelease,
    ): File {
        // A cached copy counts only with the pinned hash, so a damaged file is fetched again.
        val cached = cache.resolve(asset.sha256)
        if (isCached(cache, asset.sha256)) {
            return cached
        }

        val bytes = download(asset.url)
        val actual = sha256(bytes)
        if (actual != asset.sha256) {
            throw GradleException("${asset.name} of ${asset.tag} has SHA-256 $actual; $PIN says ${asset.sha256}")
        }
        cache.mkdirs()
        cached.writeBytes(bytes)
        return cached
    }

    /**
     * Whether [cache] holds the bytes with SHA-256 [sha256] (one file per asset, named by its hash),
     * undamaged. AnkiQuest-Server's rules releases are cached the same way ([AnkiquestRules]).
     */
    fun isCached(
        cache: File,
        sha256: String,
    ): Boolean {
        val cached = cache.resolve(sha256)
        return cached.isFile && sha256(cached.readBytes()) == sha256
    }

    fun get(url: URI): ByteArray = url.toURL().openStream().use { it.readBytes() }

    /**
     * Unpacks the drawables of [zip] that [wanted] names into [res]`/drawable-nodpi` and answers their
     * names; one the zip lacks fails. An entry that is neither a flat drawable name nor a licence
     * fails too, so nothing lands outside the folder.
     */
    fun unpack(
        zip: File,
        res: File,
        wanted: Set<String>,
    ): List<String> {
        res.deleteRecursively()
        val folder = res.resolve(NODPI)
        folder.mkdirs()

        val names = mutableListOf<String>()
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val drawable = DRAWABLE.matchEntire(entry.name)
                if (drawable == null) {
                    if (!OTHER.matches(entry.name)) {
                        throw GradleException("${zip.name}: unexpected entry ${entry.name}")
                    }
                    continue
                }
                val name = drawable.groupValues[1]
                if (name !in wanted) {
                    continue
                }
                folder.resolve("$name.webp").outputStream().use { input.copyTo(it) }
                names += name
            }
        }
        val missing = wanted - names.toSet()
        if (missing.isNotEmpty()) {
            throw GradleException("$DRAWABLES lacks ${missing.sorted().joinToString()}")
        }
        return names.sorted()
    }
}

// HttpURLConnection limits connection setup and each idle read separately.
private const val CONNECT_OR_READ_TIMEOUT_MS = 60_000
private const val DOWNLOAD_ATTEMPTS = 2
private const val RETRY_DELAY_MS = 1_000L
private val SUCCESS_STATUS = 200..299
private val SERVER_ERROR = 500..599
private const val TOO_MANY_REQUESTS = 429

// GitHub returns 618 when a cached release redirect leads to an expired ticket.
private const val EXPIRED_REDIRECT = 618

private fun freshReleaseUrl(url: URI): URI {
    val base = url.toASCIIString().substringBefore('#').substringBefore('?')
    val query =
        url.rawQuery.orEmpty().split('&').filter {
            it.isNotEmpty() && URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) != "refresh"
        }
    return URI(base + "?" + (query + "refresh=${UUID.randomUUID()}").joinToString("&"))
}

private class ReleaseHttpError(
    val status: Int,
    url: URI,
) : IOException("HTTP $status downloading $url")

private fun readRelease(url: URI): ByteArray {
    val connection = url.toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = CONNECT_OR_READ_TIMEOUT_MS
        connection.readTimeout = CONNECT_OR_READ_TIMEOUT_MS
        val status = connection.responseCode
        if (status !in SUCCESS_STATUS) {
            throw ReleaseHttpError(status, url)
        }
        return connection.inputStream.use { it.readBytes() }
    } finally {
        connection.disconnect()
    }
}

internal fun downloadRelease(url: URI): ByteArray {
    // Only an expired redirect needs a fresh URL. Other transient failures retry the same URL.
    // A missing release or any other HTTP error fails at once.
    var requestUrl = url
    var attempt = 1
    while (true) {
        try {
            return readRelease(requestUrl)
        } catch (error: IOException) {
            if (attempt == DOWNLOAD_ATTEMPTS) {
                throw error
            }
            if (error is ReleaseHttpError) {
                requestUrl =
                    when (error.status) {
                        EXPIRED_REDIRECT -> freshReleaseUrl(url)
                        HttpURLConnection.HTTP_CLIENT_TIMEOUT, TOO_MANY_REQUESTS, in SERVER_ERROR -> requestUrl
                        else -> throw error
                    }
            }
        }
        Thread.sleep(RETRY_DELAY_MS)
        attempt++
    }
}

/**
 * Writes the pinned release's launcher icon pictures into [resDir]; see [AnkiquestArt]. Android draws
 * a launcher icon only from a resource the manifest names; every other picture comes from a pack.
 */
@CacheableTask
abstract class AnkiquestArtTask : DefaultTask() {
    /** `ankiquest-art.json` at the repository root. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val pin: RegularFileProperty

    /** The drawables to unpack: the launcher icons' pictures, the only ones compiled into the app. */
    @get:Input
    abstract val drawables: SetProperty<String>

    /** Downloaded assets by SHA-256, shared between builds. */
    @get:Internal
    abstract val cacheDir: DirectoryProperty

    /** The generated resources folder. */
    @get:OutputDirectory
    abstract val resDir: DirectoryProperty

    @TaskAction
    fun unpack() {
        val asset = AnkiquestArt.drawables(pin.get().asFile.readText())
        val zip = AnkiquestArt.fetch(asset, cacheDir.get().asFile)
        val names = AnkiquestArt.unpack(zip, resDir.get().asFile, drawables.get())
        logger.info("${asset.tag}: ${names.size} companion drawables")
    }
}
