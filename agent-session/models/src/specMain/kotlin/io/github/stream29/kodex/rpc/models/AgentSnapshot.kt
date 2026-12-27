package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WindowView
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

public typealias AgentHistoryQuery = io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
public typealias AgentHistoryResult = io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult

@Serializable
public sealed interface AgentSnapshotQuery {
    @Serializable @SerialName("open")
    public data class Open(public val window: InitialWindow) : AgentSnapshotQuery

    @Serializable @SerialName("core")
    public data class Core(public val atHead: TimelineHead) : AgentSnapshotQuery
}

@Serializable
public sealed interface AgentSnapshotResult {
    public val head: TimelineHead
    public val core: AgentCoreView

    @Serializable @SerialName("open")
    public data class Open(
        override val head: TimelineHead,
        override val core: AgentCoreView,
        public val window: WindowView,
        public val metadata: Metadata,
    ) : AgentSnapshotResult {
        init {
            require(core.updatedAt == metadata.selected.updatedAt) {
                "Core and selected Agent metadata must share the same update timestamp."
            }
        }
    }

    @Serializable @SerialName("core")
    public data class Core(
        override val head: TimelineHead,
        override val core: AgentCoreView,
    ) : AgentSnapshotResult
}

/** Durable facts at the result head. Live execution is reported separately by TurnState. */
@Serializable
public data class AgentCoreView(
    public val state: AgentStateSnapshot,
    public val settings: KodexAgentSettings,
    public val settingsCommitIndex: Long,
    public val previousSettingsCwd: AgentCwd?,
    public val pendingAsk: AskUserEntry?,
    public val llmRequestMeta: LlmRequestMeta?,
    public val latestResponseTpsSample: Tps?,
    public val lastStreamInvalidatingIndex: Long?,
    public val lastCompactionIndex: Long?,
    public val activeTurnStart: Instant?,
    public val updatedAt: Instant?,
    /** Current bridge projection for this runner, independent of the durable history index. */
    public val acpConfigOptions: List<AcpConfigOption> = emptyList(),
    /** Effective pending snapshot commit index when parked in stoppable AwaitPending (excluding pending AskUser). */
    public val pendingSnapshotIndex: Long? = null,
) {
    init {
        require(pendingAsk == null || pendingAsk.isPending) {
            "AgentCoreView.pendingAsk must be unanswered."
        }
    }
}

@Serializable
public data class Metadata(
    public val selected: SubagentSummary,
    public val parent: SubagentSummary?,
    public val selectedSessionLifecycle: SessionLifecycle?,
)

@Serializable
public data class Tps(
    public val outputTokens: Long,
    public val elapsedNanoseconds: Long,
    public val timingScope: LlmRequestMeta.ResponseTimingScope,
    /** Null for a single response or prompt turn; the raw fields always describe the latest sample. */
    public val estimateMode: TpsEstimateMode? = null,
    public val decodeTps: Long? = null,
    public val effectiveE2eTps: Long? = null,
    public val fixedOverheadNs: Long? = null,
    public val windowSampleCount: Int? = null,
) {
    init {
        require(outputTokens >= 0L) { "Response output token count must be nonnegative." }
        require(elapsedNanoseconds > 0L) { "Response elapsed time must be positive." }
    }
}
