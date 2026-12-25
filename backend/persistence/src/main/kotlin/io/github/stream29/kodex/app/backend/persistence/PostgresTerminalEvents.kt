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
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.*
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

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

    override suspend fun awaitExit(ref: EnvironmentTerminalRef, timeoutSeconds: Long): TerminalLifecycle {
        val result = waits.await(listOf(DynamicEventId.Exited(ref)), timeoutSeconds.seconds)
        if (result is EventOutcome.TimedOut) return TerminalLifecycle.Running
        if (result !is EventOutcome.Occurred) throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        val exit = result.decodeBody()
        if (exit == DynamicEventBody.TargetDeleted) throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        check(exit is DynamicEventBody.TerminalExited && exit.terminalId == ref)
        return when (exit.status) {
            StableTerminalExitedEvent.Status.Exited -> TerminalLifecycle.Exited(checkNotNull(exit.exitCode))
            StableTerminalExitedEvent.Status.Killed -> TerminalLifecycle.Killed
            StableTerminalExitedEvent.Status.Disconnected ->
                throw TerminalRejected.Local(TerminalReason.UNAVAILABLE, "Terminal ${ref.value} disconnected; exit status is unknown.")
        }
    }

    internal suspend fun publish(event: TerminalOutboxEvent): Boolean {
        val creator = event.ownerAgentId?.let(::AgentId)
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
            PostgresEventLedger(this, database.schema, tenant).emit(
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
