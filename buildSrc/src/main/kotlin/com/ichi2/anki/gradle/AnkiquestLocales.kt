// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Upstream's Crowdin script writes Hebrew, Indonesian and Tagalog to `values-heb`, `values-ind`
 * and `values-tgl` (Hebrew to `values-iw` too). Google Play rejects an app bundle with these
 * ISO 639-2 codes, and Android looks up the system languages under `iw`, `in` and `tl` (or `fil`).
 * The build copies the translations to those codes and leaves the three-letter directories out
 * of release builds, so upstream's directories stay as they are and its merges bring no conflicts.
 */
object AnkiquestLocales {
    /** Each three-letter locale and the one Android uses; null where upstream writes that copy itself. */
    private val RENAMED = mapOf("heb" to null, "ind" to "in", "tgl" to "tl")

    private val LOCALE_DIRECTORY = Regex("""values-([a-z]{2,3}(?:-r[A-Z]{2})?)""")

    /**
     * The directory that holds [name]'s resources in the app: the same, the renamed copy, or
     * null where another directory holds them.
     */
    fun directory(name: String): String? {
        val locale = LOCALE_DIRECTORY.matchEntire(name)?.groupValues?.get(1) ?: return name
        if (locale !in RENAMED) {
            return name
        }
        return RENAMED[locale]?.let { "values-$it" }
    }

    /** The locales of the `values-*` directories under [resourceDirectories], renamed. */
    fun filters(resourceDirectories: List<File>): Set<String> =
        resourceDirectories
            .flatMap { it.listFiles().orEmpty().toList() }
            .mapNotNull { directory(it.name) }
            .mapNotNull { LOCALE_DIRECTORY.matchEntire(it)?.groupValues?.get(1) }
            .toSortedSet()

    /** Copies each renamed locale under [upstream] to the directory Android uses, into [output]. */
    fun copy(
        upstream: File,
        output: File,
    ) {
        output.deleteRecursively()
        for ((locale, renamed) in RENAMED) {
            if (renamed == null) {
                continue
            }
            File(upstream, "values-$locale").copyRecursively(File(output, "values-$renamed"))
        }
    }
}

/** Copies the [AnkiquestLocales] translations as a resource directory. */
@CacheableTask
abstract class AnkiquestLocalesTask : DefaultTask() {
    /** Upstream's resources: `common/android/src/main/res`. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val upstreamRes: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        AnkiquestLocales.copy(upstreamRes.get().asFile, output.get().asFile)
    }
}
