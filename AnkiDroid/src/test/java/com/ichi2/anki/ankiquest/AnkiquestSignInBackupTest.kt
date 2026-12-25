// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.multiprofile.ProfileId
import com.ichi2.anki.multiprofile.ProfileManager
import com.ichi2.anki.multiprofile.ProfileName
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Android backs up everything in the data directory except the caches and `no_backup`. */
@RunWith(AndroidJUnit4::class)
class AnkiquestSignInBackupTest : RobolectricTest() {
    @Before
    fun useTheAppsOwnStore() {
        AnkiquestSessions.override = null
    }

    @Test
    fun `signing in leaves no token in the files Android backs up`() {
        AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed("https://quest.example", "member", TOKEN))
        AnkiDroidApp.sharedPrefs().edit(commit = true) { putBoolean("otherSetting", true) }

        assertEquals(TOKEN, assertNotNull(HomeAccount.current()).token)
        assertEquals(emptyList(), backedUp().filter { TOKEN in it.readText(Charsets.ISO_8859_1) }.map { it.name })
    }

    @Test
    fun `signing out removes the token`() {
        AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed("https://quest.example", "member", TOKEN))
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))

        assertNull(AnkiquestSessions.read())
        assertNull(AnkiquestEndedSession.waiting())
    }

    @Test
    fun `deleting the default profile keeps the other profiles signed in`() {
        val manager = ProfileManager.create(targetContext)
        val other = manager.createNewProfile(ProfileName.fromTrustedSource("Other"))
        val directory = AnkiquestDeviceSessions.directory(targetContext)
        for (profile in listOf(ProfileId.DEFAULT, other)) {
            AnkiquestDeviceSessions(directory, profile.value).write(AnkiquestSession.of("https://quest.example", "member", TOKEN))
        }
        with(ProfileManager.ProfileSwitchContext) { manager.switchActiveProfile(other) }

        ProfileManager.create(targetContext).deleteProfile(ProfileId.DEFAULT)

        assertNull(AnkiquestDeviceSessions(directory, ProfileId.DEFAULT.value).read())
        assertEquals(TOKEN, AnkiquestDeviceSessions(directory, other.value).read()?.token)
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
