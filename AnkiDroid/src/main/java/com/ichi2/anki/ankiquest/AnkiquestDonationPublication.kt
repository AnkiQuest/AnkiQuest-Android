// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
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
     * [message], if any, and the box with its whole explanation, in one scrolling view. Without the
     * campaign's address there is nothing to publish, so there is no box.
     */
    @SuppressLint("InflateParams") // A dialog's content has no parent yet.
    fun question(
        context: Context,
        message: CharSequence?,
        scope: Int,
        ticked: Boolean = false,
    ): View =
        LayoutInflater.from(context).inflate(R.layout.dialog_ankiquest_donation, null).apply {
            findViewById<TextView>(R.id.ankiquest_donation_message).apply {
                text = message
                isVisible = message != null
            }
            findViewById<TextView>(R.id.ankiquest_donation_public_scope).setText(scope)
            for (part in listOf(
                R.id.ankiquest_donation_public_scope,
                R.id.ankiquest_donation_public,
                R.id.ankiquest_donation_public_help,
            )) {
                findViewById<View>(part).isVisible = AnkiquestDonation.campaign != null
            }
            findViewById<CheckBox>(R.id.ankiquest_donation_public).isChecked = ticked
        }

    /** The box of [question] in [dialog]. */
    fun ticked(dialog: AlertDialog?): Boolean = dialog?.findViewById<CheckBox>(R.id.ankiquest_donation_public)?.isChecked == true
}
