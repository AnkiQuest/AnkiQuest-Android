// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.ContentValues
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import anki.scheduler.CardAnswer.Rating
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.CollectionManager
import com.ichi2.anki.CollectionOperation
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.FlashCardsContract
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.provider.CardContentProvider
import com.ichi2.testutils.EmptyApplication
import com.ichi2.testutils.grantPermissions
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PREF_LEGACY_MARK = "ankiquestUploadedThrough"
private const val PREF_LEGACY_RECENT = "ankiquestRecentUploads"

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestUploadTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var url: String
    private var unsharedDeck = 0L
    private val requests get() =
        server.requests.map { UploadRequest(it.method, it.path, it.authorization, it.body.takeIf(String::isNotEmpty)?.let(::JSONObject)) }

    @Volatile
    private var enabledDeck = "1"

    @Volatile
    private var settingsStatus = 200

    @Volatile
    private var replyStatus = 200

    @Volatile
    private var reviewStatus = 200

    @Volatile
    private var noticedConquests = JSONArray()

    private enum class ReplyOwner { CURRENT, CHANGED }

    @Volatile
    private var replyOwner = ReplyOwner.CURRENT

    private data class UploadRequest(
        val method: String,
        val path: String,
        val authorization: String?,
        val body: JSONObject?,
    )

    @Before
    fun startServer() {
        // Polling has its own AnkiquestPollTest coverage and must not outlive this fixture's
        // HTTP server or WorkManager database when an upload requests a widget refresh.
        mockkObject(AnkiquestWidget)
        every { AnkiquestWidget.requestUpdate(any()) } just Runs
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.reset()
        addBasicNote()
        col.sched.answerCard(col.sched.card!!, Rating.EASY)
        unsharedDeck = col.decks.id("Geography")
        server =
            AnkiquestTestServer { request ->
                val path = request.path
                val settings = path.startsWith("/api/decks/")
                if (settings && request.method == "POST" && replyOwner == ReplyOwner.CHANGED) {
                    configureAccount("other", "second-token")
                }
                val answering = path.startsWith("/api/reply/")
                val response =
                    when {
                        settings -> deckSettings()
                        answering -> JSONObject().put("sent_to", "Aldana")
                        else -> profile()
                    }
                val status =
                    when {
                        settings -> settingsStatus
                        answering -> replyStatus
                        else -> reviewStatus
                    }
                TestResponse.json(response, status)
            }
        url = server.url
        configureAccount("cerro", "first-token")
        AnkiDroidApp.sharedPrefs().edit {
            remove(PREF_LEGACY_MARK)
            remove(PREF_LEGACY_RECENT)
        }
    }

    @After
    fun stopServer() {
        try {
            if (::server.isInitialized) {
                server.close()
            }
        } finally {
            unmockkObject(AnkiquestWidget)
            SharedPreferencesTestHook.override = null
        }
    }

    @Test
    fun `a reply carries the message to the server and names who heard it`() =
        runBlocking {
            val account = HomeAccount.current()!!
            assertEquals("Aldana", AnkiquestFeed.reply(7, "Good job!", account.notificationAccount, account.scope))

            val sent = requests.single { it.path == "/api/reply/cerro" }
            assertEquals("POST", sent.method)
            assertEquals("Bearer first-token", sent.authorization)
            assertEquals(7L, sent.body!!.getLong("notification"))
            assertEquals("Good job!", sent.body.getString("message"))
        }

    @Test
    fun `a refused reply is reported at once and a broken one is retried`() =
        runBlocking {
            val data =
                Data
                    .Builder()
                    .putLong(AnkiquestReply.EXTRA_NOTIFICATION, 7)
                    .putInt(AnkiquestReply.EXTRA_TAG, 5_140_007)
                    .putString(AnkiquestReply.EXTRA_TITLE, "Deck complete")
                    .putString(AnkiquestReply.EXTRA_BODY, "Cerro has finished Spanish for today.")
                    .putString(AnkiquestReply.EXTRA_MESSAGE, "Good job!")
                    .putString(AnkiquestReply.EXTRA_REPLY_ACCOUNT, HomeAccount.current()!!.notificationAccount)
                    .putString(AnkiquestReply.EXTRA_REPLY_SCOPE, HomeAccount.current()!!.scope)
                    .build()
            assertEquals(AnkiquestReply.Outcome.SENT, AnkiquestReply.run(targetContext, data, 0))

            replyStatus = 404
            assertEquals(AnkiquestReply.Outcome.FAILED, AnkiquestReply.run(targetContext, data, 0))
            replyStatus = 503
            assertEquals(AnkiquestReply.Outcome.RETRY, AnkiquestReply.run(targetContext, data, 0))
            assertEquals(
                AnkiquestReply.Outcome.FAILED,
                AnkiquestReply.run(targetContext, data, AnkiquestReply.ATTEMPTS - 1),
            )
        }

    @Test
    fun `notification settings sends an explicit complete catalog`() =
        runBlocking {
            Ankiquest.deckNotificationSettings()

            val upload = reviewUpload()
            assertEquals(setOf("1", unsharedDeck.toString()), deckIds(upload))
            assertTrue(upload.optBoolean("catalog"), "Only an explicit complete catalog may prune deleted decks")
        }

    @Test
    fun `opening notification settings never announces a completed shared deck`() =
        runBlocking {
            AnkiDroidApp.sharedPrefs().edit {
                putBoolean("ankiquestInitialSyncDone:$url/cerro", true)
            }

            Ankiquest.deckNotificationSettings()

            val upload = reviewUpload()
            assertTrue(upload.getBoolean("silent"), "Opening settings must not notify selected recipients")
            val decks = upload.getJSONArray("decks")
            val completed = (0 until decks.length()).map { decks.getJSONObject(it) }.single { it.getString("id") == "1" }
            assertEquals(0L, completed.getLong("remaining"))
            assertEquals(1L, completed.getLong("reviewed_today"))
        }

    @Test
    fun `review uploads include only authenticated enabled decks`() =
        runBlocking {
            uploadReviews()

            val upload = reviewUpload()
            assertEquals(setOf("1"), deckIds(upload))
            assertFalse(upload.optBoolean("catalog"), "A partial progress update must not prune other decks")
            assertEquals(1, upload.getJSONArray("reviews").length())
            assertEquals("Bearer first-token", requests.single { it.path == "/api/decks/cerro" }.authorization)
        }

    @Test
    fun `no enabled decks sends reviews without deck progress`() =
        runBlocking {
            enabledDeck = ""

            uploadReviews()

            assertFalse(reviewUpload().has("decks"))
            assertEquals(1, reviewUpload().getJSONArray("reviews").length())
        }

    @Test
    fun `failed settings lookup preserves reviews without sharing unselected progress`() =
        runBlocking {
            settingsStatus = 503

            uploadReviews()

            assertFalse(reviewUpload().has("decks"))
            assertEquals(1, reviewUpload().getJSONArray("reviews").length())
            assertEquals(1, requests.count { it.path == "/api/decks/cerro" })
        }

    @Test
    fun `account changes use the new authenticated sharing selection`() =
        runBlocking {
            uploadReviews()
            server.requests.clear()
            configureAccount("other", "second-token")
            enabledDeck = unsharedDeck.toString()

            uploadReviews()

            assertEquals(setOf(unsharedDeck.toString()), deckIds(reviewUpload("other")))
            assertEquals("Bearer second-token", requests.single { it.path == "/api/decks/other" }.authorization)
            assertEquals("Bearer second-token", requests.single { it.path == "/api/reviews/other" }.authorization)
            assertTrue(requests.none { it.path.endsWith("/cerro") })
        }

    @Test
    fun `disabling sharing is respected on the next review upload`() =
        runBlocking {
            uploadReviews()
            server.requests.clear()
            enabledDeck = ""

            uploadReviews()

            assertFalse(reviewUpload().has("decks"))
        }

    @Test
    fun `connection tests do not fetch settings or upload deck progress`() =
        runBlocking {
            Ankiquest.runFromSettings(targetContext, uploadAll = false)

            assertEquals(1, requests.size)
            assertFalse(reviewUpload().has("decks"))
            assertEquals(0, reviewUpload().getJSONArray("reviews").length())
            assertTrue(reviewUpload().getBoolean("silent"))
        }

    @Test
    fun `reviews answered offline are uploaded by the background poll once`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)

            assertEquals(1, reviewUpload().getJSONArray("reviews").length())
            assertEquals("Bearer first-token", requests.single { it.path == "/api/reviews/cerro" }.authorization)
            server.requests.clear()

            Ankiquest.uploadPending(targetContext)

            assertEquals(0, reviewUpload().getJSONArray("reviews").length())
        }

    @Test
    fun `an answer from another app is uploaded soon after, with its time zone`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            server.requests.clear()
            assertEquals(emptyList(), answeredUploads())

            answerThroughProvider()

            assertEquals(listOf(WorkInfo.State.ENQUEUED), answeredUploads())
            val answered = col.db.queryLongScalar("select max(id) from revlog")
            withTimeout(10_000) {
                while (answered !in AnkiquestReviewOffsets.read(AnkiDroidApp.sharedPrefs())) delay(10)
            }

            TestListenableWorkerBuilder<AnkiquestUploadWorker>(targetContext).build().doWork()

            val review = reviewUpload().getJSONArray("reviews").getJSONObject(0)
            assertEquals(answered, review.getLong("id"))
            assertEquals(AnkiquestReviewOffsets.offsetAt(answered), review.getInt("offset_west_min"))
        }

    @Test
    fun `an answer from another app schedules nothing while signed out`() {
        configureAccount("cerro", "")

        answerThroughProvider()

        assertEquals(emptyList(), answeredUploads())
    }

    @Test
    fun `why an upload failed is kept until one works`() =
        runBlocking {
            val prefs = AnkiDroidApp.sharedPrefs()
            val scope = HomeAccount.current()!!.scope
            reviewStatus = 401
            Ankiquest.uploadPending(targetContext)
            assertEquals(AnkiquestUploadProblem.SIGNED_OUT, AnkiquestUploadProblem.last(prefs, scope))

            reviewStatus = 200
            Ankiquest.uploadPending(targetContext)
            assertNull(AnkiquestUploadProblem.last(prefs, scope), "the upload that worked forgets it")
        }

    @Test
    fun `only reviews answered here carry the time zone they were made in`() =
        runBlocking {
            // The review from setUp stands in for one synced from another device through AnkiWeb.
            val synced = col.db.queryLongScalar("select max(id) from revlog")
            addBasicNote("second")
            col.sched.answerCard(col.sched.card!!, Rating.GOOD)
            val answered = col.db.queryLongScalar("select max(id) from revlog")
            val prefs = AnkiDroidApp.sharedPrefs()
            AnkiquestReviewOffsets.record(prefs, listOf(answered), TimeZone.getTimeZone("America/Argentina/Buenos_Aires"))

            Ankiquest.uploadPending(targetContext)

            val reviews = reviewUpload().getJSONArray("reviews")
            val byId = (0 until reviews.length()).associate { reviews.getJSONObject(it).getLong("id") to reviews.getJSONObject(it) }
            assertEquals(180, byId.getValue(answered).getInt("offset_west_min"))
            assertFalse(byId.getValue(synced).has("offset_west_min"), "a row this device did not answer is never stamped")
            assertTrue(AnkiquestReviewOffsets.read(prefs).isEmpty(), "uploaded entries are dropped")
        }

    @Test
    fun `answers are recorded from the reviewer only while they are fresh`() =
        runBlocking {
            val answered = col.db.queryLongScalar("select max(id) from revlog")
            val prefs = AnkiDroidApp.sharedPrefs()

            AnkiquestReviewOffsets.recordAnswers(prefs, answered + 2 * AnkiquestReviewOffsets.ANSWER_WINDOW_MS)
            assertTrue(AnkiquestReviewOffsets.read(prefs).isEmpty(), "an old row is not the answer just made")

            AnkiquestReviewOffsets.recordAnswers(prefs, answered + 1_000)
            assertEquals(mapOf(answered to AnkiquestReviewOffsets.offsetAt(answered)), AnkiquestReviewOffsets.read(prefs))
        }

    @Test
    fun `the background poll uploads nothing without a token or while a sync holds the collection`() =
        runBlocking {
            configureAccount("cerro", "")
            Ankiquest.uploadPending(targetContext)
            assertTrue(requests.isEmpty(), "a public preview stores nothing, so the poll has nothing to send")

            configureAccount("cerro", "first-token")
            CollectionManager.withLeaseForTest(CollectionOperation.SYNC) { Ankiquest.uploadPending(targetContext) }
            assertTrue(requests.isEmpty())

            Ankiquest.uploadPending(targetContext)
            assertEquals(1, reviewUpload().getJSONArray("reviews").length())
        }

    @Test
    fun `reviews synced in below the upload mark are sent after a sync`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            val mark = uploadedIds().single()
            server.requests.clear()
            // Answered elsewhere three days ago and brought in by AnkiWeb: older than the mark and the undo window.
            val synced = mark - 3 * DAY_MS
            insertReview(synced)

            Ankiquest.uploadPending(targetContext)
            assertEquals(emptyList<Long>(), uploadedIds(), "an ordinary upload only sends what follows the mark")
            server.requests.clear()

            Ankiquest.uploadAfterSync()
            assertTrue(synced in uploadedIds())
            assertEquals(mark, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0), "the mark never moves back")
        }

    @Test
    fun `answers after a sync are still sent one upload at a time`() =
        runBlocking {
            Ankiquest.uploadAfterSync()
            server.requests.clear()
            addBasicNote("second")
            col.sched.answerCard(col.sched.card!!, Rating.GOOD)
            val answered = col.db.queryLongScalar("select max(id) from revlog")

            Ankiquest.uploadPending(targetContext)
            assertEquals(listOf(answered), uploadedIds())
            server.requests.clear()

            Ankiquest.uploadPending(targetContext)
            assertEquals(emptyList<Long>(), uploadedIds(), "nothing is sent twice")
        }

    @Test
    fun `opening the app resends the week at most once a day`() =
        runBlocking {
            val now = TimeManager.time.intTimeMS()
            assertTrue(Ankiquest.resyncDue(now))

            Ankiquest.uploadAfterSync()

            assertFalse(Ankiquest.resyncDue(now + 60 * 60 * 1000L))
            assertTrue(Ankiquest.resyncDue(now + DAY_MS + 60_000))
        }

    @Test
    fun `uploading everything sends the whole history silently once`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            val mark = uploadedIds().single()
            server.requests.clear()
            val old = mark - 30 * DAY_MS
            insertReview(old)
            val seen = CopyOnWriteArrayList<Pair<Int, Int>>()

            val message =
                Ankiquest.runFromSettings(targetContext, uploadAll = true) { sent, total ->
                    assertTrue(Ankiquest.uploadingAll())
                    seen.add(sent to total)
                }

            assertEquals(setOf(old, mark), uploadedIds().toSet())
            assertTrue(reviewUpload().getBoolean("silent"), "old reviews never announce anything")
            assertEquals(listOf(2 to 2), seen)
            assertTrue(message.startsWith(targetContext.resources.getQuantityString(R.plurals.ankiquest_upload_all_done, 2, 2)))
            assertFalse(Ankiquest.uploadingAll())
            assertEquals(mark, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0))
        }

    @Test
    fun `a server that stores the button gets the whole history once`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            val mark = uploadedIds().single()
            val old = mark - 30 * DAY_MS
            insertReview(old)
            assertEquals(AnkiquestEaseResend.State.PENDING, easeResend(), "the first upload went to a server without the button")
            server.requests.clear()
            cacheFeatures(AnkiquestEaseResend.FEATURE)

            Ankiquest.uploadAfterSync()

            assertTrue(requests.none { it.path == "/api/capabilities" }, "the resend reads the cached capabilities")
            val resend = reviewUploads().single { old in ids(it) }
            assertEquals(listOf(old, mark), ids(resend))
            assertTrue(resend.getBoolean("silent"), "a resend announces nothing")
            val reviews = resend.getJSONArray("reviews")
            assertTrue((0 until reviews.length()).all { reviews.getJSONObject(it).has("ease") })
            assertEquals(AnkiquestEaseResend.State.DONE, easeResend())
            assertEquals(mark, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0), "the mark stays")
            server.requests.clear()

            Ankiquest.uploadAfterSync()
            assertTrue(reviewUploads().none { old in ids(it) }, "the history is not sent a second time")
        }

    @Test
    fun `a server without the button keeps the resend owed`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            val old = uploadedIds().single() - 30 * DAY_MS
            insertReview(old)

            Ankiquest.uploadAfterSync()

            assertTrue(reviewUploads().none { old in ids(it) })
            assertEquals(AnkiquestEaseResend.State.PENDING, easeResend())
        }

    @Test
    fun `an upload after each answer does not ask the server for the resend`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            server.requests.clear()
            addBasicNote("second")
            col.sched.answerCard(col.sched.card!!, Rating.GOOD)

            Ankiquest.uploadPending(targetContext)

            assertTrue(requests.none { it.path == "/api/capabilities" })
            assertEquals(AnkiquestEaseResend.State.PENDING, easeResend())
        }

    @Test
    fun `a first upload to a server that stores the button needs no resend`() =
        runBlocking {
            cacheFeatures(AnkiquestEaseResend.FEATURE)

            Ankiquest.uploadPending(targetContext)

            assertEquals(1, reviewUploads().size, "the first upload is the only pass")
            assertEquals(AnkiquestEaseResend.State.NOT_NEEDED, easeResend())
        }

    @Test
    fun `a review still in the collection is never deleted from the server`() =
        runBlocking {
            Ankiquest.uploadPending(targetContext)
            val kept = uploadedIds().single()
            server.requests.clear()
            // A row the window query does not return, though it is still in the revlog.
            col.db.execute("update revlog set type = 4 where id = ?", kept)

            Ankiquest.uploadPending(targetContext)
            assertEquals(0, reviewUpload().getJSONArray("deleted").length())
            server.requests.clear()

            col.db.execute("delete from revlog where id = ?", kept)
            Ankiquest.uploadPending(targetContext)
            assertEquals(0, reviewUpload().getJSONArray("deleted").length(), "the earlier upload no longer lists it as sent")
        }

    @Test
    fun `undone answers are deleted, but never a whole collection at once`() =
        runBlocking {
            val now = TimeManager.time.intTimeMS()
            val ids = (1..Ankiquest.MAX_DELETED + 1).map { now - it * 1000L }
            assertEquals(ids.take(3), Ankiquest.gone(ids.take(3)))
            insertReview(ids[0])
            assertEquals(ids.drop(1).take(2), Ankiquest.gone(ids.take(3)), "a row still there is kept")
            assertEquals(emptyList<Long>(), Ankiquest.gone((1..Ankiquest.MAX_DELETED + 2).map { now + it }))
        }

    @Test
    fun `saving for subdecks stores the same choice for each deck in one request`() =
        runBlocking {
            val account = HomeAccount.current()!!
            Ankiquest.saveDeckNotificationSettings(listOf("1", unsharedDeck.toString()), emptyList(), listOf("hill"), account)

            val saves = requests.filter { it.method == "POST" && it.path == "/api/decks/cerro" }
            assertEquals(1, saves.size)
            assertEquals("Bearer first-token", saves.single().authorization)
            val decks = saves.single().body!!.getJSONArray("decks")
            val ids = (0 until decks.length()).map { decks.getJSONObject(it).getString("id") }
            assertEquals(setOf("1", unsharedDeck.toString()), ids.toSet())
            for (i in 0 until decks.length()) {
                val deck = decks.getJSONObject(i)
                assertTrue(deck.getBoolean("enabled"))
                assertEquals("hill", deck.getJSONArray("recipients").getString(0))
            }
        }

    @Test
    fun `stale deck settings and saves never use changed account details`() =
        runBlocking {
            val account = HomeAccount.current()!!
            for ((key, value) in listOf(
                AnkiquestPreferences.PREF_USER to "other",
                AnkiquestPreferences.PREF_TOKEN to "replacement-token",
                AnkiquestPreferences.PREF_URL to "http://127.0.0.1:9",
            )) {
                configureAccount("cerro", "first-token")
                AnkiDroidApp.sharedPrefs().edit { putString(key, value) }
                assertFailsWith<HomeAccountChanged> {
                    Ankiquest.saveDeckNotificationSettings(listOf("1"), emptyList(), listOf("hill"), account)
                }
                assertFailsWith<HomeAccountChanged> { Ankiquest.deckNotificationSettings(account) }
                assertFailsWith<HomeAccountChanged> {
                    AnkiquestDeckSharing.restore(
                        account,
                        listOf(AnkiquestDeckSharing.Setting("1", AnkiquestDeckSharing.Mode.SHARED, listOf("hill"))),
                    )
                }
            }
            assertTrue(requests.isEmpty(), "neither old nor new credentials send a request for a stale picker")
        }

    @Test
    fun `bulk restoration sends each previous setting in one owned request`() =
        runBlocking {
            val account = HomeAccount.current()!!
            val rows =
                listOf(
                    JSONObject("""{"id":"1","enabled":true,"recipients":["hill"]}"""),
                    JSONObject("""{"id":"$unsharedDeck","enabled":false,"recipients":[]}"""),
                    JSONObject("""{"id":"99","enabled":true,"recipients":["ana","other"]}"""),
                )
            val previous = AnkiquestDeckSharing.snapshot(rows)
            rows[0].getJSONArray("recipients").put("new-person")
            AnkiquestDeckSharing.restore(account, previous)
            val sent = requests.single()
            assertEquals("POST", sent.method)
            assertEquals("/api/decks/cerro", sent.path)
            assertEquals("Bearer first-token", sent.authorization)
            val decks = sent.body!!.getJSONArray("decks")
            assertEquals(3, decks.length())
            assertEquals("1", decks.getJSONObject(0).getString("id"))
            assertTrue(decks.getJSONObject(0).getBoolean("enabled"))
            assertEquals(listOf("hill"), decks.getJSONObject(0).getJSONArray("recipients").strings())
            assertEquals(unsharedDeck.toString(), decks.getJSONObject(1).getString("id"))
            assertFalse(decks.getJSONObject(1).getBoolean("enabled"))
            assertEquals(0, decks.getJSONObject(1).getJSONArray("recipients").length())
            assertEquals("99", decks.getJSONObject(2).getString("id"))
            assertEquals(listOf("ana", "other"), decks.getJSONObject(2).getJSONArray("recipients").strings())
        }

    @Test
    fun `a switched account rejects a late restoration result`() =
        runBlocking {
            val account = HomeAccount.current()!!
            replyOwner = ReplyOwner.CHANGED
            assertFailsWith<HomeAccountChanged> {
                AnkiquestDeckSharing.restore(
                    account,
                    listOf(AnkiquestDeckSharing.Setting("1", AnkiquestDeckSharing.Mode.SHARED, listOf("hill"))),
                )
            }
            assertEquals("/api/decks/cerro", requests.single().path)
            assertEquals("Bearer first-token", requests.single().authorization)
        }

    @Test
    fun `an account switch during a deck save rejects the result without changing the request owner`() =
        runBlocking {
            val account = HomeAccount.current()!!
            replyOwner = ReplyOwner.CHANGED
            assertFailsWith<HomeAccountChanged> {
                Ankiquest.saveDeckNotificationSettings(listOf("1"), emptyList(), listOf("hill"), account)
            }
            val sent = requests.single()
            assertEquals("/api/decks/cerro", sent.path)
            assertEquals("Bearer first-token", sent.authorization)
            assertEquals(
                "hill",
                sent.body!!
                    .getJSONArray("decks")
                    .getJSONObject(0)
                    .getJSONArray("recipients")
                    .getString(0),
            )
        }

    @Test
    fun `stopping sharing is saved alongside the shared decks`() =
        runBlocking {
            Ankiquest.saveDeckNotificationSettings(listOf("1"), listOf(unsharedDeck.toString()), listOf("hill"))

            val decks = requests.single { it.method == "POST" && it.path == "/api/decks/cerro" }.body!!.getJSONArray("decks")
            val byId = (0 until decks.length()).associate { decks.getJSONObject(it).getString("id") to decks.getJSONObject(it) }
            assertTrue(byId.getValue("1").getBoolean("enabled"))
            assertFalse(byId.getValue(unsharedDeck.toString()).getBoolean("enabled"))
            assertEquals(0, byId.getValue(unsharedDeck.toString()).getJSONArray("recipients").length())
        }

    @Test
    fun `previews tell the server which reviews were already shown`() =
        runBlocking {
            configureAccount("cerro", "")
            val shown = col.db.queryLongScalar("select max(id) from revlog")

            Ankiquest.preview(url, "cerro")
            addBasicNote("second")
            col.sched.answerCard(col.sched.card!!, Rating.GOOD)
            Ankiquest.preview(url, "cerro")
            Ankiquest.preview(url, "other")

            val previews = requests.filter { it.path.startsWith("/api/preview/") }.map { it.body!! }
            assertFalse(previews[0].has("seen_through"), "the first preview has no earlier feedback to subtract")
            assertEquals(1, previews[0].getJSONArray("reviews").length())
            assertEquals(shown, previews[1].getLong("seen_through"))
            assertEquals(2, previews[1].getJSONArray("reviews").length())
            assertFalse(previews[2].has("seen_through"), "another player starts from a fresh baseline")
            assertEquals(1, requests.count { it.path == "/api/profile/other" }, "another player never reuses the first one's baseline")
        }

    @Test
    fun `an older device-wide upload mark moves to the only account that uploaded`() =
        runBlocking {
            val uploaded = col.db.queryLongScalar("select max(id) from revlog")
            AnkiDroidApp.sharedPrefs().edit {
                putLong(PREF_LEGACY_MARK, uploaded)
                putString(PREF_LEGACY_RECENT, "$uploaded")
                putBoolean("ankiquestInitialSyncDone:$url/cerro", true)
            }

            Ankiquest.deckNotificationSettings()

            assertEquals(0, reviewUpload().getJSONArray("reviews").length(), "reviews uploaded before the update are not sent again")
            assertEquals(uploaded, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0))
            assertFalse(AnkiDroidApp.sharedPrefs().contains(PREF_LEGACY_MARK))
            assertFalse(AnkiDroidApp.sharedPrefs().contains(PREF_LEGACY_RECENT))
        }

    @Test
    fun `another account never starts at the previous account's upload mark`() =
        runBlocking {
            val uploaded = col.db.queryLongScalar("select max(id) from revlog")
            AnkiDroidApp.sharedPrefs().edit {
                putLong(PREF_LEGACY_MARK, uploaded)
                putString(PREF_LEGACY_RECENT, "$uploaded")
                putBoolean("ankiquestInitialSyncDone:$url/cerro", true)
            }
            configureAccount("other", "second-token")

            Ankiquest.deckNotificationSettings()

            val upload = reviewUpload("other")
            assertEquals(1, upload.getJSONArray("reviews").length())
            assertTrue(upload.getBoolean("silent"))
            assertEquals(uploaded, AnkiDroidApp.sharedPrefs().getLong(PREF_LEGACY_MARK, 0), "the mark stays for the account it belongs to")
        }

    @Test
    fun `an upload mark shared by several accounts is dropped and the next upload is silent`() {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit {
            putLong(PREF_LEGACY_MARK, 42)
            putString(PREF_LEGACY_RECENT, "42")
            putBoolean("ankiquestInitialSyncDone:$url/cerro", true)
            putBoolean("ankiquestInitialSyncDone:$url/other", true)
        }

        Ankiquest.migrateUploadMark(prefs, "$url/cerro")

        assertFalse(prefs.contains(PREF_LEGACY_MARK))
        assertFalse(prefs.contains(PREF_LEGACY_RECENT))
        assertFalse(prefs.contains("$PREF_LEGACY_MARK:$url/cerro"))
        // Without a mark of its own, the account's first upload is not done.
        val initialSyncDone = prefs.contains("$PREF_LEGACY_MARK:$url/cerro")
        assertTrue(AnkiquestCompletionPolicy.silentUpload(initialSyncDone, fullBatch = false, onlyTest = false))
    }

    @Test
    fun `a settings move that carries the device-wide mark gives it to its one owner`() =
        runBlocking {
            // A device that has not uploaded since the mark became per account moves it to the new install.
            val uploaded = col.db.queryLongScalar("select max(id) from revlog")
            val carried =
                mapOf(
                    PREF_LEGACY_MARK to uploaded,
                    PREF_LEGACY_RECENT to "$uploaded",
                    "ankiquestInitialSyncDone:$url/cerro" to true,
                )
            val exclusions = AnkiquestMovePayload.Exclusions.of(targetContext)
            val moved = AnkiquestMovePayload.decode(AnkiquestMovePayload.encode(carried, exclusions))
            AnkiquestMovePayload.apply(AnkiDroidApp.sharedPrefs(), (moved as AnkiquestMovePayload.Decoded.Read).settings, exclusions)

            Ankiquest.deckNotificationSettings()

            assertEquals(0, reviewUpload().getJSONArray("reviews").length(), "reviews uploaded before the move are not sent again")
            assertEquals(uploaded, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0))
        }

    private fun configureAccount(
        user: String,
        token: String,
    ) {
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, url)
            putString(AnkiquestPreferences.PREF_USER, user)
            putString(AnkiquestPreferences.PREF_TOKEN, token)
        }
    }

    private suspend fun uploadReviews() {
        val message = Ankiquest.runFromSettings(targetContext, uploadAll = true)
        assertTrue(message.endsWith(targetContext.getString(R.string.ankiquest_check_ok, "Cerro", 1, 0L, 1L)), message)
    }

    private fun uploadedIds(): List<Long> {
        val reviews = reviewUpload().getJSONArray("reviews")
        return (0 until reviews.length()).map { reviews.getJSONObject(it).getLong("id") }
    }

    private fun insertReview(id: Long) {
        val cid = col.db.queryLongScalar("select id from cards limit 1")
        col.db.execute(
            "insert into revlog (id, cid, usn, ease, ivl, lastIvl, factor, time, type) values (?, ?, -1, 3, 4, 1, 2500, 9000, 1)",
            id,
            cid,
        )
    }

    /** Answers a new card the way a watch companion does. */
    private fun answerThroughProvider() {
        val note = addBasicNote("from the watch")
        grantPermissions(FlashCardsContract.getPermission(BuildConfig.APPLICATION_ID))
        val authority = FlashCardsContract.getAuthority(BuildConfig.APPLICATION_ID)
        val provider = Robolectric.buildContentProvider(CardContentProvider::class.java).create(authority).get()
        val values =
            ContentValues().apply {
                put(FlashCardsContract.ReviewInfo.NOTE_ID, note.id)
                put(FlashCardsContract.ReviewInfo.CARD_ORD, 0)
                put(FlashCardsContract.ReviewInfo.EASE, 3)
                put(FlashCardsContract.ReviewInfo.TIME_TAKEN, 4_000L)
            }
        assertEquals(1, provider.update("content://$authority/schedule".toUri(), values, null, null))
    }

    private fun answeredUploads(): List<WorkInfo.State> =
        WorkManager
            .getInstance(targetContext)
            .getWorkInfosForUniqueWork(AnkiquestPoll.ANSWERED_NAME)
            .get()
            .map { it.state }

    private fun reviewUploads(user: String = "cerro"): List<JSONObject> =
        requests.filter { it.method == "POST" && it.path == "/api/reviews/$user" }.map { it.body!! }

    private fun ids(upload: JSONObject): List<Long> {
        val reviews = upload.getJSONArray("reviews")
        return (0 until reviews.length()).map { reviews.getJSONObject(it).getLong("id") }
    }

    /** Stores [features] as the capabilities the current account's server last reported. */
    private fun cacheFeatures(vararg features: String) {
        val account = HomeAccount.current()!!
        val cached =
            JSONObject()
                .put("features", JSONArray(features.toList()))
                .put("at", TimeManager.time.intTimeMS())
                .put("scope", account.scope)
        AnkiDroidApp.sharedPrefs().edit {
            putString(scopedKey(AnkiquestCapabilities.PREF_CAPABILITIES, account.server), cached.toString())
        }
        AnkiquestCapabilities.forgetMemory()
    }

    private fun easeResend(): AnkiquestEaseResend.State =
        AnkiquestEaseResend.of(AnkiDroidApp.sharedPrefs().getString(Ankiquest.easeResendKey("$url/cerro"), null))

    private fun reviewUpload(user: String = "cerro"): JSONObject =
        requests.single { it.method == "POST" && it.path == "/api/reviews/$user" }.body!!

    private fun deckIds(upload: JSONObject): Set<String> {
        val decks = upload.getJSONArray("decks")
        return (0 until decks.length()).map { decks.getJSONObject(it).getString("id") }.toSet()
    }

    private fun deckSettings(): JSONObject =
        JSONObject()
            .put(
                "decks",
                JSONArray(
                    listOf("1", unsharedDeck.toString()).map {
                        JSONObject().put("id", it).put("enabled", it == enabledDeck)
                    },
                ),
            ).put("recipients", JSONArray())

    @Test
    fun `an accepted upload records the conquest's home deck before it moves`() =
        runTest {
            val at = col.db.queryLongScalar("select max(id) from revlog")
            val cid = col.db.queryLongScalar("select cid from revlog where id = ?", at)
            val card = col.getCard(cid)
            card.did = col.decks.id("Mandarin::Lesson 3")
            col.updateCard(card)
            noticedConquests = JSONArray().put(JSONObject().put("at", at))
            uploadReviews()
            card.did = col.decks.id("5 Archive::Moved")
            col.updateCard(card)
            assertEquals("Mandarin › Lesson 3", AnkiquestShare.conqueredCardDeck(at))
            assertTrue(requests.none { it.body?.has("conquests") == true }, "snapshots are local, not uploaded")
        }

    @Test
    fun `an accepted batch keeps its deck snapshot when the next batch fails`() =
        runTest {
            val at = col.db.queryLongScalar("select max(id) from revlog")
            val cid = col.db.queryLongScalar("select cid from revlog where id = ?", at)
            val card = col.getCard(cid)
            card.did = col.decks.id("Mandarin::Lesson 3")
            col.updateCard(card)
            // The upload contract accepts 5,000 rows per request; the last row needs a second one.
            val batchSize = 5000
            col.db.execute(
                """with recursive samples(n) as (select 1 union all select n + 1 from samples where n < ?)
                   insert into revlog (id, cid, usn, ease, ivl, lastIvl, factor, time, type)
                   select ? + n, ?, -1, 3, 4, 1, 2500, 9000, 1 from samples""",
                batchSize,
                at,
                cid,
            )
            noticedConquests = JSONArray().put(JSONObject().put("at", at))
            Ankiquest.runFromSettings(targetContext, uploadAll = true) { _, _ -> reviewStatus = 503 }
            assertEquals(2, requests.count { it.method == "POST" && it.path == "/api/reviews/cerro" })
            assertEquals(at + batchSize - 1, AnkiDroidApp.sharedPrefs().getLong("$PREF_LEGACY_MARK:$url/cerro", 0))
            card.did = col.decks.id("5 Archive::Moved")
            col.updateCard(card)
            assertEquals("Mandarin › Lesson 3", AnkiquestShare.conqueredCardDeck(at))
        }

    private fun profile(): JSONObject =
        JSONObject()
            .put("display", "Cerro")
            .put("xp_total", 0)
            .put("level", 1)
            .put("xp_into_level", 0)
            .put("xp_for_next", 100)
            .put("streak", 0)
            .put("today", JSONObject().put("current_combo", 0))
            .put("lifetime", JSONObject().put("reviews", 1))
            .put("quests", JSONArray())
            .put("achievements", JSONArray())
            .put("conquests", noticedConquests)
}
