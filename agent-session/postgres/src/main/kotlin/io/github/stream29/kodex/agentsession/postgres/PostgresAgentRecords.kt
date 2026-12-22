package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.*

import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.unarchiveAgentIfArchived
import io.github.stream29.kodex.eventbus.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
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

private val KotlinWhitespaceChars: String = buildString {
    for (ch in Char.MIN_VALUE..Char.MAX_VALUE) {
        if (ch.isWhitespace()) append(ch)
    }
}

internal object PostgresAgentRecords {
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
            .select(AgentsTable.revertClock)
            .where { AgentsTable.agentId eq agentId.value }
            .forUpdate()
            .singleOrNull()
            ?.get(AgentsTable.revertClock)

    fun JdbcTransaction.idsInSession(rootAgentId: AgentId): List<AgentId> =
        (connection.connection as Connection).prepareStatement(
            """
            WITH RECURSIVE descendants AS (
                SELECT agent_id FROM agents WHERE agent_id = ? AND parent_agent_id IS NULL
                UNION ALL
                SELECT a.agent_id FROM agents a JOIN descendants d ON a.parent_agent_id = d.agent_id
            ) SELECT agent_id FROM descendants ORDER BY agent_id
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, rootAgentId.value)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AgentId(rs.getInt(1))) } }
        }

    fun JdbcTransaction.get(agentId: AgentId): StoredAgent? =
        AgentsTable
            .select(
                AgentsTable.agentId,
                AgentsTable.parentAgentId,
            )
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull()
            ?.let { row -> lookupRootAgentId(agentId)?.let { root -> row.toStoredAgent(root) } }

    fun JdbcTransaction.createRoot(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        sessionName: String? = null,
    ): AgentId {
        val nextId = Table.Dual.select(NextAgentIdExpr).single()[NextAgentIdExpr].toInt()
        AgentsTable.insert {
            it[agentId] = nextId
            it[parentAgentId] = null
            it[sessionType] = PostgresSessionType.Active.wireName
            it[name] = sessionName
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }
        return AgentId(nextId)
    }

    fun JdbcTransaction.readRootName(rootAgentId: AgentId): String? =
        AgentsTable
            .select(AgentsTable.name)
            .where { (AgentsTable.agentId eq rootAgentId.value) and AgentsTable.parentAgentId.isNull() }
            .singleOrNull()
            ?.get(AgentsTable.name)
            ?.takeIf(String::isNotBlank)

    fun JdbcTransaction.readUnnamedRootRevertClock(rootAgentId: AgentId): RevertClock? =
        (connection.connection as Connection).prepareStatement(
            """
            SELECT revert_clock
            FROM agents
            WHERE agent_id = ?
              AND parent_agent_id IS NULL
              AND (name IS NULL OR btrim(name, ?) = '')
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, rootAgentId.value)
            stmt.setString(2, KotlinWhitespaceChars)
            stmt.executeQuery().use { rs -> if (rs.next()) RevertClock(rs.getLong(1)) else null }
        }

    fun JdbcTransaction.isUnnamedRootEligibleForAutoTitle(
        rootAgentId: AgentId,
        expectedRevertClock: RevertClock,
    ): Boolean =
        (connection.connection as Connection).prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM agents a
                WHERE a.agent_id = ?
                  AND a.parent_agent_id IS NULL
                  AND (a.name IS NULL OR btrim(a.name, ?) = '')
                  AND a.revert_clock = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM agent_commits c
                      WHERE c.agent_id = a.agent_id
                        AND c.commit_type = 'IndexEvent.Steer'
                        AND c.payload->>'type' = 'IndexEvent.Steer.UserMessage'
                        AND jsonb_typeof(c.payload->'content') = 'array'
                        AND EXISTS (
                            SELECT 1
                            FROM jsonb_array_elements(c.payload->'content') AS item
                            WHERE item->>'type' = 'input_text'
                              AND jsonb_typeof(item->'text') = 'string'
                              AND btrim(item->>'text', ?) <> ''
                        )
                  )
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, rootAgentId.value)
            stmt.setString(2, KotlinWhitespaceChars)
            stmt.setLong(3, expectedRevertClock.value)
            stmt.setString(4, KotlinWhitespaceChars)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    fun JdbcTransaction.readAgentName(agentId: AgentId): String? =
        AgentsTable.select(AgentsTable.name)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull()?.get(AgentsTable.name)?.takeIf(String::isNotBlank)

    fun JdbcTransaction.renameAgent(agentId: AgentId, name: String) {
        lockSingleAgentInTree(agentId) ?: throw AgentNotFound()
        updateLockedName(agentId, name)
    }

    fun JdbcTransaction.renameRoot(rootAgentId: AgentId, name: String) {
        if (lockSingleAgentInTree(rootAgentId)?.isRoot != true) throw SessionNotFound()
        updateLockedName(rootAgentId, name)
    }

    private fun JdbcTransaction.updateLockedName(agentId: AgentId, name: String) {
        val updated = AgentsTable.update({ AgentsTable.agentId eq agentId.value }) {
            it[AgentsTable.name] = name
        }
        check(updated == 1) { "Missing Agent $agentId." }
    }

    fun JdbcTransaction.setDefaultRootName(
        rootAgentId: AgentId,
        name: String,
        expectedRevertClock: RevertClock,
    ): Boolean {
        acquireSessionTreeSharedLock(rootAgentId)
        if (!lockAgent(rootAgentId) || get(rootAgentId)?.let { it.parentAgentId == null } != true) return false
        val trimmedName = CustomFunction("btrim", TextColumnType(), AgentsTable.name)
        return AgentsTable.update({
            (AgentsTable.agentId eq rootAgentId.value) and
                (AgentsTable.revertClock eq expectedRevertClock.value) and
                (AgentsTable.name.isNull() or (trimmedName eq ""))
        }) {
            it[AgentsTable.name] = name
        } != 0
    }

    fun JdbcTransaction.lockAgentForChildInsert(parentAgentId: AgentId): Pair<StoredAgent, RevertClock>? {
        val initialRootId = lookupRootAgentId(parentAgentId) ?: return null
        acquireSessionTreeSharedLock(initialRootId)
        val row = AgentsTable
            .select(
                AgentsTable.agentId,
                AgentsTable.parentAgentId,
                AgentsTable.revertClock,
            )
            .where { AgentsTable.agentId eq parentAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?: return null
        val locked = row.toStoredAgent(lookupRootAgentId(parentAgentId) ?: return null)
        if (locked.rootAgentId != initialRootId) {
            throw LockOrderDriftException("Parent Agent $parentAgentId root changed from $initialRootId to ${locked.rootAgentId.value}.")
        }
        return locked to RevertClock(row[AgentsTable.revertClock])
    }

    fun JdbcTransaction.insertChildWithRevertClock(
        parentAgentId: AgentId,
        parentRootId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        agentName: String? = null,
    ): Pair<StoredAgent, RevertClock> {
        val row = AgentsTable.insertReturning(
            listOf(
                AgentsTable.agentId,
                AgentsTable.parentAgentId,
                AgentsTable.revertClock,
            ),
        ) {
            it[sessionType] = PostgresSessionType.Subagent.wireName
            it[name] = agentName
            it[AgentsTable.parentAgentId] = parentAgentId.value
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }.single()
        val child = row.toStoredAgent(parentRootId)
        return child to RevertClock(row[AgentsTable.revertClock])
    }

    fun JdbcTransaction.createChild(parentAgentId: AgentId, cwd: AgentCwd, providerConfig: AgentProviderConfig): StoredAgent {
        val (parent, _) = lockAgentForChildInsert(parentAgentId)
            ?: throw IllegalArgumentException("Parent Agent $parentAgentId does not exist.")
        return insertChildWithRevertClock(parent.agentId, parent.rootAgentId, cwd, providerConfig).first
    }

    fun JdbcTransaction.archiveRootSession(rootAgentId: AgentId, now: Instant): SessionArchiveResult? {
        // Level 1 -> Level 2 -> Level 3.
        acquireSessionTreeSharedLock(rootAgentId)
        val row = AgentsTable
            .select(AgentsTable.sessionType, AgentsTable.archivedAt)
            .where { (AgentsTable.agentId eq rootAgentId.value) and AgentsTable.parentAgentId.isNull() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        val existingArchivedAt = row[AgentsTable.archivedAt]
        if (row[AgentsTable.sessionType] == PostgresSessionType.Scheduled.wireName) throw SchedulesPreventArchiving()

        if (existingArchivedAt != null) {
            return SessionArchiveResult(SessionLifecycle.Archived(existingArchivedAt), changed = false)
        }

        val normalizedNow = now.normalizeToPostgresMicros()
        val jdbc = connection.connection as Connection
        val storedArchivedAt = jdbc.prepareStatement(
            "UPDATE agents SET session_type = 'Root.Archived', archived_at = ? WHERE agent_id = ? RETURNING archived_at",
        ).use { stmt ->
            stmt.setObject(
                1,
                OffsetDateTime.ofInstant(
                    java.time.Instant.ofEpochSecond(normalizedNow.epochSeconds, normalizedNow.nanosecondsOfSecond.toLong()),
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
        // Level 1 -> Level 2 -> Level 3.
        acquireSessionTreeSharedLock(rootAgentId)
        val row = AgentsTable
            .select(AgentsTable.sessionType, AgentsTable.archivedAt)
            .where { (AgentsTable.agentId eq rootAgentId.value) and AgentsTable.parentAgentId.isNull() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        val type = PostgresSessionType.fromWireName(row[AgentsTable.sessionType])
        if (type != PostgresSessionType.Archived) {
            return SessionArchiveResult(type.rootLifecycle(row[AgentsTable.archivedAt]), changed = false)
        }
        check(unarchiveAgentIfArchived(rootAgentId))
        return SessionArchiveResult(SessionLifecycle.Active, changed = true)
    }

    fun JdbcTransaction.discardUninitializedChild(
        agentId: AgentId,
    ): AgentId? {
        val preRoot = lookupRootAgentId(agentId) ?: return null
        val plan = collectTreeDeletionPlan(preRoot, subtree = agentId)
        if (agentId !in plan.agentIds || agentId == preRoot) return null
        acquireSessionTreeLocks(mapOf(preRoot to TreeLockMode.Exclusive))
        val locked = lockAgentsAscending(plan.agentIds.associateWith { RowLockMode.Update })
        if (collectTreeDeletionPlan(preRoot, subtree = agentId) != plan) throw LockOrderDriftException("Subtree changed.")
        if (plan.agentIds.any { id -> locked[id]?.let { it.parentAgentId != null && it.turnClock.value == 0L } != true }) return null
        if (AgentCommitsTable.select(intLiteral(1)).where { AgentCommitsTable.agentId inList plan.agentIds.map { it.value } }
                .limit(1).firstOrNull() != null) return null
        removeEventListeners(plan.agentIds)
        val deleted = AgentsTable.deleteWhere { AgentsTable.agentId eq agentId.value }
        return if (deleted != 0) preRoot else null
    }
}

private fun ResultRow.toStoredAgent(rootId: AgentId): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = rootId,
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
)
