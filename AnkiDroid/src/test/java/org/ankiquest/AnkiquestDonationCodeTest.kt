// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.ClipboardManager
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.fragment.app.DialogFragment
import androidx.test.ext.junit.runners.AndroidJUnit4
import anki.scheduler.CardAnswer.Rating
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.setIntroductionSlidesShown
import com.ichi2.testutils.BackupManagerTestUtilities
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.net.HttpURLConnection.HTTP_CONFLICT
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.net.HttpURLConnection.HTTP_UNAVAILABLE
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Donating without an account, against a server that keeps one owner per collection ID. */
@RunWith(AndroidJUnit4::class)
class AnkiquestDonationCodeTest : RobolectricTest() {
    /** [code] is null once an account owns the row. */
    private class Row(
        var code: String?,
        var server: Boolean = true,
        var campaign: Boolean = true,
    )

    private val rows = mutableMapOf<String, Row>()
    private var features = listOf(AnkiquestDonation.FEATURE, AnkiquestDonation.FEATURE_CODE)
    private var before: (TestRequest) -> TestResponse? = { null }
    private lateinit var server: AnkiquestTestServer
    private val enrolled = RecipientConsent.Enrolled(AnkiquestDonationRule.DISCLOSURE)
    private val both = Consent(enrolled, enrolled)
    private val neither = Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)

    /** The Keystore does not exist here. */
    private object Mirror : AnkiquestDonationCodes.Seal {
        override fun seal(plain: ByteArray) = plain.reversedArray()

        override fun open(sealed: ByteArray) = sealed.reversedArray()
    }

    private val codes get() = File(targetContext.noBackupFilesDir, "ankiquest-donation-codes")

    private val left get() = File(targetContext.noBackupFilesDir, "ankiquest-donation-left")

    @Before
    fun start() {
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        AnkiquestCapabilities.forgetMemory()
        codes.delete()
        left.delete()
        AnkiquestDonationPublication.file().delete()
        AnkiquestDonationCodes.forgetMemory()
        AnkiquestDonationCodes.seal = Mirror
        server = AnkiquestTestServer { request -> before(request) ?: answer(request) }
        AnkiquestDonation.campaign = server.url.toHttpUrl()
        AnkiDroidApp.sharedPrefs().edit(commit = true) { putString(AnkiquestPreferences.PREF_URL, server.url) }
    }

    @After
    fun stop() {
        AnkiquestDonation.asksOnFirstStart = false
        AnkiquestDonation.campaign = null
        server.close()
    }

    private fun signIn() =
        AnkiDroidApp.sharedPrefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_USER, "cerro")
            putString(AnkiquestPreferences.PREF_TOKEN, "cerro-token")
        }

    private fun record(
        id: String,
        row: Row?,
    ): JSONObject {
        fun choice(active: Boolean?) =
            when (active) {
                null -> JSONObject().put("kind", "undecided")
                true -> JSONObject().put("kind", "enrolled").put("disclosure", 1)
                false -> JSONObject().put("kind", "opted_out")
            }
        return JSONObject()
            .put("id", id)
            .put("consent", JSONObject().put("server", choice(row?.server)).put("campaign", choice(row?.campaign)))
            .apply { if (row?.code != null) put("owner", JSONObject().put("kind", "code")) }
    }

    private fun answer(request: TestRequest): TestResponse? {
        if (request.path == "/api/capabilities") {
            return TestResponse.json(JSONObject().put("version", 1).put("features", JSONArray(features)))
        }
        val code = request.headers.getFirst(AnkiquestDonor.CODE_HEADER)
        if (request.path.startsWith("/api/donations/cerro/")) {
            assertEquals("Bearer cerro-token", request.authorization)
            val (id, action) = request.path.removePrefix("/api/donations/cerro/").split('/', limit = 2) + ""
            val row = rows[id]
            if (action == "claim") {
                if (row == null || row.code != code) return TestResponse(HTTP_NOT_FOUND)
                row.code = null
            } else {
                assertNull(code, "the code goes only to the claim")
                if (row?.code != null) return TestResponse(HTTP_NOT_FOUND)
                if (request.method == "PUT" && action.isEmpty()) {
                    return TestResponse.json(JSONObject().put("donation", JSONObject().put("id", id)))
                }
                when (action) {
                    "enrollment" -> rows.getOrPut(id) { Row(null) }
                    "retraction/server" -> rows.getValue(id).server = false
                    "retraction/campaign" -> rows.getValue(id).campaign = false
                }
            }
            return TestResponse.json(record(id, rows[id]))
        }
        if (request.path == "/api/devices/cerro") {
            assertEquals("Bearer cerro-token", request.authorization)
            val device = JSONObject(mapOf("id" to "7", "kind" to "app", "created_at" to 1, "current" to true))
            return TestResponse.json(JSONObject().put("devices", JSONArray(listOf(device))))
        }
        if (!request.path.startsWith("/api/accountless-donations/")) return null
        assertNull(request.authorization, "no account in a request without one")
        assertTrue(assertNotNull(code).matches(Regex("[0-9a-f]{32}")))
        assertFalse(code in request.path)
        val parts = request.path.removePrefix("/api/accountless-donations/").split('/')
        val id = parts[0]
        val row = rows[id]
        if (row != null && row.code != code) return TestResponse(HTTP_NOT_FOUND)
        when ("${request.method} ${parts.drop(1).joinToString("/")}".trim()) {
            "GET" -> Unit
            "PUT enrollment" -> {
                if (row != null && !(row.server && row.campaign)) return TestResponse(HTTP_CONFLICT)
                rows.getOrPut(id) { Row(code) }
            }
            "PUT retraction/server" -> rows.getValue(id).server = false
            "PUT retraction/campaign" -> rows.getValue(id).campaign = false
            "PUT" -> {
                assertTrue(rows.getValue(id).server, "an upload after a withdrawal")
                return TestResponse.json(JSONObject().put("donation", JSONObject().put("id", id)))
            }
            else -> return null
        }
        return TestResponse.json(record(id, rows[id]))
    }

    private val uploads
        get() =
            server.requests.filter {
                it.method == "PUT" &&
                    it.path.matches(
                        Regex("/api/(accountless-donations|donations/cerro)/[^/]+"),
                    )
            }
    private val enrollments get() = server.requests.filter { it.path.endsWith("/enrollment") }

    private fun storedId(): String? = col.config.get<String>(AnkiquestDonation.COLLECTION_KEY)

    private fun addReviews() {
        repeat(2) { addBasicNote("front $it", "back $it") }
        repeat(2) { col.sched.answerCard(assertNotNull(col.sched.card), Rating.EASY) }
    }

    private suspend fun check() = assertNotNull(AnkiquestDonation.check())

    /** What a tap on Yes does, without the worker. */
    private suspend fun sayYes() = check().let { AnkiquestDonation.await(it) ?: AnkiquestDonation.enroll(it, Event.YES) }

    private suspend fun run() = AnkiquestDonation.run(targetContext)

    private suspend fun withdraw(recipient: Recipient) = assertNotNull(AnkiquestDonation.withdraw(targetContext, check(), recipient))

    /** As after the app restarts: only what is stored counts. */
    private fun restart() {
        AnkiquestDonationCodes.forgetMemory()
        AnkiquestDonation.forgetMemory()
    }

    @Test
    fun `yes without an account sends reviews under a stored code`(): Unit =
        runBlocking {
            addReviews()
            assertEquals(Consent(), check().current())
            assertNull(storedId())
            assertFalse(codes.exists(), "looking stores nothing")

            assertEquals(both, assertNotNull(sayYes()).current())
            val id = assertNotNull(storedId())
            restart()
            assertEquals(rows.getValue(id).code, assertNotNull(AnkiquestDonation.code()).code)
            assertEquals(Outcome.DONATED, run())
            assertEquals("/api/accountless-donations/$id", uploads.single().path)
            assertFalse(rows.getValue(id).code!! in uploads.single().bytes.toString(Charsets.ISO_8859_1))
            assertEquals(Outcome.NOTHING_DUE, run())
        }

    @Test
    fun `the first start asks once and shows the code`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        AnkiquestGreeting.remember(AnkiquestGreeting.State.SHOWN)
        AnkiquestOptimizeReminder.remember(AnkiquestOptimizeRule.State.Off)
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()

        AnkiquestDonation.asksOnFirstStart = true
        AnkiquestDonation.firstStart(host)
        advanceRobolectricLooperUntil { dialog<AnkiquestDonationPromptDialog>(host) != null }
        val question = dialog<AnkiquestDonationPromptDialog>(host)!!
        val body = assertNotNull(question.findViewById<TextView>(R.id.ankiquest_donation_message)).text
        assertTrue(targetContext.getString(R.string.aq_donation_short_code) in body)
        question.findViewById<View>(R.id.ankiquest_donation_details)!!.performClick()
        val details = ShadowDialog.getLatestDialog() as AlertDialog
        val disclosure = assertNotNull(details.findViewById<TextView>(R.id.ankiquest_donation_message)).text
        assertTrue(targetContext.getString(R.string.aq_donation_body_code) in disclosure)
        assertTrue("${server.url}/privacy" in disclosure)
        assertFalse("L. David Weil" in disclosure)
        details.cancel()
        question.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        // With the campaign's address, the box comes before the code.
        dialog<AnkiquestDonationPublicationDialog>(host)?.let {
            assertNull(dialog<AnkiquestDonationCodeDialog>(host))
            it.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        }
        advanceRobolectricLooperUntil { dialog<AnkiquestDonationCodeDialog>(host) != null }

        val shown = dialog<AnkiquestDonationCodeDialog>(host)!!
        val code = runBlocking { assertNotNull(AnkiquestDonation.code()) }
        assertEquals(code.id to code.code, AnkiquestDonationCodes.parse(message(shown)))
        shown.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        val clip = targetContext.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals(code.id to code.code, AnkiquestDonationCodes.parse(clip.getItemAt(0).text.toString()))
        assertTrue(shown.isShowing, "copying leaves the code open")
        assertTrue(enrollments.isEmpty(), "the collection is empty")
        shown.dismiss()
        advanceRobolectricLooper()

        AnkiquestDonation.firstStart(host)
        advanceRobolectricLooper()
        assertNull(dialog<AnkiquestDonationPromptDialog>(host))
        BackupManagerTestUtilities.reset()
    }

    private inline fun <reified T : DialogFragment> dialog(host: DeckPicker): AlertDialog? =
        host.supportFragmentManager.fragments
            .filterIsInstance<T>()
            .firstOrNull()
            ?.dialog as AlertDialog?

    private fun message(dialog: AlertDialog) = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()

    @Test
    fun `each recipient is withdrawn alone`(): Unit =
        runBlocking {
            addReviews()
            sayYes()
            val first = assertNotNull(AnkiquestDonation.code())
            assertEquals(Consent(RecipientConsent.OptedOut, enrolled), withdraw(Recipient.SERVER).current())
            assertNotEquals(Outcome.DONATED, run())
            assertEquals(0, uploads.size)
            assertEquals(neither, withdraw(Recipient.CAMPAIGN).current())

            val again = assertNotNull(AnkiquestDonation.restart(check()))
            assertEquals(both, assertNotNull(AnkiquestDonation.enroll(again, Event.TURN_ON)).current())
            val second = assertNotNull(AnkiquestDonation.code())
            assertNotEquals(first.id, second.id)
            assertEquals(listOf(first.id), AnkiquestDonation.earlierIds())
            assertNotEquals(first.code, second.code)
        }

    @Test
    fun `a yes waits for reviews`(): Unit =
        runBlocking {
            val decision = assertNotNull(sayYes())
            assertTrue(AnkiquestDonation.donating(decision, Recipient.SERVER))
            assertNull(storedId())
            assertEquals(Outcome.NOTHING_DUE, run())
            assertTrue(enrollments.isEmpty())

            restart()
            val code = assertNotNull(AnkiquestDonation.code())
            addReviews()
            assertEquals(Outcome.DONATED, run())
            assertEquals(code.id, storedId())
            assertEquals(code.code, rows.getValue(code.id).code)
            assertEquals(1, enrollments.size)
        }

    @Test
    fun `a withdrawal while the yes waits is kept`(): Unit =
        runBlocking {
            sayYes()
            withdraw(Recipient.SERVER)
            assertFalse(AnkiquestDonation.donating(check(), Recipient.SERVER))
            assertTrue(AnkiquestDonation.donating(check(), Recipient.CAMPAIGN))
            addReviews()
            run()
            assertEquals(0, uploads.size)
            assertEquals(listOf(false to true), rows.values.map { it.server to it.campaign })
        }

    @Test
    fun `withdrawn while waiting`(): Unit =
        runBlocking {
            sayYes()
            Recipient.entries.forEach { withdraw(it) }
            addReviews()
            assertEquals(Outcome.NOTHING_DUE, run())
            assertTrue(rows.isEmpty())
            assertNull(storedId())
        }

    @Test
    fun `a synced ID ends a waiting yes`(): Unit =
        runBlocking {
            sayYes()
            addReviews()
            val other = "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f"
            rows[other] = Row("f".repeat(32))
            col.config.set(AnkiquestDonation.COLLECTION_KEY, other)
            assertEquals(Outcome.NOTHING_DUE, run())
            assertTrue(enrollments.isEmpty())
            assertNull(AnkiquestDonation.check(), "no code here, so this device neither asks nor sends")
            assertTrue(AnkiquestDonation.elsewhere())
            signIn()
            assertNull(AnkiquestDonation.check(), "nor does an account that doesn't own it")
            assertTrue(AnkiquestDonation.elsewhere())
            assertTrue(enrollments.isEmpty())
            before = { TestResponse(HTTP_UNAVAILABLE) }
            assertFalse(AnkiquestDonation.elsewhere(), "an unreachable server says nothing")
        }

    @Test
    fun `a withdrawal from a yes that never reached the server ends with it`(): Unit =
        runBlocking {
            signIn()
            sayYes()
            withdraw(Recipient.SERVER)
            addReviews()
            val synced = "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f"
            rows[synced] = Row(null)
            col.config.set(AnkiquestDonation.COLLECTION_KEY, synced)
            assertEquals(Outcome.DONATED, run())
            assertEquals("/api/donations/cerro/$synced", uploads.single().path)
            assertTrue(AnkiquestDonation.withdrawPending())
            assertTrue(server.requests.none { "/retraction/" in it.path })
        }

    @Test
    fun `a donation whose ID a sync removed can still be withdrawn`(): Unit =
        runBlocking {
            addReviews()
            for (account in listOf(false, true)) {
                if (account) signIn()
                val decision = assertNotNull(sayYes())
                val id = assertNotNull(storedId())
                assertTrue(AnkiquestDonation.lost().isEmpty())
                if (!account) {
                    // Offline withdrawals from it still go out as well.
                    before = { TestResponse(HTTP_UNAVAILABLE) }
                    assertNull(AnkiquestDonation.withdraw(targetContext, decision, Recipient.SERVER))
                    before = { null }
                }

                // A full download, or the newer side's settings.
                col.config.remove(AnkiquestDonation.COLLECTION_KEY)
                assertEquals(listOf(id), AnkiquestDonation.lost())
                if (!account) {
                    assertNotNull(AnkiquestDonationCodes.find(id), "its code can be shown")
                    assertTrue(AnkiquestDonation.withdrawPending())
                    assertEquals(false to true, rows.getValue(id).let { it.server to it.campaign })
                }
                assertNull(storedId(), "another collection must not get the ID")

                assertTrue(AnkiquestDonation.withdrawLost(targetContext, id))
                assertEquals(false to false, rows.getValue(id).let { it.server to it.campaign })
                assertTrue(AnkiquestDonation.lost().isEmpty())
                assertTrue(id in AnkiquestDonation.earlierIds())
            }
        }

    @Test
    fun `a donation another device ended is not lost`(): Unit =
        runBlocking {
            addReviews()
            signIn()
            sayYes()
            val id = assertNotNull(storedId())
            col.config.set(AnkiquestDonation.COLLECTION_KEY, "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f")
            rows.getValue(id).server = false
            assertEquals(listOf(id), AnkiquestDonation.lost(), "the campaign still has it")
            rows.getValue(id).campaign = false
            assertTrue(AnkiquestDonation.lost().isEmpty())
        }

    @Test
    fun `a lost donation is withdrawn later when the server is out of reach`(): Unit =
        runBlocking {
            addReviews()
            sayYes()
            val id = assertNotNull(storedId())
            col.config.set(AnkiquestDonation.COLLECTION_KEY, "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f")
            before = { TestResponse(HTTP_UNAVAILABLE) }
            assertFalse(AnkiquestDonation.withdrawLost(targetContext, id))
            assertTrue(AnkiquestDonation.lost().isEmpty(), "nothing left to do for the player")
            before = { null }
            assertTrue(AnkiquestDonation.withdrawPending())
            assertEquals(false to false, rows.getValue(id).let { it.server to it.campaign })
        }

    /** Signs out with a withdrawal the server did not get, and returns the donation's ID. */
    private suspend fun signOutUnsent(): String {
        addReviews()
        signIn()
        val decision = assertNotNull(sayYes())
        before = { TestResponse(HTTP_UNAVAILABLE) }
        assertNull(AnkiquestDonation.withdraw(targetContext, decision, Recipient.SERVER))
        AnkiquestAccountSettings.signOutHere(assertNotNull(HomeAccount.current()))
        assertFalse(AnkiDroidApp.sharedPrefs().contains(AnkiquestPreferences.PREF_TOKEN), "signed out at once")
        assertFalse(AnkiquestDonation.withdrawPending())
        before = { null }
        return assertNotNull(storedId())
    }

    private val signOuts get() = server.requests.filter { it.path == "/api/devices/cerro" && it.method == "POST" }

    @Test
    fun `a withdrawal survives signing out`(): Unit =
        runBlocking {
            val id = signOutUnsent()
            assertTrue(signOuts.isEmpty(), "the server still needs the session")
            assertNotEquals(Outcome.DONATED, run())
            assertEquals(0, uploads.size)
            assertTrue(AnkiquestDonation.withdrawPending())
            assertEquals(false to true, rows.getValue(id).let { it.server to it.campaign })
            assertEquals(1, signOuts.size)
            assertFalse(left.exists())
        }

    @Test
    fun `a session that ended elsewhere is not kept for the withdrawal`(): Unit =
        runBlocking {
            signOutUnsent()
            before = { if (it.authorization != null) TestResponse(HTTP_UNAUTHORIZED) else null }
            AnkiquestDonation.withdrawPending()
            assertFalse(left.exists())
            assertTrue(AnkiquestDonation.withdrawPending(), "nothing can be sent until the player signs in again")
            before = { null }
            signIn()
            assertTrue(AnkiquestDonation.withdrawPending())
            assertEquals(false, rows.values.single().server)
        }

    @Test
    fun `signing out without a withdrawal ends the session at once`(): Unit =
        runBlocking {
            signIn()
            AnkiquestAccountSettings.signOutHere(assertNotNull(HomeAccount.current()))
            assertEquals(1, signOuts.size)
            assertFalse(left.exists())
        }

    @Test
    fun `a failing Keystore stops the donation, not the app`(): Unit =
        runBlocking {
            addReviews()
            AnkiquestDonationCodes.seal =
                object : AnkiquestDonationCodes.Seal {
                    override fun seal(plain: ByteArray) = throw ProviderException("Keystore")

                    override fun open(sealed: ByteArray) = throw ProviderException("Keystore")
                }
            assertNull(sayYes())
            assertTrue(enrollments.isEmpty())
            codes.writeBytes(byteArrayOf(1))
            restart()
            assertNull(AnkiquestDonation.code())
        }

    @Test
    fun `a restored backup without the code asks again`(): Unit =
        runBlocking {
            val old = assertNotNull(sayYes()).session.activeId()
            codes.delete()
            restart()
            val decision = check()
            assertEquals(Consent(), decision.current())
            assertFalse(AnkiquestDonation.donating(decision, Recipient.SERVER))
            addReviews()
            assertEquals(both, assertNotNull(sayYes()).current())
            assertNotEquals(old, storedId())
        }

    @Test
    fun `without an account the settings need a server that takes such donations`(): Unit =
        runBlocking {
            assertTrue(AnkiquestDonation.offered())
            features = listOf(AnkiquestDonation.FEATURE)
            AnkiquestCapabilities.refresh(HomeAccount(server.url, "", ""))
            assertFalse(AnkiquestDonation.offered())
            signIn()
            assertTrue(AnkiquestDonation.offered())
        }

    @Test
    fun `a donation can be stopped while the server takes none`(): Unit =
        runBlocking {
            addReviews()
            // Enrolled on another device.
            signIn()
            val id = "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f"
            rows[id] = Row(null)
            col.config.set(AnkiquestDonation.COLLECTION_KEY, id)
            assertEquals(both, check().current())

            features = emptyList()
            AnkiquestCapabilities.refresh(assertNotNull(HomeAccount.current()))
            before = { if ("donations" in it.path) TestResponse(HTTP_NOT_FOUND) else null }
            assertNull(AnkiquestDonation.check())
            assertTrue(AnkiquestDonation.offered())
            assertEquals(id, AnkiquestDonation.unverified())
            assertFalse(AnkiquestDonation.withdrawLost(targetContext, id))
            assertNull(AnkiquestDonation.unverified())
            assertTrue(AnkiquestDonation.earlierIds().isEmpty())

            before = { null }
            assertTrue(AnkiquestDonation.withdrawPending())
            assertEquals(false to false, rows.getValue(id).let { it.server to it.campaign })
        }

    @Test
    fun `a lost enrollment keeps the code`(): Unit =
        runBlocking {
            sayYes()
            addReviews()
            before = { request ->
                if (request.path.endsWith("/enrollment")) {
                    answer(request)
                    TestResponse(HTTP_UNAVAILABLE)
                } else {
                    null
                }
            }
            run()
            val id = assertNotNull(storedId())
            assertNotNull(AnkiquestDonationCodes.find(id))
            before = { null }
            Recipient.entries.forEach { withdraw(it) }
            run()
            assertEquals(listOf(false to false), rows.values.map { it.server to it.campaign })
            assertNotNull(AnkiquestDonationCodes.find(id))
        }

    @Test
    fun `signing in keeps the code until moved`(): Unit =
        runBlocking {
            addReviews()
            sayYes()
            assertEquals(Outcome.DONATED, run())
            val id = assertNotNull(storedId())
            assertFalse(AnkiquestDonation.movable())

            signIn()
            assertTrue(AnkiquestDonation.movable())
            assertEquals(both, check().current())
            assertEquals(Outcome.NOTHING_DUE, run())
            assertNotNull(rows.getValue(id).code)

            assertEquals(both, assertNotNull(AnkiquestDonation.move()).current())
            assertNull(rows.getValue(id).code)
            assertNull(AnkiquestDonation.code())
            assertFalse(AnkiquestDonation.movable())
            assertEquals(both, check().current())
            assertEquals(Outcome.NOTHING_DUE, run(), "the interval moves too")
            assertEquals(1, uploads.size)
        }

    /** Names this test's server as the campaign. */
    private fun serveCampaign() {
        AnkiquestDonation.campaign = server.url.toHttpUrl()
        before = { request ->
            when (request.path) {
                "/donations.html" -> TestResponse(HTTP_OK, "https://www.dropbox.com/request/Ab12".toByteArray())
                "/v1/upload-link" -> TestResponse.json(JSONObject().put("link", "${server.url}/apitul/1/one"))
                "/apitul/1/one" -> TestResponse.json(JSONObject().put("content-hash", "a".repeat(64)))
                else -> null
            }
        }
    }

    private suspend fun agree(publish: Boolean) = assertNotNull(AnkiquestDonation.agree(check(), Event.YES, publish))

    private fun mark(): String? = col.config.get<String>(AnkiquestDonationPublication.MARK_KEY)

    private val answers
        get() = server.requests.filter { it.path == "/v1/upload-link" }.map { it.headers["X-Campaign-Public-Sharing"]?.single() }

    /** One more monthly upload. */
    private suspend fun uploadAgain() {
        (TimeManager.time as MockTime).addD(31)
        addReviews()
        assertEquals(Outcome.DONATED, run())
    }

    @Test
    fun `the publication answer waits with the yes`(): Unit =
        runBlocking {
            val waiting = agree(publish = true)
            assertEquals(Choice.YES, AnkiquestDonation.publication(waiting))
            assertNull(mark(), "an empty collection stays untouched")
            restart()
            serveCampaign()
            addReviews()
            assertEquals(Outcome.DONATED, run())
            uploadAgain()
            assertEquals(listOf<String?>("yes", "yes"), answers)
        }

    @Test
    fun `an answer taken back or withdrawn while the yes waits is a no`(): Unit =
        runBlocking {
            val waiting = agree(publish = true)
            AnkiquestDonation.publish(waiting, false)
            assertEquals(Choice.NO, AnkiquestDonation.publication(waiting))
            AnkiquestDonation.publish(waiting, true)
            withdraw(Recipient.CAMPAIGN)
            assertNull(AnkiquestDonation.publication(check()))
            assertFalse(AnkiquestDonationPublication.ticked(assertNotNull(AnkiquestDonation.code()).id))
            assertNull(mark())
            withdraw(Recipient.SERVER)

            agree(publish = false)
            serveCampaign()
            addReviews()
            assertEquals(Outcome.DONATED, run())
            assertEquals(listOf<String?>("no"), answers)
        }

    @Test
    fun `without an account the answer changes both ways and moves to the account`(): Unit =
        runBlocking {
            serveCampaign()
            addReviews()
            agree(publish = false)
            assertEquals(Outcome.DONATED, run())
            AnkiquestDonation.publish(check(), true)
            uploadAgain()
            signIn()
            assertNotNull(AnkiquestDonation.move())
            assertEquals(Choice.YES, AnkiquestDonation.publication(check()))
            uploadAgain()
            AnkiquestDonation.publish(check(), false)
            uploadAgain()
            assertEquals(listOf<String?>("no", "yes", "yes", "no"), answers)
        }

    @Test
    fun `a donation withdrawn with its saved code loses the answer`(): Unit =
        runBlocking {
            addReviews()
            agree(publish = true)
            val code = assertNotNull(AnkiquestDonation.code())
            assertTrue(AnkiquestDonation.withdrawSaved(code.id, code.code, setOf(Recipient.CAMPAIGN)))
            assertFalse(AnkiquestDonationPublication.ticked(code.id))
            assertNull(mark())
        }

    @Test
    fun `without an account the campaign still learns the app and its version`(): Unit =
        runBlocking {
            mockkObject(AnkiquestUpdater)
            try {
                every { AnkiquestUpdater.installed() } returns "quest-27"
                serveCampaign()
                addReviews()
                sayYes()
                assertEquals(Outcome.DONATED, run())
                (TimeManager.time as MockTime).addD(31)
                addReviews()
                assertEquals(Outcome.DONATED, run())

                val asks = server.requests.filter { it.path == "/v1/upload-link" }
                assertEquals(2, asks.size)
                asks.forEach { assertCampaignHeaders(it, "quest-27") }
                // The retraction code is for AnkiQuest's server only.
                val campaign = asks + server.requests.filter { it.path == "/apitul/1/one" }
                assertEquals(4, campaign.size)
                assertTrue(campaign.none { it.headers.containsKey(AnkiquestDonor.CODE_HEADER) || it.authorization != null })
            } finally {
                unmockkObject(AnkiquestUpdater)
            }
        }

    @Test
    fun `a move keeps the last review the campaign got`(): Unit =
        runBlocking {
            serveCampaign()
            addReviews()
            sayYes()
            assertEquals(Outcome.DONATED, run())
            signIn()
            assertNotNull(AnkiquestDonation.move())
            (TimeManager.time as MockTime).addD(31)
            val sent = server.requests.count { it.path == "/v1/upload-link" }
            assertEquals(1, sent)
            assertEquals(Outcome.DONATED, run(), "the server still gets its file")
            assertEquals(sent, server.requests.count { it.path == "/v1/upload-link" })
        }

    @Test
    fun `a failed move keeps the code`(): Unit =
        runBlocking {
            addReviews()
            sayYes()
            signIn()
            before = { if (it.path.endsWith("/claim")) TestResponse(HTTP_UNAVAILABLE) else null }
            assertNull(AnkiquestDonation.move())
            assertNotNull(AnkiquestDonation.code())
            assertTrue(AnkiquestDonation.movable())
        }

    @Test
    fun `a server without the feature`(): Unit =
        runBlocking {
            addReviews()
            features = listOf(AnkiquestDonation.FEATURE)
            assertNull(AnkiquestDonation.check())
            assertTrue(server.requests.none { "donations" in it.path })
        }

    @Test
    fun `nobody enrolls with a code that could not be stored`(): Unit =
        runBlocking {
            addReviews()
            AnkiquestDonationCodes.seal =
                object : AnkiquestDonationCodes.Seal {
                    override fun seal(plain: ByteArray) = throw GeneralSecurityException("no key")

                    override fun open(sealed: ByteArray) = throw GeneralSecurityException("no key")
                }
            assertNull(sayYes())
            assertTrue(enrollments.isEmpty())
            assertNull(storedId())
        }

    @Test
    fun `a failed rename cannot leave a withdrawal code only in memory`() {
        val first = AnkiquestDonationCodes.Entry("a", "first", server.url)
        val second = AnkiquestDonationCodes.Entry("b", "second", server.url)
        assertTrue(AnkiquestDonationCodes.save(first))
        // Obstruct the next rename after the store has cached its first entry.
        assertTrue(codes.delete())
        assertTrue(codes.mkdir())
        val obstacle = File(codes, "keep")
        obstacle.writeText("other")
        try {
            assertFalse(AnkiquestDonationCodes.save(second))
            assertNull(AnkiquestDonationCodes.find(second.id))
            assertEquals("other", obstacle.readText())
        } finally {
            obstacle.delete()
            codes.delete()
        }

        assertTrue(AnkiquestDonationCodes.save(second))
        AnkiquestDonationCodes.forgetMemory()
        assertEquals(second.code, AnkiquestDonationCodes.find(second.id)?.code)
    }

    @Test
    fun `an unreadable code file is never overwritten`() {
        assertTrue(AnkiquestDonationCodes.save(AnkiquestDonationCodes.Entry("a", "secret", "https://example.org")))
        val written = codes.readBytes()
        restart()
        AnkiquestDonationCodes.seal =
            object : AnkiquestDonationCodes.Seal {
                override fun seal(plain: ByteArray) = plain

                override fun open(sealed: ByteArray) = throw GeneralSecurityException("lost key")
            }
        assertFalse(AnkiquestDonationCodes.save(AnkiquestDonationCodes.Entry("b", "other", "https://example.org")))
        assertTrue(written.contentEquals(codes.readBytes()))
        assertFalse("secret" in AnkiquestDonationCodes.Entry("a", "secret", "https://example.org").toString())
    }

    @Test
    fun `a saved code withdraws from another device`(): Unit =
        runBlocking {
            val id = "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f"
            val code = AnkiquestDonationCodes.create()
            rows[id] = Row(code)
            val text = targetContext.getString(R.string.aq_donation_code_text, id, code)
            assertEquals(id to code, AnkiquestDonationCodes.parse(text))
            assertNull(AnkiquestDonationCodes.parse(id))

            assertFalse(AnkiquestDonation.withdrawSaved(id, "0".repeat(32), setOf(Recipient.SERVER)))
            assertTrue(AnkiquestDonation.withdrawSaved(id, code, setOf(Recipient.CAMPAIGN)))
            assertEquals(true to false, rows.getValue(id).let { it.server to it.campaign })
            assertFalse(codes.exists())
        }

    @Test
    fun `codes are 128 bits and differ`() {
        val made = List(100) { AnkiquestDonationCodes.create() }
        assertTrue(made.all { it.matches(Regex("[0-9a-f]{32}")) })
        assertEquals(100, made.toSet().size)
    }
}
