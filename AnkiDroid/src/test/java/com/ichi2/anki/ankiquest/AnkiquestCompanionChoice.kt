// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.ankiquest.AnkiquestCompanion.Choice
import kotlin.test.assertTrue

/** Signs in a test account, alice, and makes [choice] her companion. */
internal fun chooseCompanion(choice: Choice) {
    AnkiDroidApp.sharedPrefs().edit(commit = true) {
        putString(AnkiquestPreferences.PREF_URL, "https://example.com")
        putString(AnkiquestPreferences.PREF_USER, "alice")
        putString(AnkiquestPreferences.PREF_TOKEN, "token-alice")
    }
    assertTrue(AnkiquestCompanion.remember(requireNotNull(HomeAccount.current()), choice.id))
}

/** Ankilope, earned at a level; a pack of the pinned Art release. */
internal val Choice.Companion.ANKILOPE get() = Choice("ankilope")

/** Bluma, earned by hours of study; a pack of the pinned Art release. */
internal val Choice.Companion.BLUMA get() = Choice("bluma")

/** Anki-tan, earned by a streak; a pack of the pinned Art release. */
internal val Choice.Companion.ANKI_TAN get() = Choice("anki_tan")
