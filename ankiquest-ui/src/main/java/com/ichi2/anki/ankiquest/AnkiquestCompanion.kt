// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.widget.ImageView
import androidx.core.content.edit
import androidx.core.view.isVisible
import com.ichi2.anki.ankiquest.AnkiquestUnlocks.Offer
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.android.appContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * The chosen companion and its pictures. Every companion is a pack in [AnkiquestPacks.library]:
 * downloaded or imported. The server owns the choice of an official companion; offline UI
 * uses its last answer. An imported companion is chosen on this phone only, since the server knows
 * only official ones.
 */
object AnkiquestCompanion {
    private const val KEY_PREFIX = "ankiquestCompanion:"

    /** An imported companion chosen on this phone, per account; it wins while its pack is installed. */
    private const val KEY_IMPORTED = "ankiquestCompanionImported:"

    /** The cache name of silhouettes ([AnkiquestArt.filtered]). */
    private const val SILHOUETTE = "silhouette"

    /** A companion by the id the server stores and its pack has; [NONE] shows no companion. */
    @JvmInline
    value class Choice(
        val id: String,
    ) {
        companion object {
            /** The server's default and a free choice. */
            val AKI = Choice("aki")
            val NONE = Choice("none")

            /** Bluma's id before AnkiQuest-Art renamed her; a choice cached under it is hers. */
            private const val OLD_BLUMA = "cow"

            /** [id] as a choice; Aki when it is missing or not a companion id. */
            fun of(id: String?): Choice {
                val known = if (id == OLD_BLUMA) "bluma" else id
                return known?.takeIf { AnkiquestPacks.validId(it) }?.let(::Choice) ?: AKI
            }
        }
    }

    /** The official companions this app can draw, as the companion-art header names them. */
    val drawn: List<String>
        get() =
            AnkiquestPacks
                .libraryOrNull()
                ?.let(::official)
                .orEmpty()
                .map { it.info.id }

    private fun library(context: Context) = AnkiquestPacks.library(context)

    private fun official(library: AnkiquestPackLibrary) = library.companions().filter { it.origin != PackOrigin.IMPORTED }

    /** The poses a preview card shows: face, fire and sad. */
    private val previewPoses = listOf(AnkiquestPose.FACE, AnkiquestPose.STREAK, AnkiquestPose.SAD)

    /** [choice]'s preview poses, without two its pack shows with the same picture. */
    fun preview(
        context: Context,
        choice: Choice,
    ): List<AnkiquestPose> = library(context).distinctPoses(choice.id, previewPoses)

    /** [choice]'s name: its pack's, or "No companion". */
    fun name(
        context: Context,
        choice: Choice,
    ): String {
        if (choice == Choice.NONE) {
            return context.getString(R.string.ankiquest_companion_none)
        }
        return library(context).companion(choice.id)?.info?.name ?: choice.id
    }

    /** [ColorMatrix] is 4 rows of 5: red, green, blue, alpha and a constant. */
    private const val MATRIX_COLUMNS = 5
    private const val MATRIX_SIZE = 4 * MATRIX_COLUMNS
    private const val ALPHA_INDEX = 3 * MATRIX_COLUMNS + 3

    /** The silhouette's grey (0-255) and its opacity as a share of the art's. */
    private const val SILHOUETTE_GREY = 128f
    private const val SILHOUETTE_ALPHA = 110f / 255f

    /**
     * A locked companion's art as a grey shadow of its shape, as the desktop draws it: grey at
     * [SILHOUETTE_ALPHA] of the art's own opacity.
     */
    private val silhouetteFilter: ColorFilter by lazy {
        val matrix = FloatArray(MATRIX_SIZE)
        for (row in 0 until 3) {
            matrix[row * MATRIX_COLUMNS + MATRIX_COLUMNS - 1] = SILHOUETTE_GREY
        }
        matrix[ALPHA_INDEX] = SILHOUETTE_ALPHA
        ColorMatrixColorFilter(ColorMatrix(matrix))
    }

    fun normalize(value: String?) = Choice.of(value).id

    /**
     * The current account's companion in [prefs], Aki without an account: an imported companion
     * chosen on this phone while its pack is installed, else the server's last answer.
     */
    fun choice(prefs: SharedPreferences? = AnkiquestStore.preferencesOrNull()): Choice {
        if (prefs == null) {
            return Choice.AKI
        }
        val account = HomeAccount.current(prefs) ?: return Choice.AKI
        val imported = prefs.getString(KEY_IMPORTED + account.scope, null)?.let { Choice.of(it) }
        if (imported != null && origin(appContext, imported) == PackOrigin.IMPORTED) {
            return imported
        }
        return Choice.of(prefs.getString(KEY_PREFIX + account.scope, null))
    }

    fun selected(prefs: SharedPreferences? = AnkiquestStore.preferencesOrNull()): String = choice(prefs).id

    /** Where [choice]'s pack came from, or null when none is installed. */
    private fun origin(
        context: Context,
        choice: Choice,
    ): PackOrigin? = library(context).companion(choice.id)?.origin

    /** Keeps the server's [value] for [account]; answers false when [account] is no longer signed in. */
    fun remember(
        account: HomeAccount,
        value: String,
    ): Boolean {
        if (HomeAccount.current()?.scope != account.scope) return false
        keep { putString(KEY_PREFIX + account.scope, normalize(value)) }
        return true
    }

    /** Applies [change] to the stored choice, and the launcher icon when the shown companion changed. */
    private fun keep(change: SharedPreferences.Editor.() -> Unit) {
        val previous = selected()
        AnkiquestStore.preferences().edit { change() }

        // The launcher icon shows the companion's face.
        if (selected() != previous) {
            AnkiquestIcon.onAppStart(appContext)
        }
    }

    fun visible() = choice() != Choice.NONE

    /**
     * The companions the picker shows to [account] whose companion is [current], in the library's
     * order and then none, with how each is offered; hidden ones are left out.
     */
    fun offers(
        context: Context,
        account: HomeAccount?,
        current: Choice,
    ): Map<Choice, Offer> {
        val found = account?.let { AnkiquestUnlocks.found(it) }
        val packs = library(context).companions().associate { Choice(it.info.id) to it.origin }
        return (packs + (Choice.NONE to null))
            .mapValues { (choice, origin) -> AnkiquestUnlocks.offer(choice, origin, found, current) }
            .filterValues { it != Offer.Hidden }
    }

    /**
     * Saves [choice] for [account]: an imported companion on this phone, any other on the server.
     * Answers the saved choice.
     *
     * @throws HomeAccountChanged when [account] is no longer signed in before the request is sent or once it is answered
     */
    suspend fun choose(
        account: HomeAccount,
        choice: Choice,
    ): Choice {
        if (origin(appContext, choice) == PackOrigin.IMPORTED) {
            if (HomeAccount.current()?.scope != account.scope) {
                throw HomeAccountChanged()
            }
            keep { putString(KEY_IMPORTED + account.scope, choice.id) }
            return choice
        }

        // The server keeps official companions; an imported choice on this phone stops showing.
        val saved = AnkiquestCompanions.choose(account, choice.id)
        if (HomeAccount.current()?.scope == account.scope) {
            keep {
                remove(KEY_IMPORTED + account.scope)
                putString(KEY_PREFIX + account.scope, normalize(saved))
            }
        }
        return Choice.of(saved)
    }

    /**
     * Brings [account]'s unlocks and the server's choice to this phone. Answers whether the shown
     * companion changed.
     *
     * @throws HomeAccountChanged when [account] is no longer signed in before the choice is read or once it is answered
     */
    suspend fun refresh(account: HomeAccount): Boolean {
        syncUnlocks(account)
        val answer = AnkiquestCompanions.choice(account)
        val shown = choice()
        remember(account, answer)
        return choice() != shown
    }

    /** [AnkiquestUnlocks.sync], whose failure leaves the unlocks as this phone last read them. */
    private suspend fun syncUnlocks(account: HomeAccount) {
        try {
            AnkiquestUnlocks.sync(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HomeAccountChanged) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "AnkiQuest unlocks could not be read")
        }
    }

    /**
     * [choice]'s picture for [pose], decoded for [size] pixels, from the pack that shows [choice]
     * with its fallbacks. Null for no companion, without an installed pack (a removed
     * import) or when it cannot be decoded. Every surface draws the companion through here,
     * RemoteViews included.
     */
    fun bitmap(
        context: Context,
        pose: AnkiquestPose,
        size: Int,
        choice: Choice = choice(),
    ): Bitmap? {
        if (choice == Choice.NONE) {
            return null
        }
        return AnkiquestArt.packed(context, choice.id, pose.id, size)
    }

    /** [choice]'s picture for [pose] as a silhouette, for a locked companion; null as for [bitmap]. */
    fun silhouette(
        context: Context,
        pose: AnkiquestPose,
        size: Int,
        choice: Choice,
    ): Bitmap? {
        // The pack is read first: if it is replaced in between, its old key is never asked for again.
        val pack = library(context).companion(choice.id) ?: return null
        val plain = bitmap(context, pose, size, choice) ?: return null
        return AnkiquestArt.filtered(plain, "$SILHOUETTE:${pack.key}:${pose.id}", silhouetteFilter)
    }

    /**
     * Shows [choice]'s picture for [pose] in [view], decoded for [size] pixels. [choice] is the
     * chosen companion unless a moment is about another one. The view is hidden for no companion
     * and left empty while no pack shows [choice]; it fills itself in when one arrives.
     */
    fun show(
        view: ImageView,
        pose: AnkiquestPose,
        size: Int,
        choice: Choice = choice(),
    ) {
        AnkiquestPackWait.stop(view)
        view.isVisible = choice != Choice.NONE
        if (!view.isVisible) {
            return
        }

        // Read before the picture, so a pack that arrives in between is not missed.
        val seen = AnkiquestPacks.changes.value
        val bitmap = bitmap(view.context, pose, size, choice)
        if (bitmap == null) {
            view.setImageDrawable(null)
            AnkiquestPackWait.start(view, seen) { show(view, pose, size, choice) }
            return
        }
        view.colorFilter = null
        view.setImageBitmap(bitmap)
    }
}
