// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.provider

import android.content.ContentValues
import android.os.Process
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.CollectionManager
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.FlashCardsContract
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.crashreporting.CrashReportService
import com.ichi2.anki.common.crashreporting.CrashReporter
import com.ichi2.anki.libanki.Utils
import com.ichi2.testutils.EmptyApplication
import com.ichi2.testutils.grantPermissions
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Run on a parallel build to check an authority that differs from the API library's default:
 * `TEST_RELEASE_BUILD=true ./gradlew testFullReleaseUnitTest -PcustomSuffix=a --tests '*CardContentProviderTest'`
 */
@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class CardContentProviderTest : RobolectricTest() {
    private lateinit var provider: CardContentProvider
    private val authority = "${BuildConfig.APPLICATION_ID}.flashcards"
    private val crashReporter = mock<CrashReporter>()
    private lateinit var originalCrashReporter: CrashReporter

    @Before
    fun setUpProvider() {
        CollectionManager.setColForTests(col)
        grantPermissions("${BuildConfig.APPLICATION_ID}.permission.READ_WRITE_DATABASE")
        provider = Robolectric.buildContentProvider(CardContentProvider::class.java).create(authority).get()
        // Release providers require a call from another process, even when the permission is granted.
        ShadowBinder.setCallingPid(Process.myPid() + 1)
        originalCrashReporter = CrashReportService.getReporter()
        CrashReportService.setReporter(crashReporter)
    }

    @After
    fun restoreCrashReporter() {
        CrashReportService.setReporter(originalCrashReporter)
    }

    @Test
    fun `inserted note can be queried through the returned URI`() {
        val values =
            ContentValues().apply {
                put(FlashCardsContract.Note.MID, col.notetypes.basic.id)
                put(FlashCardsContract.Note.FLDS, Utils.joinFields(arrayOf("front", "back")))
            }
        assertInsertReturnsProviderUri("notes", values)
    }

    @Test
    fun `inserted model can be queried through the returned URI`() {
        val values =
            ContentValues().apply {
                put(FlashCardsContract.Model.NAME, "Parallel model")
                put(FlashCardsContract.Model.FIELD_NAMES, Utils.joinFields(arrayOf("Front", "Back")))
                put(FlashCardsContract.Model.NUM_CARDS, 1)
            }
        assertInsertReturnsProviderUri("models", values)
    }

    @Test
    fun `inserted deck can be queried through the returned URI`() {
        val values = ContentValues().apply { put(FlashCardsContract.Deck.DECK_NAME, "Parallel deck") }
        assertInsertReturnsProviderUri("decks", values)
    }

    @Test
    fun `a saved schedule change reports one updated row`() {
        assertEquals(1, updateSchedule(FlashCardsContract.ReviewInfo.EASE, 3))
        assertEquals(1, updateSchedule(FlashCardsContract.ReviewInfo.BURY, 1))
        assertEquals(1, updateSchedule(FlashCardsContract.ReviewInfo.SUSPEND, 1))
        assertEquals(1, answerCount())
    }

    @Test
    fun `a failed answer reports no updated rows`() {
        failCardUpdates()

        assertEquals(0, updateSchedule(FlashCardsContract.ReviewInfo.EASE, 3))
        assertEquals(0, answerCount())
        verifyCrashReport("doInBackgroundAnswerCard")
    }

    /** An app told that nothing was saved could send the same answer again. */
    @Test
    fun `an error after the answer is saved still reports one updated row`() {
        col.db.execute("create trigger lose_card after insert on revlog begin delete from cards where id = new.cid; end")

        assertEquals(1, updateSchedule(FlashCardsContract.ReviewInfo.EASE, 3))
        assertEquals(1, answerCount())
        verifyCrashReport("doInBackgroundAnswerCard")
    }

    @Test
    fun `a failed bury reports no updated rows`() {
        failCardUpdates()

        assertEquals(0, updateSchedule(FlashCardsContract.ReviewInfo.BURY, 1))
        verifyCrashReport("doInBackgroundBurySuspendCard")
    }

    @Test
    fun `a failed suspend reports no updated rows`() {
        failCardUpdates()

        assertEquals(0, updateSchedule(FlashCardsContract.ReviewInfo.SUSPEND, 1))
        verifyCrashReport("doInBackgroundBurySuspendCard")
    }

    /** Changes the schedule of a new card, as a companion app does. */
    private fun updateSchedule(
        column: String,
        value: Int,
    ): Int {
        val values =
            ContentValues().apply {
                put(FlashCardsContract.ReviewInfo.NOTE_ID, addBasicNote().id)
                put(FlashCardsContract.ReviewInfo.CARD_ORD, 0)
                put(column, value)
            }
        return provider.update("content://$authority/schedule".toUri(), values, null, null)
    }

    /** Makes the database refuse every change to an existing card. */
    private fun failCardUpdates() {
        col.db.execute("create trigger fail_card_updates before update on cards begin select raise(abort, 'refused'); end")
    }

    private fun answerCount() = col.db.queryScalar("select count() from revlog")

    private fun verifyCrashReport(origin: String) {
        verify(crashReporter).sendExceptionReport(any<Throwable>(), eq(origin), anyOrNull(), any())
    }

    private fun assertInsertReturnsProviderUri(
        path: String,
        values: ContentValues,
    ) {
        val requestUri = "content://$authority/$path".toUri()
        val insertedUri = assertNotNull(provider.insert(requestUri, values))
        assertEquals(requestUri.authority, insertedUri.authority)
        assertNotNull(provider.query(insertedUri, null, null, null, null)).use { cursor ->
            assertEquals(1, cursor.count)
        }
    }
}
