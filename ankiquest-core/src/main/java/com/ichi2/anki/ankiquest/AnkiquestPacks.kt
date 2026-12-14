// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.res.AssetManager
import androidx.annotation.VisibleForTesting
import com.ichi2.anki.common.android.ApplicationContextInitializer
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * The app's companion packs: the bundled ones in assets, and the downloaded and imported ones in
 * app storage. Everything else asks [library] and [download].
 */
object AnkiquestPacks {
    /** Where a release build puts its bundled packs and their index, inside assets. */
    internal const val ASSETS = "ankiquest/packs"

    /** Where downloaded and imported packs live, inside the app's files. */
    private const val STORAGE = "ankiquest/packs"

    /**
     * The library in use and the storage folder it reads; [storage] is null for one from [use]. Keyed
     * by the folder, not the application, so no context is held in a static field.
     */
    private class Held(
        val storage: File?,
        val library: AnkiquestPackLibrary,
    ) {
        fun serves(folder: File) = storage == null || storage == folder
    }

    @Volatile
    private var held: Held? = null

    /**
     * The library over [context]'s application's folders, created once per storage folder, so a
     * new application (each Robolectric test has its own) never reads another's deleted storage.
     */
    fun library(context: Context): AnkiquestPackLibrary {
        val app = context.applicationContext ?: context
        val storage = File(app.filesDir, STORAGE)
        held?.takeIf { it.serves(storage) }?.let { return it.library }
        synchronized(this) {
            held?.takeIf { it.serves(storage) }?.let { return it.library }
            val library =
                AnkiquestPackLibrary(
                    bundled = AssetPackFolder(app.assets, ASSETS),
                    downloaded = FilePackFolder(File(storage, "downloaded")),
                    imported = FilePackFolder(File(storage, "imported")),
                )
            held = Held(storage, library)
            download = null
            return library
        }
    }

    /**
     * The library when it can be read without a context: the one in use, or the app's own; null
     * before the app has started (plain JVM code such as the API client's tests).
     */
    fun libraryOrNull(): AnkiquestPackLibrary? {
        held?.takeIf { it.storage == null }?.let { return it.library }
        val context = ApplicationContextInitializer.instanceOrNull ?: return null
        return library(context)
    }

    /** Shows [replacement]'s companions until the next call; null reads the app's folders again. */
    @VisibleForTesting
    fun use(replacement: AnkiquestPackLibrary?) {
        synchronized(this) {
            held = replacement?.let { Held(null, it) }
            download = null
        }
    }

    /** Whether [id] can name a companion pack. */
    fun validId(id: String): Boolean = PackFormat.validId(id)

    /** Gets the newest official packs on request. */
    fun update(context: Context): PackUpdate = download(context).update()

    @Volatile
    private var download: AnkiquestPackDownload? = null

    /** The downloader for [context]'s library over AnkiQuest's HTTP client, created once so updates never overlap. */
    private fun download(context: Context): AnkiquestPackDownload {
        download?.let { return it }
        synchronized(this) {
            download?.let { return it }
            return AnkiquestPackDownload(library(context), GithubPackFetch(AnkiquestHttp.client)).also { download = it }
        }
    }
}

/** The bundled packs in assets under [root]; empty in a build without them. */
internal class AssetPackFolder(
    private val assets: AssetManager,
    private val root: String,
) : PackFolder {
    /** The index names the packs: listing assets answers folders or files depending on the platform. */
    override fun ids(): List<String> {
        val bytes = index() ?: return emptyList()
        return try {
            PackIndex.parse(bytes.decodeToString()).companions.map { it.id }
        } catch (e: PackRefused) {
            Timber.w(e, "AnkiQuest bundled pack index refused")
            emptyList()
        }
    }

    override fun read(
        id: String,
        file: String,
    ): ByteArray? {
        if (!PackFormat.validId(id) || file.contains('/')) {
            return null
        }
        return open("$root/$id/$file")
    }

    override fun index(): ByteArray? = open("$root/${PackFormat.RELEASE_INDEX}")

    private fun open(path: String): ByteArray? =
        try {
            assets.open(path).use { it.readBytes() }
        } catch (e: IOException) {
            null
        }
}
