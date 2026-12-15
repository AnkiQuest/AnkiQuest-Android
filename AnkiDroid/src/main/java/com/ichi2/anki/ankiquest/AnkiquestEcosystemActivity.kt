// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.ichi2.anki.AnkiActivity
import com.ichi2.anki.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import timber.log.Timber
import java.io.File
import com.ichi2.anki.ankiquest.ui.R as AnkiquestR

/**
 * The companion apps: every adopted app in one list, offered the latest nightly of its
 * repository. GitHub builds use the package installer. Other builds open the release page.
 */
class AnkiquestEcosystemActivity : AnkiActivity(R.layout.activity_ankiquest_ecosystem) {
    private lateinit var list: LinearLayout
    private var installation: Job? = null
    private var downloadCall: Call? = null

    /** One row per app, refreshed on every resume so an install shows up once it is done. */
    private var rows: List<AnkiquestEcosystemScreen.Row> = emptyList()

    /** Metadata for the last nightly offered for each app. */
    private val nightlies = mutableMapOf<String, AnkiquestEcosystem.Nightly?>()

    override fun onCreate(savedInstanceState: Bundle?) {
        if (showedActivityFailedScreen(savedInstanceState)) {
            return
        }
        super.onCreate(savedInstanceState)

        findViewById<TextView>(R.id.aq_ecosystem_title).let { ViewCompat.setAccessibilityHeading(it, true) }
        findViewById<ImageButton>(R.id.aq_ecosystem_back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        val root = findViewById<View>(R.id.aq_ecosystem_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        list = findViewById(R.id.aq_ecosystem_list)
    }

    override fun onDestroy() {
        cancelInstall()
        super.onDestroy()
    }

    private fun cancelInstall() {
        installation?.cancel()
        downloadCall?.cancel()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        rows = AnkiquestEcosystem.apps().map { AnkiquestEcosystemScreen.Row(it, AnkiquestEcosystemScreen.installed(this, it)) }
        for (row in rows) {
            list.addView(rowView(row))
        }
    }

    private fun rowView(row: AnkiquestEcosystemScreen.Row): View {
        val context = this
        val column =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
        column.addView(
            TextView(context).apply {
                text = AnkiquestEcosystemScreen.displayName(row.app)
                textSize = 16f
                setTextColor(getColor(AnkiquestR.color.aq_home_text))
            },
        )
        column.addView(
            TextView(context).apply {
                text = summary(row)
                textSize = 14f
                setTextColor(getColor(AnkiquestR.color.aq_home_muted))
            },
        )
        column.addView(
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                setText(AnkiquestEcosystemScreen.actionLabel(row))
                minimumHeight = dp(48)
                setOnClickListener { install(row) }
            },
        )
        return column
    }

    /** What the row says under the app's name: whether it is installed, and which nightly is offered. */
    private fun summary(row: AnkiquestEcosystemScreen.Row): String {
        val nightly = nightlies[row.app.id]
        return when {
            nightly == null ->
                getString(
                    if (row.installed) R.string.ankiquest_ecosystem_installed else R.string.ankiquest_ecosystem_not_installed,
                )
            else -> getString(R.string.ankiquest_ecosystem_nightly, nightly.commit ?: row.app.id, nightly.builtAt ?: "")
        }
    }

    /**
     * Offers the newest nightly: reads the release, downloads its APK and hands it to the
     * package installer. Any step that fails points to the releases page instead.
     */
    private fun install(row: AnkiquestEcosystemScreen.Row) {
        val name = AnkiquestEcosystemScreen.displayName(row.app)
        if (installation?.isCompleted == false) {
            return
        }
        if (AnkiquestUpdater.source() != AnkiquestUpdater.Source.GITHUB) {
            openReleases(row)
            return
        }
        installation =
            lifecycleScope.launch {
                val dialog =
                    AlertDialog
                        .Builder(this@AnkiquestEcosystemActivity)
                        .setMessage(getString(R.string.ankiquest_ecosystem_downloading, name))
                        .setNegativeButton(android.R.string.cancel) { _, _ -> cancelInstall() }
                        .setOnCancelListener { cancelInstall() }
                        .show()
                try {
                    val nightly = AnkiquestEcosystemScreen.fetchNightly(row.app) ?: return@launch offerReleases(row, name)
                    nightlies[row.app.id] = nightly
                    val call = AnkiquestHttp.client.newCall(Request.Builder().url(nightly.apkUrl).build())
                    downloadCall = call
                    val file = withContext(Dispatchers.IO) { download(call, nightly, row.app) }
                    val uri =
                        FileProvider.getUriForFile(
                            this@AnkiquestEcosystemActivity,
                            AnkiquestGallery.authority(this@AnkiquestEcosystemActivity),
                            file,
                        )
                    startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    Timber.w(e, "ankiquest companion install failed")
                    offerReleases(row, name)
                } finally {
                    downloadCall = null
                    dialog.dismiss()
                }
            }
    }

    /** Downloads [nightly] into the cache; the installer copies from there. */
    private fun download(
        call: Call,
        nightly: AnkiquestEcosystem.Nightly,
        app: AnkiquestEcosystem.App,
    ): File {
        val folder = File(cacheDir, "ankiquest").apply { mkdirs() }
        val file = File.createTempFile("companion-", ".apk", folder)
        try {
            call.execute().use { response ->
                check(response.isSuccessful) { "download returned ${response.code}" }
                response.body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var remaining = nightly.apkSize
                        while (remaining > 0) {
                            val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                            check(count > 0) { "incomplete download" }
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                        check(input.read() == -1) { "oversized download" }
                    }
                }
            }
            check(packageManager.getPackageArchiveInfo(file.path, 0)?.packageName == app.packageName) {
                "unexpected companion package"
            }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun openReleases(row: AnkiquestEcosystemScreen.Row) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, row.app.releasesUrl.toUri()))
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "No browser for companion releases")
        }
    }

    /** The nightly could not be installed: the releases page carries the same APK. */
    private fun offerReleases(
        row: AnkiquestEcosystemScreen.Row,
        name: String,
    ) {
        AlertDialog
            .Builder(this)
            .setMessage(getString(R.string.ankiquest_ecosystem_failed, name))
            .setPositiveButton(R.string.ankiquest_ecosystem_open_releases) { _, _ ->
                openReleases(row)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        fun intent(context: Context): Intent = Intent(context, AnkiquestEcosystemActivity::class.java)
    }
}
