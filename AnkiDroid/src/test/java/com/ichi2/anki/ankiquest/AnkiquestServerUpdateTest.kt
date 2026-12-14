// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.testutils.EmptyApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.IOException
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Update your AnkiQuest server": the one answer to a server that lacks a feature the app requires. */
@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestServerUpdateTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var account: HomeAccount

    @Volatile private var features: Set<String> = AnkiquestCapabilities.REQUIRED

    @Before
    fun prepare() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        AnkiquestCapabilities.forgetMemory()
        server =
            AnkiquestTestServer {
                TestResponse(
                    bytes =
                        JSONObject()
                            .put("version", 1)
                            .put("features", JSONArray(features))
                            .toString()
                            .toByteArray(),
                )
            }
        account = HomeAccount(server.url, "cerro", "secret")
    }

    @After
    fun stop() {
        runCatching { server.close() }
        AnkiquestCapabilities.forgetMemory()
        SharedPreferencesTestHook.override = null
    }

    private fun reported(features: Set<String>) =
        runBlocking {
            this@AnkiquestServerUpdateTest.features = features
            AnkiquestCapabilities.refresh(account)
        }

    @Test
    fun `an outdated server is refused with the update message`() {
        reported(AnkiquestCapabilities.REQUIRED - "messages")

        assertTrue(AnkiquestServerUpdate.refuse(targetContext, account))
        assertEquals(targetContext.getString(R.string.aq_server_outdated), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a current server, or one not asked yet, is not refused`() {
        assertFalse(AnkiquestServerUpdate.refuse(targetContext, account), "not asked yet")

        reported(AnkiquestCapabilities.REQUIRED)
        assertFalse(AnkiquestServerUpdate.refuse(targetContext, account))
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a missing endpoint on an outdated server asks for the update`() {
        reported(setOf("wins"))

        assertEquals(R.string.aq_server_outdated, AnkiquestServerUpdate.message(account, AnkiquestHttpException(HTTP_NOT_FOUND)))
        assertNull(AnkiquestServerUpdate.message(account, AnkiquestHttpException(HTTP_INTERNAL_ERROR)))
        assertNull(AnkiquestServerUpdate.message(account, IOException("offline")))
        assertNull(AnkiquestServerUpdate.message(null, AnkiquestHttpException(HTTP_NOT_FOUND)))
    }

    @Test
    fun `a missing endpoint on a current server is an ordinary error`() {
        reported(AnkiquestCapabilities.REQUIRED)

        assertNull(AnkiquestServerUpdate.message(account, AnkiquestHttpException(HTTP_NOT_FOUND)))
    }
}
