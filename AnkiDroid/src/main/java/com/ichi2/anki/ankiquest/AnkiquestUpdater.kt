// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.ankiquest.BackgroundWork.Notice
import com.ichi2.anki.ankiquest.BackgroundWork.Work
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.permissions.canPostNotifications
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.notifications.NotificationId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.lang.ref.WeakReference

/**
 * Offers new AnkiQuest builds from the GitHub releases of the fork.
 *
 * Releases are tagged `quest-<n>` and CI bakes `<n>` into [BuildConfig.ANKIQUEST_RELEASE].
 * Every push to the branch also replaces the `nightly` pre-release, whose builds carry the
 * last release number plus [BuildConfig.ANKIQUEST_NIGHTLY] commits. Local builds carry 0 and never check.
 *
 * Only builds made with `-PankiquestUpdates=github` update themselves; see [Source].
 */
object AnkiquestUpdater {
    enum class Channel { STABLE, NIGHTLY }

    /**
     * Where this build gets its updates, fixed at build time by `-PankiquestUpdates`.
     * Store builds (F-Droid, Play) and local builds are [NONE]: the store updates them.
     */
    enum class Source(
        val property: String,
    ) {
        /** Checks the GitHub releases, downloads and installs them. */
        GITHUB("github"),

        /** No checks, no update settings, no install permission. */
        NONE("none"),
    }

    private const val LATEST_URL = "https://api.github.com/repos/AnkiQuest/AnkiQuest-Android/releases/latest"
    private const val NIGHTLY_URL = "https://github.com/AnkiQuest/AnkiQuest-Android/releases/download/nightly/"
    private const val RELEASES_URL = "https://github.com/AnkiQuest/AnkiQuest-Android/releases/latest"
    private const val TAG_PREFIX = "quest-"
    const val PREF_CHANNEL = "ankiquestUpdateChannel"
    private const val PREF_CHECKED_AT = "ankiquestUpdateCheckedAt"
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    /** Runs on every device; released self-updaters download this name. */
    private const val UNIVERSAL_APK = "AnkiQuest.apk"

    /** An ABI APK adds its ABI's number times this to the universal version code (build.gradle.kts). */
    private const val ABI_CODE_STEP = 100_000_000L

    /** The ABI digit of each ABI build's version code, as AnkiDroid/build.gradle.kts sets it. */
    private val ABI_DIGITS = mapOf("armeabi-v7a" to 1L, "x86" to 2L, "arm64-v8a" to 3L, "x86_64" to 4L)

    /** What a downloaded APK is to this app, by its package name. */
    internal enum class Download { OWN, MOVED, UNREADABLE }

    /** How a download ended, which decides the dialog shown afterwards. */
    private enum class Finish { CANCELLED, INSTALLING, WAITING, MOVED, FAILED }

    /** Whether any of the app's screens is in front: Android opens the installer only then. */
    internal enum class Screen { IN_FRONT, AWAY }

    /** What a finished download does with its APK. */
    internal enum class Handoff {
        /** Opens the installer now. */
        OPEN,

        /** Keeps the APK until the app comes back to the front, and posts a notification that opens it. */
        WAIT,
    }

    /** Android blocks activities started from the background, so the installer waits for the app. */
    internal fun handoff(screen: Screen): Handoff =
        when (screen) {
            Screen.IN_FRONT -> Handoff.OPEN
            Screen.AWAY -> Handoff.WAIT
        }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val downloadFiles = Any()
    private var state: UpdateState = UpdateState.Idle

    private sealed interface UpdateState {
        data object Idle : UpdateState

        class Checking : UpdateState

        class Downloading(
            val release: Release,
            var percent: Int = 0,
        ) : UpdateState

        /** Downloaded while the app was off screen: the installer opens when it comes back. */
        class Downloaded(
            val apk: ApkDownload,
        ) : UpdateState
    }

    private fun beginCheck(check: UpdateState.Checking): UpdateState =
        synchronized(downloadFiles) {
            if (state === UpdateState.Idle) {
                state = check
            }
            state
        }

    private fun endCheck(check: UpdateState.Checking) {
        synchronized(downloadFiles) {
            if (state === check) {
                state = UpdateState.Idle
            }
        }
    }

    internal data class Release(
        val number: Int,
        val name: String,
        val apkUrl: String,
        val apkSize: Long,
        val versionCode: Long = 0,
        val nightly: Boolean = false,
    )

    /**
     * An APK of another package is not an update: Android would install it as a second app
     * without the collection, so the updater points to the release page instead.
     */
    internal fun classify(
        own: String,
        downloaded: String?,
    ): Download =
        when (downloaded) {
            null -> Download.UNREADABLE
            own -> Download.OWN
            else -> Download.MOVED
        }

    /** Makes the next deck list visit check again, e.g. after switching channel. */
    fun checkSoon() = AnkiDroidApp.sharedPrefs().edit { remove(PREF_CHECKED_AT) }

    fun source(): Source = Source.entries.firstOrNull { it.property == BuildConfig.ANKIQUEST_UPDATES } ?: Source.NONE

    fun channel(): Channel = if (AnkiDroidApp.sharedPrefs().getString(PREF_CHANNEL, null) == "nightly") Channel.NIGHTLY else Channel.STABLE

    /** A stable release is newer by its number, a nightly by the version code Android compares on install. */
    internal fun isNewer(
        release: Release,
        installedRelease: Int = BuildConfig.ANKIQUEST_RELEASE,
        installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
    ): Boolean =
        if (release.nightly) {
            baseCode(release.versionCode) > baseCode(installedCode)
        } else {
            release.number > installedRelease
        }

    /** The version code without the ABI digit, so universal and ABI APKs of one build compare equal. */
    private fun baseCode(code: Long): Long = code % ABI_CODE_STEP

    /**
     * The APK to download from [names]: the one built for the first of [abis] (the device's
     * ABIs, most preferred first) that has one, else the universal one. An ABI install never
     * gets an APK with a lower ABI digit, the universal one included: Android would refuse it
     * as a downgrade.
     */
    internal fun pickApk(
        names: Collection<String>,
        abis: List<String> = Build.SUPPORTED_ABIS.toList(),
        installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
    ): String? {
        // An installed ABI build carries its ABI digit; a universal install has digit 0.
        val installedDigit = installedCode / ABI_CODE_STEP
        val abi =
            abis.firstOrNull {
                "AnkiQuest-$it.apk" in names && (ABI_DIGITS[it] ?: 0) >= installedDigit
            }
        if (abi != null) {
            return "AnkiQuest-$abi.apk"
        }

        // Only a universal install can take the universal APK.
        if (installedDigit > 0) {
            return null
        }
        return UNIVERSAL_APK.takeIf { it in names }
    }

    fun maybeCheck(activity: Activity) {
        if (activity !is DeckPicker) return
        if (source() == Source.NONE) {
            return
        }
        cleanOnce(activity)
        val running = synchronized(downloadFiles) { state as? UpdateState.Downloading }
        if (running != null) {
            showProgress(activity, running)
            return
        }
        checkOnResume(activity, BuildConfig.ANKIQUEST_RELEASE)
    }

    private fun checkOnResume(
        activity: Activity,
        installedRelease: Int,
    ) {
        if (installedRelease <= 0) {
            return
        }
        val prefs = AnkiDroidApp.sharedPrefs()
        val now = TimeManager.time.intTimeMS()
        if (now - prefs.getLong(PREF_CHECKED_AT, 0L) < CHECK_INTERVAL_MS) return
        val check = UpdateState.Checking()
        if (beginCheck(check) !== check) {
            return
        }
        prefs.edit { putLong(PREF_CHECKED_AT, now) }
        val host = WeakReference(activity)
        scope.launch {
            try {
                val release = available()
                if (release != null && isNewer(release, installedRelease)) {
                    withContext(Dispatchers.Main) {
                        if (synchronized(downloadFiles) { state === check }) {
                            host.get()?.let { offer(it, release) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "ankiquest update check failed")
            } finally {
                endCheck(check)
            }
        }
    }

    /** The installed release, e.g. `quest-3` or `quest-3 nightly 2 (1a2b3c4)`, or null for a local build. */
    fun installed(): String? =
        BuildConfig.ANKIQUEST_RELEASE.takeIf { it > 0 }?.let {
            if (BuildConfig.ANKIQUEST_NIGHTLY > 0) {
                "$TAG_PREFIX$it nightly ${BuildConfig.ANKIQUEST_NIGHTLY} (${BuildConfig.GIT_COMMIT_HASH.take(7)})"
            } else {
                "$TAG_PREFIX$it"
            }
        }

    /**
     * Checks for a newer release right away and offers it.
     *
     * @return a message to show when nothing is offered, or null when the update dialog is shown
     */
    suspend fun checkNow(activity: Activity): String? {
        if (source() == Source.NONE) {
            return activity.getString(R.string.ankiquest_updates_off)
        }
        val check = UpdateState.Checking()
        val active = beginCheck(check)
        if (active is UpdateState.Downloading) {
            withContext(Dispatchers.Main) { showProgress(activity, active) }
            return null
        }
        if (active !== check) {
            return activity.getString(R.string.ankiquest_check_running)
        }

        try {
            val release =
                try {
                    withContext(Dispatchers.IO) { available() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "ankiquest update check failed")
                    null
                }
            val current = synchronized(downloadFiles) { state }
            if (current is UpdateState.Downloading) {
                withContext(Dispatchers.Main) { showProgress(activity, current) }
                return null
            }
            if (release == null) {
                return activity.getString(R.string.ankiquest_update_check_failed)
            }
            if (!isNewer(release)) {
                return activity.getString(R.string.ankiquest_update_none, installed() ?: release.name)
            }
            withContext(Dispatchers.Main) {
                if (synchronized(downloadFiles) { state === check }) {
                    offer(activity, release)
                }
            }
            return null
        } finally {
            endCheck(check)
        }
    }

    /** The nightly channel follows whichever build is newest, so a fresh stable release is offered too. */
    private fun available(): Release? = if (channel() == Channel.NIGHTLY) newest(nightly(), latest()) else latest()

    /** The build Android would install as the bigger version; a stable release wins a tie with its own nightly. */
    internal fun newest(
        nightly: Release?,
        stable: Release?,
    ): Release? =
        when {
            nightly == null -> stable
            stable == null -> nightly
            nightly.versionCode > stableCode(stable.number) -> nightly
            else -> stable
        }

    /** Matches the version code CI gives `quest-<n>` in build.gradle.kts. */
    private fun stableCode(number: Int): Long = 50_000_000L + number * 1000L

    private fun nightly(): Release? {
        val request = Request.Builder().url(NIGHTLY_URL + "nightly.json").build()
        val json =
            ApkDownload.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                JSONObject(response.body.string())
            }
        return parseNightly(json)
    }

    internal fun parseNightly(
        json: JSONObject,
        abis: List<String> = Build.SUPPORTED_ABIS.toList(),
        installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
    ): Release? {
        val number = json.optInt("release")
        val versionCode = json.optLong("version_code")
        if (number <= 0 || versionCode <= 0) return null

        // Nightlies before the ABI APKs list no assets and carry only the universal APK.
        val sizes =
            json
                .optJSONArray("assets")
                ?.objects()
                ?.associate { it.getString("name") to it.optLong("size") }
                ?: mapOf(UNIVERSAL_APK to json.optLong("size"))
        val apk = pickApk(sizes.keys, abis, installedCode) ?: return null
        return Release(
            number = number,
            name = "Nightly $TAG_PREFIX$number+${json.optInt("nightly")} (${json.optString("commit").take(7)})",
            apkUrl = NIGHTLY_URL + apk,
            apkSize = sizes.getValue(apk),
            versionCode = versionCode,
            nightly = true,
        )
    }

    private fun latest(): Release? {
        val request =
            Request
                .Builder()
                .url(LATEST_URL)
                .header("Accept", "application/vnd.github+json")
                .build()
        val json =
            ApkDownload.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                JSONObject(response.body.string())
            }
        return parseLatest(json)
    }

    internal fun parseLatest(
        json: JSONObject,
        abis: List<String> = Build.SUPPORTED_ABIS.toList(),
        installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
    ): Release? {
        val tag = json.getString("tag_name")
        val number = tag.removePrefix(TAG_PREFIX).toIntOrNull() ?: return null
        val assets = json.getJSONArray("assets").objects().associateBy { it.getString("name") }
        val apk = pickApk(assets.keys, abis, installedCode)?.let(assets::getValue) ?: return null
        return Release(
            number = number,
            name = json.optString("name").ifEmpty { tag },
            apkUrl = apk.getString("browser_download_url"),
            apkSize = apk.optLong("size"),
        )
    }

    private fun offer(
        activity: Activity,
        release: Release,
    ) {
        if (!AnkiquestPostStudyPrompts.ready(activity)) {
            return
        }
        val downloaded = isDownloaded(apk(activity), release)
        val title = if (downloaded) R.string.ankiquest_update_ready_title else R.string.ankiquest_update_title
        val dialog =
            AlertDialog
                .Builder(activity)
                .setTitle(activity.getString(title, release.name))
                .setMessage(
                    activity.getString(
                        if (release.nightly) R.string.ankiquest_update_nightly_message else R.string.ankiquest_update_message,
                        release.apkSize / (1024 * 1024),
                    ),
                ).setPositiveButton(R.string.ankiquest_update_install) { _, _ -> download(activity, release) }
                .setNegativeButton(R.string.ankiquest_update_later, null)
                .show()
        AnkiquestPostStudyPrompts.track(dialog)
    }

    private class Progress(
        val host: WeakReference<Activity>,
        val dialog: AlertDialog,
    ) {
        fun attached(): Activity? = host.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun update(message: String) {
            if (attached() != null && dialog.isShowing) dialog.setMessage(message)
        }

        fun dismiss() {
            if (host.get()?.isDestroyed == false && dialog.isShowing) dialog.dismiss()
        }
    }

    private var progress: Progress? = null

    private var cleaned = false

    private fun showProgress(
        activity: Activity,
        download: UpdateState.Downloading,
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        val percent = synchronized(downloadFiles) { download.percent.takeIf { state === download } } ?: return
        val message = activity.getString(R.string.ankiquest_update_downloading, percent)
        if (progress?.attached() === activity && progress?.dialog?.isShowing == true) {
            progress?.update(message)
            return
        }
        progress?.dismiss()
        val dialog =
            AlertDialog
                .Builder(activity)
                .setTitle(activity.getString(R.string.ankiquest_update_title, download.release.name))
                .setMessage(message)
                .setCancelable(false)
                .show()
        (activity as? LifecycleOwner)?.let { owner ->
            owner.lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event != Lifecycle.Event.ON_DESTROY) return@LifecycleEventObserver
                    if (dialog.isShowing) dialog.dismiss()
                    if (progress?.dialog === dialog) progress = null
                },
            )
        }
        progress = Progress(WeakReference(activity), dialog)
    }

    /**
     * Downloads [release] in the process scope, so the download survives the activity that asked for it.
     * Asking again while it runs shows its progress on the new activity instead of starting over.
     */
    private fun download(
        activity: Activity,
        release: Release,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val attempt = UpdateState.Downloading(release)
        val active =
            synchronized(downloadFiles) {
                (state as? UpdateState.Downloading) ?: attempt.also { state = it }
            }
        showProgress(activity, active)
        if (active !== attempt) {
            return
        }

        val app = activity.applicationContext
        watchReturn()

        // Leaving the app does not stall the download.
        BackgroundWork.start(app, Work.UPDATE, notice(app, release, percent = 0))
        scope.launch {
            val apk = apk(app)
            var finish = Finish.CANCELLED
            try {
                // The player may have put off installing this very release.
                if (!isDownloaded(apk, release)) {
                    // The file guard serializes cleanup and the download claim.
                    synchronized(downloadFiles) { apk.delete() }
                    apk.fetch(release.apkUrl, release.apkSize) { done ->
                        synchronized(downloadFiles) { attempt.percent = done }
                        BackgroundWork.update(app, Work.UPDATE, notice(app, release, done))
                        withContext(Dispatchers.Main) {
                            progress?.update(app.getString(R.string.ankiquest_update_downloading, done))
                        }
                    }
                }

                // Install only an APK of this package; see classify.
                finish =
                    when (classify(app.packageName, apk.info()?.packageName)) {
                        Download.UNREADABLE -> Finish.FAILED
                        Download.MOVED -> Finish.MOVED
                        Download.OWN -> install(app, apk, release)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "ankiquest update download failed")
                finish = Finish.FAILED
            } finally {
                if (finish != Finish.INSTALLING && finish != Finish.WAITING) {
                    synchronized(downloadFiles) { apk.delete() }
                }
                BackgroundWork.stop(app, Work.UPDATE)
                withContext(NonCancellable + Dispatchers.Main) {
                    val host = progress?.attached()
                    finishProgress()
                    synchronized(downloadFiles) {
                        state = if (finish == Finish.WAITING) UpdateState.Downloaded(apk) else UpdateState.Idle
                    }
                    // A dialog waits on its activity; off screen, a notification says it too.
                    if (host != null) {
                        showFinish(host, finish)
                    }
                    if (screen() == Screen.AWAY) {
                        tellAway(app, finish)
                    }
                }
            }
        }
    }

    private fun screen(): Screen =
        if (ProcessLifecycleOwner
                .get()
                .lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            Screen.IN_FRONT
        } else {
            Screen.AWAY
        }

    /** Opens the installer, or leaves it for when the app comes back ([watchReturn]). */
    private suspend fun install(
        app: Context,
        apk: ApkDownload,
        release: Release,
    ): Finish =
        withContext(Dispatchers.Main) {
            when (handoff(screen())) {
                Handoff.OPEN -> {
                    (progress?.attached() ?: app).startActivity(apk.installIntent(app))
                    Finish.INSTALLING
                }
                Handoff.WAIT -> {
                    tell(
                        app,
                        app.getString(R.string.ankiquest_update_ready_title, release.name),
                        app.getString(R.string.ankiquest_update_ready_text),
                        apk.installIntent(app),
                    )
                    Finish.WAITING
                }
            }
        }

    private var watching = false

    /** Opens the installer for a download that finished off screen once any screen of the app is back. */
    private fun watchReturn() {
        if (watching) {
            return
        }
        watching = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event != Lifecycle.Event.ON_START) return@LifecycleEventObserver
                val waiting =
                    synchronized(downloadFiles) {
                        (state as? UpdateState.Downloaded)?.also { state = UpdateState.Idle }
                    } ?: return@LifecycleEventObserver
                val app = AnkiDroidApp.instance
                NotificationManagerCompat.from(app).cancel(NotificationId.ANKIQUEST_UPDATE_DONE)
                if (waiting.apk.file.exists()) {
                    app.startActivity(waiting.apk.installIntent(app))
                }
            },
        )
    }

    /** A failed or moved download that ended off screen is told in a notification. */
    private fun tellAway(
        app: Context,
        finish: Finish,
    ) {
        when (finish) {
            Finish.CANCELLED, Finish.INSTALLING, Finish.WAITING -> return
            Finish.FAILED ->
                tell(
                    app,
                    app.getString(com.ichi2.anki.R.string.app_name),
                    app.getString(R.string.ankiquest_update_failed),
                    app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return,
                )
            Finish.MOVED ->
                tell(
                    app,
                    app.getString(R.string.ankiquest_moved_title),
                    app.getString(R.string.ankiquest_moved_message),
                    Intent(Intent.ACTION_VIEW, RELEASES_URL.toUri()),
                )
        }
    }

    /**
     * Tells the player how a download that ended while the app was off screen went. Tapping
     * it runs [action]: the installer, or the release page.
     */
    @SuppressLint("MissingPermission") // canPostNotifications covers it.
    private fun tell(
        context: Context,
        title: String,
        text: String,
        action: Intent,
    ) {
        if (!canPostNotifications(context)) {
            return
        }
        val tap = PendingIntent.getActivity(context, 0, action, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification =
            NotificationCompat
                .Builder(context, NotificationChannel.GENERAL.id)
                .setSmallIcon(com.ichi2.anki.R.drawable.ic_star_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
        NotificationManagerCompat.from(context).notify(NotificationId.ANKIQUEST_UPDATE_DONE, notification)
    }

    private fun showFinish(
        host: Activity,
        finish: Finish,
    ) {
        when (finish) {
            Finish.CANCELLED, Finish.INSTALLING, Finish.WAITING -> return
            Finish.FAILED ->
                AlertDialog
                    .Builder(host)
                    .setMessage(R.string.ankiquest_update_failed)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            Finish.MOVED ->
                AlertDialog
                    .Builder(host)
                    .setTitle(R.string.ankiquest_moved_title)
                    .setMessage(R.string.ankiquest_moved_message)
                    .setPositiveButton(R.string.ankiquest_moved_open) { _, _ ->
                        host.startActivity(Intent(Intent.ACTION_VIEW, RELEASES_URL.toUri()))
                    }.setNegativeButton(R.string.ankiquest_update_later, null)
                    .show()
        }
    }

    private fun finishProgress() {
        progress?.dismiss()
        progress = null
    }

    private fun apk(context: Context) = ApkDownload(context, UNIVERSAL_APK)

    /** "<release> available", "Downloading… 42%". */
    private fun notice(
        context: Context,
        release: Release,
        percent: Int,
    ) = Notice(
        title = context.getString(R.string.ankiquest_update_title, release.name),
        text = context.getString(R.string.ankiquest_update_downloading, percent),
        percent = percent,
    )

    /** Whether [apk] already holds [release], downloaded but not installed. */
    private fun isDownloaded(
        apk: ApkDownload,
        release: Release,
    ): Boolean {
        if (apk.file.length() != release.apkSize) {
            return false
        }
        val code = apk.info()?.let { PackageInfoCompat.getLongVersionCode(it) } ?: return false
        return baseCode(code) == if (release.nightly) baseCode(release.versionCode) else stableCode(release.number)
    }

    private fun cleanOnce(context: Context) {
        synchronized(downloadFiles) {
            if (cleaned) {
                return
            }
            cleaned = true
        }
        val app = context.applicationContext
        scope.launch {
            try {
                cleanStale(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "ankiquest update cleanup failed")
            }
        }
    }

    /**
     * Deletes a leftover partial download, and the downloaded APK unless it is still newer than the
     * installed build and so may yet be installed.
     */
    internal fun cleanStale(
        context: Context,
        installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
        versionOf: (ApkDownload) -> Long? = { apk -> apk.info()?.let { PackageInfoCompat.getLongVersionCode(it) } },
    ) {
        synchronized(downloadFiles) {
            if (state is UpdateState.Downloading || state is UpdateState.Downloaded) {
                return
            }
            val apk = apk(context)
            apk.deletePartial()
            if (!apk.file.exists()) {
                return
            }
            val downloaded = versionOf(apk)
            if (downloaded == null || baseCode(downloaded) <= baseCode(installedCode)) {
                apk.delete()
            }
        }
    }
}
