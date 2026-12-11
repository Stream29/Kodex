package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.ChildCompletionResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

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
                AgentsTable.completed,
            )
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull()
            ?.toStoredAgent()

    fun JdbcTransaction.createRoot(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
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
        }
        return AgentId(nextId)
    }

    fun JdbcTransaction.archiveRoot(rootAgentId: AgentId, archived: Boolean): Boolean =
        SessionsTable.update({
            (SessionsTable.rootAgentId eq rootAgentId.value) and (SessionsTable.archived neq archived)
        }) {
            it[SessionsTable.archived] = archived
        } != 0

    fun JdbcTransaction.isRootManuallyRenamed(rootAgentId: AgentId): Boolean =
        SessionsTable
            .select(SessionsTable.manuallyRenamed)
            .where { SessionsTable.rootAgentId eq rootAgentId.value }
            .singleOrNull()
            ?.get(SessionsTable.manuallyRenamed) == true

    fun JdbcTransaction.markRootManuallyRenamed(rootAgentId: AgentId): Boolean =
        SessionsTable.update({
            (SessionsTable.rootAgentId eq rootAgentId.value) and (SessionsTable.manuallyRenamed eq false)
        }) {
            it[SessionsTable.manuallyRenamed] = true
        } != 0

    fun JdbcTransaction.createChild(parentAgentId: AgentId, cwd: AgentCwd, providerConfig: AgentProviderConfig): StoredAgent {
        val parentRootId = AgentsTable
            .select(AgentsTable.rootAgentId)
            .where { AgentsTable.agentId eq parentAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?.get(AgentsTable.rootAgentId)
            ?: throw IllegalArgumentException("Parent Agent $parentAgentId does not exist.")
        return AgentsTable.insertReturning(
            listOf(
                AgentsTable.agentId,
                AgentsTable.rootAgentId,
                AgentsTable.parentAgentId,
                AgentsTable.completed,
            ),
        ) {
            it[rootAgentId] = parentRootId
            it[AgentsTable.parentAgentId] = parentAgentId.value
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }.single().toStoredAgent()
    }

    fun JdbcTransaction.discardUninitializedChild(agentId: AgentId): AgentId? {
        val locked = AgentsTable
            .select(AgentsTable.rootAgentId, AgentsTable.parentAgentId, AgentsTable.completed)
            .where { AgentsTable.agentId eq agentId.value }
            .forUpdate()
            .singleOrNull() ?: return null
        if (locked[AgentsTable.parentAgentId] == null || locked[AgentsTable.completed]) return null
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
                (AgentsTable.completed eq false) and
                noCommits and
                noChildren
        }
        return if (deleted != 0) AgentId(locked[AgentsTable.rootAgentId]) else null
    }

    fun JdbcTransaction.markChildCompleted(agentId: AgentId): ChildCompletionResult {
        val locked = AgentsTable
            .select(AgentsTable.parentAgentId, AgentsTable.completed)
            .where { AgentsTable.agentId eq agentId.value }
            .forUpdate()
            .singleOrNull() ?: return ChildCompletionResult(false, false)
        val parentId = locked[AgentsTable.parentAgentId] ?: return ChildCompletionResult(false, false)
        val transitioned = !locked[AgentsTable.completed] && updateChildCompletion(agentId, completed = true)
        if (transitioned) enqueueChildCompletion(AgentId(parentId), agentId)
        deleteChildAwaitTimeouts(agentId)
        val cancelled = cancelChildAskUsers(agentId)
        return ChildCompletionResult(transitioned, cancelled)
    }

    fun JdbcTransaction.reopenChildIfCompleted(agentId: AgentId): Boolean =
        updateChildCompletion(agentId, completed = false)

    private fun JdbcTransaction.updateChildCompletion(agentId: AgentId, completed: Boolean): Boolean =
        AgentsTable.update({
            (AgentsTable.agentId eq agentId.value) and
                AgentsTable.parentAgentId.isNotNull() and
                (AgentsTable.completed eq !completed)
        }) {
            it[AgentsTable.completed] = completed
        } != 0
}

private fun ResultRow.toStoredAgent(): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = AgentId(this[AgentsTable.rootAgentId]),
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
    completed = this[AgentsTable.completed],
)
