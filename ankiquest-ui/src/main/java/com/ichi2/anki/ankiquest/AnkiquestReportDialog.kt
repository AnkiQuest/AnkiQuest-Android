// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.DialogInterface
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Bind both submission and the settings list to the account that opened them. */
class AnkiquestReportDialog(
    private val activity: AppCompatActivity,
    private val account: HomeAccount,
    private val source: AnkiquestReports.Source? = null,
) {
    private var dialog: DialogInterface? = null
    private var task: Job? = null

    /** A settings screen can outlive the account, even while a request is in flight. */
    fun close() {
        task?.cancel()
        dialog?.dismiss()
    }

    private fun current(): Boolean =
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            AnkiquestReports.available(account) &&
            HomeAccount.current()?.scope == account.scope

    fun show() {
        if (!current()) {
            return
        }
        if (source == null) {
            request(R.string.aq_reports_history, { AnkiquestReports.history(account) }, ::history)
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
            .setItems(labels.toTypedArray()) { _, index -> confirm(source, Reason.entries[index], labels[index]) }
            .setNegativeButton(android.R.string.cancel, null)
            .present()
    }

    private fun confirm(
        selected: AnkiquestReports.Source,
        reason: Reason,
        label: String,
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(label)
            .setMessage(R.string.aq_reports_notice)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.aq_reports_send) { _, _ ->
                request(R.string.aq_reports_send, { AnkiquestReports.send(account, selected, reason) }, ::sent)
            }.present()
    }

    private fun sent(receipt: String) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.aq_reports_sent)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(R.string.aq_reports_withdraw) { _, _ -> withdraw(receipt) }
            .present()
    }

    private fun history(rows: List<AnkiquestReports.Report>) {
        val list = MaterialAlertDialogBuilder(activity).setTitle(R.string.aq_reports_history)
        if (rows.isEmpty()) {
            list
                .setMessage(R.string.aq_reports_empty)
                .setPositiveButton(android.R.string.ok, null)
                .present()
            return
        }

        // Capture the exact row. A refresh on another device cannot change the selection.
        val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val dates = rows.map { format.format(Date(it.submitted)) }
        list
            .setNegativeButton(android.R.string.cancel, null)
            .setItems(dates.toTypedArray()) { _, index ->
                val selected = rows[index]
                MaterialAlertDialogBuilder(activity)
                    .setTitle(dates[index])
                    .setMessage(R.string.aq_reports_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.aq_reports_withdraw) { _, _ -> withdraw(selected.receipt) }
                    .present()
            }.present()
    }

    private fun withdraw(receipt: String) {
        request(R.string.aq_reports_withdraw, { AnkiquestReports.withdraw(account, receipt) }) {
            MaterialAlertDialogBuilder(activity)
                .setMessage(R.string.aq_reports_withdrawn)
                .setPositiveButton(android.R.string.ok, null)
                .present()
        }
    }

    private fun <T> request(
        @StringRes action: Int,
        work: suspend () -> T,
        done: (T) -> Unit,
    ) {
        if (!current()) {
            return
        }
        val waiting = if (action == R.string.aq_reports_history) R.string.aq_reports_loading else R.string.ankiquest_goal_saving
        task =
            activity.lifecycleScope.launch {
                val progress =
                    MaterialAlertDialogBuilder(activity)
                        .setMessage(waiting)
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
        val shown = show()
        dialog = shown
        val observer =
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    shown.dismiss()
                }
            }
        shown.setOnDismissListener {
            if (dialog === shown) {
                dialog = null
            }
            activity.lifecycle.removeObserver(observer)
        }
        activity.lifecycle.addObserver(observer)
    }
}
