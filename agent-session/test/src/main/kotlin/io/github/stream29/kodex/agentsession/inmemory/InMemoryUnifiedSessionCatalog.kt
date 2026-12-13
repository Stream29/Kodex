package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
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
            val partitions = rows.groupBy { it.lifecycle.kind }.mapValues { (_, group) ->
                UnifiedSessionGroupPartition(
                    hasRunning = group.any { it.running },
                    hasError = group.any { it.hasError },
                    latestUpdatedAt = group.mapNotNull { it.updatedAt }.maxOrNull(),
                )
            }
            UnifiedSessionGroupSummary(
                environmentId = key.first,
                cwd = key.second,
                partitions = partitions,
            )
        }.sortedWith(
            compareByDescending<UnifiedSessionGroupSummary> { summary ->
                summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
            }.thenBy { it.environmentId }.thenBy { it.cwd },
        )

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
        val rows = entries()
            .filter { it.visible(query.includeArchived, query.includeScheduled) }
            .sortedWith(
                compareBy<UnifiedSessionEntry> { it.taskStatus }
                    .thenByDescending { it.updatedAt }
                    .thenByDescending { it.rootAgentId },
            )
        var idle = 0
        val page = rows.filter { it.taskStatus != TaskSessionStatus.Idle || idle++ < limit }
        return UnifiedTasksSnapshot(page, (idle - limit).coerceAtLeast(0))
    }
}

private fun UnifiedSessionEntry.visible(archived: Boolean, scheduled: Boolean): Boolean =
    when (lifecycle.kind) {
        SessionLifecycleKind.Active -> true
        SessionLifecycleKind.Scheduled -> scheduled
        SessionLifecycleKind.Archived -> archived
    }
