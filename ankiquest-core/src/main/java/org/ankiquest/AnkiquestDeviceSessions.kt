// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Keeps the session of [profile] in a file of its own in [directory], which Android never backs up.
 * Only this app can read the file; it is not encrypted, as the preferences are not.
 */
class AnkiquestDeviceSessions(
    private val directory: File,
    private val profile: String,
) : AnkiquestSessions.Store {
    private sealed interface Known {
        data object Unread : Known

        data class Read(
            val session: AnkiquestSession?,
        ) : Known
    }

    /** The account is asked for constantly, so the file is read once. */
    @Volatile
    private var known: Known = Known.Unread

    init {
        require(PROFILE.matches(profile)) { "Not a profile ID" }
    }

    private val file get() = AtomicFile(File(directory, profile))

    override fun read(setting: (String) -> String?): AnkiquestSession? = read()

    @Synchronized
    fun read(): AnkiquestSession? {
        (known as? Known.Read)?.let { return it.session }
        val session =
            try {
                DataInputStream(file.openRead()).use { data ->
                    if (data.readUnsignedByte() == VERSION && data.readUTF() == profile) {
                        AnkiquestSession.of(url = data.readUTF(), player = data.readUTF(), token = data.readUTF())
                    } else {
                        null
                    }
                }
            } catch (_: FileNotFoundException) {
                null
            } catch (e: IOException) {
                Timber.w(e, "AnkiQuest sign-in could not be read")
                null
            }
        known = Known.Read(session)
        return session
    }

    override fun write(
        prefs: SharedPreferences,
        session: AnkiquestSession?,
        commitPreferences: () -> Unit,
    ) = replace(session, commitPreferences)

    fun write(session: AnkiquestSession?) = replace(session) {}

    @Synchronized
    private fun replace(
        session: AnkiquestSession?,
        commitPreferences: () -> Unit,
    ) {
        val file = file
        if (session == null) {
            file.delete()
            if (file.baseFile.exists()) {
                throw IOException("The AnkiQuest sign-in could not be removed")
            }
            known = Known.Read(null)
            commitPreferences()
            return
        }
        directory.mkdirs()
        val previous = known
        val stream = file.startWrite()
        var saved = false
        try {
            // Not closed: finishWrite and failWrite close the stream.
            val data = DataOutputStream(stream)
            data.writeByte(VERSION)
            data.writeUTF(profile)
            data.writeUTF(session.server)
            data.writeUTF(session.user)
            data.writeUTF(session.token)
            data.flush()
            // The edit and its listeners need the new session. Other threads wait on this store.
            // Keep the live file unchanged until the preferences commit succeeds.
            known = Known.Read(session)
            commitPreferences()
            file.finishWrite(stream)
            saved = true
        } finally {
            if (!saved) {
                known = previous
                file.failWrite(stream)
            }
        }

        // AtomicFile can log a failed rename and still return from finishWrite.
        // Never keep a session in memory that a new store cannot read.
        known = Known.Unread
        if (read() != session) {
            throw IOException("The AnkiQuest sign-in could not be saved")
        }
    }

    companion object {
        const val DEFAULT_PROFILE = "default"

        /** The folder inside `no_backup` with every profile's session. */
        const val FOLDER = "ankiquest-sessions"
        private const val VERSION = 1
        private val PROFILE = Regex("$DEFAULT_PROFILE|p_[0-9A-Za-z]+")

        /**
         * The folder for [base], which must be the app's own context: a profile's context answers a
         * folder that Android does back up.
         */
        fun directory(base: Context): File = File(base.noBackupFilesDir, FOLDER)

        /** Forgets [profile]'s session. A damaged profile ID never had one, and can still be deleted. */
        @Throws(IOException::class)
        fun erase(
            base: Context,
            profile: String,
        ) {
            if (PROFILE.matches(profile)) {
                AnkiquestDeviceSessions(directory(base), profile).write(session = null)
            }
        }

        /**
         * Removes the tokens older versions left behind and signs [profile] in with its own session.
         * [base] is as in [directory]. A failed removal is tried again at the next start; it must
         * not keep the app from starting, and no token left behind is ever used.
         */
        fun start(
            base: Context,
            profile: String,
        ) {
            // A damaged registry entry must never open a file or reuse the previous profile's sign-in.
            val store =
                if (PROFILE.matches(profile)) {
                    AnkiquestDeviceSessions(directory(base), profile)
                } else {
                    null
                }
            AnkiquestSessions.install(store)

            try {
                AnkiquestSessionMigration(base).run()
            } catch (e: IOException) {
                Timber.w(e, "AnkiQuest tokens of older versions could not be removed yet")
            }
        }
    }
}
