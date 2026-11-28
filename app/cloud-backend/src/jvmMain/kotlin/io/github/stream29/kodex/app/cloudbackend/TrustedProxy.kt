package io.github.stream29.kodex.app.cloudbackend

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import java.net.InetAddress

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
        require(parseNormalizedOrigin(raw.trimEnd('/')) != null) {
            "Invalid publicBaseUrl '$raw': expected http://host[:port] or https://host[:port]."
        }
    }
    return allowlist
}

internal fun resolveEffectiveOrigin(
    call: ApplicationCall,
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
): EffectiveRequestOrigin {
    val peerIp = call.request.local.remoteAddress
    val trusted = trustedProxies.isTrusted(peerIp)

    val forwarded = if (trusted) parseForwardedHeader(call.request.headers[HttpHeaders.Forwarded]) else null
    val rawForwardedProto = if (trusted) {
        forwarded?.proto ?: firstHeaderToken(call.request.headers[HttpHeaders.XForwardedProto])
    } else {
        null
    }
    val rawForwardedHost = if (trusted) {
        forwarded?.host ?: firstHeaderToken(call.request.headers[HttpHeaders.XForwardedHost])
    } else {
        null
    }

    val scheme = when {
        config.tls != null -> "https"
        trusted && rawForwardedProto.equals("https", ignoreCase = true) -> "https"
        trusted && rawForwardedProto.equals("http", ignoreCase = true) -> "http"
        else -> "http"
    }

    val validatedForwardedHost = rawForwardedHost?.takeIf(::isValidAuthority)
    val directHost = call.request.headers[HttpHeaders.Host]?.trim()?.takeIf(::isValidAuthority)
        ?: formatHostPort(call.request.local.localHost, call.request.local.localPort, scheme)

    val host = if (trusted && validatedForwardedHost != null) validatedForwardedHost else directHost
    val origin = "$scheme://$host"
    val effectivePublicBaseUrl = config.publicBaseUrl?.trimEnd('/') ?: origin

    return EffectiveRequestOrigin(
        scheme = scheme,
        host = host,
        isSecure = scheme == "https",
        origin = origin,
        effectivePublicBaseUrl = effectivePublicBaseUrl,
        viaTrustedProxy = trusted,
    )
}

internal fun originsMatch(originHeader: String, expectedOrigin: String): Boolean {
    val left = parseNormalizedOrigin(originHeader.trim()) ?: return false
    val right = parseNormalizedOrigin(expectedOrigin.trim()) ?: return false
    return left == right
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

private fun isValidAuthority(authority: String): Boolean {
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

private data class ForwardedValues(
    val proto: String?,
    val host: String?,
)

private fun parseForwardedHeader(header: String?): ForwardedValues? {
    if (header.isNullOrBlank()) return null
    val firstElement = header.substringBefore(',')
    var proto: String? = null
    var host: String? = null
    for (part in firstElement.split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val key = part.substring(0, eq).trim().lowercase()
        val rawValue = part.substring(eq + 1).trim().removeSurrounding("\"")
        when (key) {
            "proto" -> if (proto == null && rawValue.isNotEmpty()) proto = rawValue
            "host" -> if (host == null && rawValue.isNotEmpty()) host = rawValue
        }
    }
    return if (proto != null || host != null) ForwardedValues(proto, host) else null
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
