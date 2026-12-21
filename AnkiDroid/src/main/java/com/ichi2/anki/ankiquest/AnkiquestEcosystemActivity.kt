// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.ichi2.anki.AnkiActivity
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.App
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Nightly
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Row
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.State
import com.ichi2.anki.ankiquest.AnkiquestEcosystemScreen.Action
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The companion apps: every adopted app in one list of cards, each with what it is for,
 * where it comes from and whether the installed build is the latest nightly. The page checks
 * on open; installs run in [AnkiquestEcosystemInstalls], which keeps a download alive after the
 * page closes. Builds without the GitHub updater offer the releases pages instead.
 */
class AnkiquestEcosystemActivity : AnkiActivity(R.layout.activity_ankiquest_ecosystem) {
    private lateinit var list: LinearLayout
    private lateinit var intro: View
    private lateinit var summary: TextView
    private val rows = LinkedHashMap<String, Row>()
    private val cards = mutableMapOf<String, View>()
    private var round: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (showedActivityFailedScreen(savedInstanceState)) {
            return
        }
        super.onCreate(savedInstanceState)

        findViewById<TextView>(R.id.aq_ecosystem_title).let { ViewCompat.setAccessibilityHeading(it, true) }
        findViewById<ImageButton>(R.id.aq_ecosystem_back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        findViewById<ImageButton>(R.id.aq_ecosystem_refresh).setOnClickListener { check(force = true) }
        val root = findViewById<View>(R.id.aq_ecosystem_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        list = findViewById(R.id.aq_ecosystem_list)
        intro = findViewById(R.id.aq_ecosystem_intro_card)
        summary = findViewById(R.id.aq_ecosystem_summary)
    }

    override fun onResume() {
        super.onResume()
        // Only the first open builds the cards; later resumes keep what each row says and
        // let the round below answer for itself, so a known state never flashes to Checking.
        if (cards.isEmpty()) {
            open()
        }
        check(force = false)
    }

    /** Every card at once, from what is installed right now; the round's answers replace them in place. */
    private fun open() {
        for (app in AnkiquestEcosystem.apps()) {
            val state =
                AnkiquestEcosystemInstalls.installed(this, app)?.let { State.Checking(it) }
                    ?: State.NotInstalled(AnkiquestEcosystemInstalls.cachedNightly(app))
            rows[app.id] = Row(app, state)
            cards[app.id] = card(rows[app.id]!!)
        }
        order()
    }

    /** Reads each app's nightly; a manual refresh spends the requests, a resume does not. */
    private fun check(force: Boolean) {
        round?.cancel()
        round =
            lifecycleScope.launch {
                coroutineScope {
                    AnkiquestEcosystem.apps().map { app -> async { answer(app, force) } }.awaitAll()
                }
                // The cards stay in place while the round runs; the order follows once, at its end.
                order()
            }
    }

    /** One app's check failing leaves its card usable, with the last thing known about it. */
    private suspend fun checked(
        app: App,
        force: Boolean,
    ): State =
        try {
            AnkiquestEcosystemInstalls.state(this, app, force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "ankiquest companion check failed for %s", app.id)
            AnkiquestEcosystemInstalls.installed(this, app)?.let { State.LatestUnknown(it) } ?: State.NotInstalled(null)
        }

    private suspend fun answer(
        app: App,
        force: Boolean,
    ) {
        rows[app.id] = Row(app, checked(app, force))
        bind(cards.getValue(app.id), rows[app.id]!!)
    }

    /** The cards in their order, with the page's summary; the intro card stays above them. */
    private fun order() {
        val ordered = AnkiquestEcosystem.ordered(rows.values.toList())
        list.removeAllViews()
        list.addView(intro)
        for (row in ordered) {
            list.addView(cards.getValue(row.app.id), cardSpace())
        }
        val updates = AnkiquestEcosystem.updates(ordered)
        summary.text = resources.getQuantityString(R.plurals.ankiquest_ecosystem_updates, updates, updates)
        summary.isVisible = updates > 0
    }

    private fun card(row: Row): View =
        layoutInflater
            .inflate(R.layout.item_ankiquest_ecosystem, list, false)
            .also { view ->
                bind(view, row)
                list.addView(view, cardSpace())
            }

    private fun cardSpace() =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(CARD_SPACE)
        }

    private fun bind(
        view: View,
        row: Row,
    ) {
        val app = row.app
        view.findViewById<TextView>(R.id.aq_ecosystem_item_name).text = AnkiquestEcosystem.displayName(app)
        view.findViewById<TextView>(R.id.aq_ecosystem_item_status).text = status(row.state)
        view.findViewById<TextView>(R.id.aq_ecosystem_item_about).setText(AnkiquestEcosystemScreen.about(app))
        view.findViewById<TextView>(R.id.aq_ecosystem_item_needs).text = needs(app)
        val offered = nightly(row.state)?.let { nightlyLine(app, it) }
        val offeredView = view.findViewById<TextView>(R.id.aq_ecosystem_item_nightly)
        offeredView.isVisible = offered != null
        offered?.let { offeredView.text = it }
        val warn = view.findViewById<TextView>(R.id.aq_ecosystem_item_warn)
        val warning = AnkiquestEcosystemScreen.warn(app)
        warn.isVisible = warning != null
        warning?.let { warn.setText(it) }

        // Each app names the project it was adopted from, and links our version's source.
        val upstream = view.findViewById<TextView>(R.id.aq_ecosystem_item_upstream)
        upstream.text = getString(R.string.ankiquest_ecosystem_upstream, app.upstream)
        upstream.setOnClickListener { open(app.upstreamUrl) }
        val fork = view.findViewById<TextView>(R.id.aq_ecosystem_item_fork)
        fork.text = getString(R.string.ankiquest_ecosystem_fork, "AnkiQuest/${app.repository}")
        fork.setOnClickListener { open(app.sourceUrl) }

        val action = AnkiquestEcosystemScreen.action(row.state, AnkiquestUpdater.source())
        val button = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.aq_ecosystem_item_action)
        if (action == null) {
            button.isVisible = false
        } else {
            button.isVisible = true
            button.setText(AnkiquestEcosystemScreen.label(action))
            button.setOnClickListener { act(action, app) }
        }
        val open = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.aq_ecosystem_item_open)
        val launch = AnkiquestEcosystemInstalls.openIntent(this, app)
        open.isVisible = launch != null
        if (launch != null) {
            open.setText(R.string.ankiquest_ecosystem_open)
            open.setOnClickListener { startActivity(launch) }
        }
    }

    private fun act(
        action: Action,
        app: App,
    ) {
        when (action) {
            Action.INSTALL, Action.UPDATE -> AnkiquestEcosystemInstalls.install(this, app)
            Action.RETRY -> recheck(app)
            Action.OPEN_RELEASES -> AnkiquestEcosystemScreen.openReleases(this, app)
        }
    }

    /** Reads the app's nightly again, for a row whose latest is unknown; a round of its own. */
    private fun recheck(app: App) {
        round?.cancel()
        round =
            lifecycleScope.launch {
                answer(app, force = true)
                order()
            }
    }

    /** What each row needs: the thing it cannot work without, and the setting to change. */
    private fun needs(app: App): String {
        val parts =
            listOfNotNull(
                AnkiquestEcosystemScreen.needs(app)?.let { getString(R.string.ankiquest_ecosystem_you_need, getString(it)) },
                AnkiquestEcosystemScreen.setup(app)?.let { getString(R.string.ankiquest_ecosystem_setup, getString(it)) },
            )
        return parts.joinToString("\n")
    }

    /** What the row says under its name: its state, and the installed version and date. */
    private fun status(state: State): String {
        val pieces = mutableListOf(stateLabel(state))
        installed(state)?.let {
            pieces.add(getString(R.string.ankiquest_ecosystem_installed_version, it.versionName ?: "", date(it.updatedAt)))
        }
        return pieces.joinToString(" · ")
    }

    private fun stateLabel(state: State): String =
        when (state) {
            is State.NotInstalled -> getString(R.string.ankiquest_ecosystem_not_installed)
            is State.Checking -> getString(R.string.ankiquest_ecosystem_checking)
            is State.UpToDate -> getString(R.string.ankiquest_ecosystem_up_to_date)
            is State.UpdateAvailable -> getString(R.string.ankiquest_ecosystem_update_available)
            is State.LatestUnknown -> getString(R.string.ankiquest_ecosystem_latest_unknown)
        }

    private fun installed(state: State): AnkiquestEcosystem.Installed? =
        when (state) {
            is State.Checking -> state.installed
            is State.UpToDate -> state.installed
            is State.UpdateAvailable -> state.installed
            is State.LatestUnknown -> state.installed
            is State.NotInstalled -> null
        }

    private fun nightly(state: State): Nightly? =
        when (state) {
            is State.NotInstalled -> state.nightly
            is State.UpToDate -> state.nightly
            is State.UpdateAvailable -> state.nightly
            else -> null
        }

    /** The nightly's build date and the size of the APK this device would download. */
    private fun nightlyLine(
        app: App,
        nightly: Nightly,
    ): String? {
        val asset = AnkiquestEcosystem.asset(nightly, app, Build.SUPPORTED_ABIS.toList()) ?: return null
        val size = getString(R.string.ankiquest_ecosystem_size, (asset.size + HALF_MB) / MB)
        val built = nightly.builtAt?.let(::builtDate)
        return if (built == null) {
            getString(R.string.ankiquest_ecosystem_nightly_undated, size)
        } else {
            getString(R.string.ankiquest_ecosystem_nightly, built, size)
        }
    }

    /** The release's build time, `2026-12-09 19:08 UTC`, as a date in the user's locale; null when it is not that. */
    private fun builtDate(builtAt: String): String? {
        val time =
            runCatching { BUILT_FORMAT.parse(builtAt.removeSuffix(" UTC")) }.getOrNull()
                ?: return null
        return date(time.time)
    }

    private fun date(millis: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM, AnkiquestLanguage.locale()).format(Date(millis))

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "No browser for %s", url)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        fun intent(context: Context): Intent = Intent(context, AnkiquestEcosystemActivity::class.java)

        private const val CARD_SPACE = 10

        private const val MB = 1024 * 1024
        private const val HALF_MB = MB / 2

        // The release uses a fixed UTC timestamp. date() formats it in the player's language.
        private val BUILT_FORMAT =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }
}
