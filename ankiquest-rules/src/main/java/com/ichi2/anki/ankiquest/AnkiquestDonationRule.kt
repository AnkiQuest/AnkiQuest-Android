// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

/**
 * What the donation prompt's rule (`donation_verdict`, `donation_next` and `donation_uploads` in
 * AnkiQuest-Server's `crates/rules`) reads and answers, in the app's own types;
 * [AnkiquestSharedRules] computes it.
 *
 * Two states: the prompt, one for all the player's devices (the synced setting
 * `donation_prompt`), and the consent, one per device and account and never synced, since each
 * device uploads its own export. Times are epoch milliseconds.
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

        /** "No": not asked while now is before [untilMs]. */
        data class AskLater(
            val untilMs: Long,
        ) : Prompt

        /** "Don't ask again". */
        data object NeverAsk : Prompt
    }

    enum class Recipient { SERVER, CAMPAIGN }

    /** This device's choice for one recipient. Never synced. */
    sealed interface RecipientConsent {
        data object Undecided : RecipientConsent

        /** "Yes" or the settings switch, under the disclosure version shown then. */
        data class Enrolled(
            val disclosure: Int,
            val epoch: Long,
        ) : RecipientConsent

        /** The settings switch turned off. */
        data object OptedOut : RecipientConsent
    }

    /** Separate choices for each recipient, scoped to the signed-in account on this device. */
    data class Consent(
        val server: RecipientConsent = RecipientConsent.Undecided,
        val campaign: RecipientConsent = RecipientConsent.Undecided,
    )

    /** What the player does: an answer to the prompt or a recipient switch. */
    enum class Event { YES, NO, DONT_ASK_AGAIN, TURN_ON_SERVER, TURN_OFF_SERVER, TURN_ON_CAMPAIGN, TURN_OFF_CAMPAIGN, WITHDRAW }

    /** What the app reads when it opens. */
    data class Inputs(
        val nowMs: Long,
        val export: Export,
        /** The disclosure version this app shows, [DISCLOSURE]. */
        val disclosure: Int,
        /** Authenticated account epoch, absent until verified. */
        val epoch: Long?,
        val prompt: Prompt,
        val consent: Consent,
    )

    /** Both states, before and after an event. */
    data class Step(
        val prompt: Prompt,
        val consent: Consent,
    )

    /** Whether to show the prompt, and if not, why not: the first rule that holds. Only [ASK] shows it. */
    enum class Verdict { NO_EXPORT, NO_EPOCH, NO_DISCLOSURE, ENROLLED, OPTED_OUT, NEVER_ASK, ASK_LATER, ASK }
}
