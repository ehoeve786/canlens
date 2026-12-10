package com.ehoeve.canlens.core

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Who may do what through the app's local API, by the token a request gives: the read token only looks (status,
 * messages, signals, values, changes, stats, list), the full token may also change things ([WRITES]), and only while the
 * user allows changes at all.
 */
object ApiAccess {
    enum class Level { NONE, READ, FULL }

    /** The requests that change something: a DBC (rename, layout, name), what the screen shows (plot), or which log is open. */
    val WRITES = setOf("/rename", "/layout", "/name", "/plot", "/open")

    /** The access [given] grants; tokens are compared in constant time. An empty token grants nothing. */
    fun level(given: String, full: String, read: String): Level = when {
        given.isEmpty() -> Level.NONE
        full.isNotEmpty() && same(given, full) -> Level.FULL
        read.isNotEmpty() && same(given, read) -> Level.READ
        else -> Level.NONE
    }

    /** Why a request for [path] at [level] is refused (403), or null when it may go ahead. */
    fun refusal(path: String, level: Level, writesAllowed: Boolean): String? = when {
        level == Level.NONE -> "wrong or missing t= token"
        path !in WRITES -> null
        !writesAllowed -> "$path changes things, and changes through the API are off: turn on Allow changes in CANLens › Settings"
        level != Level.FULL -> "$path changes things: it needs the full token (api-token-write.txt), not the read-only one"
        else -> null
    }

    /** A new random token: 16 bytes as 32 hex digits. */
    fun newToken(random: SecureRandom = SecureRandom()): String =
        hex(ByteArray(16).also { random.nextBytes(it) })

    /** Constant-time compare of two tokens (also used by [RemoteControl]). */
    internal fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
