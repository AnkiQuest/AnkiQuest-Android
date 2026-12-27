// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.appwidget.AppWidgetProvider

// TODO(quest-29): remove all but the widget providers and launcher icons; quest-26 compatibility

/**
 * The names quest-25 registered under the package AnkiQuest's code had then. Placed widgets, launcher
 * icons, notifications already shown and queued work name them, so each still resolves after the move
 * to org.ankiquest: the shim classes in that package, the manifest's old-name entries and these.
 */
object AnkiquestQuest25 {
    /** The package quest-25's components were in. */
    const val PACKAGE = "com.ichi2.anki.ankiquest" // ankiquest-packages: keep

    /** Notification actions quest-25 set; their buttons may still be pressed. */
    const val ACTION_CHEER = "$PACKAGE.CHEER"
    const val ACTION_STOP_DECK_ALERTS = "$PACKAGE.STOP_DECK_ALERTS"

    /**
     * The widget provider the manifest declares for [provider]: its quest-25 name, under which the
     * widgets players placed are registered. Android removes those when the declared name changes.
     */
    fun <T : AppWidgetProvider> provider(provider: Class<out T>): Class<out T> {
        val declared = Class.forName("$PACKAGE.${provider.simpleName}")
        check(provider.isAssignableFrom(declared)) { "${declared.name} does not extend ${provider.name}" }

        // Checked just above; Class.asSubclass cannot keep a projected type.
        @Suppress("UNCHECKED_CAST")
        return declared as Class<out T>
    }
}
