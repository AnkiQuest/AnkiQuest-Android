// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.net.HttpURLConnection.HTTP_NOT_FOUND

/**
 * A server's terms of use, which it may ask players to accept (`/terms` and `/api/terms/{user}` in
 * the server's `docs/mobile-api.md`). A server without the capability has none.
 */
object AnkiquestTerms {
    const val FEATURE = "terms"

    /** The page with the terms on [server]. */
    fun page(server: String): String = "${server.trimEnd('/')}/terms"

    /** The version a new player on [server] accepts, or null when it has no terms. */
    internal fun offered(server: String): Int? {
        val request = AnkiquestApi.request("${server.trimEnd('/')}/auth/status".toHttpUrl(), "", AnkiquestLanguage.tag()).build()
        val status =
            try {
                AnkiquestApi.anonymous(request)
            } catch (e: AnkiquestHttpException) {
                if (e.code == HTTP_NOT_FOUND) return null
                throw e
            }
        return version(status, FEATURE)
    }

    /** The version [account]'s player still has to accept, or null when there is none. */
    suspend fun pending(account: HomeAccount): Int? {
        if (account.token.isEmpty() || !AnkiquestCapabilities.has(account, FEATURE)) {
            return null
        }
        val state = AnkiquestApi.call(account, "GET", path(account), token = AnkiquestApi.Token.REQUIRED)
        return if (state.getBoolean("accepted")) null else version(state, "version")
    }

    /** Stores that [account]'s player accepted [version]; one that changed meanwhile is `409`. */
    suspend fun accept(
        account: HomeAccount,
        version: Int,
    ) {
        AnkiquestApi.call(account, "POST", path(account), JSONObject().put("version", version), AnkiquestApi.Token.REQUIRED)
    }

    private fun path(account: HomeAccount) = "api/terms/${account.encodedUser}"

    private fun version(
        answer: JSONObject,
        name: String,
    ): Int? = (answer.opt(name) as? Int)?.takeIf { it > 0 }
}
