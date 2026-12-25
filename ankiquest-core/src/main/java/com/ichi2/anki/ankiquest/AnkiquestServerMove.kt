// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException

/**
 * Moves the saved account to the server's main address, the `public_url` it names at
 * `GET /api/capabilities`, when the app still uses an older address of the same server.
 *
 * The move happens only for an https address, and only once one signed-in request with the saved
 * token works there; otherwise, or offline, the saved address stays. Everything the app keeps per
 * address moves with the account (upload cursors, inbox cursors, caches, widget boards, goal
 * records), so nothing is uploaded or shown again. It is silent either way.
 */
object AnkiquestServerMove {
    /** Which main addresses may be moved to; only https outside tests. */
    @VisibleForTesting
    var acceptable: (HttpUrl) -> Boolean = { it.isHttps }

    /** The main address in a `/api/capabilities` answer, without a trailing slash, or null. */
    fun mainAddress(answer: JSONObject): String? {
        val text = answer.optString("public_url").trim().trimEnd('/')
        if (text.isEmpty()) return null
        val url = text.toHttpUrlOrNull() ?: return null
        if (!acceptable(url) || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            return null
        }
        return text
    }

    /** Whether [account], saved at its server address, should try the main address [main]. */
    fun differs(
        account: HomeAccount,
        main: String?,
    ): Boolean {
        if (main == null || account.token.isEmpty()) return false
        val saved = account.server.toHttpUrlOrNull() ?: return false
        val there = main.toHttpUrlOrNull() ?: return false
        return saved.toString().trimEnd('/') != there.toString().trimEnd('/')
    }

    /**
     * Moves [account] to [main] when it differs from the saved address and the saved token works
     * there. True when the account moved.
     */
    suspend fun consider(
        account: HomeAccount,
        main: String?,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ): Boolean {
        if (!differs(account, main)) return false
        val moved = HomeAccount(requireNotNull(main), account.user, account.token, account.language)
        val works =
            withContext(Dispatchers.IO) {
                try {
                    // The device list answers only to a working token; the profile also answers without one.
                    val request = AnkiquestApi.request(moved, "api/devices/${moved.encodedUser}").build()
                    AnkiquestApi.call(request, AnkiquestApi.Timeout.QUICK) { }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.d(e, "ankiquest main address unavailable")
                    false
                }
            }
        return works &&
            try {
                move(prefs, account, moved)
            } catch (e: IOException) {
                Timber.w(e, "AnkiQuest account could not move to the main address")
                false
            }
    }

    /**
     * Saves [to]'s address and username and moves every record kept for [from] to it. Nothing happens when the
     * signed-in account is no longer [from]. True when moved.
     */
    @Synchronized
    fun move(
        prefs: SharedPreferences,
        from: HomeAccount,
        to: HomeAccount,
        update: SharedPreferences.Editor.() -> Unit = {},
    ): Boolean {
        if (from.token != to.token || HomeAccount.current(prefs)?.scope != from.scope) return false
        val settings = prefs.all
        val destination = settings + mapOf(AnkiquestPreferences.PREF_URL to to.server, AnkiquestPreferences.PREF_USER to to.user)
        val session = AnkiquestSession.of(to.server, to.user, to.token)
        val hashes =
            mapOf(
                from.scope to to.scope,
                HomeAccount.fingerprint(settings) to HomeAccount.fingerprint(destination, session),
                sha256(from.server, from.user) to sha256(to.server, to.user),
            )
        AnkiquestSessions.replace(prefs, session) {
            for ((key, value) in settings) {
                if (!AnkiquestPreferences.owns(key) || key in AnkiquestPreferences.IDENTITY) continue
                val newKey = movedKey(key, from, to, hashes)
                val newValue =
                    when (key) {
                        AnkiquestPreferences.PRIVATE_OWNER -> if (value == from.notificationAccount) to.notificationAccount else value
                        AnkiquestPreferences.PRIVATE_ACCOUNTS -> moveSettings(value, from.notificationAccount, to.notificationAccount)
                        else -> movedValue(value, hashes)
                    }
                if (newKey == key && newValue == value) continue
                remove(key)
                put(newKey, newValue)
            }
            putString(AnkiquestPreferences.PREF_URL, to.server)
            putString(AnkiquestPreferences.PREF_USER, to.user)
            update()
        }
        return true
    }

    /** Only move the map key. A countdown title or another player's settings may contain the same text. */
    private fun moveSettings(
        value: Any?,
        from: String,
        to: String,
    ): Any? {
        if (value !is String) return value
        return try {
            val accounts = JSONObject(value)
            if (!accounts.has(from)) return value
            accounts.put(to, accounts.remove(from)).toString()
        } catch (_: JSONException) {
            value
        }
    }

    private fun movedKey(
        key: String,
        from: HomeAccount,
        to: HomeAccount,
        hashes: Map<String, String>,
    ): String {
        val moved = replaceHashes(key, hashes)
        val rename = from.user != to.user
        val marker = ":" + if (rename) from.notificationAccount else from.server
        val at = moved.indexOf(marker)
        if (at < 0) return moved
        val end = at + marker.length
        if (end < moved.length && moved[end] != (if (rename) ':' else '/')) return moved
        val replacement = if (rename) to.notificationAccount else to.server
        return moved.substring(0, at) + ":" + replacement + moved.substring(end)
    }

    internal fun movedValue(
        value: Any?,
        hashes: Map<String, String>,
    ): Any? =
        when (value) {
            is String -> replaceHashes(value, hashes)
            is Set<*> -> value.map { if (it is String) replaceHashes(it, hashes) else it }.toSet()
            else -> value
        }

    internal fun replaceHashes(
        text: String,
        hashes: Map<String, String>,
    ): String = hashes.entries.fold(text) { moved, (old, new) -> moved.replace(old, new) }

    @Suppress("UNCHECKED_CAST")
    internal fun SharedPreferences.Editor.put(
        key: String,
        value: Any?,
    ) {
        when (value) {
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value as Set<String>)
            is Long -> putLong(key, value)
            is Int -> putInt(key, value)
            is Boolean -> putBoolean(key, value)
            is Float -> putFloat(key, value)
            else -> Unit
        }
    }
}
