// SPDX-License-Identifier: GPL-3.0-or-later
// Ported from kuma3's Anki app (Pedrubik2000/kuma3-anki-app, LeaderboardDialogs.kt at 4f7f552f41).

package com.ichi2.anki.ankiquest.shige

import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.R
import com.ichi2.anki.launchCatchingTask
import com.ichi2.anki.withProgress
import com.ichi2.anki.ankiquest.ui.R as AnkiquestR

/** Deck list menu > Shige's Leaderboard (and a tap on the board below the decks): sign in, or show the board. */
fun showLeaderboard(deckPicker: DeckPicker) = deckPicker.openLeaderboard()

private fun DeckPicker.openLeaderboard() {
    if (!ShigeLeaderboard.isSignedIn) {
        showLeaderboardSignIn()
        return
    }
    launchCatchingTask {
        val board = ShigeLeaderboard.board()
        if (board == null) {
            refreshLeaderboard()
        } else {
            showBoard(board)
        }
    }
}

private fun DeckPicker.refreshLeaderboard() {
    launchCatchingTask {
        val board = withProgress(getString(R.string.aq_shige_loading)) { ShigeLeaderboard.sync() }
        ShigeFooter.refresh()
        showBoard(board)
    }
}

private fun DeckPicker.showLeaderboardSignIn() {
    val padding = (20 * resources.displayMetrics.density).toInt()
    val username = EditText(this).apply { hint = getString(R.string.aq_shige_username_hint) }
    val password =
        EditText(this).apply {
            hint = getString(AnkiquestR.string.ankiquest_password_title)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
    val form =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(username)
            addView(password)
        }
    AlertDialog
        .Builder(this)
        .setTitle(R.string.aq_shige_title)
        .setMessage(R.string.aq_shige_sign_in_message)
        .setView(form)
        .setPositiveButton(AnkiquestR.string.ankiquest_sign_in_submit) { _, _ ->
            launchCatchingTask {
                withProgress(getString(R.string.aq_shige_signing_in)) {
                    ShigeLeaderboard.signIn(username.text.toString().trim(), password.text.toString())
                }
                if (ShigeLeaderboard.groups.size > 1) {
                    chooseLeaderboardGroup()
                } else {
                    refreshLeaderboard()
                }
            }
        }.setNegativeButton(android.R.string.cancel, null)
        .show()
}

private fun DeckPicker.chooseLeaderboardGroup() {
    val groups = ShigeLeaderboard.groups
    if (groups.isEmpty()) {
        refreshLeaderboard()
        return
    }
    AlertDialog
        .Builder(this)
        .setTitle(R.string.aq_shige_group_to_show)
        .setItems(groups.toTypedArray()) { _, which ->
            ShigeLeaderboard.group = groups[which]
            ShigeFooter.refresh()
            openLeaderboard()
        }.show()
}

private fun DeckPicker.showBoard(board: ShigeLeaderboard.Board) {
    val metrics = resources.displayMetrics
    val padding = (8 * metrics.density).toInt()
    AlertDialog
        .Builder(this)
        .setTitle(boardTitle(this, board))
        .setView(
            FrameLayout(this).apply {
                setPadding(padding, padding, padding, 0)
                // dialogs are about four fifths of the screen wide; the list scrolls inside
                addView(boardList(context, board, maxWidth = metrics.widthPixels * 3 / 4, maxHeight = metrics.heightPixels * 3 / 5))
            },
        ).setPositiveButton(AnkiquestR.string.ankiquest_widget_refresh) { _, _ -> refreshLeaderboard() }
        .setNegativeButton(android.R.string.cancel, null)
        .setNeutralButton(R.string.aq_shige_options) { _, _ -> showLeaderboardOptions() }
        .show()
}

/** The account and the add-on's options (Leaderboard > Config on the desktop). */
private fun DeckPicker.showLeaderboardOptions() {
    fun onOff(value: Boolean) = getString(if (value) R.string.aq_shige_on else R.string.aq_shige_off)
    val items =
        arrayOf(
            getString(R.string.aq_shige_change_group),
            getString(R.string.aq_shige_users_home, ShigeLeaderboard.maxUsers),
            getString(R.string.aq_shige_focus, onOff(ShigeLeaderboard.focusOnUser)),
            getString(R.string.aq_shige_medals, onOff(ShigeLeaderboard.showMedals)),
            getString(R.string.aq_shige_upload, onOff(ShigeLeaderboard.uploadAfterReviews)),
            getString(AnkiquestR.string.ankiquest_device_sign_out),
        )
    AlertDialog
        .Builder(this)
        .setTitle(getString(R.string.aq_shige_signed_in_as, ShigeLeaderboard.username))
        .setItems(items) { _, which ->
            when (which) {
                0 -> chooseLeaderboardGroup()
                1 -> askLeaderboardMaxUsers()
                2 -> ShigeLeaderboard.focusOnUser = !ShigeLeaderboard.focusOnUser
                3 -> ShigeLeaderboard.showMedals = !ShigeLeaderboard.showMedals
                4 -> ShigeLeaderboard.uploadAfterReviews = !ShigeLeaderboard.uploadAfterReviews
                else -> ShigeLeaderboard.signOut()
            }
            ShigeFooter.refresh()
            // after a switch, show the options again with its new value
            if (which in 2..4) {
                showLeaderboardOptions()
            }
        }.show()
}

private fun DeckPicker.askLeaderboardMaxUsers() {
    val padding = (20 * resources.displayMetrics.density).toInt()
    val number =
        EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(ShigeLeaderboard.maxUsers.toString())
            selectAll()
        }
    AlertDialog
        .Builder(this)
        .setTitle(R.string.aq_shige_users_home_title)
        .setMessage(getString(R.string.aq_shige_users_home_message, ShigeLeaderboard.MAX_HOME_USERS))
        .setView(
            FrameLayout(this).apply {
                setPadding(padding, 0, padding, 0)
                addView(number)
            },
        ).setPositiveButton(android.R.string.ok) { _, _ ->
            number.text
                .toString()
                .toIntOrNull()
                ?.let { ShigeLeaderboard.maxUsers = it }
            ShigeFooter.refresh()
            showLeaderboardOptions()
        }.setNegativeButton(android.R.string.cancel) { _, _ -> showLeaderboardOptions() }
        .show()
}
