// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CollectionManager.withCol
import com.ichi2.anki.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Whether the RWKV campaign may publish what this device sends it. The answer is no unless the
 * player ticked the box here, under the wording this version shows.
 *
 * The tick stays on this device, outside Android's backup, so no other device repeats it. The
 * collection only carries a mark naming the device that ticked. While another device's mark is
 * there, the box cannot be ticked here: one device at most says yes, so taking it back there takes
 * it back for good. A tick without its mark counts as no.
 */
internal object AnkiquestDonationPublication {
    /**
     * The campaign's name for the wording of `aq_donation_public` and `aq_donation_public_help`,
     * which are its texts word for word or translations of them. Other wording needs another name,
     * which the campaign's owner has to agree to first.
     */
    const val TEXT = "dx-consent-v4"

    /** The mark in the collection; it syncs. */
    @VisibleForTesting
    const val MARK_KEY = "ankiquestDonationPublicDevice"

    private const val COLLECTION = "collection"
    private const val WORDING = "text"
    private const val MARK = "mark"

    /** The wording of a device that has not ticked, or no longer. */
    private const val NO_TEXT = ""

    enum class Choice { NO, YES, ELSEWHERE }

    private class Tick(
        val collection: String,
        val text: String,
        val mark: String,
    )

    @VisibleForTesting
    fun file() = File(AnkiDroidApp.instance.noBackupFilesDir, "ankiquest-donation-public.json")

    private fun tick(): Tick? =
        try {
            JSONObject(file().readText()).let { Tick(it.getString(COLLECTION), it.getString(WORDING), it.getString(MARK)) }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }

    /** The part of the check a running transfer can afford for every piece it sends. */
    fun ticked(collection: String): Boolean = tick()?.let { it.collection == collection && it.text == TEXT } == true

    /** The collection's ID and mark. */
    private suspend fun synced(): Pair<String?, String?> =
        withCol { config.get<String>(AnkiquestDonation.COLLECTION_KEY) to config.get<String>(MARK_KEY) }

    /** What the settings show for the donation of [collection]. */
    suspend fun choice(collection: String): Choice {
        val (stored, mark) = synced()
        val own = tick()
        return when {
            // The ID, and the mark with it, goes into the collection only once the server knows the donation.
            stored == null && ticked(collection) -> Choice.YES
            stored != collection || mark?.startsWith("$collection|") != true -> Choice.NO
            mark != own?.mark -> Choice.ELSEWHERE
            ticked(collection) -> Choice.YES
            else -> Choice.NO
        }
    }

    /** Whether the campaign may publish an upload of [collection] that starts now. Every doubt is a no. */
    suspend fun allows(collection: String): Boolean =
        try {
            ticked(collection) && synced() == Pair(collection, tick()?.mark)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "ankiquest could not read the publication answer")
            false
        }

    /** The player ticked the box or left it empty for [collection]. */
    suspend fun answer(
        collection: String,
        publish: Boolean,
    ) {
        if (!publish) {
            clear(collection)
            return
        }
        val mark = tick()?.mark?.takeIf { it.startsWith("$collection|") } ?: "$collection|${UUID.randomUUID()}"
        try {
            write(content(collection, TEXT, mark))
        } catch (e: IOException) {
            Timber.w(e, "ankiquest could not keep the publication answer")
            clear(collection)
            return
        }
        claim(collection)
        if (choice(collection) != Choice.YES) {
            forget(collection)
        }
    }

    /** Puts this device's mark into the collection when it ticked and no other device did. */
    suspend fun claim(collection: String) {
        val own = tick()?.takeIf { ticked(collection) } ?: return
        withCol {
            val free = config.get<String>(MARK_KEY)?.startsWith("$collection|") != true
            if (free && config.get<String>(AnkiquestDonation.COLLECTION_KEY) == collection) {
                config.set(MARK_KEY, own.mark)
            }
        }
    }

    /** No from now on: first here, then for every device that syncs. */
    suspend fun clear(collection: String) {
        forget(collection)
        withContext(NonCancellable) {
            withCol {
                if (config.get<String>(MARK_KEY)?.startsWith("$collection|") == true) {
                    config.remove(MARK_KEY)
                }
            }
        }
    }

    private fun content(
        collection: String,
        text: String,
        mark: String,
    ) = JSONObject(mapOf(COLLECTION to collection, WORDING to text, MARK to mark)).toString()

    @Synchronized
    private fun write(tick: String) = file().writeText(tick)

    /**
     * Unticks. The file keeps this device's mark: a sync can bring it back into the collection, and
     * then it must not pass for another device's.
     */
    @Synchronized
    private fun forget(collection: String) {
        val file = file()
        val own = tick()
        if (!file.exists() || (own != null && own.collection != collection)) {
            return
        }
        try {
            file.writeText(own?.let { content(collection, NO_TEXT, it.mark) }.orEmpty())
        } catch (e: IOException) {
            Timber.w(e, "ankiquest could not untick the publication answer")
            if (!file.delete()) {
                throw e
            }
        }
    }

    /**
     * A donation dialog's [title], [message] and "Details" button, in one scrolling view. The title
     * is part of it because a dialog's own title is cut off at large text sizes.
     */
    @SuppressLint("InflateParams") // A dialog's content has no parent yet.
    fun content(
        context: Context,
        title: Int,
        message: CharSequence? = null,
        onDetails: (() -> Unit)? = null,
    ): View =
        LayoutInflater.from(context).inflate(R.layout.dialog_ankiquest_donation, null).apply {
            findViewById<TextView>(R.id.ankiquest_donation_heading).apply {
                setText(title)
                ViewCompat.setAccessibilityHeading(this, true)
            }
            findViewById<TextView>(R.id.ankiquest_donation_message).apply {
                text = message
                isVisible = message != null
            }
            findViewById<View>(R.id.ankiquest_donation_details).apply {
                isVisible = onDetails != null
                setOnClickListener { onDetails?.invoke() }
            }
        }

    /** The box with its whole explanation, below [scope], which says what it covers. */
    fun box(
        context: Context,
        scope: Int,
        ticked: Boolean = false,
    ): View =
        content(context, R.string.aq_donation_public_setting).apply {
            findViewById<View>(R.id.ankiquest_donation_publication).isVisible = true
            findViewById<TextView>(R.id.ankiquest_donation_public_scope).setText(scope)
            findViewById<CheckBox>(R.id.ankiquest_donation_public).isChecked = ticked
        }

    /** The [box] in [dialog]. */
    fun ticked(dialog: AlertDialog?): Boolean = dialog?.findViewById<CheckBox>(R.id.ankiquest_donation_public)?.isChecked == true
}

/**
 * The second step, after a yes: whether the campaign may publish its copy. Leaving it in any way
 * but its button is a no to that and keeps the yes to the donation.
 */
internal class AnkiquestDonationPublicationDialog : DialogFragment() {
    // Not in saved instance state: when Android ends the screen, the donation is accepted with a no.
    private var accept: ((Boolean) -> Unit)? = null

    companion object {
        private const val TAG = "AnkiquestDonationPublication"

        /** Calls [accept] once, with the box's answer. Without the campaign's address there is nothing to publish. */
        fun ask(
            manager: FragmentManager,
            accept: (Boolean) -> Unit,
        ) {
            if (AnkiquestDonation.campaign == null || manager.isStateSaved) {
                accept(false)
                return
            }
            AnkiquestDonationPublicationDialog().apply { this.accept = accept }.showNow(manager, TAG)
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        AlertDialog
            .Builder(requireContext())
            .setView(AnkiquestDonationPublication.box(requireContext(), R.string.aq_donation_public_scope))
            .setPositiveButton(R.string.aq_donation_done) { _, _ -> answer(AnkiquestDonationPublication.ticked(dialog as? AlertDialog)) }
            .create()
            .also { it.window?.setTitle(getString(R.string.aq_donation_public_setting)) }

    override fun onStart() {
        super.onStart()
        if (accept == null) {
            dismiss()
            return
        }
        AnkiquestPostStudyPrompts.track(requireDialog())
    }

    // Also called when the screen is destroyed.
    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        answer(false)
    }

    private fun answer(publish: Boolean) {
        val waiting = accept ?: return
        accept = null
        waiting(publish)
    }
}
