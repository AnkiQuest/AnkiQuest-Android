// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Dialog
import android.content.SharedPreferences
import android.os.Bundle
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Event
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Export
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Inputs
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Prompt
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Recipient
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.RecipientConsent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Step
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Verdict
import com.ichi2.anki.common.time.TimeManager
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

/**
 * Asks the player once, when the app opens, to donate their review data to improve scheduling.
 *
 * The rule is AnkiQuest-Server's `crates/rules` (`donation_verdict`, `donation_next`,
 * `donation_uploads`), which the server and the desktop add-on follow too, called through
 * [AnkiquestSharedRules] and tested against `tests/fixtures/donation_prompt.json`. Of its two
 * states, the prompt is the synced setting `donation_prompt` ([PREF_PROMPT], [AnkiquestSettingsSync]),
 * one for all the player's devices; the consent is this device's own, kept per account in
 * [PREF_CONSENTS] and never synced, since each device uploads its own export. Until the donation
 * export exists ([export]), no player sees the prompt, only the disabled settings switch.
 */
internal object AnkiquestDonationPrompt {
    /** The preference that holds the prompt, the synced setting `donation_prompt`. */
    const val PREF_PROMPT = "ankiquestDonationPrompt"

    /** This device's consents, one per account and never synced: account -> consent. */
    @VisibleForTesting
    internal const val PREF_CONSENTS = "ankiquestDonationConsents"

    private const val TAG = "AnkiquestDonationPrompt"

    // The stored states' fields.
    private const val KIND = "kind"
    private const val UNTIL_MS = "until_ms"
    private const val DISCLOSURE = "disclosure"
    private const val EPOCH = "epoch"
    private const val SERVER = "server"
    private const val CAMPAIGN = "campaign"

    /** The account and authenticated epoch observed when the consent was presented. */
    data class Decision(val owner: String, val epoch: Long?) {
        fun accountEpoch(): Long? = epoch?.takeIf { owner.isNotEmpty() && it >= 0 }
    }

    /** Until the donation status endpoint is integrated there is no verified epoch. */
    fun decision(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()): Decision =
        Decision(AnkiquestSettingsSync.ownerOf(prefs), null)

    // AnkiQuest-Anki#42: the donation export (ExportCampaignPackage) reaches the app through
    // AnkiQuest-Android-Backend. Until a backend release carries it, this app cannot make it.
    @VisibleForTesting
    internal var exported = Export.MISSING

    /** Whether this app can make the donation export. */
    fun export(): Export = exported

    /** Whether to ask the player now, and if not, why not. */
    fun verdict(inputs: Inputs): Verdict = AnkiquestSharedRules.donationVerdict(inputs)

    /** Both states after [event]: it changes only the prompt or only the consent, never both. */
    fun next(
        step: Step,
        event: Event,
        nowMs: Long,
        disclosure: Int,
        epoch: Long?,
        export: Export,
    ): Step = AnkiquestSharedRules.donationNext(step, event, nowMs, disclosure, epoch, export)

    /** Whether this device may upload to the chosen recipient under the authenticated epoch. */
    fun uploads(
        consent: Consent,
        recipient: Recipient,
        disclosure: Int,
        epoch: Long?,
        export: Export,
    ): Boolean = AnkiquestSharedRules.donationUploads(consent, recipient, disclosure, epoch, export)

    /** What the rule reads when the app opens. */
    fun inputs(
        nowMs: Long = TimeManager.time.intTimeMS(),
        decision: Decision = decision(),
    ): Inputs =
        Inputs(
            nowMs = nowMs,
            export = export(),
            disclosure = AnkiquestDonationRule.DISCLOSURE,
            epoch = decision.accountEpoch(),
            prompt = prompt(),
            consent = consent(),
        )

    /**
     * The account's prompt state, the synced setting `donation_prompt`; one that is missing or not
     * exactly a state is unasked.
     */
    fun prompt(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()): Prompt {
        val stored =
            try {
                prefs.getString(PREF_PROMPT, null)
            } catch (_: ClassCastException) {
                null
            }
        val json =
            try {
                stored?.let { JSONObject(it) }
            } catch (_: JSONException) {
                null
            }
        return parsePrompt(json) ?: Prompt.Unasked
    }

    /**
     * [raw] as a prompt state when it is one exactly as [encodePrompt] writes it, with times in
     * epoch ms: the form the server accepts for the synced setting. Null otherwise.
     */
    fun parsePrompt(raw: Any?): Prompt? {
        val json = raw as? JSONObject ?: return null
        val kind = json.opt(KIND) as? String ?: return null
        return when (kind) {
            "unasked" -> Prompt.Unasked.takeIf { json.length() == 1 }
            "never_ask" -> Prompt.NeverAsk.takeIf { json.length() == 1 }
            "ask_later" -> {
                val until = json.opt(UNTIL_MS)
                val ms = (until as? Long) ?: (until as? Int)?.toLong() ?: return null
                Prompt.AskLater(ms).takeIf { json.length() == 2 && ms >= 0 }
            }
            else -> null
        }
    }

    fun encodePrompt(prompt: Prompt): JSONObject =
        when (prompt) {
            Prompt.Unasked -> JSONObject().put(KIND, "unasked")
            Prompt.NeverAsk -> JSONObject().put(KIND, "never_ask")
            is Prompt.AskLater -> JSONObject().put(KIND, "ask_later").put(UNTIL_MS, prompt.untilMs)
        }

    /** This device's consent for the account signed in here; missing or unusable is undecided. */
    fun consent(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()): Consent {
        val stored = consents(prefs).optJSONObject(AnkiquestSettingsSync.ownerOf(prefs))
        return parseConsent(stored) ?: Consent()
    }

    /** Read exactly the recipient-specific form. Old flat consent never authorizes a transfer. */
    fun parseConsent(raw: Any?): Consent? {
        val json = raw as? JSONObject ?: return null
        if (json.keys().asSequence().toSet() != setOf(SERVER, CAMPAIGN)) {
            return null
        }
        val server = parseChoice(json.opt(SERVER)) ?: return null
        val campaign = parseChoice(json.opt(CAMPAIGN)) ?: return null
        return Consent(server, campaign)
    }

    private fun parseChoice(raw: Any?): RecipientConsent? {
        val json = raw as? JSONObject ?: return null
        val kind = json.opt(KIND) as? String ?: return null
        val fields = json.keys().asSequence().toSet() - KIND
        return when (kind) {
            "undecided" -> RecipientConsent.Undecided.takeIf { fields.isEmpty() }
            "opted_out" -> RecipientConsent.OptedOut.takeIf { fields.isEmpty() }
            "enrolled" -> {
                if (fields != setOf(DISCLOSURE, EPOCH)) {
                    return null
                }
                val disclosure = (json.opt(DISCLOSURE) as? Int)?.takeIf { it >= 1 } ?: return null
                val rawEpoch = json.opt(EPOCH)
                val epoch = (rawEpoch as? Long) ?: (rawEpoch as? Int)?.toLong() ?: return null
                RecipientConsent.Enrolled(disclosure, epoch).takeIf { epoch >= 0 }
            }
            else -> null
        }
    }

    fun encodeConsent(consent: Consent): JSONObject =
        JSONObject().put(SERVER, encodeChoice(consent.server)).put(CAMPAIGN, encodeChoice(consent.campaign))

    private fun encodeChoice(choice: RecipientConsent): JSONObject =
        when (choice) {
            RecipientConsent.Undecided -> JSONObject().put(KIND, "undecided")
            RecipientConsent.OptedOut -> JSONObject().put(KIND, "opted_out")
            is RecipientConsent.Enrolled ->
                JSONObject().put(KIND, "enrolled").put(DISCLOSURE, choice.disclosure).put(EPOCH, choice.epoch)
        }

    /** Every account's consent on this device, as each one's JSON. */
    private fun consents(prefs: SharedPreferences): JSONObject =
        try {
            JSONObject(prefs.getString(PREF_CONSENTS, null) ?: "{}")
        } catch (_: JSONException) {
            JSONObject()
        } catch (_: ClassCastException) {
            JSONObject()
        }

    /** Keeps [consent] as this device's consent for the account signed in here, and nobody else's. */
    private fun remember(
        consent: Consent,
        prefs: SharedPreferences,
    ) {
        val consents = consents(prefs)
        consents.put(AnkiquestSettingsSync.ownerOf(prefs), encodeConsent(consent))
        prefs.edit { putString(PREF_CONSENTS, consents.toString()) }
    }

    /**
     * Applies [event] for the account and epoch in the captured [decision]. An answer changes only the prompt
     * or only the consent. Nothing is written when another account signed in meanwhile.
     */
    fun record(
        event: Event,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
        decision: Decision = decision(prefs),
    ) {
        val now = TimeManager.time.intTimeMS()
        val written =
            AnkiquestSettingsSync.editAs(prefs, decision.owner) {
                val before = Step(prompt(prefs), consent(prefs))
                val after = next(before, event, now, AnkiquestDonationRule.DISCLOSURE, decision.accountEpoch(), export())
                // The prompt write is the one the settings sync picks up; the consent never syncs.
                if (after.prompt != before.prompt) {
                    prefs.edit { putString(PREF_PROMPT, encodePrompt(after.prompt).toString()) }
                }
                if (after.consent != before.consent) {
                    remember(after.consent, prefs)
                }
            }
        if (!written) {
            Timber.i("AnkiQuest donation prompt: the account changed, the answer is not saved")
        }
    }

    /** Whether this run of the app already looked for a prompt. */
    private enum class Offer { PENDING, MADE }

    private var offer = Offer.PENDING

    /** Lets a test look for a prompt again, as a new run of the app would. */
    @VisibleForTesting
    internal fun forgetOffer() {
        offer = Offer.PENDING
    }

    /** Asks the player once per run of the app, over the deck list, when the rule says to. */
    fun offer(
        activity: FragmentActivity,
        decision: Decision = decision(),
    ) {
        if (offer == Offer.MADE) {
            return
        }
        offer = Offer.MADE
        val verdict =
            try {
                verdict(inputs(decision = decision))
            } catch (e: LinkageError) {
                // The shared rules' library did not load: no prompt, rather than no deck list.
                Timber.w(e, "AnkiQuest donation prompt could not load the shared rules")
                return
            }
        if (verdict != Verdict.ASK) {
            return
        }
        activity.lifecycleScope.launch {
            activity.lifecycle.withResumed { show(activity, decision) }
        }
    }

    private fun show(
        activity: FragmentActivity,
        decision: Decision,
    ) {
        if (AnkiquestSettingsSync.ownerOf() != decision.owner) {
            return
        }
        val manager = activity.supportFragmentManager
        if (manager.findFragmentByTag(TAG) != null || manager.isStateSaved) {
            return
        }

        // Upstream's dialogs, Aki's greeting, the optimize reminder and AnkiQuest's moments go
        // first; the prompt waits for the next start rather than covering them.
        if (!AnkiquestPostStudyPrompts.ready(activity) || manager.fragments.any { it is DialogFragment && it.dialog?.isShowing == true }) {
            return
        }
        AnkiquestDonationPromptDialog.forDecision(decision).showNow(manager, TAG)
    }
}

/**
 * The donation prompt: the disclosure's body, then Yes, No and Don't ask again, each where Android
 * puts that kind of answer.
 */
internal class AnkiquestDonationPromptDialog : DialogFragment() {
    companion object {
        private const val OWNER = "owner"
        private const val EPOCH = "epoch"

        fun forDecision(decision: AnkiquestDonationPrompt.Decision) =
            AnkiquestDonationPromptDialog().apply {
                arguments =
                    bundleOf(OWNER to decision.owner).apply {
                        decision.epoch?.let { putLong(EPOCH, it) }
                    }
            }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        AlertDialog
            .Builder(requireContext())
            .setTitle(R.string.aq_donation_title)
            .setMessage(R.string.aq_donation_body)
            .setPositiveButton(R.string.aq_donation_yes) { _, _ -> record(Event.YES) }
            .setNegativeButton(R.string.aq_donation_no) { _, _ -> record(Event.NO) }
            .setNeutralButton(R.string.aq_donation_dont_ask_again) { _, _ -> record(Event.DONT_ASK_AGAIN) }
            .create()

    private fun record(event: Event) {
        val args = arguments ?: return
        val owner = args.getString(OWNER) ?: return
        val epoch = if (args.containsKey(EPOCH)) args.getLong(EPOCH, -1L).takeIf { it >= 0 } else null
        AnkiquestDonationPrompt.record(event, decision = AnkiquestDonationPrompt.Decision(owner, epoch))
    }

    override fun onStart() {
        super.onStart()
        // Moments and other AnkiQuest prompts wait until the donation prompt is closed.
        AnkiquestPostStudyPrompts.track(requireDialog())
    }
}
