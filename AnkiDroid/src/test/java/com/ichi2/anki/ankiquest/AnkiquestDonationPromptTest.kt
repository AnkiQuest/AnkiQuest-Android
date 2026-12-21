// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Event
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Export
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Inputs
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Prompt
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Recipient
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.RecipientConsent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Step
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.setIntroductionSlidesShown
import com.ichi2.testutils.BackupManagerTestUtilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Checks [AnkiquestDonationPrompt] against `tests/fixtures/donation_prompt.json` from
 * AnkiQuest-Server, which the desktop add-on also follows. The rule's cases run through
 * [AnkiquestSharedRules], so they test the shared rules library itself. The prompt, the synced
 * part of its state, is the setting `donation_prompt` of `tests/fixtures/synced_settings.json`
 * ([AnkiquestSettingsSyncTest]); the consent never leaves this device.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestDonationPromptTest : RobolectricTest() {
    private val dayMs = 86_400_000L
    private val verifiedEpoch = 4L
    private val enrolled = RecipientConsent.Enrolled(AnkiquestDonationRule.DISCLOSURE, verifiedEpoch)

    private val fixture =
        JSONObject(
            checkNotNull(javaClass.classLoader?.getResource("ankiquest/donation_prompt.json")) { "missing donation prompt" }.readText(),
        )

    /** Each test is a new run of the app, which cannot make the export unless the test says so. */
    @Before
    fun newRun() {
        AnkiquestDonationPrompt.forgetOffer()
        AnkiquestDonationPrompt.exported = Export.MISSING
    }

    private fun cases(section: String): List<JSONObject> =
        fixture.getJSONArray(section).objects().also { assertTrue(it.isNotEmpty(), section) }

    private fun prompt(json: JSONObject): Prompt = checkNotNull(AnkiquestDonationPrompt.parsePrompt(json)) { json.toString() }

    private fun consent(json: JSONObject): Consent = checkNotNull(AnkiquestDonationPrompt.parseConsent(json)) { json.toString() }

    private fun epoch(json: JSONObject): Long? = if (json.isNull("epoch")) null else json.getLong("epoch")

    @Test
    fun `every verdict`() {
        for (case in cases("cases")) {
            val inputs =
                Inputs(
                    nowMs = case.getLong("now_ms"),
                    export = Export.valueOf(case.getString("export").uppercase()),
                    disclosure = case.getInt("disclosure"),
                    epoch = epoch(case),
                    prompt = prompt(case.getJSONObject("prompt")),
                    consent = consent(case.getJSONObject("consent")),
                )
            assertEquals(case.getString("expected"), AnkiquestDonationPrompt.verdict(inputs).name.lowercase(), case.getString("name"))
        }
    }

    @Test
    fun `every transition`() {
        for (case in cases("transitions")) {
            val found =
                AnkiquestDonationPrompt.next(
                    Step(prompt(case.getJSONObject("prompt")), consent(case.getJSONObject("consent"))),
                    Event.valueOf(case.getString("event").uppercase()),
                    case.getLong("now_ms"),
                    case.getInt("disclosure"),
                    epoch(case),
                    Export.valueOf(case.getString("export").uppercase()),
                )
            val expected = case.getJSONObject("expected")
            assertEquals(
                expected.getJSONObject("prompt").toMap(),
                AnkiquestDonationPrompt.encodePrompt(found.prompt).toMap(),
                case.getString("name"),
            )
            assertEquals(
                expected.getJSONObject("consent").toMap(),
                AnkiquestDonationPrompt.encodeConsent(found.consent).toMap(),
                case.getString("name"),
            )

            // Both states read back the same as they were written.
            assertEquals(
                found.prompt,
                AnkiquestDonationPrompt.parsePrompt(AnkiquestDonationPrompt.encodePrompt(found.prompt)),
                "${case.getString("name")} stored",
            )
            assertEquals(
                found.consent,
                AnkiquestDonationPrompt.parseConsent(AnkiquestDonationPrompt.encodeConsent(found.consent)),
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
                    consent(case.getJSONObject("consent")),
                    Recipient.valueOf(case.getString("recipient").uppercase()),
                    case.getInt("disclosure"),
                    epoch(case),
                    Export.valueOf(case.getString("export").uppercase()),
                ),
                case.getString("name"),
            )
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
                "dont_ask_again" to R.string.aq_donation_dont_ask_again,
                "setting" to R.string.aq_donation_setting,
                "setting_summary" to R.string.aq_donation_setting_summary,
                "setting_unavailable" to R.string.aq_donation_setting_unavailable,
            )
        assertEquals(wording.keys().asSequence().toList(), strings.keys.toList())
        for ((key, string) in strings) {
            assertEquals(wording.getString(key), targetContext.getString(string), key)
        }
    }

    @Test
    fun `the legacy flat consent and malformed new consents cannot enroll`() {
        assertNull(AnkiquestDonationPrompt.parseConsent(JSONObject("""{"kind":"enrolled","disclosure":1}""")))
        assertNull(
            AnkiquestDonationPrompt.parseConsent(
                JSONObject("""{"server":{"kind":"enrolled","disclosure":1,"epoch":"4"},"campaign":{"kind":"undecided"}}"""),
            ),
        )
        assertNull(
            AnkiquestDonationPrompt.parseConsent(
                JSONObject("""{"server":{"kind":"enrolled","disclosure":1,"epoch":-1},"campaign":{"kind":"undecided"}}"""),
            ),
        )
    }

    @Test
    fun `the consent is this device's own, per account, and never syncs`() {
        AnkiquestSettingsSync.listen(ApplicationProvider.getApplicationContext())
        AnkiquestDonationPrompt.exported = Export.AVAILABLE

        // Without an authenticated account or the verified epoch, Yes cannot enroll.
        AnkiquestDonationPrompt.record(Event.YES)
        assertEquals(Consent(), AnkiquestDonationPrompt.consent())

        signIn("cerro")
        AnkiquestDonationPrompt.record(Event.YES)
        assertEquals(Consent(), AnkiquestDonationPrompt.consent())

        val decision = verifiedDecision()
        AnkiquestDonationPrompt.record(Event.YES, decision = decision)
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent())
        for (setting in AnkiquestSettingsSync.Setting.entries) {
            assertTrue(setting.pref != AnkiquestDonationPrompt.PREF_CONSENTS, setting.name)
        }
        val changed =
            JSONObject(AnkiDroidApp.sharedPrefs().getString(AnkiquestSettingsSync.PREF_CHANGED, null) ?: "{}")
        assertFalse(changed.has(AnkiquestSettingsSync.Setting.DONATION_PROMPT.key), "only the consent changed")

        // Switching one recipient off works without a fresh epoch and keeps the other.
        AnkiquestDonationPrompt.record(Event.TURN_OFF_SERVER)
        assertEquals(Consent(RecipientConsent.OptedOut, enrolled), AnkiquestDonationPrompt.consent())
        AnkiquestDonationPrompt.record(Event.TURN_ON_SERVER, decision = decision)
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent())

        signIn("another-player")
        assertEquals(Consent(), AnkiquestDonationPrompt.consent(), "a new account is not enrolled")
        AnkiquestDonationPrompt.record(Event.TURN_ON_SERVER, decision = decision)
        assertEquals(Consent(), AnkiquestDonationPrompt.consent(), "the previous account's choice cannot enroll this account")
        signIn("cerro")
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent(), "the other account left it alone")

        // Stale epoch values never authorize transfers, even with enrollment recorded.
        assertFalse(
            AnkiquestDonationPrompt.uploads(
                AnkiquestDonationPrompt.consent(),
                Recipient.CAMPAIGN,
                AnkiquestDonationRule.DISCLOSURE,
                verifiedEpoch + 1,
                Export.AVAILABLE,
            ),
        )
    }

    @Test
    fun `the prompt asks, with Yes, No and Don't ask again`() {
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

        // The fixture's title and buttons, each where Android puts that kind of answer.
        val wording = fixture.getJSONObject("wording")
        val dialog = showPrompt(host)
        assertEquals(wording.getString("title"), shadowOf(dialog).title.toString())
        assertEquals(
            targetContext.getString(R.string.aq_donation_body),
            dialog.findViewById<TextView>(android.R.id.message)?.text.toString(),
        )
        assertEquals(
            listOf("yes", "no", "dont_ask_again").map { wording.getString(it) },
            listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).map {
                dialog.getButton(it).text.toString()
            },
        )

        // Yes enrolls this device; the prompt stays, so the player's other devices still ask.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent())
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())

        // No asks again in 30 days, and leaves the consent as it is.
        val pressed = TimeManager.time.intTimeMS()
        showPrompt(host).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        advanceRobolectricLooper()
        val later = AnkiquestDonationPrompt.prompt() as Prompt.AskLater
        val days = fixture.getJSONObject("limits").getInt("ask_again_days").toLong() * dayMs
        assertTrue(later.untilMs in pressed + days..TimeManager.time.intTimeMS() + days, later.toString())
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent())

        // Don't ask again never asks, and leaves the consent as it is.
        showPrompt(host).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        advanceRobolectricLooper()
        assertEquals(Prompt.NeverAsk, AnkiquestDonationPrompt.prompt())
        assertEquals(Consent(enrolled, enrolled), AnkiquestDonationPrompt.consent())
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `an answer from the previous account's open prompt does not enroll the new account`() {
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
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()

        assertEquals(Consent(), AnkiquestDonationPrompt.consent())
        assertEquals(Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        signIn("first-player")
        assertEquals(Consent(), AnkiquestDonationPrompt.consent())
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `the prompt asks once with a verified signed-in account epoch`() {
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
        assertNull(promptDialog(host), "no prompt without verified account epoch")

        val decision = verifiedDecision()
        AnkiquestDonationPrompt.forgetOffer()
        AnkiquestDonationPrompt.offer(host, decision)
        advanceRobolectricLooperUntil { promptDialog(host) != null }
        assertNotNull(promptDialog(host), "the prompt needs a verified epoch")

        // However often the app looks again, one start offers one prompt.
        (promptDialog(host)!!.dialog as AlertDialog).dismiss()
        advanceRobolectricLooper()
        AnkiquestDonationPrompt.offer(host, decision)
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "not twice in one start")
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
        AnkiquestDonationPrompt.forgetOffer()
        AnkiquestDonationPrompt.offer(host, verifiedDecision())
        advanceRobolectricLooper()
        assertNull(promptDialog(host), "the export is missing")
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `the prompt never appears over a review`() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        AnkiquestGreeting.remember(AnkiquestGreeting.State.SHOWN)
        AnkiquestOptimizeReminder.remember(AnkiquestOptimizeRule.State.Off)
        AnkiquestDonationPrompt.exported = Export.AVAILABLE

        // The app opens straight into a study request: no prompt over the review.
        val host =
            startActivityControllerNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_STUDY_DECK, 0L),
            ).get()
        advanceRobolectricLooper()
        assertNull(promptDialog(host))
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

    private fun verifiedDecision() = AnkiquestDonationPrompt.Decision(AnkiquestSettingsSync.ownerOf(), verifiedEpoch)

    private fun showPrompt(host: DeckPicker): AlertDialog {
        AnkiquestDonationPromptDialog.forDecision(verifiedDecision()).showNow(host.supportFragmentManager, "donation")
        return host.supportFragmentManager.fragments
            .filterIsInstance<AnkiquestDonationPromptDialog>()
            .single()
            .dialog as AlertDialog
    }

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
