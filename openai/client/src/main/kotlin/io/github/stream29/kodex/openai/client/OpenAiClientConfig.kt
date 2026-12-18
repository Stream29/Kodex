package io.github.stream29.kodex.openai.client

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

public data class OpenAiClientConfig(
    public val baseUrl: String = "https://chatgpt.com/backend-api/codex",
    public val accountBaseUrl: String = "https://chatgpt.com/backend-api",
    public val clientVersion: String = KodexCompatibleApiClientVersion,
    public val originator: String = DefaultCodexOriginator,
    public val userAgent: String = codexUserAgent(originator, clientVersion),
    public val requestTimeoutMillis: Long = 90_000,
    public val retry: OpenAiClientRetryConfig = OpenAiClientRetryConfig(),
    public val sseSocketTimeoutMillis: Long = 600_000,
    public val remoteCompactionMaxRetries: Int = 20,
    /** Per-attempt total and socket idle timeout for image generation and editing. */
    public val imageRequestTimeoutMillis: Long = 600_000,
    /**
     * Maximum silence before the first progress event or between progress events.
     * A Responses stream that keeps making progress has no total time limit.
     */
    public val sseIdleTimeoutMillis: Long = DefaultSseIdleTimeoutMillis,
    /**
     * Explicit JVM-only per-endpoint outbound HTTP request compression overrides
     * for `/responses` calls. Keys are normalized exact endpoints; empty by default.
     */
    public val requestCompressionOverrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression> = emptyMap(),
    /** Master switch for Turn-scoped Responses WebSocket v2 transport. Defaults to enabled. */
    public val responsesWebSocketEnabled: Boolean = true,
    /**
     * Explicit per-endpoint boolean overrides for Turn-scoped Responses WebSocket v2
     * transport. Keys are normalized exact endpoints; empty by default.
     *
     * Non-loopback overrides may only disable (`false`) a target; only loopback test
     * fixtures may explicitly enable (`true`) a non-default endpoint.
     */
    public val responsesWebSocketEndpointOverrides: Map<OpenAiCompressionEndpoint, Boolean> = emptyMap(),
) {
    init {
        require(requestTimeoutMillis > 0) {
            "requestTimeoutMillis must be positive."
        }
        require(sseSocketTimeoutMillis > 0) {
            "sseSocketTimeoutMillis must be positive."
        }
        require(remoteCompactionMaxRetries >= 0) {
            "remoteCompactionMaxRetries must be non-negative."
        }
        require(imageRequestTimeoutMillis > 0) {
            "imageRequestTimeoutMillis must be positive."
        }
        require(sseIdleTimeoutMillis > 0) {
            "sseIdleTimeoutMillis must be positive."
        }
        require(requestCompressionOverrides.keys.all { it.scheme == "https" || it.isLoopbackHttp }) {
            "requestCompressionOverrides only allows HTTPS endpoints outside loopback fixtures."
        }
        require(responsesWebSocketEndpointOverrides.keys.all { it.scheme == "https" || it.isLoopbackHttp }) {
            "responsesWebSocketEndpointOverrides only allows HTTPS endpoints outside loopback fixtures."
        }
        require(
            responsesWebSocketEndpointOverrides.all { (endpoint, enabled) ->
                !enabled || endpoint.isLoopback || endpoint == DefaultCodexResponsesEndpoint
            },
        ) {
            "responsesWebSocketEndpointOverrides may only disable non-loopback endpoints or enable loopback test fixtures."
        }
    }
}

/** Outbound HTTP request body encoding for OpenAI Responses requests. */
public enum class OpenAiRequestCompression(
    public val headerValue: String?,
    public val wireName: String,
) {
    Identity(headerValue = null, wireName = "identity"),
    Gzip(headerValue = "gzip", wireName = "gzip"),
    Zstd(headerValue = "zstd", wireName = "zstd"),
}

/**
 * Exact normalized `(scheme, host, effectivePort, basePath)` key for outbound
 * Responses HTTP request compression policy matching.
 *
 * Normalizes only ASCII host case, default port (`443` for `https`, `80` for `http`),
 * and a single trailing slash on `basePath`. Rejects userinfo, query, fragment,
 * wildcards, and non-canonical path segments.
 */
public class OpenAiCompressionEndpoint private constructor(
    public val scheme: String,
    public val host: String,
    public val effectivePort: Int,
    public val basePath: String,
) {
    internal val isLoopback: Boolean
        get() = host == "127.0.0.1" || host == "localhost" || host == "[::1]"

    internal val isLoopbackHttp: Boolean
        get() = scheme == "http" && isLoopback

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenAiCompressionEndpoint) return false
        return scheme == other.scheme &&
            host == other.host &&
            effectivePort == other.effectivePort &&
            basePath == other.basePath
    }

    override fun hashCode(): Int {
        var result = scheme.hashCode()
        result = 31 * result + host.hashCode()
        result = 31 * result + effectivePort
        result = 31 * result + basePath.hashCode()
        return result
    }

    override fun toString(): String =
        "OpenAiCompressionEndpoint(scheme=$scheme, host=$host, effectivePort=$effectivePort, basePath=$basePath)"

    public companion object {
        /** Parses an HTTPS endpoint URL for client configuration overrides. */
        public fun parse(url: String): OpenAiCompressionEndpoint =
            parseEndpoint(url = url, allowHttp = false, allowNonLoopbackHttp = false)

        /** Parses an HTTPS or loopback HTTP endpoint URL for loopback test fixtures. */
        public fun parseLoopbackHttp(url: String): OpenAiCompressionEndpoint =
            parseEndpoint(url = url, allowHttp = true, allowNonLoopbackHttp = false)

        /** Parses an HTTPS or loopback HTTP endpoint URL for test fixtures. */
        internal fun parseLoopbackHttpForTest(url: String): OpenAiCompressionEndpoint =
            parseLoopbackHttp(url)

        /** Parses a runtime base URL for exact compression routing without failing non-matching targets. */
        internal fun tryParseForRouting(url: String): OpenAiCompressionEndpoint? =
            runCatching {
                parseEndpoint(url = url, allowHttp = true, allowNonLoopbackHttp = true)
            }.getOrNull()

        private fun parseEndpoint(
            url: String,
            allowHttp: Boolean,
            allowNonLoopbackHttp: Boolean,
        ): OpenAiCompressionEndpoint {
            require(url.isNotEmpty() && url == url.trim()) {
                "Endpoint URL must not be empty or have surrounding whitespace."
            }
            require(url.none { it <= ' ' || it == '\u007F' }) {
                "Endpoint URL must not contain whitespace or control characters."
            }
            require('*' !in url && '?' !in url && '#' !in url && '\\' !in url) {
                "Endpoint URL must not contain wildcards, query, fragment, or backslashes."
            }
            val uri = try {
                URI(url)
            } catch (failure: URISyntaxException) {
                throw IllegalArgumentException("Endpoint URL is not a valid URI.", failure)
            }
            require(!uri.isOpaque) { "Endpoint URL must be hierarchical." }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("Endpoint URL must specify a scheme.")
            require(scheme == "https" || (allowHttp && scheme == "http")) {
                "Endpoint URL must use HTTPS."
            }
            val rawAuthority = uri.rawAuthority
                ?: throw IllegalArgumentException("Endpoint URL must specify a host.")
            require(uri.rawUserInfo == null && '@' !in rawAuthority) {
                "Endpoint URL must not contain userinfo."
            }
            require('%' !in rawAuthority) {
                "Endpoint URL host must not contain percent-encoding."
            }
            val portSeparatorIndex = if (rawAuthority.startsWith('[')) {
                val closingBracket = rawAuthority.indexOf(']')
                require(closingBracket > 1) { "Endpoint URL has an invalid IPv6 host." }
                if (closingBracket + 1 < rawAuthority.length) {
                    require(rawAuthority[closingBracket + 1] == ':') {
                        "Endpoint URL has an invalid authority after IPv6 host."
                    }
                    closingBracket + 1
                } else {
                    -1
                }
            } else {
                rawAuthority.indexOf(':')
            }
            if (portSeparatorIndex >= 0) {
                val rawPort = rawAuthority.substring(portSeparatorIndex + 1)
                require(rawPort.isNotEmpty() && rawPort.all { it in '0'..'9' }) {
                    "Endpoint URL has an invalid port."
                }
            }
            val rawHost = uri.host
                ?: throw IllegalArgumentException("Endpoint URL must specify a valid host.")
            require(rawHost.isNotEmpty() && !rawHost.startsWith('.') && !rawHost.endsWith('.') && ".." !in rawHost) {
                "Endpoint URL must specify a canonical host."
            }
            val host = rawHost.lowercase(Locale.ROOT)
            val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "[::1]"
            if (scheme == "http" && !allowNonLoopbackHttp) {
                require(isLoopback) {
                    "HTTP endpoint overrides are only allowed for loopback hosts."
                }
            }
            val effectivePort = when {
                uri.port == -1 -> if (scheme == "https") 443 else 80
                uri.port in 1..65535 -> uri.port
                else -> throw IllegalArgumentException("Endpoint URL port must be in 1..65535.")
            }
            val basePath = normalizeCanonicalBasePath(uri.rawPath.orEmpty())
            return OpenAiCompressionEndpoint(
                scheme = scheme,
                host = host,
                effectivePort = effectivePort,
                basePath = basePath,
            )
        }

        private fun normalizeCanonicalBasePath(rawPath: String): String {
            if (rawPath.isEmpty() || rawPath == "/") return ""
            require(rawPath.startsWith('/')) {
                "Endpoint URL path must be absolute."
            }
            require('%' !in rawPath && "//" !in rawPath) {
                "Endpoint URL path must be canonical."
            }
            val trimmed = if (rawPath.endsWith('/')) rawPath.dropLast(1) else rawPath
            if (trimmed.isEmpty()) return ""
            val segments = trimmed.substring(1).split('/')
            for (segment in segments) {
                require(segment.isNotEmpty() && segment != "." && segment != "..") {
                    "Endpoint URL path must not contain empty or dot segments."
                }
            }
            return trimmed
        }
    }
}

/** Codex API compatibility version maintained by Kodex rather than external cache files. */
public const val KodexCompatibleApiClientVersion: String = "0.177.4"

/**
 * Retry policy for transient OpenAI HTTP failures.
 *
 * Non-transient client errors such as 403 and 404 are deliberately not retryable.
 */
public data class OpenAiClientRetryConfig(
    public val maxRetries: Int = 4,
    public val baseDelayMillis: Long = 200,
    public val maxDelayMillis: Long = 10_000,
    public val randomizationMillis: Long = 100,
    public val retryRateLimited: Boolean = true,
    public val retryServerErrors: Boolean = true,
    public val retryTransport: Boolean = true,
) {
    init {
        require(maxRetries >= 0) { "maxRetries must be non-negative." }
        require(baseDelayMillis > 0) { "baseDelayMillis must be positive." }
        require(maxDelayMillis > 0) { "maxDelayMillis must be positive." }
        require(randomizationMillis >= 0) { "randomizationMillis must be non-negative." }
    }
}

internal const val DefaultCodexOriginator: String = "codex_cli_rs"
internal const val DefaultSseIdleTimeoutMillis: Long = 240_000L
