package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleRow
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.postgres.AcpClientConfigsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import kotlin.time.Instant

private val Catalog = SessionsTable.join(
    AcpClientConfigsTable, JoinType.LEFT, SessionsTable.clientConfigId, AcpClientConfigsTable.configId,
)
private val Environment = CustomFunction(
    "COALESCE", TextColumnType(), SessionsTable.environmentId, AcpClientConfigsTable.environmentId,
)
private val HasSchedule
    get() = exists(SchedulesTable.select(SchedulesTable.sessionId).where {
        SchedulesTable.sessionId eq SessionsTable.sessionId
    })

private data class CatalogRow(
    val ref: SessionRef,
    val environmentId: String,
    val cwd: String?,
    val name: String?,
    val archived: Boolean,
    val hasSchedule: Boolean,
    val createdAt: Instant?,
    val updatedAt: Instant?,
    val clientConfigId: String?,
)

/** Queries persisted sessions and samples live facts; never acquires a session owner. */
internal class PostgresUnifiedSessionCatalog(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val sessions: PostgresKodexSessionRepository,
    private val bridge: CloudEnvironmentRuntimeBridge,
) {
    suspend fun groupHeads(): List<UnifiedSessionGroupSummary> {
        val rows = database.suspendTransaction(dispatcher) { readRows(Op.TRUE, limit = null).first }
        val running = readRunning(rows.map { it.ref }, bridge.currentHub()?.acpSessions)
        return rows.groupBy { it.environmentId to it.cwd }.map { (key, group) ->
            UnifiedSessionGroupSummary(
                environmentId = key.first,
                cwd = key.second,
                latestUpdatedAt = group.first().updatedAt,
                hasRunning = group.any { it.ref in running },
                hasDefaultVisible = group.any { !it.archived && !it.hasSchedule },
                hasArchivedOnly = group.any { it.archived && !it.hasSchedule },
                hasScheduledOnly = group.any { !it.archived && it.hasSchedule },
                hasArchivedAndScheduled = group.any { it.archived && it.hasSchedule },
            )
        }
    }

    suspend fun groupPage(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val cwd = query.cwd
        val filter = (Environment eq query.environmentId) and
            (if (cwd == null) SessionsTable.cwd.isNull() else SessionsTable.cwd eq cwd) and
            visibility(query.includeArchived, query.includeScheduled)
        val (rows, hidden) = database.suspendTransaction(dispatcher) { readRows(filter, query.limit) }
        return UnifiedSessionGroupPage(query.environmentId, project(rows), hidden)
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val (rows) = database.suspendTransaction(dispatcher) {
            readRows(visibility(query.includeArchived, query.includeScheduled), limit = null)
        }
        // Stable sort preserves updated_at DESC NULLS LAST, session_id DESC within each status.
        return UnifiedTasksSnapshot(project(rows).sortedBy { it.taskStatus })
    }

    suspend fun managedSchedules(): List<ManagedScheduleEntry> {
        val rows = database.suspendTransaction(dispatcher) {
            Catalog.join(SchedulesTable, JoinType.INNER, SessionsTable.sessionId, SchedulesTable.sessionId)
                .selectAll()
                .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
                .map { decodeScheduleRow(it) to it.catalogRow(hasSchedule = true) }
        }
        val byRef = project(rows.map { it.second }.distinctBy { it.ref }).associateBy { it.ref }
        return rows.map { (record, row) ->
            val session = byRef.getValue(row.ref)
            ManagedScheduleEntry(
                record = record,
                sessionRef = session.ref,
                sessionName = session.name,
                cwd = session.cwd,
                environmentId = session.environmentId,
                sessionArchived = session.archived,
                sessionRunning = session.running,
                sessionHasPendingAsk = session.hasPendingAsk,
                environmentOnline = session.environmentOnline,
            )
        }
    }

    private suspend fun project(rows: List<CatalogRow>): List<UnifiedSessionEntry> {
        if (rows.isEmpty()) return emptyList()
        val refs = rows.map { it.ref }
        val rootIds = refs.filterIsInstance<SessionRef.BuiltIn>().map { it.rootAgentId }
        val acpIds = refs.filterIsInstance<SessionRef.Acp>().map { it.sessionId }
        val hub = bridge.currentHub()
        val acp = hub?.acpSessions
        val running = readRunning(refs, acp)
        val online = hub?.environments?.value.orEmpty().filter { it.status == EnvironmentStatus.Online }
            .mapTo(hashSetOf()) { it.environmentId.value }
        val (rootAsks, waits) = database.suspendTransaction(dispatcher) {
            readRootFacts(rootIds, AgentCommitType.AskUserSnapshot) { payload ->
                (AgentCommitType.AskUserSnapshot.decodePayloadJson(payload) as AskUserSnapshot).entries.any { it.answer == null }
            } to readRootFacts(rootIds, AgentCommitType.UnstableSnapshot) { payload ->
                (AgentCommitType.UnstableSnapshot.decodePayloadJson(payload) as UnstableSnapshot).events.any { it is PendingAwait }
            }
        }
        val acpAsks = if (acpIds.isEmpty()) emptySet() else acp?.readCatalogPendingAskIds(acpIds).orEmpty()
        return rows.map { row ->
            val pending = when (val ref = row.ref) {
                is SessionRef.BuiltIn -> ref.rootAgentId in rootAsks
                is SessionRef.Acp -> ref.sessionId in acpAsks
            }
            val awaiting = (row.ref as? SessionRef.BuiltIn)?.rootAgentId in waits
            val active = row.ref in running
            UnifiedSessionEntry(
                row.ref, row.name, row.cwd, row.environmentId, row.archived, row.hasSchedule,
                active, pending, awaiting, taskStatus(pending, active, awaiting),
                row.environmentId in online, row.createdAt, row.updatedAt, row.clientConfigId,
            )
        }
    }

    private suspend fun readRunning(refs: List<SessionRef>, acp: AcpSessionService?): Set<SessionRef> {
        val roots = refs.filterIsInstance<SessionRef.BuiltIn>()
        val acpIds = refs.filterIsInstance<SessionRef.Acp>().map { it.sessionId }
        val open = sessions.openSessions.value
        val active = if (roots.isEmpty()) emptySet() else sessions.turnStore.listActiveAgentIds()
        return buildSet {
            roots.filterTo(this) { root ->
                val id = root.rootAgentId
                id in active || open[id]?.runtime?.runningTurn?.value != null
            }
            if (acp != null && acpIds.isNotEmpty()) {
                acp.readCatalogRunning(acpIds).mapTo(this) { SessionRef.Acp(it) }
            }
        }
    }
}

internal fun taskStatus(hasPendingAsk: Boolean, running: Boolean, awaitingEvent: Boolean): TaskSessionStatus = when {
    hasPendingAsk -> TaskSessionStatus.AwaitingReply
    running -> TaskSessionStatus.Running
    awaitingEvent -> TaskSessionStatus.AwaitingEvent
    else -> TaskSessionStatus.Idle
}

private fun visibility(includeArchived: Boolean, includeScheduled: Boolean): Op<Boolean> =
    (if (includeArchived) Op.TRUE else SessionsTable.archived eq false) and
        (if (includeScheduled) Op.TRUE else not(HasSchedule))

private fun JdbcTransaction.readRows(filter: Op<Boolean>, limit: Int?): Pair<List<CatalogRow>, Int> {
    val scheduled = HasSchedule
    val count = SessionsTable.sessionId.count().over()
    val columns = SessionsTable.columns + AcpClientConfigsTable.environmentId + scheduled
    val query = Catalog.select(if (limit == null) columns else columns + count)
        .where { filter }
        .orderBy(SessionsTable.updatedAt to SortOrder.DESC_NULLS_LAST, SessionsTable.sessionId to SortOrder.DESC)
    if (limit != null) query.limit(limit.coerceAtLeast(1))
    val rows = query.toList()
    val total = if (limit != null) rows.firstOrNull()?.get(count) ?: 0L else rows.size.toLong()
    val visible = if (limit == 0) emptyList() else rows.map { it.catalogRow(it[scheduled]) }
    return visible to (total - visible.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun ResultRow.catalogRow(hasSchedule: Boolean): CatalogRow = CatalogRow(
    ref = this[SessionsTable.rootAgentId]?.let { SessionRef.BuiltIn(AgentId(it)) }
        ?: SessionRef.Acp(AcpSessionId(checkNotNull(this[SessionsTable.acpSessionId]))),
    environmentId = checkNotNull(this[SessionsTable.environmentId] ?: getOrNull(AcpClientConfigsTable.environmentId)),
    cwd = this[SessionsTable.cwd],
    name = this[SessionsTable.name],
    archived = this[SessionsTable.archived],
    hasSchedule = hasSchedule,
    createdAt = this[SessionsTable.createdAt],
    updatedAt = this[SessionsTable.updatedAt],
    clientConfigId = this[SessionsTable.clientConfigId],
)

private fun JdbcTransaction.readRootFacts(
    roots: List<AgentId>,
    type: AgentCommitType,
    isPresent: (String) -> Boolean,
): Set<AgentId> {
    if (roots.isEmpty()) return emptySet()
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", roots.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT DISTINCT ON (agent_id) agent_id, payload_json
            FROM agent_commits
            WHERE agent_id = ANY (?) AND type = ?
            ORDER BY agent_id, commit_index DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.setString(2, type.wireName)
            statement.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) if (isPresent(rows.getString(2))) add(AgentId(rows.getInt(1)))
                }
            }
        }
    } finally {
        ids.free()
    }
}
