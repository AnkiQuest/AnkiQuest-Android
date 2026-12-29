// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.text.SpannableString
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.AtomicFile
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_CLIENT_TIMEOUT
import java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_NOT_FOUND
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

    @VisibleForTesting
    const val WITHDRAW_NAME = "ankiquestDonationWithdrawal"
    private const val PREF_STOPPED = "ankiquestDonationWithdrawals"
    private const val PREF_DONATED = "ankiquestDonationSent"
    private const val PREF_LAST_REVIEW = "ankiquestDonationLastReview"
    private const val PREF_FAILURES = "ankiquestDonationFailures"
    private const val PREF_FAILED_AT = "ankiquestDonationFailedAt"
    private const val PREF_TOO_LARGE = "ankiquestDonationTooLarge"
    private const val PREF_WAITING = "ankiquestDonationWaiting"
    private const val PREF_ASKED = "ankiquestDonationAsked"

    /** The enrolled donations this device knows, by owner and ID. A sync cannot remove them. */
    private const val PREF_BEGUN = "ankiquestDonationBegun"
    private const val DISCLOSURE_HEADER = "X-AnkiQuest-Disclosure"
    private const val REVIEWS_HEADER = "X-AnkiQuest-Reviews"

    /** The server's limit for the file. */
    @VisibleForTesting
    var maxBytes = 150L * 1024 * 1024

    /** The server's limit for a file without an account. */
    private const val MAX_BYTES_CODE = 50L * 1024 * 1024
    private const val CHUNK_BYTES = 64L * 1024
    private const val FREE_MS = 500L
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

    /** Without an account, the server's refusal may also be about other donors at this address. */
    private val SERVER_INTERVAL_CODE_MS = TimeUnit.DAYS.toMillis(1)

    /** How long a transfer runs on one answer from the server. */
    private val RECHECK_NS = TimeUnit.SECONDS.toNanos(20)

    class Stopped : IOException("The donation was stopped")

    private class TooLarge : IOException("The donation is too large")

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

    /** Forgets the ID and code nobody agreed to yet, as a restarted app would. */
    @VisibleForTesting
    fun forgetMemory() {
        candidate = Candidate()
    }

    /** A yes for a collection without reviews: registered with the server once it has some. */
    private class Waiting(
        val id: String,
        val owner: String,
        val disclosure: Int,
    )

    /** Null also when it needs a code this device doesn't have: a restored backup brings only the yes. */
    private fun waiting(): Waiting? =
        savedWaiting()?.takeIf { !it.owner.startsWith(AnkiquestDonor.CODE_KEY) || AnkiquestDonationCodes.find(it.id) != null }

    private fun savedWaiting(): Waiting? =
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

    /**
     * Whether the settings show the donation. Not when the server says it takes none and this
     * collection never had one; while that is unknown, they do.
     */
    suspend fun offered(): Boolean {
        if (refreshId() != candidate.id || earlierIds().isNotEmpty() || begun().isNotEmpty()) {
            return true
        }
        val account = signedIn()
        val donor = account ?: HomeAccount(server(), "", "")
        return (if (account == null) FEATURE_CODE else FEATURE) in AnkiquestCapabilities.current(donor) ||
            AnkiquestCapabilities.support(donor) == AnkiquestCapabilities.Support.LOADING
    }

    /** What the server says now, or null when it cannot be verified. */
    suspend fun check(): Decision? = session()?.lookup()?.also(::remember)

    /** An enrollment seen here can be withdrawn here later, also while the server cannot be asked. */
    private fun remember(decision: Decision) {
        val consent = decision.current() ?: return
        val entry = "${decision.session.donor.key}|${decision.session.activeId()}"
        if ((consent.server is RecipientConsent.Enrolled || consent.campaign is RecipientConsent.Enrolled) && entry !in begun()) {
            begin(entry)
        }
    }

    /** This collection's donation while [check] gets no answer about it, or null when there is none to stop. */
    suspend fun unverified(): String? {
        val stored = storedId() ?: return null
        val owner = begun().map { it.split('|') }.firstOrNull { it[1] == stored }?.first() ?: return null
        val donor = donor(owner, stored) ?: return null
        return stored.takeUnless { Recipient.entries.all { stopped(donor, stored, it) } }
    }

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

    /**
     * Asks at [moment] when the answers so far allow it. Without an ID in the collection nobody has
     * agreed on any device, so the server is only asked about one that is there.
     */
    suspend fun ask(
        activity: FragmentActivity,
        moment: Moment,
    ) {
        if (waiting() == null) {
            AnkiquestDonationPrompt.ask(activity, moment, question())
        }
    }

    @VisibleForTesting
    suspend fun question(): Decision? = if (storedId() == null) session()?.undecided() else check()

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

    /** The question's few sentences under [decision]; "Details" next to them opens the whole [disclosure]. */
    fun summary(
        context: Context,
        decision: Decision?,
    ): String {
        val text = context.getString(if (campaign == null) R.string.aq_donation_short_server else R.string.aq_donation_short)
        return if (needsCode(decision)) text + "\n\n" + context.getString(R.string.aq_donation_short_code) else text
    }

    /** Whether the donation runs without an account. After withdrawing from both, a signed-in player starts again with the account. */
    private fun needsCode(decision: Decision?): Boolean {
        val restarts = decision?.current() == Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)
        return decision?.session?.donor is AnkiquestDonor.Code && !(restarts && signedIn() != null)
    }

    /** What the player agrees to under [decision], with links to the privacy notice and campaign. */
    fun disclosure(
        context: Context,
        decision: Decision?,
    ): CharSequence {
        val code = needsCode(decision)
        val recipient = if (code && decision != null) decision.session.donor.server.server else signedIn()?.server ?: server()
        val operator = operator(context, recipient)
        val body =
            if (campaign == null) {
                context.getString(R.string.aq_donation_body_server, operator)
            } else {
                context.getString(R.string.aq_donation_body, context.getString(R.string.link_donation_campaign), operator)
            }
        val text =
            if (code) {
                body + "\n\n" + context.getString(R.string.aq_donation_body_code)
            } else {
                body
            }
        return SpannableString(text).also { Linkify.addLinks(it, Linkify.WEB_URLS) }
    }

    /** Who is responsible for AnkiQuest's copy. The app knows the name for ankiquest.org only; another server's own notice gives it. */
    private fun operator(
        context: Context,
        server: String,
    ): String {
        val text = if (server == AnkiquestAccount.DEFAULT_SERVER) R.string.aq_donation_operator else R.string.aq_donation_operator_other
        return context.getString(text, "$server/privacy")
    }

    fun followLinks(dialog: AlertDialog) {
        dialog.findViewById<TextView>(R.id.ankiquest_donation_message)?.movementMethod = LinkMovementMethod.getInstance()
    }

    /** Enrolls after the player agreed to the disclosure of [decision], and says so when that failed. [publish] is the box after it. */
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
        if (agreed.current() == Consent()) {
            // Left by an earlier yes the server never confirmed.
            Recipient.entries.forEach { resume(agreed.session.donor, collection, it) }
        }
        AnkiquestDonationPublication.answer(collection, publish)
        val confirmed = await(agreed) ?: enroll(agreed, event)
        if (confirmed == null) {
            AnkiquestDonationPublication.clear(collection)
        }
        return confirmed
    }

    /** The answer about publication, or null when the campaign gets nothing under [decision]. */
    suspend fun publication(decision: Decision): AnkiquestDonationPublication.Choice? {
        if (campaign == null || !donating(decision, Recipient.CAMPAIGN)) {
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
            if (campaign == null) {
                stop(decision.session.donor, requested, Recipient.CAMPAIGN)
            }
            AnkiDroidApp.sharedPrefs().edit(commit = true) { putString(PREF_WAITING, waiting.toString()) }
            decision
        }

    /** Stores the code of [session] before anyone relies on it. True for an account, which has none. */
    private fun keepCode(session: Session): Boolean {
        val donor = session.donor as? AnkiquestDonor.Code ?: return true
        val requested = session.activeId() ?: return false
        return AnkiquestDonationCodes.save(AnkiquestDonationCodes.Entry(requested, donor.code, donor.server.server))
    }

    private fun begun(): Set<String> = AnkiDroidApp.sharedPrefs().getStringSet(PREF_BEGUN, null).orEmpty()

    @Synchronized
    private fun begin(entry: String) = AnkiDroidApp.sharedPrefs().edit(commit = true) { putStringSet(PREF_BEGUN, begun() + entry) }

    @Synchronized
    private fun end(entry: String) = AnkiDroidApp.sharedPrefs().edit(commit = true) { putStringSet(PREF_BEGUN, begun() - entry) }

    /** Ends a yes the server never learned of, so a withdrawal from it has nobody to go to. */
    private fun dropWaiting(waiting: Waiting) {
        val entry = "${waiting.owner}|${waiting.id}"
        if (entry !in begun()) {
            Recipient.entries.forEach { resume("$entry|${it.name.lowercase()}") }
        }
        stopWaiting()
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
            dropWaiting(waiting)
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
            dropWaiting(waiting)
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
        begin("${decision.session.donor.key}|$requested")
        // The server always enrolls both recipients. This player only read about AnkiQuest.
        if (campaign == null) {
            stop(decision.session.donor, requested, Recipient.CAMPAIGN)
        }
        val confirmed = decision.session.enroll()?.takeIf { it.current() == wanted.consent } ?: return null
        if (campaign == null) {
            return send(decision.session, requested, Recipient.CAMPAIGN) ?: confirmed
        }
        AnkiquestDonationPublication.claim(requested)
        return confirmed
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
        // Before anything that can wait: the player may close the screen or the app now.
        withdrawLater(context)
        return withContext(NonCancellable) {
            if (recipient == Recipient.CAMPAIGN) {
                AnkiquestDonationPublication.clear(collection)
            }
            changes.withLock {
                if (waiting()?.id == collection && storedId() == null) {
                    // The server knows nothing of it yet. It learns of one withdrawal right after the enrollment.
                    if (Recipient.entries.all { stopped(session.donor, collection, it) }) {
                        Recipient.entries.forEach { resume(session.donor, collection, it) }
                        stopWaiting()
                    }
                    return@withContext decision
                }
                send(session, collection, recipient)
            }
        }
    }

    /** Sends the withdrawals the server has not confirmed, and nothing else. Returns whether none is left. */
    suspend fun withdrawPending(): Boolean =
        changes.withLock {
            val sent = sendWithdrawals().isEmpty()
            endLeft() && sent
        }

    private fun leftFile() = AtomicFile(File(AnkiDroidApp.instance.noBackupFilesDir, "ankiquest-donation-left"))

    /** The accounts that signed out here before the server had their withdrawals. Holds credentials: never log it. */
    @Synchronized
    private fun left(): List<HomeAccount> =
        try {
            val rows = JSONArray(leftFile().readFully().decodeToString())
            (0 until rows.length()).map { rows.getJSONArray(it) }.map { HomeAccount(it.getString(0), it.getString(1), it.getString(2)) }
        } catch (_: IOException) {
            emptyList()
        } catch (_: JSONException) {
            emptyList()
        }

    @Synchronized
    private fun keepLeft(accounts: List<HomeAccount>): Boolean {
        val file = leftFile()
        if (accounts.isEmpty()) {
            file.delete()
            return !file.baseFile.exists()
        }
        return try {
            val rows = JSONArray(accounts.map { JSONArray(listOf(it.server, it.user, it.token)) })
            file.writeDonationBytes(rows.toString().encodeToByteArray())
            true
        } catch (_: IOException) {
            Timber.w("AnkiQuest could not keep a sign-in for the withdrawal")
            false
        }
    }

    private fun unsent(owner: String): Boolean {
        val waiting = waiting()?.id
        return stops(AnkiDroidApp.sharedPrefs()).map { it.split('|') }.any { (of, collection) -> of == owner && collection != waiting }
    }

    /**
     * [account] signs out here. Returns whether its session must live on because the server doesn't
     * have a withdrawal yet: the worker sends that, does nothing else with it, and then ends the session.
     */
    fun leave(
        context: Context,
        account: HomeAccount,
    ): Boolean {
        if (account.token.isEmpty() || !unsent(account.notificationAccount) || !keepLeft(left() + account)) {
            return false
        }
        withdrawLater(context)
        return true
    }

    /** Ends the sessions kept by [leave] that have nothing left to send. Returns whether none remains. */
    private suspend fun endLeft(): Boolean {
        for (account in left()) {
            val ended =
                try {
                    // Without a current session here the token no longer works, so nothing can be sent with it either.
                    account.token == signedIn()?.token || endSession(account)
                } catch (e: AnkiquestHttpException) {
                    e.code == HTTP_UNAUTHORIZED
                } catch (_: IOException) {
                    false
                } catch (_: JSONException) {
                    false
                }
            if (ended) {
                keepLeft(left() - account)
            }
        }
        return left().isEmpty()
    }

    private suspend fun endSession(account: HomeAccount): Boolean {
        val donor = AnkiquestDonor.Account(account, left = true)
        val path = "api/devices/${account.encodedUser}"
        val current = AnkiquestAccountSettings.Device.list(donor.json("GET", path, null)).firstOrNull { it.current }
        if (unsent(account.notificationAccount)) {
            return false
        }
        if (current != null) {
            donor.json("POST", path, JSONObject().put("action", "sign_out").put("id", current.id))
        }
        return true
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
        if (consent == Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)) {
            end("${session.donor.key}|$collection")
        }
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

    private fun resume(
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) = resume(entry(donor, collection, recipient))

    @Synchronized
    private fun resume(entry: String) {
        val prefs = AnkiDroidApp.sharedPrefs()
        prefs.edit(commit = true) { putStringSet(PREF_STOPPED, stops(prefs) - entry) }
    }

    /**
     * Sends the withdrawals the server has not confirmed, also those made under an ID the
     * collection had before a sync. Returns the IDs that still have one which can be sent from here.
     */
    private suspend fun sendWithdrawals(): Set<String> {
        val waiting = waiting()?.id
        return stops(AnkiDroidApp.sharedPrefs())
            .mapNotNull { stop ->
                val (owner, collection, recipient) = stop.split('|')
                val donor =
                    if (collection == waiting) {
                        null
                    } else {
                        donor(owner, collection)
                            ?: left().firstOrNull { it.notificationAccount == owner }?.let { AnkiquestDonor.Account(it, left = true) }
                    }
                donor?.let { Triple(it, collection, Recipient.valueOf(recipient.uppercase())) }
            }.filter { (donor, collection, recipient) -> send(Session(donor) { collection }, collection, recipient) == null }
            .map { (_, collection) -> collection }
            .toSet()
    }

    /** Who can act here for the donation [collection] of [owner], or null. */
    private fun donor(
        owner: String,
        collection: String,
    ): AnkiquestDonor? =
        if (owner.startsWith(AnkiquestDonor.CODE_KEY)) {
            AnkiquestDonationCodes.find(collection)?.let(::donor)
        } else {
            // Another account's wait until it signs in here again.
            signedIn()?.takeIf { it.notificationAccount == owner }?.let { AnkiquestDonor.Account(it) }
        }

    /**
     * The donations this device knows whose ID the collection no longer has. A sync that takes the
     * other side's settings removes it, and the server doesn't know. The ID never goes back by itself:
     * the collection may be another one now. One that another device withdrew is over.
     */
    suspend fun lost(): List<String> {
        val stored = storedId()
        val lost =
            begun().filter { entry ->
                val (owner, collection) = entry.split('|')
                val donor = if (collection == stored) null else donor(owner, collection)
                if (donor == null || Recipient.entries.all { stopped(donor, collection, it) }) {
                    return@filter false
                }
                val consent = Session(donor) { collection }.lookup()?.current()
                val over = consent == Consent(RecipientConsent.OptedOut, RecipientConsent.OptedOut)
                if (over) {
                    end(entry)
                }
                !over
            }
        return lost.map { it.substringAfter('|') }
    }

    /** Withdraws the donation [collection] of [lost] or [unverified] from both recipients. Returns whether the server confirmed it. */
    suspend fun withdrawLost(
        context: Context,
        collection: String,
    ): Boolean {
        val owner = begun().map { it.split('|') }.firstOrNull { it[1] == collection }?.first() ?: return false
        val donor = donor(owner, collection) ?: return false
        Recipient.entries.forEach { stop(donor, collection, it) }
        withdrawLater(context)
        return withContext(NonCancellable) {
            // The campaign needs the ID to delete what it already has.
            withCol {
                val earlier = config.get<List<String>>(EARLIER_KEY).orEmpty()
                if (collection !in earlier && collection != config.get<String>(COLLECTION_KEY)) {
                    config.set(EARLIER_KEY, earlier + collection)
                }
            }
            changes.withLock { Recipient.entries.map { send(Session(donor) { collection }, collection, it) != null }.all { it } }
        }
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
            if (!movable() || storedId() in sendWithdrawals()) {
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
                val last = prefs.getLong(recipientKey(PREF_LAST_REVIEW, donor(entry), entry.id, Recipient.CAMPAIGN), 0)
                putLong(recipientKey(PREF_LAST_REVIEW, donor, entry.id, Recipient.CAMPAIGN), last)
            }
            begin("${donor.key}|${entry.id}")
            end("${donor(entry).key}|${entry.id}")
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
            // One under another ID has its own work and must not hold up this collection.
            if (storedId() in sendWithdrawals()) {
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
        // A failure waits a day, whatever made this run start.
        val failedAt = prefs.getLong(recipientKey(PREF_FAILED_AT, session.donor, collection, recipient), 0)
        if (TimeManager.time.intTimeMS() - failedAt in 0 until RETRY_MS) {
            return Outcome.NOTHING_DUE
        }
        if (!permits(session, recipient)) {
            return Outcome.STOPPED
        }
        if (withCol { donationReviews() } == 0L) {
            return Outcome.NOTHING_DUE
        }
        val newest = if (recipient == Recipient.CAMPAIGN) newestReview() else 0
        val lastKey = recipientKey(PREF_LAST_REVIEW, session.donor, collection, recipient)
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
        val sent = sentKey(session.donor, collection, recipient)
        val failures = recipientKey(PREF_FAILURES, session.donor, collection, recipient)
        val failedAt = recipientKey(PREF_FAILED_AT, session.donor, collection, recipient)
        val tooLarge = recipientKey(PREF_TOO_LARGE, session.donor, collection, recipient)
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
        return AnkiDroidApp.sharedPrefs().getBoolean(recipientKey(PREF_TOO_LARGE, decision.session.donor, collection, recipient), false)
    }

    /** Exports the donation and sends it to [recipient]. */
    private suspend fun transfer(
        session: Session,
        collection: String,
        recipient: Recipient,
        directory: File,
    ): Outcome {
        val key = sentKey(session.donor, collection, recipient)
        val prefs = AnkiDroidApp.sharedPrefs()
        directory.mkdirs()
        val file = File(directory, "donation.colpkg")
        val reviews =
            withCol {
                exportDonation(file.absolutePath, collection)
                donationReviews()
            }
        val code = recipient == Recipient.SERVER && session.donor is AnkiquestDonor.Code
        if (file.length() > if (code) minOf(MAX_BYTES_CODE, maxBytes) else maxBytes) {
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
                    val wait = if (session.donor is AnkiquestDonor.Code) SERVER_INTERVAL_CODE_MS else SERVER_INTERVAL_MS
                    prefs.edit { putLong(key, TimeManager.time.intTimeMS() - INTERVAL_MS + wait) }
                    return Outcome.NOTHING_DUE
                }
            Recipient.CAMPAIGN -> uploadToCampaign(session, collection, file)
        }
        prefs.edit { putLong(key, TimeManager.time.intTimeMS()) }
        return Outcome.DONATED
    }

    private fun recipientKey(
        name: String,
        donor: AnkiquestDonor,
        collection: String,
        recipient: Recipient,
    ) = scopedKey(name, entry(donor, collection, recipient))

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
        val donor = session.donor
        val request =
            donor
                .request(donor.path(collection))
                .header(DISCLOSURE_HEADER, AnkiquestDonationRule.DISCLOSURE.toString())
                .header(REVIEWS_HEADER, reviews.toString())
                .put(CheckedBody(session, collection, Recipient.SERVER, file, coroutineContext.job))
                .build()
        donor.call(request, AnkiquestApi.Timeout.TRANSFER) { response ->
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
                    if (session.activeId() != collection || stopped(session.donor, collection, recipient)) {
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
        if (stops(AnkiDroidApp.sharedPrefs()).isNotEmpty() || left().isNotEmpty()) {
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
