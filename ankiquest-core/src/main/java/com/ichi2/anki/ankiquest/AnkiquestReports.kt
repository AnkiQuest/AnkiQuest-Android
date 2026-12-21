// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject

/** The server resolves the selected item. Never copy text, a claimed sender or a picture into the request. */
object AnkiquestReports {
    // A server advertising support cannot bypass the pending disclosure and operator review.
    private const val ENABLED = false
    private const val RECEIPT_LENGTH = 64
    private const val LAST_MS = 253402300799999L // End of year 9999 in UTC.

    enum class Reason(
        val key: String,
    ) {
        SPAM("spam"),
        HARASSMENT("harassment"),
        OTHER("other"),
    }

    class Source private constructor(
        private val kind: String,
        private val reference: Any,
    ) {
        internal fun body(reason: Reason): JSONObject =
            JSONObject()
                .put("source", JSONObject().put(kind, reference))
                .put("reason", reason.key)

        companion object {
            fun profile(
                account: HomeAccount,
                user: String,
            ): Source? = user.takeIf { it.isNotBlank() && it != account.user }?.let { Source("profile", it) }

            fun group(group: AnkiquestSocial.Group): Source? = group.id.takeIf { it > 0 && !group.owner }?.let { Source("group", it) }

            fun notification(
                account: HomeAccount,
                item: AnkiquestFeed.Item,
            ): Source? {
                if (item.id <= 0 || item.sender.isBlank() || item.sender == account.user) {
                    return null
                }
                if (item.kind != "message" && item.kind != "reply" && item.invitation == null) {
                    return null
                }
                return Source("notification", item.id)
            }
        }
    }

    fun available(account: HomeAccount): Boolean =
        ENABLED && account.token.isNotBlank() && AnkiquestCapabilities.has(account, "reports")

    private fun valid(receipt: String): Boolean =
        receipt.length == RECEIPT_LENGTH && receipt.all { it in '0'..'9' || it in 'a'..'f' }

    /** No message, reason or status belongs on the account screen. */
    class Report(
        val receipt: String,
        val submitted: Long,
    )

    suspend fun history(account: HomeAccount): List<Report> {
        check(available(account))
        val answer = AnkiquestApi.call(account, "GET", "api/reports/${account.encodedUser}", token = AnkiquestApi.Token.REQUIRED)
        val rows = answer.getJSONArray("reports")
        val seen = mutableSetOf<String>()
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val receipt = row.opt("receipt") as? String
            check(receipt != null && valid(receipt) && seen.add(receipt))
            val value = row.opt("submitted")
            val submitted =
                if (value is Long) {
                    value
                } else if (value is Int) {
                    value.toLong()
                } else {
                    error("Invalid report date")
                }
            check(submitted in 1..LAST_MS)
            Report(receipt, submitted)
        }
    }

    suspend fun send(
        account: HomeAccount,
        source: Source,
        reason: Reason,
    ): String {
        check(available(account))
        val answer =
            AnkiquestApi.call(
                account,
                "POST",
                "api/reports/${account.encodedUser}",
                source.body(reason),
                AnkiquestApi.Token.REQUIRED,
            )
        val receipt = answer.opt("receipt") as? String
        check(receipt != null && valid(receipt))
        return receipt
    }

    suspend fun withdraw(
        account: HomeAccount,
        receipt: String,
    ) {
        check(available(account))
        require(valid(receipt))
        AnkiquestApi.call(
            account,
            "DELETE",
            "api/reports/${account.encodedUser}/$receipt",
            token = AnkiquestApi.Token.REQUIRED,
        )
    }
}
