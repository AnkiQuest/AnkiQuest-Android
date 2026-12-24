// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.ichi2.anki.CommonString
import com.ichi2.anki.ankiquest.ui.R

/** Friends -> independent sections; an unavailable overview does not block either one. */
class AnkiquestFriendsSections(
    private val activity: AppCompatActivity,
    savedState: Bundle?,
    undo: AnkiquestUndo,
) {
    enum class Destination { FEED, LEADERBOARD }

    /** Friends overview -> group picker -> scoped board; only ready membership can select a group. */
    sealed interface Groups {
        data object Loading : Groups

        data object Unavailable : Groups

        data class Ready(
            val values: List<AnkiquestSocial.Group>,
        ) : Groups
    }

    private val restored = savedState?.takeIf { it.getString(STATE_ACCOUNT) == HomeAccount.current()?.scope }
    private val initial = Destination.entries.firstOrNull { it.name == activity.intent.getStringExtra(EXTRA_SECTION) }
    private var pendingTarget = initial.takeIf { savedState == null }
    val scroll = FriendsScroll(activity.findViewById(R.id.aq_feed_scroll))
    private val feed = FeedSection(activity, scroll, restored, initial, undo)
    private val board =
        LeaderboardSection(
            activity,
            scroll,
            restored,
            initial,
            activity.intent.getStringExtra(EXTRA_BOARD_PERIOD).takeIf { savedState == null },
        )
    private val root =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(feed.root)
            addView(board.root)
        }

    fun attach(
        parent: LinearLayout,
        groups: Groups,
    ) {
        (root.parent as? ViewGroup)?.removeView(root)
        parent.addView(root)
        board.updateGroups(groups)
    }

    fun refresh() {
        feed.refresh()
        board.refresh()
    }

    fun save(out: Bundle) {
        out.putString(STATE_ACCOUNT, HomeAccount.current()?.scope)
        feed.save(out)
        board.save(out)
    }

    fun showTarget() {
        when (pendingTarget) {
            Destination.FEED -> feed.showHeader()
            Destination.LEADERBOARD -> board.showHeader()
            null -> return
        }
        pendingTarget = null
    }

    companion object {
        private const val EXTRA_SECTION = "ankiquest.friends_section"
        private const val STATE_ACCOUNT = "ankiquest.friends_sections_account"

        /** The account a notification was for, as [HomeAccount.notificationAccount]; another account's feed says so. */
        const val EXTRA_FEED_ACCOUNT = "ankiquest.feed_account"

        /** A period's name, as [AnkiquestBoards.Period.query]; the week when missing or unknown. */
        const val EXTRA_BOARD_PERIOD = "ankiquest.board_period"

        /** The account a notification was for, as [HomeAccount.notificationAccount]; another account's board says so. */
        const val EXTRA_BOARD_ACCOUNT = "ankiquest.board_account"

        fun intent(
            context: Context,
            destination: Destination,
        ): Intent = AnkiquestHost.current.intent(context, AnkiquestScreen.Friends()).putExtra(EXTRA_SECTION, destination.name)

        fun feedIntent(
            context: Context,
            account: String? = null,
        ): Intent =
            intent(context, Destination.FEED)
                .apply { account?.let { putExtra(EXTRA_FEED_ACCOUNT, it) } }

        fun boardIntent(
            context: Context,
            period: String = AnkiquestBoards.Period.WEEK.query,
            account: String? = null,
        ): Intent =
            intent(context, Destination.LEADERBOARD)
                .putExtra(EXTRA_BOARD_PERIOD, period)
                .apply { account?.let { putExtra(EXTRA_BOARD_ACCOUNT, it) } }
    }
}

/** Friends' one scroll position: a link's section first, then wherever the reader is. */
class FriendsScroll(
    private val view: NestedScrollView,
) {
    /** The heading a link asked for, until the page has scrolled to it. */
    private var target: View? = null

    val position get() = view.scrollY

    fun show(heading: View) {
        target = heading
        heading.post {
            val bounds = Rect(0, 0, heading.width, heading.height)
            view.offsetDescendantRectToMyCoords(heading, bounds)
            view.scrollTo(0, bounds.top)
            target = null
        }
    }

    /** Goes back to [position] after a render, unless a link's section is still to be shown. */
    fun restore(position: Int) {
        if (target == null) {
            view.post { view.scrollTo(0, position) }
        }
    }
}

/** Expansion and filters survive parent rerenders; only expanded sections load. */
internal abstract class FriendsSection(
    protected val activity: AppCompatActivity,
    protected val scroll: FriendsScroll,
    target: AnkiquestFriendsSections.Destination,
    @StringRes title: Int,
    @StringRes loadingLabel: Int,
    contentId: Int,
    loadingId: Int,
    saved: Bundle?,
    initial: AnkiquestFriendsSections.Destination?,
) : ContextWrapper(activity) {
    protected val views = AnkiquestBoardViews(activity)
    protected val lifecycleScope get() = activity.lifecycleScope
    val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    protected val content =
        LinearLayout(activity).apply {
            id = contentId
            orientation = LinearLayout.VERTICAL
        }
    protected val progress =
        ProgressBar(activity).apply {
            id = loadingId
            contentDescription = getString(loadingLabel)
            isVisible = false
        }
    private val stateKey = "ankiquest.friends_expanded.${target.name}"
    private var expanded = saved?.getBoolean(stateKey) ?: (initial == target)
    private val heading =
        views.button(root, getString(title)) {
            expanded = !expanded
            showExpansion()
            if (expanded) {
                reload()
            }
        }

    init {
        ViewCompat.setAccessibilityHeading(heading, true)
        root.addView(progress)
        root.addView(content)
        showExpansion()
    }

    private fun showExpansion() {
        content.isVisible = expanded
        heading.contentDescription = "${heading.text}, ${getString(if (expanded) CommonString.collapse else CommonString.expand)}"
        if (!expanded) {
            progress.isVisible = false
        }
    }

    fun refresh() {
        if (expanded) {
            reload()
        }
    }

    fun save(out: Bundle) {
        out.putBoolean(stateKey, expanded)
        saveFilters(out)
    }

    fun showHeader() = scroll.show(heading)

    protected abstract fun reload()

    protected abstract fun saveFilters(out: Bundle)
}
