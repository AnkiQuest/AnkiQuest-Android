// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.junit.Test
import kotlin.test.assertEquals

/**
 * Checks [AnkiquestPose]'s fallbacks. An installed release's `packs.json` replaces them, so they
 * need not match the latest Art release.
 */
class AnkiquestPoseTest {
    @Test
    fun `every moment picture and launcher icon falls back to a core pose`() {
        for (pose in AnkiquestPose.entries.filter { it.group == AnkiquestPose.Group.PICTURE || it.group == AnkiquestPose.Group.ICON }) {
            assertEquals(AnkiquestPose.Group.CORE, pose.chain().last().group, pose.id)
        }
        assertEquals(
            listOf("place_1", "winner", "happy"),
            AnkiquestPose.PLACE_1
                .chain()
                .map { it.id }
                .toList(),
        )
        assertEquals(
            listOf("icon_frozen", "icon", "face"),
            AnkiquestPose.ICON_FROZEN
                .chain()
                .map { it.id }
                .toList(),
        )
    }

    @Test
    fun `thawing and almost show the frozen and hopeful poses`() {
        // They are moods, not poses (AnkiQuest-Server#45).
        assertEquals(AnkiquestPose.FROZEN, AnkiquestMood.pose(AnkiquestMood.Mood.THAWING, 0))
        assertEquals(AnkiquestPose.HOPEFUL, AnkiquestMood.pose(AnkiquestMood.Mood.ALMOST, 0))
    }
}
