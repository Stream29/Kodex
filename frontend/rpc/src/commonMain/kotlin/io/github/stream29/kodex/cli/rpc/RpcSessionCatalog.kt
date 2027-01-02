package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot

/**
 * Thin unary catalog pagination and read RPC facade over [GlobalBusiness].
 */
internal class RpcCatalogPaginationClient(
    private val global: GlobalBusiness,
) {
    suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult = global.readCatalog(query)

    suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot = global.listTaskSessions(query)

    suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot =
        global.listSubagents(agentId, query)

    suspend fun listAllSchedules(): List<ManagedScheduleEntry> = global.listAllSchedules()

    suspend fun readTabs(query: TabsQuery): TabsSnapshot = global.readTabs(query)

    suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) {
        global.updateSchedule(scheduleId, trigger, description, message, enabled)
    }

    suspend fun deleteSchedule(scheduleId: Long): Boolean = global.deleteSchedule(scheduleId)
}
