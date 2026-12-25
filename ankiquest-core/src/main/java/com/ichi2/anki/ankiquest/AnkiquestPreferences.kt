// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

/**
 * Every AnkiQuest preference key starts with `ankiquest`. They hold the account, the server
 * address and account-scoped caches, so none of them goes into crash reports or analytics.
 */
object AnkiquestPreferences {
    /** The server address. */
    const val PREF_URL = "ankiquestUrl"

    /** The player's name on the server. */
    const val PREF_USER = "ankiquestUser"

    /**
     * Where versions before [AnkiquestSessions] kept this device's token. Android backed it up, so a
     * token found here is only ever removed, never used.
     */
    const val PREF_TOKEN = "ankiquestToken"

    /** Changes with every sign-in and sign-out, so listeners hear of a new token without seeing it. */
    const val PREF_SESSION = "ankiquestSession"

    /** The signed-in server and player, hashed without the token. Empty means an explicit sign-out. */
    const val PREF_SESSION_ACCOUNT = "ankiquestSessionAccount"

    /** The preferences whose change can mean another account or another sign-in. */
    val IDENTITY = setOf(PREF_URL, PREF_USER, PREF_TOKEN, PREF_SESSION, PREF_SESSION_ACCOUNT)

    /** Account that owns the active private settings and the settings saved for other accounts. */
    const val PRIVATE_OWNER = "ankiquestPrivateOwner"
    const val PRIVATE_ACCOUNTS = "ankiquestPrivateAccounts"

    /** Whether the recap shows after studying. */
    const val PREF_SESSION_SUMMARY = "ankiquestSessionSummary"

    /** Whether finishing a deck asks to tell friends. */
    const val PREF_ASK_DECK_SHARE = "ankiquestAskToShareDecks"

    /** The namespace as a regular expression, the form ACRA's exclusion list takes. */
    const val NAMESPACE = "(?i)ankiquest.*"

    private val namespace = Regex(NAMESPACE)

    /** Whether [key] is an AnkiQuest preference. */
    fun owns(key: String): Boolean = namespace.matches(key)
}
