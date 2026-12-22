package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit

public data class ResponsesExplicitFields(
    public val providerId: Boolean = true,
    public val model: Boolean = true,
    public val reasoningEffort: Boolean = true,
    public val serviceTier: Boolean = true,
)

public data class SwitchLlmRequest(
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val expectedRevertClock: RevertClock? = null,
    public val responsesOptions: AgentRunnerSettings.Responses? = null,
    public val explicit: ResponsesExplicitFields = ResponsesExplicitFields(),
    public val resume: Boolean,
    public val commandId: String? = null,
    public val autoCompactionTokenLimit: Long? = null,
    public val updateAutoCompactionTokenLimit: Boolean = false,
    public val acpOptions: AgentRunnerSettings.Acp? = null,
) {
    init {
        require(responsesOptions == null || providerConfig is AgentProviderConfig.Responses)
        require(acpOptions == null || providerConfig is AgentProviderConfig.Acp)
        require(!updateAutoCompactionTokenLimit || autoCompactionTokenLimit == null || autoCompactionTokenLimit > 0L) {
            "Auto-compaction token limit must be null or positive."
        }
    }
}

public sealed interface SwitchLlmResult {
    public data class Applied(
        public val commitIndex: Long,
        public val compacted: Boolean,
        public val continuationReused: Boolean,
    ) : SwitchLlmResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String? = null,
        public val providerUnavailable: ProviderUnavailableException? = null,
    ) : SwitchLlmResult
}

public enum class SwitchLlmRejection {
    StaleEpoch,
    FrontierChanged,
    InvalidState,
    TargetUnavailable,
    MigrationFailed,
    Unsupported,
    AcpEnvironmentMismatch,
    InvalidWorkspace,
}

public fun interface SwitchCommitPreparation {
    public suspend fun beforeCommit(
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: Continuation?,
        continuationReused: Boolean,
    ): SwitchCommitPreparationResult
}

public sealed interface SwitchCommitPreparationResult {
    public data class Ready(
        public val onCommitFailed: (suspend (commitOutcomeUnknown: Boolean) -> Unit)? = null,
    ) : SwitchCommitPreparationResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String,
    ) : SwitchCommitPreparationResult
}

public class FrozenSwitchWindow(
    public val storage: KodexAgentStorage,
    public val frontier: MainTrackFrontier,
    public val replayThrough: Long,
    public val through: HistoryPosition,
    public val rows: List<IndexedAgentCommit>,
    public val continuation: IndexedContinuation<Continuation>?,
    public val settled: List<AgentCommit.CompletedTool>,
    public val prefixSource: AgentContextPrefixSource?,
)

/** Provider-local compatibility and context fit checks. No request or model call is made. */
public interface SwitchCodec {
    public suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec = prepare(source, target, frozen.storage.agentId, frozen.frontier.revertClock)

    public suspend fun revalidate() {}

    public fun replacement(
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint = defaultReplacement(window, through, target, retainedItems)

    public suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        agentId: AgentId? = null,
        revertClock: RevertClock = RevertClock(0),
    ): SwitchCodec = this

    public fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean

    public fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean
}

public data class SwitchCommitPlan(
    public val commits: List<AgentCommit>,
    public val continuationReused: Boolean,
)

/** Strips opaque reasoning ciphertext from [window], expanding nested [CompactionPoint.Repaired] and [CompactionPoint.Pruned] records. */
public expect fun repairWindowForLocalFallback(
    window: List<AgentCommit>,
): List<AgentCommit>

/**
 * Builds a `Pruned + Handoff` checkpoint by repairing [window], removing completed tools, opaque
 * checkpoints, and prior [CompactionPoint.Handoff] pointers, and appending a fresh
 * [CompactionPoint.Handoff] pointing at [through]. Returns `null` when nothing was pruned or no
 * readable commits remain.
 */
public expect fun pruneWindowWithHandoff(
    window: List<AgentCommit>,
    through: HistoryPosition,
): CompactionPoint.Pruned?

/** Builds a pure [CompactionPoint.Handoff] checkpoint pointing at [through] with optional [retainedItems]. */
public expect fun pureHandoffCheckpoint(
    through: HistoryPosition,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
): CompactionPoint.Handoff

/** Frozen no-pending window. Returns one group ready for an atomic settings switch and explicit reuse verdict. */
public expect fun SwitchCodec.switchCommits(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    resume: Boolean,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    continuationValidAfterSettlement: Boolean = true,
): SwitchCommitPlan

public expect fun SwitchCodec.defaultReplacement(
    window: List<AgentCommit>,
    through: HistoryPosition,
    target: KodexAgentSettings,
    retainedItems: List<CompactionRetainedItem>,
): CompactionPoint
