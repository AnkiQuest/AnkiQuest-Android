// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import java.io.File

/** Builds a pack library for app tests using the same parser and storage as the app. */
object AnkiquestPackFixture {
    const val VERSION = PackFormat.VERSION
    const val INDEX = PackFormat.PACK_INDEX
    const val ASSETS = AnkiquestPacks.ASSETS

    fun library(
        root: File,
        bundled: List<ByteArray>,
        index: ByteArray? = null,
    ): AnkiquestPackLibrary {
        val folder = FilePackFolder(File(root, "bundled"))
        index?.let(folder::writeIndex)
        bundled.forEach { folder.install(AnkiquestPackReader.read(it.inputStream(), PoseNames.builtIn())) }
        return AnkiquestPackLibrary(folder, FilePackFolder(File(root, "downloaded")), FilePackFolder(File(root, "imported")))
    }
}
