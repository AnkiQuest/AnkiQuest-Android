// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import androidx.core.content.FileProvider
import com.ichi2.anki.compat.PackageInfoFlagsCompat
import com.ichi2.anki.compat.getPackageArchiveInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal const val APK_MIME = "application/vnd.android.package-archive"

/**
 * An APK downloaded from GitHub and handed to Android's installer. The finished file stays in the
 * cache, so an install put off until later doesn't download it again.
 */
internal class ApkDownload(
    context: Context,
    name: String,
) {
    val file = File(File(context.cacheDir, "ankiquest").apply { mkdirs() }, name)
    private val partial = File(file.path + ".part")
    private val packages = context.packageManager
    private var call: Call? = null

    /** What the finished download holds; null when there is none or it can't be read. */
    fun info(): PackageInfo? =
        runCatching {
            packages.getPackageArchiveInfoCompat(file.path, PackageInfoFlagsCompat.EMPTY)
        }.getOrNull()

    fun delete() {
        file.delete()
        deletePartial()
    }

    fun deletePartial() {
        partial.delete()
    }

    /** Cancels a running [fetch]; a cancelled download leaves no file behind. */
    fun cancel() {
        call?.cancel()
        deletePartial()
    }

    /** Downloads [url] into [file], which appears only once it is complete. Blocks between [onProgress] calls. */
    suspend fun fetch(
        url: String,
        size: Long,
        onProgress: suspend (Int) -> Unit,
    ) {
        val started = client.newCall(Request.Builder().url(url).build()).also { call = it }
        try {
            started.execute().use { response ->
                check(response.isSuccessful) { "download returned ${response.code}" }
                val body = response.body
                val total = body.contentLength().takeIf { it > 0 } ?: size
                var done = 0L
                var shown = -1
                body.byteStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            val percent = if (total > 0) (done * 100 / total).toInt() else 0
                            if (percent != shown) {
                                shown = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
                check(total <= 0 || done == total) { "download incomplete: $done of $total" }
            }
            file.delete()
            check(partial.renameTo(file)) { "cannot move the download into place" }
        } finally {
            call = null
        }
    }

    /** Opens Android's installer on [file]. */
    fun installIntent(context: Context): Intent {
        val uri = FileProvider.getUriForFile(context, AnkiquestGallery.authority(context), file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    companion object {
        /** Also reads the release lists: GitHub's answers can be slow. */
        val client =
            AnkiquestHttp.client
                .newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()

        /** The file's SHA-256 as lowercase hex, or null when it cannot be read. */
        suspend fun sha256(file: File): String? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                        }
                    }
                    digest.digest().joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
                }.getOrNull()
            }
    }
}
