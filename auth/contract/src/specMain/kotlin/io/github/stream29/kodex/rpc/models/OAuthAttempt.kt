package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Issued by a single owner, never reused or treated as a credential. */
@JvmInline
@Serializable
public value class AttemptRef(public val value: String) {
    init {
        require(isBusinessOpaqueReference(value)) { "Invalid attempt reference" }
    }
}

/** Public interactive challenge shown to the user; never carries secret device_auth_id, PKCE verifier, or tokens. */
@Serializable
public sealed interface OAuthChallenge {
    @Serializable
    @SerialName("browser_redirect")
    public data class BrowserRedirect(public val url: String) : OAuthChallenge {
        init {
            require(url.isNotBlank()) { "An OAuth browser redirect URL must not be blank." }
        }

        override fun toString(): String = "BrowserRedirect(url=<redacted>)"
    }

    @Serializable
    @SerialName("device_code")
    public data class DeviceCode(
        public val verificationUrl: String,
        public val userCode: String,
    ) : OAuthChallenge {
        init {
            require(verificationUrl.isNotBlank()) { "A device code verification URL must not be blank." }
            require(userCode.isNotBlank()) { "A device user code must not be blank." }
        }

        override fun toString(): String = "DeviceCode(verificationUrl=$verificationUrl, userCode=<redacted>)"
    }
}

/** Returned only by start after the callback or device code challenge is bound and readable. */
@Serializable
public data class OAuthAttemptStarted(public val ref: AttemptRef, public val challenge: OAuthChallenge) {
    override fun toString(): String = "OAuthAttemptStarted(ref=<opaque>, challenge=$challenge)"
}

@Serializable
public enum class OAuthAttemptFailureReason {
    @SerialName("preparation_failed") PreparationFailed,
    @SerialName("provider_denied") ProviderDenied,
    @SerialName("exchange_failed") ExchangeFailed,
    @SerialName("persistence_failed") PersistenceFailed,
}

/** Read-only, non-consuming handoff; no URL, credentials or private callback data. */
@Serializable
public sealed interface OAuthAttemptState {
    @Serializable @SerialName("waiting_for_callback")
    public data object WaitingForCallback : OAuthAttemptState

    @Serializable @SerialName("processing")
    public data object Processing : OAuthAttemptState

    @Serializable
    public sealed interface Terminal : OAuthAttemptState

    /** Exact credential persistence confirmed; not a statement about MCP health or selected source. */
    @Serializable @SerialName("committed")
    public data object Committed : Terminal

    @Serializable @SerialName("cancelled")
    public data object Cancelled : Terminal

    @Serializable @SerialName("expired")
    public data object Expired : Terminal

    @Serializable @SerialName("failed")
    public data class Failed(public val reason: OAuthAttemptFailureReason) : Terminal

    /** No claim about whether persistence happened. */
    @Serializable @SerialName("outcome_unknown")
    public data object OutcomeUnknown : Terminal
}

public const val OAuthAttemptMaxActive: Int = 128
public val OAuthAttemptPrepareAndWait: Duration = 10.minutes
public val OAuthAttemptDeviceCodeWait: Duration = 15.minutes
public val OAuthAttemptProcessing: Duration = 120.seconds
public val OAuthAttemptExchangeAndPersist: Duration = 105.seconds
public val OAuthAttemptCleanupReserve: Duration = 15.seconds
public val OAuthAttemptTerminalRetention: Duration = 5.minutes
