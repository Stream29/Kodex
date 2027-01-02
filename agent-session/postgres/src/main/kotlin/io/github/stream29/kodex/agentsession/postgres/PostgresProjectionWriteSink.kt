package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.AgentDurableIdentity
import io.github.stream29.kodex.agentstorage.postgres.AgentDurablePhase
import io.github.stream29.kodex.agentstorage.postgres.AgentDurableSnapshot
import io.github.stream29.kodex.agentstorage.postgres.AgentProjectionDelta
import io.github.stream29.kodex.agentstorage.postgres.AgentProjectionWriteSink
import io.github.stream29.kodex.agentstorage.postgres.AgentRunnerBindingKind
import io.github.stream29.kodex.agentstorage.postgres.AgentRunnerBindingRef
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentTransactions
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.toIndexFacts
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

/**
 * Production singleton implementation of [AgentProjectionWriteSink] bridging `:agent-core-storage-postgres`
 * durable mutations (`AgentProjectionDelta`) into `:agent-session-postgres` transactional projection
 * journaling ([ProjectionTransactionChanges] -> `projection_lane` -> `projection_change`) on the exact
 * same [JdbcTransaction] and JDBC [Connection] (§1.3, §2.2–2.3, U06).
 *
 * Transactional and lock-order invariants:
 * - Never opens a new transaction, never commits or rolls back [Connection], never falls back to
 *   legacy catalog projections, and never silently drops a delta.
 * - Converts [AgentProjectionDelta] strongly into [ProjectionChange.AgentUpsert] (deriving minimal
 *   pre-change `AgentIndexFacts` from the lock-captured `before` snapshot) or
 *   [ProjectionChange.TurnBindingChanged] without copying history bodies, credentials, or full settings.
 * - When the enclosing transaction already opened [withProjectionChanges], records into that active
 *   collector (`currentProjectionChangesOrNull`) and defers the single `projection_lane` flush to the
 *   enclosing transaction tail. If the transaction already flushed its lanes, recording fails closed.
 * - When no enclosing collector exists (standalone storage transaction), executes a single
 *   [JdbcTransaction.withProjectionChanges] scope on [tx] so `projection_lane` / `projection_change`
 *   flush exactly once before `COMMIT` and any subsequent post-lane write in [tx] fails closed.
 */
public object PostgresProjectionWriteSink : AgentProjectionWriteSink {
    /**
     * Binds this singleton sink to [database] via [PostgresAgentTransactions.bindProjectionWriteSink].
     * Rejects duplicate bindings and returns an [AutoCloseable] handle for clean teardown.
     */
    public fun bindTo(database: PostgresDatabase): AutoCloseable =
        PostgresAgentTransactions.bindProjectionWriteSink(database, this)

    /** Strongly converts a lower-layer [AgentProjectionDelta] into its closed [ProjectionChange]. */
    public fun toProjectionChange(delta: AgentProjectionDelta): ProjectionChange =
        delta.toProjectionChange()

    public override fun recordAndFlushInTransaction(
        tx: JdbcTransaction,
        connection: Connection,
        delta: AgentProjectionDelta,
    ) {
        val txConnection = tx.connection.connection as? Connection
        check(txConnection === connection) {
            "PostgresProjectionWriteSink requires the exact JDBC Connection backing the active JdbcTransaction."
        }
        check(!connection.isClosed) {
            "Cannot dispatch AgentProjectionDelta on a closed PostgreSQL Connection."
        }
        check(!connection.isReadOnly) {
            "Cannot dispatch AgentProjectionDelta on a read-only PostgreSQL Connection."
        }
        check(!connection.autoCommit) {
            "AgentProjectionDelta must be dispatched inside an active PostgreSQL transaction (autoCommit=false)."
        }
        val change = delta.toProjectionChange()
        val txCollector = tx.currentProjectionChangesOrNull()
        val connCollector = connection.currentProjectionChangesOrNull()
        if (txCollector != null && connCollector != null) {
            check(txCollector === connCollector) {
                "Conflicting ProjectionTransactionChanges collectors bound to JdbcTransaction and Connection."
            }
        }
        val activeCollector = txCollector ?: connCollector
        if (activeCollector != null) {
            activeCollector.record(change)
        } else {
            tx.withProjectionChanges { collector ->
                collector.record(change)
            }
        }
    }
}

/** Strongly converts a ten-value storage [AgentDurablePhase] into [DurablePhase]. */
public fun AgentDurablePhase.toDurablePhase(): DurablePhase = when (this) {
    AgentDurablePhase.Empty -> DurablePhase.Empty
    AgentDurablePhase.UserMessage -> DurablePhase.UserMessage
    AgentDurablePhase.AssistantCommentary -> DurablePhase.AssistantCommentary
    AgentDurablePhase.CompletedSuccess -> DurablePhase.CompletedSuccess
    AgentDurablePhase.CompletedFailure -> DurablePhase.CompletedFailure
    AgentDurablePhase.CompletedCancelled -> DurablePhase.CompletedCancelled
    AgentDurablePhase.ToolPending -> DurablePhase.ToolPending
    AgentDurablePhase.AwaitPending -> DurablePhase.AwaitPending
    AgentDurablePhase.ToolCompleted -> DurablePhase.ToolCompleted
    AgentDurablePhase.Resuming -> DurablePhase.Resuming
}

/** Strongly converts a storage [AgentRunnerBindingKind] into [SessionRunnerKind]. */
public fun AgentRunnerBindingKind.toSessionRunnerKind(): SessionRunnerKind = when (this) {
    AgentRunnerBindingKind.Responses -> SessionRunnerKind.Responses
    AgentRunnerBindingKind.Acp -> SessionRunnerKind.Acp
    AgentRunnerBindingKind.Gemini -> SessionRunnerKind.Gemini
}

/** Strongly converts a minimal storage [AgentRunnerBindingRef] into [RunnerRef]. */
public fun AgentRunnerBindingRef.toRunnerRef(): RunnerRef = RunnerRef(
    kind = kind.toSessionRunnerKind(),
    clientConfigId = clientConfigId,
)

/** Strongly converts an immutable storage [AgentDurableIdentity] into [AgentIdentity]. */
public fun AgentDurableIdentity.toAgentIdentity(): AgentIdentity = AgentIdentity(
    tenantId = tenantId,
    ownerUserId = ownerUserId,
    agentId = agentId,
    rootAgentId = rootAgentId,
    parentAgentId = parentAgentId,
)

/** Strongly converts a locked storage [AgentDurableSnapshot] into [DurableAgentState] (plane D). */
public fun AgentDurableSnapshot.toDurableAgentState(): DurableAgentState = DurableAgentState(
    identity = identity.toAgentIdentity(),
    durableVersion = durableVersion,
    head = head,
    durablePhase = durablePhase.toDurablePhase(),
    hasPendingAsk = hasPendingAsk,
    name = name,
    cwd = cwd,
    runnerRef = runnerRef.toRunnerRef(),
    createdAt = createdAt,
    updatedAt = updatedAt,
    activityAt = activityAt,
    lifecycle = lifecycle,
    childCount = childCount,
)

/**
 * Strongly converts an [AgentProjectionDelta] into a closed [ProjectionChange]:
 * - [AgentProjectionDelta.Upsert] -> [ProjectionChange.AgentUpsert] carrying minimal pre-change
 *   `AgentIndexFacts` derived from `before` (`null` on initial creation), authoritative `after`
 *   [DurableAgentState], and the transaction's independent `committedTurnClock` proof.
 * - [AgentProjectionDelta.TurnBindingChanged] -> [ProjectionChange.TurnBindingChanged] without
 *   bumping durable version.
 */
public fun AgentProjectionDelta.toProjectionChange(): ProjectionChange = when (this) {
    is AgentProjectionDelta.Upsert -> {
        val durableAfter = after.toDurableAgentState()
        val previousIndexFacts = before?.toDurableAgentState()?.toIndexFacts()
        ProjectionChange.AgentUpsert(
            identity = durableAfter.identity,
            previousIndexFacts = previousIndexFacts,
            durable = durableAfter,
            committedTurnClock = committedTurnClock,
        )
    }
    is AgentProjectionDelta.TurnBindingChanged -> ProjectionChange.TurnBindingChanged(
        identity = identity.toAgentIdentity(),
        committedTurnClock = committedTurnClock,
    )
}
