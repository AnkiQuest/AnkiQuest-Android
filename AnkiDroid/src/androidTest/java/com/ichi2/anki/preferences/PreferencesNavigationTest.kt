// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: Copyright (c) 2025 Amit Bisht <iamitsbisht07@gmail.com>

package com.ichi2.anki.preferences

import android.content.Context
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.contrib.DrawerActions
import androidx.test.espresso.contrib.RecyclerViewActions.actionOnItem
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.hasFocus
import androidx.test.espresso.matcher.ViewMatchers.hasMinimumChildCount
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withResourceName
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.CommonString
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.IntentHandler
import com.ichi2.anki.R
import com.ichi2.anki.testutil.GrantStoragePermission
import com.ichi2.anki.testutil.SeenGreetingRule
import com.ichi2.anki.testutil.awaitResumedActivity
import com.ichi2.anki.testutil.closeGetStartedScreenIfExists
import com.ichi2.anki.testutil.grantPermissions
import com.ichi2.anki.testutil.waitUntil
import com.ichi2.anki.utils.isWindowCompact
import org.hamcrest.Matchers.allOf
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreferencesNavigationTest {
    @get:Rule
    val seenGreeting: TestRule = SeenGreetingRule()

    @get:Rule
    val runtimePermissionRule = grantPermissions(GrantStoragePermission.storagePermission)

    /**
     * Verifies navigation behavior when the search bar is tapped.
     * - When the user searches for something using the search bar,the search view should close upon pressing the back button.
     * - The back button should not close the entire preferences activity.
     */
    @Test
    fun testOnCompactMode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.resources.isWindowCompact())
        ActivityScenario.launch(IntentHandler::class.java)
        closeGetStartedScreenIfExists()
        openSettings()
        onView(withId(com.bytehamster.lib.preferencesearch.R.id.search)).perform(click())
        onView(allOf(withId(com.bytehamster.lib.preferencesearch.R.id.search), hasFocus())).perform(typeText("Controls"))
        // Checking the list of Settings Categories are displayed on the basis of our search "Controls"
        onView(allOf(withResourceName("list"), isAssignableFrom(RecyclerView::class.java))).check(
            matches(
                hasMinimumChildCount(1),
            ),
        )
        pressBack()
        onView(withId(R.id.settings_container)).check(matches(isDisplayed()))
    }

    /**
     * Verifies navigation behavior when multiple menus are opened.
     * - Even after opening multiple menus, pressing the back button should
     * close the preference activity instead of navigating back through the previously opened menus.
     */
    @Test
    fun testOnNonCompactMode() {
        fun isTablet(context: Context): Boolean = context.resources.configuration.smallestScreenWidthDp >= 600

        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(isTablet(context))
        ActivityScenario.launch(IntentHandler::class.java)
        closeGetStartedScreenIfExists()
        openSettings()
        onView(withId(com.bytehamster.lib.preferencesearch.R.id.search)).perform(click())
        val search = onView(allOf(withId(com.bytehamster.lib.preferencesearch.R.id.search), hasFocus()))
        search.perform(typeText("Card")).check(matches(withText("Card")))
        val results = onView(withId(com.bytehamster.lib.preferencesearch.R.id.list))
        // Distinguish an empty search from results lost when the tablet keyboard closes.
        var state = "waiting for the search list"
        waitUntil(message = { "Card search did not display any settings ($state)" }) {
            var ready = false
            results.check { view, missing ->
                if (missing != null) {
                    throw missing
                }
                check(view is RecyclerView)
                state = "visibility=${view.visibility}, rows=${view.adapter?.itemCount}, children=${view.childCount}"
                ready = isDisplayed().matches(view) && view.childCount > 0
            }
            ready
        }
        search.perform(closeSoftKeyboard())
        results.check(matches(isDisplayed()))
        results.perform(actionOnItem<RecyclerView.ViewHolder>(hasDescendant(withText(CommonString.card_zoom)), click()))
        onView(withId(R.id.settings_container)).check(matches(isDisplayed()))
        onView(withText(CommonString.notification_pref)).perform(click())
        pressBack()
        awaitResumedActivity<DeckPicker>()
    }

    /** Opens [PreferencesActivity] via the navigation drawer. */
    private fun openSettings() {
        onView(withId(R.id.drawer_layout)).perform(DrawerActions.open())
        onView(withId(R.id.nav_settings)).perform(click())
        awaitResumedActivity<PreferencesActivity>()
    }
}
