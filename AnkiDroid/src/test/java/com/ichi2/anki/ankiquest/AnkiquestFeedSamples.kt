// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

/** The feed samples that AnkiquestFeedTest in :ankiquest-core uses, read from the test resources both modules share. */
object AnkiquestFeedSamples {
    /** The documented page shape (docs/mobile-api.md), with rows as the server's examples record them. */
    val PAGE = sample("feed_page.json")

    /** `GET /api/activity/{user}?category=messages` as the server's activity_messages.json example answers it. */
    val MESSAGES: String =
        checkNotNull(AnkiquestFeedSamples::class.java.classLoader?.getResource("ankiquest-api/activity_messages.json")).readText()

    private fun sample(name: String): String =
        checkNotNull(AnkiquestFeedSamples::class.java.classLoader?.getResource("ankiquest-samples/$name")).readText()
}
