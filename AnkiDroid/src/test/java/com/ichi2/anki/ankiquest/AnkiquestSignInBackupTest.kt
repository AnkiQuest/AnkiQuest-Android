// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Android backs up everything in the data directory except the caches and `no_backup`. */
@RunWith(AndroidJUnit4::class)
class AnkiquestSignInBackupTest : RobolectricTest() {
    @Test
    fun `signing in leaves no token in the files Android backs up`() {
        AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed("https://quest.example", "member", TOKEN))
        AnkiDroidApp.sharedPrefs().edit(commit = true) { putBoolean("otherSetting", true) }

        assertEquals(TOKEN, assertNotNull(HomeAccount.current()).token)
        assertEquals(emptyList(), backedUp().filter { TOKEN in it.readText(Charsets.ISO_8859_1) }.map { it.name })
    }

    private fun backedUp(): List<File> =
        targetContext.dataDir
            .walkTopDown()
            .onEnter { it.name !in setOf("cache", "code_cache", "no_backup") }
            .filter { it.isFile }
            .toList()

    private companion object {
        const val TOKEN = "synthetic-device-token"
    }
}
