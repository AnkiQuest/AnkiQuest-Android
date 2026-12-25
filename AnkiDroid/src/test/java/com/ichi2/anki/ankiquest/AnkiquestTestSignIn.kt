// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp

internal object AnkiquestTestSignIn {
    /** Ends [account]'s sign-in as the update that removes tokens from the preferences does. */
    fun end(account: HomeAccount) =
        AnkiDroidApp.sharedPrefs().edit(commit = true) {
            remove(AnkiquestPreferences.PREF_TOKEN)
            AnkiquestEndedSession.remember(this, AnkiquestEndedSession(account.notificationAccount, account.scope))
        }
}
