// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import java.security.MessageDigest

/**
 * The SHA-256 of [bytes] as lower-case hex, without `String.format`: some locales format digits in other scripts.
 */
fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/**
 * Hashes [parts] joined by NUL, so an identity can be compared or stored without exposing a credential.
 *
 * Scopes derived from this are persisted as preference keys; changing the input or encoding orphans them.
 */
fun sha256(vararg parts: String): String = sha256(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8))

/**
 * The preference key holding [base] for the account with [scope], usually [HomeAccount.scope].
 * Caches and cursors must never carry over to another server, member or credential.
 */
fun scopedKey(
    base: String,
    scope: String?,
): String = "$base:${scope.orEmpty()}"
