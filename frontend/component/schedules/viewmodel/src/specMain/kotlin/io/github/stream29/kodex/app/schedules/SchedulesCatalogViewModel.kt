package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRowActions
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

private val EmptySchedulesCatalogManualFolds: StateFlow<SchedulesCatalogManualFolds?> = MutableStateFlow(null)
private val EmptySchedulesCatalogEnvironments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList())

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
    public val deadLetterError: String? = null,
    public val version: Long? = null,
) {
    public val periodLabel: String get() = cron?.let(::schedulePeriodLabel) ?: "Once"
    public val toggleLabel: String get() = if (enabled) "Pause" else "Resume"
    public fun toggleMutation(): ScheduleMutation.Edit = ScheduleMutation.Edit(enabled = !enabled)
}

/**
 * Read-only root Agent execution status joined strictly from the unified normalized Agent entity
 * (§5.2, §6.3). Never populated by copying schedule payloads back into a second writable Agent mirror.
 */
public data class ScheduleRootStatus(
    public val running: Boolean?,
    public val awaitingEvent: Boolean?,
    public val hasError: Boolean?,
    public val awaitingUserReply: Boolean?,
    public val liveConfirmed: Boolean = true,
) {
    public val displayRunning: Boolean?
        get() = when {
            running == true || awaitingEvent == true -> true
            running == false && awaitingEvent == false -> false
            else -> null
        }
}

public data class ScheduleSessionGroup(
    public val rootAgentId: AgentId,
    public val expanded: Boolean,
    public val items: List<ScheduleItem>,
    public val rootStatus: ScheduleRootStatus? = null,
) {
    public val scheduleCount: Int get() = items.size
}

/**
 * Environment-level Schedules group carrying distinct-root counts and independent wait/error/running
 * display indicators aligned with [DisplayScheduleEnvironmentAggregate] (§5.2, §6.3).
 */
public data class ScheduleEnvironmentGroup(
    public val environmentId: String,
    public val sessions: List<ScheduleSessionGroup>,
    public val aggregate: DisplayScheduleEnvironmentAggregate = DisplayScheduleEnvironmentAggregate(
        distinctRootCount = sessions.size.toLong(),
    ),
    public val aggregateAligned: Boolean = true,
) {
    public val distinctRootCount: Long get() = aggregate.distinctRootCount
}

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

/**
 * Read-only normalized Agent entity supplied by a unified workspace projection (§6.1, §6.3).
 *
 * Pairs authoritative PG durable state [durable] with an optional live-verified [projection]
 * (`null` when live turn discovery is unconfirmed, never fabricating `Idle`).
 */
public data class ProjectedScheduleAgent(
    public val durable: DurableAgentState,
    public val projection: AgentProjection? = null,
) {
    init {
        if (projection != null) {
            require(projection.durable == durable) {
                "ProjectedScheduleAgent.projection.durable must equal durable for agentId=${durable.identity.agentId}."
            }
        }
    }

    public val live: LiveTurnState? get() = projection?.live
    public val isLiveConfirmed: Boolean get() = projection != null
    public val isIdleForDeletion: Boolean
        get() = durable.identity.isRoot && projection != null && !projection.displayRunning

    public companion object {
        public fun fromProjection(projection: AgentProjection): ProjectedScheduleAgent =
            ProjectedScheduleAgent(durable = projection.durable, projection = projection)
    }
}

/**
 * Single normalized workspace projection snapshot consumed directly by Schedules without creating
 * a second observation stream or duplicate writable Agent mirror (§5.2, §6.1, §6.3).
 *
 * - [schedules]: durable [ScheduleProjection] records keyed by `scheduleId`.
 * - [agents]: unified normalized Agent entities joined strictly by `rootAgentId`.
 * - [environments]: orthogonal environment inventory descriptors.
 * - [scheduleEnvironments]: server-authoritative durable environment parent aggregates keyed by `environmentId`.
 * - [orderedScheduleIds]: optional `scheduleId ASC` keyset coverage prefix; when `null`, all entries
 *   in [schedules] are projected in strictly ascending `scheduleId ASC` order.
 */
public data class SchedulesWorkspaceProjection(
    public val schedules: Map<Long, ScheduleProjection> = emptyMap(),
    public val agents: Map<AgentId, ProjectedScheduleAgent> = emptyMap(),
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val scheduleEnvironments: Map<String, DurableScheduleEnvironmentAggregate> = emptyMap(),
    public val orderedScheduleIds: List<Long>? = null,
    public val aggregatesAligned: Boolean = true,
    public val loading: Boolean = false,
    public val loadError: String? = null,
)

/**
 * Command-only schedule mutation and refresh port paired with [SchedulesWorkspaceProjection].
 * Mutations never write back or duplicate Agent entities.
 */
public class SchedulesCatalogMutations(
    public val update: suspend (Long, ScheduleMutation.Edit) -> Unit,
    public val delete: suspend (Long) -> Unit,
    public val refresh: () -> Unit = {},
)

/** Session commands use the parent rootAgentId; schedule mutations use only the child ID. */
public interface SchedulesCatalogViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<SchedulesCatalogState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
        get() = EmptySchedulesCatalogEnvironments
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

/**
 * Pure single-frame §6.3 Schedules projection joining `schedules`, unified `agents`, and
 * `scheduleEnvironments` in strict `scheduleId ASC` order with distinct-root environment aggregates.
 */
public expect fun projectSchedulesCatalogState(
    projection: SchedulesWorkspaceProjection,
    collapsedSessions: Set<AgentId> = emptySet(),
    actionError: String? = null,
): SchedulesCatalogState

/**
 * Creates a Schedules ViewModel bound directly to a unified normalized workspace projection stream
 * (`schedules` + `agents` + `environments` + `scheduleEnvironments`) without a second observation loop.
 */
public expect fun createProjectedSchedulesCatalogViewModel(
    scope: CoroutineScope,
    projection: StateFlow<SchedulesWorkspaceProjection>,
    mutations: SchedulesCatalogMutations,
    actions: SessionRowActions,
    initialFolds: SchedulesCatalogManualFolds? = null,
): SchedulesCatalogViewModel
