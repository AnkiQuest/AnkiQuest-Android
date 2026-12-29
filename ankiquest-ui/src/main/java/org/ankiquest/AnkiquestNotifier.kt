// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Data
import com.ichi2.anki.common.time.TimeManager
import org.ankiquest.ui.R
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Leaderboard position and streak notifications. */
object AnkiquestNotifier {
    /** Where an inbox notification leads: always a native screen. */
    sealed interface Destination {
        data class Today(
            val focus: String? = null,
        ) : Destination

        /** The native activity feed, in Friends. */
        data object Activity : Destination

        /** The native friends and groups. */
        data object Friends : Destination

        /** The native friend goals, opened on goal [id] when there is one. */
        data class Challenges(
            val id: Long? = null,
        ) : Destination

        /** The native leaderboard, in Friends, showing [period]. */
        data class Leaderboard(
            val period: String,
        ) : Destination
    }

    private val weekly = setOf("reminder_weekly_recap", "reminder_weekly_closing")
    private val feed = setOf("completion", "conquest", "share", "reaction", "message", "reply")

    /**
     * What a notification of [kind] is about. Study reminders, celebrations and nudges lead to Today,
     * weekly results to the leaderboard, challenges to their goal and friends' news to the activity
     * feed. Only ids and known kinds choose the route; unknown kinds open Today.
     */
    fun destination(
        kind: String,
        topic: String?,
        challenge: Long,
    ): Destination =
        when {
            challenge > 0 -> Destination.Challenges(challenge)
            kind.startsWith("challenge_") -> Destination.Challenges()
            kind in weekly -> Destination.Leaderboard(AnkiquestBoards.Period.WEEK.query)
            kind in feed -> Destination.Activity
            kind.startsWith("friend_") || kind.startsWith("group_") -> Destination.Friends
            kind == "reminder_freeze_refill" || topic?.substringBefore(':') == "quest" ->
                Destination.Today(AnkiquestScreen.Today.QUESTS)
            else -> Destination.Today()
        }

    const val PREF_RANK = "ankiquestNotifyRank"
    const val PREF_STREAK_HOURS = "ankiquestStreakReminderHours"
    const val DEFAULT_STREAK_HOURS = "2"
    private const val STREAK_REMINDER_OFF = "0"

    private const val CHANNEL = "ankiquest"

    /** Nudges have a channel of their own, so they can be turned off on their own. */
    private const val NUDGE_CHANNEL = "ankiquestNudges"
    private val BUZZ = longArrayOf(0, 250, 150, 250)
    private const val PREF_ORDER = "ankiquestLastOrder"
    private const val PREF_ORDER_WEEK = "ankiquestLastOrderWeek"

    @VisibleForTesting
    const val PREF_STREAK_DAY = "ankiquestStreakNotifiedDay"
    private const val RANK_ID = 5_130_001

    /** The one notification all study reminders share ([AnkiquestReminders]). */
    private const val REMINDER_ID = 5_130_002

    /**
     * Posts new inbox messages for [account]. Only the first contact discards an old backlog; unseen
     * messages never age out while offline or waiting for notification permission. [drawn] are the
     * companions this app has art for, as the companion-art header names them.
     */
    @Synchronized
    fun onDeckCompletions(
        context: Context,
        account: String,
        notifications: JSONArray,
        scope: String? = null,
        drawn: Collection<String> = AnkiquestCompanion.drawn,
    ) {
        if (scope != null && HomeAccount.current()?.scope != scope) return
        val prefs = AnkiquestStore.preferences()
        val key = "ankiquestCompletionCursor:$account"
        val firstPollKey = "ankiquestCompletionFirstPollAt:$account"
        val artKey = "ankiquestCompletionArt:$account"
        val entries = notifications.objects().sortedBy { it.getLong("id") }
        var previous = prefs.getLong(key, 0L)
        val language by lazy { AnkiquestLanguage.context(context) }
        val firstPoll =
            if (prefs.contains(firstPollKey)) {
                prefs.getLong(firstPollKey, 0L)
            } else {
                val start = if (prefs.contains(key)) 0L else TimeManager.time.intTimeMS() / 1000
                prefs.edit { putLong(firstPollKey, start) }
                start
            }
        // The server leaves out unlocks of companions missing from the art header. Once an update adds
        // their art, those come back with ids below the cursor: consider them once.
        val revealed = revealed(prefs.getString(artKey, null), drawn)
        val reminders = mutableListOf<AnkiquestReminders.Reminder>()
        var queued = false
        var stopped = false
        for (entry in entries) {
            if (scope != null && HomeAccount.current()?.scope != scope) {
                stopped = true
                break
            }
            val id = entry.getLong("id")
            if (id <= previous && !unlocks(entry, revealed)) continue
            val fresh = AnkiquestCompletionPolicy.freshNotification(entry.optLong("created_at"), firstPoll)
            val minimum = if (fresh) AnkiquestMoments.fromNotice(entry)?.takeIf { it.kind == AnkiquestMoments.Kind.SECURED } else null
            if (minimum != null) {
                val route = deliverMinimum(context, prefs, account, entry, minimum)
                if (route == null) {
                    stopped = true
                    break
                }
                queued = queued || route == AnkiquestMoments.Route.QUEUED
                previous = maxOf(previous, id)
                prefs.edit { putLong(key, previous) }
                continue
            }
            // The player's own moments wait for the app while it is open, and are never shown twice.
            val route =
                if (fresh) {
                    AnkiquestMoments.route(prefs, account, entry, AnkiquestHost.current.inForeground())
                } else {
                    AnkiquestMoments.Route.NOTIFY
                }
            if (route != AnkiquestMoments.Route.NOTIFY) {
                queued = queued || route == AnkiquestMoments.Route.QUEUED
                previous = maxOf(previous, id)
                prefs.edit { putLong(key, previous) }
                continue
            }
            val kind = entry.optString("kind", "completion")

            // Reminders go out after the loop, so those of one poll become one notification.
            if (AnkiquestReminders.isReminder(kind)) {
                if (fresh) {
                    reminders += AnkiquestReminders.fromNotice(entry, account, TimeManager.time.intTimeMS())
                }
                previous = maxOf(previous, id)
                prefs.edit { putLong(key, previous) }
                continue
            }
            val tag = 5_140_000 + (id % 1_000_000).toInt()
            val title = entry.getString("title")
            val body = entry.getString("body")
            val shownBody =
                entry.optJSONObject("reply_to")?.optString("body")?.takeIf { it.isNotBlank() }?.let { original ->
                    language.getString(R.string.ankiquest_reply_context, body, original)
                } ?: body
            val answerable = entry.optString("sender").isNotEmpty() && !entry.optBoolean("replied")
            val win = entry.optLong("win").takeIf { it > 0 }
            val friendsWin = kind == "share" && win != null
            val cheerable = friendsWin && !entry.optBoolean("reacted")
            val card = entry.optString("image").takeIf { fresh && kind == "share" && it.isNotEmpty() }
            val picture = card?.let { AnkiquestShare.picture(it) }
            // The image request can finish after sign-out. Leave this entry and the rest for its owner.
            if (scope != null && HomeAccount.current()?.scope != scope) {
                stopped = true
                break
            }
            if (fresh &&
                notify(
                    context,
                    tag,
                    title,
                    shownBody,
                    notificationIntent(context, entry, account),
                    if (answerable || cheerable || (kind == "completion" && entry.optString("sender").isNotEmpty())) {
                        AnkiquestReply.actions(
                            context,
                            id,
                            tag,
                            title,
                            shownBody,
                            account,
                            scope,
                            kind,
                            win = friendsWin,
                            cheer = cheerable,
                            reply = answerable,
                            sender = entry.optString("sender"),
                        )
                    } else {
                        shareActions(context, tag, entry, scope)
                    },
                    kind == "nudge",
                    picture = picture,
                    art = AnkiquestArt.forNotice(kind, entry.optString("topic").ifEmpty { null }),
                ) == Delivery.DISABLED
            ) {
                stopped = true
                break
            }
            if (fresh) AnkiquestMoments.fromNotice(entry)?.let { AnkiquestMoments.markShown(prefs, account, listOf(it.key)) }
            previous = maxOf(previous, id)
            prefs.edit { putLong(key, previous) }
        }

        // A sign-out during the loop leaves the reminders unsent: they belong to the old account.
        if (reminders.isNotEmpty() && (scope == null || HomeAccount.current()?.scope == scope)) {
            remind(context, reminders)
        }

        // Rows left for later may still hold revealed unlocks, so keep the old art until all were seen.
        if (!stopped) {
            prefs.edit { putString(artKey, JSONArray(drawn.toList()).toString()) }
        }
        if (queued) AnkiquestHost.current.presentMomentsSoon()
    }

    /**
     * The companions in [drawn] that the art header named in [stored] (a JSON array) did not. None
     * when nothing was stored: apps before the header got every unlock.
     */
    private fun revealed(
        stored: String?,
        drawn: Collection<String>,
    ): Set<String> {
        if (stored == null) {
            return emptySet()
        }
        val before =
            try {
                JSONArray(stored).let { array -> (0 until array.length()).map { array.getString(it) } }
            } catch (_: JSONException) {
                return emptySet()
            }
        return drawn.toSet() - before.toSet()
    }

    /** Whether [entry] announces one of the [companions]. */
    private fun unlocks(
        entry: JSONObject,
        companions: Set<String>,
    ): Boolean {
        if (companions.isEmpty()) {
            return false
        }
        val moment = AnkiquestMoments.fromNotice(entry) ?: return false
        return AnkiquestMoments.companion(moment) in companions
    }

    /** The Share button for [entry] when its kind can be shared, posted as notification [tag]. */
    private fun shareActions(
        context: Context,
        tag: Int,
        entry: JSONObject,
        scope: String?,
    ): List<NotificationCompat.Action> {
        val kind = entry.optString("kind", "completion")
        if (!AnkiquestShare.shareable(kind)) {
            return emptyList()
        }
        val (shareTitle, shareBody) = shareText(entry)
        return listOfNotNull(
            AnkiquestShare.action(
                context,
                tag,
                shareTitle,
                shareBody,
                entry.optLong("win").takeIf { it > 0 },
                entry.getLong("id"),
                null,
                scope,
                if (entry.isNull("topic")) null else entry.optString("topic"),
                kind,
            ),
        )
    }

    /** Reserve the daily moment through delivery so a local crossing cannot also queue it. */
    private fun deliverMinimum(
        context: Context,
        prefs: SharedPreferences,
        account: String,
        entry: JSONObject,
        moment: AnkiquestMoments.Moment,
    ): AnkiquestMoments.Route? =
        synchronized(AnkiquestMoments) {
            val route = AnkiquestMoments.route(prefs, account, entry, AnkiquestHost.current.inForeground())
            if (route != AnkiquestMoments.Route.NOTIFY) {
                return@synchronized route
            }
            val delivery =
                notify(
                    context,
                    5_140_000 + (entry.getLong("id") % 1_000_000).toInt(),
                    moment.title,
                    moment.detail,
                    AnkiquestMoments.noticeIntent(context, account, moment),
                    silent = true,
                    art = AnkiquestMomentCard.art(moment),
                )
            if (delivery == Delivery.DISABLED) {
                return@synchronized null
            }
            AnkiquestMoments.markShown(prefs, account, listOf(moment.key))
            AnkiquestMoments.rememberMinimum(prefs, account, moment)
            route
        }

    /** Asks the server how this player moved since the order stored here, and says so when they did. */
    suspend fun onLeaderboard(context: Context) {
        val prefs = AnkiquestStore.preferences()
        val scope = HomeAccount.current(prefs)?.scope ?: return
        val orderKey = scopedKey(PREF_ORDER, scope)
        val previous =
            prefs
                .getString(orderKey, null)
                ?.split(',')
                ?.filter { it.isNotEmpty() }
                .orEmpty()

        // The order goes back with the week it was answered in, so a change across the reset is ignored.
        val weekKey = scopedKey(PREF_ORDER_WEEK, scope)
        val week = if (prefs.contains(weekKey)) prefs.getLong(weekKey, 0L) else null
        val result = AnkiquestBoards.rank(previous, week)
        val order = result.getJSONArray("order").strings()
        prefs.edit {
            putString(orderKey, order.joinToString(","))
            if (result.has("week")) {
                putLong(weekKey, result.getLong("week"))
            } else {
                remove(weekKey)
            }
        }
        if (!rankAlerts(prefs)) return
        val change = result.optJSONObject("change") ?: return
        val title = change.getString("title")
        val body = change.getString("body")
        val climbed = climbedTo(previous, order, HomeAccount.current(prefs)?.user)
        val place = climbed?.takeIf { it <= 3 }
        val account = HomeAccount.current(prefs)?.notificationAccount
        val moment =
            climbed?.let {
                AnkiquestMoments.rank(change, it, result.optLong("week"), TimeManager.time.intTimeMS())
            }
        if (moment != null && account != null && AnkiquestHost.current.inForeground()) {
            // A climb while the app is open waits for the session to end, like every other moment.
            AnkiquestMoments.offer(prefs, account, listOf(moment))
            AnkiquestHost.current.presentMomentsSoon()
            return
        }
        val (shareTitle, shareBody) = shareText(change)
        notify(
            context,
            RANK_ID,
            title,
            body,
            if (account != null && moment != null) {
                AnkiquestMoments.noticeIntent(context, account, moment)
            } else {
                AnkiquestFriendsSections.boardIntent(context, account = account).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            listOfNotNull(place?.let { AnkiquestShare.action(context, RANK_ID, shareTitle, shareBody, null, null, it, scope) }),
            art = place?.let(AnkiquestArt::place) ?: AnkiquestPose.FACE,
        )
    }

    /**
     * What sharing a rank change or one of the player's own [notice]s tells others: the server's
     * first-person `share_title` and `share_body` ("👑 I took the crown", "I reached level 4 …"),
     * or, when the server sends none, the notice itself.
     */
    fun shareText(notice: JSONObject): Pair<String, String> {
        val title = notice.getString("title")
        val body = notice.getString("body")
        return notice.optString("share_title").ifEmpty { title } to notice.optString("share_body").ifEmpty { body }
    }

    /** The 1-based place [me] climbed to between two leaderboard orders, or null when they did not climb. */
    fun climbedTo(
        previous: List<String>,
        order: List<String>,
        me: String?,
    ): Int? {
        val now = order.indexOf(me)
        val before = previous.indexOf(me)
        return if (now >= 0 && before > now) now + 1 else null
    }

    /**
     * Posts the server's streak warning once per study day, within the chosen hours before it ends,
     * and the reminders that waited for their window to close.
     */
    fun onProfile(
        context: Context,
        profile: JSONObject,
        delivery: ReminderDelivery,
    ) {
        val prefs = AnkiquestStore.preferences()
        AnkiquestDailyGoal.remember(profile, prefs)
        AnkiquestIcon.update(context, profile, TimeManager.time.intTimeMS(), prefs)
        if (delivery == ReminderDelivery.HOLD) {
            return
        }

        // The warning is due within the chosen hours before the day ends, once per study day.
        val account = HomeAccount.current(prefs)
        val hours = prefs.getString(PREF_STREAK_HOURS, DEFAULT_STREAK_HOURS)?.toIntOrNull() ?: 0
        val warning = profile.optJSONObject("streak_warning")
        val dayEndsAt = profile.optLong("day_ends_at")
        val remaining = dayEndsAt - TimeManager.time.intTimeMS()
        val dayKey = scopedKey(PREF_STREAK_DAY, account?.scope)
        val streak =
            warning
                ?.takeIf { hours > 0 && remaining > 0 && remaining <= hours * HOUR_MS }
                ?.takeIf { prefs.getLong(dayKey, Long.MIN_VALUE) != dayEndsAt }
                ?.let { AnkiquestReminders.streak(it, dayEndsAt, account?.notificationAccount.orEmpty()) }
        if (remind(context, listOfNotNull(streak)) != Delivery.DISABLED && streak != null) {
            prefs.edit { putLong(dayKey, dayEndsAt) }
        }
    }

    /** Whether reminders wait for their window to close or for alerts to be allowed. */
    fun remindersWaiting(prefs: SharedPreferences = AnkiquestStore.preferences()): Boolean =
        AnkiquestReminders.load(prefs, HomeAccount.current(prefs)?.scope).held.isNotEmpty()

    /**
     * Offers the [incoming] reminders together with those waiting: one alert per window, the rest
     * merged into it or held ([AnkiquestReminders.plan]). Reminders that can't reach the player keep
     * waiting until they go out of date.
     */
    private fun remind(
        context: Context,
        incoming: List<AnkiquestReminders.Reminder>,
    ): Delivery {
        val prefs = AnkiquestStore.preferences()
        val scope = HomeAccount.current(prefs)?.scope
        val state = AnkiquestReminders.load(prefs, scope)
        val plan = AnkiquestReminders.plan(state, incoming, TimeManager.time.intTimeMS(), showing(context, REMINDER_ID))
        val delivery =
            when (val step = plan.step) {
                AnkiquestReminders.Step.None -> Delivery.HELD
                is AnkiquestReminders.Step.Alert -> postReminders(context, step.reminders, Alert.SOUND)
                is AnkiquestReminders.Step.Merge -> postReminders(context, step.reminders, Alert.SILENT)
            }
        val next = if (delivery == Delivery.DISABLED) AnkiquestReminders.hold(state, incoming) else plan.state
        if (next !== state) {
            AnkiquestReminders.save(prefs, scope, next)
        }
        return delivery
    }

    /** Whether to sound a reminder notification or only update it. */
    private enum class Alert { SOUND, SILENT }

    /**
     * One notification for [reminders], most important first. Its title, text, picture and tap are
     * the first one's. With more, the header counts them and the expanded text names each.
     */
    private fun postReminders(
        context: Context,
        reminders: List<AnkiquestReminders.Reminder>,
        alert: Alert,
    ): Delivery {
        val top = reminders.first()
        val rest = reminders.drop(1)
        val more =
            rest.takeIf { it.isNotEmpty() }?.let {
                AnkiquestLanguage.context(context).resources.getQuantityString(R.plurals.aq_reminders_more, it.size, it.size)
            }
        val expanded = (listOf(top.body) + rest.map { it.title }).joinToString("\n")
        val topic = if (top.entry.isNull("topic")) null else top.entry.optString("topic").ifEmpty { null }
        return notify(
            context,
            REMINDER_ID,
            top.title,
            top.body,
            notificationIntent(context, top.entry, top.account),
            if (top.entry.has("id")) shareActions(context, REMINDER_ID, top.entry, null) else emptyList(),
            silent = alert == Alert.SILENT,
            art = AnkiquestArt.forNotice(top.kind, topic),
            expanded = expanded,
            subText = more,
        )
    }

    /** Whether notification [id] is still in the shade. */
    private fun showing(
        context: Context,
        id: Int,
    ): Boolean =
        context
            .getSystemService(NotificationManager::class.java)
            ?.activeNotifications
            ?.any { it.id == id } == true

    /** Replaces the answered notification with what was said, so the reply is visibly gone. */
    fun onReplySent(
        context: Context,
        data: Data,
        who: String,
    ) {
        if (!AnkiquestReply.current(data)) return
        val message = data.getString(AnkiquestReply.EXTRA_MESSAGE).orEmpty()
        notify(
            context,
            data.getInt(AnkiquestReply.EXTRA_TAG, 0),
            data.getString(AnkiquestReply.EXTRA_TITLE).orEmpty(),
            AnkiquestLanguage.context(context).getString(R.string.ankiquest_reply_sent, who, message),
            replyIntent(context, data),
            listOfNotNull(
                AnkiquestDeckAlerts.action(
                    context,
                    data.getLong(AnkiquestReply.EXTRA_NOTIFICATION, 0),
                    data.getInt(AnkiquestReply.EXTRA_TAG, 0),
                    data.getString(AnkiquestReply.EXTRA_REPLY_ACCOUNT),
                    data.getString(AnkiquestReply.EXTRA_REPLY_SCOPE),
                    data.getString(AnkiquestReply.EXTRA_SENDER),
                    data.getString(AnkiquestReply.EXTRA_KIND) ?: "completion",
                ),
            ),
            silent = true,
        )
    }

    /** Says the cheer went out; the friend's win can still be answered in words. */
    fun onCheered(
        context: Context,
        data: Data,
    ) {
        if (!AnkiquestReply.current(data)) return
        val tag = data.getInt(AnkiquestReply.EXTRA_TAG, 0)
        val title = data.getString(AnkiquestReply.EXTRA_TITLE).orEmpty()
        val body = data.getString(AnkiquestReply.EXTRA_BODY).orEmpty()
        notify(
            context,
            tag,
            title,
            AnkiquestLanguage.context(context).getString(R.string.ankiquest_cheer_sent, body),
            replyIntent(context, data),
            AnkiquestReply.actions(
                context,
                data.getLong(AnkiquestReply.EXTRA_NOTIFICATION, 0),
                tag,
                title,
                body,
                data.getString(AnkiquestReply.EXTRA_REPLY_ACCOUNT),
                data.getString(AnkiquestReply.EXTRA_REPLY_SCOPE),
                data.getString(AnkiquestReply.EXTRA_KIND) ?: "share",
                win = true,
                cheer = false,
                sender = data.getString(AnkiquestReply.EXTRA_SENDER),
            ),
            silent = true,
        )
    }

    /** Keeps the buttons so a reply that never left can be sent again. */
    fun onReplyFailed(
        context: Context,
        data: Data,
    ) {
        if (!AnkiquestReply.current(data)) return
        val tag = data.getInt(AnkiquestReply.EXTRA_TAG, 0)
        val title = data.getString(AnkiquestReply.EXTRA_TITLE).orEmpty()
        val body = data.getString(AnkiquestReply.EXTRA_BODY).orEmpty()
        val message = data.getString(AnkiquestReply.EXTRA_MESSAGE).orEmpty()
        notify(
            context,
            tag,
            title,
            AnkiquestLanguage.context(context).getString(R.string.ankiquest_reply_failed, message),
            replyIntent(context, data),
            AnkiquestReply.actions(
                context,
                data.getLong(AnkiquestReply.EXTRA_NOTIFICATION, 0),
                tag,
                title,
                body,
                data.getString(AnkiquestReply.EXTRA_REPLY_ACCOUNT),
                data.getString(AnkiquestReply.EXTRA_REPLY_SCOPE),
                data.getString(AnkiquestReply.EXTRA_KIND) ?: "completion",
                win = data.getBoolean(AnkiquestReply.EXTRA_WIN, false),
                sender = data.getString(AnkiquestReply.EXTRA_SENDER),
            ),
            silent = true,
        )
    }

    private fun replyIntent(
        context: Context,
        data: Data,
    ): Intent =
        AnkiquestFriendsSections
            .feedIntent(context, data.getString(AnkiquestReply.EXTRA_REPLY_ACCOUNT))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** IDs and kinds become known screens; server-supplied URLs never become arbitrary app destinations. */
    fun notificationIntent(
        context: Context,
        entry: JSONObject,
        account: String,
    ): Intent {
        AnkiquestMoments.fromNotice(entry)?.let { return AnkiquestMoments.noticeIntent(context, account, it) }
        val destination =
            destination(
                entry.optString("kind", "completion"),
                if (entry.isNull("topic")) null else entry.optString("topic"),
                entry.optLong("challenge_id"),
            )
        val open =
            when (destination) {
                is Destination.Today -> AnkiquestHost.current.intent(context, AnkiquestScreen.Today(destination.focus))
                Destination.Activity -> AnkiquestFriendsSections.feedIntent(context, account)
                Destination.Friends -> AnkiquestHost.current.intent(context, AnkiquestScreen.Friends(account))
                is Destination.Challenges -> AnkiquestHost.current.intent(context, AnkiquestScreen.Challenges(destination.id, account))
                is Destination.Leaderboard -> AnkiquestFriendsSections.boardIntent(context, destination.period, account)
            }
        return open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Existing channel behavior belongs to Android settings, not app updates. */
    fun alertSettingsIntent(
        context: Context,
        nudge: Boolean,
    ): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = ensureChannel(context, nudge)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }

    /** Whether this phone warns before the streak ends; it does unless the player turned reminders off. */
    fun streakReminder(prefs: SharedPreferences = AnkiquestStore.preferences()): Boolean =
        prefs.getString(PREF_STREAK_HOURS, DEFAULT_STREAK_HOURS) != STREAK_REMINDER_OFF

    /** Turns the streak warning on, at the hours chosen before or the default, or off. */
    fun setStreakReminder(
        on: Boolean,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) {
        if (on == streakReminder(prefs)) return
        prefs.edit { putString(PREF_STREAK_HOURS, if (on) DEFAULT_STREAK_HOURS else STREAK_REMINDER_OFF) }
    }

    /** Whether this phone tells the player when their weekly leaderboard place changes. */
    fun rankAlerts(prefs: SharedPreferences = AnkiquestStore.preferences()): Boolean = prefs.getBoolean(PREF_RANK, true)

    fun setRankAlerts(
        on: Boolean,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) = prefs.edit { putBoolean(PREF_RANK, on) }

    /** Whether alerts can reach the player at all: notifications allowed, and both of AnkiQuest's channels on. */
    fun deliverable(context: Context): Boolean {
        val permission =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return permission && alertsEnabled(context, nudge = false) && alertsEnabled(context, nudge = true)
    }

    fun alertsEnabled(
        context: Context,
        nudge: Boolean,
    ): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        // Health checks only read settings. A new channel uses defaults when a notification is posted.
        val channel = if (nudge) NUDGE_CHANNEL else CHANNEL
        return manager.getNotificationChannel(channel)?.importance != NotificationManagerCompat.IMPORTANCE_NONE
    }

    private fun ensureChannel(
        context: Context,
        nudge: Boolean,
    ): String {
        val channel = if (nudge) NUDGE_CHANNEL else CHANNEL
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannel(channel) == null) {
            manager.createNotificationChannel(
                NotificationChannelCompat
                    .Builder(channel, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName(
                        AnkiquestLanguage
                            .context(context)
                            .getString(if (nudge) R.string.ankiquest_nudges_title else R.string.ankiquest_screen_title),
                    ).setVibrationEnabled(true)
                    .setVibrationPattern(BUZZ)
                    .build(),
            )
        }
        return channel
    }

    enum class Delivery {
        POSTED,
        CHANNEL_BLOCKED,
        DISABLED,

        /** A reminder waits for the reminder window to close ([AnkiquestReminders]). */
        HELD,
    }

    /**
     * Before channels, Android reads alert behaviour from the notification itself; the phone's ringer
     * and Do Not Disturb still apply. A permission revoked after the check reports [Delivery.DISABLED],
     * which keeps the inbox pending. A [picture], such as a friend's win card, is shown expanded with
     * the text beneath it. Otherwise the expanded notification shows [expanded]; [subText] goes in
     * the header.
     */
    @SuppressLint("MissingPermission")
    private fun notify(
        context: Context,
        id: Int,
        title: String,
        body: String,
        open: Intent,
        actions: List<NotificationCompat.Action> = emptyList(),
        nudge: Boolean = false,
        silent: Boolean = false,
        picture: Bitmap? = null,
        art: AnkiquestPose = AnkiquestPose.FACE,
        expanded: String = body,
        subText: String? = null,
    ): Delivery {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return Delivery.DISABLED
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return Delivery.DISABLED
        val channel = ensureChannel(context, nudge)
        if (manager.getNotificationChannel(channel)?.importance == NotificationManagerCompat.IMPORTANCE_NONE) {
            return Delivery.CHANNEL_BLOCKED
        }
        val style =
            picture?.let { NotificationCompat.BigPictureStyle().bigPicture(it).setSummaryText(body) }
                ?: NotificationCompat.BigTextStyle().bigText(expanded)
        val notification =
            NotificationCompat
                .Builder(context, channel)
                .setSmallIcon(R.drawable.ic_aki_notify)
                .setLargeIcon(AnkiquestAki.notificationIcon(context, art))
                .setContentTitle(title)
                .setContentText(body)
                .setSubText(subText)
                .setStyle(style)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_SOUND)
                .setVibrate(BUZZ)
                .setSilent(silent)
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        id,
                        open,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).apply { actions.forEach { addAction(it) } }
                .build()
        return try {
            manager.notify(id, notification)
            Delivery.POSTED
        } catch (_: SecurityException) {
            Delivery.DISABLED
        }
    }
}

/** Whether a profile may post reminders now, or must hold them, as during quiet hours. */
enum class ReminderDelivery { ALLOW, HOLD }
