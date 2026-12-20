// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a finished APK reaches Android's installer when the download ends while no screen of
 * the app is in front: it waits, told by a notification, and opens when the app comes back.
 * The updater and the companion apps share this.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestApkHandoffTest : RobolectricTest() {
    private val application get() = shadowOf(RuntimeEnvironment.getApplication())

    @Before
    fun prepare() {
        AnkiquestApkHandoff.reset()
        setupNotificationChannels(targetContext)
        // FileProvider knows no Robolectric cache folder, so the installer intent is stubbed.
        mockkConstructor(ApkDownload::class)
        every { anyConstructed<ApkDownload>().installIntent(any()) } returns
            Intent(ACTION_INSTALL)
                .setDataAndType(apkUri(), APK_MIME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @After
    fun stop() {
        unmockkConstructor(ApkDownload::class)
    }

    @Test
    fun `the installer opens while the app is in front`() {
        away()

        AnkiquestApkHandoff.open(null, targetContext, ApkDownload(targetContext, APK))

        assertEquals(ACTION_INSTALL, application.nextStartedActivity?.action)
    }

    @Test
    fun `a download that ends away waits and opens when the app returns`() {
        val apk = ApkDownload(targetContext, APK).apply { file.writeText("apk") }

        away()
        AnkiquestApkHandoff.keep(targetContext, apk, NAME, READY)

        // Nothing opens from the background; the notification says the APK is ready.
        assertNull(application.nextStartedActivity, "the installer does not open from the background")
        val shown = notification()
        assertEquals(NAME, shown?.title())
        assertEquals(READY, shown?.text())
        val target = shadowOf(requireNotNull(shown?.contentIntent)).savedIntent
        assertEquals(AnkiquestApkHandoffActivity::class.java.name, target.component?.className)
        assertEquals(targetContext.packageName, target.component?.packageName)
        assertEquals(apkUri(), target.data)
        assertEquals(0, target.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)

        returned()
        assertEquals(ACTION_INSTALL, application.nextStartedActivity?.action, "the kept APK opens on return")
        assertNull(notification(), "the notification is gone once the installer opened")
    }

    @Test
    fun `a download that ended away keeps its APK for the return`() {
        val apk = ApkDownload(targetContext, APK).apply { file.writeText("apk") }

        away()
        AnkiquestApkHandoff.keep(targetContext, apk, NAME, READY)
        apk.delete()

        returned()
        assertNull(application.nextStartedActivity, "nothing opens for an APK that is no longer there")
        assertNull(notification())
    }

    @Test
    fun `a failure is told only while the app is away`() {
        away()
        AnkiquestApkHandoff.tellAway(targetContext, NAME, FAILED, Intent(Intent.ACTION_VIEW, RELEASES_URL.toUri()))

        assertEquals(FAILED, notification()?.text())
        val target = shadowOf(requireNotNull(notification()?.contentIntent)).savedIntent
        assertEquals(AnkiquestApkHandoffActivity::class.java.name, target.component?.className)
        assertEquals(RELEASES_URL.toUri(), target.data)

        returned()
        AnkiquestApkHandoff.tellAway(targetContext, NAME, FAILED, Intent(Intent.ACTION_VIEW, RELEASES_URL.toUri()))
        assertEquals(FAILED, notification()?.text(), "nothing more is posted while the app is in front")
    }

    @Test
    fun `tapping the download opens the installer only once`() {
        val apk = ApkDownload(targetContext, APK).apply { file.writeText("apk") }
        var taken = 0
        away()
        AnkiquestApkHandoff.keep(targetContext, apk, NAME, READY) { taken++ }

        val target = shadowOf(requireNotNull(notification()?.contentIntent)).savedIntent
        val controller = Robolectric.buildActivity(AnkiquestApkHandoffActivity::class.java, target)
        saveControllerForCleanup(controller)
        controller.create()
        assertTrue(controller.get().isFinishing)

        val opened = application.nextStartedActivity
        assertEquals(apkUri(), opened?.data)
        assertEquals(APK_MIME, opened?.type)
        assertTrue(opened!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(1, taken)

        returned()
        assertNull(application.nextStartedActivity)
        assertEquals(1, taken)
    }

    @Test
    fun `a different content provider is never opened`() {
        val target =
            Intent(targetContext, AnkiquestApkHandoffActivity::class.java)
                .setDataAndType("content://other.provider/test.apk".toUri(), APK_MIME)
        val controller = Robolectric.buildActivity(AnkiquestApkHandoffActivity::class.java, target)
        saveControllerForCleanup(controller)
        controller.create()
        assertTrue(controller.get().isFinishing)
        assertNull(application.nextStartedActivity)
    }

    @Test
    fun `a notification does not dispatch during backup recovery`() {
        val target =
            Intent(targetContext, AnkiquestApkHandoffActivity::class.java)
                .setDataAndType(apkUri(), APK_MIME)
        AnkiDroidApp.simulateRestoreFromBackup()

        val controller = Robolectric.buildActivity(AnkiquestApkHandoffActivity::class.java, target)
        saveControllerForCleanup(controller)
        controller.create()

        assertTrue(controller.get().isFinishing)
        assertNull(application.nextStartedActivity)
    }

    private fun apkUri(): Uri = "content://${AnkiquestGallery.authority(targetContext)}/test.apk".toUri()

    private fun notification(): Notification? =
        targetContext
            .getSystemService<NotificationManager>()
            ?.let { manager -> shadowOf(manager).getNotification(NotificationId.ANKIQUEST_UPDATE_DONE) }

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** No screen of the app in front, as when the download ends in the background. */
    private fun away() {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertTrue(!AnkiquestApkHandoff.inFront())
    }

    /** Any screen of the app back in front. */
    private fun returned() {
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    private companion object {
        const val APK = "handoff-test.apk"
        const val ACTION_INSTALL = Intent.ACTION_VIEW
        const val RELEASES_URL = "https://github.com/AnkiQuest/AnkiQuest-Android/releases"
        const val NAME = "Hoshi"
        const val READY = "ready"
        const val FAILED = "failed"
    }
}
