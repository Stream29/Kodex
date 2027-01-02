package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Authoritative three-state personal ACP options revision contract shared across ACP backend
 * observation, A52 `AgentDetailFrame`, and frontend consumers (§4.4, R5-U14-UNBLOCK-31).
 *
 * Strictly distinguishes:
 * - [Available]: confirmed live personal ACP bridge identity ([bridgeId]) and strictly positive
 *   same-bridge monotonic revision ([configRev] > 0). Replacing a bridge always changes [bridgeId],
 *   so even an equal or smaller [configRev] on a new [bridgeId] represents a distinct revision.
 * - [Unbound]: positively confirmed absence of an active personal ACP options binding (e.g. non-ACP
 *   runner or verified detached binding). Only [Unbound] authorizes clearing/unbinding ACP options.
 * - [Unavailable]: ACP options observation is temporarily missing proof, disrupted, or unverified.
 *   Must NEVER be conflated with [Unbound], must NEVER clear UI options, and must NEVER claim
 *   freshness; recovery to [Available] triggers a refetch.
 */
@Serializable
public sealed interface AcpOptionsRevision {
    /** True iff this revision carries a confirmed live bridge identity and positive `configRev`. */
    public val isAvailable: Boolean
        get() = this is Available

    /** True iff absence of a personal ACP options binding is positively confirmed. */
    public val isUnbound: Boolean
        get() = this is Unbound

    /** True iff ACP options proof is currently unavailable (distinct from confirmed [Unbound]). */
    public val isUnavailable: Boolean
        get() = this is Unavailable

    /**
     * Confirmed personal ACP options revision for one live bridge instance ([bridgeId]) at strictly
     * positive same-bridge monotonic [configRev] (`> 0L`, serialized as a decimal string by
     * `BusinessJson`).
     */
    @Serializable
    @SerialName("available")
    public data class Available(
        public val bridgeId: String,
        public val configRev: Long,
    ) : AcpOptionsRevision {
        init {
            require(bridgeId.isNotBlank()) {
                "AcpOptionsRevision.Available.bridgeId must not be blank."
            }
            require(configRev > 0L) {
                "AcpOptionsRevision.Available.configRev must be positive, got $configRev."
            }
        }

        /** True iff [other] belongs to the exact same live ACP bridge instance. */
        public fun sameBridgeAs(other: Available): Boolean = bridgeId == other.bridgeId

        /** True iff this revision strictly advanced [configRev] on the same [bridgeId] as [previous]. */
        public fun isSameBridgeAdvanceFrom(previous: Available): Boolean =
            bridgeId == previous.bridgeId && configRev > previous.configRev

        /** True iff this revision illegally regressed [configRev] on the same [bridgeId] as [previous]. */
        public fun isSameBridgeRegressionFrom(previous: Available): Boolean =
            bridgeId == previous.bridgeId && configRev < previous.configRev
    }

    /** Confirmed absence of a personal ACP options binding (the sole state permitting unbind/clear). */
    @Serializable
    @SerialName("unbound")
    public data object Unbound : AcpOptionsRevision

    /** Personal ACP options revision proof is currently unavailable (never treated as [Unbound]). */
    @Serializable
    @SerialName("unavailable")
    public data object Unavailable : AcpOptionsRevision
}
