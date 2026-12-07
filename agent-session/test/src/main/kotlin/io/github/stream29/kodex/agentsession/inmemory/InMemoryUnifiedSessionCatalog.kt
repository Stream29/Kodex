package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow

public class InMemoryUnifiedSessionCatalog(
    private val sessions: InMemoryKodexSessionRepository,
    private val schedules: ScheduleRepository,
    private val acpSessions: Map<AcpSessionId, InMemoryAcpScheduleSession>,
    private val environments: suspend () -> List<EnvironmentDescriptor>,
) {
    public fun changes(groups: Flow<Long>, environments: Flow<List<EnvironmentDescriptor>>): Flow<Long> = flow {
        var nonce = 0L
        combine(groups, schedules.changesNonce, environments, sessions.turnStore.subscribeActiveTurnAgents()) { _, _, _, _ -> }
            .collect { emit(++nonce) }
    }

    private suspend fun entries(): List<UnifiedSessionEntry> = sessions.unifiedEntries(
        schedules, acpSessions, environments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet(),
    )

    public suspend fun heads(): List<UnifiedSessionGroupSummary> = entries().groupBy { it.environmentId to it.cwd }
        .map { (key, rows) ->
            UnifiedSessionGroupSummary(
                key.first, key.second, rows.first().updatedAt, rows.any { it.running },
                rows.any { !it.archived && !it.hasSchedule }, rows.any { it.archived && !it.hasSchedule },
                rows.any { !it.archived && it.hasSchedule }, rows.any { it.archived && it.hasSchedule },
            )
        }

    public suspend fun page(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val env = query.environmentId.trim()
        val rows = entries().filter {
            it.environmentId == env && it.cwd == query.cwd && it.visible(query.includeArchived, query.includeScheduled)
        }
        val page = rows.take(query.limit ?: rows.size)
        return UnifiedSessionGroupPage(env, page, rows.size - page.size)
    }

    public suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot = UnifiedTasksSnapshot(entries()
        .filter { it.visible(query.includeArchived, query.includeScheduled) }.sortedBy { it.taskStatus })
}

private fun UnifiedSessionEntry.visible(archived: Boolean, scheduled: Boolean): Boolean =
    (archived || !this.archived) && (scheduled || !hasSchedule)
