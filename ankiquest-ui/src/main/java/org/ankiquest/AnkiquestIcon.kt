// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.ichi2.anki.common.coroutines.applicationScope
import com.ichi2.anki.common.time.TimeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber

/**
 * The companion's mood on the app icon, like a pet waiting on the home screen. On by default where the build
 * has the moods; launchers redraw the icon when it changes, and some briefly drop it from the home
 * screen while they do.
 *
 * Each [Icon] aliases AnkiquestLauncher, which forwards into DeckPicker's stable task so disabling
 * an alias cannot finish a review. Exactly one is enabled. Builds without the aliases keep
 * IntentHandler's launcher entry.
 */
object AnkiquestIcon : DefaultLifecycleObserver {
    const val PREF_ENABLED = "ankiquestMoodIcon"
    private const val AKI = "aki"
    private const val ANKILOPE = "ankilope"
    private const val BLUMA = "bluma"
    private const val ANKI_TAN = "anki_tan"
    private const val NONE = "none"
    private const val PREF_CURRENT = "ankiquestMoodIconCurrent"
    private const val PREF_LAST_PROFILE = "ankiquestMoodIconProfile"

    private val lock = Any()
    private val changes = Any()
    private var visibility: Visibility = Visibility.Background

    private sealed interface Visibility {
        data object Background : Visibility

        data class Visible(
            val pending: Pending?,
        ) : Visibility
    }

    private data class Pending(
        val context: Context,
        val prefs: SharedPreferences,
    )

    enum class Mood {
        DEFAULT,
        HAPPY,
        WORRIED,
        FROZEN,
        SLEEPY,
    }

    /**
     * A launcher alias: one companion's face for one mood, or the plain app icon for no companion.
     * Unknown companions use Aki's.
     */
    enum class Icon(
        val alias: String,
        val companion: String,
        val mood: Mood,
    ) {
        AKI_DEFAULT("AnkiquestIconDefault", AKI, Mood.DEFAULT),
        AKI_HAPPY("AnkiquestIconHappy", AKI, Mood.HAPPY),
        AKI_WORRIED("AnkiquestIconWorried", AKI, Mood.WORRIED),
        AKI_FROZEN("AnkiquestIconFrozen", AKI, Mood.FROZEN),
        AKI_SLEEPY("AnkiquestIconSleepy", AKI, Mood.SLEEPY),

        // Shigeyuki's Anki-tan has no frozen face, so her frozen icon is her default one.
        ANKI_TAN_DEFAULT("AnkiquestIconAnkiTanDefault", ANKI_TAN, Mood.DEFAULT),
        ANKI_TAN_HAPPY("AnkiquestIconAnkiTanHappy", ANKI_TAN, Mood.HAPPY),
        ANKI_TAN_WORRIED("AnkiquestIconAnkiTanWorried", ANKI_TAN, Mood.WORRIED),
        ANKI_TAN_SLEEPY("AnkiquestIconAnkiTanSleepy", ANKI_TAN, Mood.SLEEPY),

        // Ankilope and Bluma have only their faces so far.
        ANKILOPE_DEFAULT("AnkiquestIconAnkilopeDefault", ANKILOPE, Mood.DEFAULT),
        BLUMA_DEFAULT("AnkiquestIconBlumaDefault", BLUMA, Mood.DEFAULT),

        // No companion: AnkiDroid's own icon, which shows no character.
        PLAIN("AnkiquestIconPlain", NONE, Mood.DEFAULT),
        ;

        companion object {
            /** [companion]'s face for [mood], its default face when it has none for [mood], or Aki's for an unknown companion. */
            fun of(
                companion: String,
                mood: Mood,
            ): Icon {
                val faces = entries.filter { it.companion == companion }.ifEmpty { entries.filter { it.companion == AKI } }
                return faces.firstOrNull { it.mood == mood } ?: faces.first { it.mood == Mood.DEFAULT }
            }
        }
    }

    /** The mood for your [profile] at [now], as [AnkiquestMood] has it: worried from the start of a day not studied yet. */
    fun mood(
        profile: JSONObject?,
        now: Long,
    ): Mood {
        val server = AnkiquestDay.Server.profile(profile) ?: return Mood.DEFAULT
        return mood(AnkiquestDay.judge(AnkiquestDay.carried(server, now), emptyList(), now), AnkiquestMood.history(profile, now))
    }

    private fun ownMood(
        server: AnkiquestDay.Server?,
        profile: JSONObject?,
        now: Long,
        prefs: SharedPreferences,
    ): Mood {
        if (server == null) return Mood.DEFAULT
        val day = AnkiquestDay.judgeOwn(AnkiquestDay.carried(server, now), now, prefs)
        val current = profile?.takeIf { it.optLong("day_ends_at") == server.dayEndsAt }
        // A waiting streak keeps its worried icon. Without a streak, use the saved night window.
        val night =
            if (day != null && (day.streak ?: 0) == 0) {
                AnkiquestNight.inputs(AnkiquestMood.yesterday(profile, now), now, prefs)
            } else {
                null
            }
        return mood(day, AnkiquestMood.history(current, now).copy(night = night))
    }

    /** The player's own [day] uses one frozen face and the default face for hopeful and almost. */
    private fun mood(
        day: AnkiquestDay.Verdict?,
        history: AnkiquestMood.History,
    ): Mood =
        when (AnkiquestMood.today(day, history, AnkiquestMood.Goal.OPEN)) {
            AnkiquestMood.Mood.FIRE -> Mood.HAPPY
            AnkiquestMood.Mood.SAD -> Mood.WORRIED
            AnkiquestMood.Mood.FREEZE,
            AnkiquestMood.Mood.FROZEN_1,
            AnkiquestMood.Mood.FROZEN_2,
            AnkiquestMood.Mood.FROZEN_3,
            AnkiquestMood.Mood.THAWING,
            -> Mood.FROZEN
            AnkiquestMood.Mood.ASLEEP -> Mood.SLEEPY
            AnkiquestMood.Mood.NEGLECTED, AnkiquestMood.Mood.ABANDONED, AnkiquestMood.Mood.DEAD, AnkiquestMood.Mood.LOST -> Mood.WORRIED
            AnkiquestMood.Mood.HOPEFUL, AnkiquestMood.Mood.ALMOST, AnkiquestMood.Mood.UNKNOWN -> Mood.DEFAULT
        }

    fun enabled(prefs: SharedPreferences = AnkiquestStore.preferences()): Boolean = prefs.getBoolean(PREF_ENABLED, true)

    /** Whether this build has the mood aliases; only the quest build does. */
    fun available(context: Context): Boolean =
        try {
            context.packageManager.getActivityInfo(component(context, Icon.AKI_DEFAULT), PackageManager.MATCH_DISABLED_COMPONENTS)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    /** Requests the mood for [profile], or the default face when off, and remembers [profile] for [showLastKnown]. */
    fun update(
        context: Context,
        profile: JSONObject?,
        now: Long,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) {
        if (profile != null) remember(profile, prefs)
        val mood = if (enabled(prefs)) ownMood(AnkiquestDay.Server.profile(profile), profile, now, prefs) else Mood.DEFAULT
        show(context, mood, prefs)
    }

    /** Shows the mood, or the default face when off, after the setting changed outside the settings screen. */
    fun refresh(
        context: Context,
        now: Long,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) {
        if (enabled(prefs)) {
            showLastKnown(context, now, prefs)
        } else {
            show(context, Mood.DEFAULT, prefs)
        }
    }

    /**
     * Requests the mood for the last profile without waiting for the next poll, as when the setting
     * is turned on. Until a profile has been seen that is the default face.
     */
    fun showLastKnown(
        context: Context,
        now: Long,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) = show(context, lastMood(now, prefs), prefs)

    private fun lastMood(
        now: Long,
        prefs: SharedPreferences,
    ): Mood {
        val profile = lastKnown(prefs)
        val server = AnkiquestDay.last(prefs) ?: AnkiquestDay.Server.profile(profile)
        return ownMood(server, profile, now, prefs)
    }

    /**
     * Queue a refresh on resume. The current account and day are read again when the app stops.
     */
    fun onAppStart(
        context: Context,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) {
        try {
            if (enabled(prefs)) {
                showLastKnown(context, TimeManager.time.intTimeMS(), prefs)
            }
        } catch (e: Exception) {
            Timber.w(e, "AnkiQuest icon could not catch up")
        }
    }

    /**
     * The parts of the configured account's last profile that the mood and the streak widget read;
     * another account's are never used.
     */
    fun lastKnown(prefs: SharedPreferences = AnkiquestStore.preferences()): JSONObject? =
        prefs.getString(lastProfileKey(prefs), null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun remember(
        profile: JSONObject,
        prefs: SharedPreferences,
    ) {
        val kept =
            JSONObject()
                .put("streak", profile.optLong("streak"))
                .put("streak_state", profile.optString("streak_state"))
                .put("day_ends_at", profile.optLong("day_ends_at"))
                .put("goal_reached", profile.optJSONObject("goal")?.optBoolean("reached") == true)
                // The launcher and widget need the same day's history when redrawn from cache, and
                // how yesterday ended for the night rule.
                .put("frozen_days", AnkiquestMood.frozenRun(profile.optJSONArray("heatmap")))
                .put("days_away", AnkiquestMood.awayRun(profile))
                .put("streak_lost", AnkiquestMood.streakLost(profile.optJSONArray("heatmap")))
                .put("yesterday", AnkiquestMood.yesterday(profile.optJSONArray("heatmap")).name.lowercase())
                .put("freezes_enabled", profile.optBoolean("freezes_enabled"))
                .put("stored_freezes", profile.optInt("stored_freezes"))
                .put(
                    "goal",
                    profile.optJSONObject("goal")?.let { goal ->
                        JSONObject().apply {
                            for (key in listOf("mode", "value", "progress", "reached")) {
                                if (goal.has(key)) put(key, goal.get(key))
                            }
                        }
                    },
                ).toString()
        val key = lastProfileKey(prefs)
        if (prefs.getString(key, null) != kept) prefs.edit { putString(key, kept) }
    }

    private fun lastProfileKey(prefs: SharedPreferences) = scopedKey(PREF_LAST_PROFILE, HomeAccount.current(prefs)?.scope)

    /**
     * Requests [companion]'s face for [mood]. Android can finish tasks when an alias is disabled,
     * so wait until the last activity stops.
     */
    fun show(
        context: Context,
        mood: Mood,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
        companion: String = AnkiquestCompanion.selected(prefs),
    ) {
        val apply =
            synchronized(lock) {
                when (visibility) {
                    Visibility.Background -> true
                    is Visibility.Visible -> {
                        visibility = Visibility.Visible(Pending(context.applicationContext, prefs))
                        false
                    }
                }
            }
        if (apply) {
            synchronized(changes) { applyIcon(context, Icon.of(companion, mood), prefs) }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        synchronized(lock) {
            visibility = Visibility.Visible(null)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        val pending =
            synchronized(lock) {
                val pending = (visibility as? Visibility.Visible)?.pending
                visibility = Visibility.Background
                pending
            } ?: return
        applicationScope.launch(Dispatchers.IO) { applyPending(pending) }
    }

    private fun applyPending(pending: Pending) {
        synchronized(changes) {
            synchronized(lock) {
                val visible = visibility as? Visibility.Visible
                if (visible != null) {
                    // A quick return keeps the refresh pending until the next stop.
                    if (visible.pending == null) {
                        visibility = Visibility.Visible(pending)
                    }
                    return
                }
            }
            // Serialize launcher writes without blocking lifecycle callbacks on binder calls.
            // A switch already started can finish safely because the task uses the stable launcher.
            val prefs = pending.prefs
            val mood = if (enabled(prefs)) lastMood(TimeManager.time.intTimeMS(), prefs) else Mood.DEFAULT
            applyIcon(pending.context, Icon.of(AnkiquestCompanion.selected(prefs), mood), prefs)
        }
    }

    /** Check the actual components so a failed or partial switch can be retried. */
    private fun applyIcon(
        context: Context,
        icon: Icon,
        prefs: SharedPreferences,
    ) {
        if (!available(context)) {
            return
        }
        val packageManager = context.packageManager
        try {
            val wrong = Icon.entries.filter { enabled(packageManager, context, it) != (it == icon) }
            if (wrong.isEmpty()) {
                if (prefs.getString(PREF_CURRENT, null) != icon.name) prefs.edit { putString(PREF_CURRENT, icon.name) }
                return
            }
            // Enable the new icon before disabling the old one, so there is never no launcher entry.
            for (other in wrong.sortedBy { it != icon }) {
                packageManager.setComponentEnabledSetting(
                    component(context, other),
                    wanted(other, other == icon),
                    PackageManager.DONT_KILL_APP,
                )
            }
            if (Icon.entries.all { enabled(packageManager, context, it) == (it == icon) }) {
                prefs.edit { putString(PREF_CURRENT, icon.name) }
            } else {
                prefs.edit { remove(PREF_CURRENT) }
                Timber.w("AnkiQuest icon did not change to %s", icon)
            }
        } catch (e: Exception) {
            prefs.edit { remove(PREF_CURRENT) }
            Timber.w(e, "AnkiQuest icon could not change to %s", icon)
        }
    }

    /** The icon last switched to completely, or null when unknown or a switch failed. */
    fun current(prefs: SharedPreferences = AnkiquestStore.preferences()): Icon? =
        Icon.entries.firstOrNull { it.name == prefs.getString(PREF_CURRENT, null) }

    /** The setting that makes [icon]'s alias [on]: Aki's default icon is enabled in the manifest, the others are not. */
    private fun wanted(
        icon: Icon,
        on: Boolean,
    ): Int =
        when {
            on == (icon == Icon.AKI_DEFAULT) -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            on -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }

    /** Whether [icon]'s alias is a launcher entry now. */
    private fun enabled(
        packageManager: PackageManager,
        context: Context,
        icon: Icon,
    ): Boolean =
        when (packageManager.getComponentEnabledSetting(component(context, icon))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> icon == Icon.AKI_DEFAULT
            else -> false
        }

    // The aliases keep quest-25's names, so the icon players pinned stays.
    // TODO(quest-28): remove; quest-25 compatibility, kept for quest-26 and quest-27
    fun component(
        context: Context,
        icon: Icon,
    ) = ComponentName(context.packageName, "${AnkiquestQuest25.PACKAGE}.${icon.alias}")
}
