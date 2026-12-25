// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.io.IOException

/**
 * Removes the tokens older versions kept in the preferences of every profile, open or not. It never
 * signs anybody in with one: the same preferences may just have come from a backup. Every
 * profile that was signed in needs one new sign-in, see [AnkiquestEndedSession].
 *
 * A profile's token and the note that it ended go in one write, and [DONE] is written last, so an
 * interrupted run is repeated and loses nothing. [DONE] is not backed up either, so this runs again
 * on a new phone.
 */
class AnkiquestSessionMigration(
    /** The app's own context, without a profile. */
    private val base: Context,
) {
    private val directory = AnkiquestDeviceSessions.directory(base)
    private val done = File(directory, DONE)
    private val preferences = "${base.packageName}_preferences"

    /** Call before anything reads the account. Throws when a profile could not be saved; the next start tries again. */
    @Throws(IOException::class)
    fun run() {
        if (done.exists()) {
            return
        }
        for ((profile, name) in profiles()) {
            clean(base.getSharedPreferences(name, Context.MODE_PRIVATE), AnkiquestDeviceSessions(directory, profile))
        }
        directory.mkdirs()
        done.createNewFile()
    }

    /** Profile ID -> preferences name, from the files: a restored profile may be missing from the index. */
    private fun profiles(): Map<String, String> {
        val pattern = Regex("profile_(p_[0-9A-Za-z]+)_${Regex.escape(preferences)}\\.xml(\\.bak)?")
        val files = File(base.dataDir, "shared_prefs").list().orEmpty()
        val others = files.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }
        return mapOf(AnkiquestDeviceSessions.DEFAULT_PROFILE to preferences) + others.associateWith { "profile_${it}_$preferences" }
    }

    @SuppressLint("UseKtx") // edit {} drops the commit result
    private fun clean(
        prefs: SharedPreferences,
        sessions: AnkiquestDeviceSessions,
    ) {
        val url = prefs.text(AnkiquestPreferences.PREF_URL)
        val player = prefs.text(AnkiquestPreferences.PREF_USER)
        val old = AnkiquestSession.of(url, player, prefs.text(AnkiquestPreferences.PREF_TOKEN))
        val saved = prefs.text(AnkiquestPreferences.PREF_SESSION_ACCOUNT)
        val owner = prefs.text(AnkiquestPreferences.PRIVATE_OWNER).orEmpty()
        if (!prefs.contains(AnkiquestPreferences.PREF_TOKEN) && saved == null && owner.isEmpty()) {
            return
        }
        val editor = prefs.edit().remove(AnkiquestPreferences.PREF_TOKEN)

        // Settings restored from a newer backup name the player without any token.
        val account = HomeAccount.from(url, player, old, prefs.text("username").orEmpty(), language = null)
        if (account != null && sessions.read() == null) {
            if (old != null) {
                AnkiquestEndedSession.remember(editor, AnkiquestEndedSession(account.notificationAccount, account.scope))
            } else {
                // The settings owner can lag behind a sign-in or sign-out.
                val matches = saved?.let { it == sha256(account.server, account.user) } ?: (owner == account.notificationAccount)
                if (matches) {
                    AnkiquestEndedSession.remember(editor, AnkiquestEndedSession(account.notificationAccount, scope = null))
                }
            }
        }
        if (!editor.commit()) {
            throw IOException("AnkiQuest preferences could not be saved")
        }
    }

    companion object {
        private const val DONE = "migrated"
    }
}
