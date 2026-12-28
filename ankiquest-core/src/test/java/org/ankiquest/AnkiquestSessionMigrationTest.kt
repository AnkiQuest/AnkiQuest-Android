// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Default and two other profiles, of which the app opens one at most. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestSessionMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = AnkiquestDeviceSessions.directory(context)
    private val profiles = listOf("default", "p_00000001", "p_deadbeef")

    @After
    fun forgetStore() {
        AnkiquestSessions.override = null
        AnkiquestSessions.install(null)
    }

    private fun name(profile: String) = (if (profile == "default") "" else "profile_${profile}_") + "${context.packageName}_preferences"

    private fun prefs(profile: String): SharedPreferences = context.getSharedPreferences(name(profile), Context.MODE_PRIVATE)

    private fun sessions(profile: String) = AnkiquestDeviceSessions(directory, profile)

    private fun migrate(base: Context = context) = AnkiquestSessionMigration(base).run()

    private fun account(profile: String) = HomeAccount(SERVER, "player-$profile", "legacy-$profile")

    /** Signs in again with [token], as a password or provider sign-in does: it picks up what an ended sign-in left. */
    private fun signIn(
        prefs: SharedPreferences,
        token: String,
    ) {
        val session = AnkiquestSession.of(prefs.text(AnkiquestPreferences.PREF_URL), prefs.text(AnkiquestPreferences.PREF_USER), token)
        AnkiquestSessions.replace(prefs, session) {
            HomeAccount.current(prefs)?.let { AnkiquestEndedSession.resume(this, prefs, it) }
        }
    }

    /** As version 26 left the preferences, on the same phone or restored from its backup. */
    private fun seed() {
        for (profile in profiles) {
            prefs(profile).edit(commit = true) {
                clear()
                putString(AnkiquestPreferences.PREF_URL, SERVER)
                putString(AnkiquestPreferences.PREF_USER, "player-$profile")
                putString(AnkiquestPreferences.PREF_TOKEN, "legacy-$profile")
                putBoolean(AnkiquestPreferences.PREF_SESSION_SUMMARY, false)
                putInt("otherSetting", profile.length)
            }
        }
    }

    /** What the app reads once [profile] is the open one. */
    private fun open(profile: String): SharedPreferences {
        AnkiquestSessions.override = sessions(profile)
        return prefs(profile)
    }

    private fun assertNeedsSignIn(
        profile: String,
        scope: String? = account(profile).scope,
    ) {
        val prefs = open(profile)
        assertEquals("", HomeAccount.current(prefs)?.token)
        assertEquals(AnkiquestEndedSession(account(profile).notificationAccount, scope), AnkiquestEndedSession.waiting(prefs))
    }

    @Test
    fun `every profile keeps its settings and needs one new sign-in`() {
        seed()
        val before = profiles.associateWith { prefs(it).all - AnkiquestPreferences.PREF_TOKEN }
        migrate()

        for (profile in profiles) {
            val after = prefs(profile).all
            assertFalse(after.values.any { it.toString().contains("legacy-") })
            assertEquals(before.getValue(profile), after.filterKeys { it in before.getValue(profile) })
            assertNeedsSignIn(profile)
        }
    }

    @Test
    fun `an interrupted run is repeated and keeps a sign-in made since`() {
        seed()
        val failing =
            object : ContextWrapper(context) {
                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences {
                    check(name != name(profiles.last())) { "interrupted" }
                    return super.getSharedPreferences(name, mode)
                }
            }
        assertFailsWith<IllegalStateException> { migrate(failing) }
        assertTrue(prefs(profiles.last()).contains(AnkiquestPreferences.PREF_TOKEN))
        assertNeedsSignIn("default")

        // The player signs in to Default before the next start.
        val prefs = open("default")
        signIn(prefs, "new")
        migrate()

        assertEquals("new", HomeAccount.current(open("default"))?.token)
        assertNull(AnkiquestEndedSession.waiting(prefs))
        for (profile in profiles.drop(1)) {
            assertNeedsSignIn(profile)
        }
    }

    @Test
    fun `preferences that cannot be saved stop the run, which the next start repeats`() {
        seed()
        val failing =
            object : ContextWrapper(context) {
                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = Unsaved(super.getSharedPreferences(name, mode))
            }
        assertFailsWith<IOException> { migrate(failing) }

        seed()
        migrate()
        profiles.forEach(::assertNeedsSignIn)
    }

    @Test
    fun `a new backup restored on another phone keeps the settings but no sign-in`() {
        seed()
        migrate()
        for (profile in profiles) {
            val prefs = open(profile)
            signIn(prefs, "new-$profile")
            prefs.edit(commit = true) { putString(PREF_OWNER, account(profile).notificationAccount) }
            assertFalse(prefs.all.values.any { it.toString().contains("new-") })
        }

        // Android restores the preferences and never the no-backup folder.
        directory.deleteRecursively()
        migrate()

        for (profile in profiles) {
            assertNeedsSignIn(profile, scope = null)
            assertEquals(profile.length, prefs(profile).getInt("otherSetting", 0))
        }
    }

    @Test
    fun `a player who was signed out is not asked to sign in again`() {
        prefs("default").edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString(AnkiquestPreferences.PREF_USER, "preview")
            putString(PREF_OWNER, "")
        }
        migrate()
        assertNull(AnkiquestEndedSession.waiting(open("default")))
    }

    @Test
    fun `a session is only used for the server and player it was made for`() {
        seed()
        migrate()
        val prefs = open("default")
        signIn(prefs, "new")

        prefs.edit { putString(AnkiquestPreferences.PREF_URL, "https://other.example") }
        assertEquals("", HomeAccount.current(prefs)?.token)

        // Correcting the address by hand keeps the token.
        prefs.edit { putString(AnkiquestPreferences.PREF_URL, SERVER) }
        AnkiquestSessions.rebind(prefs, url = "https://other.example/")
        prefs.edit { putString(AnkiquestPreferences.PREF_URL, "https://other.example/") }
        assertEquals("new", HomeAccount.current(prefs)?.token)
    }

    @Test
    fun `replacing or removing one profile's session leaves the others`() {
        profiles.forEach { sessions(it).write(AnkiquestSession.of(SERVER, "player", "initial")) }
        sessions(profiles[1]).write(AnkiquestSession.of(SERVER, "player", "replacement"))
        sessions(profiles[0]).write(null)

        assertNull(sessions(profiles[0]).read())
        assertEquals("replacement", sessions(profiles[1]).read()?.token)
        assertEquals("initial", sessions(profiles[2]).read()?.token)
    }

    @Test
    fun `a failed write keeps the old session`() {
        val store = sessions("default")
        store.write(AnkiquestSession.of(SERVER, "player", "original"))

        // writeUTF refuses more than 65535 bytes, here after the first fields are written.
        assertFailsWith<IOException> { store.write(AnkiquestSession.of(SERVER, "player", "x".repeat(1 shl 16))) }
        assertEquals("original", sessions("default").read()?.token)
    }

    @Test
    fun `a failed rename cannot leave a sign-in only in memory`() {
        val isolated = File(directory, "rename")
        val store = AnkiquestDeviceSessions(isolated, "default")
        val target = File(isolated, "default")
        // A nonempty directory cannot be replaced by the pending file.
        assertTrue(target.mkdirs())
        File(target, "other").writeText("keep")

        assertFailsWith<IOException> { store.write(AnkiquestSession.of(SERVER, "player", "new")) }
        assertNull(store.read())
        assertNull(AnkiquestDeviceSessions(isolated, "default").read())
        assertEquals("keep", File(target, "other").readText())

        assertTrue(File(target, "other").delete())
        assertTrue(target.delete())
        store.write(AnkiquestSession.of(SERVER, "player", "retry"))
        assertEquals("retry", AnkiquestDeviceSessions(isolated, "default").read()?.token)
    }

    @Test
    fun `a damaged or misplaced record signs nobody in`() {
        sessions(profiles[1]).write(AnkiquestSession.of(SERVER, "player", "valid"))
        File(directory, profiles[1]).copyTo(File(directory, profiles[2]))
        assertNull(sessions(profiles[2]).read())

        File(directory, profiles[1]).writeBytes(byteArrayOf(1))
        assertNull(sessions(profiles[1]).read())
        assertFailsWith<IllegalArgumentException> { sessions("../default") }
    }

    @Test
    fun `a malformed profile starts signed out even after a valid profile`() {
        val invalid = "p_cleanup_failure"
        val restored = prefs(invalid)
        restored.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString(AnkiquestPreferences.PREF_USER, "player")
            putString(AnkiquestPreferences.PREF_TOKEN, "legacy")
        }

        // Even a matching server and player must not carry the previous profile's session across.
        val previous = sessions("default")
        previous.write(AnkiquestSession.of(SERVER, "player", "previous"))
        AnkiquestDeviceSessions.start(context, "default")
        assertEquals("previous", AnkiquestSessions.read(prefs("default"))?.token)

        AnkiquestDeviceSessions.start(context, invalid)
        assertNull(AnkiquestSessions.read(restored))
        assertNull(AnkiquestSessions.read(restored.all))
        assertEquals("", HomeAccount.current(restored)?.token)
        assertFailsWith<IOException> { signIn(restored, "new") }
        assertFalse(restored.all.values.contains("new"))
        assertFalse(File(directory, invalid).exists())
        assertEquals("previous", sessions("default").read()?.token)
    }

    @Test
    fun `a failed preference commit leaves no usable new token`() {
        seed()
        migrate()
        val underlying = open("default")
        val failing = Unsaved(underlying)
        assertFailsWith<IOException> { signIn(failing, "replacement") }
        assertNull(sessions("default").read())
        assertNull(AnkiquestSessions.read(underlying))
        assertEquals("", HomeAccount.current(underlying)?.token)
    }

    @Test
    fun `a failed commit whose new token cannot be removed never signs in the old player with it`() {
        seed()
        migrate()
        val prefs = open("default")
        signIn(prefs, "original")

        // The folder turns read-only while the preferences are saved, so the new file stays.
        val readOnly = directory.setWritable(false) && !Files.isWritable(directory.toPath())
        directory.setWritable(true)
        assumeTrue("this system can protect a folder", readOnly)
        val failing = Unsaved(prefs) { directory.setWritable(false) }
        try {
            assertFailsWith<IOException> {
                AnkiquestSessions.replace(failing, AnkiquestSession.of(SERVER, "other", "new")) {
                    putString(AnkiquestPreferences.PREF_USER, "other")
                }
            }
            assertNotEquals("new", HomeAccount.current(prefs)?.token)
            assertNotEquals("new", HomeAccount.current(open("default"))?.token)
        } finally {
            directory.setWritable(true)
        }

        signIn(prefs, "retry")
        assertEquals("retry", HomeAccount.current(open("default"))?.token)
    }

    @Test
    fun `a backup before settings sync still asks for a fresh sign-in`() {
        val prefs = open("default")
        prefs.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString(AnkiquestPreferences.PREF_USER, "player-default")
        }
        migrate()
        signIn(prefs, "new")
        assertEquals("new", HomeAccount.current(prefs)?.token)
        assertFalse(prefs.contains(PREF_OWNER))
        assertFalse(prefs.all.values.any { it.toString().contains("new") })
        directory.deleteRecursively()
        migrate()
        assertNeedsSignIn("default", scope = null)
    }

    @Test
    fun `signing out before settings sync ignores a stale private owner`() {
        val prefs = open("default")
        prefs.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString(AnkiquestPreferences.PREF_USER, "player-default")
            putString(PREF_OWNER, account("default").notificationAccount)
        }
        signIn(prefs, "new")
        signIn(prefs, "")
        directory.deleteRecursively()
        migrate()
        assertNull(AnkiquestEndedSession.waiting(open("default")))
    }

    @Test
    fun `a backup cannot claim a sign-in for another player`() {
        val prefs = open("default")
        prefs.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString(AnkiquestPreferences.PREF_USER, "player-default")
        }
        signIn(prefs, "new")
        prefs.edit(commit = true) { putString(AnkiquestPreferences.PREF_USER, "another") }
        directory.deleteRecursively()
        migrate()
        assertNull(AnkiquestEndedSession.waiting(open("default")))
    }

    @Test
    fun `a restored manual token uses the fallback player name`() {
        val prefs = open("default")
        prefs.edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, SERVER)
            putString("username", "player-default")
        }
        migrate()
        signIn(prefs, "new")
        assertEquals("new", HomeAccount.current(prefs)?.token)
        directory.deleteRecursively()
        migrate()
        assertNeedsSignIn("default", scope = null)
    }

    @Test
    fun `a failed preference change never puts the replacement in the live file`() {
        seed()
        migrate()
        val prefs = open("default")
        signIn(prefs, "original")
        var observed: String? = null
        assertFailsWith<IOException> {
            AnkiquestSessions.replace(prefs, AnkiquestSession.of(SERVER, "player-default", "new")) {
                observed = sessions("default").read()?.token
                throw IOException("Interrupted preference update")
            }
        }
        assertEquals("original", observed)
        assertEquals("original", HomeAccount.current(prefs)?.token)
        assertEquals("original", HomeAccount.current(open("default"))?.token)
    }

    @Test
    fun `a failed preference commit preserves the previous device file`() {
        seed()
        migrate()
        val prefs = open("default")
        signIn(prefs, "original")
        assertFailsWith<IOException> { signIn(Unsaved(prefs), "new") }
        assertEquals("original", HomeAccount.current(prefs)?.token)
        assertEquals("original", HomeAccount.current(open("default"))?.token)
    }

    @Test
    fun `the fixture keeps the old token if either preference write fails`() {
        seed()
        val prefs = prefs("default")
        val key = AnkiquestPreferences.PREF_TOKEN
        val before = prefs.getString(key, null)
        assertEquals("legacy-default", before)
        val session = AnkiquestSession(SERVER, "player-default", "replacement")

        assertFailsWith<IllegalStateException> {
            PreferenceSessions.write(Unsaved(prefs), session) { throw AssertionError("unexpected preference update") }
        }
        assertEquals(before, prefs.getString(key, null))

        assertFailsWith<IOException> {
            PreferenceSessions.write(prefs, session) {
                assertEquals(session.token, prefs.getString(key, null))
                throw IOException("Interrupted preference update")
            }
        }
        assertEquals(before, prefs.getString(key, null))
    }

    /** Preferences on a full disk. */
    private class Unsaved(
        private val prefs: SharedPreferences,
        private val onCommit: () -> Any = {},
    ) : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor = Failing(prefs.edit(), onCommit)

        private class Failing(
            private val editor: SharedPreferences.Editor,
            private val onCommit: () -> Any,
        ) : SharedPreferences.Editor by editor {
            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }

            override fun putString(
                key: String?,
                value: String?,
            ): SharedPreferences.Editor = apply { editor.putString(key, value) }

            override fun commit(): Boolean {
                onCommit()
                return false
            }
        }
    }

    private companion object {
        const val PREF_OWNER = AnkiquestPreferences.PRIVATE_OWNER
        const val SERVER = "https://quest.example"
    }
}
