// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest.shige

import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals

/** The add-on's rules that Shige's Leaderboard client copies: days, grades, streak text and the wire format. */
class ShigeRulesTest {
    @Test
    fun `the leaderboard day starts at the new day hour`() {
        assertEquals(LocalDateTime.of(2026, 12, 4, 4, 0), dayStart(LocalDateTime.of(2026, 12, 5, 3, 59), 4))
        assertEquals(LocalDateTime.of(2026, 12, 5, 4, 0), dayStart(LocalDateTime.of(2026, 12, 5, 4, 0), 4))
    }

    @Test
    fun `small boards grade each place in tens`() {
        assertEquals(10 to "A+", grade(1, 5))
        assertEquals(30 to "B+", grade(3, 5))
    }

    @Test
    fun `large boards grade by fifths and sixths`() {
        assertEquals(10 to "A+", grade(1, 100))
        assertEquals(20 to "A", grade(15, 100))
        assertEquals(30 to "B+", grade(30, 100))
        assertEquals(90 to "E", grade(85, 100))
        assertEquals(100 to "F", grade(100, 100))
    }

    @Test
    fun `streaks are written as the add-on writes them`() {
        assertEquals("0", streakText(0))
        assertEquals("🌱 5d", streakText(5))
        assertEquals("🌱 7d🎉", streakText(7))
        assertEquals("🌳 1m 9d (40d)", streakText(40))
        assertEquals("🌳 1y 0d (365d)🍰", streakText(365))
    }

    @Test
    fun `replies are unpacked by their bytes`() {
        val board = "[[\"name\"]]"
        assertEquals(board, ShigeServer.decode(board.toByteArray()))
        assertEquals(board, ShigeServer.decode(packed(board) { DeflaterOutputStream(it) }))
        assertEquals(board, ShigeServer.decode(packed(board) { GZIPOutputStream(it) }))
    }

    @Test
    fun `numbers and times are sent as the add-on sends them`() {
        assertEquals("2.0", decimal(2.04))
        assertEquals("2026-12-05 01:02:03.004000", timestamp(LocalDateTime.of(2026, 12, 5, 1, 2, 3, 4_000_000)))
    }

    private fun packed(
        text: String,
        stream: (ByteArrayOutputStream) -> java.io.OutputStream,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        stream(out).use { it.write(text.toByteArray()) }
        return out.toByteArray()
    }
}
