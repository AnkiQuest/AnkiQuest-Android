// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.updateLayoutParams
import com.ichi2.anki.R

/** Where the legacy reviewer's bar shows the review count. */
internal enum class ReviewCountPlace {
    /** After the learning count, as without waiting reviews. */
    BESIDE_LEARNING,

    /** On a line of its own below the counts: "8 · 3 waiting" doesn't fit beside the answer label with large text. */
    BELOW_COUNTS,
}

/** Moves the legacy bar's review count to [place]. */
internal fun TextView.moveTo(place: ReviewCountPlace) =
    updateLayoutParams<RelativeLayout.LayoutParams> {
        when (place) {
            ReviewCountPlace.BESIDE_LEARNING -> {
                removeRule(RelativeLayout.BELOW)
                addRule(RelativeLayout.END_OF, R.id.learn_number)
            }
            ReviewCountPlace.BELOW_COUNTS -> {
                removeRule(RelativeLayout.END_OF)
                addRule(RelativeLayout.BELOW, R.id.learn_number)
            }
        }
    }
