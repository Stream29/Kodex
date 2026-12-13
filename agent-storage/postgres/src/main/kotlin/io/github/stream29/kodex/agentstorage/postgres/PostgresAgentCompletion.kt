package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public data class PostgresAgentCompletion(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val askUsersCancelled: Boolean,
)

/** Locks child before parent; the writer owns the transaction and post-commit publication. */
@OptIn(ExperimentalUuidApi::class)
public fun JdbcTransaction.markAgentCompletedInTransaction(
    agentId: AgentId,
    outcome: AgentCompletionOutcome,
    reason: String?,
    timestamp: Instant = Clock.System.now(),
    callerTerminalId: EnvironmentTerminalRef? = null,
    enqueueSelfCleanup: Boolean = true,
): PostgresAgentCompletion? {
    val jdbc = connection.connection as Connection
    val (parent, existing, revertClock, isAcpRunner) = jdbc.prepareStatement(
        "SELECT parent_agent_id, completion_status, cache_nonce, provider_config FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
    ).use {
        it.setInt(1, agentId.value)
        it.executeQuery().use { rows ->
            if (!rows.next()) return null
            val parent = rows.getInt(1).let { if (rows.wasNull()) null else AgentId(it) }
            val existing = rows.getString(2)?.let(AgentCompletionOutcome::fromWireName)
            val isAcpRunner = existing == null && enqueueSelfCleanup &&
                OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(4)) is AgentProviderConfig.Acp
            CompletionTarget(parent, existing, RevertClock(rows.getLong(3)), isAcpRunner)
        }
    }
    if (existing == null) {
        jdbc.prepareStatement("UPDATE agents SET completion_status = ? WHERE agent_id = ?").use {
            it.setString(1, outcome.wireName)
            it.setInt(2, agentId.value)
            check(it.executeUpdate() == 1)
        }
        if (enqueueSelfCleanup) {
            val pending = (latestSnapshot(agentId.value, AgentCommitType.UnstableSnapshot) as? UnstableSnapshot)
                ?.events.orEmpty()
            val keys = pending.map { it.completionScopeKey() }.distinct().sorted()
            if (callerTerminalId != null || isAcpRunner || keys.isNotEmpty()) {
                val authorization = CompletionAuthorization(keys, tailUnsafe(agentId.value))
                if (keys.isNotEmpty()) {
                    val terminal = callerTerminalId?.takeIf { id ->
                        pending.any { it is PendingSpawnTerminal || it is PendingSpawnTerminalAwait && it.terminalId == id }
                    }
                    putCompletionGuard(agentId, terminal, authorization)
                }
                enqueueCompletionCleanup(agentId, revertClock, callerTerminalId, authorization)
            }
        }
        if (parent != null) {
            val epoch = jdbc.prepareStatement(
                "SELECT cache_nonce, completion_status FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
            ).use {
                it.setInt(1, parent.value)
                it.executeQuery().use { rows ->
                    if (rows.next() && rows.getString(2) == null) RevertClock(rows.getLong(1)) else null
                }
            }
            if (epoch != null) enqueueAgentTurnWakeup(parent, TurnControl.Steer(
                "agent:${agentId.value}:completed:${Uuid.generateV7()}",
                epoch,
                listOf(StableSubagentCompletedEvent(agentId, outcome, reason)),
            ))
        }
    }
    jdbc.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE 'await-timeout:%'").use {
        it.setInt(1, agentId.value)
        it.executeUpdate()
    }
    val cancelled = cancelPendingAskUsersInTransaction(agentId, AskUserCancellationReason.AgentCompleted, timestamp)
    return PostgresAgentCompletion(existing ?: outcome, existing == null, cancelled.isNotEmpty())
}

private data class CompletionTarget(
    val parent: AgentId?,
    val existing: AgentCompletionOutcome?,
    val revertClock: RevertClock,
    val isAcpRunner: Boolean,
)

@Serializable
internal data class CompletionAuthorization(
    @SerialName("allowed_pending_keys") val allowedPendingKeys: List<String>,
    @SerialName("completion_head_index") val completionHeadIndex: Int,
)

internal const val COMPLETION_GUARD_PREFIX = "completion-guard:"

private fun terminalGuardPrefix(agentId: AgentId) = "${COMPLETION_GUARD_PREFIX}term:${agentId.value}:"

private fun guardCommandId(agentId: AgentId, terminalId: EnvironmentTerminalRef?) =
    if (terminalId == null) "${COMPLETION_GUARD_PREFIX}pending:${agentId.value}"
    else "${terminalGuardPrefix(agentId)}${terminalId.value}"

/** Point lookup using the outbox's unique (agent_id, command_id) key. */
public fun JdbcTransaction.hasTerminalCompletionGuard(agentId: AgentId, terminalId: EnvironmentTerminalRef): Boolean {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement("SELECT 1 FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ?").use {
        it.setInt(1, agentId.value)
        it.setString(2, guardCommandId(agentId, terminalId))
        it.executeQuery().use { rows -> rows.next() }
    }
}

/** Reopening revokes nonterminal cleanup but must not erase a self-completing terminal's guard. */
public fun JdbcTransaction.deletePendingCompletionGuard(agentId: AgentId) {
    deleteCompletionGuard(agentId, null)
}

/**
 * Clears `completion_status` if currently set and revokes any nonterminal completion guard
 * inside the caller's JDBC transaction. Returns `true` iff the agent transitioned to open.
 */
public fun Connection.reopenAgentInTransaction(agentId: AgentId): Boolean {
    val reopened = prepareStatement(
        "UPDATE agents SET completion_status = NULL WHERE agent_id = ? AND completion_status IS NOT NULL",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeUpdate() != 0
    }
    if (reopened) {
        prepareStatement(
            "DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ?",
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.setString(2, guardCommandId(agentId, null))
            stmt.executeUpdate()
        }
    }
    return reopened
}

/**
 * Clears `completion_status` if currently set and revokes any nonterminal completion guard
 * inside the caller's transaction. Returns `true` iff the agent transitioned to open.
 */
public fun JdbcTransaction.reopenAgentInTransaction(agentId: AgentId): Boolean =
    (connection.connection as Connection).reopenAgentInTransaction(agentId)

/**
 * Advances a root session's catalog `updated_at` timestamp after an index-only commit
 * (such as `event_subagent_created`) without recomputing frontier projections or clearing
 * `agents.last_error_turn_clock`.
 */
public fun JdbcTransaction.touchSessionCatalogTimestamp(rootAgentId: AgentId, timestamp: Instant) {
    val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
        it[SessionsTable.updatedAt] = timestamp
    }
    check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
}

internal fun JdbcTransaction.deleteCompletionGuard(agentId: AgentId, terminalId: EnvironmentTerminalRef?) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ?").use {
        it.setInt(1, agentId.value)
        it.setString(2, guardCommandId(agentId, terminalId))
        it.executeUpdate()
    }
}

internal fun JdbcTransaction.deleteCompletionGuards(agentId: AgentId) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE '$COMPLETION_GUARD_PREFIX%'").use {
        it.setInt(1, agentId.value)
        it.executeUpdate()
    }
}

internal fun JdbcTransaction.putCompletionGuard(
    agentId: AgentId,
    terminalId: EnvironmentTerminalRef?,
    authorization: CompletionAuthorization,
) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at, deliver_after)
        VALUES (?, ?, ?, statement_timestamp(), statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO UPDATE SET payload_json = EXCLUDED.payload_json
        """.trimIndent(),
    ).use {
        it.setInt(1, agentId.value)
        it.setString(2, guardCommandId(agentId, terminalId))
        it.setString(3, TurnControlJson.encodeToString(CompletionAuthorization.serializer(), authorization))
        it.executeUpdate()
    }
}

internal fun JdbcTransaction.readCompletionGuards(agentId: AgentId): Map<EnvironmentTerminalRef?, CompletionAuthorization> {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        "SELECT command_id, payload_json FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE '$COMPLETION_GUARD_PREFIX%'",
    ).use {
        it.setInt(1, agentId.value)
        it.executeQuery().use { rows ->
            buildMap {
                while (rows.next()) {
                    val commandId = rows.getString(1)
                    val terminalId = if (commandId == guardCommandId(agentId, null)) null
                    else EnvironmentTerminalRef(commandId.removePrefix(terminalGuardPrefix(agentId)))
                    put(terminalId, TurnControlJson.decodeFromString(CompletionAuthorization.serializer(), rows.getString(2)))
                }
            }
        }
    }
}

@OptIn(ExperimentalUuidApi::class)
internal fun JdbcTransaction.enqueueCompletionCleanup(
    agentId: AgentId,
    revertClock: RevertClock,
    terminalId: EnvironmentTerminalRef?,
    authorization: CompletionAuthorization,
) {
    enqueueAgentTurnWakeup(agentId, TurnControl.ClearPending(
        commandId = "complete-clear-pending:${agentId.value}:${Uuid.generateV7()}",
        targetEpoch = revertClock,
        includeAwaits = true,
        completedByTerminalId = terminalId,
        fromCompletion = true,
        allowedPendingKeys = authorization.allowedPendingKeys,
        completionHeadIndex = authorization.completionHeadIndex,
    ))
}

public fun JdbcTransaction.enqueueAgentTurnWakeup(agent: AgentId, command: TurnControl) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use {
        it.setInt(1, agent.value)
        it.setString(2, command.commandId)
        it.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), command))
        it.executeUpdate()
    }
    exec("SELECT pg_notify(?, '')", args = listOf(TextColumnType() to outboxReadyChannel(jdbc.schema)))
}
