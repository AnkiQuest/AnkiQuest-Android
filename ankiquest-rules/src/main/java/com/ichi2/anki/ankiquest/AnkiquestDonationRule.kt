// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

/**
 * What the donation prompt's rule (`donation_verdict`, `donation_next` and `donation_uploads` in
 * AnkiQuest-Server's `crates/rules`) reads and answers, in the app's own types;
 * [AnkiquestSharedRules] computes it.
 *
 * Two states: the prompt, one for all the player's devices (the synced setting
 * `donation_prompt`), and the server's current consent for the signed-in account and
 * synced collection. A missing lookup leaves consent unknown. Times are epoch milliseconds.
 */
object AnkiquestDonationRule {
    /**
     * The version of the disclosure this app shows: what the prompt's body (`aq_donation_body`)
     * says is sent and to whom. A consent given under another version doesn't count: the player
     * is asked again. Bump it with every change to the recipients or the contents.
     */
    const val DISCLOSURE = 1

    /** Whether this app can make the donation export. */
    enum class Export { AVAILABLE, MISSING }

    /** Whether to ask, one for all the player's devices (the synced setting `donation_prompt`). */
    sealed interface Prompt {
        data object Unasked : Prompt

        /** "No" or a withdrawal: asked once more when RWKV is turned on. [untilMs] only matters to older versions. */
        data class AskLater(
            val untilMs: Long,
        ) : Prompt

        /** The player answered that last question, or chose "Don't ask again" in an older version. */
        data object NeverAsk : Prompt
    }

    enum class Recipient { SERVER, CAMPAIGN }

    /** The collection’s choice for one recipient. */
    sealed interface RecipientConsent {
        data object Undecided : RecipientConsent

        /** "Yes" or the settings switch, under the disclosure version shown then. */
        data class Enrolled(
            val disclosure: Int,
        ) : RecipientConsent

        /** The settings switch turned off. */
        data object OptedOut : RecipientConsent
    }

    /** Separate choices for each recipient, bound to the signed-in account and collection ID. */
    data class Consent(
        val server: RecipientConsent = RecipientConsent.Undecided,
        val campaign: RecipientConsent = RecipientConsent.Undecided,
    )

    /** What the player does: an answer to the prompt or a recipient switch. */
    enum class Event { YES, NO, DONT_ASK_AGAIN, TURN_ON, TURN_OFF_SERVER, TURN_OFF_CAMPAIGN }

    /** The only moments the app asks at. */
    enum class Moment { FIRST_START, SIGN_UP, RWKV_ON }

    /** What ends the question, or a later withdrawal. Closing the question counts as [NOT_NOW]. */
    enum class Answer { YES, NOT_NOW, NO, WITHDRAW }

    /** What the app reads before it asks. */
    data class Inputs(
        val nowMs: Long,
        val export: Export,
        /** The disclosure version this app shows, [DISCLOSURE]. */
        val disclosure: Int,
        val prompt: Prompt,
        val consent: Consent?,
    )

    /** A transition is a proposal. It cannot authorize transfers. */
    data class Step(
        val prompt: Prompt,
        val consent: Consent?,
    )

    /** Whether to show the prompt, and if not, why not: the first rule that holds. Only [ASK] shows it. */
    enum class Verdict { NO_EXPORT, UNVERIFIED, NO_DISCLOSURE, ENROLLED, OPTED_OUT, NEVER_ASK, ASK_LATER, ASK }
}
