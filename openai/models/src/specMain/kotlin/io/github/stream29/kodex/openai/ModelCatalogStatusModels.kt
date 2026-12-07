package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Indicates whether the active model catalog came from the bundled fallback or the current account's remote `/models`. */
@Serializable
public enum class ModelCatalogSource {
    @SerialName("built_in")
    BuiltIn,

    @SerialName("remote")
    Remote,
}

/** Stable classification for a failed `/models` refresh attempt, without raw upstream bodies or secrets. */
@Serializable
public enum class ModelCatalogFailureReason {
    @SerialName("auth_unavailable")
    AuthUnavailable,

    @SerialName("http_status")
    HttpStatus,

    @SerialName("connection_failed")
    ConnectionFailed,

    @SerialName("timeout")
    Timeout,

    @SerialName("decode_failed")
    DecodeFailed,
}

/** Diagnostic summary for the most recently completed `/models` attempt on the current account. */
@Serializable
public data class ModelCatalogAttemptDiagnostic(
    public val attemptedAt: Instant,
    public val succeeded: Boolean,
    public val failureReason: ModelCatalogFailureReason? = null,
    public val httpStatus: Int? = null,
)

/** Read-only diagnostic projection of the backend's active single-account model catalog. */
@Serializable
public data class ModelCatalogStatus(
    public val source: ModelCatalogSource,
    public val modelCount: Int,
    public val lastSucceededAt: Instant? = null,
    public val refreshing: Boolean = false,
    public val lastAttempt: ModelCatalogAttemptDiagnostic? = null,
    public val nextAutoRefreshAt: Instant? = null,
)

/** Outcome of an explicit model catalog refresh request. */
@Serializable
public enum class ModelCatalogRefreshOutcome {
    @SerialName("succeeded")
    Succeeded,

    @SerialName("failed")
    Failed,

    @SerialName("unavailable")
    Unavailable,

    @SerialName("cooldown")
    Cooldown,

    @SerialName("superseded")
    Superseded,
}

/** Synchronous response of `POST /api/models/refresh`, carrying the post-operation status snapshot. */
@Serializable
public data class ModelCatalogRefreshResult(
    public val outcome: ModelCatalogRefreshOutcome,
    public val status: ModelCatalogStatus,
    public val retryAfterAt: Instant? = null,
)
