// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.Activity
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ichi2.anki.AnkiActivity
import com.ichi2.anki.CommonString
import com.ichi2.anki.common.android.AdaptionUtil
import com.ichi2.anki.common.utils.android.showThemedToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.ankiquest.ui.R
import timber.log.Timber

/** Asks the player to accept their server's terms: at sign-up, and once for an account from before. */
internal object AnkiquestTermsPrompt {
    /** The session that answered since the app started. "Not now" asks again after a restart or a refused post. */
    @VisibleForTesting
    var answered: String? = null

    private var open: AlertDialog? = null

    /** Shows the question for the terms at [page]; reading them keeps it open. */
    fun show(
        activity: AnkiActivity,
        page: String,
        decline: () -> Unit = {},
        accept: () -> Unit,
    ) {
        val dialog =
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.aq_terms_title)
                .setMessage(R.string.aq_terms_question)
                .setCancelable(false)
                .setPositiveButton(R.string.aq_friends_accept) { _, _ -> accept() }
                .setNegativeButton(R.string.ankiquest_deck_share_not_now) { _, _ -> decline() }
                .setNeutralButton(R.string.aq_terms_read, null)
                .show()
        // Set after show, so the button doesn't close the question.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (AdaptionUtil.hasWebBrowser(activity)) {
                activity.openUrl(page.toUri())
            } else {
                // Friends and Profile have no snackbar host. Keep the link visible in the question.
                val message = activity.getString(CommonString.no_browser_msg, page)
                dialog.setMessage(activity.getString(R.string.aq_terms_question) + "\n\n" + message)
            }
        }
        val observer =
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
            }
        activity.lifecycle.addObserver(observer)
        dialog.setOnDismissListener {
            activity.lifecycle.removeObserver(observer)
            if (open === dialog) open = null
        }
        open = dialog
    }

    /** The server refused a post until the player accepts: asks on [host], or on the next visit to Friends. */
    fun refused(host: Activity?) {
        answered = null
        if (host is AnkiActivity) {
            offer(host)
        }
    }

    /** Asks a signed-in player who hasn't accepted the current terms yet. Call it from `onResume`. */
    fun offer(activity: AnkiActivity) {
        val account = HomeAccount.current() ?: return
        if (answered == account.scope || !AnkiquestCapabilities.has(account, AnkiquestTerms.FEATURE)) {
            return
        }
        activity.lifecycleScope.launch {
            val version =
                try {
                    AnkiquestTerms.pending(account)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "ankiquest terms could not be checked")
                    return@launch
                }
            // A fast reply can arrive inside onResume, before the lifecycle reaches RESUMED.
            activity.lifecycle.withResumed {
                if (HomeAccount.current()?.scope != account.scope || answered == account.scope || open != null) {
                    return@withResumed
                }
                if (version == null) {
                    answered = account.scope
                    return@withResumed
                }
                show(activity, AnkiquestTerms.page(account.server), decline = { answered = account.scope }) {
                    send(activity, account, version)
                }
            }
        }
    }

    private fun send(
        activity: AnkiActivity,
        account: HomeAccount,
        version: Int,
    ) {
        activity.lifecycleScope.launch {
            if (HomeAccount.current()?.scope != account.scope) {
                return@launch
            }
            answered = account.scope
            try {
                AnkiquestTerms.accept(account, version)
            } catch (e: CancellationException) {
                if (answered == account.scope) {
                    answered = null
                }
                throw e
            } catch (e: Exception) {
                Timber.w(e, "ankiquest terms could not be accepted")
                // Asked again when the screen opens next.
                if (answered == account.scope) {
                    answered = null
                }
                if (HomeAccount.current()?.scope != account.scope) {
                    return@launch
                }
                showThemedToast(activity, activity.getString(R.string.aq_friends_change_failed), shortLength = false)
            }
        }
    }
}
