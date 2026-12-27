package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.terminal.TerminalReason
import io.github.stream29.kodex.terminal.TerminalRejected
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.agentstorage.postgres.tenantAgent
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalCommandLifecycle
import io.github.stream29.kodex.terminal.*
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

/** Called after claiming the dispatch ticket and before sending the command to the environment. */
public suspend fun PostgresDatabase.bindTerminalEvent(ref: EnvironmentTerminalRef, environmentId: String) {
    val caller = originalAgentCaller()
    val creator = ref.parseAgentAddressOrNull()?.agentId?.let(::AgentId)
    fun unavailable(): Nothing = throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
    if (creator == null && !ref.value.startsWith("cli:")) unavailable()
    suspendTransaction {
        val owner = ResourceOwner.User(caller.userId, caller.tenantId)
        requireResourceWrite(caller, owner) { unavailable() }
        if (creator != null && activeAgentOwner(creator) != caller) unavailable()
        if (!isEnvironmentBindingAvailable(owner, environmentId)) unavailable()
        if (!bindExitSource(ref, environmentId, caller.tenantId, verifiedExit = false)) unavailable()
    }
}

// A verified exit can recreate a collected reservation. Never reassign an address to another
// tenant or environment, or attach provenance to a legacy occurrence that lacks it.
private fun JdbcTransaction.bindExitSource(
    ref: EnvironmentTerminalRef,
    environmentId: String,
    tenant: TenantId,
    verifiedExit: Boolean,
): Boolean =
    (connection.connection as Connection).prepareStatement(
        """INSERT INTO pending_events AS p(event_id, tenant_id, terminal_environment_id)
           SELECT source.* FROM (VALUES (?::text, ?::text, ?::text)) AS source(id, tenant, environment)
           WHERE ? OR EXISTS (SELECT 1 FROM pending_events r
                              WHERE r.event_id = source.id AND r.tenant_id = source.tenant)
           ON CONFLICT (event_id) DO UPDATE
           SET terminal_environment_id = excluded.terminal_environment_id, updated_at = statement_timestamp()
           WHERE p.tenant_id = excluded.tenant_id AND (p.payload IS NULL OR ?) AND (
               p.terminal_environment_id = excluded.terminal_environment_id OR
               (p.terminal_environment_id IS NULL AND p.payload IS NULL)
           )""",
    ).use { stmt ->
        stmt.setString(1, DynamicEventId.Exited(ref).encode())
        stmt.setString(2, tenant.value)
        stmt.setString(3, environmentId)
        // CLI dispatch must match the reservation created by allocateTerminalRef.
        stmt.setBoolean(4, verifiedExit || ref.parseAgentAddressOrNull() != null)
        stmt.setBoolean(5, verifiedExit)
        stmt.executeUpdate() == 1
    }

public class PostgresTerminalEvents(
    private val database: PostgresDatabase,
    private val waits: PostgresEventWaits,
) : TerminalEventPort {
    override suspend fun allocateRef(host: AgentCliHostKey?): AllocatedTerminalRef = try {
        database.suspendTransactionRetryingDrift {
            val creator = host?.let { caller ->
                val user = currentUser()
                if (activeAgentOwner(caller.agentId, lock = true)?.userId != user.userId) {
                    throw AuthRejected(AuthReason.UNAUTHENTICATED)
                }
                val locked = lockSingleAgentInTree(caller.agentId, RowLockMode.NoKeyUpdate)
                    ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
                val row = AgentsTable
                    .select(AgentsTable.cwdEnvironment, AgentsTable.terminalAuthFloor)
                    .where { tenantAgent(caller.agentId) }
                    .singleOrNull()
                    ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
                val callerTerminal = caller.terminalId
                if (callerTerminal != null) {
                    val parsed = if (caller.connectionGeneration == null) callerTerminal.parseAgentAddressOrNull() else null
                    if (parsed == null ||
                        parsed.agentId != caller.agentId.value ||
                        parsed.sequence <= row[AgentsTable.terminalAuthFloor]
                    ) {
                        throw AuthRejected(AuthReason.UNAUTHENTICATED)
                    }
                } else if (row[AgentsTable.cwdEnvironment] != caller.environmentId.value) {
                    throw AuthRejected(AuthReason.UNAUTHENTICATED)
                }
                locked
            }
            AllocatedTerminalRef(allocateTerminalRef(database.agentLocks, database.schema, host?.agentId), creator?.rootAgentId)
        }
    } catch (exhausted: DynamicEventException) {
        if (exhausted.code == DynamicEventErrorCode.GenerationExhausted) {
            throw TerminalRejected.Local(TerminalReason.GENERATION_EXHAUSTED, exhausted.message, exhausted)
        }
        throw exhausted
    }

    override suspend fun awaitExit(ref: EnvironmentTerminalRef, timeoutSeconds: Long): TerminalCommandLifecycle {
        val result = waits.await(listOf(DynamicEventId.Exited(ref)), timeoutSeconds.seconds)
        if (result is EventOutcome.TimedOut) return TerminalCommandLifecycle.Running
        if (result !is EventOutcome.Occurred) throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        val exit = result.decodeBody()
        if (exit == DynamicEventBody.TargetDeleted) throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        check(exit is DynamicEventBody.TerminalExited && exit.terminalId == ref)
        return when (exit.status) {
            StableTerminalExitedEvent.Status.Exited -> TerminalCommandLifecycle.Exited(checkNotNull(exit.exitCode))
            StableTerminalExitedEvent.Status.Killed -> TerminalCommandLifecycle.Killed
            StableTerminalExitedEvent.Status.Disconnected -> TerminalCommandLifecycle.Disconnected
        }
    }

    internal suspend fun publish(event: TerminalOutboxEvent): Boolean {
        val creator = event.ownerAgentId?.let(::AgentId)
        if (event.ref.parseAgentAddressOrNull()?.agentId != event.ownerAgentId) return true
        val payload = DynamicEventRecordPayload(
            ownerAgentId = creator?.takeIf { event.notifyOnExit },
            body = DynamicEventBody.TerminalExited(event.ref, event.name, event.command, event.status, event.exitCode),
        )
        database.suspendTransaction {
            // Redis has already verified the dispatch ticket. A retired environment or agent
            // must not recreate an event after the member deletion transaction.
            val tenant = with(OwnedEnvironments) {
                select(tenantId).where { environmentId eq event.environmentId }.singleOrNull()?.get(tenantId)
            }?.let(::TenantId) ?: return@suspendTransaction
            if (creator != null && activeAgentOwner(creator, lock = true)?.tenantId != tenant) return@suspendTransaction
            if (!bindExitSource(event.ref, event.environmentId, tenant, verifiedExit = true)) return@suspendTransaction
            PostgresEventLedger(this, tenant).emit(
                DynamicEventId.Exited(event.ref).encode(), payload, pgClockTimestamp(),
            )
        }
        // Both a committed insert and a redelivery of the same frozen exit can be ACKed.
        return true
    }
}

public suspend fun PostgresDatabase.terminalAuthFloor(agentId: AgentId): Long? =
    suspendTransaction {
        AgentsTable.select(AgentsTable.terminalAuthFloor)
            .where { tenantAgent(agentId) }
            .singleOrNull()
            ?.get(AgentsTable.terminalAuthFloor)
    }
