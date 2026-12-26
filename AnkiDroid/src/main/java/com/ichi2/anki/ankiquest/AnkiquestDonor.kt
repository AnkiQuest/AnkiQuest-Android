// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.annotation.VisibleForTesting
import com.ichi2.anki.AnkiDroidApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Who owns a collection's donation: the signed-in account, or whoever holds the retraction code
 * this device made. The server keeps one owner per collection ID.
 */
internal sealed class AnkiquestDonor(
    val server: HomeAccount,
) {
    /** Names the owner in this device's records. Never contains a credential. */
    abstract val key: String

    /** Whether a request may still go out for this owner. */
    abstract fun active(): Boolean

    abstract fun path(id: String): String

    abstract fun request(path: String): Request.Builder

    /** Whether [answer] has exactly the fields a record for this owner has. */
    abstract fun owns(answer: JSONObject): Boolean

    fun <T> call(
        request: Request,
        timeout: AnkiquestApi.Timeout = AnkiquestApi.Timeout.STANDARD,
        read: (Response) -> T,
    ): T = AnkiquestApi.call(request, timeout, { if (!active()) throw HomeAccountChanged() }, read)

    suspend fun json(
        method: String,
        path: String,
        body: JSONObject?,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            call(request(path).method(method, body?.let(AnkiquestApi::body)).build()) { AnkiquestApi.jsonObject(it) }
        }

    /** [left] is a player who signed out here before the server had their withdrawal. */
    class Account(
        account: HomeAccount,
        private val left: Boolean = false,
    ) : AnkiquestDonor(account) {
        override val key = account.notificationAccount

        override fun active() = left || (server.token.isNotEmpty() && HomeAccount.current()?.scope == server.scope)

        override fun path(id: String) = "api/donations/${server.encodedUser}/$id"

        override fun request(path: String) = AnkiquestApi.request(server, path)

        override fun owns(answer: JSONObject) = answer.length() == 2
    }

    /** Without an account. [code] goes to the server only in [CODE_HEADER], and never with an account's token. */
    class Code(
        server: String,
        val code: String,
        private val current: () -> Boolean,
    ) : AnkiquestDonor(HomeAccount(server, "", "")) {
        override val key = "$CODE_KEY$server"

        override fun active() = current()

        override fun path(id: String) = "api/accountless-donations/$id"

        override fun request(path: String) = AnkiquestApi.request(server.url(path), "", server.language).header(CODE_HEADER, code)

        // An ID nobody has enrolled yet has no owner.
        override fun owns(answer: JSONObject) =
            answer.length() == 2 || (answer.length() == 3 && answer.optJSONObject("owner")?.toString() == """{"kind":"code"}""")
    }

    companion object {
        const val CODE_HEADER = "X-AnkiQuest-Retraction-Code"

        /** Starts [key] for every donation without an account. */
        const val CODE_KEY = "code@"
    }
}

/**
 * The retraction codes this device made, by collection ID. Encrypted with a key the Android
 * Keystore holds, outside backups and outside the synced collection. Never log an [Entry].
 */
internal object AnkiquestDonationCodes {
    class Entry(
        val id: String,
        val code: String,
        val server: String,
    ) {
        override fun toString() = "Entry(id=$id)"
    }

    interface Seal {
        fun seal(plain: ByteArray): ByteArray

        fun open(sealed: ByteArray): ByteArray
    }

    private const val FILE = "ankiquest-donation-codes"
    private const val CODE_BYTES = 16
    private val SAVED = Regex("""\b([0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})\b[\s\S]*\b([0-9a-f]{32})\b""")

    @VisibleForTesting
    var seal: Seal = KeystoreSeal

    private var cached: List<Entry>? = null

    private fun file() = AtomicFile(File(AnkiDroidApp.instance.noBackupFilesDir, FILE))

    /** A new code: 128 random bits. */
    fun create(): String = ByteArray(CODE_BYTES).also { SecureRandom().nextBytes(it) }.toHexString()

    /** The ID and code in [text] as [saved] writes them, or null. */
    fun parse(text: String): Pair<String, String>? = SAVED.find(text.lowercase())?.let { it.groupValues[1] to it.groupValues[2] }

    @Synchronized
    fun find(id: String): Entry? = read()?.firstOrNull { it.id == id }

    /** Whether [entry] is safely stored. Without that nobody may enroll with it. */
    @Synchronized
    fun save(entry: Entry): Boolean {
        val entries = read() ?: return false
        return write(entries.filter { it.id != entry.id } + entry)
    }

    @Synchronized
    fun forget(id: String): Boolean {
        val entries = read() ?: return false
        return entries.none { it.id == id } || write(entries.filter { it.id != id })
    }

    /** Null when there are codes this device cannot read: they must not be overwritten. */
    private fun read(): List<Entry>? {
        cached?.let { return it }
        val file = file()
        if (!file.baseFile.exists()) {
            return emptyList()
        }
        return try {
            val rows = JSONArray(seal.open(file.readFully()).decodeToString())
            (0 until rows.length())
                .map { rows.getJSONObject(it) }
                .map { Entry(it.getString("id"), it.getString("code"), it.getString("server")) }
                .also { cached = it }
        } catch (e: IOException) {
            unreadable(e)
        } catch (e: GeneralSecurityException) {
            unreadable(e)
        } catch (e: ProviderException) {
            unreadable(e)
        } catch (e: JSONException) {
            unreadable(e)
        }
    }

    // The error's message could quote the codes, so only its kind is logged.
    private fun unreadable(error: Exception): List<Entry>? {
        Timber.w("AnkiQuest donation codes are unreadable: %s", error.javaClass.simpleName)
        return null
    }

    private fun write(entries: List<Entry>): Boolean {
        val rows = JSONArray(entries.map { JSONObject().put("id", it.id).put("code", it.code).put("server", it.server) })
        val file = file()
        return try {
            val sealed = seal.seal(rows.toString().encodeToByteArray())
            cached = null
            file.writeDonationBytes(sealed)
            cached = entries
            true
        } catch (e: IOException) {
            unreadable(e)
            false
        } catch (e: GeneralSecurityException) {
            unreadable(e)
            false
        } catch (e: ProviderException) {
            // The Keystore's own failures are unchecked.
            unreadable(e)
            false
        }
    }

    @VisibleForTesting
    @Synchronized
    fun forgetMemory() {
        cached = null
    }

    private object KeystoreSeal : Seal {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "ankiquestDonationCodes"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        private fun stored(): SecretKey? = KeyStore.getInstance(STORE).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

        private fun created(): SecretKey =
            KeyGenerator
                .getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
                .apply {
                    init(
                        KeyGenParameterSpec
                            .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .build(),
                    )
                }.generateKey()

        override fun seal(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, stored() ?: created()) }
            return cipher.iv + cipher.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray {
            val key = stored() ?: throw GeneralSecurityException("The key is gone")
            if (sealed.size <= IV_BYTES) {
                throw GeneralSecurityException("The file is too short")
            }
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        }
    }
}

/** Android can return from finishWrite even when the final rename failed. */
internal fun AtomicFile.writeDonationBytes(bytes: ByteArray) {
    val out = startWrite()
    try {
        out.write(bytes)
        finishWrite(out)
    } catch (e: IOException) {
        failWrite(out)
        throw e
    }
    if (!readFully().contentEquals(bytes)) {
        throw IOException("The donation file was not saved")
    }
}
