// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Intent
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.setIntroductionSlidesShown
import com.ichi2.testutils.BackupManagerTestUtilities
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ankiquest.AnkiquestDonationPrompt.Decision.Session
import org.ankiquest.AnkiquestDonationRule.Answer
import org.ankiquest.AnkiquestDonationRule.Consent
import org.ankiquest.AnkiquestDonationRule.Event
import org.ankiquest.AnkiquestDonationRule.Export
import org.ankiquest.AnkiquestDonationRule.Inputs
import org.ankiquest.AnkiquestDonationRule.Moment
import org.ankiquest.AnkiquestDonationRule.Prompt
import org.ankiquest.AnkiquestDonationRule.Recipient
import org.ankiquest.AnkiquestDonationRule.RecipientConsent
import org.ankiquest.AnkiquestDonationRule.Step
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowDialog
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks [AnkiquestDonationPrompt] against `tests/fixtures/donation_prompt.json` from
 * AnkiQuest-Server, which the desktop add-on also follows. The rule's cases run through
 * [AnkiquestSharedRules], so they test the shared rules library itself. The prompt, the synced
 * part of its state, is the setting `donation_prompt` of `tests/fixtures/synced_settings.json`
 * ([AnkiquestSettingsSyncTest]); the server holds consent for the synced collection ID.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestDonationPromptTest : RobolectricTest() {
    private val dayMs = 86_400_000L
    private val id = "7e914fb3-d4da-4a56-a549-c61c502d707f"
    private val other = "e01dc7cf-d13d-4578-8ba2-a064a97b6e4a"
    private val enrolled = RecipientConsent.Enrolled(AnkiquestDonationRule.DISCLOSURE)

    private val fixture =
        JSONObject(
            checkNotNull(javaClass.classLoader?.getResource("ankiquest/donation_prompt.json")) { "missing donation prompt" }.readText(),
        )

    /** Each test is a new run of the app, which cannot make the export unless the test says so. */
    @Before
    fun newRun() {
        AnkiquestDonationPrompt.exported = Export.MISSING
        AnkiquestDonation.campaign = "https://campaign.example".toHttpUrl()
    }

    @After
    fun forgetCampaign() {
        AnkiquestDonation.campaign = null
    }

    private fun cases(section: String): List<JSONObject> =
        fixture.getJSONArray(section).objects().also { assertTrue(it.isNotEmpty(), section) }

    private fun prompt(json: JSONObject): Prompt = checkNotNull(AnkiquestDonationPrompt.parsePrompt(json)) { json.toString() }

    // The native fixture deliberately includes a zero disclosure. Send it through the rule
    // even though the network parser must reject it before constructing a Decision.
    private fun choice(raw: JSONObject): RecipientConsent =
        when (raw.getString("kind")) {
            "undecided" -> RecipientConsent.Undecided
            "opted_out" -> RecipientConsent.OptedOut
            "enrolled" -> RecipientConsent.Enrolled(raw.getInt("disclosure"))
            else -> error("unknown recipient choice")
        }

    private fun consent(case: JSONObject): Consent? {
        if (case.get("consent") == JSONObject.NULL) {
            return null
        }
        val raw = case.getJSONObject("consent")
        return Consent(choice(raw.getJSONObject("server")), choice(raw.getJSONObject("campaign")))
    }

    @Test
    fun `every verdict`() {
        for (case in cases("cases")) {
            val inputs =
                Inputs(
                    nowMs = case.getLong("now_ms"),
                    export = Export.valueOf(case.getString("export").uppercase()),
                    disclosure = case.getInt("disclosure"),
                    prompt = prompt(case.getJSONObject("prompt")),
                    consent = consent(case),
                )
            assertEquals(case.getString("expected"), AnkiquestDonationPrompt.verdict(inputs).name.lowercase(), case.getString("name"))
        }
    }

    @Test
    fun `every moment`() {
        for (case in cases("moment_cases")) {
            val inputs =
                Inputs(
                    nowMs = case.getLong("now_ms"),
                    export = Export.valueOf(case.getString("export").uppercase()),
                    disclosure = case.getInt("disclosure"),
                    prompt = prompt(case.getJSONObject("prompt")),
                    consent = consent(case),
                )
            val moment = Moment.valueOf(case.getString("moment").uppercase())
            assertEquals(
                case.getString("expected"),
                AnkiquestDonationPrompt.verdict(inputs, moment).name.lowercase(),
                case.getString("name"),
            )
        }
        for (case in cases("moment_answers")) {
            val found =
                AnkiquestDonationPrompt.answer(
                    prompt(case.getJSONObject("prompt")),
                    consent(case),
                    if (case.isNull("moment")) null else Moment.valueOf(case.getString("moment").uppercase()),
                    Answer.valueOf(case.getString("answer").uppercase()),
                    case.getLong("now_ms"),
                )
            assertEquals(prompt(case.getJSONObject("expected")), found, case.getString("name"))
        }
    }

    @Test
    fun `every transition`() {
        for (case in cases("transitions")) {
            val found =
                AnkiquestDonationPrompt.next(
                    Step(prompt(case.getJSONObject("prompt")), consent(case)),
                    Event.valueOf(case.getString("event").uppercase()),
                    case.getLong("now_ms"),
                    case.getInt("disclosure"),
                    Export.valueOf(case.getString("export").uppercase()),
                )
            val expected = case.getJSONObject("expected")
            assertEquals(
                expected.getJSONObject("prompt").toMap(),
                AnkiquestDonationPrompt.encodePrompt(found.prompt).toMap(),
                case.getString("name"),
            )
            assertEquals(consent(expected), found.consent, case.getString("name"))

            // Only the prompt is written to preferences.
            assertEquals(
                found.prompt,
                AnkiquestDonationPrompt.parsePrompt(AnkiquestDonationPrompt.encodePrompt(found.prompt)),
                "${case.getString("name")} stored",
            )
        }
    }

    @Test
    fun `every upload`() {
        for (case in cases("uploads")) {
            assertEquals(
                case.getBoolean("expected"),
                AnkiquestDonationPrompt.uploads(
                    consent(case),
                    Recipient.valueOf(case.getString("recipient").uppercase()),
                    case.getInt("disclosure"),
                    Export.valueOf(case.getString("export").uppercase()),
                ),
                case.getString("name"),
            )
        }
    }

    @Test
    fun `every transfer check needs its own fresh collection status`() {
        signIn("cerro")
        val session = Session(assertNotNull(HomeAccount.current())) { id }
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        runBlocking {
            for (case in cases("server_collection_states")) {
                val record = case.getJSONObject("consent")
                val answer = response().put("consent", record)
                val decision = assertNotNull(session.lookup { _, _ -> answer })
                assertEquals(consent(case), decision.current())
                for (recipient in Recipient.entries) {
                    val choice = record.getJSONObject(recipient.name.lowercase())
                    val accepted = session.permits(recipient) { _, _ -> answer }
                    assertEquals(choice.getString("kind") == "enrolled", accepted, case.getString("name"))
                    assertNull(decision.current())
                    assertFalse(session.permits(recipient) { _, _ -> throw IOException("offline") })
                }
            }
        }
    }

    @Test
    fun `the wording is the shared English`() {
        val wording = fixture.getJSONObject("wording")
        val strings =
            mapOf(
                "title" to R.string.aq_donation_title,
                "yes" to R.string.aq_donation_yes,
                "no" to R.string.aq_donation_no,
                "not_now" to R.string.aq_donation_not_now,
                "setting" to R.string.aq_donation_setting,
                "setting_summary" to R.string.aq_donation_setting_summary,
                "setting_unavailable" to R.string.aq_donation_setting_unavailable,
            )
        // Older clients still show "Don't ask again".
        assertEquals(wording.keys().asSequence().toList() - "dont_ask_again", strings.keys.toList())
        for ((key, string) in strings) {
            assertEquals(wording.getString(key), targetContext.getString(string), key)
        }
    }

    @Test
    fun `a legacy enrollment or malformed response never verifies a collection`() {
        signIn("cerro")
        val account = assertNotNull(HomeAccount.current())
        val valid = JSONObject("""{"kind":"enrolled","disclosure":1}""")
        val malformed =
            listOf(
                JSONObject(valid.toString()).put("epoch", 4),
                JSONObject(valid.toString()).put("disclosure", 0),
                JSONObject(valid.toString()).put("disclosure", true),
                JSONObject(valid.toString()).put("disclosure", "1"),
                JSONObject().put("kind", "unexpected"),
            )
        for (invalid in malformed) {
            val answer = response().put("consent", JSONObject().put("server", valid).put("campaign", invalid))
            assertNull(lookup(account, answer) { id })
        }
        assertNull(AnkiquestDonationPrompt.parseConsent(valid))
        assertNull(lookup(account, response().put("id", other)) { id })
        assertNull(lookup(account, response().put("extra", 1)) { id })
        assertNull(lookup(account, response()) { null })
        assertNull(lookup(account, response()) { other })
        val invalidId = "$id/enrollment"
        assertNull(lookup(account, response().put("id", invalidId)) { invalidId })
    }

    @Test
    fun `a proposal never substitutes for server confirmation and no consent is saved`() {
        signIn("cerro")
        val prefs = AnkiDroidApp.sharedPrefs()
        val key = "ankiquestDonationConsents"
        val local = """{"kind":"enrolled","disclosure":1}"""
        prefs.edit { putString(key, local) }
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        assertNull(AnkiquestDonationPrompt.inputs().consent)
        val decision = verifiedDecision()
        val before = Step(Prompt.Unasked, decision.current())
        val proposal = AnkiquestDonationPrompt.next(before, Event.YES, 0L, 1, Export.AVAILABLE)
        assertEquals(Consent(enrolled, enrolled), proposal.consent)
        AnkiquestDonationPrompt.record(Answer.YES, Moment.SIGN_UP, decision)
        assertEquals(Consent(), decision.current())
        assertNull(AnkiquestDonationPrompt.inputs().consent)
        assertEquals(local, prefs.getString(key, null))
        assertFalse(AnkiquestSettingsSync.Setting.entries.any { it.pref == key })
    }

    @Test
    fun `a changed session or synced id invalidates the response even if the account name is unchanged`() {
        signIn("cerro")
        val account = assertNotNull(HomeAccount.current())
        var current = id
        val answer = response()
        answer.getJSONObject("consent").put("server", JSONObject("""{"kind":"opted_out"}"""))
        answer.getJSONObject("consent").put("campaign", JSONObject("""{"kind":"enrolled","disclosure":1}"""))
        val decision = assertNotNull(lookup(account, answer) { current })
        assertEquals(Consent(RecipientConsent.OptedOut, enrolled), decision.current())
        current = other
        assertNull(decision.current())
        current = id
        assertNull(decision.current())
        AnkiquestDonationPrompt.record(Answer.NO, Moment.SIGN_UP, decision)
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        val old = verifiedDecision()
        AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_TOKEN, "new-token") }
        assertNull(old.current())
        assertNull(lookup(account, answer) { id })
    }

    @Test
    fun `two devices follow the same enrollment and independent withdrawals even when replies arrive late`() {
        signIn("cerro")
        val account = assertNotNull(HomeAccount.current())
        val first = Session(account) { id }
        val second = Session(account) { id }
        val both = registered()
        val withdrawn = registered().apply { getJSONObject("consent").put("server", optedOut()) }
        runBlocking {
            for (device in listOf(first, second)) {
                val undecided = assertNotNull(device.lookup { _, _ -> response() })
                assertEquals(Consent(), undecided.current())
                val confirmed = assertNotNull(device.lookup { _, _ -> both })
                assertNull(undecided.current())
                assertEquals(Consent(enrolled, enrolled), confirmed.current())
            }

            val campaignOnly = Consent(RecipientConsent.OptedOut, enrolled)
            val a = assertNotNull(first.lookup { _, _ -> withdrawn })
            assertEquals(campaignOnly, a.current())
            val late =
                second.lookup { _, _ ->
                    val b = assertNotNull(second.lookup { _, _ -> withdrawn })
                    assertEquals(campaignOnly, b.current())
                    both
                }
            assertNull(late)

            withdrawn.getJSONObject("consent").put("campaign", optedOut())
            for (device in listOf(first, second)) {
                val neither = assertNotNull(device.lookup { _, _ -> withdrawn })
                assertEquals(Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut), neither.current())
            }
            assertNull(a.current())
        }
    }

    @Test
    fun `a failed refresh or conflicting sync cannot revive a previous enrollment`() {
        signIn("cerro")
        val account = assertNotNull(HomeAccount.current())
        var synced = id
        val session = Session(account) { synced }
        runBlocking {
            val enrolled = assertNotNull(session.lookup { _, _ -> registered() })
            assertNull(session.lookup { _, _ -> throw IOException("offline") })
            assertNull(enrolled.current())
            val partial = registered().apply { getJSONObject("consent").put("server", JSONObject("""{"kind":"undecided"}""")) }
            assertNull(session.lookup { _, _ -> partial })
            val stale =
                session.lookup { _, requested ->
                    assertEquals(id, requested)
                    synced = other
                    registered()
                }
            assertNull(stale)
            val winner = Session(account) { synced }
            val fresh = assertNotNull(winner.lookup { _, requested -> registered().put("id", requested) })
            assertNotNull(fresh.current())
            synced = id
            assertNull(fresh.current())
            assertNull(session.lookup { _, _ -> error("stale session retried") })
        }
    }

    private fun optedOut() = JSONObject("""{"kind":"opted_out"}""")

    private fun registered() =
        response().apply {
            for (recipient in listOf("server", "campaign")) {
                getJSONObject("consent").put(recipient, JSONObject("""{"kind":"enrolled","disclosure":1}"""))
            }
        }

    @Test
    fun `the prompt asks, with Yes, No and Not now`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        signIn("cerro")
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()

        // The fixture's title and buttons, each where Android puts that kind of answer, and no box yet.
        val wording = fixture.getJSONObject("wording")
        val dialog = showPrompt(host)
        assertEquals(wording.getString("title"), dialog.text(R.id.ankiquest_donation_heading))
        assertEquals(targetContext.getString(R.string.aq_donation_short), dialog.text(R.id.ankiquest_donation_message))
        assertFalse(dialog.findViewById<View>(R.id.ankiquest_donation_publication)!!.isVisible)
        assertEquals(
            listOf("yes", "no", "not_now").map { wording.getString(it) },
            listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).map {
                dialog.getButton(it).text.toString()
            },
        )

        // Details opens the whole disclosure. Both ways back lead to the question, still unanswered.
        for (back in listOf<(AlertDialog) -> Unit>({ it.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }, { it.cancel() })) {
            dialog.findViewById<View>(R.id.ankiquest_donation_details)!!.performClick()
            val details = ShadowDialog.getLatestDialog() as AlertDialog
            assertNotSame(dialog, details)
            assertEquals(AnkiquestDonation.disclosure(targetContext, null).toString(), details.text(R.id.ankiquest_donation_message))
            val message = assertNotNull(details.findViewById<TextView>(R.id.ankiquest_donation_message))
            assertTrue(message.movementMethod is LinkMovementMethod, "the link opens")
            val links = (message.text as Spanned).getSpans(0, Int.MAX_VALUE, URLSpan::class.java)
            assertEquals(
                setOf("https://ankiquest.test/privacy", targetContext.getString(R.string.link_donation_campaign)),
                links.map { it.url }.toSet(),
            )
            back(details)
            advanceRobolectricLooper()
            assertFalse(details.isShowing)
            assertTrue(dialog.isShowing)
            assertSame(dialog, promptDialog(host)?.dialog)
        }

        // Yes requests both recipients. Until confirmation, nothing is saved.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        publicationDialog(host)!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        assertNull(AnkiquestDonationPrompt.inputs().consent)
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())

        // Not now, or closing the question, leaves the next moment open.
        showPrompt(host).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        advanceRobolectricLooper()
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        showPrompt(host).cancel()
        advanceRobolectricLooper()
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())

        // No leaves only one more question, when RWKV is turned on, and the consent as it is.
        showPrompt(host).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        advanceRobolectricLooper()
        assertIs<Prompt.AskLater>(AnkiquestDonationPrompt.prompt())
        assertNull(AnkiquestDonationPrompt.inputs().consent)

        // Closing that last question never asks again.
        showPrompt(host, Moment.RWKV_ON).cancel()
        advanceRobolectricLooper()
        assertEquals(Prompt.NeverAsk, AnkiquestDonationPrompt.prompt())
        assertNull(AnkiquestDonationPrompt.inputs().consent)
        BackupManagerTestUtilities.reset()
    }

    /** Runs [test] with the publication answers of every donation the player agreed to. */
    private fun withAnswers(test: (DeckPicker, MutableList<Boolean>) -> Unit) {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        signIn("cerro")
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()
        val answers = mutableListOf<Boolean>()
        mockkObject(AnkiquestDonation)
        try {
            every { AnkiquestDonation.accept(any(), any(), Event.YES, any(), any()) } answers { answers += arg<Boolean>(3) }
            test(host, answers)
        } finally {
            unmockkObject(AnkiquestDonation)
            BackupManagerTestUtilities.reset()
        }
    }

    private fun sayYes(host: DeckPicker) {
        showPrompt(host).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
    }

    @Test
    fun `after a yes the box asks about publication, empty every time`() =
        withAnswers { host, answers ->
            for (ticked in listOf(true, false)) {
                answers.clear()
                sayYes(host)
                assertNull(promptDialog(host))
                val step = assertNotNull(publicationDialog(host))
                assertTrue(answers.isEmpty(), "nothing is sent before the box is answered")
                val box = step.findViewById<CheckBox>(R.id.ankiquest_donation_public)!!
                assertTrue(step.findViewById<View>(R.id.ankiquest_donation_publication)!!.isVisible)
                assertFalse(box.isChecked)
                assertEquals(targetContext.getString(R.string.aq_donation_public), box.text.toString())
                assertEquals(targetContext.getString(R.string.aq_donation_public_help), step.text(R.id.ankiquest_donation_public_help))
                assertEquals(targetContext.getString(R.string.aq_donation_public_scope), step.text(R.id.ankiquest_donation_public_scope))
                assertFalse(step.getButton(AlertDialog.BUTTON_NEGATIVE).isVisible)
                assertFalse(step.getButton(AlertDialog.BUTTON_NEUTRAL).isVisible)

                if (ticked) box.performClick()
                step.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                advanceRobolectricLooper()
                assertEquals(listOf(ticked), answers)
                assertNull(publicationDialog(host))
            }
        }

    @Test
    fun `leaving the box in any other way is a yes without publication`() =
        withAnswers { host, answers ->
            sayYes(host)
            val step = assertNotNull(publicationDialog(host))
            step.findViewById<CheckBox>(R.id.ankiquest_donation_public)!!.performClick()
            step.cancel()
            advanceRobolectricLooper()
            assertEquals(listOf(false), answers)

            // As when Android ends the screen.
            sayYes(host)
            val manager = host.supportFragmentManager
            val fragment = manager.fragments.filterIsInstance<AnkiquestDonationPublicationDialog>().single()
            (fragment.dialog as AlertDialog).findViewById<CheckBox>(R.id.ankiquest_donation_public)!!.performClick()
            manager.beginTransaction().remove(fragment).commitNow()
            advanceRobolectricLooper()
            assertEquals(listOf(false, false), answers)
        }

    @Test
    fun `without the campaign's address a yes is the only step`() =
        withAnswers { host, answers ->
            AnkiquestDonation.campaign = null
            val question = showPrompt(host)
            assertEquals(targetContext.getString(R.string.aq_donation_short_server), question.text(R.id.ankiquest_donation_message))
            question.findViewById<View>(R.id.ankiquest_donation_details)!!.performClick()
            val details = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(AnkiquestDonation.disclosure(targetContext, null).toString(), details.text(R.id.ankiquest_donation_message))
            details.cancel()
            question.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            advanceRobolectricLooper()
            assertNull(publicationDialog(host))
            assertEquals(listOf(false), answers)
        }

    @Test
    fun `an answer from the previous account cannot suppress the prompt for the new account`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        signIn("first-player")
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()

        val dialog = showPrompt(host)
        signIn("second-player")
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        advanceRobolectricLooper()

        assertNull(AnkiquestDonationPrompt.inputs().consent)
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        signIn("first-player")
        assertNull(AnkiquestDonationPrompt.inputs().consent)
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `the prompt asks at its moment with a verified collection status`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        AnkiquestGreeting.remember(AnkiquestGreeting.State.SHOWN)
        AnkiquestOptimizeReminder.remember(AnkiquestOptimizeRule.State.Off)
        AnkiquestDonationPrompt.exported = Export.AVAILABLE
        signIn("cerro")

        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "no prompt without verified collection state")
        AnkiquestDonationPromptDialog().showNow(host.supportFragmentManager, "restored")
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "a restored dialog needs a new lookup")

        AnkiquestDonationPrompt.ask(host, Moment.SIGN_UP, verifiedDecision())
        advanceRobolectricLooperUntil { promptDialog(host) != null }
        (promptDialog(host)!!.dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        advanceRobolectricLooper()

        AnkiquestDonationPrompt.ask(host, Moment.SIGN_UP, verifiedDecision())
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "not at sign-up after a no")
        AnkiquestDonationPrompt.ask(host, Moment.RWKV_ON, verifiedDecision())
        advanceRobolectricLooperUntil { promptDialog(host) != null }
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `no prompt until this app can make the export`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        AnkiquestGreeting.remember(AnkiquestGreeting.State.SHOWN)
        AnkiquestOptimizeReminder.remember(AnkiquestOptimizeRule.State.Off)

        // A verified account could ask, but the missing export says no.
        signIn("cerro")
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            ).get()
        advanceRobolectricLooper()
        AnkiquestDonationPrompt.ask(host, Moment.RWKV_ON, verifiedDecision())
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "the export is missing")
        BackupManagerTestUtilities.reset()
    }

    /** Signs [user] in, as the AnkiQuest login does. */
    private fun signIn(user: String) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, "https://ankiquest.test")
            putString(AnkiquestPreferences.PREF_USER, user)
            putString(AnkiquestPreferences.PREF_TOKEN, "$user-token")
        }
        AnkiquestSettingsSync.switchOwner(prefs)
    }

    private fun response() =
        JSONObject()
            .put("id", id)
            .put("consent", JSONObject("""{"server":{"kind":"undecided"},"campaign":{"kind":"undecided"}}"""))

    private fun lookup(
        account: HomeAccount,
        answer: JSONObject,
        currentId: () -> String?,
    ) = runBlocking { Session(account, currentId).lookup { _, _ -> answer } }

    private fun verifiedDecision() = assertNotNull(lookup(assertNotNull(HomeAccount.current()), response()) { id })

    private fun showPrompt(
        host: DeckPicker,
        moment: Moment = Moment.SIGN_UP,
    ): AlertDialog {
        AnkiquestDonationPromptDialog.forDecision(verifiedDecision(), moment).showNow(host.supportFragmentManager, "donation")
        return host.supportFragmentManager.fragments
            .filterIsInstance<AnkiquestDonationPromptDialog>()
            .single()
            .dialog as AlertDialog
    }

    private fun AlertDialog.text(id: Int): String = findViewById<TextView>(id)!!.text.toString()

    private fun publicationDialog(host: DeckPicker) =
        host.supportFragmentManager.fragments
            .filterIsInstance<AnkiquestDonationPublicationDialog>()
            .singleOrNull()
            ?.dialog as AlertDialog?

    private fun promptDialog(host: DeckPicker) =
        host.supportFragmentManager.fragments
            .filterIsInstance<AnkiquestDonationPromptDialog>()
            .singleOrNull()

    private fun JSONObject.toMap(): Map<String, Any?> =
        keys().asSequence().associateWith { key ->
            when (val value = get(key)) {
                JSONObject.NULL -> null
                is JSONArray -> value.toString()
                is JSONObject -> value.toMap()
                is Int -> value.toLong()
                else -> value
            }
        }
}
