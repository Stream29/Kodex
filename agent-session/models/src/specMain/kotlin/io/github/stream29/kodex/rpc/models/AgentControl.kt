package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionFollowup
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** HTTP 202: admission only. Queue disappearance without evidence does not establish a result. */
@Serializable
public data class TurnControlAccepted(public val commandId: String)

public typealias AgentTurnError = io.github.stream29.kodex.agentturn.contract.AgentTurnError

/**
 * The caller supplies one stable command ID per intent from admission through reconciliation.
 * The same agent and ID with the same operation and semantic payload returns the same admission
 * without re-enqueueing; reuse with a different payload conflicts. A worker can resolve an
 * unacknowledged configuration intent again after a crash. Invocation fencing is separate
 * from deduplication. A null target revert clock explicitly means no timeline precondition.
 */
public object TurnControlRequests {
    /**
     * Server-evaluated remote text file reference allowed only on [Submit.contentFile] (`A57`).
     * Evaluated strictly after target authorization via the backend VFS gateway and never
     * propagated into persisted domain models.
     */
    @Serializable
    public data class RemoteFile(
        public val path: String,
        public val environment: String? = null,
        public val callerCwd: String? = null,
    ) {
        init {
            require(path.isNotBlank() && '\u0000' !in path) {
                "Remote file path must not be blank or contain NUL."
            }
            require(environment == null || (environment.isNotBlank() && '\u0000' !in environment)) {
                "Remote file environment must be null or non-blank without NUL."
            }
            require(callerCwd == null || (callerCwd.isNotBlank() && '\u0000' !in callerCwd)) {
                "Remote file callerCwd must be null or non-blank without NUL."
            }
        }
    }

    /**
     * Optional caller-location hint carried on CLI turn-control requests.
     * `AgentCli` callers always ignore this hint in favor of the authenticated host, and on `A57`
     * it never alters target authorization, verified author identity, or remote file source.
     */
    @Serializable
    public data class CallerHint(
        public val agentId: AgentId? = null,
        public val invocationId: String? = null,
    ) {
        init {
            require(invocationId == null || invocationId.isNotBlank()) {
                "CallerHint.invocationId must be null or non-blank."
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    public data class Submit(
        public val commandId: String,
        public val content: List<ContentItem> = emptyList(),
        public val targetRevertClock: RevertClock? = null,
        public val expectedInvocationId: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val contentFile: RemoteFile? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val callerHint: CallerHint? = null,
    ) {
        init {
            require(content.isNotEmpty() xor (contentFile != null)) {
                "Submit requires either non-empty content or contentFile."
            }
        }
    }

    @Serializable
    public data class AtRevertClock(public val commandId: String, public val targetRevertClock: RevertClock?)

    /**
     * [resume] carries three-valued execution intent: omitted/`null` preserves current execution
     * intent at the execution head, `true` explicitly resumes when legally supported, and `false`
     * explicitly parks after settlement. Existing callers continue sending explicit Booleans until
     * U6/U7/U10 enable preserve-intent semantics.
     */
    @Serializable
    public data class Compact(
        public val commandId: String,
        public val targetRevertClock: RevertClock?,
        public val resume: Boolean? = null,
    )

    /**
     * Unresolved provider/model selection for `A61` ([SwitchLlm]) when `--llm-kind` is omitted.
     * Resolved server-side against the caller's visible catalog before same-head preflight.
     */
    @Serializable
    public data class UnresolvedProvider(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val effort: ReasoningEffort.Known? = null,
        public val tier: ServiceTier? = null,
    ) {
        init {
            require(providerId.isNotBlank()) { "Provider ID must not be blank." }
        }
    }

    /**
     * [resume] carries three-valued execution intent: omitted/`null` preserves current execution
     * intent at the execution head, `true` explicitly resumes when legally supported, and `false`
     * explicitly parks after settlement. Existing callers continue sending explicit Booleans until
     * U6/U7/U10 enable preserve-intent semantics.
     *
     * CLI callers opt into Current-head binding, raw workspace resolution, server-side protocol
     * selection, and same-head preflight via [useCurrentRevertClock] = `true`; UI callers leave
     * [useCurrentRevertClock] = `false` and pass an explicit [intent].
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    public data class SwitchLlm(
        public val commandId: String,
        public val targetRevertClock: RevertClock? = null,
        public val intent: ExecutionConfigurationIntent? = null,
        public val resume: Boolean? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val useCurrentRevertClock: Boolean = false,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val rawCwd: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val unresolvedProvider: UnresolvedProvider? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val callerHint: CallerHint? = null,
    ) {
        init {
            require(!(useCurrentRevertClock && targetRevertClock != null)) {
                "SwitchLlm cannot specify both targetRevertClock and useCurrentRevertClock = true."
            }
            require(rawCwd == null || (rawCwd.isNotBlank() && '\u0000' !in rawCwd)) {
                "SwitchLlm.rawCwd must be null or non-blank without NUL."
            }
            require(intent == null || unresolvedProvider == null) {
                "SwitchLlm cannot specify both intent and unresolvedProvider."
            }
            require(intent != null || rawCwd != null || unresolvedProvider != null) {
                "SwitchLlm requires intent, rawCwd, or unresolvedProvider."
            }
            if (rawCwd != null && intent != null) {
                require(intent is ExecutionConfigurationIntent.Target && intent.cwd == null) {
                    "SwitchLlm.rawCwd can only combine with ExecutionConfigurationIntent.Target(cwd = null, ...)."
                }
            }
            if (rawCwd != null || unresolvedProvider != null) {
                require(useCurrentRevertClock) {
                    "SwitchLlm with rawCwd or unresolvedProvider requires useCurrentRevertClock = true."
                }
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    public data class RevertTo(
        public val commandId: String,
        public val targetRevertClock: RevertClock? = null,
        /** First commit index excluded from the resulting history. */
        public val untilExclusive: Long,
        public val resume: Boolean,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val useCurrentRevertClock: Boolean = false,
    ) {
        init {
            require(useCurrentRevertClock xor (targetRevertClock != null)) {
                "RevertTo requires either targetRevertClock or explicit useCurrentRevertClock = true."
            }
        }
    }
}

/**
 * Target identity supplied to Stop:
 * - Active turn: `expectedLeaseId != null`, `revertClock == null`, `pendingSnapshotIndex == null`, `selectCurrentTarget == false`
 * - Parked AwaitPending: `expectedLeaseId == null`, `revertClock != null`, `pendingSnapshotIndex > 0L`, `selectCurrentTarget == false`
 * - Current CLI selection: `selectCurrentTarget == true`, all observed target fields `null`
 * - Legacy idle observation: all fields `null`, `selectCurrentTarget == false` (never auto-converted to parked Stop)
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class AgentControlStopRequest(
    public val expectedLeaseId: TurnLeaseId? = null,
    public val revertClock: RevertClock? = null,
    public val pendingSnapshotIndex: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val selectCurrentTarget: Boolean = false,
) {
    init {
        require((revertClock == null) == (pendingSnapshotIndex == null)) {
            "Parked Stop target requires both revertClock and pendingSnapshotIndex."
        }
        require(expectedLeaseId == null || revertClock == null) {
            "Stop request cannot specify both expectedLeaseId and parked target (revertClock, pendingSnapshotIndex)."
        }
        if (pendingSnapshotIndex != null) {
            require(pendingSnapshotIndex > 0L) {
                "pendingSnapshotIndex must be positive: $pendingSnapshotIndex."
            }
        }
        if (selectCurrentTarget) {
            require(expectedLeaseId == null && revertClock == null && pendingSnapshotIndex == null) {
                "Current Stop request cannot combine selectCurrentTarget with observed target fields."
            }
        }
    }
}

/** Current execution lease exposed to clients so Stop can be fenced to the observed turn. */
@Serializable
public data class AgentControlLease(
    public val leaseId: TurnLeaseId,
    public val cancelling: Boolean = false,
)

/** RPC/HTTP wire form of TurnStore.stop's result. */
@Serializable
public enum class AgentControlStopResult {
    Requested,
    AlreadyRequested,
    NoActiveLease,
    LeaseChanged,
    SettledParked,
    TargetChanged,
    NoActiveWork,
}

/** Read-only query for the exact outcome of a manual `compact` command. */
@Serializable
public data class CompactResultQuery(
    public val commandId: String,
    public val targetRevertClock: RevertClock? = null,
)

/** Outcome classification returned by the read-only manual `compact` result query (`A71`). */
@Serializable
public enum class CompactResultStatus {
    Unknown,
    Queued,
    Compacted,
    Unchanged,
    Superseded,
    Rejected,
}

/** Public wire projection of a manual `compact` command outcome bound to its original command ID. */
@Serializable
public data class CompactResult(
    public val commandId: String,
    public val targetRevertClock: RevertClock? = null,
    public val observedRevertClock: RevertClock,
    public val status: CompactResultStatus,
    public val executedRevertClock: RevertClock? = null,
    public val resumeIntent: ResumeIntent? = null,
    public val executionFollowup: ManualCompactionFollowup? = null,
    public val checkpointIndex: Long? = null,
    public val reason: String? = null,
    public val createdAt: Instant? = null,
)
