// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import timber.log.Timber
import java.io.File
import com.ichi2.anki.ankiquest.ui.R as AnkiquestR

/**
 * The companion apps: every adopted app in one list, offered the latest nightly of its
 * repository. None of them updates itself, so Install and Update both fetch the newest
 * nightly and hand it to the package installer; Open is not offered, because the newest
 * nightly is always at least what is installed.
 */
class AnkiquestEcosystemActivity : AnkiActivity(R.layout.activity_ankiquest_ecosystem) {
    private lateinit var list: LinearLayout

    /** One row per app, refreshed on every resume so an install shows up once it is done. */
    private var rows: List<AnkiquestEcosystemScreen.Row> = emptyList()

    /** The nightlies already read this session, so a row does not ask GitHub twice. */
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
        lifecycleScope.launch {
            val nightly =
                try {
                    // A failed fetch is not kept, so the next click reads GitHub again.
                    nightlies[row.app.id]
                        ?: AnkiquestEcosystemScreen.fetchNightly(row.app)?.also { nightlies[row.app.id] = it }
                        ?: return@launch offerReleases(row, name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "ankiquest companion nightly fetch failed")
                    return@launch offerReleases(row, name)
                }
            val dialog =
                AlertDialog
                    .Builder(this@AnkiquestEcosystemActivity)
                    .setMessage(getString(R.string.ankiquest_ecosystem_downloading, name))
                    .setCancelable(false)
                    .show()
            try {
                val file = withContext(Dispatchers.IO) { download(nightly) }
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
                Timber.w(e, "ankiquest companion install failed")
                offerReleases(row, name)
            } finally {
                dialog.dismiss()
            }
        }
    }

    /** Downloads [nightly] into the cache; the installer copies from there. */
    private fun download(nightly: AnkiquestEcosystem.Nightly): File {
        val folder = File(cacheDir, "ankiquest").apply { mkdirs() }
        val file = File(folder, "companion-${nightly.apkName}")
        val request = Request.Builder().url(nightly.apkUrl).build()
        AnkiquestHttp.client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "download returned ${response.code}" }
            response.body.byteStream().use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }
        return file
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
                startActivity(Intent(Intent.ACTION_VIEW, row.app.releasesUrl.toUri()))
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        fun intent(context: Context): Intent = Intent(context, AnkiquestEcosystemActivity::class.java)
    }
}
