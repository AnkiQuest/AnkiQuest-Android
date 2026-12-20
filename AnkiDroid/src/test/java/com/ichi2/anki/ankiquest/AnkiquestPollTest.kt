// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.NotificationManager
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.testutils.EmptyApplication
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestPollTest : RobolectricTest() {
    private enum class ReminderReply { NORMAL, FAIL, CHANGE_ACCOUNT }

    private lateinit var server: AnkiquestTestServer
    private lateinit var url: String
    private val requests get() = server.requests.map { it.path }

    @Volatile
    private var inboxStatus = 200

    @Volatile
    private var supportsRename = false

    @Volatile
    private var leaderboardStatus = 200

    @Volatile
    private var avatarStatus = 200

    @Volatile
    private var reviewStatus = 200

    @Volatile
    private var switchAccountDuringAvatars = false

    @Volatile
    private var replaceBoardDuringAvatars = false

    @Volatile
    private var inboxBody = "[]"

    @Volatile
    private var profileBody = "{}"

    @Volatile
    private var reminderBody = "{\"quiet_start\":0,\"quiet_end\":0}"

    @Volatile
    private var reminderReply = ReminderReply.NORMAL

    @Volatile
    private var switchAccountDuringInbox = false

    @Before
    fun startPollingServer() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        // Earlier tests in the same sandbox may have started AnkiDroidApp; start each poll without it.
        Ankiquest.forgetApp()
        mockkObject(AnkiquestWidget, AnkiquestNotifier)
        every { AnkiquestWidget.render(any(), any(), any(), any(), any()) } just Runs
        coEvery { AnkiquestNotifier.onLeaderboard(any()) } just Runs
        every { AnkiquestNotifier.onProfile(any(), any(), any()) } just Runs
        every { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) } just Runs

        server =
            AnkiquestTestServer { request ->
                val path = request.path
                if (path == "/api/avatars" && switchAccountDuringAvatars) {
                    AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "other") }
                }
                if (path == "/api/avatars" && replaceBoardDuringAvatars) {
                    val fetchedAt = cacheKey(AnkiquestWidget.PREF_CACHE_AT)
                    AnkiDroidApp.sharedPrefs().edit {
                        putLong(fetchedAt, AnkiDroidApp.sharedPrefs().getLong(fetchedAt, 0) + 1)
                        putString(cacheKey(AnkiquestWidget.PREF_CACHE), "[{\"user\":\"newer\"}]")
                    }
                }
                val inbox = path.startsWith("/api/notifications/")
                val reminders = path == "/api/community/reminders/cerro"
                if (reminders && reminderReply == ReminderReply.CHANGE_ACCOUNT) {
                    AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_TOKEN, "changed-token") }
                }
                if (inbox && switchAccountDuringInbox) {
                    AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "other") }
                }
                val status =
                    when {
                        inbox -> inboxStatus
                        path == "/api/leaderboard" -> leaderboardStatus
                        path == "/api/avatars" -> avatarStatus
                        path.startsWith("/api/reviews/") -> reviewStatus
                        reminders && reminderReply == ReminderReply.FAIL -> java.net.HttpURLConnection.HTTP_UNAVAILABLE
                        else -> 200
                    }
                val response =
                    when {
                        path == "/api/capabilities" && supportsRename -> """{"version":1,"features":["username_change"]}"""
                        path == "/auth/status" -> """{"member":{"user":"zoe"}}"""
                        inbox -> inboxBody
                        path == "/api/leaderboard" -> "[]"
                        path == "/api/profile/cerro" -> profileBody
                        path == "/api/community/reminders/cerro" -> reminderBody
                        else -> "{}"
                    }
                TestResponse.json(response, status)
            }
        url = server.url
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, url)
            putString(AnkiquestPreferences.PREF_USER, "cerro")
            putString(AnkiquestPreferences.PREF_TOKEN, "test-token")
        }
    }

    private fun cacheKey(base: String) = scopedKey(base, HomeAccount.current()?.scope)

    @Test
    @Config(sdk = [32])
    fun `quiet hours hold streak alert`() =
        runBlocking {
            val manager = assertNotNull(targetContext.getSystemService<NotificationManager>())
            reminderBody = "{\"quiet_start\":22,\"quiet_end\":9}"
            profileBody = warningProfile().toString()
            every { AnkiquestNotifier.onProfile(any(), any(), any()) } answers { callOriginal() }
            mockkObject(AnkiquestIcon)
            every { AnkiquestIcon.update(any(), any(), any(), any()) } just Runs
            try {
                assertEquals(Result.success(), worker().doWork())
                assertEquals(0, shadowOf(manager).size(), "Quiet hours must hold the local warning")
                assertFalse(AnkiDroidApp.sharedPrefs().contains(cacheKey(AnkiquestNotifier.PREF_STREAK_DAY)))
                // The upload and the later profile fetch both keep their icon refresh.
                verify(exactly = 1) { AnkiquestIcon.update(any(), match { it.length() == 0 }, any(), any()) }
                verify(exactly = 1) { AnkiquestIcon.update(any(), match { it.toString() == profileBody }, any(), any()) }

                // Leaving quiet hours may deliver it once if the study day is still open.
                reminderBody = "{\"quiet_start\":22,\"quiet_end\":22}"
                reminderReply = ReminderReply.FAIL
                assertEquals(Result.success(), worker().doWork())
                assertEquals(0, shadowOf(manager).size(), "A failed settings read must not bypass quiet hours")
                assertFalse(AnkiDroidApp.sharedPrefs().contains(cacheKey(AnkiquestNotifier.PREF_STREAK_DAY)))
                reminderReply = ReminderReply.NORMAL
                assertEquals(Result.success(), worker().doWork())
                assertEquals(1, shadowOf(manager).size())
                manager.cancelAll()
                assertEquals(Result.success(), worker().doWork())
                assertEquals(0, shadowOf(manager).size())
            } finally {
                unmockkObject(AnkiquestIcon)
            }
        }

    @Test
    fun `poll upload refreshes icon before app start`() =
        runBlocking {
            mockkObject(AnkiquestIcon)
            every { AnkiquestIcon.update(any(), any(), any(), any()) } just Runs
            try {
                assertEquals(Result.success(), worker().doWork())

                // The upload's empty answer reaches the icon with the worker's context.
                verify(exactly = 1) { AnkiquestIcon.update(any(), match { it.length() == 0 }, any(), any()) }
            } finally {
                unmockkObject(AnkiquestIcon)
            }
        }

    @Test
    fun `quiet lookup stays account bound`() =
        runBlocking {
            profileBody = warningProfile().toString()
            reminderReply = ReminderReply.CHANGE_ACCOUNT
            assertEquals(Result.success(), worker().doWork())
            verify(exactly = 0) { AnkiquestNotifier.onProfile(any(), any(), any()) }
        }

    private fun warningProfile(): JSONObject =
        JSONObject()
            .put("local_hour", 2)
            .put("at_risk", true)
            .put("day_ends_at", TimeManager.time.intTimeMS() + 90 * 60_000L)
            .put("streak_warning", JSONObject().put("title", "Streak ending").put("body", "Study soon"))

    @After
    fun stopPollingServer() {
        if (::server.isInitialized) {
            server.close()
        }
        unmockkObject(AnkiquestWidget, AnkiquestNotifier)
        SharedPreferencesTestHook.override = null
    }

    @Test
    fun `widget rendering failure does not prevent inbox delivery`() =
        runBlocking {
            every { AnkiquestWidget.render(any(), any(), any(), any(), any()) } throws IllegalStateException("Widget unavailable")

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), any()) }
        }

    @Test
    fun `pending reviews are uploaded before scores are fetched`() =
        runBlocking {
            assertEquals(Result.success(), worker().doWork())

            val upload = requests.indexOf("/api/reviews/cerro")
            assertTrue(upload >= 0)
            assertTrue(upload < requests.indexOf("/api/leaderboard"))
        }

    @Test
    fun `poll checks the token owner only after an unauthorized inbox`() =
        runBlocking {
            supportsRename = true
            AnkiquestCapabilities.refresh(assertNotNull(HomeAccount.current()))
            assertEquals(Result.success(), worker().doWork())
            assertFalse("/auth/status" in requests)
            inboxStatus = 403
            assertEquals(Result.success(), worker().doWork())
            assertFalse("/auth/status" in requests)

            inboxStatus = 401
            assertEquals(Result.retry(), worker().doWork())
            assertEquals(1, requests.count { it == "/auth/status" })
            assertEquals("zoe", HomeAccount.current()?.user)
        }

    @Test
    fun `polling keeps the server capabilities current after the inbox`() =
        runBlocking {
            assertEquals(Result.success(), worker().doWork())

            val capabilities = requests.indexOf("/api/capabilities")
            assertTrue(capabilities > requests.indexOfFirst { it.startsWith("/api/notifications/") })
            assertFalse(AnkiquestCapabilities.has(assertNotNull(HomeAccount.current()), "cookie_session"))
            server.requests.clear()
            assertEquals(Result.success(), worker().doWork())
            assertTrue(requests.none { it == "/api/capabilities" }, "fresh capabilities are not asked again")
        }

    @Test
    fun `a failed upload does not stop polling`() =
        runBlocking {
            reviewStatus = 503

            assertEquals(Result.success(), worker().doWork())

            assertTrue(requests.contains("/api/reviews/cerro"))
            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), any()) }
        }

    @Test
    fun `inbox health records only successful syncs for the current account`() =
        runBlocking {
            assertNull(AnkiquestNotificationHealth.lastSuccessfulSync())
            assertEquals(Result.success(), worker().doWork())
            val synced = assertNotNull(AnkiquestNotificationHealth.lastSuccessfulSync())
            assertTrue(synced > 0L)

            AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "other") }
            assertNull(AnkiquestNotificationHealth.lastSuccessfulSync())
            AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "cerro") }
            assertEquals(synced, AnkiquestNotificationHealth.lastSuccessfulSync())
        }

    @Test
    fun `failed inbox sync does not claim success`() =
        runBlocking {
            inboxStatus = 503
            assertEquals(Result.retry(), worker().doWork())
            assertNull(AnkiquestNotificationHealth.lastSuccessfulSync())
        }

    @Test
    fun `corrupt cached leaderboard does not prevent inbox delivery`() =
        runBlocking {
            leaderboardStatus = 503
            AnkiDroidApp.sharedPrefs().edit { putString(cacheKey(AnkiquestWidget.PREF_CACHE), "invalid JSON") }

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), any()) }
        }

    @Test
    fun `leaderboard notification failure does not prevent inbox delivery`() =
        runBlocking {
            coEvery { AnkiquestNotifier.onLeaderboard(any()) } throws JSONException("Incomplete leaderboard")

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), any()) }
        }

    @Test
    fun `temporary inbox server failure requests worker retry`() =
        runBlocking {
            inboxStatus = 503

            assertEquals(Result.retry(), worker().doWork())

            verify(exactly = 0) { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) }
        }

    @Test
    fun `inbox rate limiting requests worker retry`() =
        runBlocking {
            inboxStatus = 429

            assertEquals(Result.retry(), worker().doWork())
        }

    @Test
    fun `inbox request timeout requests worker retry`() =
        runBlocking {
            inboxStatus = 408

            assertEquals(Result.retry(), worker().doWork())
        }

    @Test
    fun `inbox network failure requests worker retry`() =
        runBlocking {
            server.close()

            assertEquals(Result.retry(), worker().doWork())
        }

    @Test
    fun `invalid credentials and unsupported inbox do not request network retry`() =
        runBlocking {
            for (status in listOf(401, 403, 404)) {
                inboxStatus = status
                assertEquals(Result.success(), worker().doWork(), "HTTP $status needs settings or server support")
            }
            verify(exactly = 0) { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) }
        }

    @Test
    fun `malformed inbox payload does not request network retry or deliver messages`() =
        runBlocking {
            inboxBody = "invalid JSON"

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 0) { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) }
        }

    @Test
    fun `missing token skips inbox and succeeds without retry`() =
        runBlocking {
            AnkiDroidApp.sharedPrefs().edit { remove(AnkiquestPreferences.PREF_TOKEN) }

            assertEquals(Result.success(), worker().doWork())

            assertTrue(requests.none { it.startsWith("/api/notifications/") || it.startsWith("/api/reviews/") })
            verify(exactly = 0) { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) }
        }

    @Test
    fun `inbox response retains its captured account when settings change`() =
        runBlocking {
            val expectedScope = requireNotNull(HomeAccount.current()).scope
            switchAccountDuringInbox = true

            assertEquals(Result.success(), worker().doWork())

            assertEquals("other", HomeAccount.current()?.user)
            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), expectedScope) }
            verify(exactly = 0) { AnkiquestNotifier.onDeckCompletions(any(), "$url/other", any(), any()) }
            assertTrue(requests.none { it == "/api/avatars" })
        }

    @Test
    fun `cancellation during profile work is propagated before fetching inbox`() =
        runBlocking {
            every { AnkiquestNotifier.onProfile(any(), any(), any()) } throws CancellationException("Worker stopped")

            assertFailsWith<CancellationException> { worker().doWork() }

            assertTrue(requests.none { it.startsWith("/api/notifications/") })
        }

    @Test
    fun `cancellation during inbox delivery is propagated`(): Unit =
        runBlocking {
            every { AnkiquestNotifier.onDeckCompletions(any(), any(), any(), any()) } throws CancellationException("Worker stopped")

            assertFailsWith<CancellationException> { worker().doWork() }
        }

    @Test
    fun `photo failure happens after inbox delivery and cannot request retry`() =
        runBlocking {
            val expectedScope = requireNotNull(HomeAccount.current()).scope
            avatarStatus = 503

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestNotifier.onDeckCompletions(any(), "$url/cerro", any(), expectedScope) }
            val inbox = requests.indexOfFirst { it.startsWith("/api/notifications/") }
            assertTrue(inbox >= 0)
            assertTrue(requests.indexOf("/api/avatars") > inbox)
        }

    @Test
    fun `account change during optional photos cannot redraw the old board`() =
        runBlocking {
            switchAccountDuringAvatars = true

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestWidget.render(any(), any(), any(), any(), any()) }
        }

    @Test
    fun `older photo fetch cannot overwrite a newer cached leaderboard`() =
        runBlocking {
            replaceBoardDuringAvatars = true

            assertEquals(Result.success(), worker().doWork())

            verify(exactly = 1) { AnkiquestWidget.render(any(), any(), any(), any(), any()) }
        }

    private fun worker(): AnkiquestPollWorker = TestListenableWorkerBuilder<AnkiquestPollWorker>(targetContext).build()
}
