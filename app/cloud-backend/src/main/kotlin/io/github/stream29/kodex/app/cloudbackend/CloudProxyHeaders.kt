package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.isLoopbackHost
import io.github.stream29.kodex.auth.isValidAuthority
import io.github.stream29.kodex.auth.parseIpLiteralBytesOrNull
import io.github.stream29.kodex.auth.parseNormalizedOrigin
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.ktor.http.HttpHeaders
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.MutableOriginConnectionPoint
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.origin
import java.util.HexFormat

internal fun TrustedProxyAllowlist.isTrustedPeer(point: RequestConnectionPoint): Boolean =
    isTrusted(point.remoteAddress) || isTrusted(point.remoteHost)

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

private fun formatHostPort(host: String, port: Int, scheme: String): String {
    val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
    val isDefault = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
    return if (isDefault) formattedHost else "$formattedHost:$port"
}

private fun firstHeaderToken(header: String?): String? =
    header?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }

// Adapters for the environment transport, which shares the cloud package.
internal typealias TrustedProxyAllowlist = io.github.stream29.kodex.auth.TrustedProxyAllowlist
internal fun sha256Hex(input: String): String = io.github.stream29.kodex.auth.sha256Hex(input)
internal fun randomUrlSafeToken(byteCount: Int): String = io.github.stream29.kodex.auth.randomUrlSafeToken(byteCount)
