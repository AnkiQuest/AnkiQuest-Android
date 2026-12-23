// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import com.ichi2.anki.CommonString
import com.ichi2.anki.R
import com.ichi2.anki.common.utils.android.showThemedToast
import timber.log.Timber
import java.io.IOException

/** Shows the retraction code of a donation without an account, to copy or save. */
internal class AnkiquestDonationCodeDialog : DialogFragment() {
    private val saveFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> uri?.let(::save) }

    // The arguments hold only the ID. The code is read again from protected storage each time.
    private fun text(): String? =
        arguments
            ?.getString(ARG_ID)
            ?.let(AnkiquestDonationCodes::find)
            ?.let { getString(R.string.aq_donation_code_text, it.id, it.code) }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        AlertDialog
            .Builder(requireContext())
            .setTitle(R.string.aq_donation_code)
            .setMessage(text().orEmpty() + "\n\n" + getString(R.string.aq_donation_code_body))
            .setPositiveButton(R.string.aq_donation_code_done, null)
            .setNeutralButton(R.string.aq_donation_code_copy, null)
            .setNegativeButton(CommonString.save, null)
            .create()

    override fun onStart() {
        super.onStart()
        if (text() == null) {
            dismiss()
            return
        }
        // Set here, so copying and saving leave the dialog open.
        val dialog = requireDialog() as AlertDialog
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { copy() }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { saveFile.launch(FILE_NAME) }
    }

    private fun copy() {
        val clip = ClipData.newPlainText(getString(R.string.aq_donation_code), text() ?: return)
        // Keeps the code out of the clipboard preview.
        clip.description.extras = PersistableBundle().apply { putBoolean(SENSITIVE, true) }
        requireContext().getSystemService<ClipboardManager>()?.setPrimaryClip(clip)
        showThemedToast(requireContext(), R.string.aq_donation_code_copied, true)
    }

    private fun save(uri: Uri) {
        val text = text() ?: return
        val saved =
            try {
                requireContext().contentResolver.openOutputStream(uri)?.use { it.write(text.encodeToByteArray()) } != null
            } catch (e: IOException) {
                Timber.w(e, "ankiquest donation code could not be saved")
                false
            }
        val message = if (saved) R.string.aq_donation_code_saved else R.string.aq_donation_code_not_saved
        showThemedToast(requireContext(), message, true)
    }

    companion object {
        private const val TAG = "AnkiquestDonationCode"
        private const val ARG_ID = "id"
        private const val FILE_NAME = "ankiquest-donation-code.txt"

        /** ClipDescription.EXTRA_IS_SENSITIVE, which has a name only from Android 13 on. */
        private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"

        fun show(
            activity: FragmentActivity,
            id: String,
        ) {
            val manager = activity.supportFragmentManager
            if (manager.isStateSaved || manager.isDestroyed || manager.findFragmentByTag(TAG) != null) {
                return
            }
            AnkiquestDonationCodeDialog().apply { arguments = Bundle().apply { putString(ARG_ID, id) } }.show(manager, TAG)
        }

        /** Shows the code right after [decision] was confirmed, when it has one. */
        fun offer(
            activity: FragmentActivity,
            decision: AnkiquestDonationPrompt.Decision?,
        ) {
            val session = decision?.session ?: return
            if (session.donor is AnkiquestDonor.Code) {
                session.activeId()?.let { show(activity, it) }
            }
        }
    }
}
