package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.*

import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.unarchiveAgentIfArchived
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.archiveActiveRoot
import io.github.stream29.kodex.agentstorage.postgres.initializeSessionType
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
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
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
            .where { tenantAgent(agentId) }
            .forUpdate()
            .singleOrNull()
            ?.get(AgentsTable.revertClock)

    fun JdbcTransaction.get(agentId: AgentId): StoredAgent? =
        AgentsTable
            .select(
                AgentsTable.agentId,
                AgentsTable.parentAgentId,
            )
            .where { tenantAgent(agentId) }
            .singleOrNull()
            ?.let { row -> lookupRootAgentId(agentId)?.let { root -> row.toStoredAgent(root) } }

    fun JdbcTransaction.createRoot(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        sessionName: String? = null,
        owner: UserContext,
    ): AgentId {
        val nextId = Table.Dual.select(NextAgentIdExpr).single()[NextAgentIdExpr].toInt()
        AgentsTable.insert {
            it[agentId] = nextId
            it[parentAgentId] = null
            it.initializeSessionType(parentAgentId = null, owner = owner)
            it[name] = sessionName
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
            it[catalogFrontier] = "empty"
        }
        return AgentId(nextId).also {
            hintCatalogAfterCommit(CatalogHintKeys.rootLifecycle(it, 'd', 'a'))
        }
    }

    fun JdbcTransaction.readRootName(rootAgentId: AgentId): String? =
        AgentsTable
            .select(AgentsTable.name)
            .where { tenantAgent(rootAgentId) and AgentsTable.parentAgentId.isNull() }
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
              AND tenant_id = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, rootAgentId.value)
            stmt.setString(2, KotlinWhitespaceChars)
            stmt.setString(3, currentUser().tenantId.value)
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
                  AND a.tenant_id = ?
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
            stmt.setString(4, currentUser().tenantId.value)
            stmt.setString(5, KotlinWhitespaceChars)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    fun JdbcTransaction.readAgentName(agentId: AgentId): String? =
        AgentsTable.select(AgentsTable.name)
            .where { tenantAgent(agentId) }
            .singleOrNull()?.get(AgentsTable.name)?.takeIf(String::isNotBlank)

    fun JdbcTransaction.renameAgent(agentId: AgentId, name: String) {
        lockAgentAccess(agentId, AgentAction.Configure) ?: throw AgentNotFound()
        lockSingleAgentInTree(agentId) ?: throw AgentNotFound()
        updateLockedName(agentId, name)
    }

    fun JdbcTransaction.renameRoot(rootAgentId: AgentId, name: String) {
        lockAgentAccess(rootAgentId, AgentAction.Configure) ?: throw SessionNotFound()
        if (lockSingleAgentInTree(rootAgentId)?.isRoot != true) throw SessionNotFound()
        updateLockedName(rootAgentId, name)
    }

    private fun JdbcTransaction.updateLockedName(agentId: AgentId, name: String) {
        val updated = AgentsTable.update({ tenantAgent(agentId) }) {
            it[AgentsTable.name] = name
        }
        check(updated == 1) { "Missing Agent $agentId." }
        hintCatalogAfterCommit(CatalogHintKeys.agentName(agentId))
    }

    fun JdbcTransaction.setDefaultRootName(
        rootAgentId: AgentId,
        name: String,
        expectedRevertClock: RevertClock,
    ): Boolean {
        lockAgentAccess(rootAgentId, AgentAction.Personal) ?: return false
        acquireSessionTreeSharedLock(rootAgentId)
        if (!lockAgent(rootAgentId) || get(rootAgentId)?.let { it.parentAgentId == null } != true) return false
        val trimmedName = CustomFunction("btrim", TextColumnType(), AgentsTable.name)
        val updated = AgentsTable.update({
            tenantAgent(rootAgentId) and
                (AgentsTable.revertClock eq expectedRevertClock.value) and
                (AgentsTable.name.isNull() or (trimmedName eq ""))
        }) {
            it[AgentsTable.name] = name
        } != 0
        if (updated) hintCatalogAfterCommit(CatalogHintKeys.agentName(rootAgentId))
        return updated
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
            .where { tenantAgent(parentAgentId) }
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
        agentName: String?,
        owner: UserContext,
    ): Pair<StoredAgent, RevertClock> {
        val row = AgentsTable.insertReturning(
            listOf(
                AgentsTable.agentId,
                AgentsTable.parentAgentId,
                AgentsTable.revertClock,
            ),
        ) {
            it.initializeSessionType(parentAgentId, owner)
            it[name] = agentName
            it[AgentsTable.parentAgentId] = parentAgentId.value
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
            it[catalogFrontier] = null
        }.single()
        val child = row.toStoredAgent(parentRootId)
        hintCatalogAfterCommit(CatalogHintKeys.agentHistory(child.agentId))
        hintCatalogAfterCommit(CatalogHintKeys.agentWorkspace(child.agentId))
        return child to RevertClock(row[AgentsTable.revertClock])
    }

    fun JdbcTransaction.archiveRootSession(rootAgentId: AgentId, now: Instant): SessionArchiveResult? {
        lockAgentAccess(rootAgentId, AgentAction.Control) ?: return null
        acquireSessionTreeSharedLock(rootAgentId)
        val row = AgentsTable
            .select(AgentsTable.sessionType, AgentsTable.archivedAt)
            .where { tenantAgent(rootAgentId) and AgentsTable.parentAgentId.isNull() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        val existingArchivedAt = row[AgentsTable.archivedAt]
        if (row[AgentsTable.sessionType] == PostgresSessionType.Scheduled.wireName) throw SchedulesPreventArchiving()

        if (existingArchivedAt != null) {
            return SessionArchiveResult(SessionLifecycle.Archived(existingArchivedAt), changed = false)
        }

        val storedArchivedAt = archiveActiveRoot(rootAgentId, now) ?: throw SchedulesPreventArchiving()
        return SessionArchiveResult(SessionLifecycle.Archived(storedArchivedAt), changed = true)
    }

    fun JdbcTransaction.unarchiveRootSession(rootAgentId: AgentId): SessionArchiveResult? {
        lockAgentAccess(rootAgentId, AgentAction.Control) ?: return null
        // Level 1 -> Level 2 -> Level 3.
        acquireSessionTreeSharedLock(rootAgentId)
        val row = AgentsTable
            .select(AgentsTable.sessionType, AgentsTable.archivedAt)
            .where { tenantAgent(rootAgentId) and AgentsTable.parentAgentId.isNull() }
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

}

private fun ResultRow.toStoredAgent(rootId: AgentId): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = rootId,
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
)
