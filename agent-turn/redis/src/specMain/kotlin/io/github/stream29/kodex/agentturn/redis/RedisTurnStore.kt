@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlin.time.Clock

/**
 * Configuration for [RedisTurnStore].
 *
 * Credentials supplied via [username]/[password] or embedded in [uri] are redacted from [toString].
 */
public data class RedisTurnStoreConfig(
    public val uri: String,
    public val keyPrefix: String = "kodex:turn",
    public val username: String? = null,
    public val password: String? = null,
    public val leaseTtlMs: Long = 5_000L,
    public val claimTtlMs: Long = 10_000L,
    public val streamTtlMs: Long = 1_800_000L,
    public val replyTtlMs: Long = 120_000L,
    public val streamReadBlockMs: Long = 250L,
) {
    init {
        require(uri.isNotBlank()) { "Redis URI must not be blank." }
        require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
        require(streamTtlMs > 0L) { "streamTtlMs must be positive, got $streamTtlMs." }
        require(replyTtlMs > 0L) { "replyTtlMs must be positive, got $replyTtlMs." }
        require(streamReadBlockMs > 0L) { "streamReadBlockMs must be positive, got $streamReadBlockMs." }
    }

    override fun toString(): String =
        "RedisTurnStoreConfig(uri=${redactRedisUri(uri)}, keyPrefix=$keyPrefix, " +
            "username=${if (username != null) "***" else "null"}, " +
            "password=${if (password != null) "***" else "null"}, " +
            "leaseTtlMs=$leaseTtlMs, claimTtlMs=$claimTtlMs, streamTtlMs=$streamTtlMs, " +
            "replyTtlMs=$replyTtlMs, streamReadBlockMs=$streamReadBlockMs)"
}

/**
 * Creates a Lettuce-backed pure-Redis [TurnStore] executing all atomic guarantees via Lua scripts.
 */
public expect fun RedisTurnStore(
    config: RedisTurnStoreConfig,
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): TurnStore

private fun redactRedisUri(uri: String): String {
    val schemeEnd = uri.indexOf("://")
    var sanitized = if (schemeEnd >= 0) {
        val authorityStart = schemeEnd + 3
        val authorityEnd = uri.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
            .let { if (it < 0) uri.length else it }
        val authority = uri.substring(authorityStart, authorityEnd)
        val atIndex = authority.lastIndexOf('@')
        if (atIndex >= 0) {
            uri.substring(0, authorityStart) + "***@" + authority.substring(atIndex + 1) + uri.substring(authorityEnd)
        } else {
            uri
        }
    } else {
        uri
    }
    val queryStart = sanitized.indexOf('?')
    if (queryStart >= 0) {
        val fragmentStart = sanitized.indexOf('#', startIndex = queryStart)
            .let { if (it < 0) sanitized.length else it }
        val query = sanitized.substring(queryStart + 1, fragmentStart)
        val redactedQuery = query.split('&').joinToString("&") { param ->
            val eq = param.indexOf('=')
            if (eq > 0 && param.substring(0, eq).equals("password", ignoreCase = true)) {
                param.substring(0, eq + 1) + "***"
            } else {
                param
            }
        }
        sanitized = sanitized.substring(0, queryStart + 1) + redactedQuery + sanitized.substring(fragmentStart)
    }
    return sanitized
}
