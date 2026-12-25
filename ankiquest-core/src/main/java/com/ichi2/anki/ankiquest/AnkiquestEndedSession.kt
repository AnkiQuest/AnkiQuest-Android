// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import com.ichi2.anki.ankiquest.AnkiquestServerMove.put
import org.json.JSONException
import org.json.JSONObject

/**
 * A sign-in the app ended itself, because its token had been in Android's backups or because the
 * settings came to this phone without one. Until the player signs in again, their settings stay in
 * place and queued replies wait; then what was kept for the old sign-in goes to the new one.
 */
data class AnkiquestEndedSession(
    /** The [HomeAccount.notificationAccount] that was signed in. */
    val account: String,
    /** Its [HomeAccount.scope], or null when this phone never had the token. */
    val scope: String?,
) {
    companion object {
        private const val PREF_ENDED = "ankiquestEndedSession"

        /** The last ended scope and the one that took over, for work queued under the old one. */
        private const val PREF_RESUMED = "ankiquestResumedSession"

        private const val ACCOUNT = "account"
        private const val SCOPE = "scope"
        private const val ASKED = "asked"
        private const val FROM = "from"
        private const val TO = "to"

        fun remember(
            editor: SharedPreferences.Editor,
            ended: AnkiquestEndedSession,
        ) {
            val json = JSONObject().put(ACCOUNT, ended.account)
            ended.scope?.let { json.put(SCOPE, it) }
            editor.putString(PREF_ENDED, json.toString())
        }

        /** The ended sign-in of the player [prefs] still name, or null when they need not sign in again. */
        fun waiting(prefs: SharedPreferences = AnkiquestStore.preferences()): AnkiquestEndedSession? {
            val ended = stored(prefs) ?: return null
            val current = HomeAccount.current(prefs) ?: return null
            return ended.takeIf { current.token.isEmpty() && current.notificationAccount == it.account }
        }

        /** Whether the player must sign in again and has not been told in a dialog. */
        fun unasked(prefs: SharedPreferences = AnkiquestStore.preferences()): Boolean =
            waiting(prefs) != null && json(prefs, PREF_ENDED)?.optBoolean(ASKED) == false

        fun rememberAsked(prefs: SharedPreferences) {
            val ended = json(prefs, PREF_ENDED) ?: return
            prefs.edit { putString(PREF_ENDED, ended.put(ASKED, true).toString()) }
        }

        private fun stored(prefs: SharedPreferences): AnkiquestEndedSession? =
            json(prefs, PREF_ENDED)?.let { AnkiquestEndedSession(it.optString(ACCOUNT), it.optString(SCOPE).ifEmpty { null }) }

        /** The scope that took over from [scope], or null. */
        fun resumed(
            scope: String,
            prefs: SharedPreferences = AnkiquestStore.preferences(),
        ): String? = json(prefs, PREF_RESUMED)?.takeIf { it.optString(FROM) == scope }?.optString(TO)

        /** For a new sign-in to [account]: moves what [prefs] keep for its ended one, or forgets another player's. */
        fun resume(
            editor: SharedPreferences.Editor,
            prefs: SharedPreferences,
            account: HomeAccount,
        ) {
            val ended = stored(prefs)?.takeIf { it.account == account.notificationAccount }
            editor.remove(PREF_ENDED)
            val from = ended?.scope?.takeIf { it != account.scope } ?: return
            val scopes = mapOf(from to account.scope)
            for ((key, value) in prefs.all) {
                if (!AnkiquestPreferences.owns(key) || key == PREF_ENDED || key in AnkiquestPreferences.IDENTITY) {
                    continue
                }
                val newKey = AnkiquestServerMove.replaceHashes(key, scopes)
                val newValue = AnkiquestServerMove.movedValue(value, scopes)
                if (newKey == key && newValue == value) {
                    continue
                }
                editor.remove(key)
                editor.put(newKey, newValue)
            }
            editor.putString(PREF_RESUMED, JSONObject().put(FROM, from).put(TO, account.scope).toString())
        }

        private fun json(
            prefs: SharedPreferences,
            key: String,
        ): JSONObject? =
            try {
                prefs.text(key)?.let(::JSONObject)
            } catch (_: JSONException) {
                null
            }
    }
}
