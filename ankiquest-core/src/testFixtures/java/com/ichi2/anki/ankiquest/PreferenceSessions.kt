// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences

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
    ) {
        prefs.edit().putString(AnkiquestPreferences.PREF_TOKEN, session?.token).commit()
    }
}
