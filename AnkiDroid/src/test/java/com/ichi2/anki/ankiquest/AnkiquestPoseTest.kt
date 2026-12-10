// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Checks [AnkiquestPose] against the pinned AnkiQuest-Art release's `poses.json`, which the
 * server-data fetch copies into the test resources and the desktop add-on also reads from its
 * pinned release.
 */
class AnkiquestPoseTest {
    private val fixture =
        JSONObject(
            checkNotNull(javaClass.classLoader?.getResource("ankiquest-art/poses.json")) { "missing Art poses" }.readText(),
        )

    @Test
    fun `the core poses and fallbacks are the shared ones`() {
        val core = fixture.getJSONArray("core")
        val expectedCore = (0 until core.length()).map { core.getString(it) }
        assertEquals(expectedCore, AnkiquestPose.entries.filter { it.chain().count() == 1 }.map { it.id })
        assertEquals(expectedCore, AnkiquestPose.entries.filter { it.group == AnkiquestPose.Group.CORE }.map { it.id })

        // Each extension falls back to the fixture's pose, and so does each picture a mood shows.
        val extensions = fixture.getJSONObject("extensions")
        val pictures = fixture.getJSONObject("pictures")
        val expected =
            extensions.keys().asSequence().associateWith { extensions.getString(it) } +
                pictures.keys().asSequence().associateWith { pictures.getString(it) }
        val actual =
            AnkiquestPose.entries
                .filter { it.group == AnkiquestPose.Group.EXTENSION || it.group == AnkiquestPose.Group.PICTURE }
                .mapNotNull { pose ->
                    pose
                        .chain()
                        .drop(1)
                        .firstOrNull()
                        ?.let { pose.id to it.id }
                }.toMap()
        assertEquals(expected, actual)
    }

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
    fun `packs without an index know every pose by name`() {
        val names = PoseNames.builtIn()
        for (pose in AnkiquestPose.entries) {
            assertEquals(pose.chain().map { it.id }.toList(), names.chain(pose.id), pose.id)
        }
    }

    @Test
    fun `thawing and almost show the frozen and hopeful poses`() {
        // They are moods, not poses (AnkiQuest-Server#45).
        assertEquals(AnkiquestPose.FROZEN, AnkiquestMood.pose(AnkiquestMood.Mood.THAWING, 0))
        assertEquals(AnkiquestPose.HOPEFUL, AnkiquestMood.pose(AnkiquestMood.Mood.ALMOST, 0))
    }
}
