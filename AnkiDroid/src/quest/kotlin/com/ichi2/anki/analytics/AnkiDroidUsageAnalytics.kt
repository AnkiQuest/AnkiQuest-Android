// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.analytics

import android.app.Application
import android.content.Context
import com.ichi2.anki.common.analytics.AnalyticsEvent
import com.ichi2.anki.common.analytics.UsageAnalytics

/** Branded builds never read an old opt-in, create an identifier or register a reporter. */
internal object AnkiDroidUsageAnalytics : UsageAnalytics {
    const val PREF_ANALYTICS_OPTIN = UsageAnalytics.PREF_ANALYTICS_OPTIN
    val reportablePreferences: Set<String> = emptySet()

    var isEnabled: Boolean
        get() = false
        set(_) = Unit

    fun initialize(context: Context) = Unit

    fun reinitialize(context: Context) = Unit

    internal suspend fun rebuild(context: Context) = Unit

    fun setDevMode(context: Context) = Unit

    override fun send(event: AnalyticsEvent) = Unit

    override fun sendAnalyticsScreenView(screenName: String) = Unit

    override fun sendAnalyticsException(
        t: Throwable,
        fatal: Boolean,
    ) = Unit

    fun sendAnalyticsException(
        description: String,
        fatal: Boolean,
    ) = Unit
}

context(application: Application)
fun initializeAnalytics() = Unit
