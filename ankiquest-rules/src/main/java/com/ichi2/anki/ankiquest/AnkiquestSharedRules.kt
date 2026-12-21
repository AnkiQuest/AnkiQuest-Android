// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Event
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Fsrs
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Inputs
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Preset
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Quiet
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Scheduler
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Since
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.State
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Verdict
import com.ichi2.anki.ankiquest.AnkiquestOptimizeRule.Wording
import org.ankiquest.rules.DonationConsent
import org.ankiquest.rules.DonationEvent
import org.ankiquest.rules.DonationExport
import org.ankiquest.rules.DonationInputs
import org.ankiquest.rules.DonationPrompt
import org.ankiquest.rules.DonationRecipient
import org.ankiquest.rules.DonationStep
import org.ankiquest.rules.DonationVerdict
import org.ankiquest.rules.GoalCard
import org.ankiquest.rules.GoalCardKind
import org.ankiquest.rules.OptimizeEvent
import org.ankiquest.rules.OptimizeInputs
import org.ankiquest.rules.OptimizeSince
import org.ankiquest.rules.OptimizeState
import org.ankiquest.rules.OptimizeVerdict
import org.ankiquest.rules.OptimizeWording
import org.ankiquest.rules.PresetFlags
import org.ankiquest.rules.PresetScheduler
import org.ankiquest.rules.RecipientConsent
import org.ankiquest.rules.optimizeNext
import org.ankiquest.rules.optimizeVerdict
import org.ankiquest.rules.optimizedAtMs
import org.ankiquest.rules.presetScheduler

/**
 * The rules of AnkiQuest-Server's `crates/rules`, the ones the server and the desktop add-on
 * compute too, through their UniFFI bindings (`org.ankiquest.rules`, from the newest rules
 * release; see docs/ankiquest-server-data.md). The only code that imports the bindings, and the
 * only module that sees them: it turns the app's types ([AnkiquestOptimizeRule],
 * [AnkiquestDonationRule], [AnkiquestGoalCardsRule]) into theirs and back, so the rest of the app never sees them.
 */
object AnkiquestSharedRules {
    /** The scheduler of [preset], as Optimize All Presets sees it. */
    fun scheduler(preset: Preset): Scheduler {
        val flags =
            PresetFlags(
                fsrs = preset.fsrs == Fsrs.ON,
                rwkvReview = preset.rwkvReview,
                rwkvInstantOrder = preset.rwkvInstantOrder,
            )
        return when (presetScheduler(flags)) {
            PresetScheduler.SM2 -> Scheduler.SM2
            PresetScheduler.FSRS -> Scheduler.FSRS
            PresetScheduler.RWKV_CURVE -> Scheduler.RWKV_CURVE
            PresetScheduler.RWKV_INSTANT -> Scheduler.RWKV_INSTANT
        }
    }

    /**
     * When Optimize All Presets last ran, in epoch ms: the end of collection day [lastOptimizedDay]
     * (the day it records), with [dayCutoff] the end of [today] in epoch seconds. Null when never.
     */
    fun optimizedAt(
        today: Int,
        dayCutoff: Long,
        lastOptimizedDay: Int?,
    ): Long? = optimizedAtMs(today, dayCutoff, lastOptimizedDay)

    /** Whether to ask the player to donate their review data now, and if not, why not. */
    fun donationVerdict(inputs: AnkiquestDonationRule.Inputs): AnkiquestDonationRule.Verdict {
        // The bindings' `export` field is the keyword, so the arguments stay positional.
        val input =
            DonationInputs(
                inputs.nowMs,
                shared(inputs.export),
                inputs.disclosure.toUInt(),
                inputs.epoch,
                shared(inputs.prompt),
                shared(inputs.consent),
            )
        // Fully qualified: the member of this name shadows the binding within this object.
        return when (org.ankiquest.rules.donationVerdict(input)) {
            DonationVerdict.NO_EXPORT -> AnkiquestDonationRule.Verdict.NO_EXPORT
            DonationVerdict.NO_EPOCH -> AnkiquestDonationRule.Verdict.NO_EPOCH
            DonationVerdict.NO_DISCLOSURE -> AnkiquestDonationRule.Verdict.NO_DISCLOSURE
            DonationVerdict.ENROLLED -> AnkiquestDonationRule.Verdict.ENROLLED
            DonationVerdict.OPTED_OUT -> AnkiquestDonationRule.Verdict.OPTED_OUT
            DonationVerdict.NEVER_ASK -> AnkiquestDonationRule.Verdict.NEVER_ASK
            DonationVerdict.ASK_LATER -> AnkiquestDonationRule.Verdict.ASK_LATER
            DonationVerdict.ASK -> AnkiquestDonationRule.Verdict.ASK
        }
    }

    /** Both states after [event]: it changes only the prompt or only the consent, never both. */
    fun donationNext(
        step: AnkiquestDonationRule.Step,
        event: AnkiquestDonationRule.Event,
        nowMs: Long,
        disclosure: Int,
        epoch: Long?,
        export: AnkiquestDonationRule.Export,
    ): AnkiquestDonationRule.Step {
        val before = DonationStep(prompt = shared(step.prompt), consent = shared(step.consent))
        // Fully qualified: the member of this name shadows the binding within this object.
        val after = org.ankiquest.rules.donationNext(before, shared(event), nowMs, disclosure.toUInt(), epoch, shared(export))
        return AnkiquestDonationRule.Step(prompt = prompt(after.prompt), consent = consent(after.consent))
    }

    /** Gate each recipient by the authenticated epoch, export availability and shown disclosure. */
    fun donationUploads(
        consent: AnkiquestDonationRule.Consent,
        recipient: AnkiquestDonationRule.Recipient,
        disclosure: Int,
        epoch: Long?,
        export: AnkiquestDonationRule.Export,
    ): Boolean = org.ankiquest.rules.donationUploads(shared(consent), shared(recipient), disclosure.toUInt(), epoch, shared(export))

    /** Whether to remind the player now, and if not, why not. */
    fun verdict(
        inputs: Inputs,
        state: State,
    ): Verdict {
        val shared =
            OptimizeInputs(
                nowMs = inputs.nowMs,
                lastOptimizedMs = inputs.lastOptimizedMs,
                reviewsSince = inputs.reviewsSince.coerceAtLeast(0).toUInt(),
                presets = inputs.presets.map(::preset),
            )
        return when (val verdict = optimizeVerdict(shared, shared(state))) {
            OptimizeVerdict.Off -> Verdict.Silent(Quiet.OFF)
            OptimizeVerdict.NoFsrs -> Verdict.Silent(Quiet.NO_FSRS)
            OptimizeVerdict.Snoozed -> Verdict.Silent(Quiet.SNOOZED)
            OptimizeVerdict.Dismissed -> Verdict.Silent(Quiet.DISMISSED)
            OptimizeVerdict.TooSoon -> Verdict.Silent(Quiet.TOO_SOON)
            OptimizeVerdict.TooFewReviews -> Verdict.Silent(Quiet.TOO_FEW_REVIEWS)
            is OptimizeVerdict.Remind -> Verdict.Remind(since(verdict.since), wording(verdict.wording))
        }
    }

    /** The reminder's state after [event]. */
    fun next(
        state: State,
        event: Event,
        nowMs: Long,
        lastOptimizedMs: Long?,
    ): State {
        val shared =
            when (event) {
                Event.SNOOZE -> OptimizeEvent.SNOOZE
                Event.DISMISS -> OptimizeEvent.DISMISS
                Event.TURN_OFF -> OptimizeEvent.TURN_OFF
                Event.TURN_ON -> OptimizeEvent.TURN_ON
            }
        return state(optimizeNext(shared(state), shared, nowMs, lastOptimizedMs))
    }

    /**
     * Cards to study today, buried siblings left out, and overdue reviews (`goal_cards`). A card
     * is buried when a sibling gathered before it has the burying option for its kind; learning
     * cards never are. Overdue reviews always count in the backlog; reviews after today count
     * nowhere.
     */
    fun goalCards(
        cards: List<AnkiquestGoalCardsRule.Card>,
        today: Int,
    ): AnkiquestGoalCardsRule.Counts {
        val counted =
            org.ankiquest.rules.goalCards(
                cards.map { card ->
                    GoalCard(card.note, goalKind(card.kind), card.day, card.buryReviews, card.buryDayLearning)
                },
                today,
            )
        return AnkiquestGoalCardsRule.Counts(counted.dueToday.toInt(), counted.backlog.toInt())
    }

    private fun goalKind(kind: AnkiquestGoalCardsRule.Kind): GoalCardKind =
        when (kind) {
            AnkiquestGoalCardsRule.Kind.LEARNING -> GoalCardKind.LEARNING
            AnkiquestGoalCardsRule.Kind.DAY_LEARNING -> GoalCardKind.DAY_LEARNING
            AnkiquestGoalCardsRule.Kind.REVIEW -> GoalCardKind.REVIEW
        }

    private fun preset(scheduler: Scheduler): PresetScheduler =
        when (scheduler) {
            Scheduler.SM2 -> PresetScheduler.SM2
            Scheduler.FSRS -> PresetScheduler.FSRS
            Scheduler.RWKV_CURVE -> PresetScheduler.RWKV_CURVE
            Scheduler.RWKV_INSTANT -> PresetScheduler.RWKV_INSTANT
        }

    private fun shared(state: State): OptimizeState =
        when (state) {
            State.On -> OptimizeState.On
            State.Off -> OptimizeState.Off
            is State.Snoozed -> OptimizeState.Snoozed(state.untilMs)
            is State.Dismissed -> OptimizeState.Dismissed(state.optimizedMs)
        }

    private fun state(state: OptimizeState): State =
        when (state) {
            OptimizeState.On -> State.On
            OptimizeState.Off -> State.Off
            is OptimizeState.Snoozed -> State.Snoozed(state.untilMs)
            is OptimizeState.Dismissed -> State.Dismissed(state.optimizedMs)
        }

    private fun since(since: OptimizeSince): Since =
        when (since) {
            OptimizeSince.STALE -> Since.STALE
            OptimizeSince.NEVER -> Since.NEVER
        }

    private fun wording(wording: OptimizeWording): Wording =
        when (wording) {
            OptimizeWording.FSRS -> Wording.FSRS
            OptimizeWording.RWKV -> Wording.RWKV
            OptimizeWording.MIXED -> Wording.MIXED
        }

    private fun shared(export: AnkiquestDonationRule.Export): DonationExport =
        when (export) {
            AnkiquestDonationRule.Export.AVAILABLE -> DonationExport.AVAILABLE
            AnkiquestDonationRule.Export.MISSING -> DonationExport.MISSING
        }

    private fun shared(prompt: AnkiquestDonationRule.Prompt): DonationPrompt =
        when (prompt) {
            AnkiquestDonationRule.Prompt.Unasked -> DonationPrompt.Unasked
            is AnkiquestDonationRule.Prompt.AskLater -> DonationPrompt.AskLater(prompt.untilMs)
            AnkiquestDonationRule.Prompt.NeverAsk -> DonationPrompt.NeverAsk
        }

    private fun prompt(shared: DonationPrompt): AnkiquestDonationRule.Prompt =
        when (shared) {
            DonationPrompt.Unasked -> AnkiquestDonationRule.Prompt.Unasked
            is DonationPrompt.AskLater -> AnkiquestDonationRule.Prompt.AskLater(shared.untilMs)
            DonationPrompt.NeverAsk -> AnkiquestDonationRule.Prompt.NeverAsk
        }

    private fun shared(consent: AnkiquestDonationRule.Consent): DonationConsent =
        DonationConsent(server = shared(consent.server), campaign = shared(consent.campaign))

    private fun consent(shared: DonationConsent): AnkiquestDonationRule.Consent =
        AnkiquestDonationRule.Consent(server = choice(shared.server), campaign = choice(shared.campaign))

    private fun shared(choice: AnkiquestDonationRule.RecipientConsent): RecipientConsent =
        when (choice) {
            AnkiquestDonationRule.RecipientConsent.Undecided -> RecipientConsent.Undecided
            is AnkiquestDonationRule.RecipientConsent.Enrolled -> RecipientConsent.Enrolled(choice.disclosure.toUInt(), choice.epoch)
            AnkiquestDonationRule.RecipientConsent.OptedOut -> RecipientConsent.OptedOut
        }

    private fun choice(shared: RecipientConsent): AnkiquestDonationRule.RecipientConsent =
        when (shared) {
            RecipientConsent.Undecided -> AnkiquestDonationRule.RecipientConsent.Undecided
            is RecipientConsent.Enrolled -> AnkiquestDonationRule.RecipientConsent.Enrolled(shared.disclosure.toInt(), shared.epoch)
            RecipientConsent.OptedOut -> AnkiquestDonationRule.RecipientConsent.OptedOut
        }

    private fun shared(recipient: AnkiquestDonationRule.Recipient): DonationRecipient =
        when (recipient) {
            AnkiquestDonationRule.Recipient.SERVER -> DonationRecipient.SERVER
            AnkiquestDonationRule.Recipient.CAMPAIGN -> DonationRecipient.CAMPAIGN
        }

    private fun shared(event: AnkiquestDonationRule.Event): DonationEvent =
        when (event) {
            AnkiquestDonationRule.Event.YES -> DonationEvent.YES
            AnkiquestDonationRule.Event.NO -> DonationEvent.NO
            AnkiquestDonationRule.Event.DONT_ASK_AGAIN -> DonationEvent.DONT_ASK_AGAIN
            AnkiquestDonationRule.Event.TURN_ON_SERVER -> DonationEvent.TURN_ON_SERVER
            AnkiquestDonationRule.Event.TURN_OFF_SERVER -> DonationEvent.TURN_OFF_SERVER
            AnkiquestDonationRule.Event.TURN_ON_CAMPAIGN -> DonationEvent.TURN_ON_CAMPAIGN
            AnkiquestDonationRule.Event.TURN_OFF_CAMPAIGN -> DonationEvent.TURN_OFF_CAMPAIGN
            AnkiquestDonationRule.Event.WITHDRAW -> DonationEvent.WITHDRAW
        }
}
