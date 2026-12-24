// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.ichi2.anki.RobolectricTest
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When the companions' pictures are downloaded: at once without any, then daily. */
@RunWith(AndroidJUnit4::class)
class AnkiquestPackUpdatesTest : RobolectricTest() {
    @Before
    fun noPacks() {
        AnkiquestPacks.use(AnkiquestTestPacks.library(File(targetContext.filesDir, "no-packs")))
        val manager = WorkManager.getInstance(targetContext)
        manager.cancelAllWork().result.get()
        manager.pruneWork().result.get()
    }

    @After
    fun reset() {
        AnkiquestPacks.use(null)
    }

    @Test
    fun `without a pack the download starts at once on any network`() {
        AnkiquestPackUpdates.schedule(targetContext)

        val waiting = work()
        assertEquals(NetworkType.CONNECTED, waiting.constraints.requiredNetworkType)
        assertEquals(WorkInfo.State.ENQUEUED, waiting.state)
        assertTrue(waiting.nextScheduleTimeMillis <= System.currentTimeMillis(), "due now, not in a day")
    }

    @Test
    fun `with the packs installed the check waits for an unmetered network`() {
        AnkiquestTestPacks.installOfficial(targetContext)

        AnkiquestPackUpdates.schedule(targetContext)

        assertEquals(NetworkType.UNMETERED, work().constraints.requiredNetworkType)
    }

    @Test
    fun `an unfinished first download goes on over any network`() {
        AnkiquestTestPacks.installFirst(targetContext)

        AnkiquestPackUpdates.schedule(targetContext)

        assertEquals(NetworkType.CONNECTED, work().constraints.requiredNetworkType)
    }

    @Test
    fun `opening the app again keeps the one waiting download`() {
        AnkiquestPackUpdates.schedule(targetContext)
        val waiting = work().id

        AnkiquestPackUpdates.schedule(targetContext)

        assertEquals(waiting, work().id)
    }

    @Test
    fun `a download that fails on the network is tried again`() {
        mockkObject(AnkiquestPackUpdates)
        try {
            every { AnkiquestPackUpdates.update(any()) } throws IOException("offline")
            val worker = TestListenableWorkerBuilder<AnkiquestPackWorker>(targetContext).build()

            assertEquals(ListenableWorker.Result.retry(), runBlocking { worker.doWork() })
        } finally {
            unmockkObject(AnkiquestPackUpdates)
        }
    }

    private fun work(): WorkInfo =
        WorkManager
            .getInstance(targetContext)
            .getWorkInfosForUniqueWork(AnkiquestPackUpdates.NAME)
            .get()
            .single()
}
