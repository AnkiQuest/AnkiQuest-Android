// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.util.UUID

/** This device's sign-in: the token, with the server and player it was made for. */
data class AnkiquestSession(
    val server: String,
    val user: String,
    val token: String,
) {
    /** Whether the server address and player in the preferences are the ones this was made for. */
    fun covers(
        url: String?,
        player: String?,
    ): Boolean = server == address(url) && user == player.orEmpty().trim()

    override fun toString(): String = "AnkiquestSession(server=$server, user=$user)"

    companion object {
        /** The session for [url] and [player] as the preferences hold them, or null without a token. */
        fun of(
            url: String?,
            player: String?,
            token: String?,
        ): AnkiquestSession? =
            token?.trim()?.takeIf { it.isNotEmpty() }?.let { AnkiquestSession(address(url), player.orEmpty().trim(), it) }

        private fun address(url: String?) = url.orEmpty().trim().trimEnd('/')
    }
}

/**
 * The one way to this profile's [AnkiquestSession]. It is kept apart from the preferences because
 * Android copies those to backups and to new phones.
 */
object AnkiquestSessions {
    /** Holds one profile's session. */
    interface Store {
        /** The session, or null. [setting] reads a text preference. */
        fun read(setting: (String) -> String?): AnkiquestSession?

        /** Saves [session], or removes it when null. */
        @Throws(IOException::class)
        fun write(
            prefs: SharedPreferences,
            session: AnkiquestSession?,
        )
    }

    @Volatile
    private var installed: Store? = null

    /** Stands in for the installed store in tests. */
    @VisibleForTesting
    @Volatile
    var override: Store? = null

    /** A null store clears any previous sign-in and prevents writes for an unknown profile. */
    fun install(store: Store?) {
        installed = store
    }

    private fun store(): Store? = override ?: installed

    fun read(prefs: SharedPreferences = AnkiquestStore.preferences()): AnkiquestSession? = store()?.read(prefs::text)

    internal fun read(settings: Map<String, *>): AnkiquestSession? = store()?.read { settings[it] as? String }

    /**
     * Saves [session] and the preferences [update] changes. A null [session] signs out.
     * If preferences fail to commit, discard the new token and report the failure.
     */
    @Synchronized
    @Throws(IOException::class)
    fun replace(
        prefs: SharedPreferences,
        session: AnkiquestSession?,
        update: SharedPreferences.Editor.() -> Unit = {},
    ) {
        val store = store() ?: throw IOException("AnkiQuest cannot save a sign-in without a profile store")
        store.write(prefs, session)

        // A backup may run before settings sync records its owner. Save the account with this change.
        val editor = prefs.edit()
        editor.update()
        editor.putString(AnkiquestPreferences.PREF_SESSION, UUID.randomUUID().toString())
        val account =
            session?.let {
                val player = it.user.ifEmpty { prefs.text("username").orEmpty().trim() }
                sha256(it.server, player)
            }
        editor.putString(AnkiquestPreferences.PREF_SESSION_ACCOUNT, account.orEmpty())
        if (!editor.commit()) {
            if (session != null) {
                store.write(prefs, null)
            }
            throw IOException("AnkiQuest could not save the sign-in preferences")
        }
    }

    /** Signs in with a [token] typed by hand for the server and player in [prefs]; an empty one signs out. */
    @Throws(IOException::class)
    fun enter(
        prefs: SharedPreferences,
        token: String,
    ) {
        val session = AnkiquestSession.of(prefs.text(AnkiquestPreferences.PREF_URL), prefs.text(AnkiquestPreferences.PREF_USER), token)
        replace(prefs, session) {
            if (session != null) {
                HomeAccount.current(prefs)?.let { AnkiquestEndedSession.resume(this, prefs, it) }
            }
        }
    }

    /** Keeps the token when the player corrects the server address or the player by hand. */
    @Throws(IOException::class)
    fun rebind(
        prefs: SharedPreferences,
        url: String? = prefs.text(AnkiquestPreferences.PREF_URL),
        player: String? = prefs.text(AnkiquestPreferences.PREF_USER),
    ) {
        val session = read(prefs) ?: return
        replace(prefs, AnkiquestSession.of(url, player, session.token))
    }
}

/** The text preference [key], or null when it is missing or not text. */
internal fun SharedPreferences.text(key: String): String? =
    try {
        getString(key, null)
    } catch (_: ClassCastException) {
        null
    }
