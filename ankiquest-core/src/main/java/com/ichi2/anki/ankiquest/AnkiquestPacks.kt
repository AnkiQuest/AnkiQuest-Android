// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.ichi2.anki.common.android.ApplicationContextInitializer
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The app's companion packs, downloaded and imported, in app storage; the app ships none.
 * Everything else asks [library] and [update].
 */
object AnkiquestPacks {
    /** Where the packs live, inside the app's files. */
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

    /** A number that changes whenever packs are installed or removed, so open screens can redraw. */
    val changes: StateFlow<Long> = AnkiquestPackLibrary.changes.asStateFlow()

    /** Whether [id] can name a companion pack. */
    fun validId(id: String): Boolean = PackFormat.validId(id)

    /** Gets the newest official packs, [shown]'s first when there are none yet. Blocking. */
    fun update(
        context: Context,
        shown: String,
    ): PackUpdate = download(context).update(shown)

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
