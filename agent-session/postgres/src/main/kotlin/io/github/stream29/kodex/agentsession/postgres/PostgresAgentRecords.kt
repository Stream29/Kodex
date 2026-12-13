package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.reopenAgentInTransaction
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

private val NextAgentIdExpr = CustomFunction(
    "nextval",
    LongColumnType(),
    CustomFunction(
        "pg_get_serial_sequence",
        VarCharColumnType(),
        stringLiteral("agents"),
        stringLiteral("agent_id"),
    ),
)

internal const val SESSION_TREE_LOCK_TAG: Int = 0x4B445853 // 'KDXS'

internal object PostgresAgentRecords {
    fun JdbcTransaction.acquireSessionTreeSharedLock(rootAgentId: AgentId) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT pg_advisory_xact_lock_shared(?, ?)").use { stmt ->
            stmt.setInt(1, SESSION_TREE_LOCK_TAG)
            stmt.setInt(2, rootAgentId.value)
            stmt.executeQuery().close()
        }
    }

    fun JdbcTransaction.acquireSessionTreeExclusiveLock(rootAgentId: AgentId) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)").use { stmt ->
            stmt.setInt(1, SESSION_TREE_LOCK_TAG)
            stmt.setInt(2, rootAgentId.value)
            stmt.executeQuery().close()
        }
    }

    /**
     * Locks the entire session tree rooted at [rootAgentId] strictly from deepest descendants up to
     * the root (`ORDER BY depth DESC, agent_id ASC FOR UPDATE OF a`) after membership has been
     * frozen with [acquireSessionTreeExclusiveLock].
     */
    fun JdbcTransaction.lockSessionTreeBottomUp(rootAgentId: AgentId): List<AgentId> {
        val jdbc = connection.connection as Connection
        return jdbc.prepareStatement(
            """
            WITH RECURSIVE tree(agent_id, depth) AS (
                SELECT agent_id, 0 FROM agents WHERE agent_id = ?
                UNION ALL
                SELECT a.agent_id, t.depth + 1 FROM agents a JOIN tree t ON a.parent_agent_id = t.agent_id
            )
            SELECT a.agent_id
            FROM tree t JOIN agents a ON a.agent_id = t.agent_id
            ORDER BY t.depth DESC, a.agent_id ASC
            FOR UPDATE OF a
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, rootAgentId.value)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(AgentId(rs.getInt(1)))
                }
            }
        }
    }

    fun JdbcTransaction.requireRoot(rootAgentId: AgentId): StoredAgent {
        val record = get(rootAgentId)
        require(record != null && record.parentAgentId == null) {
            if (record == null) "Session $rootAgentId does not exist."
            else "Agent $rootAgentId is a child agent, not a root Session."
        }
        return record
    }

    fun JdbcTransaction.lockAgent(agentId: AgentId): Boolean =
        lockAgentCacheNonce(agentId) != null

    fun JdbcTransaction.lockAgentCacheNonce(agentId: AgentId): Long? =
        AgentsTable
            .select(AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq agentId.value }
            .forUpdate()
            .singleOrNull()
            ?.get(AgentsTable.cacheNonce)

    fun JdbcTransaction.idsInSession(rootAgentId: AgentId): List<AgentId> =
        AgentsTable
            .select(AgentsTable.agentId)
            .where { AgentsTable.rootAgentId eq rootAgentId.value }
            .map { AgentId(it[AgentsTable.agentId]) }

    fun JdbcTransaction.get(agentId: AgentId): StoredAgent? =
        AgentsTable
            .select(
                AgentsTable.agentId,
                AgentsTable.rootAgentId,
                AgentsTable.parentAgentId,
                AgentsTable.completionStatus,
            )
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull()
            ?.toStoredAgent()

    fun JdbcTransaction.createRoot(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        sessionName: String? = null,
    ): AgentId {
        val nextId = Table.Dual.select(NextAgentIdExpr).single()[NextAgentIdExpr].toInt()
        AgentsTable.insert {
            it[agentId] = nextId
            it[rootAgentId] = nextId
            it[parentAgentId] = null
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }
        SessionsTable.insert {
            it[rootAgentId] = nextId
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[name] = sessionName
        }
        return AgentId(nextId)
    }

    fun JdbcTransaction.readRootName(rootAgentId: AgentId): String? =
        SessionsTable
            .select(SessionsTable.name)
            .where { SessionsTable.rootAgentId eq rootAgentId.value }
            .singleOrNull()
            ?.get(SessionsTable.name)
            ?.takeIf(String::isNotBlank)

    fun JdbcTransaction.renameRoot(rootAgentId: AgentId, name: String) {
        if (!lockAgent(rootAgentId) || get(rootAgentId)?.let { it.parentAgentId == null } != true) {
            throw SessionNotFound()
        }
        val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
            it[SessionsTable.name] = name
        }
        check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
    }

    fun JdbcTransaction.setDefaultRootName(rootAgentId: AgentId, name: String): Boolean {
        if (!lockAgent(rootAgentId) || get(rootAgentId)?.let { it.parentAgentId == null } != true) return false
        val trimmedName = CustomFunction("btrim", TextColumnType(), SessionsTable.name)
        return SessionsTable.update({
            (SessionsTable.rootAgentId eq rootAgentId.value) and
                (SessionsTable.name.isNull() or (trimmedName eq ""))
        }) {
            it[SessionsTable.name] = name
        } != 0
    }

    fun JdbcTransaction.lockAgentForChildInsert(parentAgentId: AgentId): StoredAgent? {
        val initialRootId = AgentsTable
            .select(AgentsTable.rootAgentId)
            .where { AgentsTable.agentId eq parentAgentId.value }
            .singleOrNull()
            ?.get(AgentsTable.rootAgentId)
            ?: return null
        acquireSessionTreeSharedLock(AgentId(initialRootId))
        val locked = AgentsTable
            .select(
                AgentsTable.agentId,
                AgentsTable.rootAgentId,
                AgentsTable.parentAgentId,
                AgentsTable.completionStatus,
            )
            .where { AgentsTable.agentId eq parentAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?.toStoredAgent()
            ?: return null
        check(locked.rootAgentId.value == initialRootId) {
            "Parent Agent $parentAgentId root changed from $initialRootId to ${locked.rootAgentId.value}."
        }
        return locked
    }

    fun JdbcTransaction.insertChildWithRevertClock(
        parentAgentId: AgentId,
        parentRootId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
    ): Pair<StoredAgent, RevertClock> {
        val row = AgentsTable.insertReturning(
            listOf(
                AgentsTable.agentId,
                AgentsTable.rootAgentId,
                AgentsTable.parentAgentId,
                AgentsTable.completionStatus,
                AgentsTable.cacheNonce,
            ),
        ) {
            it[rootAgentId] = parentRootId.value
            it[AgentsTable.parentAgentId] = parentAgentId.value
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }.single()
        return row.toStoredAgent() to RevertClock(row[AgentsTable.cacheNonce])
    }

    fun JdbcTransaction.createChild(parentAgentId: AgentId, cwd: AgentCwd, providerConfig: AgentProviderConfig): StoredAgent {
        val parent = lockAgentForChildInsert(parentAgentId)
            ?: throw IllegalArgumentException("Parent Agent $parentAgentId does not exist.")
        check(!parent.completed) { "Parent Agent $parentAgentId is complete." }
        return insertChildWithRevertClock(parent.agentId, parent.rootAgentId, cwd, providerConfig).first
    }

    fun JdbcTransaction.archiveRootSession(rootAgentId: AgentId, now: Instant): SessionArchiveResult? {
        val agentRow = AgentsTable
            .select(AgentsTable.parentAgentId)
            .where { AgentsTable.agentId eq rootAgentId.value }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        if (agentRow[AgentsTable.parentAgentId] != null) return null

        val sessionRow = SessionsTable
            .select(SessionsTable.archivedAt)
            .where { SessionsTable.rootAgentId eq rootAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?: error("Missing session catalog row for root agent $rootAgentId.")
        val existingArchivedAt = sessionRow[SessionsTable.archivedAt]

        val hasSchedule = SchedulesTable
            .select(SchedulesTable.scheduleId)
            .where { SchedulesTable.rootAgentId eq rootAgentId.value }
            .limit(1)
            .firstOrNull() != null
        if (hasSchedule) throw SchedulesPreventArchiving()

        if (existingArchivedAt != null) {
            return SessionArchiveResult(SessionLifecycle.Archived(existingArchivedAt), changed = false)
        }

        val jdbc = connection.connection as Connection
        val storedArchivedAt = jdbc.prepareStatement(
            "UPDATE sessions SET archived_at = COALESCE(archived_at, ?) WHERE root_agent_id = ? RETURNING archived_at",
        ).use { stmt ->
            stmt.setObject(
                1,
                OffsetDateTime.ofInstant(
                    java.time.Instant.ofEpochSecond(now.epochSeconds, now.nanosecondsOfSecond.toLong()),
                    ZoneOffset.UTC,
                ),
            )
            stmt.setInt(2, rootAgentId.value)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing session catalog row for root agent $rootAgentId." }
                val ji = rs.getObject(1, OffsetDateTime::class.java).toInstant()
                Instant.fromEpochSeconds(ji.epochSecond, ji.nano)
            }
        }
        return SessionArchiveResult(SessionLifecycle.Archived(storedArchivedAt), changed = true)
    }

    fun JdbcTransaction.unarchiveRootSession(rootAgentId: AgentId): SessionArchiveResult? {
        val agentRow = AgentsTable
            .select(AgentsTable.parentAgentId)
            .where { AgentsTable.agentId eq rootAgentId.value }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        if (agentRow[AgentsTable.parentAgentId] != null) return null

        val sessionRow = SessionsTable
            .select(SessionsTable.archivedAt)
            .where { SessionsTable.rootAgentId eq rootAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?: error("Missing session catalog row for root agent $rootAgentId.")
        val existingArchivedAt = sessionRow[SessionsTable.archivedAt]

        val hasSchedule = SchedulesTable
            .select(SchedulesTable.scheduleId)
            .where { SchedulesTable.rootAgentId eq rootAgentId.value }
            .limit(1)
            .firstOrNull() != null

        if (existingArchivedAt == null) {
            return SessionArchiveResult(SessionLifecycle.fromFacts(null, hasSchedule), changed = false)
        }

        val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
            it[archivedAt] = null
        }
        check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
        return SessionArchiveResult(SessionLifecycle.fromFacts(null, hasSchedule), changed = true)
    }

    fun JdbcTransaction.discardUninitializedChild(agentId: AgentId): AgentId? {
        val locked = AgentsTable
            .select(AgentsTable.rootAgentId, AgentsTable.parentAgentId, AgentsTable.completionStatus)
            .where { AgentsTable.agentId eq agentId.value }
            .forUpdate()
            .singleOrNull() ?: return null
        if (locked[AgentsTable.parentAgentId] == null || locked[AgentsTable.completionStatus] != null) return null
        val childAlias = AgentsTable.alias("child")
        val noCommits = notExists(
            AgentCommitsTable.select(intLiteral(1)).where {
                AgentCommitsTable.agentId eq AgentsTable.agentId
            },
        )
        val noChildren = notExists(
            childAlias.select(intLiteral(1)).where {
                childAlias[AgentsTable.parentAgentId] eq AgentsTable.agentId
            },
        )
        val deleted = AgentsTable.deleteWhere {
            (AgentsTable.agentId eq agentId.value) and
                AgentsTable.parentAgentId.isNotNull() and
                AgentsTable.completionStatus.isNull() and
                noCommits and
                noChildren
        }
        return if (deleted != 0) AgentId(locked[AgentsTable.rootAgentId]) else null
    }

    fun JdbcTransaction.reopenAgent(agentId: AgentId): Boolean =
        reopenAgentInTransaction(agentId)
}

private fun ResultRow.toStoredAgent(): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = AgentId(this[AgentsTable.rootAgentId]),
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
    completionStatus = this[AgentsTable.completionStatus]?.let(AgentCompletionOutcome::fromWireName),
)
