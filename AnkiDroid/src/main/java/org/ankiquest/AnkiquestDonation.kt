// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.text.SpannableString
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.R
import com.ichi2.anki.common.coroutines.applicationScope
import com.ichi2.anki.common.permissions.canPostNotifications
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.libanki.donationReviews
import com.ichi2.anki.libanki.exportDonation
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.preferences.AnkiquestSettingsFragment
import com.ichi2.anki.preferences.PreferencesActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.BackendException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.ankiquest.AnkiquestDonationPrompt.Decision
import org.ankiquest.AnkiquestDonationPrompt.Decision.Session
import org.ankiquest.AnkiquestDonationRule.Answer
import org.ankiquest.AnkiquestDonationRule.Consent
import org.ankiquest.AnkiquestDonationRule.Event
import org.ankiquest.AnkiquestDonationRule.Export
import org.ankiquest.AnkiquestDonationRule.Moment
import org.ankiquest.AnkiquestDonationRule.Recipient
import org.ankiquest.AnkiquestDonationRule.RecipientConsent
import org.ankiquest.AnkiquestDonationRule.Step
import org.json.JSONException
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_CLIENT_TIMEOUT
import java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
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
 * consent. The campaign gets nothing unless the build names its address ([campaign]). Without it the
 * app neither mentions the campaign nor leaves it enrolled.
 */
internal object AnkiquestDonation {
    /** The server's name for the donation API; a server without it is never asked. */
    const val FEATURE = "donations"

    /** Core labels the export with this collection setting, which syncs with the collection. */
    const val COLLECTION_KEY = "donationCampaignCollectionId"

    /** The IDs of donations the player stopped before starting again; it syncs too. */
    private const val EARLIER_KEY = "ankiquestDonationEarlierIds"

    private const val PERIODIC_NAME = "ankiquestDonation"
    private const val NOW_NAME = "ankiquestDonationNow"

    @VisibleForTesting
    const val WITHDRAW_NAME = "ankiquestDonationWithdrawal"
    private const val PREF_STOPPED = "ankiquestDonationWithdrawals"
    private const val PREF_DONATED = "ankiquestDonationSent"
    private const val PREF_LAST_REVIEW = "ankiquestDonationLastReview"
    private const val PREF_FAILURES = "ankiquestDonationFailures"
    private const val PREF_FAILED_AT = "ankiquestDonationFailedAt"
    private const val PREF_TOO_LARGE = "ankiquestDonationTooLarge"
    private const val DISCLOSURE_HEADER = "X-AnkiQuest-Disclosure"
    private const val REVIEWS_HEADER = "X-AnkiQuest-Reviews"

    /** The server's limit for the file. */
    @VisibleForTesting
    var maxBytes = 150L * 1024 * 1024
    private const val CHUNK_BYTES = 64L * 1024
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private val INTERVAL_MS = TimeUnit.DAYS.toMillis(30)

    /** The donor hears of a failure on this many days in a row. */
    private const val FAILURES = 3

    /** How long a recipient is left alone after a failure that sending again would only repeat. */
    private val RETRY_MS = TimeUnit.DAYS.toMillis(1)

    /** Answers that say nothing about the file: a new sign-in or a moment later may change them. */
    private val PASSING = setOf(HTTP_UNAUTHORIZED, HTTP_CLIENT_TIMEOUT, HTTP_TOO_MANY_REQUESTS)

    /** The campaign's page has this link only while the campaign runs. */
    private val CAMPAIGN_RUNS = Regex("https://www\\.dropbox\\.com/request/[A-Za-z0-9]+/?")

    /** All devices share one upload in this time. */
    private val SERVER_INTERVAL_MS = TimeUnit.DAYS.toMillis(7)

    /** How long a transfer runs on one answer from the server. */
    private val RECHECK_NS = TimeUnit.SECONDS.toNanos(20)

    class Stopped : IOException("The donation was stopped")

    private class TooLarge : IOException("The donation is too large")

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

    /**
     * Whether the settings show the donation. Not when the server says it takes none and this
     * collection never had one; while that is unknown, they do.
     */
    suspend fun offered(): Boolean {
        val account = HomeAccount.current()?.takeIf { it.token.isNotEmpty() } ?: return true
        return campaignId() != null ||
            earlierIds().isNotEmpty() ||
            FEATURE in AnkiquestCapabilities.current(account) ||
            AnkiquestCapabilities.support(account) == AnkiquestCapabilities.Support.LOADING
    }

    /** What the server says now, or null when it cannot be verified. */
    suspend fun check(): Decision? = session()?.lookup()

    /**
     * Asks at [moment] when the answers so far allow it. Without an ID in the collection nobody has
     * agreed on any device, so the server is only asked about one that is there.
     */
    suspend fun ask(
        activity: FragmentActivity,
        moment: Moment,
    ) = AnkiquestDonationPrompt.ask(activity, moment, question())

    @VisibleForTesting
    suspend fun question(): Decision? = if (campaignId() == null) session()?.undecided() else check()

    /** The question's few sentences; "Details" next to them opens the whole [disclosure]. */
    fun summary(context: Context): String =
        context.getString(if (campaign == null) R.string.aq_donation_short_server else R.string.aq_donation_short)

    /** What the player agrees to, with the privacy notice and the campaign's page as links; [followLinks] makes them work. */
    fun disclosure(context: Context): CharSequence {
        val operator = operator(context)
        return SpannableString(
            if (campaign == null) {
                context.getString(R.string.aq_donation_body_server, operator)
            } else {
                context.getString(R.string.aq_donation_body, context.getString(R.string.link_donation_campaign), operator)
            },
        ).also { Linkify.addLinks(it, Linkify.WEB_URLS) }
    }

    /** Who is responsible for AnkiQuest's copy. The app knows the name for ankiquest.org only; another server's own notice gives it. */
    private fun operator(context: Context): String {
        val server = HomeAccount.current()?.server ?: AnkiquestAccount.DEFAULT_SERVER
        val text = if (server == AnkiquestAccount.DEFAULT_SERVER) R.string.aq_donation_operator else R.string.aq_donation_operator_other
        return context.getString(text, "$server/privacy")
    }

    fun followLinks(dialog: AlertDialog) {
        dialog.findViewById<TextView>(R.id.ankiquest_donation_message)?.movementMethod = LinkMovementMethod.getInstance()
    }

    /** Enrolls after the player agreed to the disclosure of [decision], and says so. [publish] is the box after it. */
    fun accept(
        context: Context,
        decision: Decision,
        event: Event,
        publish: Boolean,
        after: (Decision?) -> Unit = {},
    ) {
        applicationScope.launch(Dispatchers.Main) {
            val confirmed = agree(decision, event, publish)
            if (confirmed == null) {
                showThemedToast(context, R.string.aq_donation_setting_unverified, false)
            } else {
                now(context)
            }
            if (stops(AnkiDroidApp.sharedPrefs()).isNotEmpty()) {
                withdrawLater(context)
            }
            after(confirmed)
        }
    }

    /** Enrolls and keeps the answer about publication; an enrollment nobody confirmed leaves a no. */
    @VisibleForTesting
    suspend fun agree(
        decision: Decision,
        event: Event,
        publish: Boolean,
    ): Decision? {
        // Null unless both recipients are withdrawn, which needs a new ID.
        val agreed = restart(decision) ?: decision
        val collection = agreed.session.activeId() ?: return null
        if (agreed.current() == Consent()) {
            // Left by an earlier yes the server never confirmed.
            Recipient.entries.forEach { resume(agreed.session.account, collection, it) }
        }
        AnkiquestDonationPublication.answer(collection, publish)
        val confirmed = enroll(agreed, event)
        if (confirmed == null) {
            AnkiquestDonationPublication.clear(collection)
        }
        return confirmed
    }

    /** The answer about publication, or null when the campaign gets nothing under [decision]. */
    suspend fun publication(decision: Decision): AnkiquestDonationPublication.Choice? {
        if (campaign == null || decision.current()?.campaign !is RecipientConsent.Enrolled || stopped(decision, Recipient.CAMPAIGN)) {
            return null
        }
        return decision.session.activeId()?.let { AnkiquestDonationPublication.choice(it) }
    }

    /** The player changed the answer about publication in the settings. It holds for later uploads. */
    suspend fun publish(
        decision: Decision,
        allowed: Boolean,
    ) {
        val collection = decision.session.activeId() ?: return
        // A no must not get lost when the settings close.
        withContext(NonCancellable) { AnkiquestDonationPublication.answer(collection, allowed) }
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
            // The server always enrolls both recipients. This player only read about AnkiQuest.
            if (campaign == null) {
                stop(decision.session.account, requested, Recipient.CAMPAIGN)
            }
            val confirmed = decision.session.enroll()?.takeIf { it.current() == wanted.consent } ?: return null
            if (campaign == null) {
                return send(decision.session, requested, Recipient.CAMPAIGN) ?: confirmed
            }
            AnkiquestDonationPublication.claim(requested)
            confirmed
        }

    /** The ID the donor quotes to the campaign, once the collection has one. */
    suspend fun campaignId(): String? = withCol { config.get<String>(COLLECTION_KEY) }

    /** The IDs of earlier donations, which the campaign still needs to delete their files. */
    suspend fun earlierIds(): List<String> = withCol { config.get<List<String>>(EARLIER_KEY) }.orEmpty()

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
                        config.set(EARLIER_KEY, config.get<List<String>>(EARLIER_KEY).orEmpty() + previous)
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
        AnkiquestDonationPrompt.record(Answer.WITHDRAW, null, decision)
        stop(session.account, collection, recipient)
        // Before anything that can wait: the player may close the screen or the app now.
        withdrawLater(context)
        return withContext(NonCancellable) {
            if (recipient == Recipient.CAMPAIGN) {
                AnkiquestDonationPublication.clear(collection)
            }
            changes.withLock { send(session, collection, recipient) }
        }
    }

    /** Sends the withdrawals the server has not confirmed, and nothing else. Returns whether none is left. */
    suspend fun withdrawPending(): Boolean =
        changes.withLock { sendWithdrawals(HomeAccount.current()?.takeIf { it.token.isNotEmpty() } ?: return true).isEmpty() }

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
     * the collection had before a sync. Returns the IDs that still have one.
     */
    private suspend fun sendWithdrawals(account: HomeAccount): Set<String> {
        val prefix = "${account.notificationAccount}|"
        return stops(AnkiDroidApp.sharedPrefs())
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).split('|') }
            .filter { (collection, recipient) ->
                send(Session(account) { collection }, collection, Recipient.valueOf(recipient.uppercase())) == null
            }.map { (collection) -> collection }
            .toSet()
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
            // One under another ID has its own work and must not hold up this collection.
            if (session.activeId() in sendWithdrawals(session.account)) {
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
                        donate(context, session, recipient, directory)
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
        context: Context,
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
        // A failure waits a day, whatever made this run start.
        val failedAt = prefs.getLong(recipientKey(PREF_FAILED_AT, session, collection, recipient), 0)
        if (TimeManager.time.intTimeMS() - failedAt in 0 until RETRY_MS) {
            return Outcome.NOTHING_DUE
        }
        if (!permits(session, recipient)) {
            return Outcome.STOPPED
        }
        val newest = if (recipient == Recipient.CAMPAIGN) newestReview() else 0
        val lastKey = recipientKey(PREF_LAST_REVIEW, session, collection, recipient)
        if (recipient == Recipient.CAMPAIGN) {
            val last = prefs.getLong(lastKey, 0)
            if (newest <= last) {
                // Nothing new since the last upload: look again in a month.
                if (last > 0) {
                    prefs.edit { putLong(key, TimeManager.time.intTimeMS()) }
                }
                return Outcome.NOTHING_DUE
            }
            if (!campaignRuns(context)) {
                return Outcome.NOTHING_DUE
            }
        }
        return attempt(context, session, collection, recipient) {
            val outcome = transfer(session, collection, recipient, directory)
            if (outcome == Outcome.DONATED && recipient == Recipient.CAMPAIGN) {
                prefs.edit { putLong(lastKey, newest) }
            }
            outcome
        }
    }

    /**
     * Runs [send], and remembers a failure that would only repeat, so the same file does not go out
     * again and again. The attempt counts as failed from its start: Android may end it after about ten
     * minutes, or the app with it.
     */
    private suspend fun attempt(
        context: Context,
        session: Session,
        collection: String,
        recipient: Recipient,
        send: suspend () -> Outcome,
    ): Outcome {
        val prefs = AnkiDroidApp.sharedPrefs()
        val sent = sentKey(session.account, collection, recipient)
        val failures = recipientKey(PREF_FAILURES, session, collection, recipient)
        val failedAt = recipientKey(PREF_FAILED_AT, session, collection, recipient)
        val tooLarge = recipientKey(PREF_TOO_LARGE, session, collection, recipient)
        val before = prefs.getInt(failures, 0)

        fun forget() =
            prefs.edit(commit = true) {
                remove(failures)
                remove(failedAt)
            }

        fun waitMonth(
            text: Int,
            large: Boolean,
        ) {
            forget()
            prefs.edit(commit = true) {
                putLong(sent, TimeManager.time.intTimeMS())
                putBoolean(tooLarge, large)
            }
            tell(context, text)
        }
        prefs.edit(commit = true) {
            putInt(failures, before + 1)
            putLong(failedAt, TimeManager.time.intTimeMS())
            remove(tooLarge)
        }
        try {
            return send().also { forget() }
        } catch (e: Exception) {
            // An ended job shows as whatever the transfer failed with.
            if (e is CancellationException || !currentCoroutineContext().isActive) {
                if (before + 1 >= FAILURES) {
                    waitMonth(R.string.aq_donation_paused, large = false)
                }
                throw e as? CancellationException ?: CancellationException("The donation was ended", e)
            }
            if (e is Stopped) {
                forget()
                throw e
            }
            val code = (e as? AnkiquestHttpException)?.code
            when {
                e is TooLarge || code == HTTP_ENTITY_TOO_LARGE -> {
                    Timber.w(e, "ankiquest donation is too large")
                    waitMonth(R.string.aq_donation_too_large, large = true)
                    return Outcome.NOTHING_DUE
                }
                recipient == Recipient.CAMPAIGN -> if (before + 1 == FAILURES) tell(context, R.string.aq_donation_failed)
                code != null && code in HTTP_BAD_REQUEST until HTTP_INTERNAL_ERROR && code !in PASSING ->
                    if (before + 1 >= FAILURES) waitMonth(R.string.aq_donation_paused, large = false)
                // The worker tries again soon.
                else ->
                    prefs.edit(commit = true) {
                        putInt(failures, before)
                        remove(failedAt)
                    }
            }
            throw e
        }
    }

    /** Whether the last file for [recipient] was refused for its size. */
    fun tooLarge(
        decision: Decision,
        recipient: Recipient,
    ): Boolean {
        val collection = decision.session.activeId() ?: return false
        return AnkiDroidApp.sharedPrefs().getBoolean(recipientKey(PREF_TOO_LARGE, decision.session, collection, recipient), false)
    }

    /** Exports the donation and sends it to [recipient]. */
    private suspend fun transfer(
        session: Session,
        collection: String,
        recipient: Recipient,
        directory: File,
    ): Outcome {
        val key = sentKey(session.account, collection, recipient)
        val prefs = AnkiDroidApp.sharedPrefs()
        directory.mkdirs()
        val file = File(directory, "donation.colpkg")
        val reviews =
            withCol {
                exportDonation(file.absolutePath, collection)
                donationReviews()
            }
        if (file.length() > maxBytes) {
            throw TooLarge()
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

    private fun recipientKey(
        name: String,
        session: Session,
        collection: String,
        recipient: Recipient,
    ) = scopedKey(name, entry(session.account, collection, recipient))

    /** The newest graded review the export would hold, or 0. */
    private suspend fun newestReview(): Long =
        withCol {
            db.queryLongScalar(
                "select coalesce(max(id), 0) from revlog where ease between 1 and 4 and type between 0 and 3 and cid in (select id from cards)",
            )
        }

    /** Whether the campaign's page says it runs. A page that cannot be read counts as no, not as a failure. */
    private suspend fun campaignRuns(context: Context): Boolean {
        val broker = checkNotNull(campaign)
        val page =
            if (standIn(
                    broker,
                )
            ) {
                broker
                    .newBuilder()
                    .addPathSegment(
                        "donations.html",
                    ).build()
            } else {
                context.getString(R.string.link_donation_campaign).toHttpUrl()
            }
        return withContext(Dispatchers.IO) {
            try {
                AnkiquestApi.call(Request.Builder().url(page).build()) { CAMPAIGN_RUNS.containsMatchIn(it.body.string()) }
            } catch (e: IOException) {
                Timber.w(e, "ankiquest could not read the campaign's page")
                false
            }
        }
    }

    private fun standIn(broker: HttpUrl) = broker.host == "127.0.0.1"

    @SuppressLint("MissingPermission") // canPostNotifications covers it.
    private fun tell(
        context: Context,
        message: Int,
    ) {
        if (!canPostNotifications(context)) {
            return
        }
        val text = context.getString(message)
        val settings = PreferencesActivity.getIntent(context, AnkiquestSettingsFragment::class)
        val notification =
            NotificationCompat
                .Builder(context, NotificationChannel.GENERAL.id)
                .setSmallIcon(R.drawable.ic_star_notify)
                .setContentTitle(context.getString(R.string.aq_donation_failed_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(context, 0, settings, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build()
        NotificationManagerCompat.from(context).notify(NotificationId.ANKIQUEST_DONATION_FAILED, notification)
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
                .put(CheckedBody(session, collection, Recipient.SERVER, file, coroutineContext.job))
                .build()
        AnkiquestApi.call(account, request, AnkiquestApi.Timeout.TRANSFER) { response ->
            val receipt = AnkiquestApi.jsonObject(response).getJSONObject("donation")
            if (receipt.getString("id") != collection) {
                throw IOException("The donation receipt names another collection")
            }
        }
    }

    /**
     * The campaign's broker, or null: this build sends the campaign nothing and says nothing about it.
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
        val publish = AnkiquestDonationPublication.allows(collection)
        val ask =
            Request
                .Builder()
                .url(broker.newBuilder().addPathSegments("v1/upload-link").build())
                .header("X-Campaign-Client", "ankiquest-android")
                // VERSION_NAME is AnkiDroid's, the same for many of our releases: only a local build names it.
                .header("X-Campaign-Client-Version", (AnkiquestUpdater.installed() ?: BuildConfig.VERSION_NAME).take(64))
                .header("X-Collection-ID", collection)
                // The answer is for this file only. The wording is named with a no too.
                .header("X-Campaign-Public-Sharing", if (publish) "yes" else "no")
                .header("X-Campaign-Consent-Text", AnkiquestDonationPublication.TEXT)
                .header("X-Campaign-Format", "colpkg")
                .post(ByteArray(0).toRequestBody())
                .build()
        val link = AnkiquestApi.call(ask) { AnkiquestApi.jsonObject(it).getString("link") }.toHttpUrlOrNull()
        val dropbox = link?.isHttps == true && link.host == "content.dropboxapi.com" && link.encodedPath.startsWith("/apitul/1/")
        val standIn = link != null && standIn(broker) && link.host == broker.host && link.port == broker.port
        if (link == null || !(dropbox || standIn)) {
            throw IOException("The campaign answered an unexpected link")
        }
        // A yes taken back since then stops this file; the next upload says no.
        if (!permits(session, Recipient.CAMPAIGN) || (publish && !AnkiquestDonationPublication.allows(collection))) {
            throw Stopped()
        }
        val send =
            Request
                .Builder()
                .url(link)
                .post(CheckedBody(session, collection, Recipient.CAMPAIGN, file, coroutineContext.job, publish))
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
        private val job: Job,
        private val publish: Boolean = false,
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
                    // Android ended the work.
                    if (!job.isActive) {
                        throw Stopped()
                    }
                    if (publish && !AnkiquestDonationPublication.ticked(collection)) {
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

    /** Looks once a day, on an unmetered network, whether a donation is due. Withdrawals still waiting go out again. */
    fun schedule(context: Context) {
        if (stops(AnkiDroidApp.sharedPrefs()).isNotEmpty()) {
            withdrawLater(context, ExistingWorkPolicy.KEEP)
        }
        enqueue {
            val request =
                PeriodicWorkRequestBuilder<AnkiquestDonationWorker>(1, TimeUnit.DAYS)
                    .setConstraints(network(NetworkType.UNMETERED))
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    /** Donates as soon as there is an unmetered network. */
    private fun now(context: Context) =
        enqueue {
            val request =
                OneTimeWorkRequestBuilder<AnkiquestDonationWorker>()
                    .setConstraints(network(NetworkType.UNMETERED))
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniqueWork(NOW_NAME, ExistingWorkPolicy.REPLACE, request)
        }

    /** Sends the withdrawals over any network. Work of its own, so it neither uploads nor replaces a waiting upload. */
    private fun withdrawLater(
        context: Context,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
    ) = enqueue {
        val request =
            OneTimeWorkRequestBuilder<AnkiquestWithdrawalWorker>()
                .setConstraints(network(NetworkType.CONNECTED))
                .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WITHDRAW_NAME, policy, request)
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

/** Repeats withdrawals until the server confirms them. */
class AnkiquestWithdrawalWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (AnkiquestDonation.withdrawPending()) Result.success() else Result.retry()
}
