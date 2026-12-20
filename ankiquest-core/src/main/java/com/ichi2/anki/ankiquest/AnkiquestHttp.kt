// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/** One connection pool and dispatcher for every AnkiQuest request; callers derive their timeouts with `newBuilder()`. */
object AnkiquestHttp {
    val client: OkHttpClient = OkHttpClient()
}

/** One minute and one hour in milliseconds, beside the day's [DAY_MS] in `AnkiquestDay.kt`. */
const val MINUTE_MS = 60_000L
const val HOUR_MS = 3_600_000L

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

/** [key]'s text, or "" when the JSON holds null for it or leaves it out. */
fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

/** [key]'s positive number, or null when the JSON holds null for it, leaves it out or it is not positive. */
fun JSONObject.positive(key: String): Long? = if (isNull(key)) null else optLong(key).takeIf { it > 0 }
