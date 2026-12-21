// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.App
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Asset
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Installed
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Nightly
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.State
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.common.utils.android.showThemedToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.lang.ref.WeakReference

/**
 * The companion apps screen: what each app's row says and which buttons it offers. The row's
 * state comes from [AnkiquestEcosystemInstalls]; builds without the GitHub updater keep the
 * same texts and offer the releases pages instead of installing.
 */
object AnkiquestEcosystemScreen {
    /** The row's filled button: the one step forward from the row's state. */
    enum class Action {
        /** Downloads the nightly for an app that is not installed. */
        INSTALL,

        /** Downloads the nightly for an installed app that is behind it. */
        UPDATE,

        /** Reads the nightly again, for an installed app whose latest is unknown. */
        RETRY,

        /** The releases page, for builds that do not install anything themselves. */
        OPEN_RELEASES,
    }

    /** The filled button a row in [state] offers; none when there is nothing to do. */
    fun action(
        state: State,
        source: AnkiquestUpdater.Source,
    ): Action? =
        when (state) {
            is State.NotInstalled -> absent(source)
            is State.Checking -> null
            is State.UpToDate -> if (source == AnkiquestUpdater.Source.GITHUB) null else Action.OPEN_RELEASES
            is State.UpdateAvailable -> if (source == AnkiquestUpdater.Source.GITHUB) Action.UPDATE else Action.OPEN_RELEASES
            is State.LatestUnknown -> if (source == AnkiquestUpdater.Source.GITHUB) Action.RETRY else Action.OPEN_RELEASES
        }

    /** What [action]'s button says. */
    fun label(action: Action): Int =
        when (action) {
            Action.INSTALL -> R.string.ankiquest_ecosystem_install
            Action.UPDATE -> R.string.ankiquest_ecosystem_update
            Action.RETRY -> R.string.ankiquest_ecosystem_retry
            Action.OPEN_RELEASES -> R.string.ankiquest_ecosystem_open_releases
        }

    /** The sentence that says what the app is for, for someone who has never heard of it. */
    fun about(app: App): Int = ABOUT.getValue(app.id)

    /** What the app cannot work without; null when there is nothing. */
    fun needs(app: App): Int? = NEEDS[app.id]

    /** The setting to change in the app; null when there is none. */
    fun setup(app: App): Int? = SETUP[app.id]

    /** What to be plain about before using the app; null for most of them. */
    fun warn(app: App): Int? = WARN[app.id]

    /** The repository's releases page, which carries the same APK. */
    fun openReleases(
        context: Context,
        app: App,
    ) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, app.releasesUrl.toUri()))
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "No browser for companion releases")
        }
    }

    /** Install and Update need the build's own updater; the releases page carries the same APK. */
    private fun absent(source: AnkiquestUpdater.Source): Action? =
        if (source == AnkiquestUpdater.Source.GITHUB) Action.INSTALL else Action.OPEN_RELEASES

    private val ABOUT =
        mapOf(
            "hoshi" to R.string.ankiquest_ecosystem_about_hoshi,
            "microreview" to R.string.ankiquest_ecosystem_about_microreview,
            "ankiblock" to R.string.ankiquest_ecosystem_about_ankiblock,
            "wear" to R.string.ankiquest_ecosystem_about_wear,
            "garmanki" to R.string.ankiquest_ecosystem_about_garmanki,
            "ankiconnect" to R.string.ankiquest_ecosystem_about_ankiconnect,
            "mcp" to R.string.ankiquest_ecosystem_about_mcp,
        )

    private val NEEDS =
        mapOf(
            "wear" to R.string.ankiquest_ecosystem_needs_wear,
            "garmanki" to R.string.ankiquest_ecosystem_needs_garmanki,
            "ankiconnect" to R.string.ankiquest_ecosystem_needs_ankiconnect,
            "mcp" to R.string.ankiquest_ecosystem_needs_mcp,
        )

    private val SETUP =
        mapOf(
            "hoshi" to R.string.ankiquest_ecosystem_setup_hoshi,
            "microreview" to R.string.ankiquest_ecosystem_setup_microreview,
            "ankiblock" to R.string.ankiquest_ecosystem_setup_ankiblock,
            "wear" to R.string.ankiquest_ecosystem_setup_wear,
        )

    private val WARN = mapOf("mcp" to R.string.ankiquest_ecosystem_warn_mcp)
}

/**
 * The installed companion apps: which nightly each one has, whether the installed build is
 * it, and the download that brings it over. The nightlies keep one fixed version name and
 * code, so an install counts as current when its APK hashes to any digest of the release.
 * Nothing is stored; checks are kept in memory for an hour.
 *
 * Installs run in this object, so a download survives leaving the page; the APK itself goes
 * through [ApkDownload], which keeps the finished file in the cache, and [BackgroundWork]
 * holds the app while it runs.
 */
object AnkiquestEcosystemInstalls {
    /** What is installed, without asking GitHub anything. */
    fun installed(
        context: Context,
        app: App,
    ): Installed? = packageInfo(context, app)?.let { Installed(it.versionName, it.lastUpdateTime, null) }

    /** The nightly kept from an earlier check, while it is still fresh; see [FRESH_MS]. */
    fun cachedNightly(app: App): Nightly? {
        val now = TimeManager.time.intTimeMS()
        return synchronized(nightlies) {
            nightlies[app.id]?.takeIf { now - it.at < FRESH_MS }?.nightly
        }
    }

    /**
     * The app's state on this device: installed apps are compared with the nightly by the
     * SHA-256 of their APK, so an install made anywhere counts. [force] reads the nightly
     * again instead of taking the kept one.
     */
    suspend fun state(
        context: Context,
        app: App,
        force: Boolean,
    ): State {
        val info = packageInfo(context, app) ?: return State.NotInstalled(nightly(app, force))
        val release = nightly(app, force)
        val digest = if ((release?.digests ?: emptySet()).isNotEmpty()) digestOf(app, info) else null
        return AnkiquestEcosystem.compared(Installed(info.versionName, info.lastUpdateTime, digest), release)
    }

    /** The app's launch intent, or null when Open would lead nowhere. */
    fun openIntent(
        context: Context,
        app: App,
    ): Intent? = context.packageManager.getLaunchIntentForPackage(app.packageName)

    /**
     * Downloads the app's latest nightly and hands its APK to Android's installer. One
     * download at a time; a download put off until later is taken from the cache instead of
     * downloaded again. Any check that fails points to the releases page instead.
     */
    fun install(
        activity: Activity,
        app: App,
    ) {
        if (install?.isCompleted == false) {
            // A page opened again during the download shows it again instead of ignoring the tap.
            downloading?.let { progress = showProgress(activity, it) }
            return
        }
        val context = activity.applicationContext
        val name = AnkiquestEcosystem.displayName(app)
        val host = WeakReference(activity)
        downloading = name
        progress = showProgress(activity, name)
        install = scope.launch { install(context, host, app, name) }
    }

    /** Stops the running download, if any; what it already wrote is deleted. */
    fun cancelInstall() {
        install?.cancel()
        running?.cancel()
    }

    /** What the download ended with: the installer, or the releases page when it is nothing. */
    private suspend fun install(
        context: Context,
        host: WeakReference<Activity>,
        app: App,
        name: String,
    ) {
        try {
            val release = nightly(app, force = true)
            val asset = release?.let { AnkiquestEcosystem.asset(it, app, Build.SUPPORTED_ABIS.toList()) }
            if (asset == null) {
                fail(context, host, app, name)
                return
            }
            // Leaving the app does not stall the download; the finished APK stays cached.
            val apk =
                BackgroundWork.hold(context, BackgroundWork.Work.COMPANION, notice(context, name, 0)) {
                    download(context, app, asset) { percent ->
                        BackgroundWork.update(context, BackgroundWork.Work.COMPANION, notice(context, name, percent))
                        withContext(Dispatchers.Main) {
                            progress?.update(context.getString(R.string.ankiquest_ecosystem_downloading, name, percent))
                        }
                    }
                }
            withContext(Dispatchers.Main) {
                if (AnkiquestApkHandoff.inFront()) {
                    AnkiquestApkHandoff.open(host.alive(), context, apk)
                } else {
                    // The installer cannot open from the background; it opens when the app returns.
                    AnkiquestApkHandoff.keep(context, apk, name, context.getString(R.string.ankiquest_ecosystem_ready, name))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "ankiquest companion install failed")
            fail(context, host, app, name)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                progress?.dismiss()
                progress = null
                downloading = null
            }
        }
    }

    /**
     * The nightly could not be installed: the page offers the releases page, which carries the
     * same APK. Off screen a notification says it too, and a closed page leaves a short message.
     */
    private suspend fun fail(
        context: Context,
        host: WeakReference<Activity>,
        app: App,
        name: String,
    ) = withContext(Dispatchers.Main) {
        val failed = context.getString(R.string.ankiquest_ecosystem_failed, name)
        val page = host.alive()
        page?.let { offer(it, app, failed) }
        if (!AnkiquestApkHandoff.inFront()) {
            AnkiquestApkHandoff.tellAway(context, name, failed, Intent(Intent.ACTION_VIEW, app.releasesUrl.toUri()))
        } else if (page == null) {
            showThemedToast(context, failed, shortLength = false)
        }
    }

    private fun WeakReference<Activity>.alive(): Activity? = get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    /** The download dialog, kept by the page that asked for it; gone when that page is. */
    private class Progress(
        val host: WeakReference<Activity>,
        val dialog: AlertDialog,
    ) {
        fun update(message: String) {
            val activity = host.get() ?: return
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                dialog.setMessage(message)
            }
        }

        fun dismiss() {
            if (!dialog.isShowing) return
            val activity = host.get()
            if (activity == null || activity.isFinishing || activity.isDestroyed) return
            dialog.dismiss()
        }
    }

    private fun showProgress(
        activity: Activity,
        name: String,
    ): Progress {
        progress?.dismiss()
        val dialog =
            AlertDialog
                .Builder(activity)
                .setMessage(activity.getString(R.string.ankiquest_ecosystem_downloading, name, 0))
                .setNegativeButton(android.R.string.cancel) { _, _ -> cancelInstall() }
                .setOnCancelListener { cancelInstall() }
                .show()
        // A page that closes takes its dialog with it; the download itself goes on.
        (activity as? LifecycleOwner)?.lifecycle?.addObserver(
            LifecycleEventObserver { _, event ->
                if (event != Lifecycle.Event.ON_DESTROY) return@LifecycleEventObserver
                if (dialog.isShowing) dialog.dismiss()
            },
        )
        return Progress(WeakReference(activity), dialog)
    }

    private fun offer(
        page: Activity,
        app: App,
        failed: String,
    ) {
        AlertDialog
            .Builder(page)
            .setMessage(failed)
            .setPositiveButton(R.string.ankiquest_ecosystem_open_releases) { _, _ ->
                AnkiquestEcosystemScreen.openReleases(page, app)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Downloads [asset] into the cache and checks it as the page's own loop did: the size,
     * the digest and the package name. Throws when any check fails; the caller offers the
     * releases page.
     */
    internal suspend fun download(
        context: Context,
        app: App,
        asset: Asset,
        onProgress: suspend (Int) -> Unit = {},
    ): ApkDownload {
        val apk = ApkDownload(context, asset.name)
        running = apk
        try {
            // The kept file counts only as this exact build: a stale nightly hashes differently.
            if (!downloaded(apk, asset)) {
                apk.delete()
                apk.fetch(asset.url, asset.size, onProgress)
            }
            check(apk.file.length() == asset.size) { "downloaded size does not match" }
            asset.digest?.let { digest ->
                check(ApkDownload.sha256(apk.file) == digest) { "downloaded apk does not match its digest" }
            }
            check(apk.info()?.packageName == app.packageName) { "unexpected companion package" }
            return apk
        } catch (e: CancellationException) {
            // A cancelled download leaves no partial file behind, as ApkDownload.cancel promises.
            apk.delete()
            throw e
        } catch (e: Exception) {
            apk.delete()
            throw e
        } finally {
            running = null
        }
    }

    /** Whether [apk] already holds exactly [asset], put off from an earlier try. */
    private suspend fun downloaded(
        apk: ApkDownload,
        asset: Asset,
    ): Boolean {
        if (!apk.file.exists() || apk.file.length() != asset.size) {
            return false
        }
        val digest = asset.digest ?: return true
        return ApkDownload.sha256(apk.file) == digest
    }

    private fun notice(
        context: Context,
        name: String,
        percent: Int,
    ) = BackgroundWork.Notice(
        title = name,
        text = context.getString(R.string.ankiquest_ecosystem_downloading, name, percent),
        percent = percent,
    )

    /** The installed app's package, read without asking GitHub anything. */
    private fun packageInfo(
        context: Context,
        app: App,
    ): PackageInfo? = runCatching { context.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()

    /**
     * The nightly release, kept for an hour so the page does not spend GitHub's unauthenticated
     * requests; [force] reads it again. [url] is the release to read; the app's own by default.
     */
    internal suspend fun nightly(
        app: App,
        force: Boolean,
        url: String = app.nightlyUrl,
    ): Nightly? {
        val now = TimeManager.time.intTimeMS()
        if (!force) {
            synchronized(nightlies) {
                nightlies[app.id]?.takeIf { now - it.at < FRESH_MS }?.let { return it.nightly }
            }
        }
        val release = fetch(app, url)
        // Only a read nightly is kept: a failure is not what the hour guards against, and
        // holding it would leave the page saying "could not be checked" until a manual refresh.
        if (release != null) {
            synchronized(nightlies) { nightlies[app.id] = Release(at = now, nightly = release) }
        }
        return release
    }

    /** Reads the app's `nightly` release from [url]. Anything unreadable means no nightly to offer. */
    internal suspend fun fetch(
        app: App,
        url: String,
    ): Nightly? =
        withContext(Dispatchers.IO) {
            try {
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .header("Accept", "application/vnd.github+json")
                        .build()
                ApkDownload.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext null
                    }
                    AnkiquestEcosystem.nightly(response.body.string(), app)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    /**
     * The installed APK's SHA-256. The file is readable without any permission; while the
     * package's install time is unchanged, the same file is not hashed again.
     */
    private suspend fun digestOf(
        app: App,
        info: PackageInfo,
    ): String? {
        val source = info.applicationInfo?.let { File(it.sourceDir) } ?: return null
        synchronized(digests) {
            digests[app.packageName]?.takeIf { it.at == info.lastUpdateTime }?.let { return it.digest }
        }
        val digest = ApkDownload.sha256(source)
        synchronized(digests) { digests[app.packageName] = Hash(at = info.lastUpdateTime, digest = digest) }
        return digest
    }

    /** A release read at [at]; `null` for one that could not be read. */
    private class Release(
        val at: Long,
        val nightly: Nightly?,
    )

    /** The hash of an install from [at]; `null` when the APK could not be read. */
    private class Hash(
        val at: Long,
        val digest: String?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nightlies = mutableMapOf<String, Release>()
    private val digests = mutableMapOf<String, Hash>()
    private var install: Job? = null

    /** The name of the app being downloaded, and the dialog that shows it. Main thread only. */
    private var downloading: String? = null
    private var progress: Progress? = null
    private var running: ApkDownload? = null

    /** How long a check's answer is kept: GitHub allows 60 unauthenticated requests an hour. */
    private const val FRESH_MS = 60 * 60 * 1000L
}
