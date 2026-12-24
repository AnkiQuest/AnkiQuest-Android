// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Compares defaults the server may change on its own with the app's fallbacks. Runs only in the API
 * contract check, which isn't required to merge (docs/ankiquest-server-data.md).
 */
class AnkiquestServerDefaultsTest {
    @Test
    fun `the server's default reminders are the app's fallbacks`() {
        assumeTrue(System.getenv("ANKIQUEST_CHECK_SERVER_DEFAULTS") == "true")
        val example = assertNotNull(javaClass.classLoader?.getResource("ankiquest-api/reminders.json")).readText()
        assertEquals(AnkiquestCommunity.Reminders.parse(JSONObject()), AnkiquestCommunity.Reminders.parse(JSONObject(example)))
    }
}
