@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminbackend

import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminErrorResponse
import io.github.stream29.kodex.admin.contract.AdminSessionStatus
import io.github.stream29.kodex.admin.contract.adminSessionCookieName
import io.github.stream29.kodex.admin.contract.isAllowedAdminMutationOrigin
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.TrustedProxyAllowlist
import io.github.stream29.kodex.auth.isValidAuthority
import io.github.stream29.kodex.auth.parseIpLiteralBytesOrNull
import io.github.stream29.kodex.auth.randomUrlSafeToken
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

internal const val AdminSessionRedisPrefix: String = "kodex:admin:sessions:"

internal fun verifyAdminTokenConstantTime(candidate: String, expected: String): Boolean {
    val candidateDigest = MessageDigest.getInstance("SHA-256").digest(candidate.toByteArray(Charsets.UTF_8))
    val expectedDigest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8))
    return MessageDigest.isEqual(candidateDigest, expectedDigest)
}

internal class RedisAdminSessionStore(
    private val redis: SharedRedisClient,
    private val namespace: String,
    private val ttlSeconds: Long,
    private val clock: Clock = Clock.System,
) {
    private val prefix = "$AdminSessionRedisPrefix$namespace:"
    private fun key(sessionId: String): String = "$prefix${sha256Hex(sessionId)}"

    suspend fun create(): Pair<String, AdminSessionStatus> {
        val rawSessionId = randomUrlSafeToken(32)
        val now = clock.now()
        val expiresAt = now + ttlSeconds.seconds
        redis.connectStrings().async()
            .setex(key(rawSessionId), ttlSeconds, "1")
            .awaitRedisCancellable()
        return rawSessionId to AdminSessionStatus(
            authenticated = true,
            expiresAt = expiresAt,
            remainingSeconds = ttlSeconds,
        )
    }

    suspend fun lookup(rawSessionId: String?): AdminSessionStatus {
        val id = rawSessionId?.trim()?.takeIf(String::isNotEmpty)
            ?: return AdminSessionStatus(authenticated = false)
        val ttlMillis = redis.connectStrings().async()
            .pttl(key(id))
            .awaitRedisCancellable()
        if (ttlMillis <= 0L) return AdminSessionStatus(authenticated = false)
        val remaining = ((ttlMillis + 999L) / 1_000L).coerceAtLeast(1L)
        return AdminSessionStatus(
            authenticated = true,
            expiresAt = clock.now() + remaining.seconds,
            remainingSeconds = remaining,
        )
    }

    suspend fun delete(rawSessionId: String?): Boolean {
        val id = rawSessionId?.trim()?.takeIf(String::isNotEmpty) ?: return false
        return redis.connectStrings().async().del(key(id)).awaitRedisCancellable() > 0L
    }
}

internal fun TrustedProxyAllowlist.isTrustedPeer(point: RequestConnectionPoint): Boolean =
    isTrusted(point.remoteAddress) || isTrusted(point.remoteHost)

internal fun adminClientIp(call: ApplicationCall, proxies: TrustedProxyAllowlist): String {
    val peer = call.request.local
    val peerAddress = peer.remoteAddress
    val chain = if (proxies.isTrustedPeer(peer)) {
        call.request.headers.getAll("X-Forwarded-For").orEmpty().joinToString(",")
            .takeIf { it.length <= 4096 && it.isNotBlank() }
            ?.split(',')?.map(String::trim).orEmpty()
    } else emptyList()
    val client = chain.takeIf { addresses -> addresses.all { parseIpLiteralBytesOrNull(it) != null } }
        ?.lastOrNull { !proxies.isTrusted(it) } ?: peerAddress
    return parseIpLiteralBytesOrNull(client)?.let(HexFormat.of()::formatHex) ?: client
}

internal fun resolveAdminOrigin(
    call: ApplicationCall,
    config: AdminBackendConfig,
    proxies: TrustedProxyAllowlist,
): EffectiveRequestOrigin {
    val trusted = proxies.isTrustedPeer(call.request.local)
    val configured = config.publicBaseUrl?.trim()?.takeIf(String::isNotEmpty)
        ?.let(::parseNormalizedBackendEndpoint)
    if (configured != null) {
        return EffectiveRequestOrigin(
            scheme = configured.scheme,
            host = configured.authority,
            isSecure = configured.isSecure,
            origin = configured.origin,
            effectivePublicBaseUrl = configured.httpBaseUrl,
            viaTrustedProxy = trusted,
        )
    }
    val point = call.request.origin
    val scheme = when {
        config.tls != null -> "https"
        trusted && point.scheme.equals("https", ignoreCase = true) -> "https"
        else -> "http"
    }
    val host = if (trusted && point !== call.request.local) {
        val rawHost = if (':' in point.serverHost && !point.serverHost.startsWith("[")) "[${point.serverHost}]" else point.serverHost
        val isDefault = (scheme == "https" && point.serverPort == 443) || (scheme == "http" && point.serverPort == 80)
        if (isDefault) rawHost else "$rawHost:${point.serverPort}"
    } else {
        call.request.headers[HttpHeaders.Host]?.trim()?.takeIf(::isValidAuthority)
            ?: "${call.request.local.localHost}:${call.request.local.localPort}"
    }
    val origin = "$scheme://$host"
    return EffectiveRequestOrigin(scheme, host, scheme == "https", origin, origin, trusted)
}

internal fun ApplicationCall.readAdminSessionCookie(secure: Boolean): String? =
    request.cookies[adminSessionCookieName(secure)]?.takeIf(String::isNotBlank)

internal fun ApplicationCall.writeAdminSessionCookie(value: String, maxAgeSeconds: Int, secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = adminSessionCookieName(secure),
            value = value,
            maxAge = maxAgeSeconds,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal fun ApplicationCall.clearAdminSessionCookie(secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = adminSessionCookieName(secure),
            value = "",
            maxAge = 0,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal suspend fun ApplicationCall.ensureAllowedOrigin(
    config: AdminBackendConfig,
    proxies: TrustedProxyAllowlist,
): Boolean {
    val origin = resolveAdminOrigin(this, config, proxies).origin
    val allowed = isAllowedAdminMutationOrigin(
        method = request.local.method.value,
        originHeader = request.headers[HttpHeaders.Origin],
        secFetchSite = request.headers["Sec-Fetch-Site"],
        expectedOrigin = origin,
    )
    if (!allowed) {
        respondNoStore(
            HttpStatusCode.Forbidden,
            AdminErrorResponse(AdminErrorCode.ForbiddenOrigin, "Cross-origin admin mutation rejected."),
        )
    }
    return allowed
}

internal suspend inline fun <reified T : Any> ApplicationCall.respondNoStore(
    status: HttpStatusCode,
    payload: T,
) {
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    respond(status, payload)
}
