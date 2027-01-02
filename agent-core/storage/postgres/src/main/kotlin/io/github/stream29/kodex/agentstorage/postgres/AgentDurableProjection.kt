package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** Initial `agents.durable_version` assigned on agent creation (§1.3, §2.1). */
public const val InitialAgentDurableVersion: Long = 1L

private const val ReadCommittedIsolationGuardSql: String =
    "pg_catalog.current_setting('transaction_isolation') = 'read committed'"

/**
 * Ten-value durable execution phase stored in `agents.durable_phase` (§1.3, §2.1).
 * Matches `agents_durable_phase_check` in `kodex-fresh-core-tables.sql` verbatim without referencing
 * upper-layer `agent-session` models.
 */
public enum class AgentDurablePhase(public val wireName: String) {
    Empty("empty"),
    UserMessage("user_message"),
    AssistantCommentary("assistant_commentary"),
    CompletedSuccess("completed_success"),
    CompletedFailure("completed_failure"),
    CompletedCancelled("completed_cancelled"),
    ToolPending("tool_pending"),
    AwaitPending("await_pending"),
    ToolCompleted("tool_completed"),
    Resuming("resuming");

    public companion object {
        private val byWireName: Map<String, AgentDurablePhase> =
            entries.associateBy(AgentDurablePhase::wireName)

        public fun fromWireName(wireName: String): AgentDurablePhase =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown agents.durable_phase wireName: $wireName")
    }
}

/** Minimal runner kind materialized from `agents.provider_config->>'type'` without credentials or full settings. */
public enum class AgentRunnerBindingKind(public val wireName: String) {
    Responses("responses"),
    Acp("acp"),
    Gemini("gemini_interactions");

    public companion object {
        private val byWireName: Map<String, AgentRunnerBindingKind> =
            entries.associateBy(AgentRunnerBindingKind::wireName)

        public fun fromWireName(wireName: String): AgentRunnerBindingKind =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown agents.provider_config runner type: $wireName")
    }
}

/** Minimal non-sensitive runner reference derived from `agents.provider_config` (§1.3). */
public data class AgentRunnerBindingRef(
    public val kind: AgentRunnerBindingKind,
    public val clientConfigId: String?,
) {
    init {
        require(clientConfigId == null || clientConfigId.isNotBlank()) {
            "AgentRunnerBindingRef.clientConfigId must be null or non-blank."
        }
        if (kind == AgentRunnerBindingKind.Acp) {
            require(clientConfigId != null) {
                "ACP runner binding requires a non-blank clientConfigId."
            }
        } else {
            require(clientConfigId == null) {
                "Only ACP runner binding may carry clientConfigId (got kind=$kind)."
            }
        }
    }
}

/** Immutable ownership and tree identity read from a locked `agents` row (§1.2, §2.1). */
public data class AgentDurableIdentity(
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
) {
    init {
        if (parentAgentId == null) {
            require(rootAgentId == agentId) {
                "Root agent $agentId must self-reference rootAgentId (got $rootAgentId)."
            }
        } else {
            require(parentAgentId != agentId && rootAgentId != agentId) {
                "Subagent $agentId cannot reference itself as parent ($parentAgentId) or root ($rootAgentId)."
            }
        }
    }

    public val isRoot: Boolean
        get() = parentAgentId == null
}

/**
 * Authoritative durable Agent snapshot captured under the `agents` row lock (plane D + independent
 * `committedTurnClock` proof; excludes history bodies, tool payloads, credentials, full settings,
 * and internal `cancelling_handoff_pending`, §1.3, §2.1–2.2).
 */
public data class AgentDurableSnapshot(
    public val identity: AgentDurableIdentity,
    public val durableVersion: Long,
    public val head: TimelineHead,
    public val durablePhase: AgentDurablePhase,
    public val hasPendingAsk: Boolean,
    public val name: String?,
    public val cwd: AgentCwd,
    public val runnerRef: AgentRunnerBindingRef,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val activityAt: Instant?,
    public val lifecycle: SessionLifecycle?,
    public val childCount: Long,
    public val committedTurnClock: TurnClock,
) {
    init {
        require(durableVersion >= InitialAgentDurableVersion) {
            "durableVersion must be >= $InitialAgentDurableVersion (got $durableVersion)."
        }
        require(identity.isRoot == (lifecycle != null)) {
            if (identity.isRoot) {
                "Root agent ${identity.agentId} requires a non-null lifecycle."
            } else {
                "Subagent ${identity.agentId} must have lifecycle == null."
            }
        }
        require(childCount >= 0L) {
            "childCount must be non-negative (got $childCount)."
        }
        if (head.headIndex == 0L) {
            require(durablePhase == AgentDurablePhase.Empty) {
                "Empty history (headIndex == 0) requires durablePhase == Empty (got $durablePhase)."
            }
            require(!hasPendingAsk) {
                "Empty history (headIndex == 0) cannot have hasPendingAsk == true."
            }
            require(activityAt == null) {
                "Empty history (headIndex == 0) must have activityAt == null."
            }
        }
    }

    /**
     * Compares all outward durable plane D facts while intentionally ignoring [durableVersion] and
     * the orthogonal [committedTurnClock] proof (§1.3).
     */
    public fun hasSameDurableFacts(other: AgentDurableSnapshot): Boolean =
        identity == other.identity &&
            head == other.head &&
            durablePhase == other.durablePhase &&
            hasPendingAsk == other.hasPendingAsk &&
            name == other.name &&
            cwd == other.cwd &&
            runnerRef == other.runnerRef &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt &&
            activityAt == other.activityAt &&
            lifecycle == other.lifecycle &&
            childCount == other.childCount
}

/**
 * Transactional durable projection delta emitted from `:agent-core-storage-postgres` to an upper-layer
 * same-connection projection journal sink (`:agent-session-postgres`) without introducing any reverse
 * dependency on `agent-session` (§2.2, §2.3).
 */
public sealed interface AgentProjectionDelta {
    public val identity: AgentDurableIdentity

    /**
     * Durable plane D changed (or was newly created with `before == null` and `durableVersion == 1`).
     * Carries the pre-transaction [before] snapshot (captured under business locks for previous index
     * contribution derivation), the final persisted [after] snapshot, and the transaction's committed
     * [committedTurnClock] proof.
     */
    public data class Upsert(
        public val before: AgentDurableSnapshot?,
        public val after: AgentDurableSnapshot,
        public val committedTurnClock: TurnClock,
    ) : AgentProjectionDelta {
        init {
            if (before != null) {
                require(before.identity == after.identity) {
                    "AgentProjectionDelta.Upsert identity drift: ${before.identity} vs ${after.identity}."
                }
                require(after.durableVersion == before.durableVersion + 1L) {
                    "AgentProjectionDelta.Upsert must advance durableVersion by exactly 1 " +
                        "(before=${before.durableVersion}, after=${after.durableVersion})."
                }
            } else {
                require(after.durableVersion == InitialAgentDurableVersion) {
                    "Initial AgentProjectionDelta.Upsert must carry durableVersion=$InitialAgentDurableVersion " +
                        "(got ${after.durableVersion})."
                }
            }
        }

        public override val identity: AgentDurableIdentity
            get() = after.identity
    }

    /**
     * Pure PostgreSQL turn-clock issuance without any outward plane D change; never bumps
     * `agents.durable_version` (§1.3, §2.2).
     */
    public data class TurnBindingChanged(
        public override val identity: AgentDurableIdentity,
        public val committedTurnClock: TurnClock,
    ) : AgentProjectionDelta {
        init {
            require(committedTurnClock.value > 0L) {
                "TurnBindingChanged.committedTurnClock must be positive (got ${committedTurnClock.value})."
            }
        }
    }
}

/**
 * Same-connection write-side injection point bridging `:agent-core-storage-postgres` mutations to the
 * upper-layer transactional projection journal collector (`ProjectionTransactionChanges` +
 * `appendProjectionBatch` in `:agent-session-postgres`, §2.3).
 *
 * Contract:
 * - Invoked strictly at the end of the caller's active PostgreSQL transaction (after all upstream
 *   business, `pending_events`, `pg_wakeup_outbox`, and `scheduled_jobs` writes finish) on the exact
 *   same [tx] / [connection].
 * - Implementations must never open an independent transaction, commit or roll back [connection],
 *   acquire upstream business locks, silently drop [delta], or retain [connection] after returning.
 */
public fun interface AgentProjectionWriteSink {
    public fun recordAndFlushInTransaction(
        tx: JdbcTransaction,
        connection: Connection,
        delta: AgentProjectionDelta,
    )
}

private val ReadLockedAgentDurableSnapshotSql: String = """
    SELECT
        tenant_id,
        owner_user_id,
        agent_id,
        root_agent_id,
        parent_agent_id,
        session_type,
        name,
        cwd_environment,
        cwd_path,
        provider_config->>'type' AS runner_kind,
        CASE WHEN provider_config->>'type' = 'acp' THEN provider_config->>'clientConfigId' ELSE NULL END AS acp_client_config_id,
        created_at,
        updated_at,
        archived_at,
        revert_clock,
        turn_clock,
        durable_phase,
        has_pending_ask,
        head_commit_index,
        durable_version,
        child_count,
        activity_at
    FROM agents
    WHERE agent_id = ?
""".trimIndent()

private val DeriveAgentDurableSnapshotSql: String = """
    SELECT
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.session_type,
        a.name,
        a.cwd_environment,
        a.cwd_path,
        a.provider_config->>'type' AS runner_kind,
        CASE WHEN a.provider_config->>'type' = 'acp' THEN a.provider_config->>'clientConfigId' ELSE NULL END AS acp_client_config_id,
        a.created_at,
        a.updated_at,
        a.archived_at,
        a.revert_clock,
        a.turn_clock,
        ${durablePhaseFromPositionSql("h")} AS durable_phase,
        ${pendingAskSql("a.agent_id")} AS has_pending_ask,
        COALESCE(latest_head.commit_index, 0::bigint) AS head_commit_index,
        a.durable_version,
        a.child_count,
        latest_head.created_at AS activity_at
    FROM agents a
    LEFT JOIN LATERAL agent_history_position(a.agent_id, 9223372036854775807) h ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.commit_index, c.created_at
        FROM agent_commits c
        WHERE c.agent_id = a.agent_id
        ORDER BY c.commit_index DESC, c.part_index DESC
        LIMIT 1
    ) latest_head ON TRUE
    WHERE a.agent_id = ?
      AND $ReadCommittedIsolationGuardSql
""".trimIndent()

private val UpdateAgentDurableColumnsSql: String = """
    UPDATE agents
    SET durable_phase = ?,
        has_pending_ask = ?,
        head_commit_index = ?,
        activity_at = ?,
        durable_version = ?
    WHERE agent_id = ?
      AND durable_version = ?
      AND $ReadCommittedIsolationGuardSql
""".trimIndent()

/** Captures the pre-mutation durable snapshot of an already-locked `agents` row inside [this] transaction. */
public fun JdbcTransaction.captureAgentDurableSnapshot(agentId: AgentId): AgentDurableSnapshot =
    (connection.connection as Connection).captureAgentDurableSnapshot(agentId)

/** Captures the pre-mutation durable snapshot of an already-locked `agents` row on [this] JDBC connection. */
public fun Connection.captureAgentDurableSnapshot(agentId: AgentId): AgentDurableSnapshot =
    prepareStatement(ReadLockedAgentDurableSnapshotSql).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "Missing locked Agent $agentId for durable snapshot capture." }
            rs.readAgentDurableSnapshot()
        }
    }

/**
 * Updates `agents.created_at` (only for `commitIndex == 1`) and `agents.updated_at` in a v34-clean
 * `READ COMMITTED` transaction without writing the retired `catalog_frontier` column.
 */
public fun JdbcTransaction.touchAgentTimestampsV34InTx(
    agentId: AgentId,
    commitIndex: Long,
    timestamp: Instant,
) {
    val jdbc = connection.connection as Connection
    val createdClause = if (commitIndex == 1L) "created_at = ?,\n        " else ""
    val updated = jdbc.prepareStatement(
        """
        UPDATE agents
        SET ${createdClause}updated_at = ?
        WHERE agent_id = ? AND $ReadCommittedIsolationGuardSql
        """.trimIndent(),
    ).use { stmt ->
        val ts = timestamp.toJavaInstant().atOffset(ZoneOffset.UTC)
        var nextParam = 1
        if (commitIndex == 1L) stmt.setObject(nextParam++, ts)
        stmt.setObject(nextParam++, ts)
        stmt.setInt(nextParam, agentId.value)
        stmt.executeUpdate()
    }
    check(updated == 1) { "Missing Agent $agentId or transaction isolation is not READ COMMITTED." }
}

/**
 * Rebuilds execution binding and business timestamps (`created_at`, `updated_at`) from retained
 * history after a revert or fork without writing the retired `catalog_frontier` column.
 * Caller settles `durable_phase`, `has_pending_ask`, `head_commit_index`, `activity_at`, and
 * `durable_version` once via [settleAgentDurableProjectionInTx].
 */
public fun JdbcTransaction.recomputeAgentExecutionV34InTx(
    agentId: AgentId,
    isRoot: Boolean,
) {
    val id = agentId.value
    val decodedSettings = latestAgentSettings(id)

    fun boundaryTimestamp(order: SortOrder): Instant? = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { AgentCommitsTable.agentId eq id }
        .orderBy(AgentCommitsTable.commitIndex to order, AgentCommitsTable.partIndex to order)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    val createdAt = boundaryTimestamp(SortOrder.ASC)
    val updatedAt = boundaryTimestamp(SortOrder.DESC)
    val updated = if (decodedSettings != null) {
        updateAgentExecutionBindingInTx(
            agentId = id,
            settings = decodedSettings,
            timestamps = createdAt to updatedAt,
            requireReadCommitted = true,
        )
    } else {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            UPDATE agents
            SET created_at = ?,
                updated_at = ?
            WHERE agent_id = ? AND $ReadCommittedIsolationGuardSql
            """.trimIndent(),
        ).use { stmt ->
            if (createdAt != null) stmt.setObject(1, createdAt.toJavaInstant().atOffset(ZoneOffset.UTC))
            else stmt.setNull(1, Types.TIMESTAMP_WITH_TIMEZONE)
            if (updatedAt != null) stmt.setObject(2, updatedAt.toJavaInstant().atOffset(ZoneOffset.UTC))
            else stmt.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE)
            stmt.setInt(3, id)
            stmt.executeUpdate()
        }
    }
    check(updated == 1) {
        "Missing ${if (isRoot) "root Agent" else "Subagent"} $agentId or transaction isolation is not READ COMMITTED."
    }
}

/**
 * Recomputes the final ten-value `durable_phase`, `has_pending_ask`, `head_commit_index`, and
 * `activity_at` on the already-locked `agents` row, advances `durable_version` at most once when
 * outward plane D facts changed (failing with [DynamicEventErrorCode.GenerationExhausted] at
 * [Long.MAX_VALUE] without wrapping), and returns the net [AgentProjectionDelta] (or `null` when
 * neither D nor `committedTurnClock` changed).
 *
 * When [initialCreation] is `true`, [before] must be `null`, `durable_version` stays at
 * [InitialAgentDurableVersion] (`1L`), and an initial [AgentProjectionDelta.Upsert] is returned.
 */
public fun JdbcTransaction.settleAgentDurableProjectionInTx(
    agentId: AgentId,
    before: AgentDurableSnapshot?,
    initialCreation: Boolean = false,
): AgentProjectionDelta? {
    if (initialCreation) {
        require(before == null) {
            "initialCreation=true requires before == null for Agent $agentId."
        }
    } else {
        requireNotNull(before) {
            "Non-creation durable projection settlement requires a pre-mutation snapshot for Agent $agentId."
        }
        require(before.identity.agentId == agentId) {
            "Pre-mutation snapshot agentId (${before.identity.agentId}) does not match $agentId."
        }
    }

    val jdbc = connection.connection as Connection
    val candidate = jdbc.deriveAgentDurableSnapshot(agentId)
    if (initialCreation) {
        check(candidate.durableVersion == InitialAgentDurableVersion) {
            "Newly created Agent $agentId must carry durable_version=$InitialAgentDurableVersion " +
                "(found ${candidate.durableVersion})."
        }
        jdbc.writeAgentDurableColumns(
            agentId = agentId,
            durablePhase = candidate.durablePhase,
            hasPendingAsk = candidate.hasPendingAsk,
            headCommitIndex = candidate.head.headIndex,
            activityAt = candidate.activityAt,
            expectedDurableVersion = InitialAgentDurableVersion,
            nextDurableVersion = InitialAgentDurableVersion,
        )
        return AgentProjectionDelta.Upsert(
            before = null,
            after = candidate,
            committedTurnClock = candidate.committedTurnClock,
        )
    }

    val previous = checkNotNull(before)
    check(candidate.identity == previous.identity) {
        "Immutable AgentIdentity drifted during transaction for $agentId: ${previous.identity} -> ${candidate.identity}."
    }
    check(candidate.durableVersion == previous.durableVersion) {
        "Agent $agentId durable_version changed prematurely inside transaction: " +
            "${previous.durableVersion} -> ${candidate.durableVersion}."
    }
    check(candidate.committedTurnClock.value >= previous.committedTurnClock.value) {
        "Agent $agentId committedTurnClock regressed inside transaction: " +
            "${previous.committedTurnClock} -> ${candidate.committedTurnClock}."
    }

    if (previous.hasSameDurableFacts(candidate)) {
        return if (candidate.committedTurnClock.value > previous.committedTurnClock.value) {
            AgentProjectionDelta.TurnBindingChanged(
                identity = previous.identity,
                committedTurnClock = candidate.committedTurnClock,
            )
        } else {
            null
        }
    }

    if (previous.durableVersion == Long.MAX_VALUE) {
        throw DynamicEventException(
            DynamicEventErrorCode.GenerationExhausted,
            "Agent $agentId durable_version is exhausted.",
        )
    }
    val nextVersion = previous.durableVersion + 1L
    jdbc.writeAgentDurableColumns(
        agentId = agentId,
        durablePhase = candidate.durablePhase,
        hasPendingAsk = candidate.hasPendingAsk,
        headCommitIndex = candidate.head.headIndex,
        activityAt = candidate.activityAt,
        expectedDurableVersion = previous.durableVersion,
        nextDurableVersion = nextVersion,
    )
    return AgentProjectionDelta.Upsert(
        before = previous,
        after = candidate.copy(durableVersion = nextVersion),
        committedTurnClock = candidate.committedTurnClock,
    )
}

/**
 * Settles the final durable projection on `agents` and, whenever a real [AgentProjectionDelta] was
 * produced, dispatches it on the exact same [JdbcTransaction] / [Connection] through the bound
 * [AgentProjectionWriteSink] (failing closed if no sink is bound; never downgrading to a no-op).
 */
public fun JdbcTransaction.settleAndDispatchAgentProjectionInTx(
    database: PostgresDatabase,
    agentId: AgentId,
    before: AgentDurableSnapshot?,
    initialCreation: Boolean = false,
    explicitSink: AgentProjectionWriteSink? = null,
): AgentProjectionDelta? {
    val delta = settleAgentDurableProjectionInTx(
        agentId = agentId,
        before = before,
        initialCreation = initialCreation,
    ) ?: return null
    val sink = PostgresAgentTransactions.requireProjectionWriteSink(database, explicitSink)
    sink.recordAndFlushInTransaction(
        tx = this,
        connection = connection.connection as Connection,
        delta = delta,
    )
    return delta
}

private fun Connection.deriveAgentDurableSnapshot(agentId: AgentId): AgentDurableSnapshot =
    prepareStatement(DeriveAgentDurableSnapshotSql).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            check(rs.next()) {
                "Missing Agent $agentId or transaction isolation is not READ COMMITTED during durable projection derivation."
            }
            rs.readAgentDurableSnapshot()
        }
    }

private fun Connection.writeAgentDurableColumns(
    agentId: AgentId,
    durablePhase: AgentDurablePhase,
    hasPendingAsk: Boolean,
    headCommitIndex: Long,
    activityAt: Instant?,
    expectedDurableVersion: Long,
    nextDurableVersion: Long,
) {
    val updated = prepareStatement(UpdateAgentDurableColumnsSql).use { stmt ->
        stmt.setString(1, durablePhase.wireName)
        stmt.setBoolean(2, hasPendingAsk)
        stmt.setLong(3, headCommitIndex)
        if (activityAt != null) {
            stmt.setObject(4, activityAt.toJavaInstant().atOffset(ZoneOffset.UTC))
        } else {
            stmt.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
        }
        stmt.setLong(5, nextDurableVersion)
        stmt.setInt(6, agentId.value)
        stmt.setLong(7, expectedDurableVersion)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Failed to persist durable projection for Agent $agentId at durable_version=$expectedDurableVersion " +
            "(updated=$updated; requires READ COMMITTED and locked agent row)."
    }
}

private fun ResultSet.readAgentDurableSnapshot(): AgentDurableSnapshot {
    val tenantId = TenantId(checkNotNull(getString(1)) { "agents.tenant_id returned NULL." })
    val ownerUserId = UserId(checkNotNull(getString(2)) { "agents.owner_user_id returned NULL." })
    val rawAgentId = getInt(3)
    check(!wasNull()) { "agents.agent_id returned NULL." }
    val agentId = AgentId(rawAgentId)
    val rawRootAgentId = getInt(4)
    check(!wasNull()) { "agents.root_agent_id returned NULL for $agentId." }
    val rootAgentId = AgentId(rawRootAgentId)
    val rawParentId = getInt(5)
    val parentAgentId = if (wasNull()) null else AgentId(rawParentId)
    val sessionTypeWire = checkNotNull(getString(6)) { "agents.session_type returned NULL for $agentId." }
    val sessionType = AgentSessionType.fromWireName(sessionTypeWire)
    val name = getString(7)?.takeIf(String::isNotBlank)
    val cwdEnvironment = checkNotNull(getString(8)) { "agents.cwd_environment returned NULL for $agentId." }
    val cwdPath = checkNotNull(getString(9)) { "agents.cwd_path returned NULL for $agentId." }
    val runnerKindWire = checkNotNull(getString(10)) { "agents.provider_config->>'type' returned NULL for $agentId." }
    val runnerKind = AgentRunnerBindingKind.fromWireName(runnerKindWire)
    val clientConfigId = getString(11)
    val createdAt = getObject(12, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val updatedAt = getObject(13, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val archivedAt = getObject(14, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val rawRevertClock = getLong(15)
    check(!wasNull()) { "agents.revert_clock returned NULL for $agentId." }
    val revertClock = RevertClock(rawRevertClock)
    val rawTurnClock = getLong(16)
    check(!wasNull()) { "agents.turn_clock returned NULL for $agentId." }
    val turnClock = TurnClock(rawTurnClock)
    val phaseWire = checkNotNull(getString(17)) { "Derived or stored durable_phase returned NULL for $agentId." }
    val durablePhase = AgentDurablePhase.fromWireName(phaseWire)
    val hasPendingAsk = getBoolean(18)
    check(!wasNull()) { "has_pending_ask returned NULL for $agentId." }
    val headCommitIndex = getLong(19)
    check(!wasNull()) { "head_commit_index returned NULL for $agentId." }
    val durableVersion = getLong(20)
    check(!wasNull()) { "durable_version returned NULL for $agentId." }
    val childCount = getLong(21)
    check(!wasNull()) { "child_count returned NULL for $agentId." }
    val activityAt = getObject(22, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

    val identity = AgentDurableIdentity(
        tenantId = tenantId,
        ownerUserId = ownerUserId,
        agentId = agentId,
        rootAgentId = rootAgentId,
        parentAgentId = parentAgentId,
    )
    val lifecycle = if (sessionType == AgentSessionType.Subagent) {
        check(!identity.isRoot && archivedAt == null) {
            "Subagent session_type inconsistent with identity=$identity, archivedAt=$archivedAt."
        }
        null
    } else {
        check(identity.isRoot) {
            "Root session_type=$sessionType inconsistent with subagent identity=$identity."
        }
        sessionType.rootLifecycle(archivedAt)
    }
    return AgentDurableSnapshot(
        identity = identity,
        durableVersion = durableVersion,
        head = TimelineHead(revertClock, headCommitIndex),
        durablePhase = durablePhase,
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = AgentCwd(cwdEnvironment, cwdPath),
        runnerRef = AgentRunnerBindingRef(kind = runnerKind, clientConfigId = clientConfigId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = lifecycle,
        childCount = childCount,
        committedTurnClock = turnClock,
    )
}
