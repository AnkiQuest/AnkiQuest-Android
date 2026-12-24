// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.view.View
import android.widget.ImageView
import com.ichi2.anki.ankiquest.ui.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** An empty companion picture waiting, while its view is on screen, for the packs to change after [seen]. */
internal class AnkiquestPackWait private constructor(
    private val view: ImageView,
    private val seen: Long,
    private val draw: () -> Unit,
) : View.OnAttachStateChangeListener {
    private val scope: CoroutineScope = MainScope()
    private var job: Job? = null

    override fun onViewAttachedToWindow(v: View) {
        job =
            scope.launch {
                AnkiquestPacks.changes.first { it != seen }

                // Something else may have filled the view meanwhile, such as a moment's photo.
                if (view.drawable == null) {
                    draw()
                } else {
                    stop(view)
                }
            }
    }

    override fun onViewDetachedFromWindow(v: View) {
        job?.cancel()
    }

    companion object {
        /** Runs [draw] once the packs are no longer those of [seen]; replaces [view]'s earlier wait. */
        fun start(
            view: ImageView,
            seen: Long,
            draw: () -> Unit,
        ) {
            stop(view)
            val wait = AnkiquestPackWait(view, seen, draw)
            view.setTag(R.id.ankiquest_pack_wait, wait)
            view.addOnAttachStateChangeListener(wait)
            if (view.isAttachedToWindow) {
                wait.onViewAttachedToWindow(view)
            }
        }

        /** Ends [view]'s wait, if it has one. */
        fun stop(view: ImageView) {
            val wait = view.getTag(R.id.ankiquest_pack_wait) as? AnkiquestPackWait ?: return
            view.removeOnAttachStateChangeListener(wait)
            view.setTag(R.id.ankiquest_pack_wait, null)
            wait.job?.cancel()
        }
    }
}
