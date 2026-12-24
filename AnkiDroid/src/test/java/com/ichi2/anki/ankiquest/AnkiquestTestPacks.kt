// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

/**
 * Companion packs made in tests: every picture a small PNG of one colour, so a test can tell which
 * pack and pose it was drawn from. No real companion picture is used.
 */
internal object AnkiquestTestPacks {
    /** Every picture's edge, in pixels. */
    const val EDGE = 8

    /** The edge of a real pack's pictures, for tests about layout. */
    private const val FULL_EDGE = 1024

    /** The core poses every pack has. */
    val core: List<String> = AnkiquestPose.entries.filter { it.group == AnkiquestPose.Group.CORE }.map { it.id }

    /** A PNG of [edge] pixels filled with the ARGB [colour], with a transparent left column. */
    fun png(
        colour: Int,
        edge: Int = EDGE,
    ): ByteArray {
        val image = BufferedImage(edge, edge, BufferedImage.TYPE_INT_ARGB)
        for (x in 1 until edge) {
            for (y in 0 until edge) {
                image.setRGB(x, y, colour)
            }
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    /**
     * A pack zip of [id] with a picture of [colours] for each pose named there, the core poses
     * included; [shared] maps more names to the file of a name in [colours].
     */
    fun pack(
        id: String,
        colours: Map<String, Int>,
        shared: Map<String, String> = emptyMap(),
        name: String = id.replaceFirstChar { it.uppercase() },
        notice: String? = null,
        edge: Int = EDGE,
    ): ByteArray {
        val poses = colours.keys.associateWith { "$it.png" } + shared.mapValues { (_, to) -> "$to.png" }
        val info =
            JSONObject()
                .put("format", AnkiquestPackFixture.VERSION)
                .put("id", id)
                .put("name", name)
                .put("version", 1)
                .put("licence", "AGPL-3.0-or-later")
                .put("credit", "AnkiQuest")
                .put("notice", notice ?: JSONObject.NULL)
                .put("poses", JSONObject(poses))
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(AnkiquestPackFixture.INDEX))
            zip.write(info.toString().toByteArray())
            for ((pose, colour) in colours) {
                zip.putNextEntry(ZipEntry("$pose.png"))
                zip.write(png(colour, edge))
            }
        }
        return out.toByteArray()
    }

    /** [colour] for every core pose, then [extra]. */
    fun colours(
        colour: Int,
        extra: Map<String, Int> = emptyMap(),
    ): Map<String, Int> = core.associateWith { colour } + extra

    /** Aki, Ankilope, Bluma (`bluma`) and Anki-tan. */
    private fun official() =
        listOf(
            pack("aki", colours(AKI)),
            pack("ankilope", colours(ANKILOPE)),
            pack("bluma", colours(BLUMA), name = "Bluma"),
            pack("anki_tan", colours(ANKI_TAN), name = "Anki-tan"),
        )

    /** The [official] companions at [FULL_EDGE], each with one picture for every pose. */
    private val fullSize by lazy {
        listOf("aki" to AKI, "ankilope" to ANKILOPE, "bluma" to BLUMA, "anki_tan" to ANKI_TAN).map { (id, colour) ->
            val name = if (id == "anki_tan") "Anki-tan" else id.replaceFirstChar { it.uppercase() }
            pack(id, mapOf("face" to colour), shared = (core - "face").associateWith { "face" }, name = name, edge = FULL_EDGE)
        }
    }

    private fun officialIndex() = index("aki", "ankilope", "bluma", "anki_tan")

    /** Makes the [official] companions the app's; undo with `AnkiquestPacks.use(null)`. */
    fun useOfficial(root: File) = AnkiquestPacks.use(AnkiquestPackFixture.library(root, official(), officialIndex()))

    /** Installs the official companions, at full size, in [context]'s application, as if it had downloaded them. */
    fun installOfficial(context: Context) = AnkiquestPackFixture.install(context, fullSize, officialIndex())

    /** Installs Aki alone with the index of all of them, as a first download that broke off after her. */
    fun installFirst(context: Context) = AnkiquestPackFixture.install(context, fullSize.take(1), officialIndex())

    /** A release index that lists the companions [ids] in their order, with the app's own pose names. */
    private fun index(vararg ids: String): ByteArray {
        val (roots, others) = AnkiquestPose.entries.partition { it.chain().count() == 1 }
        val companions =
            ids.map { id ->
                JSONObject()
                    .put("id", id)
                    .put("name", id)
                    .put("version", 1)
                    .put("file", "pack-$id.zip")
                    .put("size", 1)
                    .put("sha256", "0".repeat(64))
            }
        return JSONObject()
            .put("format", AnkiquestPackFixture.VERSION)
            .put("tag", "art-1")
            .put("version", 1)
            .put("core", JSONArray(roots.map { it.id }))
            .put("fallbacks", JSONObject(others.associate { pose -> pose.id to pose.chain().elementAt(1).id }))
            .put("companions", JSONArray(companions))
            .toString()
            .toByteArray()
    }

    private const val AKI = 0xFFFF8000.toInt()
    private const val ANKILOPE = 0xFFA0522D.toInt()
    private const val BLUMA = 0xFF8000FF.toInt()
    private const val ANKI_TAN = 0xFF0080FF.toInt()

    /** A library in [root] with [packs] installed as downloaded ones. */
    fun library(
        root: File,
        vararg packs: ByteArray,
    ): AnkiquestPackLibrary = AnkiquestPackFixture.library(root, packs.toList())
}
