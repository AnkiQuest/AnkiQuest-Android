// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.tests.InstrumentedTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Restores settings without a sign-in on Android itself, with its real preferences and no-backup
 * folder. The app's own profiles are not touched: every name here belongs to this run.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestRestoreTest : InstrumentedTest() {
    private val run = "restore${UUID.randomUUID().toString().replace("-", "")}"

    /** The app as another package name, so its preferences and device files are this run's alone. */
    private inner class Isolated(
        private val device: String,
    ) : ContextWrapper(testContext) {
        override fun getPackageName(): String = run

        override fun getNoBackupFilesDir(): File = File(super.getNoBackupFilesDir(), "$run-$device")
    }

    private val phone = Isolated("old")
    private val restored = Isolated("new")

    private fun prefs(profile: String): SharedPreferences {
        val prefix = if (profile == AnkiquestDeviceSessions.DEFAULT_PROFILE) "" else "profile_${profile}_"
        return testContext.getSharedPreferences("$prefix${run}_preferences", Context.MODE_PRIVATE)
    }

    @Before
    fun seedVersion26() {
        for (profile in PROFILES) {
            prefs(profile).edit(commit = true) {
                putString(AnkiquestPreferences.PREF_URL, SERVER)
                putString(AnkiquestPreferences.PREF_USER, "player")
                putString(AnkiquestPreferences.PREF_TOKEN, "legacy")
                putString("otherSetting", profile)
            }
        }
    }

    @After
    fun removeFiles() {
        phone.noBackupFilesDir.deleteRecursively()
        restored.noBackupFilesDir.deleteRecursively()
        File(testContext.dataDir, "shared_prefs").listFiles()?.filter { run in it.name }?.forEach { it.delete() }
    }

    @Test
    fun updateAndRestoreKeepSettingsButNoSignIn() {
        AnkiquestSessionMigration(phone).run()
        for (profile in PROFILES) {
            val settings = prefs(profile)
            assertFalse(settings.contains(AnkiquestPreferences.PREF_TOKEN))
            assertEquals(profile, settings.getString("otherSetting", null))

            val sessions = AnkiquestDeviceSessions(AnkiquestDeviceSessions.directory(phone), profile)
            assertNull(sessions.read())
            sessions.write(AnkiquestSession.of(SERVER, "player", "new-$profile"))
        }

        // A second start leaves the new sign-ins alone.
        AnkiquestSessionMigration(phone).run()
        for (profile in PROFILES) {
            val session = AnkiquestDeviceSessions(AnkiquestDeviceSessions.directory(phone), profile).read()
            assertEquals("new-$profile", assertNotNull(session).token)
            assertTrue(prefs(profile).all.values.none { it == "new-$profile" })
        }

        // The other phone has the preferences and none of the device files.
        AnkiquestSessionMigration(restored).run()
        for (profile in PROFILES) {
            assertNull(AnkiquestDeviceSessions(AnkiquestDeviceSessions.directory(restored), profile).read())
            assertEquals(profile, prefs(profile).getString("otherSetting", null))
        }
    }

    @Test
    fun failedReplacementKeepsTheDeviceSession() {
        assertTrue(testContext.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val directory = AnkiquestDeviceSessions.directory(phone)
        assertEquals(phone.noBackupFilesDir, directory.parentFile)
        val profile = AnkiquestDeviceSessions.DEFAULT_PROFILE
        val sessions = AnkiquestDeviceSessions(directory, profile)
        sessions.write(AnkiquestSession.of(SERVER, "player", "original"))

        // writeUTF fails after the earlier fields have already been written.
        assertFailsWith<IOException> {
            sessions.write(AnkiquestSession.of(SERVER, "player", "x".repeat(1 shl 16)))
        }

        // Reopen the file so the in-memory cache cannot hide a partial write.
        val reopened = AnkiquestDeviceSessions(directory, profile)
        assertEquals("original", assertNotNull(reopened.read()).token)
        reopened.write(null)
        assertNull(AnkiquestDeviceSessions(directory, profile).read())
    }

    @Test
    fun failedPreferenceEditRestoresThePreviousSession() {
        val directory = AnkiquestDeviceSessions.directory(phone)
        val profile = AnkiquestDeviceSessions.DEFAULT_PROFILE
        val sessions = AnkiquestDeviceSessions(directory, profile)
        val original = assertNotNull(AnkiquestSession.of(SERVER, "player", "original"))
        val replacement = assertNotNull(AnkiquestSession.of(SERVER, "other", "replacement"))
        sessions.write(original)

        val failure = IOException("Interrupted preference edit")
        val thrown =
            assertFailsWith<IOException> {
                sessions.write(prefs(profile), replacement) {
                    assertEquals(replacement, sessions.read())
                    throw failure
                }
            }

        assertEquals(failure, thrown)
        assertEquals(original, sessions.read())
        assertEquals(original, AnkiquestDeviceSessions(directory, profile).read())
        assertNull(AnkiquestDeviceSessions(AnkiquestDeviceSessions.directory(restored), profile).read())
    }

    @Test
    fun failedRenameAllowsRetryWithoutAReplacementInMemory() {
        val directory = AnkiquestDeviceSessions.directory(phone)
        val profile = AnkiquestDeviceSessions.DEFAULT_PROFILE
        val sessions = AnkiquestDeviceSessions(directory, profile)
        val target = File(directory, profile)
        // Android cannot replace a nonempty directory with the pending file.
        assertTrue(target.mkdirs())
        val obstacle = File(target, "other")
        obstacle.writeText("keep")

        assertFailsWith<IOException> { sessions.write(AnkiquestSession.of(SERVER, "player", "new")) }
        assertNull(sessions.read())
        assertNull(AnkiquestDeviceSessions(directory, profile).read())
        assertEquals("keep", obstacle.readText())

        assertTrue(obstacle.delete())
        assertTrue(target.delete())
        sessions.write(AnkiquestSession.of(SERVER, "player", "retry"))
        assertEquals("retry", AnkiquestDeviceSessions(directory, profile).read()?.token)
    }

    private companion object {
        const val SERVER = "https://quest.example"
        val PROFILES = listOf(AnkiquestDeviceSessions.DEFAULT_PROFILE, "p_00000001", "p_deadbeef")
    }
}
