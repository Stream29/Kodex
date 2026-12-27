package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidationSource
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRowActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

private val EmptySchedulesCatalogManualFolds: StateFlow<SchedulesCatalogManualFolds?> = MutableStateFlow(null)

/**
 * Host-local persisted manual session fold overrides for the Schedules sidebar.
 * Sessions default to expanded; [collapsedSessions] records the root sessions explicitly collapsed
 * by the user.
 */
public data class SchedulesCatalogManualFolds(
    public val collapsedSessions: Set<AgentId> = emptySet(),
) {
    public val isEmpty: Boolean
        get() = collapsedSessions.isEmpty()
}

public data class ScheduleItem(
    public val scheduleId: Long,
    public val description: String,
    public val message: String,
    public val cron: String?,
    public val nextTriggerAt: Instant?,
    public val enabled: Boolean = true,
) {
    public val periodLabel: String get() = cron?.let(::schedulePeriodLabel) ?: "Once"
    public val toggleLabel: String get() = if (enabled) "Pause" else "Resume"
    public fun toggleMutation(): ScheduleMutation.Edit = ScheduleMutation.Edit(enabled = !enabled)
}

public data class ScheduleSessionGroup(
    public val rootAgentId: AgentId,
    public val expanded: Boolean,
    public val items: List<ScheduleItem>,
) {
    public val scheduleCount: Int get() = items.size
}

public data class ScheduleEnvironmentGroup(
    public val environmentId: String,
    public val sessions: List<ScheduleSessionGroup>,
)

public data class SchedulesCatalogState(
    public val groups: List<ScheduleEnvironmentGroup> = emptyList(),
    public val loading: Boolean = true,
    public val loadError: String? = null,
    public val actionError: String? = null,
)

public sealed interface ScheduleMutation {
    /** Null fields leave the corresponding values unchanged. */
    public data class Edit(
        public val trigger: ScheduleTriggerSpec? = null,
        public val description: String? = null,
        public val message: String? = null,
        public val enabled: Boolean? = null,
    ) : ScheduleMutation {
        public val changed: Boolean get() = trigger != null || description != null || message != null || enabled != null
    }
    public data object Delete : ScheduleMutation
}

public class SchedulesCatalogPort(
    public val changes: SharedFlow<Long>,
    public val list: suspend () -> List<ManagedScheduleEntry>,
    public val update: suspend (Long, ScheduleMutation.Edit) -> Unit,
    public val delete: suspend (Long) -> Unit,
    public val invalidations: CatalogInvalidationSource? = null,
)

/** Session commands use the parent rootAgentId; schedule mutations use only the child ID. */
public interface SchedulesCatalogViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<SchedulesCatalogState>
    /**
     * Latest user-toggled session fold state for host-local persistence, or `null` until the user
     * explicitly calls [toggleSession]. Observing this flow never subscribes to [state] or starts
     * a schedule listing RPC. Never emits for [restoreManualFolds].
     */
    public val localFoldsPersistence: StateFlow<SchedulesCatalogManualFolds?>
        get() = EmptySchedulesCatalogManualFolds
    /** Requests a fresh read, keeping the last snapshot until a new one arrives. */
    public fun refresh()
    public fun toggleSession(rootAgentId: AgentId)
    /**
     * Applies host-local restored session fold overrides. When [onlyIfUntouched] is `true`,
     * ignores late restoration after the user has already called [toggleSession].
     */
    public fun restoreManualFolds(
        folds: SchedulesCatalogManualFolds,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit
    /** Clears the most recent sidebar command diagnostic, without refreshing or changing rows. */
    public fun clearActionError()
    /**
     * Dispatches a mutation for the exact schedule under [rootAgentId]. Its receipt is owned by the
     * catalog, not by the dialog. `null` means the backend returned successfully; a non-null value
     * is the full failure diagnostic for this request. Only live snapshots change the rows.
     */
    public fun submitScheduleMutation(rootAgentId: AgentId, scheduleId: Long, mutation: ScheduleMutation): Deferred<String?>
}

public expect fun createSchedulesCatalogViewModel(
    scope: CoroutineScope,
    port: SchedulesCatalogPort,
    actions: SessionGroupActions,
    initialFolds: SchedulesCatalogManualFolds? = null,
): SchedulesCatalogViewModel
