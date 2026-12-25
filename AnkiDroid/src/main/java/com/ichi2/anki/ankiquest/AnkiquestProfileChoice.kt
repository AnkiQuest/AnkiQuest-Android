// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import com.ichi2.anki.ankiquest.AnkiquestAccount.Profile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import java.io.IOException

/** Serialize polls and the player's next choice so an old retry cannot finish last. */
internal object AnkiquestProfileChoice {
    private val writes = Mutex()

    private fun key(account: HomeAccount) = scopedKey("ankiquestPendingProfile", account.scope)

    /** Saves the sign-in with its pending choice; a choice still waiting from an ended sign-in stays. */
    fun signIn(signed: AnkiquestAccount.Signed) {
        val account = HomeAccount(signed.url, signed.user, signed.token)
        val previous = HomeAccount.current()
        val prefs = AnkiquestStore.preferences()
        AnkiquestSessions.replace(prefs, AnkiquestSession.of(signed.url, signed.user, signed.token)) {
            if (previous != null) clear(this, previous)
            putString(AnkiquestPreferences.PREF_URL, signed.url)
            putString(AnkiquestPreferences.PREF_USER, signed.user)
            AnkiquestEndedSession.resume(this, prefs, account)
            signed.pendingProfile?.let { putString(key(account), it.name) }
        }
    }

    fun clear(
        editor: SharedPreferences.Editor,
        account: HomeAccount,
    ) {
        editor.remove(key(account))
    }

    fun pending(account: HomeAccount): Profile? {
        val saved = AnkiquestStore.preferences().getString(key(account), null)
        return Profile.entries.firstOrNull { it.name == saved }
    }

    // A later choice on another device may have made the profile private.
    // Only the retry dialog can authorize a public write, for the choice it showed.
    suspend fun retry(
        account: HomeAccount,
        confirmed: Profile? = null,
    ) {
        writes.withLock {
            if (HomeAccount.current()?.scope != account.scope) return
            val choice = pending(account) ?: return
            if (choice != (confirmed ?: Profile.PRIVATE)) return
            try {
                AnkiquestSocial.change(account, AnkiquestSocial.Change.Visibility(choice == Profile.PUBLIC))
            } catch (_: IOException) {
                return
            } catch (_: JSONException) {
                return
            }
            AnkiquestStore.preferences().edit { clear(this, account) }
        }
    }

    suspend fun choose(
        account: HomeAccount,
        change: AnkiquestSocial.Change.Visibility,
    ): AnkiquestSocial.Overview =
        writes.withLock {
            AnkiquestApi.requireCurrent(account)
            // Keep the newer choice in place of the sign-up answer until the server confirms it.
            if (pending(account) != null) {
                val choice = if (change.public) Profile.PUBLIC else Profile.PRIVATE
                AnkiquestStore.preferences().edit { putString(key(account), choice.name) }
            }
            AnkiquestSocial.change(account, change).also {
                AnkiquestStore.preferences().edit { clear(this, account) }
            }
        }
}
