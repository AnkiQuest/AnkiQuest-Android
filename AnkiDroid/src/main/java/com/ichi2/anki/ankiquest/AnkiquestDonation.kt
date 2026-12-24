// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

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
import androidx.lifecycle.lifecycleScope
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
import com.ichi2.anki.ankiquest.AnkiquestDonationPrompt.Decision
import com.ichi2.anki.ankiquest.AnkiquestDonationPrompt.Decision.Session
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Answer
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Event
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Export
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Moment
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Recipient
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.RecipientConsent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Step
import com.ichi2.anki.common.coroutines.applicationScope
import com.ichi2.anki.common.permissions.canPostNotifications
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.common.utils.android.isRobolectric
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.libanki.donationReviews
import com.ichi2.anki.libanki.exportDonation
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.preferences.AnkiquestSettingsFragment
import com.ichi2.anki.preferences.PreferencesActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection.HTTP_NOT_FOUND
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
 *
 * A player without an account donates under a retraction code this device makes ([AnkiquestDonor.Code]).
 * Agreeing with an empty collection only waits: the ID goes into the collection, and both recipients
 * learn of it, once there are reviews. A new collection must stay untouched, or the first sync would
 * see a conflict.
 */
internal object AnkiquestDonation {
    /** The server's name for the donation API; a server without it is never asked. */
    const val FEATURE = "donations"

    /** The server also takes donations without an account. */
    const val FEATURE_CODE = "donations_without_account"

    /** Core labels the export with this collection setting, which syncs with the collection. */
    const val COLLECTION_KEY = "donationCampaignCollectionId"

    /** The IDs of donations the player stopped before starting again; it syncs too. */
    private const val EARLIER_KEY = "ankiquestDonationEarlierIds"

    private const val PERIODIC_NAME = "ankiquestDonation"
    private const val NOW_NAME = "ankiquestDonationNow"
    private const val PREF_STOPPED = "ankiquestDonationWithdrawals"
    private const val PREF_DONATED = "ankiquestDonationSent"
    private const val PREF_LAST_REVIEW = "ankiquestDonationLastReview"
    private const val PREF_FAILURES = "ankiquestDonationFailures"
    private const val PREF_FAILED_AT = "ankiquestDonationFailedAt"
    private const val PREF_WAITING = "ankiquestDonationWaiting"
    private const val PREF_ASKED = "ankiquestDonationAsked"
    private const val DISCLOSURE_HEADER = "X-AnkiQuest-Disclosure"
    private const val REVIEWS_HEADER = "X-AnkiQuest-Reviews"

    /** The server's limit for the file. */
    private const val MAX_BYTES = 150L * 1024 * 1024

    /** The server's limit for a file without an account. */
    private const val MAX_BYTES_CODE = 50L * 1024 * 1024
    private const val CHUNK_BYTES = 64L * 1024
    private const val FREE_MS = 500L
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private val INTERVAL_MS = TimeUnit.DAYS.toMillis(30)

    /** The campaign's donor hears of a failure on this many days in a row. */
    private const val FAILURES = 3

    /** The worker may try several times a day; a day's failures count once. */
    private val FAILURE_INTERVAL_MS = TimeUnit.HOURS.toMillis(20)

    /** The campaign's page has this link only while the campaign runs. */
    private val CAMPAIGN_RUNS = Regex("https://www\\.dropbox\\.com/request/[A-Za-z0-9]+/?")

    /** All devices share one upload in this time. */
    private val SERVER_INTERVAL_MS = TimeUnit.DAYS.toMillis(7)

    /** Without an account, the server's refusal may also be about other donors at this address. */
    private val SERVER_INTERVAL_CODE_MS = TimeUnit.DAYS.toMillis(1)

    /** How long a transfer runs on one answer from the server. */
    private val RECHECK_NS = TimeUnit.SECONDS.toNanos(20)

    class Stopped : IOException("The donation was stopped")

    /** The collection's ID as last read, or the one it gets when the player says yes. */
    @Volatile
    private var id: String? = null

    /** An ID that is not in the collection yet, with the code for it if the player has no account. */
    private class Candidate(
        val id: String = UUID.randomUUID().toString(),
        val code: String = AnkiquestDonationCodes.create(),
    )

    @Volatile
    private var candidate = Candidate()

    /** A yes for a collection without reviews: registered with the server once it has some. */
    private class Waiting(
        val id: String,
        val owner: String,
        val disclosure: Int,
    )

    private fun waiting(): Waiting? =
        try {
            AnkiDroidApp.sharedPrefs().getString(PREF_WAITING, null)?.let { JSONObject(it) }?.let {
                Waiting(it.getString("id"), it.getString("owner"), it.getInt("disclosure"))
            }
        } catch (_: JSONException) {
            null
        }

    /** One change or transfer at a time, so each lookup stays the latest until it is used. */
    private val changes = Mutex()

    private suspend fun storedId(): String? = withCol { config.get<String>(COLLECTION_KEY) }

    /** Reads the collection's ID again: sync can bring another device's. */
    private suspend fun refreshId(): String = (storedId() ?: waiting()?.id ?: candidate.id).also { id = it }

    private fun signedIn(): HomeAccount? = HomeAccount.current()?.takeIf { it.token.isNotEmpty() }

    /** The server a player without an account would sign in to. */
    private fun server(): String =
        AnkiDroidApp
            .sharedPrefs()
            .getString(AnkiquestPreferences.PREF_URL, null)
            .orEmpty()
            .trim()
            .trimEnd('/')
            .ifEmpty { AnkiquestAccount.DEFAULT_SERVER }

    private fun donor(entry: AnkiquestDonationCodes.Entry) =
        AnkiquestDonor.Code(entry.server, entry.code) { AnkiquestDonationCodes.find(entry.id)?.code == entry.code }

    /**
     * A session for this collection and its owner, or null when there is none here or the server
     * takes no donations. A donation without an account stays with its code after signing in, until
     * the player moves it. Another device's donation without an account has no code here.
     */
    suspend fun session(): Session? {
        if (AnkiquestDonationPrompt.export() != Export.AVAILABLE) {
            return null
        }
        val stored = storedId()
        val current = refreshId()
        val entry = AnkiquestDonationCodes.find(current)
        val account = signedIn()
        val donor =
            when {
                entry != null -> donor(entry)
                account != null -> AnkiquestDonor.Account(account)
                stored != null || current != candidate.id -> return null
                !AnkiquestHosts.secure(server().toHttpUrlOrNull() ?: return null) -> return null
                else -> AnkiquestDonor.Code(server(), candidate.code) { signedIn() == null }
            }
        val feature = if (donor is AnkiquestDonor.Code && stored == null) FEATURE_CODE else FEATURE
        if (feature !in AnkiquestCapabilities.current(donor.server)) {
            return null
        }
        return Session(donor) { id }
    }

    /** What the server says now, or null when it cannot be verified. */
    suspend fun check(): Decision? = session()?.lookup()

    /**
     * Whether this collection's donation belongs to somebody this device cannot act for: a retraction
     * code it doesn't have, or another account. Enrolling the ID here would answer 409.
     */
    suspend fun elsewhere(): Boolean {
        val stored = storedId() ?: return false
        if (AnkiquestDonationPrompt.export() != Export.AVAILABLE || AnkiquestDonationCodes.find(stored) != null) {
            return false
        }
        val account = signedIn()
        if (FEATURE !in AnkiquestCapabilities.current(account ?: HomeAccount(server(), "", ""))) {
            return false
        }
        val donor = AnkiquestDonor.Account(account ?: return true)
        return try {
            donor.json("GET", donor.path(stored), null)
            false
        } catch (e: AnkiquestHttpException) {
            e.code == HTTP_NOT_FOUND
        } catch (_: IOException) {
            false
        } catch (_: JSONException) {
            false
        }
    }

    /** Asks at [moment], after a fresh lookup, when the answers so far allow it. */
    suspend fun ask(
        activity: FragmentActivity,
        moment: Moment,
    ) {
        if (waiting() == null) {
            AnkiquestDonationPrompt.ask(activity, moment, check())
        }
    }

    /** Unit tests open the deck list constantly; a test turns the question on. */
    @VisibleForTesting
    var asksOnFirstStart = !isRobolectric

    /** The question was shown, so the first start is over. */
    fun rememberAsked() = AnkiDroidApp.sharedPrefs().edit { putBoolean(PREF_ASKED, true) }

    /**
     * Asks on the first start after a fresh install, once nothing else covers [activity]. An
     * updated app never asks here, nor does one where another moment already asked.
     */
    fun firstStart(activity: FragmentActivity) {
        if (!asksOnFirstStart || !fresh(activity)) {
            return
        }
        activity.lifecycleScope.launch {
            while (fresh(activity) && !AnkiquestDonationPrompt.free(activity)) {
                delay(FREE_MS)
            }
            if (fresh(activity)) {
                ask(activity, Moment.FIRST_START)
            }
        }
    }

    private fun fresh(context: Context): Boolean {
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        return app.firstInstallTime == app.lastUpdateTime && !AnkiDroidApp.sharedPrefs().getBoolean(PREF_ASKED, false)
    }

    /** Whether [recipient] gets, or will get, the donation of [decision] as far as this device knows. */
    fun donating(
        decision: Decision,
        recipient: Recipient,
    ): Boolean {
        val consent = decision.current() ?: return false
        val choice = if (recipient == Recipient.SERVER) consent.server else consent.campaign
        val agreed = choice is RecipientConsent.Enrolled || waiting()?.id == decision.session.activeId()
        return agreed && !stopped(decision, recipient)
    }

    /** What the player agrees to under [decision], with the campaign's page as a link; [followLinks] makes it work. */
    fun disclosure(
        context: Context,
        decision: Decision?,
    ): CharSequence {
        val body = context.getString(R.string.aq_donation_body, context.getString(R.string.link_donation_campaign))
        // After withdrawing from both, a signed-in player starts again with the account.
        val restarts = decision?.current() == Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)
        val text =
            if (decision?.session?.donor is AnkiquestDonor.Code && !(restarts && signedIn() != null)) {
                body + "\n\n" + context.getString(R.string.aq_donation_body_code)
            } else {
                body
            }
        return SpannableString(text).also { Linkify.addLinks(it, Linkify.WEB_URLS) }
    }

    fun followLinks(dialog: AlertDialog) {
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
    }

    /** Enrolls after the player agreed to the disclosure of [decision], and says so when that failed. [publish] is the box below it. */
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
                now(context, NetworkType.UNMETERED)
            }
            after(confirmed)
        }
    }

    /** Enrolls, now or later, and keeps the answer about publication; an enrollment nobody confirmed leaves a no. */
    @VisibleForTesting
    suspend fun agree(
        decision: Decision,
        event: Event,
        publish: Boolean,
    ): Decision? {
        // Null unless both recipients are withdrawn, which needs a new ID.
        val agreed = restart(decision) ?: decision
        val collection = agreed.session.activeId() ?: return null
        AnkiquestDonationPublication.answer(collection, publish)
        val confirmed = await(agreed) ?: enroll(agreed, event)
        if (confirmed == null) {
            AnkiquestDonationPublication.clear(collection)
        }
        return confirmed
    }

    /** The answer about publication, or null when the campaign gets nothing under [decision]. */
    suspend fun publication(decision: Decision): AnkiquestDonationPublication.Choice? {
        if (!donating(decision, Recipient.CAMPAIGN)) {
            return null
        }
        return decision.session.activeId()?.let { AnkiquestDonationPublication.choice(it) }
    }

    /** The player changed the answer about publication in the settings. It holds for later uploads. */
    suspend fun publish(
        decision: Decision,
        allowed: Boolean,
    ) {
        decision.session.activeId()?.let { AnkiquestDonationPublication.answer(it, allowed) }
    }

    /** Keeps the yes for later when the collection has no reviews and no ID yet; null otherwise. */
    @VisibleForTesting
    suspend fun await(decision: Decision): Decision? =
        changes.withLock {
            if (withCol { config.get<String>(COLLECTION_KEY) != null || donationReviews() > 0 }) {
                return null
            }
            val requested = decision.session.activeId() ?: return null
            if (decision.current() == null || !keepCode(decision.session)) {
                return null
            }
            val waiting =
                JSONObject()
                    .put("id", requested)
                    .put("owner", decision.session.donor.key)
                    .put("disclosure", AnkiquestDonationRule.DISCLOSURE)
            AnkiDroidApp.sharedPrefs().edit(commit = true) { putString(PREF_WAITING, waiting.toString()) }
            decision
        }

    /** Stores the code of [session] before anyone relies on it. True for an account, which has none. */
    private fun keepCode(session: Session): Boolean {
        val donor = session.donor as? AnkiquestDonor.Code ?: return true
        val requested = session.activeId() ?: return false
        return AnkiquestDonationCodes.save(AnkiquestDonationCodes.Entry(requested, donor.code, donor.server.server))
    }

    private fun stopWaiting() {
        AnkiDroidApp.sharedPrefs().edit(commit = true) { remove(PREF_WAITING) }
        candidate = Candidate()
    }

    /**
     * Registers a yes that waited for the first reviews, if it is still what the player agreed to.
     * The code stays in every case: the server may have enrolled the ID when only its answer was lost.
     */
    private suspend fun settle() {
        val waiting = waiting() ?: return
        val stored = storedId()
        if (stored != null && stored != waiting.id) {
            // The collection came with a decision made on another device.
            stopWaiting()
            return
        }
        if (withCol { donationReviews() } == 0L) {
            return
        }
        // Null while offline or signed out: the yes waits on.
        val decision = check() ?: return
        val donor = decision.session.donor
        val same = donor.key == waiting.owner && waiting.disclosure == AnkiquestDonationRule.DISCLOSURE
        val withdrawn = Recipient.entries.all { stopped(donor, waiting.id, it) }
        if (!same || withdrawn || decision.current() != Consent()) {
            if (withdrawn && decision.current() == Consent()) {
                Recipient.entries.forEach { resume(donor, waiting.id, it) }
            }
            stopWaiting()
            return
        }
        if (register(decision, Event.YES) != null) {
            stopWaiting()
        }
    }

    /** The server's record after enrolling both recipients, or null when nothing was confirmed. */
    @VisibleForTesting
    suspend fun enroll(
        decision: Decision,
        event: Event,
    ): Decision? = changes.withLock { register(decision, event) }

    private suspend fun register(
        decision: Decision,
        event: Event,
    ): Decision? {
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
        // The code and the ID are stored first: a donation registered without them could not be withdrawn.
        val requested = decision.session.activeId() ?: return null
        if (!keepCode(decision.session)) {
            return null
        }
        if (!label(requested)) {
            refreshId()
            return null
        }
        // Another collection must never get this ID.
        candidate = Candidate()
        return decision.session
            .enroll()
            ?.takeIf { it.current() == wanted.consent }
            ?.also { AnkiquestDonationPublication.claim(requested) }
    }

    /** The ID the donor quotes to the campaign, once the collection has one. */
    suspend fun campaignId(): String? = withCol { config.get<String>(COLLECTION_KEY) }

    /** The IDs of earlier donations, which the campaign still needs to delete their files. */
    suspend fun earlierIds(): List<String> = withCol { config.get<List<String>>(EARLIER_KEY) }.orEmpty()

    /** Whether the collection holds [requested], storing it when it has no ID. */
    private suspend fun label(requested: String): Boolean =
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
        val fresh = Candidate()
        if (signedIn() == null) {
            if (FEATURE_CODE !in AnkiquestCapabilities.current(old.session.donor.server)) {
                return null
            }
            val entry = AnkiquestDonationCodes.Entry(fresh.id, fresh.code, old.session.donor.server.server)
            if (!AnkiquestDonationCodes.save(entry)) {
                return null
            }
        }
        val replaced =
            withCol {
                (config.get<String>(COLLECTION_KEY) == previous).also { same ->
                    if (same) {
                        config.set(EARLIER_KEY, config.get<List<String>>(EARLIER_KEY).orEmpty() + previous)
                        config.set(COLLECTION_KEY, fresh.id)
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
        stop(session.donor, collection, recipient)
        if (recipient == Recipient.CAMPAIGN) {
            AnkiquestDonationPublication.clear(collection)
        }
        val confirmed =
            changes.withLock {
                if (waiting()?.id == collection && storedId() == null) {
                    // The server knows nothing of it yet. It learns of one withdrawal right after the enrollment.
                    if (Recipient.entries.all { stopped(session.donor, collection, it) }) {
                        Recipient.entries.forEach { resume(session.donor, collection, it) }
                        stopWaiting()
                    }
                    return decision
                }
                send(session, collection, recipient)
            }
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
        resume(session.donor, collection, recipient)
        return confirmed
    }

    private fun entry(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) = "${donor.key}|$collection|${recipient.name.lowercase()}"

    private fun stops(prefs: SharedPreferences): Set<String> = prefs.getStringSet(PREF_STOPPED, null).orEmpty()

    /** Whether the player withdrew here and the server has not confirmed it yet. */
    fun stopped(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ): Boolean = entry(donor, collection, recipient) in stops(AnkiDroidApp.sharedPrefs())

    /** [stopped] for the owner and collection of [decision]. */
    fun stopped(
        decision: Decision,
        recipient: Recipient,
    ): Boolean = decision.session.activeId()?.let { stopped(decision.session.donor, it, recipient) } != false

    @Synchronized
    private fun stop(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) { putStringSet(PREF_STOPPED, stops(prefs) + entry(donor, collection, recipient)) }
    }

    @Synchronized
    private fun resume(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) { putStringSet(PREF_STOPPED, stops(prefs) - entry(donor, collection, recipient)) }
    }

    /**
     * Sends the withdrawals the server has not confirmed, also those made under an ID the
     * collection had before a sync. Returns whether none is left that can be sent from here.
     */
    private suspend fun sendWithdrawals(): Boolean {
        val account = signedIn()
        val waiting = waiting()?.id
        return stops(AnkiDroidApp.sharedPrefs())
            .mapNotNull { stop ->
                val (owner, collection, recipient) = stop.split('|')
                val donor =
                    when {
                        collection == waiting -> null
                        owner.startsWith(AnkiquestDonor.CODE_KEY) -> AnkiquestDonationCodes.find(collection)?.let(::donor)
                        // Another account's wait until it signs in here again.
                        else -> account?.takeIf { it.notificationAccount == owner }?.let(AnkiquestDonor::Account)
                    }
                donor?.let { Triple(it, collection, Recipient.valueOf(recipient.uppercase())) }
            }.map { (donor, collection, recipient) -> send(Session(donor) { collection }, collection, recipient) != null }
            .all { it }
    }

    /** The code for this collection's donation, or null when an account or another device owns it. */
    suspend fun code(): AnkiquestDonationCodes.Entry? = AnkiquestDonationCodes.find(refreshId())

    /** Whether a donation without an account can move to the signed-in account. */
    suspend fun movable(): Boolean = waiting() == null && code()?.let { it.id == storedId() && it.server == signedIn()?.server } == true

    /**
     * Moves the donation to the signed-in account, which the player asked for. The server then stops
     * accepting the code. Consent, the file and the weekly limit stay as they are.
     */
    suspend fun move(): Decision? =
        changes.withLock {
            if (!movable() || !sendWithdrawals()) {
                return null
            }
            val entry = code() ?: return null
            val donor = AnkiquestDonor.Account(signedIn() ?: return null)
            val moved =
                Session(donor) { id }.lookup { _, id ->
                    val request =
                        donor
                            .request(donor.path(id) + "/claim")
                            .header(AnkiquestDonor.CODE_HEADER, entry.code)
                            .put(ByteArray(0).toRequestBody())
                            .build()
                    withContext(Dispatchers.IO) { donor.call(request) { AnkiquestApi.jsonObject(it) } }
                } ?: return null
            val prefs = AnkiDroidApp.sharedPrefs()
            prefs.edit {
                for (recipient in Recipient.entries) {
                    putLong(sentKey(donor, entry.id, recipient), prefs.getLong(sentKey(donor(entry), entry.id, recipient), 0L))
                }
                val last = prefs.getLong(campaignKey(PREF_LAST_REVIEW, donor(entry), entry.id), 0)
                putLong(campaignKey(PREF_LAST_REVIEW, donor, entry.id), last)
            }
            AnkiquestDonationCodes.forget(entry.id)
            moved
        }

    /**
     * Withdraws a donation made anywhere without an account, with its saved [id] and [code].
     * Returns whether the server confirmed every one of [recipients].
     */
    suspend fun withdrawSaved(
        id: String,
        code: String,
        recipients: Set<Recipient>,
    ): Boolean =
        changes.withLock {
            if (Recipient.CAMPAIGN in recipients) {
                AnkiquestDonationPublication.clear(id)
            }
            val session = Session(AnkiquestDonor.Code(server(), code) { true }) { id }
            recipients
                .map { recipient ->
                    val consent = session.retract(recipient)?.current()
                    (if (recipient == Recipient.SERVER) consent?.server else consent?.campaign) == RecipientConsent.OptedOut
                }.all { it }
        }

    private fun sentKey(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) = scopedKey(PREF_DONATED, entry(donor, collection, recipient))

    enum class Outcome { DONATED, NOTHING_DUE, STOPPED, FAILED }

    /** Sends what is due: withdrawals first, then the donation to each recipient. */
    suspend fun run(context: Context): Outcome =
        changes.withLock {
            val directory = File(context.noBackupFilesDir, "ankiquest-donation")
            // An export left by a killed process.
            directory.deleteRecursively()
            settle()
            if (!sendWithdrawals()) {
                return Outcome.FAILED
            }
            // Without an ID nobody agreed, so the server is not even asked.
            if (storedId() == null) {
                return Outcome.NOTHING_DUE
            }
            val session = session() ?: return Outcome.NOTHING_DUE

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
                        if (recipient == Recipient.CAMPAIGN) {
                            campaignFailed(context, session)
                        }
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
        val key = sentKey(session.donor, collection, recipient)
        val prefs = AnkiDroidApp.sharedPrefs()
        if (TimeManager.time.intTimeMS() - prefs.getLong(key, 0L) in 0 until INTERVAL_MS) {
            return Outcome.NOTHING_DUE
        }
        if (!permits(session, recipient)) {
            return Outcome.STOPPED
        }
        if (withCol { donationReviews() } == 0L) {
            return Outcome.NOTHING_DUE
        }
        val newest = if (recipient == Recipient.CAMPAIGN) newestReview() else 0
        val lastKey = campaignKey(PREF_LAST_REVIEW, session.donor, collection)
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
        directory.mkdirs()
        val file = File(directory, "donation.colpkg")
        val reviews =
            withCol {
                exportDonation(file.absolutePath, collection)
                donationReviews()
            }
        val limit = if (recipient == Recipient.SERVER && session.donor is AnkiquestDonor.Code) MAX_BYTES_CODE else MAX_BYTES
        if (file.length() > limit) {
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
                    val wait = if (session.donor is AnkiquestDonor.Code) SERVER_INTERVAL_CODE_MS else SERVER_INTERVAL_MS
                    prefs.edit { putLong(key, TimeManager.time.intTimeMS() - INTERVAL_MS + wait) }
                    return Outcome.NOTHING_DUE
                }
            Recipient.CAMPAIGN -> {
                uploadToCampaign(session, collection, file)
                prefs.edit {
                    putLong(lastKey, newest)
                    remove(campaignKey(PREF_FAILURES, session.donor, collection))
                    remove(campaignKey(PREF_FAILED_AT, session.donor, collection))
                }
            }
        }
        prefs.edit { putLong(key, TimeManager.time.intTimeMS()) }
        return Outcome.DONATED
    }

    private fun campaignKey(
        name: String,
        donor: AnkiquestDonor,
        collection: String,
    ) = scopedKey(name, entry(donor, collection, Recipient.CAMPAIGN))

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

    /** Counts a day on which the campaign got nothing, and tells the player about the third in a row. */
    private fun campaignFailed(
        context: Context,
        session: Session,
    ) {
        val collection = session.activeId() ?: return
        val prefs = AnkiDroidApp.sharedPrefs()
        val now = TimeManager.time.intTimeMS()
        val at = campaignKey(PREF_FAILED_AT, session.donor, collection)
        if (now - prefs.getLong(at, 0) in 0 until FAILURE_INTERVAL_MS) {
            return
        }
        val key = campaignKey(PREF_FAILURES, session.donor, collection)
        val failures = prefs.getInt(key, 0) + 1
        prefs.edit {
            putInt(key, failures)
            putLong(at, now)
        }
        if (failures == FAILURES) {
            tellFailed(context)
        }
    }

    @SuppressLint("MissingPermission") // canPostNotifications covers it.
    private fun tellFailed(context: Context) {
        if (!canPostNotifications(context)) {
            return
        }
        val text = context.getString(R.string.aq_donation_failed)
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
        val donor = session.donor
        val request =
            donor
                .request(donor.path(collection))
                .header(DISCLOSURE_HEADER, AnkiquestDonationRule.DISCLOSURE.toString())
                .header(REVIEWS_HEADER, reviews.toString())
                .put(CheckedBody(session, collection, Recipient.SERVER, file))
                .build()
        donor.call(request, AnkiquestApi.Timeout.TRANSFER) { response ->
            val receipt = AnkiquestApi.jsonObject(response).getJSONObject("donation")
            if (receipt.getString("id") != collection) {
                throw IOException("The donation receipt names another collection")
            }
        }
    }

    /**
     * The campaign's broker, or null: this build sends the campaign nothing.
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
                .post(CheckedBody(session, collection, Recipient.CAMPAIGN, file, publish))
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
                    if (session.activeId() != collection || stopped(session.donor, collection, recipient)) {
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
