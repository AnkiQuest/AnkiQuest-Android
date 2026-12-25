// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.preferences.AnkiquestSettingsFragment
import kotlinx.coroutines.launch

/**
 * Says once, over the deck list, why the player has to sign in again, see [AnkiquestEndedSession].
 * Home and the settings keep saying it until they have.
 */
internal object AnkiquestSignInAgain {
    /** Whether the dialog is still due; shows it once [activity] is in front. */
    fun offer(activity: FragmentActivity): Boolean {
        if (!AnkiquestEndedSession.unasked()) {
            return false
        }
        activity.lifecycleScope.launch {
            activity.lifecycle.withResumed { show(activity) }
        }
        return true
    }

    private fun show(activity: FragmentActivity) {
        // Another dialog goes first; this one waits for the next start.
        if (!AnkiquestEndedSession.unasked() || !AnkiquestPostStudyPrompts.ready(activity)) {
            return
        }
        AnkiquestEndedSession.rememberAsked(AnkiDroidApp.sharedPrefs())
        val dialog =
            AlertDialog
                .Builder(activity)
                .setTitle(R.string.aq_sign_in_again)
                .setMessage(R.string.aq_sign_in_again_body)
                .setPositiveButton(R.string.ankiquest_sign_in_submit) { _, _ ->
                    activity.startActivity(AnkiquestSettingsFragment.signInIntent(activity))
                }.setNegativeButton(R.string.ankiquest_greeting_later, null)
                .show()
        AnkiquestPostStudyPrompts.track(dialog)
    }
}
