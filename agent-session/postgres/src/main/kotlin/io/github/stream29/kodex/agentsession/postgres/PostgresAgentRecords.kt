package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.defaultAcpControlEncoder
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitRecord
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.retireEventsInStrictOrder
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.registerSubagentCompletionInterestInTx
import io.github.stream29.kodex.agentstorage.postgres.reopenAgentInTransaction
import io.github.stream29.kodex.agentturn.contract.TurnControl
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
import org.jetbrains.exposed.v1.core.inList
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
                AgentsTable.completionStatus,
                AgentsTable.completionEpoch,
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
        acquireSessionTreeSharedLock(rootAgentId)
        if (!lockAgent(rootAgentId) || get(rootAgentId)?.let { it.parentAgentId == null } != true) {
            throw SessionNotFound()
        }
        val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
            it[SessionsTable.name] = name
        }
        check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
    }

    fun JdbcTransaction.setDefaultRootName(rootAgentId: AgentId, name: String): Boolean {
        acquireSessionTreeSharedLock(rootAgentId)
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
                AgentsTable.completionEpoch,
            )
            .where { AgentsTable.agentId eq parentAgentId.value }
            .forUpdate()
            .singleOrNull()
            ?.toStoredAgent()
            ?: return null
        if (locked.rootAgentId.value != initialRootId) {
            throw LockOrderDriftException("Parent Agent $parentAgentId root changed from $initialRootId to ${locked.rootAgentId.value}.")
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
                AgentsTable.completionEpoch,
                AgentsTable.cacheNonce,
            ),
        ) {
            it[rootAgentId] = parentRootId.value
            it[AgentsTable.parentAgentId] = parentAgentId.value
            it[cwdEnvironment] = cwd.environmentId
            it[cwdPath] = cwd.path
            it[AgentsTable.providerConfig] = providerConfig
        }.single()
        val child = row.toStoredAgent()
        registerSubagentCompletionInterestInTx(child.agentId, parentAgentId, completionEpoch = child.completionEpoch)
        return child to RevertClock(row[AgentsTable.cacheNonce])
    }

    fun JdbcTransaction.createChild(parentAgentId: AgentId, cwd: AgentCwd, providerConfig: AgentProviderConfig): StoredAgent {
        val parent = lockAgentForChildInsert(parentAgentId)
            ?: throw IllegalArgumentException("Parent Agent $parentAgentId does not exist.")
        return insertChildWithRevertClock(parent.agentId, parent.rootAgentId, cwd, providerConfig).first
    }

    fun JdbcTransaction.archiveRootSession(rootAgentId: AgentId, now: Instant): SessionArchiveResult? {
        // Level 1 -> Level 2 -> Level 3.
        acquireSessionTreeSharedLock(rootAgentId)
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

        val normalizedNow = now.normalizeToPostgresMicros()
        val jdbc = connection.connection as Connection
        val storedArchivedAt = jdbc.prepareStatement(
            "UPDATE sessions SET archived_at = COALESCE(archived_at, ?) WHERE root_agent_id = ? RETURNING archived_at",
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

    fun JdbcTransaction.discardUninitializedChild(
        agentId: AgentId,
        schema: String? = null,
        acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
    ): AgentId? {
        val jdbc = connection.connection as Connection
        val effectiveSchema = schema ?: checkNotNull(jdbc.schema?.takeIf(String::isNotBlank)) {
            "Active JDBC schema is required for discardUninitializedChild."
        }
        val preRoot = lookupRootAgentId(agentId) ?: return null
        val plan = collectTreeDeletionPlan(preRoot, subtree = agentId)
        if (agentId !in plan.agentIds || agentId == preRoot) return null
        val now = pgClockTimestamp()
        val proceeded = retireEventsInStrictOrder(
            schema = effectiveSchema,
            retiringEventIds = plan.retiringEventIds,
            reason = "AGENT_DELETED",
            now = now,
            deletingAgentIds = plan.agentIds,
            extraTreeLocks = mapOf(preRoot to TreeLockMode.Exclusive),
            verifyAfterLevel4 = { lockedAgents, _ ->
                val locked = lockedAgents[agentId] ?: return@retireEventsInStrictOrder false
                if (locked.rootAgentId != preRoot) {
                    throw LockOrderDriftException("Uninitialized child $agentId root drifted during discard.")
                }
                if (collectTreeDeletionPlan(preRoot, subtree = agentId) != plan) {
                    throw LockOrderDriftException("Discard subtree changed for $agentId.")
                }
                if (plan.agentIds.any { id ->
                        val child = lockedAgents[id]
                        child == null || child.parentAgentId == null || child.completionStatus != null ||
                            child.completionEpoch != 0L || child.turnClock.value != 0L
                    }
                ) {
                    return@retireEventsInStrictOrder false
                }
                val hasCommits = AgentCommitsTable.select(intLiteral(1))
                    .where { AgentCommitsTable.agentId inList plan.agentIds.map { it.value } }
                    .limit(1)
                    .firstOrNull() != null
                !hasCommits
            },
            acpControlEncoder = acpControlEncoder,
        )
        if (!proceeded) return null
        val deleted = AgentsTable.deleteWhere { AgentsTable.agentId eq agentId.value }
        return if (deleted != 0) preRoot else null
    }

    fun JdbcTransaction.reopenAgent(agentId: AgentId): Boolean =
        reopenAgentInTransaction(agentId)
}

private fun ResultRow.toStoredAgent(): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = AgentId(this[AgentsTable.rootAgentId]),
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
    completionStatus = this[AgentsTable.completionStatus]?.let(AgentCompletionOutcome::fromWireName),
    completionEpoch = this[AgentsTable.completionEpoch],
)
