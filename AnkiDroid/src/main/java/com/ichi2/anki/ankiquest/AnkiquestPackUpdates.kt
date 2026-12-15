// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Keeps the companions' pictures current. The app ships none: the first run downloads them, and
 * one a day looks for a newer Art release.
 */
object AnkiquestPackUpdates {
    private const val NAME = "ankiquestPackUpdates"

    /** Schedules the daily check, which waits for an unmetered network once there are companions to show. */
    fun schedule(context: Context) {
        try {
            val network = if (AnkiquestCompanion.drawn.isEmpty()) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request =
                PeriodicWorkRequestBuilder<AnkiquestPackWorker>(1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        } catch (e: Exception) {
            Timber.w(e, "ankiquest could not schedule the companion updates")
        }
    }

    /** Installs the newest official packs and draws them; throws as [AnkiquestPacks.update] does. Blocking. */
    fun update(context: Context): PackUpdate {
        val result = AnkiquestPacks.update(context)
        if (result is PackUpdate.Updated) {
            AnkiquestPoll.refreshNow(context)
        }
        return result
    }
}

class AnkiquestPackWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        try {
            withContext(Dispatchers.IO) { AnkiquestPackUpdates.update(applicationContext) }
            Result.success()
        } catch (e: PackRefused) {
            // The same release would be refused again; tomorrow's check may find a newer one.
            Timber.w(e, "ankiquest companion packs refused")
            Result.failure()
        } catch (e: IOException) {
            Timber.w(e, "ankiquest companion packs could not be downloaded")
            Result.retry()
        }
}
