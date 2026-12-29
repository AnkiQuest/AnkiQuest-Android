// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import org.ankiquest.core.BuildConfig
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * The server answered with a status other than success; [explanation] is its own `{"error": ...}` text,
 * when it gave one. The message carries it for the screens that show it.
 */
class AnkiquestHttpException(
    val code: Int,
    val explanation: String? = null,
    /** The server wants the player to sign in with their provider again first (`"reauth": true`). */
    val reauth: Boolean = false,
    /** The password was right and the account wants its two-factor code (`"second_factor": true`). */
    val secondFactor: Boolean = false,
    /** The player has to accept the server's terms before they post (`"terms": 1`). */
    val terms: Boolean = false,
) : IOException(explanation ?: "HTTP $code") {
    /**
     * The status only. Logged exceptions print this and reach crash reports through logcat; the
     * server's text can quote what the player sent (#216).
     */
    override fun toString(): String = "${javaClass.name}: HTTP $code"
}

/** The signed-in account is no longer the one a request was prepared for. */
class HomeAccountChanged : IOException("The AnkiQuest account changed")

/**
 * Every request to an AnkiQuest server goes through here, so they share one transport policy, one set
 * of timeouts and one error type. Redirects are never followed: a bearer token or a private message
 * must not travel to a destination other than the one it was addressed to, and every caller treats a
 * redirect as a failure.
 */
object AnkiquestApi {
    /** How long a request may take. */
    enum class Timeout {
        /** The server's picture for a share, drawn on the phone instead when it is late. */
        PICTURE,

        /** Optional extras such as profile pictures, which must never hold up anything else. */
        QUICK,

        /** Ordinary JSON requests. */
        STANDARD,

        /** Deck packages of up to 25 MB, in either direction. */
        TRANSFER,
    }

    /** Whether a request may go out without a token. */
    enum class Token {
        /** Sent with the account's token when it has one, without one otherwise. */
        OPTIONAL,

        /** Refused with [HTTP_UNAUTHORIZED] before sending when the account has no token. */
        REQUIRED,
    }

    val json = "application/json".toMediaType()

    /** Names the companions this app draws, so the server leaves out moments about others (docs/mobile-api.md). */
    private const val COMPANION_ART_HEADER = "X-AnkiQuest-Companion-Art"

    /**
     * The companions the app has art for, as the server names them, for [COMPANION_ART_HEADER]. Core
     * has no art, so the app sets this when it starts. Read for each request: packs are downloaded later.
     */
    @Volatile
    var drawnCompanions: () -> List<String> = { emptyList() }

    /**
     * Called on the request's thread when the server refused a post until the player accepts its terms.
     * The app sets this when it starts, to ask them.
     */
    @Volatile
    var termsRefused: () -> Unit = {}

    private val base =
        AnkiquestHttp.client
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                // Apply the host policy before sending or resolving any request.
                val request = chain.request()
                if (!AnkiquestHosts.secure(request.url)) {
                    throw AnkiquestAccount.InsecureServer()
                }
                chain.proceed(request)
            }.addNetworkInterceptor { chain ->
                // A loopback URL must not send cleartext credentials through an HTTP proxy.
                val request = chain.request()
                if (BuildConfig.STORE_TRANSPORT && !request.url.isHttps) {
                    if (!AnkiquestHosts.staysOnDevice(chain.connection()?.route())) {
                        throw AnkiquestAccount.InsecureServer()
                    }
                }
                chain.proceed(request)
            }.build()
    private val quick = base.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
    private val picture = base.newBuilder().callTimeout(1, TimeUnit.SECONDS).build()
    private val standard = base.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    private val transfer =
        base
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()

    fun client(timeout: Timeout): OkHttpClient =
        when (timeout) {
            Timeout.PICTURE -> picture
            Timeout.QUICK -> quick
            Timeout.STANDARD -> standard
            Timeout.TRANSFER -> transfer
        }

    /** A request to [url] carrying [token], when there is one, [language] and the companions this app draws. */
    fun request(
        url: HttpUrl,
        token: String,
        language: String,
    ): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("Accept-Language", language)
            .header(COMPANION_ART_HEADER, drawnCompanions().joinToString(", "))
            .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }

    /** A request to [path] on [account]'s server, with its credentials and language. */
    fun request(
        account: HomeAccount,
        path: String,
    ): Request.Builder = request(account.url(path), account.token, account.language)

    fun body(value: JSONObject): RequestBody = value.toString().toRequestBody(json)

    /** Fails unless [account] is still the signed-in account. */
    fun requireCurrent(account: HomeAccount) {
        if (HomeAccount.current()?.scope != account.scope) throw HomeAccountChanged()
    }

    /**
     * Sends [request] and hands a successful response to [read]. [check] runs before sending and again
     * once the server has answered, so an answer for an account that was signed out in the meantime is
     * never used.
     *
     * @throws AnkiquestHttpException when the server answers with anything but success, redirects included
     */
    fun <T> call(
        request: Request,
        timeout: Timeout = Timeout.STANDARD,
        check: () -> Unit = {},
        read: (Response) -> T,
    ): T {
        check()
        return client(timeout).newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val text = runCatching { response.peekBody(ERROR_BYTES).string() }.getOrNull()
                check()
                val terms = response.code == HTTP_FORBIDDEN && text?.let(::wantsTerms) == true
                if (terms) {
                    termsRefused()
                }
                throw AnkiquestHttpException(
                    response.code,
                    // The app asks the player itself; the server's words are for apps that can't.
                    text?.takeIf { !terms }?.let(::explanation),
                    reauth = text?.let { flag(it, "reauth") } == true,
                    secondFactor = text?.let { flag(it, "second_factor") } == true,
                    terms = terms,
                )
            }
            // A parse failure quotes the answer it could not read; keep it out of logs.
            val value =
                try {
                    read(response)
                } catch (e: JSONException) {
                    Timber.w("AnkiQuest response did not match the expected JSON (HTTP %d)", response.code)
                    throw redacted(e)
                }
            value.also { check() }
        }
    }

    /**
     * [error] without its message. org.json quotes the text it could not read, which can hold a token or
     * private messages, and logged exceptions reach crash reports through logcat. The stack trace stays.
     */
    fun redacted(error: JSONException): JSONException = JSONException(UNREADABLE).also { it.stackTrace = error.stackTrace }

    /**
     * [call] for [account], which must be the signed-in account when the request is sent and, unless
     * [recheck] is false, when it is answered. Without a recheck the caller keeps the answer under the
     * account it was asked for, as the inbox does.
     */
    fun <T> call(
        account: HomeAccount,
        request: Request,
        timeout: Timeout = Timeout.STANDARD,
        recheck: Boolean = true,
        read: (Response) -> T,
    ): T {
        var sent = false
        return call(request, timeout, {
            if (!sent || recheck) requireCurrent(account)
            sent = true
        }, read)
    }

    /**
     * Sends [method] [path] with [body] for [account] on the IO dispatcher and answers the JSON object
     * the server sent. [account] must be the signed-in account when the request is sent and when it is
     * answered.
     *
     * @throws HomeAccountChanged when another account is signed in
     * @throws AnkiquestHttpException `401` when [token] is [Token.REQUIRED] and [account] has none
     */
    suspend fun call(
        account: HomeAccount,
        method: String,
        path: String,
        body: JSONObject? = null,
        token: Token = Token.OPTIONAL,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            requireCurrent(account)
            if (token == Token.REQUIRED && account.token.isEmpty()) {
                throw AnkiquestHttpException(HTTP_UNAUTHORIZED)
            }
            val request = request(account, path).method(method, body?.let(::body)).build()
            json(account, request)
        }

    /** [call] for [account], answering the JSON object the server sent, or an empty one for an empty body. */
    fun json(
        account: HomeAccount,
        request: Request,
        timeout: Timeout = Timeout.STANDARD,
    ): JSONObject = call(account, request, timeout) { jsonObject(it) }

    /** An unauthenticated [call], for previews and signing in. */
    fun anonymous(request: Request): JSONObject = call(request) { jsonObject(it) }

    fun jsonObject(response: Response): JSONObject = response.body.string().let { if (it.isBlank()) JSONObject() else JSONObject(it) }

    fun jsonArray(response: Response): JSONArray = JSONArray(response.body.string())

    /** The server explains refusals as `{"error": "..."}`. */
    fun explanation(body: String): String? =
        try {
            JSONObject(body).optString("error").trim().ifEmpty { null }
        } catch (_: JSONException) {
            null
        }

    /** Whether a refusal says `"<name>": true`, such as `reauth` or `second_factor`. */
    fun flag(
        body: String,
        name: String,
    ): Boolean =
        try {
            JSONObject(body).optBoolean(name)
        } catch (_: JSONException) {
            false
        }

    /** Whether a refusal names the version of the terms to accept first. */
    private fun wantsTerms(body: String): Boolean =
        try {
            JSONObject(body).optInt("terms") > 0
        } catch (_: JSONException) {
            false
        }

    private const val ERROR_BYTES = 16L * 1024

    private const val UNREADABLE = "Unreadable server answer"
}

/** Which servers credentials may be sent to. Kept apart from [AnkiquestApi] so checking an address builds no HTTP client. */
object AnkiquestHosts {
    /**
     * Whether a token or password may be sent to [url]: over https, or over plain http only to this
     * device, and in builds from GitHub also to the local network or the emulator's host.
     */
    fun secure(url: HttpUrl): Boolean = secure(url, BuildConfig.STORE_TRANSPORT)

    /** Store builds allow cleartext only to a literal loopback address, without relying on DNS. */
    internal fun secure(
        url: HttpUrl,
        storeBuild: Boolean,
    ): Boolean {
        if (url.isHttps) return true
        if (!storeBuild) return local(url.host)
        val host = url.host
        if (host == "::1") return true
        return ipv4(host)?.first == 127 && host.split('.').none { it.length > 1 && it.startsWith('0') }
    }

    /** Whether [route] goes directly to this device: neither through a proxy nor to another host. */
    internal fun staysOnDevice(route: Route?): Boolean =
        route != null && route.proxy.type() == Proxy.Type.DIRECT && route.socketAddress.address?.isLoopbackAddress == true

    /** Whether [server], a typed server address, is a valid address that [secure] refuses. */
    fun insecure(server: String): Boolean {
        val url = server.trim().trimEnd('/').toHttpUrlOrNull() ?: return false
        return !secure(url)
    }

    /** Loopback, private IPv4 and unique local IPv6 addresses, and `.local` names; 10.0.2.2, the emulator's host, is in 10/8. */
    fun local(host: String): Boolean {
        val name = host.removeSuffix(".")
        if (name == "localhost" || name.endsWith(".local")) return true
        ipv4(name)?.let { (first, second) ->
            return first == 127 || first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
        }
        if (':' !in name) return false
        if (name == "::1") return true
        val group = name.substringBefore(':').ifEmpty { "0" }.toIntOrNull(16) ?: return false
        return (group and 0xfe00) == 0xfc00
    }

    private fun ipv4(host: String): Pair<Int, Int>? {
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { part -> part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' } }) return null
        val numbers = parts.map { it.toInt() }
        if (numbers.any { it > 255 }) return null
        return numbers[0] to numbers[1]
    }
}
