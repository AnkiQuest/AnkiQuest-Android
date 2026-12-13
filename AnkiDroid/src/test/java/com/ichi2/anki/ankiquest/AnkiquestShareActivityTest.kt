// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.createBitmap
import androidx.core.view.allViews
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.ioDispatcher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AnkiquestShareActivityTest : RobolectricTest() {
    private val account = HomeAccount("https://quest.example.test", "hill", "synthetic-token")
    private val link = AnkiquestWins.Link("https://quest.example.test/w/card", "https://quest.example.test/w/card.png", "A win")
    private val answer = CompletableDeferred<AnkiquestWins.Link>()
    private val pictures = StandardTestDispatcher()
    private val prepared = AtomicBoolean(false)
    private var operation: Job? = null

    @Before
    fun prepare() {
        ioDispatcher = pictures
        mockkObject(AnkiquestHomeData, AnkiquestWins, AnkiquestShare, AnkiquestSharing, AnkiquestSocial, HomeAccount.Companion)
        every { HomeAccount.current(any()) } returns account
        coEvery { AnkiquestWins.link(17, account.scope) } coAnswers {
            operation = currentCoroutineContext()[Job]
            answer.await()
        }
        every { AnkiquestShare.linkChooser(any(), any(), any()) } answers {
            prepared.set(true)
            Intent(Intent.ACTION_CHOOSER)
        }
        every { AnkiquestShare.render(any(), any()) } returns createBitmap(1, 1)
        coEvery { AnkiquestSocial.overview(account) } returns
            AnkiquestSocial.Overview(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), true)
    }

    @After
    fun cleanup() {
        ShadowDialog.getLatestDialog()?.dismiss()
        unmockkObject(AnkiquestHomeData, AnkiquestWins, AnkiquestShare, AnkiquestSharing, AnkiquestSocial, HomeAccount.Companion)
    }

    private fun intent() =
        Intent(targetContext, AnkiquestShareActivity::class.java)
            .putExtra(AnkiquestShare.EXTRA_TITLE, "A win")
            .putExtra(AnkiquestShare.EXTRA_BODY, "I reached my goal")
            .putExtra(AnkiquestShare.EXTRA_WIN, 17L)
            .putExtra(AnkiquestShare.EXTRA_SCOPE, account.scope)

    /** Presses "More apps…" on AnkiQuest's share sheet, which goes on to Android's share sheet. */
    private fun moreApps() {
        advanceRobolectricLooperUntil { (ShadowDialog.getLatestDialog() as? BottomSheetDialog)?.isShowing == true }
        ShadowDialog.getLatestDialog()!!.findViewById<View>(R.id.aq_share_more)!!.performClick()
        advanceRobolectricLooper()
    }

    /** Deliver the link, run the mocked picture work, then deliver its result to the activity. */
    private fun preparePicture() {
        answer.complete(link)
        advanceRobolectricLooper()
        pictures.scheduler.runCurrent()
        advanceRobolectricLooper()
    }

    private fun delayLabel(): CompletableDeferred<String?> {
        val answer = CompletableDeferred<String?>()
        coEvery { AnkiquestSharing.winKey(account, 17) } returns "conquered:100"
        coEvery { AnkiquestSharing.conquestLabel(account, 100) } returns null
        coEvery { AnkiquestShare.conqueredCardText(100) } coAnswers {
            operation = currentCoroutineContext()[Job]
            answer.await()
        }
        return answer
    }

    @Test
    fun `a private label arriving after an account switch is never displayed`() {
        val label = delayLabel()
        val controller =
            Robolectric
                .buildActivity(
                    AnkiquestShareActivity::class.java,
                    intent().putExtra(AnkiquestShare.EXTRA_TOPIC, "conquered"),
                ).setup()
        saveControllerForCleanup(controller)
        advanceRobolectricLooperUntil { operation != null }
        every { HomeAccount.current(any()) } returns account.copy(user = "other")
        label.complete("PRIVATE LABEL FROM OLD ACCOUNT")
        advanceRobolectricLooperUntil { operation?.isCompleted == true }
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `a private label arriving after stopping cannot open a dialog`() {
        val label = delayLabel()
        val controller =
            Robolectric
                .buildActivity(
                    AnkiquestShareActivity::class.java,
                    intent().putExtra(AnkiquestShare.EXTRA_TOPIC, "conquered"),
                ).setup()
        saveControllerForCleanup(controller)
        advanceRobolectricLooperUntil { operation != null }
        controller.pause().stop()
        label.complete("PRIVATE LABEL FROM STOPPED SCREEN")
        advanceRobolectricLooperUntil { operation?.isCompleted == true }
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        assertTrue(controller.get().isFinishing)
    }

    private fun prompt(): Pair<AnkiquestShareActivity, AlertDialog> {
        coEvery { AnkiquestSharing.winKey(account, 17) } returns "conquered:100"
        coEvery { AnkiquestSharing.conquestLabel(account, 100) } returns null
        coEvery { AnkiquestShare.conqueredCardText(100) } returns "Private suggestion"
        val controller =
            Robolectric
                .buildActivity(
                    AnkiquestShareActivity::class.java,
                    intent().putExtra(AnkiquestShare.EXTRA_TOPIC, "conquered"),
                ).setup()
        saveControllerForCleanup(controller)
        advanceRobolectricLooperUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        return controller.get() to (ShadowDialog.getLatestDialog() as AlertDialog)
    }

    @Test
    fun `a card suggestion stays private unless its checkbox is chosen`() {
        val (activity, dialog) = prompt()
        val content =
            dialog.window!!
                .decorView.allViews
                .toList()
        assertFalse(content.filterIsInstance<CheckBox>().single().isChecked)
        val field = content.filterIsInstance<EditText>().single()
        assertEquals("Private suggestion", field.text.toString())
        assertFalse(field.isEnabled)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        moreApps()
        preparePicture()
        advanceRobolectricLooperUntil { shadowOf(activity).peekNextStartedActivity() != null }
        coVerify(exactly = 0) { AnkiquestSharing.setConquestLabel(any(), any(), any()) }
        assertEquals(Intent.ACTION_CHOOSER, assertNotNull(shadowOf(activity).nextStartedActivity).action)
    }

    @Test
    fun `a repeated Next cannot cancel or repeat the chosen label save`() {
        val saved = CompletableDeferred<Unit>()
        coEvery { AnkiquestSharing.setConquestLabel(account, 100, "Chosen public label") } coAnswers { saved.await() }
        val (activity, dialog) = prompt()
        val content =
            dialog.window!!
                .decorView.allViews
                .toList()
        content.filterIsInstance<CheckBox>().single().isChecked = true
        content.filterIsInstance<EditText>().single().setText("Chosen public label")
        val next = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        next.performClick()
        next.performClick()
        advanceRobolectricLooper()
        assertFalse(activity.isFinishing, "the second tap must not cancel the first save")
        saved.complete(Unit)
        moreApps()
        preparePicture()
        advanceRobolectricLooperUntil { shadowOf(activity).peekNextStartedActivity() != null }
        coVerify(exactly = 1) { AnkiquestSharing.setConquestLabel(account, 100, "Chosen public label") }
        assertEquals(Intent.ACTION_CHOOSER, assertNotNull(shadowOf(activity).nextStartedActivity).action)
    }

    @Test
    fun `a retained Next cannot save a suggestion into a replacement account`() {
        val (activity, dialog) = prompt()
        val content =
            dialog.window!!
                .decorView.allViews
                .toList()
        content.filterIsInstance<CheckBox>().single().isChecked = true
        val next = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        every { HomeAccount.current(any()) } returns account.copy(user = "other")
        next.performClick()
        advanceRobolectricLooper()
        coVerify(exactly = 0) { AnkiquestSharing.setConquestLabel(any(), any(), any()) }
        assertFalse(dialog.isShowing)
        assertTrue(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `a notification share waits for the activity to resume`() {
        val controller = Robolectric.buildActivity(AnkiquestShareActivity::class.java, intent()).setup()
        saveControllerForCleanup(controller)
        val activity = controller.get()
        moreApps()
        advanceRobolectricLooperUntil { operation != null }
        controller.pause()
        preparePicture()
        assertTrue(prepared.get())
        assertNull(shadowOf(activity).nextStartedActivity, "a background activity must not launch a share sheet")
        controller.resume()
        advanceRobolectricLooperUntil { operation?.isCompleted == true }
        assertEquals(Intent.ACTION_CHOOSER, assertNotNull(shadowOf(activity).nextStartedActivity).action)
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test
    fun `a prepared notification picture is discarded after an account switch`() =
        assertDiscarded {
            preparePicture()
            assertTrue(prepared.get())
            every { HomeAccount.current(any()) } returns account.copy(user = "other")
        }

    @Test
    fun `a notification share is discarded if the account changes before the link arrives`() =
        assertDiscarded { activity ->
            every { HomeAccount.current(any()) } returns account.copy(user = "other")
            preparePicture()
            assertTrue(activity.isFinishing, "the account change closes the share while the activity is still paused")
        }

    private fun assertDiscarded(whilePaused: (AnkiquestShareActivity) -> Unit) {
        val controller = Robolectric.buildActivity(AnkiquestShareActivity::class.java, intent()).setup()
        saveControllerForCleanup(controller)
        val activity = controller.get()
        moreApps()
        advanceRobolectricLooperUntil { operation != null }
        controller.pause()
        whilePaused(activity)
        assertNull(shadowOf(activity).peekNextStartedActivity())
        controller.resume()
        advanceRobolectricLooperUntil { activity.isFinishing }
        assertEquals(activity.getString(R.string.ankiquest_share_account_changed), ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(activity).nextStartedActivity)
        controller.pause().stop().destroy()
    }

    @Test
    fun `a notification's Share opens AnkiQuest's share sheet, and More apps opens Android's`() {
        coEvery { AnkiquestSocial.overview(account) } returns
            AnkiquestSocial.Overview(listOf(AnkiquestSocial.Person("ana", "Ana")), emptyList(), emptyList(), emptyList(), emptyList(), true)
        val controller = Robolectric.buildActivity(AnkiquestShareActivity::class.java, intent()).setup()
        saveControllerForCleanup(controller)
        val activity = controller.get()
        val sheet = assertIs<BottomSheetDialog>(ShadowDialog.getLatestDialog())
        assertTrue(sheet.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity, "nothing leaves the app before a choice")
        assertFalse(prepared.get())

        sheet.findViewById<View>(R.id.aq_share_more)!!.performClick()
        preparePicture()
        assertTrue(prepared.get())
        advanceRobolectricLooperUntil { operation?.isCompleted == true }
        assertEquals(Intent.ACTION_CHOOSER, assertNotNull(shadowOf(activity).nextStartedActivity).action)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `closing AnkiQuest's share sheet closes the share screen`() {
        val controller = Robolectric.buildActivity(AnkiquestShareActivity::class.java, intent()).setup()
        saveControllerForCleanup(controller)
        assertIs<BottomSheetDialog>(ShadowDialog.getLatestDialog()).cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun `weekly places and notices wait for the same recipient picker`() {
        coEvery { AnkiquestSocial.overview(account) } returns
            AnkiquestSocial.Overview(listOf(AnkiquestSocial.Person("ana", "Ana")), emptyList(), emptyList(), emptyList(), emptyList(), true)
        coEvery { AnkiquestSharing.send(account, any(), AnkiquestSharing.Audience.Circle, null) } returns AnkiquestSharing.Sent(1, 17, null)
        val places =
            intent().apply {
                removeExtra(AnkiquestShare.EXTRA_WIN)
                putExtra(AnkiquestShare.EXTRA_PLACE, 2)
            }
        val notice =
            intent().apply {
                removeExtra(AnkiquestShare.EXTRA_WIN)
                putExtra(AnkiquestShare.EXTRA_NOTIFICATION, 42L)
            }
        val cases =
            listOf(
                places to AnkiquestSharing.MomentRef.Place(2),
                notice to AnkiquestSharing.MomentRef.Notification(42),
            )
        for ((launch, reference) in cases) {
            val controller = Robolectric.buildActivity(AnkiquestShareActivity::class.java, launch).setup()
            try {
                val host = controller.get()
                val sheet = assertIs<BottomSheetDialog>(ShadowDialog.getLatestDialog())
                coVerify(exactly = 0) { AnkiquestSharing.send(account, reference, any(), any()) }
                assertNull(shadowOf(host).nextStartedActivity)
                val everyone = host.getString(R.string.ankiquest_share_all_friends)
                val content = sheet.window!!.decorView
                advanceRobolectricLooperUntil { content.allViews.any { it is TextView && it.text.toString() == everyone } }
                content.allViews.first { it is TextView && it.text.toString() == everyone }.performClick()
                sheet.findViewById<View>(R.id.aq_share_send)!!.performClick()
                advanceRobolectricLooperUntil { !sheet.isShowing && host.isFinishing }
                coVerify(exactly = 1) { AnkiquestSharing.send(account, reference, AnkiquestSharing.Audience.Circle, null) }
            } finally {
                controller.close()
            }
        }
    }
}
