// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: Copyright (c) 2022 Ankitects Pty Ltd <http://apps.ankiweb.net>

package com.ichi2.anki.libanki

import anki.import_export.ExportLimit
import anki.import_export.campaignNotetypeSelection
import anki.import_export.exportAnkiPackageOptions
import com.ichi2.anki.libanki.utils.NotInPyLib
import net.ankiweb.rsdroid.Backend

/**
 * Replace the collection file with the one in the provided .colpkg file.
 * The collection must be already closed, and must be opened afterwards.
 * */
fun importCollectionPackage(
    backend: Backend,
    collectionFiles: CollectionFiles,
    colpkgPath: String,
) {
    val col = collectionFiles.requireDiskBasedCollection()
    backend.importCollectionPackage(
        colPath = col.colDb.absolutePath,
        backupPath = colpkgPath,
        mediaFolder = col.mediaFolder.absolutePath,
        mediaDb = col.mediaDb.absolutePath,
    )
}

fun Collection.getImportAnkiPackagePresetsRaw(input: ByteArray): ByteArray = backend.getImportAnkiPackagePresetsRaw(input)

/**
 * Export the specified deck to an .apkg file.
 * * If legacy is false, an apkg will be created that can only
 * be opened with recent Anki versions.
 */
fun Collection.exportAnkiPackage(
    outPath: String,
    withScheduling: Boolean,
    withDeckConfigs: Boolean,
    withMedia: Boolean,
    limit: ExportLimit,
    legacy: Boolean,
) {
    val options =
        exportAnkiPackageOptions {
            this.withScheduling = withScheduling
            this.withMedia = withMedia
            this.legacy = legacy
            this.withDeckConfigs = withDeckConfigs
        }
    backend.exportAnkiPackage(outPath, options, limit)
}

/**
 * AnkiQuest: write the donation export to [outPath], as a new collection labelled [collectionId].
 * Every deck and note type is included with no field, layout or name selected, so the file holds
 * reviews and scheduling data but no card text. Core refuses an ID the collection no longer has.
 */
@NotInPyLib
fun Collection.exportDonation(
    outPath: String,
    collectionId: String,
) = backend.exportCampaignPackage(
    outPath = outPath,
    selections = notetypes.allNamesAndIds().map { campaignNotetypeSelection { notetypeId = it.id } }.toList(),
    collectionId = collectionId,
    homeDeckIds = decks.allNamesAndIds(includeFiltered = false).map { it.id },
)

/** AnkiQuest: the graded answers in a donation of the whole collection. */
@NotInPyLib
fun Collection.donationReviews(): Long = backend.getCampaignReviewCounts().sumOf { it.reviews }

fun Collection.exportNotesCsv(
    outPath: String,
    withHtml: Boolean,
    withTags: Boolean,
    withDeck: Boolean,
    withNotetype: Boolean,
    withGuid: Boolean,
    limit: ExportLimit,
) {
    backend.exportNoteCsv(outPath, withHtml, withTags, withDeck, withNotetype, withGuid, limit)
}

fun Collection.exportCardsCsv(
    outPath: String,
    withHtml: Boolean,
    limit: ExportLimit,
) {
    backend.exportCardCsv(outPath, withHtml, limit)
}

fun Collection.getCsvMetadataRaw(input: ByteArray): ByteArray = backend.getCsvMetadataRaw(input)

fun Collection.importCsvRaw(input: ByteArray): ByteArray = backend.importCsvRaw(input)
