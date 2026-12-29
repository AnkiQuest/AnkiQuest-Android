// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Tests for [AnkiquestLocales] */
class AnkiquestLocalesTest {
    @TempDir
    lateinit var dir: File

    /** Upstream's resource directories, each with one file. */
    private fun upstream(vararg names: String): File {
        val res = File(dir, "res")
        names.forEach { File(res, it).apply { mkdirs() }.resolve("02-strings.xml").writeText(it) }
        return res
    }

    @Test
    fun `three-letter locales move to the codes Android and Play use`() {
        assertEquals("values-in", AnkiquestLocales.directory("values-ind"))
        assertEquals("values-tl", AnkiquestLocales.directory("values-tgl"))
        assertEquals(null, AnkiquestLocales.directory("values-heb"), "values-iw holds Hebrew")
        for (name in listOf("values", "values-iw", "values-fil", "values-zh-rCN", "values-night", "drawable")) {
            assertEquals(name, AnkiquestLocales.directory(name))
        }
    }

    @Test
    fun `the filters keep every locale but the three-letter ones`() {
        val res = upstream("values", "values-de", "values-heb", "values-ind", "values-iw", "values-tgl", "values-zh-rCN", "values-night")
        assertEquals(setOf("de", "in", "iw", "tl", "zh-rCN"), AnkiquestLocales.filters(listOf(res, File(dir, "missing"))))
    }

    @Test
    fun `the copies hold the three-letter directories' files`() {
        val output = File(dir, "out")
        File(output, "values-old").mkdirs()

        AnkiquestLocales.copy(upstream("values", "values-heb", "values-ind", "values-tgl"), output)

        assertEquals(listOf("values-in", "values-tl"), output.list()!!.sorted(), "stale output is removed")
        assertEquals("values-ind", File(output, "values-in/02-strings.xml").readText())
        assertEquals("values-tgl", File(output, "values-tl/02-strings.xml").readText())
    }

    @Test
    fun `upstream's real resources still have the three-letter directories`() {
        val filters = AnkiquestLocales.filters(listOf(File("../common/android/src/main/res")))
        assertTrue(filters.containsAll(listOf("in", "iw", "tl", "fil")), filters.toString())
        assertFalse(filters.any { it in listOf("heb", "ind", "tgl") }, filters.toString())
        for (name in listOf("values-heb", "values-ind", "values-tgl")) {
            assertTrue(File("../common/android/src/main/res/$name").isDirectory, name)
        }
    }
}
