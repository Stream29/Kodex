package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** A built-in root or an ACP session. Numeric IDs are scoped to their own kind. */
public sealed interface ScheduleSessionKey {
    public data class BuiltIn(public val rootAgentId: AgentId) : ScheduleSessionKey
    public data class Acp(public val sessionId: AcpSessionId) : ScheduleSessionKey
}

/** The session used for filtering and the exact tab used to highlight schedule rows. */
public data class ScheduleCatalogFocus(
    public val session: ScheduleSessionKey,
    public val target: ScheduleTarget,
)

/** A session and its schedules in trigger-time order, using ID to break ties. */
public data class ScheduleSessionGroup(
    public val key: ScheduleSessionKey,
    public val sessionName: String?,
    public val cwd: String?,
    public val environmentId: String,
    public val items: List<ManagedScheduleEntry>,
)

/** [groups] contains only the current session when [filterCurrentSessionOnly] is enabled. */
public data class SchedulesCatalogState(
    public val groups: List<ScheduleSessionGroup> = emptyList(),
    public val filterCurrentSessionOnly: Boolean = false,
    public val loading: Boolean = true,
    public val loadError: String? = null,
    public val actionError: String? = null,
    public val focus: ScheduleCatalogFocus? = null,
)

/** Renderer-independent operations. A fresh subscription emits a complete catalog first. */
public interface SchedulesCatalogPort {
    public suspend fun listAllSchedules(): List<ManagedScheduleEntry>
    public fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>>
    public suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?)
    public suspend fun deleteSchedule(scheduleId: Long)
}

/** Owns the live catalog and serializes edits and deletes. Closing cancels local work only. */
public interface SchedulesCatalogViewModel : AutoCloseable {
    public val state: StateFlow<SchedulesCatalogState>
    public fun refresh()
    public fun setFilterCurrentSessionOnly(enabled: Boolean)
    public fun setFocus(focus: ScheduleCatalogFocus?)
    public fun openTarget(entry: ManagedScheduleEntry)
    public fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?)
    public fun deleteSchedule(scheduleId: Long)
}

/** Use from the serial application scope. The returned owner starts loading immediately. */
public expect fun createSchedulesCatalogViewModel(
    scope: CoroutineScope,
    port: SchedulesCatalogPort,
    onOpenSession: (AgentId) -> Unit,
    onOpenAgent: (AgentId) -> Unit,
    onOpenAcpSession: (AcpSessionId) -> Unit,
): SchedulesCatalogViewModel
