// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest.credentials

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import com.ichi2.anki.multiprofile.ProfileId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.test.assertNull

/** Use disposable preference files, even when running against an existing debug installation. */
class DeviceCredentialsTest {
    private val context =
        ApplicationProvider.getApplicationContext<Context>().let {
            it.createPackageContext(it.packageName, 0)
        }
    private val run = UUID.randomUUID()
    private val first = ProfileId("p_00000001")
    private val second = ProfileId("p_deadbeef")
    private val profiles = listOf(ProfileId.DEFAULT, first, second)
    private val store = DeviceCredentials(context, run)
    private val directory = File(context.noBackupFilesDir, "credential-test-$run")

    private fun name(id: ProfileId): String {
        val base = "restore-${run}_preferences"
        return if (id.isDefault()) {
            base
        } else {
            "profile_${id.value}_$base"
        }
    }

    private fun prefs(id: ProfileId): SharedPreferences = context.getSharedPreferences(name(id), Context.MODE_PRIVATE)

    @After
    fun cleanUp() {
        for (id in profiles) {
            context.deleteSharedPreferences(name(id))
            store.erase(id)
        }
        directory.delete()
    }

    private fun seedLegacyBackup() {
        for (id in profiles) {
            val editor = prefs(id).edit()
            editor
                .putString("ankiquestUrl", SERVER)
                .putString("ankiquestUser", id.value)
                .putString("ankiquestToken", "legacy-$id")
                .putBoolean("ankiquestSessionSummary", true)
                .putInt("otherSetting", id.value.length)
            if (!editor.commit()) error("Unable to commit credential test preferences")
        }
    }

    @Test
    fun legacyRestoreKeepsSettings() {
        seedLegacyBackup()
        val expected = profiles.associateWith { prefs(it).all - "ankiquestToken" }
        store.discardLegacy(listOf(first, second), ::prefs)

        for (id in profiles) {
            assertFalse(prefs(id).contains("ankiquestToken"))
            assertEquals(expected.getValue(id), prefs(id).all)
            assertNull(store.read(id))
        }
    }

    @Test
    fun interruptedCleanupCanRetry() {
        seedLegacyBackup()
        val interrupted =
            runCatching {
                store.discardLegacy(profiles) {
                    if (it == second) {
                        throw IOException("Interrupted")
                    }
                    prefs(it)
                }
            }
        assertTrue(interrupted.exceptionOrNull() is IOException)
        assertFalse(prefs(first).contains("ankiquestToken"))
        assertTrue(prefs(second).contains("ankiquestToken"))
        assertNull(store.read(second))

        store.discardLegacy(profiles, ::prefs)
        store.write(first, Session(SERVER, "player", "new"))
        seedLegacyBackup()
        store.discardLegacy(profiles, ::prefs)
        assertEquals("new", store.read(first)?.token)
        assertTrue(profiles.none { prefs(it).contains("ankiquestToken") })
    }

    @Test
    fun failedLegacyCommitStopsCleanupAndCanRetry() {
        seedLegacyBackup()
        val firstPreferences = prefs(first)
        val failingPreferences =
            object : SharedPreferences by firstPreferences {
                override fun edit(): SharedPreferences.Editor {
                    val editor = firstPreferences.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean = false
                    }
                }
            }
        val failure =
            runCatching {
                store.discardLegacy(profiles) { id ->
                    if (id == first) failingPreferences else prefs(id)
                }
            }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertFalse(prefs(ProfileId.DEFAULT).contains("ankiquestToken"))
        assertTrue(prefs(first).contains("ankiquestToken"))
        assertTrue(prefs(second).contains("ankiquestToken"))
        assertNull(store.read(first))

        store.discardLegacy(profiles, ::prefs)
        assertTrue(profiles.none { prefs(it).contains("ankiquestToken") })
    }

    @Test
    fun restoreWithoutDeviceFiles() {
        assertTrue(context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val wrapped =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = error("Profile directory is eligible for backup")
            }
        val device = DeviceCredentials(wrapped, run)
        seedLegacyBackup()
        device.discardLegacy(profiles, ::prefs)
        val settings = profiles.associateWith { prefs(it).all }
        for (id in profiles) {
            device.write(id, Session(SERVER, id.value, "new-$id"))
            assertTrue(File(directory, id.value).isFile)
            assertEquals("new-$id", store.read(id)?.token)
            assertEquals(settings.getValue(id), prefs(id).all)
            assertFalse(prefs(id).contains("ankiquestToken"))
        }

        // Simulate reinstall with restored preferences but without any device-only files.
        val restored = DeviceCredentials(context, UUID.randomUUID())
        restored.discardLegacy(profiles, ::prefs)
        for (id in profiles) {
            assertNull(restored.read(id))
            assertEquals(id.value, prefs(id).getString("ankiquestUser", null))
            assertTrue(prefs(id).getBoolean("ankiquestSessionSummary", false))
        }
    }

    @Test
    fun replacementAndDeletion() {
        for (id in profiles) {
            store.write(id, Session(SERVER, "player", "initial"))
        }
        store.write(first, Session(SERVER, "player", "replacement"))
        store.erase(ProfileId.DEFAULT)
        assertNull(store.read(ProfileId.DEFAULT))
        assertEquals("replacement", store.read(first)?.token)
        store.erase(first)
        assertNull(store.read(first))
        assertEquals("initial", store.read(second)?.token)
    }

    @Test
    fun failedWriteKeepsSession() {
        store.write(first, Session(SERVER, "initial", "original"))

        // A modified UTF field exceeding its two-byte length fails partway through the record.
        val oversized = "x".repeat(1 shl 16)
        val failure = runCatching { store.write(first, Session(SERVER, "different", oversized)) }
        assertTrue(failure.exceptionOrNull() is IOException)
        val original = checkNotNull(store.read(first))
        assertEquals(SERVER, original.server)
        assertEquals("initial", original.user)
        assertEquals("original", original.token)
    }

    @Test
    fun invalidProfileStopsCleanup() {
        seedLegacyBackup()
        val invalid = listOf(first, ProfileId("p_bad/id"))
        val failure = runCatching { store.discardLegacy(invalid, ::prefs) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
        assertTrue(profiles.all { prefs(it).contains("ankiquestToken") })
    }

    @Test
    fun rejectsInvalidRecords() {
        val invalid = runCatching { store.read(ProfileId("../default")) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        store.write(first, Session(SERVER, "player", "valid"))
        val record = File(directory, first.value)
        record.copyTo(File(directory, second.value))
        assertNull(store.read(second))
        record.writeBytes(byteArrayOf(1))
        assertNull(store.read(first))
    }

    private companion object {
        const val SERVER = "https://example.invalid"
    }
}
