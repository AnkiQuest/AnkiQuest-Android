// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject

/**
 * The companion apps that work with AnkiQuest, adopted into the org and released from
 * `master`: every repository publishes the same GitHub `nightly` release, with one
 * `AnkiQuest-<Name>-nightly-<abi>.apk` per ABI plus `-universal`, replaced on every push.
 * None of them update themselves, so the settings offer the latest nightly instead.
 */
object AnkiquestEcosystem {
    /** One adopted repository and how its nightlies are named. */
    data class App(
        /** The stable id used in code and logs, e.g. `hoshi`. */
        val id: String,
        /** The GitHub repository under the AnkiQuest org. */
        val repository: String,
        /** The Android package the APK installs as. */
        val packageName: String,
        /** The name every nightly asset starts with, e.g. `AnkiQuest-Hoshi-nightly-`. */
        val apkPrefix: String,
    ) {
        /** GitHub's API view of the repository's `nightly` release. */
        val nightlyUrl: String get() = "https://api.github.com/repos/AnkiQuest/$repository/releases/tags/nightly"

        /** The repository's releases page, to offer in the UI. */
        val releasesUrl: String get() = "https://github.com/AnkiQuest/$repository/releases"
    }

    /** The APK to install for one nightly build of an app. */
    data class Nightly(
        val apkUrl: String,
        val apkName: String,
        val apkSize: Int,
        /** The short commit the nightly was built from, from the release name. */
        val commit: String?,
        /** The human-readable build time from the release body, e.g. `2026-12-09 19:08 UTC`. */
        val builtAt: String?,
    )

    /**
     * Every companion app, in the order the settings list them. The nightly asset prefix is
     * what every adopted repository's release workflow names its APKs after, and the package
     * name is the repository's release `applicationId`, so a row can tell an install from an
     * absent app without asking GitHub for it.
     */
    fun apps(): List<App> =
        listOf(
            App("hoshi", "Hoshi-Reader-Android", "org.ankiquest.hoshi", "AnkiQuest-Hoshi-nightly-"),
            App("microreview", "Micro_Review_for_AnkiDroid", "org.ankiquest.microreview", "AnkiQuest-MicroReview-nightly-"),
            App("ankiblock", "AnkiBlock", "org.ankiquest.ankiblock", "AnkiQuest-AnkiBlock-nightly-"),
            App("wear", "AnkiDroid-Wear", "org.ankiquest.wear", "AnkiQuest-Wear-nightly-"),
            App("garmanki", "garmanki", "org.ankiquest.garmanki", "AnkiQuest-GarmAnki-nightly-"),
            App("ankiconnect", "AnkiconnectAndroid", "org.ankiquest.ankiconnectandroid", "AnkiQuest-AnkiConnectAndroid-nightly-"),
            App("mcp", "ankidroid-mcp", "org.ankiquest.ankimcp", "AnkiQuest-Android-MCP-nightly-"),
        )

    /**
     * Reads GitHub's `/releases/tags/nightly` body and picks the APK for the first of
     * [abis] the release carries, falling back to the universal APK. A release without
     * any of the app's APKs is not a nightly, so there is nothing to offer: `null`.
     */
    fun nightly(
        body: String,
        abis: List<String>,
        app: App,
    ): Nightly? {
        val release = JSONObject(body)
        if (release.optString("tag_name") != "nightly") {
            return null
        }
        val assets = release.optJSONArray("assets") ?: return null
        val byName = (0 until assets.length()).associate { assets.getJSONObject(it).optString("name") to assets.getJSONObject(it) }

        val asset =
            abis
                .asSequence()
                .map { abi -> "${app.apkPrefix}$abi.apk" }
                .map { byName[it] }
                .filterNotNull()
                .firstOrNull()
                ?: byName["${app.apkPrefix}universal.apk"]
                ?: return null

        val file = asset.getString("name")
        val url = "${app.releasesUrl}/download/nightly/$file"
        val size = asset.optLong("size")
        if (asset.optString("browser_download_url") != url || size !in 1..Int.MAX_VALUE.toLong()) {
            return null
        }

        val name = release.optString("name")
        val commit =
            Regex("\\(([^)]+)\\)")
                .find(name)
                ?.groupValues
                ?.get(1)
        val builtAt =
            release
                .optString("body")
                .substringAfter("built ", "")
                .substringBefore(" UTC")
                .ifEmpty { null }
                ?.let { "$it UTC" }

        return Nightly(
            apkUrl = url,
            apkName = file,
            apkSize = size.toInt(),
            commit = commit,
            builtAt = builtAt,
        )
    }
}
