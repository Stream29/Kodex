package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRowActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public data class ScheduleItem(
    public val scheduleId: Long,
    public val description: String,
    public val cron: String?,
    public val nextTriggerAt: Instant,
) {
    public val periodLabel: String get() = cron?.let(::schedulePeriodLabel) ?: "Once"
}

public data class ScheduleSessionGroup(
    public val rootAgentId: AgentId,
    public val title: String,
    public val expanded: Boolean,
    public val running: Boolean,
    public val hasPendingAsk: Boolean,
    public val archived: Boolean,
    public val environmentOnline: Boolean,
    public val items: List<ScheduleItem>,
) {
    public val scheduleCount: Int get() = items.size
}

public data class ScheduleDirectoryGroup(public val cwd: String?, public val sessions: List<ScheduleSessionGroup>)
public data class ScheduleEnvironmentGroup(
    public val environmentId: String,
    public val directories: List<ScheduleDirectoryGroup>,
)

public data class SchedulesCatalogState(
    public val groups: List<ScheduleEnvironmentGroup> = emptyList(),
    public val showArchived: Boolean = false,
    public val loading: Boolean = true,
    public val loadError: String? = null,
    public val actionError: String? = null,
)

/** A fresh subscription emits a complete snapshot first. */
public interface SchedulesCatalogPort {
    public suspend fun listAllSchedules(): List<ManagedScheduleEntry>
    public fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>>
    public suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?)
    public suspend fun deleteSchedule(scheduleId: Long)
}

/** Session commands use the parent rootAgentId; schedule mutations use only the child ID. */
public interface SchedulesCatalogViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<SchedulesCatalogState>
    public fun refresh()
    public fun setShowArchived(enabled: Boolean)
    public fun toggleSession(rootAgentId: AgentId)
    public fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?)
    public fun deleteSchedule(scheduleId: Long)
}

public expect fun createSchedulesCatalogViewModel(
    scope: CoroutineScope,
    port: SchedulesCatalogPort,
    actions: SessionGroupActions,
): SchedulesCatalogViewModel
