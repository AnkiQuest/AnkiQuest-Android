// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.Dialog
import android.content.DialogInterface
import android.content.SharedPreferences
import android.os.Bundle
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.R
import com.ichi2.anki.common.time.TimeManager
import kotlinx.coroutines.launch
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
import org.ankiquest.AnkiquestDonationRule.Verdict
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.UUID

/**
 * The shared prompt setting follows the account. Consent is never read from preferences.
 * The server must confirm the synced collection's state before any device can ask.
 */
internal object AnkiquestDonationPrompt {
    const val PREF_PROMPT = "ankiquestDonationPrompt"
    private const val TAG = "AnkiquestDonationPrompt"
    private const val KIND = "kind"
    private const val UNTIL_MS = "until_ms"
    private const val DISCLOSURE = "disclosure"
    private const val SERVER = "server"
    private const val CAMPAIGN = "campaign"

    /** A response expires when another lookup starts or the session changes. */
    class Decision private constructor(
        val owner: String,
        val session: Session,
        private val consent: Consent,
        private val valid: () -> Boolean,
    ) {
        fun current(): Consent? = consent.takeIf { valid() }

        /** One settings view or dialog. A sync conflict requires a new session, even if the old ID returns. */
        class Session(
            val account: HomeAccount,
            private val currentId: () -> String?,
        ) {
            private var id = currentId()?.takeIf(::validId)
            private var latest = Any()

            /** The collection's ID while this session still belongs to it and to the signed-in account. */
            fun activeId(): String? {
                if (id == null || account.token.isEmpty() || HomeAccount.current()?.scope != account.scope || currentId() != id) {
                    id = null
                }
                return id
            }

            /** Recheck before each transfer step. A displayed decision or proposed change cannot be reused. */
            suspend fun permits(
                recipient: Recipient,
                read: suspend (HomeAccount, String) -> JSONObject = ::get,
            ): Boolean {
                val requested = activeId() ?: return false
                if (AnkiquestDonation.stopped(account, requested, recipient)) {
                    return false
                }
                val consent = lookup(read)?.current() ?: return false
                // The player may have withdrawn while the server answered.
                if (AnkiquestDonation.stopped(account, requested, recipient)) {
                    return false
                }
                return try {
                    uploads(consent, recipient, AnkiquestDonationRule.DISCLOSURE, export())
                } catch (_: LinkageError) {
                    false
                }
            }

            /** Ask the server for the collection's consent. One caller at a time: a later lookup ends this one. */
            suspend fun lookup(read: suspend (HomeAccount, String) -> JSONObject = ::get): Decision? {
                val requested = activeId() ?: return null
                val request = Any()
                latest = request
                val answer =
                    try {
                        read(account, requested)
                    } catch (_: IOException) {
                        return null
                    } catch (_: JSONException) {
                        return null
                    }
                if (latest !== request || activeId() != requested || answer.length() != 2 || answer.opt("id") != requested) {
                    return null
                }
                val consent = parseConsent(answer.opt("consent")) ?: return null
                // Registration covers both recipients. Only an unregistered ID can be undecided.
                if ((consent.server == RecipientConsent.Undecided) != (consent.campaign == RecipientConsent.Undecided)) {
                    return null
                }
                return Decision(account.notificationAccount, this, consent) { latest === request && activeId() == requested }
            }

            /** For an ID the collection doesn't have yet: nobody can have decided about it, and no request names it. */
            fun undecided(): Decision? {
                val requested = activeId() ?: return null
                val request = Any()
                latest = request
                return Decision(account.notificationAccount, this, Consent()) { latest === request && activeId() == requested }
            }

            /** Enroll both recipients under the disclosure shown. The answer is the server's new record. */
            suspend fun enroll(): Decision? =
                lookup { account, id ->
                    AnkiquestApi.call(
                        account,
                        "PUT",
                        path(account, id) + "/enrollment",
                        JSONObject().put(DISCLOSURE, AnkiquestDonationRule.DISCLOSURE),
                        AnkiquestApi.Token.REQUIRED,
                    )
                }

            /** Withdraw from [recipient] only. */
            suspend fun retract(recipient: Recipient): Decision? =
                lookup { account, id ->
                    AnkiquestApi.call(
                        account,
                        "PUT",
                        path(account, id) + "/retraction/" + recipient.name.lowercase(),
                        JSONObject(),
                        AnkiquestApi.Token.REQUIRED,
                    )
                }
        }

        companion object {
            private const val RANDOM_UUID = 4
            private const val IETF_VARIANT = 2

            private fun validId(id: String): Boolean {
                val uuid =
                    try {
                        UUID.fromString(id)
                    } catch (_: IllegalArgumentException) {
                        return false
                    }
                return uuid.toString() == id && uuid.version() == RANDOM_UUID && uuid.variant() == IETF_VARIANT
            }

            fun path(
                account: HomeAccount,
                id: String,
            ): String = "api/donations/${account.encodedUser}/$id"

            private suspend fun get(
                account: HomeAccount,
                id: String,
            ): JSONObject = AnkiquestApi.call(account, "GET", path(account, id), token = AnkiquestApi.Token.REQUIRED)
        }
    }

    /** The backend carries Core's donation export (ExportCampaignPackage). Tests can take it away. */
    @VisibleForTesting
    internal var exported = Export.AVAILABLE

    /** Whether this app can make the donation export. */
    fun export(): Export = exported

    /** Whether to ask the player at [moment], and if not, why not. */
    fun verdict(
        inputs: Inputs,
        moment: Moment? = null,
    ): Verdict = AnkiquestSharedRules.donationVerdict(inputs, moment)

    /** The prompt state after [answer]; [moment] is null for a withdrawal in the settings. */
    fun answer(
        prompt: Prompt,
        consent: Consent?,
        moment: Moment?,
        answer: Answer,
        nowMs: Long,
    ): Prompt = AnkiquestSharedRules.donationAnswer(prompt, consent, moment, answer, nowMs)

    /** Both states after [event]: it changes only the prompt or only the consent, never both. */
    fun next(
        step: Step,
        event: Event,
        nowMs: Long,
        disclosure: Int,
        export: Export,
    ): Step = AnkiquestSharedRules.donationNext(step, event, nowMs, disclosure, export)

    /** Check only fresh server consent, never a proposed change. */
    fun uploads(
        consent: Consent?,
        recipient: Recipient,
        disclosure: Int,
        export: Export,
    ): Boolean = AnkiquestSharedRules.donationUploads(consent, recipient, disclosure, export)

    /** What the rule reads before the app asks. */
    fun inputs(
        nowMs: Long = TimeManager.time.intTimeMS(),
        decision: Decision? = null,
    ): Inputs =
        Inputs(
            nowMs = nowMs,
            export = export(),
            disclosure = AnkiquestDonationRule.DISCLOSURE,
            prompt = prompt(),
            consent = decision?.current(),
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
                if (fields != setOf(DISCLOSURE)) {
                    return null
                }
                val disclosure = (json.opt(DISCLOSURE) as? Int)?.takeIf { it >= 1 } ?: return null
                RecipientConsent.Enrolled(disclosure)
            }
            else -> null
        }
    }

    /** Saves only whether to ask again. [AnkiquestDonation] asks the server for every change of consent. */
    fun record(
        answer: Answer,
        moment: Moment?,
        decision: Decision,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ) {
        AnkiquestSettingsSync.editAs(prefs, decision.owner) {
            val current = decision.current() ?: return@editAs
            val before = prompt(prefs)
            val after = answer(before, current, moment, answer, TimeManager.time.intTimeMS())
            if (after != before) {
                prefs.edit { putString(PREF_PROMPT, encodePrompt(after).toString()) }
            }
        }
    }

    /** Asks the player at [moment] when the rule says to. */
    fun ask(
        activity: FragmentActivity,
        moment: Moment,
        decision: Decision?,
    ) {
        if (decision == null) {
            return
        }
        val verdict =
            try {
                verdict(inputs(decision = decision), moment)
            } catch (e: LinkageError) {
                // The shared rules' library did not load: no prompt, rather than no screen.
                Timber.w(e, "AnkiQuest donation prompt could not load the shared rules")
                return
            }
        if (verdict != Verdict.ASK) {
            return
        }
        activity.lifecycleScope.launch {
            activity.lifecycle.withResumed { show(activity, moment, decision) }
        }
    }

    private fun show(
        activity: FragmentActivity,
        moment: Moment,
        decision: Decision,
    ) {
        if (decision.current() == null) {
            return
        }
        val manager = activity.supportFragmentManager
        if (manager.findFragmentByTag(TAG) != null || manager.isStateSaved) {
            return
        }

        // Upstream's dialogs, Aki's greeting and AnkiQuest's moments go first; the prompt waits
        // for the next moment rather than covering them.
        if (!AnkiquestPostStudyPrompts.ready(activity) || manager.fragments.any { it is DialogFragment && it.dialog?.isShowing == true }) {
            return
        }
        AnkiquestDonationPromptDialog.forDecision(decision, moment).showNow(manager, TAG)
    }
}

/**
 * The donation question: what is sent, to whom and how to stop, then Yes, No and Not now, each
 * where Android puts that kind of answer. "Details" opens the whole disclosure over it. Closing the
 * question counts as Not now. After a yes, [AnkiquestDonationPublicationDialog] is the second step.
 */
internal class AnkiquestDonationPromptDialog : DialogFragment() {
    // Never put credentials or consent in saved instance state. A restored dialog needs a fresh lookup.
    private var decision: AnkiquestDonationPrompt.Decision? = null
    private var moment: Moment? = null
    private var accept: ((Boolean) -> Unit)? = null
    private var details: Dialog? = null

    companion object {
        fun forDecision(
            decision: AnkiquestDonationPrompt.Decision,
            moment: Moment,
        ) = AnkiquestDonationPromptDialog().apply {
            this.decision = decision
            this.moment = moment
        }

        /** The player turned a switch on: there is no moment to come back to. [accept] gets the publication answer after a yes. */
        fun forSettings(
            decision: AnkiquestDonationPrompt.Decision,
            accept: (Boolean) -> Unit,
        ) = AnkiquestDonationPromptDialog().apply {
            this.decision = decision
            this.accept = accept
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val summary = AnkiquestDonation.summary(context)
        val question =
            AlertDialog
                .Builder(context)
                .setView(AnkiquestDonationPublication.content(context, R.string.aq_donation_title, summary, ::showDetails))
                .setPositiveButton(R.string.aq_donation_yes) { _, _ -> agree() }
                .setNegativeButton(R.string.aq_donation_no) { _, _ -> record(Answer.NO) }
        if (moment != null) {
            question.setNeutralButton(R.string.aq_donation_not_now) { _, _ -> record(Answer.NOT_NOW) }
        }
        return question.create().also { it.window?.setTitle(getString(R.string.aq_donation_title)) }
    }

    /** Its button and Android's back return to the question, which stays open below. */
    private fun showDetails() {
        if (details?.isShowing == true) {
            return
        }
        val context = requireContext()
        val disclosure = AnkiquestDonation.disclosure(context)
        val dialog =
            AlertDialog
                .Builder(context)
                .setView(AnkiquestDonationPublication.content(context, R.string.aq_donation_details, disclosure))
                .setPositiveButton(R.string.aq_donation_back, null)
                .create()
        dialog.window?.setTitle(getString(R.string.aq_donation_details))
        dialog.show()
        AnkiquestDonation.followLinks(dialog)
        details = dialog
    }

    private fun agree() {
        val agreed = decision ?: return
        record(Answer.YES)
        val context = requireContext().applicationContext
        val answered: (Boolean) -> Unit = accept ?: { publish -> AnkiquestDonation.accept(context, agreed, Event.YES, publish) }
        AnkiquestDonationPublicationDialog.ask(parentFragmentManager, answered)
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        record(Answer.NOT_NOW)
    }

    private fun record(answer: Answer) {
        val asked = moment ?: return
        decision?.let { AnkiquestDonationPrompt.record(answer, asked, it) }
    }

    override fun onStart() {
        super.onStart()
        if (decision?.current() == null) {
            dismiss()
            return
        }
        AnkiquestPostStudyPrompts.track(requireDialog())
    }

    override fun onDestroyView() {
        details?.dismiss()
        details = null
        super.onDestroyView()
    }
}
