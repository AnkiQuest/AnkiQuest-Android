// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import androidx.core.content.FileProvider
import com.ichi2.anki.compat.PackageInfoFlagsCompat
import com.ichi2.anki.compat.getPackageArchiveInfoCompat
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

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

    /** Downloads [url] into [file], which appears only once it is complete. Blocks between [onProgress] calls. */
    suspend fun fetch(
        url: String,
        size: Long,
        onProgress: suspend (Int) -> Unit,
    ) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.isSuccessful) { "download returned ${response.code}" }
            val body = response.body
            val total = body.contentLength().takeIf { it > 0 } ?: size
            var done = 0L
            var shown = -1
            body.byteStream().use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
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
    }

    /** Opens Android's installer on [file]. */
    fun installIntent(context: Context): Intent {
        val uri = FileProvider.getUriForFile(context, AnkiquestGallery.authority(context), file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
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
    }
}
