// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.study

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import com.ichi2.anki.CollectionManager.TR
import com.ichi2.anki.CollectionManager.withCol
import com.ichi2.anki.CommonString
import com.ichi2.anki.NavigationDrawerActivity
import com.ichi2.anki.R
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.TIME_HOUR
import com.ichi2.anki.common.time.TIME_MINUTE
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.pages.CongratsPage
import com.ichi2.anki.snackbar.showSnackbar
import com.ichi2.utils.negativeButton
import com.ichi2.utils.positiveButton
import com.ichi2.utils.show
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import kotlin.math.round

/** Presents the end of a review session in the activity that owns its result. */
object StudyCompletionUi {
    fun openCongratsPage(activity: FragmentActivity) {
        activity.startActivity(CongratsPage.getIntent(activity))
    }

    /** Direct launches have no result callback in the deck picker. */
    suspend fun completeShortcut(activity: FragmentActivity) {
        if (!activity.intent.getBooleanExtra(NavigationDrawerActivity.EXTRA_STARTED_WITH_SHORTCUT, false)) {
            return
        }

        val state =
            try {
                withCol { currentDeckStudyState() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not read the shortcut completion state")
                return
            }
        if (!activity.isFinishing && !activity.isDestroyed) {
            displayFromShortcut(activity, state)
        }
    }

    fun displayFromShortcut(
        activity: FragmentActivity,
        state: DeckStudyState,
    ) {
        val showPage = displayNewCongratsScreen(activity)
        if (showPage) openCongratsPage(activity)
        // The reviewer is about to finish. A toast survives it, a dialog cannot.
        if (state.waitingForSpacing) {
            val message = activity.getString(R.string.ankiquest_rwkv_spacing_explanation)
            showThemedToast(activity, message, false)
        } else if (!showPage) {
            showThemedToast(activity, finishedMessage(activity, state), false)
        }
    }

    /** Keep the ordinary completion page accessible for custom study and unburying. */
    fun showWaitingReviews(
        activity: FragmentActivity,
        state: DeckStudyState,
    ): Boolean {
        if (!state.waitingForSpacing) return false
        val explanation = activity.getString(R.string.ankiquest_rwkv_spacing_explanation)
        val message =
            if (state.nextLearningIn == null) {
                explanation
            } else {
                explanation + "\n\n" + finishedMessage(activity, state)
            }
        AlertDialog.Builder(activity).show {
            setTitle(activity.getString(R.string.ankiquest_rwkv_spacing_title, state.rwkvWaitingReviewCount))
            setMessage(message)
            positiveButton(android.R.string.ok)
            negativeButton(R.string.ankiquest_rwkv_spacing_options) { openCongratsPage(activity) }
        }
        return true
    }

    fun onReviewsCompleted(
        activity: FragmentActivity,
        state: DeckStudyState,
    ) {
        if (showWaitingReviews(activity, state)) return
        if (displayNewCongratsScreen(activity)) {
            openCongratsPage(activity)
            return
        }
        when (state.availability) {
            StudyAvailability.NoCardsAvailable -> activity.showSnackbar(finishedMessage(activity, state))
            StudyAvailability.CardsAvailable -> activity.showSnackbar(CommonString.studyoptions_no_cards_due)
        }
    }

    private fun displayNewCongratsScreen(context: Context) = context.sharedPrefs().getBoolean("new_congrats_screen", false)

    private fun finishedMessage(
        context: Context,
        state: DeckStudyState,
    ): String {
        val seconds = state.nextLearningIn?.inWholeSeconds ?: return context.getString(CommonString.studyoptions_congrats_finished)
        val (unit, amount) =
            if (seconds < TIME_MINUTE) {
                "seconds" to seconds.toDouble()
            } else if (seconds < TIME_HOUR) {
                "minutes" to seconds / TIME_MINUTE
            } else {
                "hours" to seconds / TIME_HOUR
            }
        val nextLearnDue = TR.schedulingNextLearnDue(unit, round(amount).toInt())
        return context.getString(CommonString.studyoptions_congrats_next_due_in, nextLearnDue)
    }
}
