// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Keeps the companions' pictures current. The app ships none: the first open downloads them, and
 * one check a day looks for a newer Art release.
 */
object AnkiquestPackUpdates {
    @VisibleForTesting
    internal const val NAME = "ankiquestPackUpdates"

    /**
     * Schedules the daily check, whose first run starts at once. It takes any network until every
     * companion of a release is installed, and waits for an unmetered one afterwards. A try the network broke
     * is repeated after seconds: the wait grows by the same step each time instead of doubling.
     */
    fun schedule(context: Context) {
        try {
            val network = if (AnkiquestPacks.library(context).complete()) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request =
                PeriodicWorkRequestBuilder<AnkiquestPackWorker>(1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                    .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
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
        val before = AnkiquestPacks.changes.value
        try {
            return AnkiquestPacks.update(context, AnkiquestCompanion.selected())
        } finally {
            // A first download that breaks off may have installed one companion already.
            if (AnkiquestPacks.changes.value != before) {
                AnkiquestPoll.refreshNow(context)
            }
        }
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
