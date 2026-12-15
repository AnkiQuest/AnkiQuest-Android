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

    /** Save the token and its pending choice together. The key contains only the session hash. */
    fun signIn(signed: AnkiquestAccount.Signed) {
        val account = HomeAccount(signed.url, signed.user, signed.token)
        val previous = HomeAccount.current()
        AnkiquestStore.preferences().edit {
            if (previous != null) clear(this, previous)
            putString(AnkiquestPreferences.PREF_URL, signed.url)
            putString(AnkiquestPreferences.PREF_USER, signed.user)
            putString(AnkiquestPreferences.PREF_TOKEN, signed.token)
            putString(key(account), signed.pendingProfile?.name)
        }
    }

    fun clear(
        editor: SharedPreferences.Editor,
        account: HomeAccount,
    ) {
        editor.remove(key(account))
    }

    /** Keep a pending choice with the same credential when its username changes. */
    fun rename(
        editor: SharedPreferences.Editor,
        account: HomeAccount,
        user: String,
    ) {
        val choice = pending(account) ?: return
        clear(editor, account)
        editor.putString(key(account.copy(user = user)), choice.name)
    }

    fun pending(account: HomeAccount): Profile? {
        val saved = AnkiquestStore.preferences().getString(key(account), null)
        return Profile.entries.firstOrNull { it.name == saved }
    }

    suspend fun retry(account: HomeAccount) {
        writes.withLock {
            if (HomeAccount.current()?.scope != account.scope) return
            val choice = pending(account) ?: return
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
            // Until the server confirms it, this choice is retried in place of the sign-up answer.
            if (pending(account) != null) {
                val choice = if (change.public) Profile.PUBLIC else Profile.PRIVATE
                AnkiquestStore.preferences().edit { putString(key(account), choice.name) }
            }
            AnkiquestSocial.change(account, change).also {
                AnkiquestStore.preferences().edit { clear(this, account) }
            }
        }
}
