// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Keeps the token in a test's own preferences, so a test sets an account in one edit. Tests of where
 * the app really keeps it use [AnkiquestDeviceSessions].
 */
object PreferenceSessions : AnkiquestSessions.Store {
    override fun read(setting: (String) -> String?): AnkiquestSession? =
        AnkiquestSession.of(
            setting(AnkiquestPreferences.PREF_URL),
            setting(AnkiquestPreferences.PREF_USER),
            setting(AnkiquestPreferences.PREF_TOKEN),
        )

    override fun write(
        prefs: SharedPreferences,
        session: AnkiquestSession?,
        commitPreferences: () -> Unit,
    ) {
        val key = AnkiquestPreferences.PREF_TOKEN
        val previous = prefs.getString(key, null)

        fun save(token: String?) {
            prefs.edit(commit = true) { putString(key, token) }
            check(prefs.getString(key, null) == token)
        }

        save(session?.token)
        var saved = false
        try {
            commitPreferences()
            saved = true
        } finally {
            if (!saved) {
                save(previous)
            }
        }
    }
}
