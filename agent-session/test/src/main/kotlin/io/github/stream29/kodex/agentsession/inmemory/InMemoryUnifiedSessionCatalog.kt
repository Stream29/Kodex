package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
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
    private val environments: suspend () -> List<EnvironmentDescriptor>,
) {
    public fun changes(groups: Flow<Long>, environments: Flow<List<EnvironmentDescriptor>>): Flow<Long> = flow {
        var nonce = 0L
        combine(groups, schedules.changesNonce, environments, sessions.runningRoots()) { _, _, _, _ -> }
            .collect { emit(++nonce) }
    }

    private suspend fun entries(): List<UnifiedSessionEntry> = sessions.unifiedEntries(
        schedules.listAll().mapTo(hashSetOf()) { it.agentId },
        environments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet(),
    )

    public suspend fun heads(): List<UnifiedSessionGroupSummary> = entries().groupBy { it.environmentId to it.cwd }
        .map { (key, rows) ->
            UnifiedSessionGroupSummary(
                key.first, key.second, rows.first().updatedAt, rows.any { it.running },
                rows.any { !it.archived && !it.hasSchedule }, rows.any { it.archived && !it.hasSchedule },
                rows.any { !it.archived && it.hasSchedule }, rows.any { it.archived && it.hasSchedule },
                rows.groupBy { it.archived to it.hasSchedule }.map { (partition, group) ->
                    UnifiedSessionGroupPartition(partition.first, partition.second, group.any { it.running },
                        group.mapNotNull { it.updatedAt }.maxOrNull())
                },
            )
        }

    public suspend fun page(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val env = query.environmentId.trim()
        val rows = entries().filter {
            it.environmentId == env && it.cwd == query.cwd && it.visible(query.includeArchived, query.includeScheduled)
        }
        val page = rows.take(query.limit ?: 5)
        return UnifiedSessionGroupPage(env, page, rows.size - page.size)
    }

    public suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val limit = query.idleLimit ?: 20
        val rows = entries().filter { it.visible(query.includeArchived, query.includeScheduled) }
        val archivedTail = rows.filter { it.archived && !it.running }
        val candidates = (rows.filter { !it.archived || it.running } + archivedTail.take(limit))
            .sortedWith(compareBy<UnifiedSessionEntry> { it.taskStatus }.thenByDescending { it.updatedAt }
                .thenByDescending { it.rootAgentId })
        var idle = 0
        val page = candidates.filter { it.taskStatus != TaskSessionStatus.Idle || idle++ < limit }
        return UnifiedTasksSnapshot(page, (archivedTail.size - limit).coerceAtLeast(0) + (idle - limit).coerceAtLeast(0))
    }
}

private fun UnifiedSessionEntry.visible(archived: Boolean, scheduled: Boolean): Boolean =
    (archived || !this.archived) && (scheduled || !hasSchedule)
