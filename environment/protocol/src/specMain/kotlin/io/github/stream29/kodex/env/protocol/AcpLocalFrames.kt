package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpSystemPromptDelivery
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Upper bound for one invocation's Agent CLI credential lifetime (12 hours). */
public const val MaxAcpCredentialTtlMillis: Long = 12L * 60L * 60L * 1000L

/** Credential-free process and session target for one local Daemon ACP acquisition. */
@Serializable
public data class AcpLocalTarget(
    public val call: AcpCallIdentity,
    public val command: String,
    public val args: List<String> = emptyList(),
    public val systemPromptAppend: String? = null,
) {
    init {
        require(command.isNotBlank()) { "ACP command must not be blank." }
    }

    override fun toString(): String =
        "AcpLocalTarget(call=$call, argsCount=${args.size})"
}

/**
 * Only [Open] may carry newly issued WS-owner credentials and a bounded TTL.
 * [Reuse] cannot refresh credentials or mutate process launch inputs.
 */
@Serializable
public sealed interface AcpLocalAcquireMode {
    @Serializable
    @SerialName("reuse")
    public data class Reuse(
        public val externalSessionId: String,
        public val attachmentGeneration: Long,
    ) : AcpLocalAcquireMode {
        init {
            require(externalSessionId.isNotBlank()) { "ACP externalSessionId must not be blank." }
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
        }

        override fun toString(): String =
            "AcpLocalAcquireMode.Reuse(attachmentGeneration=$attachmentGeneration)"
    }

    @Serializable
    @SerialName("open")
    public data class Open(
        public val externalSessionId: String? = null,
        public val newSessionHistory: String? = null,
        public val credentialTtlMillis: Long,
        public val environment: Map<String, String> = emptyMap(),
    ) : AcpLocalAcquireMode {
        init {
            require(externalSessionId == null || externalSessionId.isNotBlank()) {
                "ACP externalSessionId must not be blank when present."
            }
            require(credentialTtlMillis in 1L..MaxAcpCredentialTtlMillis) {
                "ACP credential TTL must be within 1..$MaxAcpCredentialTtlMillis ms."
            }
        }

        override fun toString(): String =
            "AcpLocalAcquireMode.Open(restore=${externalSessionId != null}, ttlMillis=$credentialTtlMillis, environmentKeys=${environment.keys})"
    }
}

@Serializable
public enum class AcpLocalLeaseOrigin {
    Created,
    Restored,
    Reused,
}

/** Wire-level result of one local Daemon ACP acquisition. Never grants wire-send authority by itself. */
@Serializable
public sealed interface AcpLocalAcquireOutcome {
    @Serializable
    @SerialName("busy")
    public data object Busy : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("stale")
    public data object Stale : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("needs_process")
    public data object NeedsProcess : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("external_missing")
    public data object ExternalMissing : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("empty_agy_catalog")
    public data object EmptyAgyCatalog : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("disconnected")
    public data object Disconnected : AcpLocalAcquireOutcome

    @Serializable
    @SerialName("failed")
    public data class Failed(
        public val stage: String,
        public val message: String,
        public val retryable: Boolean,
    ) : AcpLocalAcquireOutcome {
        override fun toString(): String =
            "AcpLocalAcquireOutcome.Failed(stage=$stage, retryable=$retryable)"
    }

    @Serializable
    @SerialName("acquired")
    public data class Acquired(
        public val binding: AcpCallBinding,
        public val configOptions: List<AcpConfigOption>,
        public val configRev: Long,
        public val nativeCompact: Boolean,
        public val origin: AcpLocalLeaseOrigin,
        public val systemPromptDelivery: AcpSystemPromptDelivery,
    ) : AcpLocalAcquireOutcome {
        init {
            require(configRev >= 0L) { "ACP configRev must be non-negative." }
        }

        override fun toString(): String =
            "AcpLocalAcquireOutcome.Acquired(binding=$binding, configRev=$configRev, nativeCompact=$nativeCompact, origin=$origin)"
    }
}
