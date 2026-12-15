// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import java.io.File

/** Builds a pack library for app tests using the same parser and storage as the app. */
object AnkiquestPackFixture {
    const val VERSION = PackFormat.VERSION
    const val INDEX = PackFormat.PACK_INDEX

    /** Installs [packs] and their [index] in [context]'s application, as a download does. */
    fun install(
        context: Context,
        packs: List<ByteArray>,
        index: ByteArray,
    ) {
        val read = packs.map { AnkiquestPackReader.read(it.inputStream(), PoseNames.builtIn()) }
        AnkiquestPacks.library(context).installDownloaded(read, index)
    }

    fun library(
        root: File,
        packs: List<ByteArray>,
        index: ByteArray? = null,
    ): AnkiquestPackLibrary {
        val folder = FilePackFolder(File(root, "downloaded"))
        index?.let(folder::writeIndex)
        packs.forEach { folder.install(AnkiquestPackReader.read(it.inputStream(), PoseNames.builtIn())) }
        return AnkiquestPackLibrary(folder, FilePackFolder(File(root, "imported")))
    }
}
