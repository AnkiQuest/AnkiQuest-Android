// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import anki.scheduler.CardAnswer.Rating
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.libanki.CollectionFiles
import com.ichi2.anki.libanki.importCollectionPackage
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.ankiweb.rsdroid.BackendFactory
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ankiquest.AnkiquestDonation.Outcome
import org.ankiquest.AnkiquestDonationPublication.Choice
import org.ankiquest.AnkiquestDonationRule.Consent
import org.ankiquest.AnkiquestDonationRule.Event
import org.ankiquest.AnkiquestDonationRule.Export
import org.ankiquest.AnkiquestDonationRule.Recipient
import org.ankiquest.AnkiquestDonationRule.RecipientConsent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_UNAVAILABLE
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The campaign logs which app and [version] sent a file, and the answer [sharing] with the wording it was given under. */
internal fun assertCampaignHeaders(
    ask: TestRequest,
    version: String,
    sharing: String = "no",
) {
    assertEquals(listOf("ankiquest-android"), ask.headers["X-Campaign-Client"])
    assertEquals(listOf(version), ask.headers["X-Campaign-Client-Version"])
    assertEquals(listOf(sharing), ask.headers["X-Campaign-Public-Sharing"])
    assertEquals(listOf("dx-consent-v4"), ask.headers["X-Campaign-Consent-Text"])
}

/** Consent, withdrawal and upload against a server that keeps the records docs/mobile-api.md describes. */
@RunWith(AndroidJUnit4::class)
class AnkiquestDonationTest : RobolectricTest() {
    private class Row(
        var server: Boolean = true,
        var campaign: Boolean = true,
    )

    private val rows = mutableMapOf<String, Row>()
    private var features = listOf(AnkiquestDonation.FEATURE)

    /** Runs before the server answers a request. */
    private var before: (TestRequest) -> TestResponse? = { null }
    private lateinit var server: AnkiquestTestServer
    private val enrolled = RecipientConsent.Enrolled(AnkiquestDonationRule.DISCLOSURE)
    private val optedOut = RecipientConsent.OptedOut

    @Before
    fun startServer() {
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        AnkiquestDonationPublication.file().delete()
        AnkiquestCapabilities.forgetMemory()
        server = AnkiquestTestServer { request -> before(request) ?: answer(request) }
        AnkiquestDonation.campaign = server.url.toHttpUrl()
        AnkiDroidApp.sharedPrefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, server.url)
            putString(AnkiquestPreferences.PREF_USER, "cerro")
            putString(AnkiquestPreferences.PREF_TOKEN, "cerro-token")
        }
    }

    @After
    fun stopServer() {
        server.close()
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        AnkiquestDonation.campaign = null
    }

    private fun record(id: String): JSONObject {
        fun choice(active: Boolean?) =
            when (active) {
                null -> JSONObject().put("kind", "undecided")
                true -> JSONObject().put("kind", "enrolled").put("disclosure", 1)
                false -> JSONObject().put("kind", "opted_out")
            }
        val row = rows[id]
        return JSONObject()
            .put("id", id)
            .put("consent", JSONObject().put("server", choice(row?.server)).put("campaign", choice(row?.campaign)))
    }

    private fun answer(request: TestRequest): TestResponse? {
        if (request.path == "/api/capabilities") {
            return TestResponse.json(JSONObject().put("version", 1).put("features", JSONArray(features)))
        }
        if (request.authorization != "Bearer cerro-token") {
            return TestResponse(HTTP_NOT_FOUND)
        }
        val parts = request.path.removePrefix("/api/donations/cerro/").split('/')
        val id = parts[0]
        val action = "${request.method} ${parts.drop(1).joinToString("/")}".trim()
        when (action) {
            "GET" -> Unit
            "PUT enrollment" -> rows.getOrPut(id) { Row() }
            "PUT retraction/server" -> rows.getValue(id).server = false
            "PUT retraction/campaign" -> rows.getValue(id).campaign = false
            "PUT" -> {
                assertTrue(rows.getValue(id).server, "an upload after a withdrawal")
                return TestResponse.json(JSONObject().put("donation", JSONObject().put("id", id)))
            }
            else -> return null
        }
        return TestResponse.json(record(id))
    }

    private val uploads get() = server.requests.filter { it.method == "PUT" && it.path.count { c -> c == '/' } == 4 }

    private fun storedId(): String? = col.config.get<String>(AnkiquestDonation.COLLECTION_KEY)

    private suspend fun sayYes() = assertNotNull(AnkiquestDonation.enroll(assertNotNull(AnkiquestDonation.check()), Event.YES))

    private val linkRequests get() = server.requests.filter { it.path == "/v1/upload-link" }
    private val campaignFiles get() = server.requests.filter { it.path == "/apitul/1/one" }

    /** Names this test's server as the campaign, answering with [receipt]. */
    private var page: String? = "<a href=\"https://www.dropbox.com/request/Ab12\">Donate</a>"

    private fun serveCampaign(
        link: String = "${server.url}/apitul/1/one",
        receipt: String = "a".repeat(64),
    ) {
        AnkiquestDonation.campaign = server.url.toHttpUrl()
        before = { request ->
            when (request.path) {
                "/donations.html" -> TestResponse(if (page == null) HTTP_UNAVAILABLE else HTTP_OK, page?.toByteArray())
                "/v1/upload-link" -> TestResponse.json(JSONObject().put("link", link))
                "/apitul/1/one" -> TestResponse.json(JSONObject().put("content-hash", receipt))
                else -> null
            }
        }
    }

    private suspend fun run() = AnkiquestDonation.run(targetContext)

    private fun addReviews(count: Int = 3) {
        repeat(count) { addBasicNote("private front $it", "private back $it") }
        repeat(count) {
            col.sched.answerCard(assertNotNull(col.sched.card), Rating.EASY)
        }
    }

    @Test
    fun `yes sends reviews without card text`() =
        runBlocking {
            addReviews()
            assertEquals(Consent(), assertNotNull(AnkiquestDonation.check()).current())
            assertNull(storedId(), "looking does not label the collection")

            val decision = sayYes()
            val id = assertNotNull(storedId())
            assertEquals(Consent(enrolled, enrolled), decision.current())
            assertEquals(Outcome.DONATED, run())

            val upload = uploads.single()
            assertEquals("/api/donations/cerro/$id", upload.path)
            assertEquals("1", upload.headers.getFirst("X-AnkiQuest-Disclosure"))
            assertEquals("3", upload.headers.getFirst("X-AnkiQuest-Reviews"))
            assertEquals(
                setOf("meta", "collection.anki21b", "collection.anki2", "media"),
                ZipInputStream(upload.bytes.inputStream()).use { zip -> generateSequence { zip.nextEntry?.name }.toSet() },
            )
            assertOnlyReviews(upload.bytes, id)
            assertFalse(File(targetContext.noBackupFilesDir, "ankiquest-donation").exists(), "the export is deleted")

            // Not again within the interval.
            assertEquals(Outcome.NOTHING_DUE, run())
            assertEquals(1, uploads.size)
        }

    /** Opens the package [bytes] as Core restores it, and reads the tables themselves. */
    private fun assertOnlyReviews(
        bytes: ByteArray,
        id: String,
    ) {
        val folder = tempFolder.newFolder()
        val pack = File(folder, "donation.colpkg").apply { writeBytes(bytes) }
        val files = CollectionFiles.FolderBasedCollection(folder)
        BackendFactory.getBackend().use { importCollectionPackage(it, files, pack.absolutePath) }
        val restored = files.requireDiskBasedCollection().colDb
        assertFalse("private" in restored.readBytes().toString(Charsets.ISO_8859_1), "text left in the file")
        SQLiteDatabase.openDatabase(restored.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun rows(sql: String) =
                db.rawQuery(sql, null).use { rows -> generateSequence { if (rows.moveToNext()) rows.getString(0) else null }.toList() }
            assertEquals(List(3) { "\u001f" }, rows("select flds from notes"))
            assertEquals(listOf("3"), rows("select count(*) from revlog"))
            assertTrue(rows("select name from decks").all { it.startsWith("Deck ") })
            assertEquals(listOf("\"$id\""), rows("select cast(val as text) from config where key = '${AnkiquestDonation.COLLECTION_KEY}'"))
        }
    }

    @Test
    fun `the question names no ID to the server before a yes`() =
        runBlocking {
            addReviews()
            val question = assertNotNull(AnkiquestDonation.question())
            assertEquals(Consent(), question.current())
            assertTrue(server.requests.none { "donations" in it.path })
            assertEquals(Consent(enrolled, enrolled), assertNotNull(AnkiquestDonation.agree(question, Event.YES, false)).current())

            // Once there is an ID, the server knows the answer.
            assertEquals(Consent(enrolled, enrolled), assertNotNull(AnkiquestDonation.question()).current())
            features = emptyList()
            AnkiquestCapabilities.refresh(assertNotNull(HomeAccount.current()))
            assertNull(AnkiquestDonation.question())
        }

    @Test
    fun `the settings leave donations out only where the server takes none`() =
        runBlocking {
            before = { TestResponse(HTTP_UNAVAILABLE) }
            assertTrue(AnkiquestDonation.offered(), "unknown")
            before = { null }
            assertTrue(AnkiquestDonation.offered())
            features = emptyList()
            AnkiquestCapabilities.refresh(assertNotNull(HomeAccount.current()))
            assertFalse(AnkiquestDonation.offered())

            // Somebody who donated must still find it.
            col.config.set(AnkiquestDonation.COLLECTION_KEY, "7e914fb3-d4da-4a56-a549-c61c502d707f")
            assertTrue(AnkiquestDonation.offered())
        }

    @Test
    fun `nothing is asked of a server without donations`() =
        runBlocking {
            features = emptyList()
            assertNull(AnkiquestDonation.check())
            assertEquals(Outcome.NOTHING_DUE, run())
            assertTrue(server.requests.none { "donations" in it.path })
        }

    @Test
    fun `without an enrollment nothing is sent`() =
        runBlocking {
            addReviews()
            assertEquals(Outcome.NOTHING_DUE, run())
            col.config.set(AnkiquestDonation.COLLECTION_KEY, "7e914fb3-d4da-4a56-a549-c61c502d707f")
            assertEquals(Outcome.STOPPED, run())
            assertTrue(uploads.isEmpty())
        }

    @Test
    fun `each recipient is withdrawn alone`() =
        runBlocking {
            addReviews()
            val both = sayYes()
            val serverOnly = assertNotNull(AnkiquestDonation.withdraw(targetContext, both, Recipient.CAMPAIGN))
            assertEquals(Consent(enrolled, optedOut), serverOnly.current())
            assertEquals(Outcome.DONATED, run(), "the server still receives donations")

            val neither = assertNotNull(AnkiquestDonation.withdraw(targetContext, serverOnly, Recipient.SERVER))
            assertEquals(Consent(optedOut, optedOut), neither.current())
        }

    @Test
    fun `an offline withdrawal is sent later`() =
        runBlocking {
            addReviews()
            val decision = sayYes()
            before = { if (it.path.endsWith("/retraction/server")) TestResponse(HTTP_UNAVAILABLE) else null }
            assertNull(AnkiquestDonation.withdraw(targetContext, decision, Recipient.SERVER))
            assertTrue(rows.getValue(storedId()!!).server, "the server does not know yet")
            assertFalse(assertNotNull(AnkiquestDonation.session()).permits(Recipient.SERVER))
            assertEquals(Outcome.FAILED, run())

            before = { null }
            assertEquals(Outcome.STOPPED, run())
            assertFalse(rows.getValue(storedId()!!).server)
            assertTrue(uploads.isEmpty())
        }

    /** The one-time work [block] asks for, by its unique name. */
    private suspend fun workOf(block: suspend () -> Unit): Map<String, OneTimeWorkRequest> {
        val manager = mockk<WorkManager>()
        val asked = mutableMapOf<String, OneTimeWorkRequest>()
        mockkObject(WorkManager.Companion)
        try {
            every { WorkManager.getInstance(any()) } returns manager
            every { manager.enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) } answers {
                asked[firstArg()] = thirdArg()
                mockk()
            }
            block()
        } finally {
            unmockkObject(WorkManager.Companion)
        }
        return asked
    }

    private fun assertWithdrawalWork(work: Map<String, OneTimeWorkRequest>) {
        assertEquals(setOf(AnkiquestDonation.WITHDRAW_NAME), work.keys, "a waiting upload keeps its own work")
        val spec = work.values.single().workSpec
        assertEquals(AnkiquestWithdrawalWorker::class.java.name, spec.workerClassName)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun `a withdrawal sent later never uploads`() =
        runBlocking {
            addReviews()
            val decision = sayYes()
            serveCampaign()
            val answer = before
            before = { TestResponse(HTTP_UNAVAILABLE) }
            assertWithdrawalWork(workOf { assertNull(AnkiquestDonation.withdraw(targetContext, decision, Recipient.SERVER)) })
            assertFalse(AnkiquestDonation.withdrawPending())

            before = answer
            assertTrue(AnkiquestDonation.withdrawPending())
            assertFalse(rows.getValue(storedId()!!).server)
            assertTrue(uploads.isEmpty() && linkRequests.isEmpty(), "the campaign's donation is due, but not here")
        }

    @Test
    fun `a withdrawal goes on after its screen closes`() =
        runBlocking {
            addReviews()
            val decision = agree(publish = true)
            val id = assertNotNull(storedId())
            val work =
                workOf {
                    var screen: Job? = null
                    before = { request ->
                        if (request.path.endsWith("/retraction/campaign")) screen?.cancel()
                        null
                    }
                    screen =
                        launch(start = CoroutineStart.LAZY) { AnkiquestDonation.withdraw(targetContext, decision, Recipient.CAMPAIGN) }
                    screen.join()
                    assertTrue(screen.isCancelled)
                }
            assertWithdrawalWork(work)
            assertFalse(rows.getValue(id).campaign)
            assertFalse(AnkiquestDonation.stopped(assertNotNull(AnkiquestDonation.check()), Recipient.CAMPAIGN), "confirmed")
            assertNull(mark())
        }

    @Test
    fun `a withdrawal still waiting goes out again when the app starts`() =
        runBlocking {
            addReviews()
            val decision = sayYes()
            assertTrue(workOf { AnkiquestDonation.schedule(targetContext) }.isEmpty())
            before = { TestResponse(HTTP_UNAVAILABLE) }
            AnkiquestDonation.withdraw(targetContext, decision, Recipient.SERVER)
            assertWithdrawalWork(workOf { AnkiquestDonation.schedule(targetContext) })
        }

    @Test
    fun `a withdrawal the server refuses holds up only its own ID`() =
        runBlocking {
            addReviews()
            val old = sayYes()
            val oldId = assertNotNull(storedId())
            before = { if (oldId in it.path && "/retraction/" in it.path) TestResponse(HTTP_NOT_FOUND) else null }
            assertNull(AnkiquestDonation.withdraw(targetContext, old, Recipient.SERVER))
            assertEquals(Outcome.FAILED, run())

            // Sync brings another device's donation.
            val synced = "7e914fb3-d4da-4a56-a549-c61c502d707f"
            rows[synced] = Row()
            col.config.set(AnkiquestDonation.COLLECTION_KEY, synced)
            assertEquals(Outcome.DONATED, run())
            assertEquals("/api/donations/cerro/$synced", uploads.single().path)
            assertFalse(AnkiquestDonation.withdrawPending(), "the old one is still tried")
        }

    @Test
    fun `a remote withdrawal stops the upload`() =
        runBlocking {
            addReviews()
            sayYes()
            // Only the server's own lookups count here.
            AnkiquestDonation.campaign = null
            var lookups = 0
            before = { request ->
                if (request.method == "GET" && "donations" in request.path && ++lookups == 2) {
                    rows.values.single().server = false
                }
                null
            }
            assertEquals(Outcome.STOPPED, run())
            assertEquals(2, lookups)
            assertTrue(uploads.isEmpty())
        }

    @Test
    fun `an ID replaced by sync stops the upload`() =
        runBlocking {
            addReviews()
            sayYes()
            var lookups = 0
            before = { request ->
                if (request.method == "GET" && "donations" in request.path && ++lookups == 1) {
                    col.config.set(AnkiquestDonation.COLLECTION_KEY, "7e914fb3-d4da-4a56-a549-c61c502d707f")
                }
                null
            }
            assertTrue(runCatching { run() }.getOrNull() != Outcome.DONATED)
            assertTrue(uploads.isEmpty())
        }

    @Test
    fun `donating again after both withdrawals uses a new ID`() =
        runBlocking {
            val both = sayYes()
            val old = assertNotNull(storedId())
            assertNull(AnkiquestDonation.restart(both), "an active enrollment keeps its ID")
            val one = assertNotNull(AnkiquestDonation.withdraw(targetContext, both, Recipient.CAMPAIGN))
            assertNull(AnkiquestDonation.restart(one))
            assertNull(AnkiquestDonation.enroll(one, Event.TURN_ON), "one recipient cannot be enrolled alone")
            val none =
                assertNotNull(
                    AnkiquestDonation.withdraw(targetContext, assertNotNull(AnkiquestDonation.check()), Recipient.SERVER),
                )
            val fresh = assertNotNull(AnkiquestDonation.restart(none))
            assertNotEquals(old, storedId())
            assertEquals(listOf(old), AnkiquestDonation.earlierIds())
            assertEquals(Consent(enrolled, enrolled), assertNotNull(AnkiquestDonation.enroll(fresh, Event.TURN_ON)).current())
            assertEquals(2, rows.size)
        }

    @Test
    fun `the campaign gets its own transfer`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign()
            assertEquals(Outcome.DONATED, run())
            assertEquals(1, uploads.size)
            val id = assertNotNull(storedId())
            val ask = linkRequests.single()
            assertEquals(id, ask.headers.getFirst("X-Collection-ID"))
            assertEquals("colpkg", ask.headers.getFirst("X-Campaign-Format"))
            assertCampaignHeaders(ask, BuildConfig.VERSION_NAME)
            assertNull(ask.authorization)
            assertNull(campaignFiles.single().authorization)
            assertOnlyReviews(campaignFiles.single().bytes, id)
        }

    @Test
    fun `the first and the monthly upload both refuse publication`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign()
            assertEquals(Outcome.DONATED, run())
            nextMonth()
            addReviews()
            assertEquals(Outcome.DONATED, run())
            assertEquals(2, campaignFiles.size)
            assertEquals(List(2) { listOf("no") }, linkRequests.map { it.headers["X-Campaign-Public-Sharing"] })
            assertEquals(List(2) { listOf("dx-consent-v4") }, linkRequests.map { it.headers["X-Campaign-Consent-Text"] })
        }

    private suspend fun agree(publish: Boolean) =
        assertNotNull(AnkiquestDonation.agree(assertNotNull(AnkiquestDonation.check()), Event.YES, publish))

    private suspend fun choice() = AnkiquestDonation.publication(assertNotNull(AnkiquestDonation.check()))

    private suspend fun publish(allowed: Boolean) = AnkiquestDonation.publish(assertNotNull(AnkiquestDonation.check()), allowed)

    private fun mark(): String? = col.config.get<String>(AnkiquestDonationPublication.MARK_KEY)

    /** The answers the campaign got so far, oldest first. */
    private val answers get() = linkRequests.map { it.headers["X-Campaign-Public-Sharing"]?.single() }

    /** One more monthly upload. */
    private suspend fun uploadAgain() {
        nextMonth()
        // A day has 20 new cards.
        addReviews(1)
        assertEquals(Outcome.DONATED, run())
    }

    @Test
    fun `a ticked box allows the first, the repeated and the monthly upload`() =
        runBlocking {
            addReviews()
            agree(publish = true)
            assertEquals(Choice.YES, choice())
            serveCampaign(receipt = "")
            assertTrue(runCatching { run() }.isFailure)
            nextDay()
            serveCampaign()
            assertEquals(Outcome.DONATED, run())
            uploadAgain()
            assertEquals(3, linkRequests.size)
            linkRequests.forEach { assertCampaignHeaders(it, BuildConfig.VERSION_NAME, "yes") }
            val names = campaignFiles.flatMap { it.headers.keys }
            assertTrue(names.none { it.startsWith("X-Campaign", ignoreCase = true) }, "the answer is for the campaign, not its storage")
        }

    @Test
    fun `an empty box donates all the same`() =
        runBlocking {
            addReviews()
            agree(publish = false)
            serveCampaign()
            assertEquals(Outcome.DONATED, run())
            assertEquals(Choice.NO, choice())
            assertNull(mark())
            assertFalse(AnkiquestDonationPublication.file().exists())
            assertEquals(listOf<String?>("no"), answers)
        }

    @Test
    fun `the answer can change both ways, for later uploads`() =
        runBlocking {
            addReviews()
            agree(publish = false)
            serveCampaign()
            run()
            publish(true)
            uploadAgain()
            publish(false)
            assertNull(mark(), "another device may be chosen now")
            uploadAgain()
            publish(true)
            uploadAgain()
            assertEquals(listOf<String?>("no", "yes", "no", "yes"), answers)
        }

    private fun assertUnticked() = assertFalse(AnkiquestDonationPublication.ticked(assertNotNull(storedId())))

    @Test
    fun `this device's own mark never locks its box`() =
        runBlocking {
            addReviews()
            agree(publish = true)
            val own = assertNotNull(mark())
            publish(false)
            // The app ended before the mark was removed, or a sync brings it back.
            col.config.set(AnkiquestDonationPublication.MARK_KEY, own)
            assertEquals(Choice.NO, choice())
            assertFalse(AnkiquestDonationPublication.allows(assertNotNull(storedId())))
            publish(true)
            assertEquals(Choice.YES, choice())
            assertEquals(own, mark())
        }

    @Test
    fun `withdrawing from the campaign clears the answer`() =
        runBlocking {
            addReviews()
            val both = agree(publish = true)
            val serverOnly = assertNotNull(AnkiquestDonation.withdraw(targetContext, both, Recipient.CAMPAIGN))
            assertNull(choice(), "nothing to ask while the campaign gets nothing")
            assertNull(mark())
            assertUnticked()

            val none = assertNotNull(AnkiquestDonation.withdraw(targetContext, serverOnly, Recipient.SERVER))
            assertNotNull(AnkiquestDonation.agree(none, Event.TURN_ON, false))
            serveCampaign()
            assertEquals(Outcome.DONATED, run())
            assertEquals(listOf<String?>("no"), answers)
        }

    @Test
    fun `an offline withdrawal clears the answer at once`() =
        runBlocking {
            addReviews()
            val both = agree(publish = true)
            before = { TestResponse(HTTP_UNAVAILABLE) }
            assertNull(AnkiquestDonation.withdraw(targetContext, both, Recipient.CAMPAIGN))
            assertNull(mark())
            assertUnticked()
        }

    @Test
    fun `withdrawing only from the server keeps the answer about the campaign's copy`() =
        runBlocking {
            addReviews()
            val both = agree(publish = true)
            AnkiquestDonation.withdraw(targetContext, both, Recipient.SERVER)
            serveCampaign()
            run()
            assertEquals(listOf<String?>("yes"), answers)
        }

    @Test
    fun `a missing, unreadable, older or foreign answer is a no`() =
        runBlocking {
            addReviews()
            agree(publish = true)
            serveCampaign()
            val file = AnkiquestDonationPublication.file()
            val stored = JSONObject(file.readText())
            val bad =
                listOf(
                    null,
                    "",
                    "{",
                    "true",
                    "{}",
                    JSONObject(stored.toString()).put("text", "dx-consent-v3").toString(),
                    JSONObject(stored.toString()).put("text", true).toString(),
                    JSONObject(stored.toString()).put("mark", "another").toString(),
                    JSONObject(stored.toString()).put("collection", "7e914fb3-d4da-4a56-a549-c61c502d707f").toString(),
                )
            for ((index, text) in bad.withIndex()) {
                if (text == null) file.delete() else file.writeText(text)
                assertNotEquals(Choice.YES, choice(), text)
                if (index == 0) run() else uploadAgain()
                assertEquals("no", answers.last(), text)
            }
            assertEquals(bad.size, answers.size)

            file.writeText(stored.toString())
            val key = AnkiquestDonationPublication.MARK_KEY
            val marks =
                mapOf<String, () -> Unit>(
                    "none" to { col.config.remove(key) },
                    "null" to { col.config.set(key, JSONObject.NULL) },
                    "an object" to { col.config.set(key, JSONObject().put("collection", storedId())) },
                    "a boolean" to { col.config.set(key, true) },
                    "empty" to { col.config.set(key, "") },
                    "another" to { col.config.set(key, "another") },
                )
            for ((mark, store) in marks) {
                store()
                assertEquals(Choice.NO, choice(), mark)
                uploadAgain()
                assertEquals("no", answers.last(), mark)
            }
        }

    @Test
    fun `a second device never repeats or replaces the yes of the first`() =
        runBlocking {
            addReviews()
            agree(publish = true)
            serveCampaign()
            val file = AnkiquestDonationPublication.file()
            val first = file.readText()
            val mark = assertNotNull(mark())

            // The second device has the synced collection and nothing else.
            file.delete()
            assertEquals(Choice.ELSEWHERE, choice())
            run()
            publish(true)
            assertEquals(Choice.ELSEWHERE, choice(), "only the first device can change it")
            assertEquals(mark, mark())
            assertUnticked()
            uploadAgain()
            assertEquals(listOf<String?>("no", "no"), answers)

            // Taken back on the first device: nobody says yes any more.
            file.writeText(first)
            publish(false)
            file.delete()
            assertEquals(Choice.NO, choice())
            uploadAgain()
            assertEquals("no", answers.last())
        }

    @Test
    fun `a withdrawal on the second device ends the first device's yes`() =
        runBlocking {
            addReviews()
            val both = agree(publish = true)
            serveCampaign()
            val file = AnkiquestDonationPublication.file()
            val first = file.readText()
            file.delete()
            AnkiquestDonation.withdraw(targetContext, both, Recipient.CAMPAIGN)

            file.writeText(first)
            assertNull(choice())
            assertFalse(AnkiquestDonationPublication.allows(assertNotNull(storedId())))
            run()
            assertTrue(linkRequests.isEmpty())
        }

    @Test
    fun `an enrollment that fails leaves a no`() =
        runBlocking {
            addReviews()
            val decision = assertNotNull(AnkiquestDonation.check())
            before = { if (it.path.endsWith("/enrollment")) TestResponse(HTTP_UNAVAILABLE) else null }
            assertNull(AnkiquestDonation.agree(decision, Event.YES, true))
            assertUnticked()
            assertNull(mark())
        }

    @Test
    fun `a yes taken back during an upload stops the file`() =
        runBlocking {
            addReviews()
            agree(publish = true)
            serveCampaign()
            val answer = before
            before = { request ->
                if (request.path == "/v1/upload-link") {
                    AnkiquestDonationPublication.file().delete()
                }
                answer(request)
            }
            run()
            assertEquals(listOf<String?>("yes"), answers)
            assertTrue(campaignFiles.isEmpty())

            before = answer
            assertEquals(Outcome.DONATED, run())
            assertEquals("no", answers.last())
            assertEquals(1, campaignFiles.size)
        }

    @Test
    fun `every upload names the installed release, also a repeated one`() =
        runBlocking {
            mockkObject(AnkiquestUpdater)
            try {
                every { AnkiquestUpdater.installed() } returns "quest-27"
                addReviews()
                sayYes()
                serveCampaign(receipt = "")
                assertTrue(runCatching { run() }.isFailure)
                nextDay()
                serveCampaign()
                assertEquals(Outcome.DONATED, run())
                nextMonth()
                addReviews()
                every { AnkiquestUpdater.installed() } returns "quest-27 nightly 2 (1a2b3c4)"
                assertEquals(Outcome.DONATED, run())

                assertEquals(3, linkRequests.size)
                assertCampaignHeaders(linkRequests[0], "quest-27")
                assertCampaignHeaders(linkRequests[1], "quest-27")
                assertCampaignHeaders(linkRequests[2], "quest-27 nightly 2 (1a2b3c4)")
            } finally {
                unmockkObject(AnkiquestUpdater)
            }
        }

    private fun nextDay() = (TimeManager.time as MockTime).addD(1)

    private fun nextMonth() = (TimeManager.time as MockTime).addD(31)

    @Test
    fun `without new reviews the campaign waits another month`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign()
            run()
            nextMonth()
            assertEquals(Outcome.DONATED, run(), "the server still gets its file")
            assertEquals(2, uploads.size)
            assertEquals(1, linkRequests.size)
            addReviews()
            assertEquals(Outcome.NOTHING_DUE, run(), "looked at a month later")
            nextMonth()
            run()
            assertEquals(2, campaignFiles.size)
        }

    @Test
    fun `a campaign that does not run gets nothing, and the server does`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign()
            for (answer in listOf(null, "<p>The campaign has ended.</p>")) {
                page = answer
                run()
            }
            assertEquals(1, uploads.size)
            assertTrue(linkRequests.isEmpty())
            page = "https://www.dropbox.com/request/Ab12"
            assertEquals(Outcome.DONATED, run(), "asked again before the month is over")
            assertEquals(1, campaignFiles.size)
        }

    @Test
    fun `the third day of failures in a row is told, once`() =
        runBlocking {
            setupNotificationChannels(targetContext)
            val manager = assertNotNull(targetContext.getSystemService<NotificationManager>())

            suspend fun day(receipt: String): Boolean {
                manager.cancelAll()
                serveCampaign(receipt = receipt)
                // Several attempts on one day count once.
                repeat(3) { runCatching { run() } }
                (TimeManager.time as MockTime).addD(1)
                return shadowOf(manager).getNotification(NotificationId.ANKIQUEST_DONATION_FAILED) != null
            }
            addReviews()
            sayYes()
            assertEquals(listOf(false, false, true, false), List(4) { day("") })
            assertFalse(day("a".repeat(64)))
            nextMonth()
            addReviews()
            assertEquals(listOf(false, false, true), List(3) { day("") }, "a success starts the count again")
        }

    @Test
    fun `every language says what the campaign requires`() {
        for (language in listOf("en", "de", "es", "fr", "pt")) {
            val configuration = Configuration(targetContext.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            val context = targetContext.createConfigurationContext(configuration)
            val paragraphs = AnkiquestDonation.disclosure(context, null).split("\n\n")
            assertEquals(4, paragraphs.size, language)
            // AnkiQuest's own copy stays apart from the campaign's.
            assertTrue("AnkiQuest" in paragraphs[1] && "Schoreels" !in paragraphs[1], language)
            for (fact in listOf("Schoreels", "MIT", "Cloudflare", "Dropbox", "90", "IP", "@SoundJona", "Discord", "donations.html")) {
                assertTrue(fact in paragraphs[2], "$language: $fact")
            }
            assertTrue("16" in paragraphs[3] && "13" in paragraphs[3], language)

            // The question names both recipients, the age rule and where to stop, in at most four sentences.
            val summary = AnkiquestDonation.summary(context, null)
            assertTrue("Schoreels" in summary && "RWKV" in summary, language)
            assertTrue(paragraphs[3] in summary, "$language: the same age rule")
            assertEquals(2, summary.split("AnkiQuest").size - 1, "$language: recipient, settings")
            assertTrue(summary.count { it == '.' } in 3..4, language)
        }
    }

    @Test
    fun `every language says who is responsible for AnkiQuest's copy`() {
        val prefs = AnkiDroidApp.sharedPrefs()
        for (language in listOf("en", "de", "es", "fr", "pt")) {
            val context = inLanguage(language)
            for (address in listOf(null, "https://campaign.example".toHttpUrl())) {
                AnkiquestDonation.campaign = address

                // Only ankiquest.org's operator and relay are known here.
                prefs.edit(commit = true) { putString(AnkiquestPreferences.PREF_URL, AnkiquestAccount.DEFAULT_SERVER) }
                val ours = AnkiquestDonation.disclosure(context, null).split("\n\n")[1]
                for (fact in listOf("L. David Weil", "Cloudflare", "${AnkiquestAccount.DEFAULT_SERVER}/privacy")) {
                    assertTrue(fact in ours, "$language: $fact")
                }

                prefs.edit(commit = true) { putString(AnkiquestPreferences.PREF_URL, "https://quest.example") }
                val other = AnkiquestDonation.disclosure(context, null).split("\n\n")[1]
                assertTrue("https://quest.example/privacy" in other, language)
                assertFalse("Weil" in other || "Cloudflare" in other, language)
            }
        }
    }

    private fun inLanguage(language: String): Context {
        val configuration = Configuration(targetContext.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return targetContext.createConfigurationContext(configuration)
    }

    @Test
    fun `every setting's title fits in every language`() {
        val titles =
            listOf(
                R.string.aq_donation_server,
                R.string.aq_donation_campaign,
                R.string.aq_donation_public_setting,
                R.string.aq_donation_id,
                R.string.aq_donation_earlier,
                R.string.aq_donation_page,
            )
        for (language in listOf("en", "de", "es", "fr", "pt")) {
            val context = inLanguage(language)
            for (title in titles.map(context::getString)) {
                assertTrue(title.length <= 41, "$language: $title")
            }
        }
    }

    @Test
    fun `the box shows the campaign's wording in full`() {
        // From section 4 of the campaign's integration page. Other wording needs another name for X-Campaign-Consent-Text.
        val help =
            "Optional. Without this box, your uploads are used only to train models and are never shared. " +
                "If you tick it, the campaign may publish the review history and scheduling structure of your uploads " +
                "in a public dataset that anyone can download and reuse, under the MIT License. " +
                "The published copy follows the campaign’s revlog-only rules: it keeps your reviews and each card’s scheduling data, " +
                "but no card or field text, tags, names of decks, presets, note types, fields or templates, and no media. " +
                "A history of review times can still identify you to someone who has your own Anki statistics, " +
                "such as a screenshot of your review heatmap. Published releases are permanent. " +
                "Your choice applies to each upload: leaving the box unticked keeps that upload out of the public dataset " +
                "and does not change your earlier uploads. To withdraw uploads you already allowed, " +
                "DM @SoundJona on Discord with your campaign ID: they are then left out of future releases, " +
                "but copies already downloaded can’t be recalled. You must be 13 or older, or have a parent’s permission. " +
                "The campaign is run by @SoundJona; contact details are on the campaign page."
        assertEquals("dx-consent-v4", AnkiquestDonationPublication.TEXT)
        val texts =
            listOf("en", "de", "es", "fr", "pt").associateWith { language ->
                val configuration = Configuration(targetContext.resources.configuration)
                configuration.setLocale(Locale.forLanguageTag(language))
                val context = targetContext.createConfigurationContext(configuration)
                val label = context.getString(R.string.aq_donation_public)
                val text = context.getString(R.string.aq_donation_public_help)
                for (fact in listOf("MIT", "revlog-only", "Anki", "@SoundJona", "Discord", "13")) {
                    assertTrue(text.contains(fact, ignoreCase = true), "$language: $fact")
                }
                for (scope in listOf(R.string.aq_donation_public_scope, R.string.aq_donation_public_device)) {
                    assertTrue("RWKV" in context.getString(scope) && "AnkiQuest" in context.getString(scope), language)
                }
                label to text
            }
        assertEquals("Also publish my review history in a public dataset" to help, texts["en"])
        assertEquals(texts.size, texts.values.toSet().size, "every language has its own text")
    }

    @Test
    fun `without an address the campaign gets nothing`() =
        runBlocking {
            addReviews()
            sayYes()
            AnkiquestDonation.campaign = null
            assertEquals(Outcome.DONATED, run())
            assertTrue(linkRequests.isEmpty())
        }

    @Test
    fun `without an address a yes covers only AnkiQuest`() =
        runBlocking {
            addReviews()
            AnkiquestDonation.campaign = null
            assertEquals(Consent(enrolled, optedOut), agree(publish = false).current())
            assertEquals(listOf(true to false), rows.values.map { it.server to it.campaign })
            assertEquals(Outcome.DONATED, run())

            // A later build with the address still sends it nothing.
            serveCampaign()
            nextMonth()
            addReviews()
            assertEquals(Outcome.DONATED, run())
            assertTrue(linkRequests.isEmpty())
        }

    @Test
    fun `without an address the campaign is withdrawn even when an answer is lost`() =
        runBlocking {
            addReviews()
            AnkiquestDonation.campaign = null
            for (lost in listOf("/retraction/campaign", "/enrollment")) {
                rows.clear()
                col.config.remove(AnkiquestDonation.COLLECTION_KEY)
                val decision = assertNotNull(AnkiquestDonation.check())
                before = { request ->
                    if (request.path.endsWith(lost)) {
                        if (lost == "/enrollment") answer(request)
                        TestResponse(HTTP_UNAVAILABLE)
                    } else {
                        null
                    }
                }
                AnkiquestDonation.agree(decision, Event.YES, false)
                assertEquals(true, rows.values.single().campaign, lost)
                before = { null }
                assertTrue(AnkiquestDonation.withdrawPending())
                assertEquals(listOf(true to false), rows.values.map { it.server to it.campaign }, lost)
            }
        }

    @Test
    fun `without an address no language mentions the campaign`() {
        AnkiquestDonation.campaign = null
        for (language in listOf("en", "de", "es", "fr", "pt")) {
            val context = inLanguage(language)
            val paragraphs = AnkiquestDonation.disclosure(context, null).split("\n\n")
            assertEquals(3, paragraphs.size, language)
            val summary = AnkiquestDonation.summary(context, null)
            assertTrue("AnkiQuest" in summary, language)
            for (text in paragraphs + summary + context.getString(R.string.aq_donation_setting_summary_server)) {
                for (word in listOf("Schoreels", "RWKV", "Dropbox", "ampa", "%1")) {
                    assertFalse(word in text, "$language: $word")
                }
            }
            assertTrue("AnkiQuest" in paragraphs[0] && "AnkiQuest" in paragraphs[1] && "16" in paragraphs[2], language)
        }
    }

    @Test
    fun `a withdrawal stops one transfer`() =
        runBlocking {
            addReviews()
            serveCampaign()
            AnkiquestDonation.withdraw(targetContext, sayYes(), Recipient.SERVER)
            assertEquals(Outcome.DONATED, run())
            assertTrue(uploads.isEmpty())
            assertEquals(1, campaignFiles.size)

            val again = assertNotNull(AnkiquestDonation.check())
            AnkiquestDonation.withdraw(targetContext, again, Recipient.CAMPAIGN)
            assertEquals(Outcome.STOPPED, run())
            assertEquals(1, campaignFiles.size)
        }

    @Test
    fun `a late campaign withdrawal stops the file`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign()
            val answer = before
            before = { request ->
                if (request.path == "/v1/upload-link") {
                    rows.values.single().campaign = false
                }
                answer(request)
            }
            run()
            assertEquals(1, linkRequests.size)
            assertTrue(campaignFiles.isEmpty())
        }

    @Test
    fun `a bad campaign answer is a failure`() =
        runBlocking {
            addReviews()
            sayYes()
            serveCampaign(link = "https://example.com/apitul/1/one")
            assertTrue(runCatching { run() }.isFailure)
            assertTrue(campaignFiles.isEmpty())
            assertEquals(1, uploads.size, "the server still got its donation")

            nextDay()
            serveCampaign(receipt = "")
            assertTrue(runCatching { run() }.isFailure)
            assertEquals(1, campaignFiles.size)

            // Only the receipt may be missing, so the file waits a day before it goes out again.
            serveCampaign()
            assertEquals(Outcome.NOTHING_DUE, run())
            assertEquals(1, campaignFiles.size)
            nextDay()
            assertEquals(Outcome.DONATED, run(), "the campaign is tried again, the server is not")
            assertEquals(1, uploads.size)
        }

    /** Answers the server's upload with [status]. */
    private fun refuseUpload(status: Int) {
        before = { if (it.method == "PUT" && it.path.count { c -> c == '/' } == 4) TestResponse(status) else null }
    }

    private fun told(): String? {
        val manager = assertNotNull(targetContext.getSystemService<NotificationManager>())
        val told = shadowOf(manager).getNotification(NotificationId.ANKIQUEST_DONATION_FAILED) ?: return null
        manager.cancelAll()
        return told.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    }

    @Test
    fun `a donation that is too large waits a month and says so`() =
        runBlocking {
            setupNotificationChannels(targetContext)
            addReviews()
            sayYes()
            refuseUpload(HTTP_ENTITY_TOO_LARGE)
            assertEquals(Outcome.NOTHING_DUE, run())
            assertEquals(targetContext.getString(R.string.aq_donation_too_large), told())
            assertTrue(AnkiquestDonation.tooLarge(assertNotNull(AnkiquestDonation.check()), Recipient.SERVER))
            nextDay()
            assertEquals(Outcome.NOTHING_DUE, run())
            assertEquals(1, uploads.size, "not sent again the next day")

            // The same when only this device knows the size.
            nextMonth()
            val limit = AnkiquestDonation.maxBytes
            AnkiquestDonation.maxBytes = 1
            try {
                assertEquals(Outcome.NOTHING_DUE, run())
                assertEquals(targetContext.getString(R.string.aq_donation_too_large), told())
                nextDay()
                run()
                assertNull(told())
                assertEquals(1, uploads.size)
            } finally {
                AnkiquestDonation.maxBytes = limit
            }

            nextMonth()
            before = { null }
            assertEquals(Outcome.DONATED, run())
            assertFalse(AnkiquestDonation.tooLarge(assertNotNull(AnkiquestDonation.check()), Recipient.SERVER))
        }

    @Test
    fun `a file the server refuses waits a day, and a month after the third time`() =
        runBlocking {
            setupNotificationChannels(targetContext)
            addReviews()
            sayYes()
            refuseUpload(HTTP_BAD_REQUEST)
            for (day in 1..3) {
                assertTrue(runCatching { run() }.isFailure)
                assertEquals(Outcome.NOTHING_DUE, run())
                assertEquals(day, uploads.size)
                assertEquals(if (day == 3) targetContext.getString(R.string.aq_donation_paused) else null, told())
                nextDay()
            }
            assertEquals(Outcome.NOTHING_DUE, run())
            assertEquals(3, uploads.size)
        }

    @Test
    fun `a server out of reach is tried again soon`() =
        runBlocking {
            addReviews()
            sayYes()
            refuseUpload(HTTP_UNAVAILABLE)
            assertTrue(runCatching { run() }.isFailure)
            before = { null }
            assertEquals(Outcome.DONATED, run())
        }

    @Test
    fun `an upload Android ends waits a day, and a month after the third time`() =
        runBlocking {
            setupNotificationChannels(targetContext)
            addReviews()
            sayYes()
            for (day in 1..3) {
                val work = launch(Dispatchers.IO, CoroutineStart.LAZY) { run() }
                before = { request ->
                    if (request.method == "PUT") work.cancel()
                    null
                }
                work.join()
                assertTrue(work.isCancelled)
                before = { null }
                assertEquals(Outcome.NOTHING_DUE, run())
                assertEquals(day, uploads.size)
                assertEquals(if (day == 3) targetContext.getString(R.string.aq_donation_paused) else null, told())
                nextDay()
            }
            assertEquals(Outcome.NOTHING_DUE, run())
            nextMonth()
            assertEquals(Outcome.DONATED, run())
        }
}
