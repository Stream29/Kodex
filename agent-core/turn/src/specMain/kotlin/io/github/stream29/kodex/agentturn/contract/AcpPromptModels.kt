package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Identity frozen just before sending one ordinary ACP prompt. */
@Serializable
public data class AcpPromptScope(
    @SerialName("lease_id") public val leaseId: TurnLeaseId,
    @SerialName("turn_clock") public val turnClock: TurnClock,
    @SerialName("prompt_seq") public val promptSeq: Long,
    @SerialName("invocation_id") public val invocationId: String,
    @SerialName("attachment_generation") public val attachmentGeneration: Long,
    public val epoch: RevertClock,
) {
    init {
        require(turnClock.value > 0L) { "AcpPromptScope turnClock must be positive." }
        require(promptSeq > 0L) { "AcpPromptScope promptSeq must be positive." }
        require(invocationId.isNotBlank()) { "AcpPromptScope invocationId must not be blank." }
        require(attachmentGeneration > 0L) { "AcpPromptScope attachmentGeneration must be positive." }
        require(epoch.value > 0L) { "AcpPromptScope epoch must be positive." }
    }
}

@Serializable
public data class AcpWaitTicket(
    @SerialName("attach_version") public val attachVersion: Long,
    @SerialName("attach_seq") public val attachSeq: Long,
    @SerialName("attach_handle") public val attachHandle: String,
) {
    init {
        require(attachVersion >= 0L) { "attachVersion must be non-negative." }
        require(attachSeq > 0L) { "attachSeq must be positive." }
        require(attachHandle.isNotBlank()) { "attachHandle must not be blank." }
    }
}

@Serializable
public data class AcpClosableWait(
    public val scope: AcpPromptScope,
    @SerialName("await_id") public val awaitId: AwaitId,
)

@Serializable
public enum class AcpScopeStatus {
    @SerialName("open") Open,
    @SerialName("winner") Winner,
    @SerialName("sealed_winner") SealedWinner,
    @SerialName("sealed_empty") SealedEmpty,
}

@Serializable
public enum class AcpWaitArmResult {
    Armed,
    AlreadyLiveSameTicket,
    RejectedStaleTicket,
    RejectedRevoked,
    RejectedWinner,
    RejectedScopeInactive,
}

@Serializable
public enum class AcpWaitHeartbeatResult {
    Renewed,
    AlreadyWinner,
    RejectedNotLive,
    RejectedScopeInactive,
}

@Serializable
public enum class AcpWaitPauseResult {
    Paused,
    AlreadyWinner,
    Superseded,
    AlreadySealedOrRevoked,
    ScopeInactive,
}

@Serializable
public enum class AcpWaitRevokeResult {
    Revoked,
    ProtectedWinner,
    NotMatched,
}

@Serializable
public enum class AcpNotLiveReason {
    Unarmed,
    PausedOrActiveExpired,
    RevokedOrScopeClosed,
}

@Serializable
public sealed interface AcpControlAdmission {
    @Serializable public data object Accepted : AcpControlAdmission
    @Serializable public data object AlreadyAccepted : AcpControlAdmission
    @Serializable public data object PayloadConflict : AcpControlAdmission
    @Serializable public data object WindowExpired : AcpControlAdmission
    @Serializable public data class NotLiveAwait(public val reason: AcpNotLiveReason) : AcpControlAdmission
}

/** One atomic observation; live waits exclude tickets past their active deadline on the store clock. */
public data class AcpPreemptionInspection(
    public val controls: RawControlsSnapshot,
    public val scopeStatus: AcpScopeStatus?,
    public val winnerAwaitId: AwaitId? = null,
    public val liveAwaitIds: Set<AwaitId> = emptySet(),
    public val winnerCommandId: String? = null,
)

@Serializable
public sealed interface AcpWinnerClaimResult {
    @Serializable public data class Won(public val awaitId: AwaitId) : AcpWinnerClaimResult
    @Serializable public data class AlreadyWinner(public val awaitId: AwaitId) : AcpWinnerClaimResult
    @Serializable public data class Rejected(public val reason: String) : AcpWinnerClaimResult
}

@Serializable
public sealed interface AcpScopeArbitrationResult {
    public val closableLosers: List<AcpClosableWait>

    @Serializable
    public data class SealedWinner(
        public val winnerAwaitId: AwaitId,
        public override val closableLosers: List<AcpClosableWait>,
    ) : AcpScopeArbitrationResult

    @Serializable
    public data class SealedEmpty(
        public override val closableLosers: List<AcpClosableWait>,
    ) : AcpScopeArbitrationResult

    @Serializable
    public data object StillActive : AcpScopeArbitrationResult {
        public override val closableLosers: List<AcpClosableWait> get() = emptyList()
    }

    @Serializable
    public data class CannotSealWinner(
        public val reason: String,
        public override val closableLosers: List<AcpClosableWait>,
    ) : AcpScopeArbitrationResult
}

public sealed interface AcpScopeArbitrationMode {
    public data class SealWinner(
        public val scope: AcpPromptScope,
        public val winnerAwaitId: AwaitId,
        public val winnerCommandId: String,
        public val candidatePgAwaitIds: Set<AwaitId> = emptySet(),
    ) : AcpScopeArbitrationMode

    public data class SealEmpty(
        public val scope: AcpPromptScope,
        public val candidatePgAwaitIds: Set<AwaitId> = emptySet(),
    ) : AcpScopeArbitrationMode

    /** Seal empty only if the original scope is stale. Preserve any sealed winner. */
    public data class RecoverStaleScope(
        public val scope: AcpPromptScope,
        public val candidatePgAwaitIds: Set<AwaitId> = emptySet(),
    ) : AcpScopeArbitrationMode

    /** Block new winners before explicit termination without deleting unacknowledged winners. */
    public data class ForbidNewSeal(
        public val scope: AcpPromptScope? = null,
        public val candidatePgAwaitIds: Set<AwaitId> = emptySet(),
    ) : AcpScopeArbitrationMode
}
