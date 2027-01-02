package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.archiveActiveRoot
import io.github.stream29.kodex.agentstorage.postgres.lockAgentAccess
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.tenantAgent
import io.github.stream29.kodex.agentstorage.postgres.unarchiveAgentIfArchived
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.InitialDurableVersion
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.toIndexFacts
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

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

internal data class LockedDurableAgent(
    val durable: DurableAgentState,
    val committedTurnClock: TurnClock,
)

internal fun RecordedLlmConfig.toRunnerRef(): RunnerRef = when (this) {
    is Recorded.Legacy -> RunnerRef(SessionRunnerKind.Responses, clientConfigId = null)
    is Recorded.Current -> when (val config = value) {
        is LlmConfig.Responses -> RunnerRef(SessionRunnerKind.Responses, clientConfigId = null)
        is LlmConfig.Gemini -> RunnerRef(SessionRunnerKind.Gemini, clientConfigId = null)
        is LlmConfig.Acp -> RunnerRef(SessionRunnerKind.Acp, clientConfigId = config.clientConfigId)
    }
}

internal fun ResultSet.readLockedDurableAgentRow(): LockedDurableAgent {
    val id = AgentId(getInt(1))
    val parentId = getObject(2, Int::class.javaObjectType)?.let { AgentId(it) }
    val rootId = AgentId(getInt(3))
    val tenantId = TenantId(getString(4))
    val ownerUserId = UserId(getString(5))
    val sessionType = PostgresSessionType.fromWireName(getString(6))
    val name = getString(7)
    val createdAt = getObject(8, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val updatedAt = getObject(9, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val archivedAt = getObject(10, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val revertClock = RevertClock(getLong(11))
    val turnClock = TurnClock(getLong(12))
    val cwd = AgentCwd(getString(13), getString(14))
    val providerConfig = OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, getString(15))
    val durablePhase = DurablePhase.fromWireName(getString(16))
    val hasPendingAsk = getBoolean(17)
    val headCommitIndex = getLong(18)
    val durableVersion = getLong(19)
    val childCount = getLong(20)
    val activityAt = getObject(21, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val identity = AgentIdentity(
        tenantId = tenantId,
        ownerUserId = ownerUserId,
        agentId = id,
        rootAgentId = rootId,
        parentAgentId = parentId,
    )
    val lifecycle = if (identity.isRoot) sessionType.rootLifecycle(archivedAt) else null
    return LockedDurableAgent(
        durable = DurableAgentState(
            identity = identity,
            durableVersion = durableVersion,
            head = TimelineHead(revertClock, headCommitIndex),
            durablePhase = durablePhase,
            hasPendingAsk = hasPendingAsk,
            name = name,
            cwd = cwd,
            runnerRef = providerConfig.toRunnerRef(),
            createdAt = createdAt,
            updatedAt = updatedAt,
            activityAt = activityAt,
            lifecycle = lifecycle,
            childCount = childCount,
        ),
        committedTurnClock = turnClock,
    )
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
        lockAgentRevertClock(agentId) != null

    fun JdbcTransaction.lockAgentRevertClock(agentId: AgentId): Long? =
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
        providerConfig: RecordedLlmConfig,
        sessionName: String? = null,
        owner: UserContext,
        recordProjectionChange: Boolean = true,
    ): AgentId {
        assertNoProjectionLaneLocked("createRoot")
        val nextId = Table.Dual.select(NextAgentIdExpr).single()[NextAgentIdExpr].toInt()
        val encodedProvider = OpenAiJsonCodec.encodeToString(RecordedLlmConfigSerializer, providerConfig)
        val jdbc = connection.connection as Connection
        val inserted = jdbc.prepareStatement(
            """
            INSERT INTO agents (
                agent_id,
                parent_agent_id,
                root_agent_id,
                session_type,
                name,
                tenant_id,
                owner_user_id,
                cwd_environment,
                cwd_path,
                provider_config,
                durable_phase,
                has_pending_ask,
                head_commit_index,
                durable_version,
                child_count,
                activity_at,
                cancelling_handoff_pending
            ) VALUES (
                ?,
                NULL,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?::jsonb,
                ?,
                FALSE,
                0,
                ?,
                0,
                NULL,
                FALSE
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, nextId)
            stmt.setInt(2, nextId)
            stmt.setString(3, PostgresSessionType.Active.wireName)
            stmt.setString(4, sessionName)
            stmt.setString(5, owner.tenantId.value)
            stmt.setString(6, owner.userId.value)
            stmt.setString(7, cwd.environmentId)
            stmt.setString(8, cwd.path)
            stmt.setString(9, encodedProvider)
            stmt.setString(10, DurablePhase.Empty.wireName)
            stmt.setLong(11, InitialDurableVersion)
            stmt.executeUpdate()
        }
        check(inserted == 1) { "Failed to insert root Agent $nextId." }
        val rootId = AgentId(nextId)
        if (recordProjectionChange) {
            val initialDurable = DurableAgentState(
                identity = AgentIdentity(
                    tenantId = owner.tenantId,
                    ownerUserId = owner.userId,
                    agentId = rootId,
                    rootAgentId = rootId,
                    parentAgentId = null,
                ),
                durableVersion = InitialDurableVersion,
                head = TimelineHead(RevertClock(0L), 0L),
                durablePhase = DurablePhase.Empty,
                hasPendingAsk = false,
                name = sessionName,
                cwd = cwd,
                runnerRef = providerConfig.toRunnerRef(),
                createdAt = null,
                updatedAt = null,
                activityAt = null,
                lifecycle = SessionLifecycle.Active,
                childCount = 0L,
            )
            currentProjectionChangesOrNull()?.recordAgentUpsert(
                identity = initialDurable.identity,
                previousIndexFacts = null,
                durable = initialDurable,
                committedTurnClock = TurnClock(0L),
            )
        }
        hintCatalogAfterCommit(CatalogHintKeys.rootLifecycle(rootId, 'd', 'a'))
        return rootId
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
        assertNoProjectionLaneLocked("renameAgent")
        lockAgentAccess(agentId, AgentAction.Configure) ?: throw AgentNotFound()
        lockSingleAgentInTree(agentId) ?: throw AgentNotFound()
        updateLockedName(agentId, name)
    }

    fun JdbcTransaction.renameRoot(rootAgentId: AgentId, name: String) {
        assertNoProjectionLaneLocked("renameRoot")
        lockAgentAccess(rootAgentId, AgentAction.Configure) ?: throw SessionNotFound()
        if (lockSingleAgentInTree(rootAgentId)?.isRoot != true) throw SessionNotFound()
        updateLockedName(rootAgentId, name)
    }

    private fun JdbcTransaction.updateLockedName(agentId: AgentId, name: String) {
        val before = readLockedDurableAgent(agentId) ?: error("Missing Agent $agentId.")
        val next = advanceDurableStateOrThrow(before.durable, before.durable.copy(name = name)) ?: return
        val jdbc = connection.connection as Connection
        val updated = jdbc.prepareStatement(
            """
            UPDATE agents
            SET name = ?, durable_version = ?
            WHERE agent_id = ? AND durable_version = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setLong(2, next.durableVersion)
            stmt.setInt(3, agentId.value)
            stmt.setLong(4, before.durable.durableVersion)
            stmt.executeUpdate()
        }
        check(updated == 1) { "Missing Agent $agentId or durable_version drifted while locked." }
        currentProjectionChangesOrNull()?.recordAgentUpsert(
            identity = next.identity,
            previousIndexFacts = before.durable.toIndexFacts(),
            durable = next,
            committedTurnClock = before.committedTurnClock,
        )
        hintCatalogAfterCommit(CatalogHintKeys.agentName(agentId))
    }

    fun JdbcTransaction.setDefaultRootName(
        rootAgentId: AgentId,
        name: String,
        expectedRevertClock: RevertClock,
    ): Boolean {
        assertNoProjectionLaneLocked("setDefaultRootName")
        lockAgentAccess(rootAgentId, AgentAction.Personal) ?: return false
        acquireSessionTreeSharedLock(rootAgentId)
        if (!lockAgent(rootAgentId)) return false
        val before = readLockedDurableAgent(rootAgentId) ?: return false
        if (!before.durable.identity.isRoot) return false
        if (before.durable.head.revertClock != expectedRevertClock) return false
        if (!before.durable.name.isNullOrBlank()) return false
        val next = advanceDurableStateOrThrow(before.durable, before.durable.copy(name = name)) ?: return false
        val jdbc = connection.connection as Connection
        val updated = jdbc.prepareStatement(
            """
            UPDATE agents
            SET name = ?, durable_version = ?
            WHERE agent_id = ?
              AND parent_agent_id IS NULL
              AND revert_clock = ?
              AND durable_version = ?
              AND (name IS NULL OR btrim(name, ?) = '')
            """.trimIndent(),
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setLong(2, next.durableVersion)
            stmt.setInt(3, rootAgentId.value)
            stmt.setLong(4, expectedRevertClock.value)
            stmt.setLong(5, before.durable.durableVersion)
            stmt.setString(6, KotlinWhitespaceChars)
            stmt.executeUpdate() != 0
        }
        if (!updated) return false
        currentProjectionChangesOrNull()?.recordAgentUpsert(
            identity = next.identity,
            previousIndexFacts = before.durable.toIndexFacts(),
            durable = next,
            committedTurnClock = before.committedTurnClock,
        )
        hintCatalogAfterCommit(CatalogHintKeys.agentName(rootAgentId))
        return true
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
        providerConfig: RecordedLlmConfig,
        agentName: String?,
        owner: UserContext,
    ): Pair<StoredAgent, RevertClock> {
        assertNoProjectionLaneLocked("insertChildWithRevertClock")
        val encodedProvider = OpenAiJsonCodec.encodeToString(RecordedLlmConfigSerializer, providerConfig)
        val jdbc = connection.connection as Connection
        val (child, revertClock) = jdbc.prepareStatement(
            """
            INSERT INTO agents (
                parent_agent_id,
                root_agent_id,
                session_type,
                name,
                tenant_id,
                owner_user_id,
                cwd_environment,
                cwd_path,
                provider_config,
                durable_phase,
                has_pending_ask,
                head_commit_index,
                durable_version,
                child_count,
                activity_at,
                cancelling_handoff_pending
            ) VALUES (
                ?,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?,
                ?::jsonb,
                ?,
                FALSE,
                0,
                ?,
                0,
                NULL,
                FALSE
            )
            RETURNING agent_id, parent_agent_id, revert_clock
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, parentAgentId.value)
            stmt.setInt(2, parentRootId.value)
            stmt.setString(3, PostgresSessionType.Subagent.wireName)
            stmt.setString(4, agentName)
            stmt.setString(5, owner.tenantId.value)
            stmt.setString(6, owner.userId.value)
            stmt.setString(7, cwd.environmentId)
            stmt.setString(8, cwd.path)
            stmt.setString(9, encodedProvider)
            stmt.setString(10, DurablePhase.Empty.wireName)
            stmt.setLong(11, InitialDurableVersion)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "INSERT child Agent under $parentAgentId returned no row." }
                val stored = StoredAgent(
                    agentId = AgentId(rs.getInt(1)),
                    rootAgentId = parentRootId,
                    parentAgentId = rs.getObject(2, Int::class.javaObjectType)?.let { AgentId(it) },
                )
                stored to RevertClock(rs.getLong(3))
            }
        }
        hintCatalogAfterCommit(CatalogHintKeys.agentHistory(child.agentId))
        hintCatalogAfterCommit(CatalogHintKeys.agentWorkspace(child.agentId))
        return child to revertClock
    }

    fun JdbcTransaction.archiveRootSession(rootAgentId: AgentId, now: Instant): SessionArchiveResult? {
        assertNoProjectionLaneLocked("archiveRootSession")
        lockAgentAccess(rootAgentId, AgentAction.Control) ?: return null
        acquireSessionTreeSharedLock(rootAgentId)
        val locked = AgentsTable
            .select(AgentsTable.agentId)
            .where { tenantAgent(rootAgentId) and AgentsTable.parentAgentId.isNull() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        check(locked[AgentsTable.agentId] == rootAgentId.value)
        val before = readLockedDurableAgent(rootAgentId) ?: return null
        val beforeLifecycle = before.durable.lifecycle ?: return null
        if (beforeLifecycle == SessionLifecycle.Scheduled) throw SchedulesPreventArchiving()
        if (beforeLifecycle is SessionLifecycle.Archived) {
            return SessionArchiveResult(beforeLifecycle, changed = false)
        }
        // Fail closed with GENERATION_EXHAUSTED before mutating session_type/archived_at.
        advanceDurableStateOrThrow(
            before.durable,
            before.durable.copy(lifecycle = SessionLifecycle.Archived(now.normalizeToPostgresMicros())),
        )
        val storedArchivedAt = archiveActiveRoot(rootAgentId, now) ?: throw SchedulesPreventArchiving()
        val expected = checkNotNull(
            advanceDurableStateOrThrow(
                before.durable,
                before.durable.copy(lifecycle = SessionLifecycle.Archived(storedArchivedAt)),
            ),
        )
        val after = ensureDurableVersionAfterLifecycleUpdate(rootAgentId, before.durable.durableVersion, expected.durableVersion)
        currentProjectionChangesOrNull()?.recordAgentUpsert(
            identity = expected.identity,
            previousIndexFacts = before.durable.toIndexFacts(),
            durable = after.durable,
            committedTurnClock = after.committedTurnClock,
        )
        return SessionArchiveResult(SessionLifecycle.Archived(storedArchivedAt), changed = true)
    }

    fun JdbcTransaction.unarchiveRootSession(rootAgentId: AgentId): SessionArchiveResult? {
        assertNoProjectionLaneLocked("unarchiveRootSession")
        lockAgentAccess(rootAgentId, AgentAction.Control) ?: return null
        // Level 1 -> Level 2 -> Level 3.
        acquireSessionTreeSharedLock(rootAgentId)
        val locked = AgentsTable
            .select(AgentsTable.agentId)
            .where { tenantAgent(rootAgentId) and AgentsTable.parentAgentId.isNull() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?: return null
        check(locked[AgentsTable.agentId] == rootAgentId.value)
        val before = readLockedDurableAgent(rootAgentId) ?: return null
        val beforeLifecycle = before.durable.lifecycle ?: return null
        if (beforeLifecycle !is SessionLifecycle.Archived) {
            return SessionArchiveResult(beforeLifecycle, changed = false)
        }
        val expected = checkNotNull(
            advanceDurableStateOrThrow(
                before.durable,
                before.durable.copy(lifecycle = SessionLifecycle.Active),
            ),
        )
        check(unarchiveAgentIfArchived(rootAgentId))
        val after = ensureDurableVersionAfterLifecycleUpdate(rootAgentId, before.durable.durableVersion, expected.durableVersion)
        currentProjectionChangesOrNull()?.recordAgentUpsert(
            identity = expected.identity,
            previousIndexFacts = before.durable.toIndexFacts(),
            durable = after.durable,
            committedTurnClock = after.committedTurnClock,
        )
        return SessionArchiveResult(SessionLifecycle.Active, changed = true)
    }

    internal fun JdbcTransaction.readLockedDurableAgent(agentId: AgentId): LockedDurableAgent? {
        val jdbc = connection.connection as Connection
        return jdbc.prepareStatement(
            """
            SELECT agent_id,
                   parent_agent_id,
                   root_agent_id,
                   tenant_id,
                   owner_user_id,
                   session_type,
                   name,
                   created_at,
                   updated_at,
                   archived_at,
                   revert_clock,
                   turn_clock,
                   cwd_environment,
                   cwd_path,
                   provider_config::text,
                   durable_phase,
                   has_pending_ask,
                   head_commit_index,
                   durable_version,
                   child_count,
                   activity_at
            FROM agents
            WHERE agent_id = ? AND tenant_id = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.setString(2, originalAgentCaller().tenantId.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.readLockedDurableAgentRow() else null
            }
        }
    }

    private fun JdbcTransaction.ensureDurableVersionAfterLifecycleUpdate(
        rootAgentId: AgentId,
        previousVersion: Long,
        expectedVersion: Long,
    ): LockedDurableAgent {
        val current = readLockedDurableAgent(rootAgentId)
            ?: error("Missing root Agent $rootAgentId after lifecycle update.")
        if (current.durable.durableVersion == expectedVersion) return current
        check(current.durable.durableVersion == previousVersion) {
            "Unexpected durable_version ${current.durable.durableVersion} on root Agent $rootAgentId (expected $previousVersion or $expectedVersion)."
        }
        val jdbc = connection.connection as Connection
        val updated = jdbc.prepareStatement(
            """
            UPDATE agents
            SET durable_version = ?
            WHERE agent_id = ? AND durable_version = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, expectedVersion)
            stmt.setInt(2, rootAgentId.value)
            stmt.setLong(3, previousVersion)
            stmt.executeUpdate()
        }
        check(updated == 1) { "Failed to advance durable_version on root Agent $rootAgentId." }
        return current.copy(durable = current.durable.copy(durableVersion = expectedVersion))
    }

}

private fun ResultRow.toStoredAgent(rootId: AgentId): StoredAgent = StoredAgent(
    agentId = AgentId(this[AgentsTable.agentId]),
    rootAgentId = rootId,
    parentAgentId = this[AgentsTable.parentAgentId]?.let(::AgentId),
)
