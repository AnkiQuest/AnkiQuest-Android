// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.createBitmap
import androidx.core.view.allViews
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.preferences.PreferencesActivity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.ichi2.anki.R as AnkiDroidR

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33], qualifiers = "w320dp-h640dp")
class AnkiquestFeedActivityTest : RobolectricTest() {
    private val identity = HomeAccount("https://anki.example.test", "member", "secret")
    private val page = AnkiquestFeed.parsePage(JSONObject(AnkiquestFeedSamples.PAGE))

    @Before
    fun prepareFeed() {
        mockkObject(AnkiquestSocial, AnkiquestHomeData, AnkiquestFeed, AnkiquestShare, HomeAccount.Companion)
        coEvery { AnkiquestSocial.overview(any()) } throws IOException("overview unavailable")
        every { HomeAccount.current(any()) } returns identity
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns page
        coEvery { AnkiquestFeed.markRead(identity, any()) } returns Unit
        coEvery { AnkiquestFeed.markAllRead(identity, any()) } returns Unit
        coEvery { AnkiquestFeed.cheer(identity, any()) } returns false
        coEvery { AnkiquestFeed.reply(identity, any(), any()) } returns "Cerro"
        every { AnkiquestShare.picture(any()) } returns createBitmap(4, 4)
    }

    @After
    fun clearFeedMocks() {
        unmockkObject(AnkiquestSocial, AnkiquestHomeData, AnkiquestFeed, AnkiquestShare, HomeAccount.Companion)
    }

    @Test
    fun `the feed shows friends' wins, cheers, replies and invitations`() {
        val feed = launch()
        assertTrue(feed.hasText("🎉 Cerro shared a win"))
        assertTrue(feed.hasText("7 day streak!: “A week in a row.”"))
        assertTrue(feed.hasText("🎉 Cerro cheered: “Daily goal reached!”"))
        assertFalse(feed.hasText("“Daily goal reached!”"), "a cheer's body is in its heading")
        assertTrue(feed.hasText("Cerro replied"))
        assertFalse(feed.hasText(feed.getString(R.string.aq_reports_title)))
        assertTrue(feed.hasText("Spanish is done for today."), "the message a reply answers is quoted")
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_reply_sent)))
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_needs_action_count, 1)))
        assertEquals(
            1,
            feed.views<TextView>().count { it.text.toString() == "Challenge invitation" },
            "the invitation is shown once, first",
        )
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_cheered)), "an already cheered win says so")
        advanceRobolectricLooperUntil {
            feed.views<ImageView>().any {
                it.contentDescription ==
                    feed.getString(R.string.aq_feed_card, "🎉 Cerro shared a win")
            }
        }
    }

    @Test
    fun `report appears only on an eligible row when enabled for the test account`() {
        mockkObject(AnkiquestReports)
        try {
            every { AnkiquestReports.available(identity) } returns true
            val messages =
                AnkiquestFeed.parsePage(
                    JSONObject(
                        """{"items":[{"kind":"message","sender":"other","id":1},{"kind":"message","sender":"member","id":2}]}""",
                    ),
                )
            coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns messages
            val feed = launch()
            assertEquals(1, feed.views<TextView>().count { it.text.toString() == feed.getString(R.string.aq_reports_title) })
        } finally {
            unmockkObject(AnkiquestReports)
        }
    }

    @Test
    fun `a received share shows the friend's note once below the original caption`() {
        val recipient = identity.copy(user = "cerro")
        val recording = assertNotNull(javaClass.classLoader?.getResource("ankiquest-api/activity_share_note.json"))
        val response = JSONObject(recording.readText(Charsets.UTF_8))
        val share = response.getJSONArray("items").getJSONObject(0)
        every { HomeAccount.current(any()) } returns recipient
        coEvery { AnkiquestFeed.page(recipient, any(), any(), any()) } returns AnkiquestFeed.parsePage(response)

        val feed = launch(recipient.notificationAccount)
        val caption = share.getString("body")
        val note = share.getString("note")
        val row = feed.views<TextView>().single { it.text.toString() == caption }.parent as View
        val texts =
            row.allViews
                .filterIsInstance<TextView>()
                .map { it.text.toString() }
                .toList()
        assertEquals(1, texts.count { it == note })
        assertEquals(texts.indexOf(caption) + 1, texts.indexOf(note))
        coVerify(exactly = 1) { AnkiquestFeed.page(recipient, any(), any(), any()) }

        every { HomeAccount.current(any()) } returns identity
        val other = launch(recipient.notificationAccount)
        assertTrue(other.hasText(other.getString(R.string.aq_home_account_route_changed)))
        assertFalse(other.hasText(note))

        every { HomeAccount.current(any()) } returns recipient
        share.remove("note")
        coEvery { AnkiquestFeed.page(recipient, any(), any(), any()) } returns AnkiquestFeed.parsePage(response)
        val withoutNote = launch(recipient.notificationAccount)
        assertTrue(withoutNote.hasText(caption))
        assertFalse(withoutNote.hasText(note))
    }

    @Test
    fun `a locked feed asks to study and sync instead of saying all caught up`() {
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns
            page.copy(items = emptyList(), attention = emptyList(), lock = AnkiquestLock.UPLOAD_FIRST)
        val feed = launch()
        assertTrue(feed.hasText(feed.getString(R.string.aq_upload_first)))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_empty)))
    }

    @Test
    fun `a feed unlocked by the first upload drops the line on refresh`() {
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns
            page.copy(items = emptyList(), attention = emptyList(), lock = AnkiquestLock.UPLOAD_FIRST)
        val feed = launch()
        assertTrue(feed.hasText(feed.getString(R.string.aq_upload_first)))

        // The upload reached the server, which now shows friends' moments.
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns page
        feed.findViewById<View>(AnkiDroidR.id.aq_feed_refresh).performClick()
        advanceRobolectricLooperUntil { !feed.findViewById<View>(R.id.aq_friends_feed_loading).isVisible }

        assertFalse(feed.hasText(feed.getString(R.string.aq_upload_first)))
        assertTrue(feed.hasText("🎉 Cerro shared a win"))
    }

    @Test
    fun `cheering a friend's deck completion sends a cheer and shows it`() {
        val completion =
            AnkiquestFeed.item(
                JSONObject()
                    .put("id", 31)
                    .put("title", "Cerro finished Spanish")
                    .put("body", "Spanish is done for today.")
                    .put("created_at", 1793183400)
                    .put("sender", "cerro")
                    .put("kind", "completion"),
            )!!
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns page.copy(items = listOf(completion), attention = emptyList())
        val feed = launch()
        feed.click(feed.getString(R.string.ankiquest_cheer))
        coVerify { AnkiquestFeed.cheer(identity, completion) }
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_cheer_sent)))
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_cheered)))
        assertFalse(feed.hasText(feed.getString(R.string.ankiquest_cheer)))
    }

    @Test
    fun `a quick reply answers the row and marks it read`() {
        val share = page.items[1]
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns
            page.copy(items = listOf(share), attention = emptyList(), unread = 1)
        val feed = launch()
        feed.click(feed.getString(R.string.ankiquest_reply_cheer))
        coVerify { AnkiquestFeed.reply(identity, share, "Good job!") }
        coVerify { AnkiquestFeed.markRead(identity, listOf(6L)) }
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_reply_done)))
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_reply_sent)))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_mark_read)))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_mark_all_read)), "nothing unread is left")
    }

    @Test
    fun `a deck alert can stop its sender and Undo without opening settings`() {
        val completion =
            AnkiquestFeed.item(
                JSONObject()
                    .put("id", 31)
                    .put("title", "Cerro finished Spanish")
                    .put("body", "Spanish is done for today.")
                    .put("created_at", 1793183400)
                    .put("sender", "cerro")
                    .put("kind", "completion"),
            )!!
        val repository = mockk<SubscriptionRepository>()
        val settings = IncomingSubscriptions(true, setOf("other"), listOf(IncomingSender("cerro", "Cerro")))
        mockkObject(AnkiquestSubscriptions)
        try {
            every { AnkiquestSubscriptions.repository } returns repository
            coEvery { repository.load(identity) } returns settings
            coEvery { repository.setSubscribed(identity, "cerro", false) } returns
                settings.copy(unsubscribedSenders = setOf("other", "cerro"))
            coEvery { repository.setSubscribed(identity, "cerro", true) } returns settings
            coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns
                page.copy(items = listOf(completion), attention = emptyList())
            val feed = launch()
            feed.views<TextView>().first { it.text.toString() == feed.getString(R.string.aq_deck_alerts_stop, "cerro") }.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            coVerify(exactly = 1) { repository.setSubscribed(identity, "cerro", false) }
            assertFalse(
                feed.hasText(feed.getString(R.string.aq_deck_alerts_stop, "cerro")),
                "A stopped sender must not keep the Stop action",
            )
            assertEquals(null, shadowOf(feed).nextStartedActivity)
            assertNotNull(feed.findViewById<View>(com.google.android.material.R.id.snackbar_action)).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            coVerify(exactly = 1) { repository.setSubscribed(identity, "cerro", true) }
            assertTrue(feed.hasText(feed.getString(R.string.aq_deck_alerts_stop, "cerro")))
        } finally {
            unmockkObject(AnkiquestSubscriptions)
        }
    }

    @Test
    fun `a late mute result cannot replace a newer deck alert Undo`() {
        val friend = AnkiquestSocial.Person("friend", "Friend")
        val overview = AnkiquestSocial.Overview(listOf(friend), emptyList(), emptyList(), emptyList(), emptyList(), true)
        val muted = CompletableDeferred<AnkiquestSocial.Overview>()
        coEvery { AnkiquestSocial.overview(identity) } returns overview
        coEvery { AnkiquestSocial.change(identity, AnkiquestSocial.Change.Mute("friend")) } coAnswers { muted.await() }
        coEvery { AnkiquestSocial.change(identity, AnkiquestSocial.Change.Unmute("friend")) } returns overview
        val completion =
            AnkiquestFeed.item(
                JSONObject()
                    .put("id", 31)
                    .put("title", "Cerro finished Spanish")
                    .put("body", "Spanish is done for today.")
                    .put("created_at", 1793183400)
                    .put("sender", "cerro")
                    .put("kind", "completion"),
            )!!
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns
            page.copy(items = listOf(completion), attention = emptyList())
        val repository = mockk<SubscriptionRepository>()
        val settings = IncomingSubscriptions(true, emptySet(), listOf(IncomingSender("cerro", "Cerro")))
        mockkObject(AnkiquestSubscriptions)
        try {
            every { AnkiquestSubscriptions.repository } returns repository
            coEvery { repository.load(identity) } returns settings
            coEvery { repository.setSubscribed(identity, "cerro", false) } returns
                settings.copy(unsubscribedSenders = setOf("cerro"))
            coEvery { repository.setSubscribed(identity, "cerro", true) } returns settings
            val feed = launch()
            feed
                .findViewById<View>(AnkiDroidR.id.aq_feed_content)
                .allViews
                .filterIsInstance<TextView>()
                .first { it.text.toString() == feed.getString(R.string.aq_friends_mute) }
                .performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            coVerify(exactly = 1) { AnkiquestSocial.change(identity, AnkiquestSocial.Change.Mute("friend")) }
            feed.views<TextView>().first { it.text.toString() == feed.getString(R.string.aq_deck_alerts_stop, "cerro") }.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

            // The older write finishes after Stop; its stale Undo must not replace the latest one.
            muted.complete(overview.copy(muted = listOf(friend)))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertEquals(
                feed.getString(R.string.aq_deck_alerts_stopped, "cerro"),
                feed.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).text.toString(),
            )
            assertNotNull(feed.findViewById<View>(com.google.android.material.R.id.snackbar_action)).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            coVerify(exactly = 1) { repository.setSubscribed(identity, "cerro", true) }
            coVerify(exactly = 0) { AnkiquestSocial.change(identity, AnkiquestSocial.Change.Unmute("friend")) }
        } finally {
            unmockkObject(AnkiquestSubscriptions)
        }
    }

    @Test
    fun `a failed reply says why and keeps the reply buttons`() {
        coEvery { AnkiquestFeed.reply(identity, any(), any()) } throws IOException("offline")
        val feed = launch()
        feed.click(feed.getString(R.string.ankiquest_reply_cheer))
        assertTrue(
            feed.hasText(
                feed.getString(
                    R.string.aq_feed_failed_because,
                    feed.getString(R.string.aq_feed_reply_failed),
                    feed.getString(R.string.aq_feed_offline),
                ),
            ),
        )
        assertTrue(feed.views<TextView>().any { it.text.toString() == feed.getString(R.string.ankiquest_reply_cheer) && it.isEnabled })
    }

    @Test
    fun `mark all as read marks through the newest row`() {
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_mark_all_read))
        coVerify { AnkiquestFeed.markAllRead(identity, 42) }
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_all_read)))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_mark_all_read)))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_mark_read)))
    }

    @Test
    fun `filters ask the server for that category or unread rows`() {
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_messages))
        coVerify { AnkiquestFeed.page(identity, AnkiquestFeed.Category.MESSAGES, false, null) }
        feed.click(feed.getString(R.string.aq_feed_unread_only))
        coVerify { AnkiquestFeed.page(identity, AnkiquestFeed.Category.MESSAGES, true, null) }
    }

    @Test
    fun `earlier activity is appended`() {
        val older = page.items[3].copy(id = 4, title = "An older message")
        coEvery { AnkiquestFeed.page(identity, any(), any(), 5) } returns page.copy(items = listOf(older), nextBefore = null)
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_more))
        assertTrue(feed.hasText("An older message"))
        assertTrue(feed.hasText("🎉 Cerro shared a win"))
        assertFalse(feed.hasText(feed.getString(R.string.aq_feed_more)))
    }

    @Test
    fun `an invitation opens its goal and is marked read`() {
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_view_invitation))
        val opened = assertNotNull(shadowOf(feed).nextStartedActivity)
        assertEquals(AnkiquestChallengesActivity::class.java.name, opened.component?.className)
        assertEquals(8L, opened.getLongExtra(AnkiquestChallengesActivity.EXTRA_CHALLENGE, 0))
        coVerify { AnkiquestFeed.markRead(identity, listOf(42L)) }
    }

    @Test
    fun `a group invitation is joined or declined from the feed`() {
        val invited = AnkiquestFeed.parsePage(JSONObject(AnkiquestFeedSamples.MESSAGES))
        val club = AnkiquestSocial.Group(1, "Spanish club", owner = false, invite = null, members = emptyList())
        val joined = AnkiquestSocial.Overview(emptyList(), emptyList(), emptyList(), emptyList(), listOf(club), public = true)
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } returns invited
        coEvery { AnkiquestSocial.change(identity, any()) } returns joined

        // Joining answers the invitation and marks it read.
        val feed = launch()
        assertTrue(feed.hasText("Want to do the verbs together?"), "a friend's message is listed")
        feed.click(feed.getString(R.string.aq_friends_join))
        coVerify(exactly = 1) { AnkiquestSocial.change(identity, AnkiquestSocial.Change.AcceptInvite(1)) }
        assertTrue(feed.hasText(feed.getString(R.string.aq_friends_joined, "Spanish club")))
        assertFalse(feed.hasText(feed.getString(R.string.aq_friends_join)), "an answered invitation offers nothing more")

        // Declining sends its own answer.
        coEvery { AnkiquestSocial.change(identity, any()) } returns joined.copy(groups = emptyList())
        val again = launch()
        again.click(again.getString(R.string.aq_challenges_decline))
        coVerify(exactly = 1) { AnkiquestSocial.change(identity, AnkiquestSocial.Change.DeclineInvite(1)) }
        assertTrue(again.hasText(again.getString(R.string.aq_feed_invite_declined)))
    }

    @Test
    fun `sent messages are a tab of their own`() {
        coEvery { AnkiquestFeed.sent(identity, any()) } returns
            AnkiquestFeed.SentPage(listOf(AnkiquestFeed.Sent("cerro", page.items[3].copy(body = "Well done!", readAt = null))), null)
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_sent))
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_sent_to, "cerro")))
        assertTrue(feed.hasText("Well done!"))
        assertTrue(feed.hasTextContaining(feed.getString(R.string.aq_feed_not_seen)))
        assertFalse(feed.hasText("🎉 Cerro shared a win"))
    }

    @Test
    fun `offline and refused feeds say what to do`() {
        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } throws IOException("offline")
        val offline = launch()
        assertTrue(offline.hasText(offline.getString(R.string.aq_feed_offline)))

        coEvery { AnkiquestFeed.page(identity, any(), any(), any()) } throws AnkiquestHttpException(401)
        val refused = launch()
        assertTrue(refused.hasText(refused.getString(R.string.aq_home_auth)))
        refused.click(refused.getString(R.string.aq_home_settings))
        assertEquals(PreferencesActivity::class.java.name, shadowOf(refused).nextStartedActivity.component?.className)
    }

    @Test
    fun `without an account the feed asks to connect`() {
        every { HomeAccount.current(any()) } returns null
        val feed = launch()
        assertTrue(feed.hasText(feed.getString(R.string.aq_feed_connect)))
        coVerify(exactly = 0) { AnkiquestFeed.page(any(), any(), any(), any()) }
    }

    @Test
    fun `a notification for another account shows this account's feed and says so`() {
        val feed = launch("https://other.example.test/member")
        assertTrue(feed.hasText(feed.getString(R.string.aq_home_account_route_changed)))
        assertTrue(feed.hasText("🎉 Cerro shared a win"))
        assertFalse(launch(identity.notificationAccount).hasText(feed.getString(R.string.aq_home_account_route_changed)))
    }

    @Test
    fun `refreshing while marking all read keeps the button waiting`() {
        val answer = CompletableDeferred<Unit>()
        coEvery { AnkiquestFeed.markAllRead(identity, any()) } coAnswers { answer.await() }
        val feed = launch()
        feed.click(feed.getString(R.string.aq_feed_mark_all_read))

        feed.findViewById<View>(AnkiDroidR.id.aq_feed_refresh).performClick()
        advanceRobolectricLooperUntil { !feed.findViewById<View>(R.id.aq_friends_feed_loading).isVisible }
        val markAll = feed.views<TextView>().first { it.text.toString() == feed.getString(R.string.aq_feed_mark_all_read) }
        assertFalse(markAll.isEnabled, "marking all read could be sent twice")

        answer.complete(Unit)
        advanceRobolectricLooperUntil { feed.hasText(feed.getString(R.string.aq_feed_all_read)) }
        coVerify(exactly = 1) { AnkiquestFeed.markAllRead(identity, any()) }
    }

    private fun launch(account: String? = null): AnkiquestFriendsActivity =
        startRegularActivity<AnkiquestFriendsActivity>(AnkiquestFriendsSections.feedIntent(targetContext, account))
            .also { feed -> advanceRobolectricLooperUntil { !feed.findViewById<View>(R.id.aq_friends_feed_loading).isVisible } }

    private inline fun <reified T : View> AnkiquestFriendsActivity.views(): List<T> =
        findViewById<View>(R.id.aq_friends_feed_content).allViews.filterIsInstance<T>().toList()

    private fun AnkiquestFriendsActivity.hasText(value: String): Boolean = views<TextView>().any { it.text.toString() == value }

    private fun AnkiquestFriendsActivity.hasTextContaining(value: String): Boolean =
        views<TextView>().any { it.text.toString().contains(value) }

    private fun AnkiquestFriendsActivity.click(label: String) {
        val control = views<TextView>().first { it.text.toString() == label && it.isClickable }
        assertTrue(control.isEnabled, label)
        control.performClick()
        advanceRobolectricLooperUntil { !findViewById<View>(R.id.aq_friends_feed_loading).isVisible }
        advanceRobolectricLooper()
    }
}
