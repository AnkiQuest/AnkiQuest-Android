// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.common.time.TimeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

/**
 * Player preferences kept the same on every device through `/api/settings/{user}`, on servers that
 * list [FEATURE]. The keys and the merge cases are `tests/fixtures/synced_settings.json` in
 * AnkiQuest-Server, shared with the desktop add-on. Each synced preference remembers when it last
 * changed on this phone, and the newer side wins, key by key.
 */
internal object AnkiquestSettingsSync {
    private const val FEATURE = "settings_sync"

    /** This device's switch; never synced. */
    const val PREF_SWITCH = "ankiquestSyncSettings"

    /** Shared key -> the value last seen here and when it changed on this phone; 0 for a value chosen before sync existed. */
    @VisibleForTesting
    internal const val PREF_CHANGED = "ankiquestSyncedSettingsChanged"

    /** The regular poll syncs at most this often for one account. */
    private const val POLL_INTERVAL_MS = 60_000L

    /** Whose private settings the preferences hold: an account's [HomeAccount.notificationAccount], or [SIGNED_OUT]. */
    private const val PREF_OWNER = "ankiquestPrivateOwner"

    /** Account -> shared key -> {value, at}: each account's private settings while another is signed in. */
    private const val PREF_ACCOUNTS = "ankiquestPrivateAccounts"

    /** Shared key -> {value, at}: what was made while signed out. It stays on this phone until added to an account. */
    private const val PREF_SIGNED_OUT = "ankiquestPrivateSignedOut"

    /** [PREF_OWNER] when no one is signed in. */
    private const val SIGNED_OUT = ""

    /** The preferences that say who is signed in. */
    private val ACCOUNT_PREFS = setOf(AnkiquestPreferences.PREF_URL, AnkiquestPreferences.PREF_USER, AnkiquestPreferences.PREF_TOKEN)

    /** How a preference keeps its value on this phone. */
    private enum class Storage {
        BOOLEAN,

        /** A whole number kept as text, as a ListPreference does. */
        NUMBER_TEXT,

        /** A countdown list kept as JSON text; synced as a JSON array. */
        COUNTDOWNS,

        /** The optimize reminder's state kept as JSON text; synced as a JSON object. */
        OPTIMIZE_REMINDER,

        /** The account's choice of when to ask about donating study data. */
        DONATION_PROMPT,
    }

    /** The synced keys this app has, with the preferences that hold them. */
    enum class Setting(
        val key: String,
        val pref: String,
        val default: Any,
        private val storage: Storage,
        private val range: IntRange? = null,
        /** The server feature this key needs besides settings sync, if any. */
        val feature: String? = null,
    ) {
        NOTIFY_RANK("notify_rank", AnkiquestNotifier.PREF_RANK, true, Storage.BOOLEAN),
        STREAK_WARNING_HOURS(
            "streak_warning_hours",
            AnkiquestNotifier.PREF_STREAK_HOURS,
            AnkiquestNotifier.DEFAULT_STREAK_HOURS.toInt(),
            Storage.NUMBER_TEXT,
            0..12,
        ),
        SESSION_SUMMARY("session_summary", AnkiquestPreferences.PREF_SESSION_SUMMARY, true, Storage.BOOLEAN),
        MOOD_ICON("mood_icon", AnkiquestIcon.PREF_ENABLED, true, Storage.BOOLEAN),
        OPEN_TODAY("open_today", AnkiquestNavigation.PREF_OPEN_TODAY, false, Storage.BOOLEAN),
        ASK_TO_SHARE_DECKS("ask_to_share_decks", AnkiquestPreferences.PREF_ASK_DECK_SHARE, true, Storage.BOOLEAN),
        STREAK_CUE("streak_cue", AnkiquestStreakCue.PREF_ENABLED, true, Storage.BOOLEAN),
        COUNTDOWNS(
            "countdowns",
            AnkiquestCountdowns.PREF_COUNTDOWNS,
            AnkiquestCountdowns.Countdowns.EMPTY,
            Storage.COUNTDOWNS,
            feature = AnkiquestCountdowns.FEATURE,
        ),
        OPTIMIZE_REMINDER(
            "optimize_reminder",
            AnkiquestOptimizeReminder.PREF_STATE,
            AnkiquestOptimizeReminder.State.On,
            Storage.OPTIMIZE_REMINDER,
        ),
        DONATION_PROMPT("donation_prompt", "ankiquestDonationPrompt", DonationPrompt.Unasked, Storage.DONATION_PROMPT),
        ;

        /** Whether this app can use [value] for this setting. */
        fun usable(value: Any?): Boolean =
            when (storage) {
                Storage.BOOLEAN -> value is Boolean
                Storage.NUMBER_TEXT -> value is Int && range?.contains(value) != false
                Storage.COUNTDOWNS -> value is AnkiquestCountdowns.Countdowns
                Storage.OPTIMIZE_REMINDER -> value is AnkiquestOptimizeReminder.State
                Storage.DONATION_PROMPT -> value is DonationPrompt
            }

        /** [raw] from JSON as this app keeps it; a value it cannot use stays as it is, so [usable] refuses it. */
        fun decode(raw: Any): Any =
            when (storage) {
                Storage.COUNTDOWNS -> AnkiquestCountdowns.parse(raw) ?: raw
                Storage.OPTIMIZE_REMINDER -> AnkiquestOptimizeReminder.parse(raw) ?: raw
                Storage.DONATION_PROMPT -> DonationPrompt.parse(raw) ?: raw
                Storage.BOOLEAN, Storage.NUMBER_TEXT -> raw
            }

        /** [value] as JSON. */
        fun encode(value: Any): Any =
            when (storage) {
                Storage.COUNTDOWNS -> (value as AnkiquestCountdowns.Countdowns).toJson()
                Storage.OPTIMIZE_REMINDER -> AnkiquestOptimizeReminder.encode(value as AnkiquestOptimizeReminder.State)
                Storage.DONATION_PROMPT -> (value as DonationPrompt).toJson()
                Storage.BOOLEAN, Storage.NUMBER_TEXT -> value
            }

        /** The value in [prefs]; one this app cannot use counts as the default. */
        fun read(prefs: SharedPreferences): Any {
            val value =
                try {
                    when (storage) {
                        Storage.BOOLEAN -> prefs.getBoolean(pref, default as Boolean)
                        Storage.NUMBER_TEXT -> prefs.getString(pref, null)?.toIntOrNull() ?: default
                        Storage.COUNTDOWNS -> AnkiquestCountdowns.read(prefs)
                        Storage.OPTIMIZE_REMINDER -> AnkiquestOptimizeReminder.state(prefs)
                        Storage.DONATION_PROMPT -> DonationPrompt.parse(json(prefs, pref)) ?: default
                    }
                } catch (_: ClassCastException) {
                    default
                }
            return if (usable(value)) value else default
        }

        fun write(
            editor: SharedPreferences.Editor,
            value: Any,
        ) {
            when (storage) {
                Storage.BOOLEAN -> editor.putBoolean(pref, value as Boolean)
                Storage.NUMBER_TEXT -> editor.putString(pref, value.toString())
                Storage.COUNTDOWNS, Storage.OPTIMIZE_REMINDER, Storage.DONATION_PROMPT -> editor.putString(pref, encode(value).toString())
            }
        }
    }

    /**
     * Countdown names, reminder dismissals and donation prompt choices belong to the account.
     */
    private val PRIVATE = listOf(Setting.COUNTDOWNS, Setting.OPTIMIZE_REMINDER, Setting.DONATION_PROMPT)

    /** The offer to add countdowns made while signed out to the account just signed into. */
    enum class Offer {
        NONE,

        /** Signed in; wait until the account's settings have synced, so adding to its list keeps the server's. */
        AFTER_SYNC,

        /** The account's list is known; Home asks. */
        READY,
    }

    /** What starts a sync. */
    enum class Trigger {
        /** The app started; asks the server for its features when they are old. */
        START,

        /** The regular poll, after sign-in too; skipped when one ran for this account within [POLL_INTERVAL_MS]. */
        POLL,

        /** A synced preference or the switch changed here; waits for a running sync instead of skipping. */
        CHANGE,
    }

    /** This phone's value of a setting and when it last changed here. */
    data class Local(
        val value: Any,
        val changedAt: Long,
    )

    /** A `{value, updated_at}` entry as the server sends and receives it. */
    data class Entry(
        val value: Any,
        val updatedAt: Long,
    )

    /** Whether a sync that began for an account may still send requests or apply an answer. */
    private enum class Gate {
        OPEN,

        /** The switch went off; values and change times stay here and go out once it is on again. */
        SWITCHED_OFF,

        /** Another account signed in, or none. */
        ACCOUNT_CHANGED,
    }

    /** This phone's value and change time after a merge, and what to send ([push]), if anything. */
    data class Merged(
        val value: Any,
        val changedAt: Long,
        val push: Entry?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = Mutex()
    private val lock = Any()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key -> changed(prefs, key) }

    @Volatile
    private var app: Application? = null

    /** The account scope and time of the last sync, for [Trigger.POLL]. */
    @Volatile
    private var last: Pair<String, Long>? = null

    /** Where the offer of signed-out countdowns stands; reset by each sign-in and sign-out. */
    @Volatile
    var offer = Offer.NONE
        private set

    /** Follows changes to synced preferences and syncs once for the app's start. */
    fun start(app: Application) {
        listen(app)
        switchOwner()
        scope.launch { sync(app, Trigger.START) }
    }

    /**
     * Puts the private settings away with the account they belong to, or on this phone when signed
     * out, and brings back those of whoever is signed in now; an account seen for the first time
     * starts from the defaults, which a sync never sends. A new token for the same account keeps them.
     * The first time, they belong to whoever is signed in.
     */
    fun switchOwner(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()) {
        synchronized(lock) {
            val now = ownerOf(prefs)
            val before = text(prefs, PREF_OWNER)
            if (before == now) {
                return
            }
            if (before == null) {
                prefs.edit { putString(PREF_OWNER, now) }
                return
            }

            // Put the old owner's values away.
            val records = records(prefs).toMutableMap()
            val outgoing = JSONObject()
            for (setting in PRIVATE) {
                val value = setting.read(prefs)
                val at = records[setting]?.takeIf { it.value == value }?.changedAt ?: 0L
                outgoing.put(setting.key, JSONObject().put("value", setting.encode(value)).put("at", at))
            }
            val accounts = json(prefs, PREF_ACCOUNTS)
            val signedOut = if (before == SIGNED_OUT) outgoing else json(prefs, PREF_SIGNED_OUT)
            if (before != SIGNED_OUT) {
                accounts.put(before, outgoing)
            }

            // Bring the new owner's values back, or the defaults.
            val saved = if (now == SIGNED_OUT) signedOut else accounts.optJSONObject(now) ?: JSONObject()
            prefs.edit {
                for (setting in PRIVATE) {
                    val local = stored(setting, saved.optJSONObject(setting.key))
                    setting.write(this, local.value)
                    records[setting] = local
                }
                putString(PREF_CHANGED, encode(records))
                putString(PREF_ACCOUNTS, accounts.toString())
                putString(PREF_SIGNED_OUT, signedOut.toString())
                putString(PREF_OWNER, now)
            }

            // Signing in offers what was made while signed out, after the poll that follows sign-in has
            // synced; with the switch off this phone's list is the account's.
            offer =
                when {
                    now == SIGNED_OUT -> Offer.NONE
                    enabled(prefs) -> Offer.AFTER_SYNC
                    else -> Offer.READY
                }
        }
    }

    /** Whose private settings [prefs] are for: the signed-in [HomeAccount.notificationAccount], or [SIGNED_OUT]. */
    fun ownerOf(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()): String =
        HomeAccount.current(prefs)?.takeIf { it.token.isNotEmpty() }?.notificationAccount ?: SIGNED_OUT

    /**
     * Runs [edit] on the private settings of [owner], from [ownerOf] when the player acted. Under the
     * lock a sync applies its answer with, so nothing is written when another account signed in
     * meanwhile. Returns whether [edit] ran.
     */
    fun editAs(
        prefs: SharedPreferences,
        owner: String,
        edit: () -> Unit,
    ): Boolean =
        synchronized(lock) {
            switchOwner(prefs)
            if (ownerOf(prefs) != owner) {
                return false
            }
            edit()
            true
        }

    /** The value of private [setting] made while signed out; an unusable one counts as the default. */
    fun signedOut(
        setting: Setting,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ): Any = synchronized(lock) { stored(setting, json(prefs, PREF_SIGNED_OUT).optJSONObject(setting.key)).value }

    /** Keeps [value] as private [setting]'s signed-out value, as after adding the rest to an account. */
    fun keepSignedOut(
        setting: Setting,
        value: Any,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ) = synchronized(lock) {
        val signedOut = json(prefs, PREF_SIGNED_OUT)
        val at = signedOut.optJSONObject(setting.key)?.optLong("at", 0L) ?: 0L
        signedOut.put(setting.key, JSONObject().put("value", setting.encode(value)).put("at", at))
        prefs.edit { putString(PREF_SIGNED_OUT, signedOut.toString()) }
    }

    /**
     * Saves [after] in place of [before], the list a form was opened on, for [account]. Under the
     * lock a sync applies its answer with, so nothing is written when the account or the list
     * changed meanwhile. Returns whether it was saved.
     */
    fun editCountdowns(
        prefs: SharedPreferences,
        account: HomeAccount?,
        before: AnkiquestCountdowns.Countdowns,
        after: AnkiquestCountdowns.Countdowns,
    ): Boolean =
        synchronized(lock) {
            switchOwner(prefs)
            if (HomeAccount.current(prefs)?.scope != account?.scope || AnkiquestCountdowns.read(prefs) != before) {
                return false
            }
            AnkiquestCountdowns.write(prefs, after)
            true
        }

    /** Whether Home should ask now; asks once per sign-in. */
    fun takeOffer(): Boolean {
        if (offer != Offer.READY) {
            return false
        }
        offer = Offer.NONE
        return true
    }

    /** Asks again after the next sync, as when a list changed while the question was open. */
    fun askAgain() {
        offer = Offer.AFTER_SYNC
    }

    /** The offer may be made once the account's list is known. */
    private fun ready() {
        if (offer == Offer.AFTER_SYNC) {
            offer = Offer.READY
        }
    }

    /** A put-away `{value, at}`; an unusable value counts as the default, changed at 0. */
    private fun stored(
        setting: Setting,
        entry: JSONObject?,
    ): Local {
        val found = entry?.takeIf { it.has("value") } ?: return Local(setting.default, 0)
        val value = setting.decode(number(found.get("value")))
        val at = found.optLong("at", -1)
        if (!setting.usable(value) || at < 0) {
            return Local(setting.default, 0)
        }
        return Local(value, at)
    }

    private fun text(
        prefs: SharedPreferences,
        key: String,
    ): String? =
        try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }

    private fun json(
        prefs: SharedPreferences,
        key: String,
    ): JSONObject =
        try {
            JSONObject(text(prefs, key) ?: "{}")
        } catch (_: JSONException) {
            JSONObject()
        }

    /** Records the time of each change to a synced preference and syncs it. */
    @VisibleForTesting
    internal fun listen(app: Application) {
        this.app = app
        AnkiDroidApp.sharedPrefs().registerOnSharedPreferenceChangeListener(listener)
    }

    /** Whether this phone syncs its settings. */
    fun enabled(prefs: SharedPreferences = AnkiDroidApp.sharedPrefs()): Boolean =
        try {
            prefs.getBoolean(PREF_SWITCH, true)
        } catch (_: ClassCastException) {
            true
        }

    /**
     * Merges one setting: [remote] is the server's entry, null when it has none. Cases:
     * `client_merge` in the shared fixture.
     */
    fun merge(
        setting: Setting,
        local: Local,
        remote: Entry?,
    ): Merged {
        // The server's value wins a tie, as the server keeps the stored value then.
        if (remote != null && remote.updatedAt >= local.changedAt) {
            if (!setting.usable(remote.value)) {
                return Merged(local.value, local.changedAt, null)
            }
            return Merged(remote.value, remote.updatedAt, null)
        }

        // A value chosen before sync existed goes up only when it differs from the default.
        if (remote == null && local.changedAt == 0L && local.value == setting.default) {
            return Merged(local.value, local.changedAt, null)
        }
        return Merged(local.value, local.changedAt, Entry(local.value, local.changedAt))
    }

    /** Reads the server's settings, sends newer ones from here and applies newer ones from there. Never throws. */
    suspend fun sync(
        context: Context,
        trigger: Trigger,
    ) {
        try {
            when (trigger) {
                Trigger.CHANGE -> running.withLock { once(context, trigger) }
                Trigger.START, Trigger.POLL -> {
                    if (!running.tryLock()) {
                        return
                    }
                    try {
                        once(context, trigger)
                    } finally {
                        running.unlock()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "ankiquest settings sync failed")
        }
    }

    private suspend fun once(
        context: Context,
        trigger: Trigger,
    ) {
        val account = HomeAccount.current()?.takeIf { it.token.isNotEmpty() } ?: return

        // With the switch off this phone's list is the account's, so the offer need not wait.
        when (gate(account)) {
            Gate.OPEN -> {}
            Gate.SWITCHED_OFF -> return ready()
            Gate.ACCOUNT_CHANGED -> return
        }
        if (!supported(account, trigger) || throttled(account, trigger)) {
            return
        }
        last = account.scope to TimeManager.time.intTimeMS()

        // Merge every key this server keeps against what it has.
        val features = AnkiquestCapabilities.features(account)
        val synced = Setting.entries.filter { it.feature == null || it.feature in features }
        val start = locals(account) ?: return
        val remote = read(account) ?: return
        val merged =
            synced.associateWith { setting ->
                val found = remote[setting.key]?.let { Entry(setting.decode(it.value), it.updatedAt) }
                merge(setting, start.getValue(setting), found)
            }
        val stamps = merged.mapValuesTo(mutableMapOf<Setting, Long>()) { it.value.changedAt }
        val push = merged.mapNotNull { (setting, result) -> result.push?.let { setting to it } }.toMap()

        // Keep the server's time for what it stored, so a fast clock here does not resend forever.
        if (push.isNotEmpty()) {
            val saved = write(account, push) ?: return
            for ((setting, sent) in push) {
                val stored = saved[setting.key] ?: continue
                if (setting.decode(stored.value) == sent.value) {
                    stamps[setting] = stored.updatedAt
                }
            }
        }
        settle(context, account, start, merged, stamps)
    }

    /** Whether [account]'s server syncs settings; a change does not wait for the server to say so. */
    private suspend fun supported(
        account: HomeAccount,
        trigger: Trigger,
    ): Boolean =
        when (trigger) {
            Trigger.CHANGE -> AnkiquestCapabilities.has(account, FEATURE)
            Trigger.START, Trigger.POLL -> FEATURE in AnkiquestCapabilities.current(account)
        }

    private fun throttled(
        account: HomeAccount,
        trigger: Trigger,
    ): Boolean {
        if (trigger != Trigger.POLL) {
            return false
        }
        val (lastScope, at) = last ?: return false
        return lastScope == account.scope && TimeManager.time.intTimeMS() - at in 0 until POLL_INTERVAL_MS
    }

    /**
     * Each setting's value here and its change time; a change made while nothing listened counts as
     * made now. Null when [account] is no longer the one signed in. The private settings are switched
     * to the signed-in account first, so a sync never reads the previous player's.
     */
    private fun locals(account: HomeAccount): Map<Setting, Local>? =
        synchronized(lock) {
            val prefs = AnkiDroidApp.sharedPrefs()
            switchOwner(prefs)
            if (gate(account, prefs) != Gate.OPEN) {
                return null
            }
            val records = records(prefs)
            val now = TimeManager.time.intTimeMS()
            val result =
                Setting.entries.associateWith { setting ->
                    val value = setting.read(prefs)
                    val record = records[setting]
                    when {
                        record == null -> Local(value, 0)
                        record.value == value -> record
                        else -> Local(value, now)
                    }
                }
            if (result != records) {
                save(prefs, result)
            }
            result
        }

    /**
     * Applies a finished sync. Dropped unless [gate] is still open; a setting changed here meanwhile
     * keeps its value and time, and the next sync sends it. Settings this server does not keep are left as they are.
     */
    private fun settle(
        context: Context,
        account: HomeAccount,
        start: Map<Setting, Local>,
        merged: Map<Setting, Merged>,
        stamps: Map<Setting, Long>,
    ) {
        val applied = mutableSetOf<Setting>()
        synchronized(lock) {
            val prefs = AnkiDroidApp.sharedPrefs()
            if (gate(account, prefs) != Gate.OPEN) {
                return
            }
            val records = records(prefs).toMutableMap()
            prefs.edit {
                for (setting in merged.keys) {
                    val before = start.getValue(setting)
                    if (setting.read(prefs) != before.value || records[setting] != before) {
                        continue
                    }
                    val value = merged.getValue(setting).value
                    records[setting] = Local(value, stamps.getValue(setting))
                    if (value != before.value) {
                        setting.write(this, value)
                        applied += setting
                    }
                }
                putString(PREF_CHANGED, encode(records))
            }
        }

        // The offer waits until the account's countdowns have synced.
        if (Setting.COUNTDOWNS in merged) {
            ready()
        }

        // The launcher icon follows its setting at once, as it does when changed in settings.
        if (Setting.MOOD_ICON in applied) {
            AnkiquestIcon.refresh(context, TimeManager.time.intTimeMS())
        }
    }

    /** Checked before each request and before applying an answer, as the switch or account can change at every wait. */
    private fun gate(
        account: HomeAccount,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ): Gate =
        when {
            HomeAccount.current(prefs)?.scope != account.scope -> Gate.ACCOUNT_CHANGED
            !enabled(prefs) -> Gate.SWITCHED_OFF
            else -> Gate.OPEN
        }

    /** Records the time of a change made here and syncs it; [prefs] are the ones that changed. */
    private fun changed(
        prefs: SharedPreferences,
        key: String?,
    ) {
        val context = app ?: return
        if (key in ACCOUNT_PREFS) {
            switchOwner(prefs)
            return
        }
        if (key == PREF_SWITCH) {
            if (enabled(prefs)) {
                scope.launch { sync(context, Trigger.CHANGE) }
            }
            return
        }
        val setting = Setting.entries.firstOrNull { it.pref == key } ?: return
        if (note(setting, prefs) && enabled(prefs)) {
            scope.launch { sync(context, Trigger.CHANGE) }
        }
    }

    /** Stamps [setting] with the current time unless its value is the one last seen, as after a sync applied it. */
    @VisibleForTesting
    internal fun note(
        setting: Setting,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ): Boolean =
        synchronized(lock) {
            // A change is the signed-in account's; put the previous one's away first.
            switchOwner(prefs)
            val value = setting.read(prefs)
            val records = records(prefs)
            if (records[setting]?.value == value) {
                return false
            }
            save(prefs, records + (setting to Local(value, TimeManager.time.intTimeMS())))
            true
        }

    /** The server's entries; null when [gate] closed before the request went out. */
    private suspend fun read(account: HomeAccount): Map<String, Entry>? = call(account, "GET", null)?.let { entries(it) }

    /** The server's entries after storing [push]; null when [gate] closed before the request went out. */
    private suspend fun write(
        account: HomeAccount,
        push: Map<Setting, Entry>,
    ): Map<String, Entry>? {
        val settings = JSONObject()
        for ((setting, entry) in push) {
            settings.put(setting.key, JSONObject().put("value", setting.encode(entry.value)).put("updated_at", entry.updatedAt))
        }
        return call(account, "PUT", JSONObject().put("settings", settings))?.let { entries(it) }
    }

    /**
     * One request for [account], which must still be the signed-in one when it is sent and when it
     * answers. Not sent, and null, unless [gate] is open.
     */
    private suspend fun call(
        account: HomeAccount,
        method: String,
        body: JSONObject?,
    ): JSONObject? =
        withContext(Dispatchers.IO) {
            // Check after dispatch too: the switch can go off while this request waits for IO.
            if (gate(account) != Gate.OPEN) {
                return@withContext null
            }
            AnkiquestApi.call(account, method, "api/settings/${account.encodedUser}", body)
        }

    /** The well-formed entries of an answer's `settings`; values that are whole numbers become [Int] where they fit. */
    @VisibleForTesting
    internal fun entries(answer: JSONObject): Map<String, Entry> {
        val settings = answer.optJSONObject("settings") ?: return emptyMap()
        val result = mutableMapOf<String, Entry>()
        for (key in settings.keys()) {
            val entry = settings.optJSONObject(key) ?: continue
            val at = (entry.opt("updated_at") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: continue
            if (at < 0 || !entry.has("value")) {
                continue
            }
            result[key] = Entry(number(entry.get("value")), at)
        }
        return result
    }

    private fun number(value: Any): Any = if (value is Long && value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else value

    private fun records(prefs: SharedPreferences): Map<Setting, Local> {
        val stored =
            try {
                JSONObject(prefs.getString(PREF_CHANGED, null) ?: return emptyMap())
            } catch (_: JSONException) {
                return emptyMap()
            } catch (_: ClassCastException) {
                return emptyMap()
            }
        return Setting.entries
            .mapNotNull { setting ->
                val record = stored.optJSONObject(setting.key) ?: return@mapNotNull null
                val at = record.optLong("at", -1)
                if (at < 0 || !record.has("value")) {
                    return@mapNotNull null
                }
                val value = setting.decode(number(record.get("value")))
                if (!setting.usable(value)) {
                    return@mapNotNull null
                }
                setting to Local(value, at)
            }.toMap()
    }

    private fun save(
        prefs: SharedPreferences,
        records: Map<Setting, Local>,
    ) = prefs.edit { putString(PREF_CHANGED, encode(records)) }

    private fun encode(records: Map<Setting, Local>): String {
        val result = JSONObject()
        for ((setting, local) in records) {
            result.put(setting.key, JSONObject().put("value", setting.encode(local.value)).put("at", local.changedAt))
        }
        return result.toString()
    }
}

/** Server `DonationPrompt`, the account's preference for when to ask about donating study data. */
private sealed interface DonationPrompt {
    data object Unasked : DonationPrompt

    data object NeverAsk : DonationPrompt

    data class AskLater(
        val untilMs: Long,
    ) : DonationPrompt

    fun toJson(): JSONObject =
        when (this) {
            Unasked -> JSONObject().put("kind", "unasked")
            NeverAsk -> JSONObject().put("kind", "never_ask")
            is AskLater -> JSONObject().put("kind", "ask_later").put("until_ms", untilMs)
        }

    companion object {
        fun parse(raw: Any?): DonationPrompt? {
            val json = raw as? JSONObject ?: return null
            val kind = json.opt("kind") as? String ?: return null
            return when (kind) {
                "unasked" -> Unasked.takeIf { json.length() == 1 }
                "never_ask" -> NeverAsk.takeIf { json.length() == 1 }
                "ask_later" -> {
                    val until = json.opt("until_ms")
                    val milliseconds = (until as? Long) ?: (until as? Int)?.toLong() ?: return null
                    AskLater(milliseconds).takeIf { json.length() == 2 && milliseconds >= 0 }
                }
                else -> null
            }
        }
    }
}
