// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.NotificationManager
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import anki.scheduler.CardAnswer.Rating
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestDonation.Outcome
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Event
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Export
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Recipient
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.RecipientConsent
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.libanki.CollectionFiles
import com.ichi2.anki.libanki.importCollectionPackage
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import net.ankiweb.rsdroid.BackendFactory
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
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

/** The campaign logs which app and [version] sent a file, and may not publish it. */
internal fun assertCampaignHeaders(
    ask: TestRequest,
    version: String,
) {
    assertEquals(listOf("ankiquest-android"), ask.headers["X-Campaign-Client"])
    assertEquals(listOf(version), ask.headers["X-Campaign-Client-Version"])
    assertEquals(listOf("no"), ask.headers["X-Campaign-Public-Sharing"])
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
        AnkiquestCapabilities.forgetMemory()
        server = AnkiquestTestServer { request -> before(request) ?: answer(request) }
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

    private fun addReviews() {
        repeat(3) { addBasicNote("private front $it", "private back $it") }
        repeat(3) {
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

    @Test
    fun `a remote withdrawal stops the upload`() =
        runBlocking {
            addReviews()
            sayYes()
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
            // It would name a publication wording, and the app shows none.
            assertTrue(linkRequests.none { it.headers.containsKey("X-Campaign-Consent-Text") })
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
            // AnkiQuest's own copy, which may be published, stays apart from the campaign's.
            assertTrue("AnkiQuest" in paragraphs[1] && "Schoreels" !in paragraphs[1], language)
            for (fact in listOf("Schoreels", "MIT", "Dropbox", "90", "IP", "@SoundJona", "Discord", "donations.html")) {
                assertTrue(fact in paragraphs[2], "$language: $fact")
            }
            assertTrue("13" in paragraphs[3], language)
        }
    }

    @Test
    fun `without an address the campaign gets nothing`() =
        runBlocking {
            addReviews()
            sayYes()
            assertEquals(Outcome.DONATED, run())
            assertTrue(linkRequests.isEmpty())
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

            serveCampaign(receipt = "")
            assertTrue(runCatching { run() }.isFailure)
            assertEquals(1, campaignFiles.size)

            serveCampaign()
            assertEquals(Outcome.DONATED, run(), "the campaign is tried again, the server is not")
            assertEquals(1, uploads.size)
        }
}
