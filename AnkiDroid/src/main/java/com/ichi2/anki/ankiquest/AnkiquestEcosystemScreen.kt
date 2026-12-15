// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.os.Build
import com.ichi2.anki.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * The companion apps screen: which apps it lists, what each row offers, and how it reads
 * a repository's `nightly` release. The install itself is the updater's flow: download into
 * the cache, then hand the APK to the package installer through the app's FileProvider.
 */
object AnkiquestEcosystemScreen {
    /** One row of the screen: an app, and whether this phone has it. */
    data class Row(
        val app: AnkiquestEcosystem.App,
        val installed: Boolean,
    )

    /** The name each app goes by; the repositories' own names, not translatable. */
    private val NAMES =
        mapOf(
            "hoshi" to "Hoshi",
            "microreview" to "Micro Review",
            "ankiblock" to "AnkiBlock",
            "wear" to "Wear",
            "garmanki" to "GarmAnki",
            "ankiconnect" to "AnkiConnect",
            "mcp" to "AnkiDroid MCP",
        )

    /** The screen's rows, in [AnkiquestEcosystem]'s order, from what [installed] reports. */
    fun rows(installed: (String) -> Boolean): List<Row> = AnkiquestEcosystem.apps().map { Row(it, installed(it.packageName)) }

    /** Whether [app] is installed on [context], by its package name. */
    fun installed(
        context: Context,
        app: AnkiquestEcosystem.App,
    ): Boolean = runCatching { context.packageManager.getPackageInfo(app.packageName, 0) }.isSuccess

    /** The name the row shows the app under. */
    fun displayName(app: AnkiquestEcosystem.App): String = NAMES.getValue(app.id)

    /** An absent app is offered its first install, an installed one its nightly update. */
    fun actionLabel(row: Row): Int = if (row.installed) R.string.ankiquest_ecosystem_update else R.string.ankiquest_ecosystem_install

    /**
     * Reads the app's `nightly` release from [url] (its own by default) and picks the APK for
     * the first of [abis] the release carries. Anything unreadable means no nightly to offer.
     */
    suspend fun fetchNightly(
        app: AnkiquestEcosystem.App,
        abis: List<String> = Build.SUPPORTED_ABIS.toList(),
        url: String = app.nightlyUrl,
    ): AnkiquestEcosystem.Nightly? =
        withContext(Dispatchers.IO) {
            try {
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .header("Accept", "application/vnd.github+json")
                        .build()
                AnkiquestHttp.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext null
                    }
                    AnkiquestEcosystem.nightly(response.body.string(), abis, app)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
}
