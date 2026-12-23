// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.CollectionManager.withCol
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestDonationPrompt.Decision
import com.ichi2.anki.ankiquest.AnkiquestDonationPrompt.Decision.Session
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Event
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Export
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Recipient
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.RecipientConsent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Step
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Verdict
import com.ichi2.anki.common.coroutines.applicationScope
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.libanki.donationReviews
import com.ichi2.anki.libanki.exportDonation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.BackendException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONException
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Donates the collection's review data to the AnkiQuest server and the RWKV campaign.
 *
 * The server holds the consent for the ID in the synced collection. Every transfer asks it again:
 * before the export, before the request and while the file is sent. A withdrawal also stops this
 * device at once, before the server knows, and is sent again until the server confirms it.
 *
 * The file goes to each recipient on its own, straight from this device, under that recipient's
 * consent. The campaign gets nothing unless the build names its address ([campaign]).
 */
internal object AnkiquestDonation {
    /** The server's name for the donation API; a server without it is never asked. */
    const val FEATURE = "donations"

    /** Core labels the export with this collection setting, which syncs with the collection. */
    const val COLLECTION_KEY = "donationCampaignCollectionId"

    private const val PERIODIC_NAME = "ankiquestDonation"
    private const val NOW_NAME = "ankiquestDonationNow"
    private const val PREF_STOPPED = "ankiquestDonationWithdrawals"
    private const val PREF_DONATED = "ankiquestDonationSent"
    private const val DISCLOSURE_HEADER = "X-AnkiQuest-Disclosure"
    private const val REVIEWS_HEADER = "X-AnkiQuest-Reviews"

    /** The server's limit for the file. */
    private const val MAX_BYTES = 150L * 1024 * 1024
    private const val CHUNK_BYTES = 64L * 1024
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private val INTERVAL_MS = TimeUnit.DAYS.toMillis(30)

    /** All devices share one upload in this time. */
    private val SERVER_INTERVAL_MS = TimeUnit.DAYS.toMillis(7)

    /** How long a transfer runs on one answer from the server. */
    private val RECHECK_NS = TimeUnit.SECONDS.toNanos(20)

    /** Not agreed with the campaign yet, so only a stand-in may receive it. */
    private const val CAMPAIGN_CONSENT_TEXT = "ankiquest-draft-1"

    class Stopped : IOException("The donation was stopped")

    /** The collection's ID as last read, or the one it gets when the player says yes. */
    @Volatile
    private var id: String? = null

    /** An ID that is not in the collection yet. */
    @Volatile
    private var candidate: String = UUID.randomUUID().toString()

    /** One change or transfer at a time, so each lookup stays the latest until it is used. */
    private val changes = Mutex()

    /** Reads the collection's ID again: sync can bring another device's. */
    private suspend fun refreshId(): String {
        val stored = withCol { config.get<String>(COLLECTION_KEY) }
        return (stored ?: candidate).also { id = it }
    }

    /** A session for the signed-in account and this collection, or null when the server takes no donations. */
    suspend fun session(): Session? {
        val account = HomeAccount.current()?.takeIf { it.token.isNotEmpty() } ?: return null
        if (AnkiquestDonationPrompt.export() != Export.AVAILABLE || FEATURE !in AnkiquestCapabilities.current(account)) {
            return null
        }
        refreshId()
        return Session(account) { id }
    }

    /** What the server says now, or null when it cannot be verified. */
    suspend fun check(): Decision? = session()?.lookup()

    /** Asks once per run of the app, after a fresh lookup, when the synced reminder allows it. */
    suspend fun offer(activity: FragmentActivity) {
        val due =
            try {
                AnkiquestDonationPrompt.verdict(AnkiquestDonationPrompt.inputs().copy(consent = Consent())) == Verdict.ASK
            } catch (_: LinkageError) {
                false
            }
        if (due) {
            AnkiquestDonationPrompt.offer(activity, check())
        }
    }

    /** Enrolls after the player agreed to the disclosure of [decision], and says so. */
    fun accept(
        context: Context,
        decision: Decision,
        event: Event,
        after: (Decision?) -> Unit = {},
    ) {
        applicationScope.launch(Dispatchers.Main) {
            // Null unless both recipients are withdrawn, which needs a new ID.
            val confirmed = enroll(restart(decision) ?: decision, event)
            if (confirmed == null) {
                showThemedToast(context, R.string.aq_donation_setting_unverified, false)
            } else {
                now(context, NetworkType.UNMETERED)
            }
            after(confirmed)
        }
    }

    /** The server's record after enrolling both recipients, or null when nothing was confirmed. */
    @VisibleForTesting
    suspend fun enroll(
        decision: Decision,
        event: Event,
    ): Decision? =
        changes.withLock {
            val consent = decision.current() ?: return null
            val step = Step(AnkiquestDonationPrompt.prompt(), consent)
            val wanted =
                AnkiquestDonationPrompt.next(
                    step,
                    event,
                    TimeManager.time.intTimeMS(),
                    AnkiquestDonationRule.DISCLOSURE,
                    AnkiquestDonationPrompt.export(),
                )
            if (wanted.consent?.server !is RecipientConsent.Enrolled || wanted.consent?.campaign !is RecipientConsent.Enrolled) {
                return null
            }
            // The ID goes into the collection first: a registered ID the collection lacks could not be withdrawn.
            val requested = decision.session.activeId() ?: return null
            if (!claim(requested)) {
                refreshId()
                return null
            }
            decision.session.enroll()?.takeIf { it.current() == wanted.consent }
        }

    /** Whether the collection holds [requested], storing it when it has no ID. */
    private suspend fun claim(requested: String): Boolean =
        withCol {
            val stored = config.get<String>(COLLECTION_KEY)
            if (stored == null) {
                config.set(COLLECTION_KEY, requested)
            }
            stored == null || stored == requested
        }

    /**
     * A decision under a new ID, for a player who withdrew from both recipients and has just agreed
     * to donate again: the server never enrolls a withdrawn ID.
     */
    suspend fun restart(old: Decision): Decision? {
        val consent = old.current() ?: return null
        if (consent != Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)) {
            return null
        }
        val previous = old.session.activeId() ?: return null
        val fresh = UUID.randomUUID().toString()
        val replaced =
            withCol {
                (config.get<String>(COLLECTION_KEY) == previous).also { same ->
                    if (same) {
                        config.set(COLLECTION_KEY, fresh)
                    }
                }
            }
        return if (replaced) check() else null
    }

    /**
     * Withdraws from [recipient]. This device stops at once; the server is told now, or by the
     * worker when it cannot be reached.
     */
    suspend fun withdraw(
        context: Context,
        decision: Decision,
        recipient: Recipient,
    ): Decision? {
        val session = decision.session
        val collection = session.activeId() ?: return null
        stop(session.account, collection, recipient)
        val confirmed = changes.withLock { send(session, collection, recipient) }
        if (confirmed == null) {
            now(context, NetworkType.CONNECTED)
        }
        return confirmed
    }

    private suspend fun send(
        session: Session,
        collection: String,
        recipient: Recipient,
    ): Decision? {
        val confirmed = session.retract(recipient) ?: return null
        val consent = confirmed.current() ?: return null
        val choice = if (recipient == Recipient.SERVER) consent.server else consent.campaign
        if (choice != RecipientConsent.OptedOut) {
            return null
        }
        resume(session.account, collection, recipient)
        return confirmed
    }

    private fun entry(
        account: HomeAccount,
        collection: String,
        recipient: Recipient,
    ) = "${account.notificationAccount}|$collection|${recipient.name.lowercase()}"

    private fun stops(prefs: SharedPreferences): Set<String> = prefs.getStringSet(PREF_STOPPED, null).orEmpty()

    /** Whether the player withdrew here and the server has not confirmed it yet. */
    fun stopped(
        account: HomeAccount,
        collection: String,
        recipient: Recipient,
    ): Boolean = entry(account, collection, recipient) in stops(AnkiDroidApp.sharedPrefs())

    /** [stopped] for the account and collection of [decision]. */
    fun stopped(
        decision: Decision,
        recipient: Recipient,
    ): Boolean = decision.session.activeId()?.let { stopped(decision.session.account, it, recipient) } != false

    @Synchronized
    private fun stop(
        account: HomeAccount,
        collection: String,
        recipient: Recipient,
    ) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) { putStringSet(PREF_STOPPED, stops(prefs) + entry(account, collection, recipient)) }
    }

    @Synchronized
    private fun resume(
        account: HomeAccount,
        collection: String,
        recipient: Recipient,
    ) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) { putStringSet(PREF_STOPPED, stops(prefs) - entry(account, collection, recipient)) }
    }

    /**
     * Sends the withdrawals of [account] the server has not confirmed, also those made under an ID
     * the collection had before a sync. Returns whether none is left.
     */
    private suspend fun sendWithdrawals(account: HomeAccount): Boolean {
        val prefix = "${account.notificationAccount}|"
        return stops(AnkiDroidApp.sharedPrefs())
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).split('|') }
            .map { (collection, recipient) ->
                send(Session(account) { collection }, collection, Recipient.valueOf(recipient.uppercase())) != null
            }.all { it }
    }

    private fun sentKey(
        account: HomeAccount,
        collection: String,
        recipient: Recipient,
    ) = scopedKey(PREF_DONATED, entry(account, collection, recipient))

    enum class Outcome { DONATED, NOTHING_DUE, STOPPED, FAILED }

    /** Sends what is due: withdrawals first, then the donation to each recipient. */
    suspend fun run(context: Context): Outcome =
        changes.withLock {
            val directory = File(context.noBackupFilesDir, "ankiquest-donation")
            // An export left by a killed process.
            directory.deleteRecursively()
            val session = session() ?: return Outcome.NOTHING_DUE
            if (!sendWithdrawals(session.account)) {
                return Outcome.FAILED
            }
            if (withCol { config.get<String>(COLLECTION_KEY) } == null) {
                return Outcome.NOTHING_DUE
            }

            // One recipient's failure must not keep the donation from the other.
            var failure: Exception? = null
            val outcomes =
                Recipient.entries.map { recipient ->
                    try {
                        donate(session, recipient, directory)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Stopped) {
                        Outcome.STOPPED
                    } catch (e: Exception) {
                        failure = failure ?: e
                        Outcome.FAILED
                    } finally {
                        directory.deleteRecursively()
                    }
                }
            failure?.let { throw it }
            return listOf(Outcome.DONATED, Outcome.STOPPED).firstOrNull { it in outcomes } ?: Outcome.NOTHING_DUE
        }

    private suspend fun donate(
        session: Session,
        recipient: Recipient,
        directory: File,
    ): Outcome {
        if (recipient == Recipient.CAMPAIGN && campaign == null) {
            return Outcome.NOTHING_DUE
        }
        val collection = session.activeId() ?: return Outcome.STOPPED
        val key = sentKey(session.account, collection, recipient)
        val prefs = AnkiDroidApp.sharedPrefs()
        if (TimeManager.time.intTimeMS() - prefs.getLong(key, 0L) in 0 until INTERVAL_MS) {
            return Outcome.NOTHING_DUE
        }
        if (!permits(session, recipient)) {
            return Outcome.STOPPED
        }
        directory.mkdirs()
        val file = File(directory, "donation.colpkg")
        val reviews =
            withCol {
                exportDonation(file.absolutePath, collection)
                donationReviews()
            }
        if (file.length() > MAX_BYTES) {
            Timber.w("AnkiQuest donation is too large: %d bytes", file.length())
            return Outcome.STOPPED
        }
        if (!permits(session, recipient)) {
            return Outcome.STOPPED
        }
        when (recipient) {
            Recipient.SERVER ->
                try {
                    upload(session, collection, file, reviews)
                } catch (e: AnkiquestHttpException) {
                    if (e.code != HTTP_TOO_MANY_REQUESTS) {
                        throw e
                    }
                    // Another device donated this collection within the server's week.
                    prefs.edit { putLong(key, TimeManager.time.intTimeMS() - INTERVAL_MS + SERVER_INTERVAL_MS) }
                    return Outcome.NOTHING_DUE
                }
            Recipient.CAMPAIGN -> uploadToCampaign(session, collection, file)
        }
        prefs.edit { putLong(key, TimeManager.time.intTimeMS()) }
        return Outcome.DONATED
    }

    /** Reads the ID again too: sync may have replaced it since the last step. */
    private suspend fun permits(
        session: Session,
        recipient: Recipient,
    ): Boolean {
        refreshId()
        return session.permits(recipient)
    }

    private suspend fun upload(
        session: Session,
        collection: String,
        file: File,
        reviews: Long,
    ) = withContext(Dispatchers.IO) {
        val account = session.account
        val request =
            AnkiquestApi
                .request(account, Decision.path(account, collection))
                .header(DISCLOSURE_HEADER, AnkiquestDonationRule.DISCLOSURE.toString())
                .header(REVIEWS_HEADER, reviews.toString())
                .put(CheckedBody(session, collection, Recipient.SERVER, file))
                .build()
        AnkiquestApi.call(account, request, AnkiquestApi.Timeout.TRANSFER) { response ->
            val receipt = AnkiquestApi.jsonObject(response).getJSONObject("donation")
            if (receipt.getString("id") != collection) {
                throw IOException("The donation receipt names another collection")
            }
        }
    }

    /**
     * The campaign's broker, or null: this build sends the campaign nothing. A release may name it
     * only once the campaign has agreed the ID of our consent text, [CAMPAIGN_CONSENT_TEXT].
     */
    @VisibleForTesting
    internal var campaign: HttpUrl? = BuildConfig.ANKIQUEST_DONATION_CAMPAIGN.toHttpUrlOrNull()

    /** The broker answers a link that takes one file; the campaign's protocol, without the AnkiQuest account. */
    private suspend fun uploadToCampaign(
        session: Session,
        collection: String,
        file: File,
    ) = withContext(Dispatchers.IO) {
        val broker = checkNotNull(campaign)
        val ask =
            Request
                .Builder()
                .url(broker.newBuilder().addPathSegments("v1/upload-link").build())
                .header("X-Campaign-Client", "ankiquest-android")
                .header("X-Campaign-Client-Version", BuildConfig.VERSION_NAME.take(64))
                .header("X-Collection-ID", collection)
                .header("X-Campaign-Public-Sharing", "yes")
                .header("X-Campaign-Consent-Text", CAMPAIGN_CONSENT_TEXT)
                .header("X-Campaign-Format", "colpkg")
                .post(ByteArray(0).toRequestBody())
                .build()
        val link = AnkiquestApi.call(ask) { AnkiquestApi.jsonObject(it).getString("link") }.toHttpUrlOrNull()
        val dropbox = link?.isHttps == true && link.host == "content.dropboxapi.com" && link.encodedPath.startsWith("/apitul/1/")
        val standIn = link != null && broker.host == "127.0.0.1" && link.host == broker.host && link.port == broker.port
        if (link == null || !(dropbox || standIn)) {
            throw IOException("The campaign answered an unexpected link")
        }
        if (!permits(session, Recipient.CAMPAIGN)) {
            throw Stopped()
        }
        val send =
            Request
                .Builder()
                .url(link)
                .post(CheckedBody(session, collection, Recipient.CAMPAIGN, file))
                .build()
        AnkiquestApi.call(send, AnkiquestApi.Timeout.TRANSFER) { response ->
            if (!Regex("[0-9a-f]{64}").matches(AnkiquestApi.jsonObject(response).optString("content-hash"))) {
                throw IOException("The campaign sent no receipt")
            }
        }
    }

    /** The file, sent in pieces so a withdrawal, another account or another ID ends the transfer. */
    private class CheckedBody(
        private val session: Session,
        private val collection: String,
        private val recipient: Recipient,
        private val file: File,
    ) : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()

        override fun contentLength() = file.length()

        // Never replayed on another connection without a new check.
        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            var checked = System.nanoTime()
            file.source().use { source ->
                while (true) {
                    if (session.activeId() != collection || stopped(session.account, collection, recipient)) {
                        throw Stopped()
                    }
                    if (System.nanoTime() - checked >= RECHECK_NS) {
                        if (!runBlocking { permits(session, recipient) }) {
                            throw Stopped()
                        }
                        checked = System.nanoTime()
                    }
                    if (source.read(sink.buffer, CHUNK_BYTES) == -1L) {
                        return
                    }
                    sink.flush()
                }
            }
        }
    }

    /** Looks once a day, on an unmetered network, whether a donation is due. */
    fun schedule(context: Context) =
        enqueue {
            val request =
                PeriodicWorkRequestBuilder<AnkiquestDonationWorker>(1, TimeUnit.DAYS)
                    .setConstraints(network(NetworkType.UNMETERED))
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

    /** Donates, or repeats a withdrawal, as soon as a network of [type] allows. */
    private fun now(
        context: Context,
        type: NetworkType,
    ) = enqueue {
        val request =
            OneTimeWorkRequestBuilder<AnkiquestDonationWorker>()
                .setConstraints(network(type))
                .build()
        WorkManager
            .getInstance(context)
            .enqueueUniqueWork(NOW_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    private fun network(type: NetworkType) = Constraints.Builder().setRequiredNetworkType(type).build()

    private fun enqueue(work: () -> Unit) {
        try {
            work()
        } catch (e: Exception) {
            Timber.w(e, "ankiquest could not schedule the donation")
        }
    }
}

class AnkiquestDonationWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        try {
            val outcome = AnkiquestDonation.run(applicationContext)
            Timber.i("AnkiQuest donation: %s", outcome)
            if (outcome == AnkiquestDonation.Outcome.FAILED) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AnkiquestHttpException) {
            Timber.w(e, "ankiquest donation refused")
            if (e.code >= 500) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Timber.w(e, "ankiquest donation could not be sent")
            Result.retry()
        } catch (e: JSONException) {
            Timber.w(e, "ankiquest donation receipt unreadable")
            Result.retry()
        } catch (e: BackendException) {
            // Core refuses an ID that sync replaced; the next run reads the new one.
            Timber.w(e, "ankiquest donation export refused")
            Result.failure()
        }
}
