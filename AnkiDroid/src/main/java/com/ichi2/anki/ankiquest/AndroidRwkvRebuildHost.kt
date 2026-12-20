// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from kuma3's RwkvRebuildService and RwkvOffline (Pedrubik2000/kuma3-anki-app, GPL-3.0-or-later):
// https://github.com/Pedrubik2000/kuma3-anki-app/blob/8cbba5989f17e2133209ddbbd5fce571c9b9afd9/anki-common/src/main/kotlin/com/ichi2/anki/RwkvRebuildService.kt

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.BackgroundWork.Notice
import com.ichi2.anki.ankiquest.BackgroundWork.Work
import kotlinx.coroutines.flow.StateFlow
import java.text.NumberFormat

/** Holds the app for the watch through [BackgroundWork], and shows how far the replay is. */
internal class AndroidRwkvRebuildHost(
    private val context: Context,
    private val appState: StateFlow<Lifecycle.State> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow,
) : RwkvRebuildHost {
    /** The percentage shown: the notification changes once per percent, far below Android's rate limit. */
    private var shown = -1

    /** After a refusal, retry once when the app becomes visible. The first attempt may use a background exemption. */
    private var visibleAtLastDeniedPoll: Boolean? = null

    private fun start(effect: RwkvRebuildEffect.Start): Boolean {
        val visible = appState.value.isAtLeast(Lifecycle.State.STARTED)
        val previouslyVisible = visibleAtLastDeniedPoll
        if (previouslyVisible != null) {
            visibleAtLastDeniedPoll = visible
            if (previouslyVisible || !visible) return false
        }
        if (!BackgroundWork.start(context, Work.RWKV, notice(effect.done, effect.total))) {
            visibleAtLastDeniedPoll = visible
            return false
        }
        visibleAtLastDeniedPoll = null
        shown = percent(effect.done, effect.total)
        return true
    }

    override fun apply(effect: RwkvRebuildEffect): Boolean {
        when (effect) {
            is RwkvRebuildEffect.Start -> return start(effect)
            is RwkvRebuildEffect.Update -> {
                val percent = percent(effect.done, effect.total)
                if (shown >= 0 && percent != shown && BackgroundWork.update(context, Work.RWKV, notice(effect.done, effect.total))) {
                    shown = percent
                }
            }
            RwkvRebuildEffect.Stop -> {
                shown = -1
                visibleAtLastDeniedPoll = null
                BackgroundWork.stop(context, Work.RWKV)
            }
            RwkvRebuildEffect.None -> Unit
        }
        return true
    }

    /** "Preparing RWKV: 42%", with how many reviews of how many are replayed. */
    private fun notice(
        done: Long,
        total: Long,
    ): Notice {
        val percent = percent(done, total)
        val numbers = NumberFormat.getIntegerInstance()
        return Notice(
            title = context.getString(R.string.ankiquest_rwkv_rebuild_title, percent),
            text = context.getString(R.string.ankiquest_rwkv_rebuild_text, numbers.format(done), numbers.format(total)),
            percent = percent.takeIf { total > 0 },
        )
    }

    private fun percent(
        done: Long,
        total: Long,
    ): Int = if (total > 0) (done * 100 / total).toInt() else 0
}
