package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.*
import kotlin.time.Duration.Companion.seconds

public class PostgresTerminalEvents(
    private val database: PostgresDatabase,
    private val waits: PostgresEventWaits,
) : TerminalEventPort {
    override suspend fun allocateRef(owner: AgentId?): AllocatedTerminalRef =
        database.suspendTransactionRetryingDrift {
            val creator = owner?.let {
                lockSingleAgentInTree(it, RowLockMode.NoKeyUpdate) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
            }
            AllocatedTerminalRef(allocateTerminalRef(database.agentLocks, database.schema, owner), creator?.rootAgentId)
        }

    override suspend fun awaitExit(ref: EnvironmentTerminalRef, timeoutSeconds: Long): TerminalLifecycle {
        val result = waits.await(listOf(DynamicEventId.Exited(ref)), timeoutSeconds.seconds)
        if (result is EventOutcome.TimedOut) return TerminalLifecycle.Running
        if (result !is EventOutcome.Occurred) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        val exit = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), result.payloadJson).body
        check(exit is DynamicEventBody.TerminalExited && exit.terminalId == ref)
        return when (exit.status) {
            StableTerminalExitedEvent.Status.Exited -> TerminalLifecycle.Exited(checkNotNull(exit.exitCode))
            StableTerminalExitedEvent.Status.Killed -> TerminalLifecycle.Killed
            StableTerminalExitedEvent.Status.Disconnected ->
                rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Terminal ${ref.value} disconnected; exit status is unknown.")
        }
    }

    override suspend fun publish(event: TerminalOutboxEvent): Boolean {
        val creator = event.ownerAgentId?.let(::AgentId)
        val payload = DynamicEventRecordPayload(
            ownerAgentId = creator?.takeIf { event.notifyOnExit },
            authScope = DynamicEventAuthScope(
                rootAgentId = event.rootAgentId?.let(::AgentId), agentId = creator, environmentId = event.environmentId,
            ),
            body = DynamicEventBody.TerminalExited(event.ref, event.name, event.command, event.status, event.exitCode),
        )
        database.suspendTransaction {
            PostgresEventLedger(this, database.schema).emit(DynamicEventId.Exited(event.ref).encode(), payload, pgClockTimestamp())
        }
        // Both a committed insert and a redelivery of the same frozen exit can be ACKed.
        return true
    }
}
