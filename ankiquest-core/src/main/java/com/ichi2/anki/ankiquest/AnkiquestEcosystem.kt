// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject

/**
 * The companion apps that work with AnkiQuest, adopted into the org and released from
 * `master`: every repository publishes the same GitHub `nightly` release, with one
 * `AnkiQuest-<Name>-nightly-<abi>.apk` per ABI plus `-universal`, replaced on every push.
 * None of them update themselves, so the settings offer the latest nightly instead.
 *
 * The nightlies keep one fixed version name and code, so versions cannot tell them apart.
 * Every asset carries GitHub's `sha256:` digest instead, and an install counts as current
 * when its APK hashes to any of the release's digests. That needs nothing stored and works
 * for installs made outside this page.
 */
object AnkiquestEcosystem {
    /** One adopted repository and how its nightlies are named. */
    data class App(
        /** The stable id used in code, logs and string names, e.g. `hoshi`. */
        val id: String,
        /** The GitHub repository under the AnkiQuest org. */
        val repository: String,
        /** The project the app was adopted from, `owner/name` on GitHub. */
        val upstream: String,
        /** The Android package the APK installs as; beside the original app, not over it. */
        val packageName: String,
        /** The name every nightly asset starts with, e.g. `AnkiQuest-Hoshi-nightly-`. */
        val apkPrefix: String,
    ) {
        /** GitHub's API view of the repository's `nightly` release. */
        val nightlyUrl: String get() = "https://api.github.com/repos/AnkiQuest/$repository/releases/tags/nightly"

        /** The repository's releases page, to offer in the UI. */
        val releasesUrl: String get() = "https://github.com/AnkiQuest/$repository/releases"

        /** The original project's page. */
        val upstreamUrl: String get() = "https://github.com/$upstream"

        /** The fork's source code. */
        val sourceUrl: String get() = "https://github.com/AnkiQuest/$repository"
    }

    /** The name each app goes by; its repository's own name, not translatable. */
    fun displayName(app: App): String = DISPLAY_NAMES.getValue(app.id)

    /** One APK of a nightly release: an ABI build or the universal one. */
    data class Asset(
        val name: String,
        val url: String,
        val size: Long,
        /** GitHub's digest as lowercase hex, without the `sha256:` prefix; null when the asset has none. */
        val digest: String?,
    )

    /** A repository's `nightly` release: every APK of the app it carries. */
    data class Nightly(
        val assets: List<Asset>,
        /** The human-readable build time from the release body, e.g. `2026-12-09 19:08 UTC`. */
        val builtAt: String?,
    ) {
        /** Every APK's digest; empty when GitHub gave none, so the newest build cannot be told. */
        val digests: Set<String> get() = assets.mapNotNull { it.digest }.toSet()
    }

    /** What is installed: the version Android reports, when it was put there, and its APK's SHA-256 hex digest. */
    data class Installed(
        val versionName: String?,
        val updatedAt: Long,
        val digest: String?,
    )

    /** What one app is on this device; every combination has exactly one meaning. */
    sealed interface State {
        /** No install of the app's package; [nightly], once read, is what Install would get. */
        data class NotInstalled(
            val nightly: Nightly?,
        ) : State

        /** Installed, and the nightly that tells whether that is current is still being read. */
        data class Checking(
            val installed: Installed,
        ) : State

        /** Installed, and the nightly's digests name this exact build. */
        data class UpToDate(
            val nightly: Nightly,
            val installed: Installed,
        ) : State

        /** Installed, and no digest of the nightly matches the installed APK. */
        data class UpdateAvailable(
            val nightly: Nightly,
            val installed: Installed,
        ) : State

        /** Installed, but the newest build is unknown: offline, refused, or no digests. */
        data class LatestUnknown(
            val installed: Installed,
        ) : State
    }

    /** One row of the page: an app and its [State]. */
    data class Row(
        val app: App,
        val state: State,
    )

    /**
     * Every companion app, in the order the settings list them. The nightly asset prefix is
     * what every adopted repository's release workflow names its APKs after, and the package
     * name is the repository's release `applicationId`, so a row can tell an install from an
     * absent app without asking GitHub for it.
     */
    fun apps(): List<App> =
        listOf(
            App("hoshi", "Hoshi-Reader-Android", "HuangAntimony/Hoshi-Reader-Android", "org.ankiquest.hoshi", "AnkiQuest-Hoshi-nightly-"),
            App(
                "microreview",
                "Micro_Review_for_AnkiDroid",
                "BenoitMarchand/Micro_Review_for_AnkiDroid",
                "org.ankiquest.microreview",
                "AnkiQuest-MicroReview-nightly-",
            ),
            App("ankiblock", "AnkiBlock", "TrimeraDev/AnkiBlock", "org.ankiquest.ankiblock", "AnkiQuest-AnkiBlock-nightly-"),
            App("wear", "AnkiDroid-Wear", "wlky/AnkiDroid-Wear", "org.ankiquest.wear", "AnkiQuest-Wear-nightly-"),
            App("garmanki", "garmanki", "sypianski/garmanki", "org.ankiquest.garmanki", "AnkiQuest-GarmAnki-nightly-"),
            App(
                "ankiconnect",
                "AnkiconnectAndroid",
                "KamWithK/AnkiconnectAndroid",
                "org.ankiquest.ankiconnectandroid",
                "AnkiQuest-AnkiConnectAndroid-nightly-",
            ),
            App("mcp", "ankidroid-mcp", "ankimcp/ankidroid-mcp", "org.ankiquest.ankimcp", "AnkiQuest-Android-MCP-nightly-"),
        )

    /** GitHub writes an asset's digest as `sha256:<hex>`; the bare lowercase hex, or null. */
    fun digest(value: String): String? = value.lowercase().takeIf { DIGEST.matches(it) }?.removePrefix("sha256:")

    /**
     * Reads GitHub's `/releases/tags/nightly` body and keeps every APK of [app] it carries:
     * one per ABI plus the universal one, each with its digest. A release without any of the
     * app's valid APKs is not a nightly, so there is nothing to offer: `null`.
     */
    fun nightly(
        body: String,
        app: App,
    ): Nightly? {
        val release = JSONObject(body)
        if (release.optString("tag_name") != "nightly") {
            return null
        }
        val assets = release.optJSONArray("assets") ?: return null
        val apk =
            (0 until assets.length()).mapNotNull { index ->
                val asset = assets.getJSONObject(index)
                val name = asset.optString("name")
                if (!name.startsWith(app.apkPrefix) || !name.endsWith(".apk")) {
                    return@mapNotNull null
                }
                val url = "${app.releasesUrl}/download/nightly/$name"
                val size = asset.optLong("size")
                if (asset.optString("browser_download_url") != url || size !in 1..Int.MAX_VALUE.toLong()) {
                    return@mapNotNull null
                }
                Asset(name, url, size, digest(asset.optString("digest")))
            }
        if (apk.isEmpty()) {
            return null
        }

        val builtAt =
            release
                .optString("body")
                .substringAfter("built ", "")
                .substringBefore(" UTC")
                .ifEmpty { null }
                ?.let { "$it UTC" }

        return Nightly(apk, builtAt)
    }

    /** The APK to download for [abis]: the first ABI build the release carries, else the universal one. */
    fun asset(
        nightly: Nightly,
        app: App,
        abis: List<String>,
    ): Asset? =
        abis
            .asSequence()
            .map { abi -> nightly.assets.firstOrNull { it.name == "${app.apkPrefix}$abi.apk" } }
            .filterNotNull()
            .firstOrNull()
            ?: nightly.assets.firstOrNull { it.name == "${app.apkPrefix}universal.apk" }

    /** The app's state once its installed APK and the nightly are both known. */
    fun compared(
        installed: Installed,
        nightly: Nightly?,
    ): State =
        when {
            nightly == null || nightly.digests.isEmpty() || installed.digest == null -> State.LatestUnknown(installed)
            installed.digest in nightly.digests -> State.UpToDate(nightly, installed)
            else -> State.UpdateAvailable(nightly, installed)
        }

    /** Updates first, then installed apps, then the rest; catalog order within each group. */
    fun ordered(rows: List<Row>): List<Row> = rows.sortedBy { rank(it.state) }

    /** How many of the rows offer an update. */
    fun updates(rows: List<Row>): Int = rows.count { it.state is State.UpdateAvailable }

    private fun rank(state: State): Int =
        when (state) {
            is State.UpdateAvailable -> 0
            is State.Checking, is State.LatestUnknown, is State.UpToDate -> 1
            is State.NotInstalled -> 2
        }

    private val DISPLAY_NAMES =
        mapOf(
            "hoshi" to "Hoshi",
            "microreview" to "Micro Review",
            "ankiblock" to "AnkiBlock",
            "wear" to "Wear",
            "garmanki" to "GarmAnki",
            "ankiconnect" to "AnkiConnect",
            "mcp" to "AnkiDroid MCP",
        )

    private val DIGEST = Regex("sha256:[0-9a-f]{64}")
}
