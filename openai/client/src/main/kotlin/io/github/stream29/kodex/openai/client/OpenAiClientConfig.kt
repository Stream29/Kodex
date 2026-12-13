package io.github.stream29.kodex.openai.client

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
    /** Maximum wait for the first or next meaningful event in an ordinary Responses stream. */
    public val sseIdleTimeoutMillis: Long = DefaultSseIdleTimeoutMillis,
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
internal const val DefaultSseIdleTimeoutMillis: Long = 75_000
