// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ichi2.anki.ankiquest.AnkiquestReports.Reason
import com.ichi2.anki.ankiquest.ui.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Each step binds to the account that opened the item. The receipt lives only in the success dialog. */
class AnkiquestReportDialog(
    private val activity: AppCompatActivity,
    private val account: HomeAccount,
    private val source: AnkiquestReports.Source,
) {
    private fun current(): Boolean =
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            AnkiquestReports.available(account) &&
            HomeAccount.current()?.scope == account.scope

    fun show() {
        if (!current()) {
            return
        }
        val labels =
            Reason.entries.map {
                activity.getString(
                    when (it) {
                        Reason.SPAM -> R.string.aq_reports_spam
                        Reason.HARASSMENT -> R.string.aq_reports_harassment
                        Reason.OTHER -> R.string.aq_reports_other
                    },
                )
            }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.aq_reports_title)
            .setItems(labels.toTypedArray()) { _, index -> confirm(Reason.entries[index], labels[index]) }
            .setNegativeButton(android.R.string.cancel, null)
            .present()
    }

    private fun confirm(
        reason: Reason,
        label: String,
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(label)
            .setMessage(R.string.aq_reports_notice)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.aq_reports_send) { _, _ ->
                request(R.string.aq_reports_send, { AnkiquestReports.send(account, source, reason) }, ::sent)
            }.present()
    }

    private fun sent(receipt: String) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.aq_reports_sent)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(R.string.aq_reports_withdraw) { _, _ ->
                request(R.string.aq_reports_withdraw, { AnkiquestReports.withdraw(account, receipt) }) {
                    MaterialAlertDialogBuilder(activity)
                        .setMessage(R.string.aq_reports_withdrawn)
                        .setPositiveButton(android.R.string.ok, null)
                        .present()
                }
            }.present()
    }

    private fun <T> request(
        @StringRes action: Int,
        work: suspend () -> T,
        done: (T) -> Unit,
    ) {
        if (!current()) {
            return
        }
        activity.lifecycleScope.launch {
            val progress =
                MaterialAlertDialogBuilder(activity)
                    .setMessage(R.string.aq_reports_saving)
                    .setCancelable(false)
                    .show()
            val result =
                try {
                    work()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Neither server text nor the receipt belongs in diagnostics.
                    MaterialAlertDialogBuilder(activity)
                        .setMessage(R.string.aq_reports_error)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(action) { _, _ -> request(action, work, done) }
                        .present()
                    return@launch
                } finally {
                    progress.dismiss()
                }
            if (current()) {
                done(result)
            }
        }
    }

    private fun MaterialAlertDialogBuilder.present() {
        if (!current()) {
            return
        }
        val dialog = show()
        val observer =
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    dialog.dismiss()
                }
            }
        dialog.setOnDismissListener { activity.lifecycle.removeObserver(observer) }
        activity.lifecycle.addObserver(observer)
    }
}
