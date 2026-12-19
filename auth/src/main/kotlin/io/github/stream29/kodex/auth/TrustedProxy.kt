package io.github.stream29.kodex.auth

import java.net.InetAddress

public data class CidrRange(
    public val networkBytes: ByteArray,
    public val prefixLength: Int,
) {
    public fun matches(addressBytes: ByteArray): Boolean {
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

public class TrustedProxyAllowlist(entries: List<String>) {
    private val ranges: List<CidrRange> = entries
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map(::parseCidrEntry)

    public val isEmpty: Boolean get() = ranges.isEmpty()

    public fun isTrusted(remoteAddress: String?): Boolean {
        if (ranges.isEmpty() || remoteAddress.isNullOrBlank()) return false
        val bytes = parseIpLiteralBytesOrNull(remoteAddress) ?: return false
        return ranges.any { it.matches(bytes) }
    }

}

public data class EffectiveRequestOrigin(
    public val scheme: String,
    public val host: String,
    public val isSecure: Boolean,
    public val origin: String,
    public val effectivePublicBaseUrl: String,
    public val viaTrustedProxy: Boolean,
)

public fun isLoopbackHost(host: String): Boolean {
    val cleaned = host.trim().removeSurrounding("[", "]")
    if (cleaned.equals("localhost", ignoreCase = true)) return true
    val bytes = parseIpLiteralBytesOrNull(cleaned) ?: return false
    return when (bytes.size) {
        4 -> (bytes[0].toInt() and 0xFF) == 127
        16 -> (0..14).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        else -> false
    }
}

public fun originsMatch(originHeader: String, expectedOrigin: String): Boolean {
    val left = parseNormalizedOrigin(originHeader.trim()) ?: return false
    val right = parseNormalizedOrigin(expectedOrigin.trim()) ?: return false
    return left == right
}

public data class NormalizedOrigin(
    public val scheme: String,
    public val host: String,
    public val port: Int,
)

public fun parseNormalizedOrigin(value: String): NormalizedOrigin? {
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

public fun isValidAuthority(authority: String): Boolean {
    if (authority.isEmpty()) return false
    if (authority.any { it <= ' ' || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
        return false
    }
    return true
}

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

public fun parseIpLiteralBytesOrNull(raw: String): ByteArray? {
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
