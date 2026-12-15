// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Process
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// TODO(quest-28): remove once updates from quest-25 are no longer supported.

/**
 * Run with -e quest25Widgets record on quest-25 after placing all four widgets.
 * Keep the test APK installed, upgrade the target in place and run with -e quest25Widgets verify.
 * The default run checks the live provider registry on a fresh install too.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestWidgetUpgradeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext
    private val manager = AppWidgetManager.getInstance(target)

    @Test
    fun widgetRegistrations() {
        val installed =
            manager.installedProviders
                .filter { it.profile == Process.myUserHandle() && it.provider.packageName == target.packageName }
        val snapshot = mutableSetOf<String>()
        val phase = InstrumentationRegistry.getArguments().getString(PHASE)
        for (name in PROVIDERS) {
            val component = ComponentName(target.packageName, "$PACKAGE.$name")
            val matches = installed.filter { it.provider.className.substringAfterLast('.') == name }
            assertEquals(listOf(component), matches.map { it.provider }, name)
            val ids = manager.getAppWidgetIds(component)
            if (phase != null) {
                assertTrue(ids.isNotEmpty(), "Place $name on the launcher before recording the upgrade")
            }
            for (id in ids) {
                val info = assertNotNull(manager.getAppWidgetInfo(id), "$name lost widget $id")
                assertEquals(component, info.provider)
                snapshot.add("$name/$id")
            }
        }

        // A dedicated test preference must survive an in-place upgrade of the target.
        val prefs = target.getSharedPreferences("test.$PHASE", Context.MODE_PRIVATE)
        val key = target.packageName
        when (phase) {
            null -> return
            "record" -> {
                prefs.edit(commit = true) { putStringSet(key, snapshot) }
                assertEquals(snapshot, prefs.getStringSet(key, null))
            }
            "verify" -> assertEquals(assertNotNull(prefs.getStringSet(key, null)).toSet(), snapshot.toSet())
            else -> error("Unknown widget upgrade phase: $phase")
        }
    }

    private companion object {
        const val PHASE = "quest25Widgets"
        const val PACKAGE = AnkiquestQuest25.PACKAGE
        val PROVIDERS =
            listOf(
                "AnkiquestWidget",
                "AnkiquestTransparentWidget",
                "AnkiquestStreakWidget",
                "AnkiquestClearStreakWidget",
            )
    }
}
