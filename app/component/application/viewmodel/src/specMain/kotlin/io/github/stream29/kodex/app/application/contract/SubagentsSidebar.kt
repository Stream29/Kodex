package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public sealed interface SubagentsCatalogEvent {
    public data object Refresh : SubagentsCatalogEvent
    /** The subscription ended without an exception. */
    public data object Disconnected : SubagentsCatalogEvent
    /** The subscription was interrupted; recovery may emit [Refresh] on the same flow. */
    public data class Interrupted(public val cause: Throwable) : SubagentsCatalogEvent
}

public interface SubagentsCatalogPort {
    /** Independent SessionCatalog invalidations, not a sixth per-Agent kernel stream. */
    public fun changes(): Flow<SubagentsCatalogEvent>
    public suspend fun read(agentId: AgentId): SubagentsSnapshot
}

public enum class SubagentGroupKind(public val label: String) {
    AwaitingReply("Awaiting reply"),
    Running("Running"),
    AwaitingEvent("Awaiting event"),
    Idle("Idle"),
    Completed("Completed"),
}

public data class SubagentSidebarRow(
    public val agentId: AgentId,
    public val title: String,
    public val cwd: String?,
    public val updatedAt: Instant?,
    public val running: Boolean,
    public val completedBadge: Boolean,
    public val completionStatus: AgentCompletionOutcome? = null,
) {
    public val completionLabel: String? get() = when (completionStatus) {
        AgentCompletionOutcome.Failure -> "Failed"
        AgentCompletionOutcome.Success -> "Completed"
        null -> "Completed".takeIf { completedBadge }
    }
}

public data class SubagentSidebarGroup(
    public val kind: SubagentGroupKind,
    public val rows: List<SubagentSidebarRow>,
)

public sealed interface SubagentsSidebarState {
    public data object Closed : SubagentsSidebarState
    public data object Draft : SubagentsSidebarState
    public data object Loading : SubagentsSidebarState
    /** The exact read or subscription failure, or a disconnect without an exception. */
    public data class Failed(
        public val message: String,
        public val cause: Throwable? = null,
    ) : SubagentsSidebarState
    public data class Ready(
        public val agentId: AgentId,
        public val parent: SubagentSidebarRow?,
        public val groups: List<SubagentSidebarGroup>,
    ) : SubagentsSidebarState
}

public interface SubagentsSidebarViewModel {
    public val state: StateFlow<SubagentsSidebarState>
    public fun setVisible(visible: Boolean)
    public fun retry()

    /** Activates a row from the displayed snapshot. True only if the target tab was selected. */
    public suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean

    public suspend fun setCompletion(
        from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?,
    ): Unit = error("Changing subagent completion is unavailable.")
}
