package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.ktor.http.HttpHeaders
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.MutableOriginConnectionPoint
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.origin
import java.net.InetAddress
import java.util.HexFormat

internal data class CidrRange(
    val networkBytes: ByteArray,
    val prefixLength: Int,
) {
    fun matches(addressBytes: ByteArray): Boolean {
        if (addressBytes.size != networkBytes.size) return false
        val fullBytes = prefixLength / 8
        val remainingBits = prefixLength % 8
        for (i in 0 until fullBytes) {
            if (addressBytes[i] != networkBytes[i]) return false
        }
        if (remainingBits > 0) {
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            if ((addressBytes[fullBytes].toInt() and mask) != (networkBytes[fullBytes].toInt() and mask)) {
                return false
            }
        }
        return true
    }
}

internal class TrustedProxyAllowlist(entries: List<String>) {
    private val ranges: List<CidrRange> = entries
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map(::parseCidrEntry)

    val isEmpty: Boolean get() = ranges.isEmpty()

    fun isTrusted(remoteAddress: String?): Boolean {
        if (ranges.isEmpty() || remoteAddress.isNullOrBlank()) return false
        val bytes = parseIpLiteralBytesOrNull(remoteAddress) ?: return false
        return ranges.any { it.matches(bytes) }
    }

    fun isTrustedPeer(point: RequestConnectionPoint): Boolean =
        isTrusted(point.remoteAddress) || isTrusted(point.remoteHost)
}

internal data class EffectiveRequestOrigin(
    val scheme: String,
    val host: String,
    val isSecure: Boolean,
    val origin: String,
    val effectivePublicBaseUrl: String,
    val viaTrustedProxy: Boolean,
)

internal fun isLoopbackHost(host: String): Boolean {
    val cleaned = host.trim().removeSurrounding("[", "]")
    if (cleaned.equals("localhost", ignoreCase = true)) return true
    val bytes = parseIpLiteralBytesOrNull(cleaned) ?: return false
    return when (bytes.size) {
        4 -> (bytes[0].toInt() and 0xFF) == 127
        16 -> (0..14).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        else -> false
    }
}

internal fun validateTransportConfig(config: CloudBackendServerConfig): TrustedProxyAllowlist {
    val allowlist = TrustedProxyAllowlist(config.trustedProxies)
    if (config.tls == null && allowlist.isEmpty && !config.insecureHttp) {
        if (!isLoopbackHost(config.host)) {
            throw IllegalArgumentException(
                "Refusing to bind plain HTTP on non-loopback host '${config.host}' without TLS " +
                    "(--tls-cert/--tls-key), --trusted-proxies, or explicit --insecure-http.",
            )
        }
        throw IllegalArgumentException(
            "Plain HTTP on '${config.host}' requires --tls-cert/--tls-key, --trusted-proxies, or explicit --insecure-http.",
        )
    }
    config.publicBaseUrl?.let { raw ->
        val trimmed = raw.trim()
        require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            "Invalid publicBaseUrl '$raw': expected http://host[:port][/prefix] or https://host[:port][/prefix]."
        }
        runCatching { parseNormalizedBackendEndpoint(trimmed) }.getOrElse { failure ->
            throw IllegalArgumentException(
                "Invalid publicBaseUrl '$raw': expected http://host[:port][/prefix] or https://host[:port][/prefix].",
                failure,
            )
        }
    }
    return allowlist
}

internal fun Application.installTrustedForwardedHeaders(trustedProxies: TrustedProxyAllowlist) {
    install(XForwardedHeaders) {
        extractEdgeProxy { connectionPoint, headers ->
            if (!trustedProxies.isTrustedPeer(connectionPoint)) return@extractEdgeProxy
            applyForwardedOrigin(
                connectionPoint = connectionPoint,
                rawProto = firstHeaderToken(headers.protoHeader),
                rawHost = firstHeaderToken(headers.hostHeader),
                rawPort = firstHeaderToken(headers.portHeader),
            )
        }
    }
}

private fun applyForwardedOrigin(
    connectionPoint: MutableOriginConnectionPoint,
    rawProto: String?,
    rawHost: String?,
    rawPort: String?,
) {
    val previousScheme = connectionPoint.scheme.lowercase()
    val normalizedScheme = when {
        rawProto.equals("https", ignoreCase = true) -> "https"
        rawProto.equals("http", ignoreCase = true) -> "http"
        else -> null
    }
    if (normalizedScheme != null) {
        val oldDefaultPort = if (previousScheme == "https") 443 else 80
        val newDefaultPort = if (normalizedScheme == "https") 443 else 80
        connectionPoint.scheme = normalizedScheme
        if (connectionPoint.serverPort == oldDefaultPort) {
            connectionPoint.serverPort = newDefaultPort
        }
    }
    val activeScheme = if (connectionPoint.scheme.equals("https", ignoreCase = true)) "https" else "http"
    val parsedHost = rawHost?.let { parseNormalizedOrigin("$activeScheme://$it") }
    if (parsedHost != null) {
        val explicitPort = if (':' in rawHost.substringAfter(']', rawHost)) {
            parsedHost.port
        } else {
            rawPort?.toIntOrNull()?.takeIf { it in 1..65535 } ?: parsedHost.port
        }
        connectionPoint.serverHost = parsedHost.host
        connectionPoint.serverPort = explicitPort
    } else if (rawPort != null) {
        rawPort.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
            connectionPoint.serverPort = port
        }
    }
}

internal fun resolveEffectiveOrigin(
    call: ApplicationCall,
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
): EffectiveRequestOrigin {
    val trusted = trustedProxies.isTrustedPeer(call.request.local)
    val configuredPublic = config.publicBaseUrl?.trim()?.takeIf(String::isNotEmpty)
        ?.let { parseNormalizedBackendEndpoint(it) }
    if (configuredPublic != null) {
        return EffectiveRequestOrigin(
            scheme = configuredPublic.scheme,
            host = configuredPublic.authority,
            isSecure = configuredPublic.isSecure,
            origin = configuredPublic.origin,
            effectivePublicBaseUrl = configuredPublic.httpBaseUrl,
            viaTrustedProxy = trusted,
        )
    }
    return resolveObservedOrigin(call, config, trustedProxies)
}

/** Incoming authority, before a configured public origin replaces it. */
internal fun resolveObservedOrigin(
    call: ApplicationCall,
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    http2Authority: String? = null,
): EffectiveRequestOrigin {
    val trusted = trustedProxies.isTrustedPeer(call.request.local)
    val originPoint = call.request.origin
    val scheme = when {
        config.tls != null -> "https"
        trusted && originPoint.scheme.equals("https", ignoreCase = true) -> "https"
        else -> "http"
    }
    val host = if (trusted && originPoint !== call.request.local) {
        formatHostPort(originPoint.serverHost, originPoint.serverPort, scheme)
    } else {
        (http2Authority ?: call.request.headers[HttpHeaders.Host])?.trim()?.takeIf(::isValidAuthority)
            ?: formatHostPort(call.request.local.localHost, call.request.local.localPort, scheme)
    }
    val origin = "$scheme://$host"

    return EffectiveRequestOrigin(
        scheme = scheme,
        host = host,
        isSecure = scheme == "https",
        origin = origin,
        effectivePublicBaseUrl = origin,
        viaTrustedProxy = trusted,
    )
}

internal fun originsMatch(originHeader: String, expectedOrigin: String): Boolean {
    val left = parseNormalizedOrigin(originHeader.trim()) ?: return false
    val right = parseNormalizedOrigin(expectedOrigin.trim()) ?: return false
    return left == right
}

/** Trust only a right-to-left chain appended by explicitly trusted proxies. */
internal fun clientIpRateLimitKey(call: ApplicationCall, proxies: TrustedProxyAllowlist): String {
    val peer = call.request.local
    val peerAddress = peer.remoteAddress
    val chain = if (proxies.isTrustedPeer(peer)) {
        call.request.headers.getAll("X-Forwarded-For").orEmpty().joinToString(",")
            .takeIf { it.length <= 4096 && it.isNotBlank() }
            ?.split(',')?.map(String::trim).orEmpty()
    } else {
        emptyList()
    }
    val client = chain.takeIf { addresses -> addresses.all { parseIpLiteralBytesOrNull(it) != null } }
        ?.lastOrNull { !proxies.isTrusted(it) } ?: peerAddress
    return parseIpLiteralBytesOrNull(client)?.let(HexFormat.of()::formatHex) ?: client
}

private data class NormalizedOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
)

private fun parseNormalizedOrigin(value: String): NormalizedOrigin? {
    val scheme = when {
        value.startsWith("https://", ignoreCase = true) -> "https"
        value.startsWith("http://", ignoreCase = true) -> "http"
        else -> return null
    }
    val authority = value.substring(scheme.length + 3)
    if (!isValidAuthority(authority)) return null
    val defaultPort = if (scheme == "https") 443 else 80
    return if (authority.startsWith("[")) {
        val closeIdx = authority.indexOf(']')
        if (closeIdx <= 1) return null
        val host = authority.substring(1, closeIdx).lowercase()
        val remainder = authority.substring(closeIdx + 1)
        val port = when {
            remainder.isEmpty() -> defaultPort
            remainder.startsWith(":") -> remainder.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            else -> return null
        }
        NormalizedOrigin(scheme, host, port)
    } else {
        val colonIdx = authority.indexOf(':')
        if (colonIdx < 0) {
            NormalizedOrigin(scheme, authority.lowercase(), defaultPort)
        } else {
            if (authority.indexOf(':', colonIdx + 1) >= 0) return null
            val host = authority.substring(0, colonIdx).lowercase()
            if (host.isEmpty()) return null
            val port = authority.substring(colonIdx + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            NormalizedOrigin(scheme, host, port)
        }
    }
}

internal fun isValidAuthority(authority: String): Boolean {
    if (authority.isEmpty()) return false
    if (authority.any { it <= ' ' || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
        return false
    }
    return true
}

private fun formatHostPort(host: String, port: Int, scheme: String): String {
    val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
    val isDefault = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
    return if (isDefault) formattedHost else "$formattedHost:$port"
}

private fun firstHeaderToken(header: String?): String? =
    header?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }

private fun parseCidrEntry(entry: String): CidrRange {
    val slashIdx = entry.indexOf('/')
    val ipPart = if (slashIdx >= 0) entry.substring(0, slashIdx).trim() else entry.trim()
    val bytes = parseIpLiteralBytesOrNull(ipPart)
        ?: throw IllegalArgumentException("Invalid trusted proxy IP or CIDR entry: '$entry'")
    val maxBits = bytes.size * 8
    val prefix = if (slashIdx >= 0) {
        val prefixText = entry.substring(slashIdx + 1).trim()
        val parsed = prefixText.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid CIDR prefix length in '$entry'")
        require(parsed in 0..maxBits) {
            "CIDR prefix length out of range (0..$maxBits) in '$entry'"
        }
        parsed
    } else {
        maxBits
    }
    return CidrRange(bytes, prefix)
}

internal fun parseIpLiteralBytesOrNull(raw: String): ByteArray? {
    val cleaned = raw.trim()
        .removeSurrounding("[", "]")
        .substringBefore('%')
    if (cleaned.isEmpty()) return null
    // Strictly accept IP literals only (avoid any DNS resolution).
    val isIpv4Candidate = cleaned.all { it in '0'..'9' || it == '.' } && cleaned.count { it == '.' } == 3
    val isIpv6Candidate = ':' in cleaned && cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    if (!isIpv4Candidate && !isIpv6Candidate) return null
    val rawBytes = try {
        InetAddress.getByName(cleaned).address
    } catch (_: Exception) {
        return null
    }
    // Normalize IPv4-mapped IPv6 (::ffff:a.b.c.d) to 4-byte IPv4.
    if (rawBytes.size == 16 &&
        (0..9).all { rawBytes[it] == 0.toByte() } &&
        rawBytes[10] == 0xFF.toByte() &&
        rawBytes[11] == 0xFF.toByte()
    ) {
        return rawBytes.copyOfRange(12, 16)
    }
    return rawBytes
}
