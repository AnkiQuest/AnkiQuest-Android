// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest.credentials

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import com.ichi2.anki.multiprofile.ProfileId
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

/** An opaque session. Never print its fields in test failures or logs. */
internal class Session(
    val server: String,
    val user: String,
    val token: String,
) {
    init {
        require(server.isNotBlank() && user.isNotBlank() && token.isNotBlank())
    }
}

/** Instrumentation prototype. Each test run gets its own device-only directory. */
internal class DeviceCredentials(
    context: Context,
    run: UUID,
) {
    // A profile wrapper redirects noBackupFilesDir into the profile's regular data.
    private val app = context.createPackageContext(context.packageName, 0)
    private val directory = File(app.noBackupFilesDir, "credential-test-$run")

    private fun validate(id: ProfileId) {
        require(id.isDefault() || PROFILE.matches(id.value))
    }

    private fun file(id: ProfileId): AtomicFile {
        validate(id)
        return AtomicFile(File(directory, id.value))
    }

    /** Never promote a legacy preference into a session, even on an in-place upgrade. */
    fun discardLegacy(
        otherProfiles: Iterable<ProfileId>,
        preferences: (ProfileId) -> SharedPreferences,
    ) {
        val profiles = setOf(ProfileId.DEFAULT) + otherProfiles
        profiles.forEach(::validate)

        // Repeating the entire pass after interruption also handles older backups.
        for (id in profiles) {
            val editor = preferences(id).edit()
            editor.remove(PREF_LEGACY_TOKEN)
            if (!editor.commit()) error("Unable to commit credential test preferences")
        }
    }

    fun write(
        id: ProfileId,
        session: Session,
    ) {
        synchronized(lock) {
            val record = file(id)
            val stream = record.startWrite()
            try {
                val data = DataOutputStream(stream)
                data.writeByte(VERSION)
                data.writeUTF(id.value)
                data.writeUTF(session.server)
                data.writeUTF(session.user)
                data.writeUTF(session.token)
                data.flush()
                record.finishWrite(stream)
            } catch (failure: IOException) {
                record.failWrite(stream)
                throw failure
            }
        }
    }

    fun read(id: ProfileId): Session? =
        synchronized(lock) {
            val record = file(id)
            try {
                DataInputStream(record.openRead()).use { data ->
                    if (data.readUnsignedByte() != VERSION || data.readUTF() != id.value) {
                        return@use null
                    }
                    val session = Session(data.readUTF(), data.readUTF(), data.readUTF())
                    session.takeIf { data.read() == -1 }
                }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    fun erase(id: ProfileId) {
        synchronized(lock) {
            file(id).delete()
        }
    }

    private companion object {
        const val VERSION = 1
        const val PREF_LEGACY_TOKEN = "ankiquestToken"
        val PROFILE = Regex("p_[0-9a-f]{8}")
        val lock = Any()
    }
}
