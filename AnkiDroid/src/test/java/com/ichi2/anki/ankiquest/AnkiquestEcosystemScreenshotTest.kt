// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import android.graphics.Rect
import android.widget.LinearLayout
import android.widget.TextView
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.App
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Asset
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Installed
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Nightly
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.State
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import kotlin.math.ceil
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The page with one fixed answer per app, covering every state: an update, up to date, an
 * unknown latest, a check under way, and two absent apps, one with a nightly on record.
 * The capture uses a window as tall as the page, so every app is visible; light and dark
 * come from the theme parameter.
 */
class AnkiquestEcosystemScreenshotTest : ScreenshotTest() {
    private val installed = Installed("1.2", 1_767_225_200_000, "c3".padEnd(64, '0'))
    private var controller: ActivityController<AnkiquestEcosystemActivity>? = null

    /** One state per app, in catalog order: update, current, unknown, checking, absent, absent, update. */
    private val states: Map<String, State> =
        AnkiquestEcosystem.apps().associate { app ->
            val nightly = nightly(app)
            val state =
                when (app.id) {
                    "hoshi" -> State.UpdateAvailable(nightly, installed)
                    "microreview" -> State.UpToDate(nightly, installed)
                    "ankiblock" -> State.LatestUnknown(installed)
                    "wear" -> State.Checking(installed)
                    "garmanki" -> State.NotInstalled(nightly)
                    "ankiconnect" -> State.NotInstalled(null)
                    else -> State.UpdateAvailable(nightly, installed)
                }
            app.id to state
        }

    /** The app's own nightly, with the assets its release names and the size this device downloads. */
    private fun nightly(app: App) =
        Nightly(
            assets =
                listOf(
                    Asset("${app.apkPrefix}arm64-v8a.apk", "https://example.test/arm64.apk", 3_500_000, "a1".padEnd(64, '0')),
                    Asset("${app.apkPrefix}universal.apk", "https://example.test/universal.apk", 4_200_000, "b2".padEnd(64, '0')),
                ),
            builtAt = "2026-12-09 19:08 UTC",
        )

    @Before
    fun fixAnswers() {
        mockkObject(AnkiquestEcosystemInstalls, AnkiquestUpdater)
        every { AnkiquestEcosystemInstalls.installed(any(), any()) } returns null
        every { AnkiquestEcosystemInstalls.cachedNightly(any()) } returns null
        coEvery { AnkiquestEcosystemInstalls.state(any(), any(), any()) } answers { states.getValue(secondArg<App>().id) }
        // The apps with a settled install open; nothing else does.
        every { AnkiquestEcosystemInstalls.openIntent(any(), any()) } answers {
            if (secondArg<App>().id in setOf("hoshi", "microreview", "ankiblock", "mcp")) Intent() else null
        }
        every { AnkiquestUpdater.source() } returns AnkiquestUpdater.Source.GITHUB
    }

    @After
    fun cleanup() {
        unmockkObject(AnkiquestEcosystemInstalls, AnkiquestUpdater)
    }

    @Test
    fun ecosystem() {
        val device = RuntimeEnvironment.getQualifiers()
        try {
            // Measure the page in a very tall window, then lay it out at exactly its height.
            var height = 0
            atHeight(TALL_SCREEN) { height = pageHeight(it) }
            closePage()
            atHeight(height) { activity ->
                captureScreen("ecosystem")
                checkPage(activity)
            }
        } finally {
            closePage()
            RuntimeEnvironment.setQualifiers(device)
        }
    }

    /** What the page must show: the updates first, every state's row, and the summary of updates. */
    private fun checkPage(activity: AnkiquestEcosystemActivity) {
        val list = activity.findViewById<LinearLayout>(R.id.aq_ecosystem_list)
        assertEquals(1 + AnkiquestEcosystem.apps().size, list.childCount, "the intro card and every app's row")
        val shown = (1 until list.childCount).map { index -> rowName(list, index) }
        assertEquals(listOf("hoshi", "mcp", "microreview", "ankiblock", "wear", "garmanki", "ankiconnect"), shown)

        assertEquals(
            targetContext.resources.getQuantityString(R.plurals.ankiquest_ecosystem_updates, 2, 2),
            activity.findViewById<TextView>(R.id.aq_ecosystem_summary).text.toString(),
        )
        assertTrue(
            status(list, 1).startsWith(targetContext.getString(R.string.ankiquest_ecosystem_update_available)),
            "the first row is an update",
        )
        assertTrue(status(list, 3).startsWith(targetContext.getString(R.string.ankiquest_ecosystem_up_to_date)))
        assertTrue(status(list, 5).startsWith(targetContext.getString(R.string.ankiquest_ecosystem_checking)))

        // The full page fits: every card is fully on screen.
        for (index in 1 until list.childCount) {
            val card = list.getChildAt(index)
            val bounds = Rect()
            assertTrue(card.getGlobalVisibleRect(bounds), "every card is on screen")
            assertEquals(card.width, bounds.width(), "no card is cut off")
            assertEquals(card.height, bounds.height(), "no card is cut off")
        }
    }

    /** Launches the page at a screen height of [dp] and runs [check] on it. */
    private fun atHeight(
        dp: Int,
        check: (AnkiquestEcosystemActivity) -> Unit,
    ) {
        screenHeight(dp)
        controller =
            startActivityControllerNormallyOpenCollectionWithIntent(
                AnkiquestEcosystemActivity::class.java,
                AnkiquestEcosystemActivity.intent(targetContext),
            )
        advanceRobolectricLooper()
        check(controller!!.get())
    }

    /** Closes the page, so a launch at another height is the only window there is. */
    private fun closePage() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    /** The height showing the whole page, as laid out now. */
    private fun pageHeight(activity: AnkiquestEcosystemActivity): Int {
        val list = activity.findViewById<LinearLayout>(R.id.aq_ecosystem_list)
        val top = IntArray(2).also { list.getLocationOnScreen(it) }[1]
        val bottom = top + list.getChildAt(list.childCount - 1).bottom + list.paddingBottom
        return ceil(bottom / resources.displayMetrics.density).toInt() + 1
    }

    /** Replaces the device's height with [dp], keeping every other qualifier (ScreenSize's way). */
    private fun screenHeight(dp: Int) {
        val qualifiers =
            RuntimeEnvironment.getQualifiers().split("-").mapNotNull { qualifier ->
                when {
                    qualifier.matches(Regex("h\\d+dp")) -> "h${dp}dp"
                    qualifier == "port" || qualifier == "land" -> null
                    else -> qualifier
                }
            }
        RuntimeEnvironment.setQualifiers(qualifiers.joinToString("-"))
    }

    /** The row's app id, through the name the page shows it under. */
    private fun rowName(
        list: LinearLayout,
        index: Int,
    ): String {
        val name = row(list, index).findViewById<TextView>(R.id.aq_ecosystem_item_name).text
        return AnkiquestEcosystem.apps().first { AnkiquestEcosystem.displayName(it) == name }.id
    }

    private fun status(
        list: LinearLayout,
        index: Int,
    ): String = row(list, index).findViewById<TextView>(R.id.aq_ecosystem_item_status).text.toString()

    private fun row(
        list: LinearLayout,
        index: Int,
    ) = list.getChildAt(index)

    private companion object {
        /** Tall enough to lay the whole page out without scrolling. */
        const val TALL_SCREEN = 10000
    }
}
