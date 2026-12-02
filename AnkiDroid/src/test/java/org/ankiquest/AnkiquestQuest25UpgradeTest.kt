// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.ComponentName
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import com.ichi2.anki.RobolectricTest
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// TODO(quest-28): remove; quest-25 compatibility, kept for quest-26 and quest-27

/**
 * An install updated from quest-25 (492995ef88) still has widgets, notifications and queued work
 * that name quest-25's components. Each of those names resolves to the component that does the work
 * now. `quest25-upgrade.test.cjs` checks the same names against the manifests and the tag.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestQuest25UpgradeTest : RobolectricTest() {
    private fun old(name: String) = ComponentName(targetContext.packageName, "${AnkiquestQuest25.PACKAGE}.$name")

    @Test
    fun `quest-25's receivers resolve`() {
        for (name in RECEIVERS) {
            val info = targetContext.packageManager.getReceiverInfo(old(name), 0)
            assertEquals("${AnkiquestQuest25.PACKAGE}.$name", info.name, name)
        }
    }

    @Test
    fun `quest-25's activities resolve to the activities that replaced them`() {
        for (name in ACTIVITIES) {
            val info = targetContext.packageManager.getActivityInfo(old(name), 0)
            assertEquals("org.ankiquest.$name", info.targetActivity, name)
        }
    }

    @Test
    fun `widgets are drawn by the providers quest-25 registered`() {
        val providers =
            listOf(AnkiquestWidget::class.java, AnkiquestTransparentWidget::class.java) +
                AnkiquestStreakWidget.Style.entries.map { it.provider }
        for (provider in providers) {
            val declared = AnkiquestQuest25.provider(provider)
            assertTrue(declared.name.startsWith("${AnkiquestQuest25.PACKAGE}."), declared.name)
        }
        assertEquals(AnkiquestWidget.styles.map { it.provider }, AnkiquestWidget.styles.map { AnkiquestQuest25.provider(it.provider) })
    }

    @Test
    fun `work quest-25 queued finds its worker`() {
        for (name in WORKERS) {
            val worker = Class.forName("${AnkiquestQuest25.PACKAGE}.$name")
            assertTrue(ListenableWorker::class.java.isAssignableFrom(worker), name)
            assertEquals(Class.forName("org.ankiquest.$name"), worker.superclass, name)
        }
    }

    @Test
    fun `a cheer quest-25 posted is still a cheer`() {
        val data = AnkiquestReply.data(Intent(AnkiquestQuest25.ACTION_CHEER), "cheer")
        assertTrue(data.getBoolean(AnkiquestReply.EXTRA_REACT, false))
    }

    private companion object {
        val RECEIVERS =
            listOf(
                "AnkiquestReplyReceiver",
                "AnkiquestWidget",
                "AnkiquestWidgetRefreshReceiver",
                "AnkiquestTransparentWidget",
                "AnkiquestStreakWidget",
                "AnkiquestClearStreakWidget",
            )

        /** The main manifest's; the launcher and its icons come with the AnkiQuest build's manifest. */
        val ACTIVITIES =
            listOf(
                "AnkiquestHomeActivity",
                "AnkiquestFriendsActivity",
                "AnkiquestFeedActivity",
                "AnkiquestChallengesActivity",
                "AnkiquestRecordsActivity",
                "AnkiquestHistoryActivity",
                "AnkiquestGalleryActivity",
                "AnkiquestShareActivity",
                "AnkiquestLeaderboardActivity",
                "AnkiquestProfileActivity",
                "AnkiquestCalendarActivity",
                "AnkiquestConquestActivity",
                "AnkiquestChangelogActivity",
                "AnkiquestCountdownsActivity",
                "AnkiquestWidgetConfig",
            )

        val WORKERS = listOf("AnkiquestReplyWorker", "AnkiquestPollWorker")
    }
}
