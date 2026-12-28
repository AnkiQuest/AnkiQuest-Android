// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Context
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.utils.LanguageUtil
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import kotlin.test.assertTrue

/**
 * Hebrew, Indonesian and Tagalog are translated under the codes the app offers, which Google Play
 * accepts: upstream's `values-heb`, `values-ind` and `values-tgl` are left out of release builds.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestLocalesTest : RobolectricTest() {
    private val strings = com.ichi2.anki.common.android.R.string::class.java.fields.map { it.getInt(null) }

    private fun inLocale(tag: String): Context {
        val configuration = Configuration(targetContext.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(tag))
        return targetContext.createConfigurationContext(configuration)
    }

    private fun Context.texts(): List<String?> = strings.map { runCatching { getString(it) }.getOrNull() }

    @Test
    fun `Hebrew, Indonesian and Tagalog are translated`() {
        val english = inLocale("en").texts()
        for (tag in listOf("he", "id", "tl")) {
            assertTrue(tag in LanguageUtil.APP_LANGUAGES.values, "$tag is offered")
            val translated = inLocale(tag).texts().zip(english).count { (text, englishText) -> text != englishText }
            assertTrue(translated > MIN_TRANSLATED, "$translated strings translated in $tag")
        }
    }

    companion object {
        /** Fewer would mean the locale's directory was not found; Tagalog has about 250. */
        private const val MIN_TRANSLATED = 100
    }
}
