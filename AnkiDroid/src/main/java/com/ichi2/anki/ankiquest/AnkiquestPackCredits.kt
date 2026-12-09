// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.core.text.htmlEncode
import com.ichi2.anki.R

/**
 * The credit and licence of every installed companion, as its pack's `companion.json` gives them,
 * for the About screen. Imported packs are a player's own files, so their text is escaped.
 */
internal object AnkiquestPackCredits {
    /** The official companion whose launcher icons every APK compiles. */
    private const val ANKI_TAN = "anki_tan"

    /** One HTML line per companion, with its licence notice under it, each ending in a line break. */
    fun html(context: Context): String {
        // Every APK compiles Anki-tan's launcher icons, so her credit never waits for a pack.
        val ankiTan =
            context.getString(
                R.string.ankiquest_about_anki_tan,
                context.getString(R.string.ankiquest_link_anki_tan),
                context.getString(R.string.ankiquest_link_shigeyuki),
                context.getString(R.string.ankiquest_link_cc_by_sa),
            )
        val packs =
            AnkiquestPacks.library(context).companions().joinToString("") { pack ->
                if (pack.info.id == ANKI_TAN && pack.origin != PackOrigin.IMPORTED) {
                    return@joinToString notice(pack.info) + "<br>"
                }
                lines(pack.info) { name, credit, licence -> context.getString(R.string.ankiquest_about_companion, name, credit, licence) }
            }
        return "$ankiTan<br>$packs"
    }

    /** [info]'s credit line, worded by [line] from its escaped name, credit and licence, then its notice. */
    fun lines(
        info: PackInfo,
        line: (String, String, String) -> String,
    ): String {
        val credit = line(escape(info.name), escape(info.credit), escape(info.licence))
        return "$credit${notice(info)}<br>"
    }

    /** [info]'s licence notice on lines of its own, escaped; empty without one. */
    private fun notice(info: PackInfo): String =
        info.notice
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { "<br>" + escape(it).replace("\n", "<br>") }
            .orEmpty()

    private fun escape(text: String): String = text.htmlEncode()
}
