// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.provider

import android.database.Cursor
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.FlashCardsContract
import com.ichi2.anki.RobolectricTest
import com.ichi2.testutils.grantPermissions
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The caller's SQL reaches the `notes` table and nothing else in the collection. */
@RunWith(AndroidJUnit4::class)
class CardContentProviderSqlTest : RobolectricTest() {
    private lateinit var provider: CardContentProvider

    @Before
    fun createProvider() {
        grantPermissions(FlashCardsContract.getPermission(BuildConfig.APPLICATION_ID))
        provider =
            Robolectric
                .buildContentProvider(CardContentProvider::class.java)
                .create(FlashCardsContract.getAuthority(BuildConfig.APPLICATION_ID))
                .get()
    }

    @Test
    fun `a selection cannot read another table`() {
        addBasicNote("front", "back")
        for (selection in OTHER_TABLES) {
            assertFailsWith<SecurityException>(selection) { query("notes_v2", selection = selection) }
        }
    }

    @Test
    fun `a sort order cannot read another table on any notes endpoint`() {
        val note = addBasicNote("front", "back")
        for (path in listOf("notes_v2", "notes", "notes/${note.id}")) {
            for (order in OTHER_TABLES) {
                assertFailsWith<SecurityException>("$path: $order") { query(path, order = order) }
            }
        }
    }

    @Test
    fun `ordinary clauses still work`() {
        val first = addBasicNote("select", "it's")
        val second = addBasicNote("in revlog", "back")
        val ids = listOf(first.id, second.id)

        assertEquals(ids, query("notes_v2", order = "id ASC").ids())
        assertEquals(ids.take(1), query("notes_v2", order = "id LIMIT 1").ids())
        assertEquals(ids, query("notes_v2", "id IN (${ids.joinToString()})", order = "_id").ids())
        assertEquals(ids, query("notes_v2", "mid not in(0) AND (id = ? OR id = ?)", ids.map { "$it" }, "id").ids())
        assertEquals(ids.take(1), query("notes_v2", "sfld = 'select'").ids())
        assertEquals(ids.drop(1), query("notes_v2", "flds LIKE '%in revlog%' AND flds NOT LIKE '%it''s%'").ids())
        assertEquals(ids.reversed(), query("notes", order = "id desc").ids())
    }

    private fun query(
        path: String,
        selection: String? = null,
        args: List<String>? = null,
        order: String? = null,
    ): Cursor? =
        provider.query(
            uri = "content://${FlashCardsContract.getAuthority(BuildConfig.APPLICATION_ID)}/$path".toUri(),
            projection = arrayOf(FlashCardsContract.Note._ID),
            selection = selection,
            selectionArgs = args?.toTypedArray(),
            order = order,
        )

    private fun Cursor?.ids(): List<Long> =
        checkNotNull(this).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getLong(0) else null }.toList() }

    companion object {
        /** Each names another table, or hides text from a check that does not read SQL as SQLite does. */
        private val OTHER_TABLES =
            listOf(
                "0 UNION SELECT id FROM revlog",
                "id IN (select cid FROM revlog)",
                "EXISTS(SELECT 1 FROM col)",
                "(1, 2, 3, 4, 5, 6, 7, 8, 9) IN revlog",
                "(1, 2, 3, 4, 5, 6, 7, 8, 9) not in main.revlog",
                "(1, 2, 3, 4, 5, 6, 7, 8, 9) IN \"revlog\"",
                "(1, 2, 3, 4, 5, 6, 7, 8, 9) IN [revlog]",
                "?1in revlog",
                "id IN/**/revlog",
                "id IN -- (\n revlog",
                "/* ' */ EXISTS(SELECT 1 FROM col) /* ' */",
                "id = 'a' OR \"'\" = (SELECT 1) OR \"'\" = ''",
                "id = 'unclosed",
                "1; SELECT 1",
            )
    }
}
