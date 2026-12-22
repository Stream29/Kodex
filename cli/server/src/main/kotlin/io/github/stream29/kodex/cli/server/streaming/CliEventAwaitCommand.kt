package io.github.stream29.kodex.cli.server.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.scheduler.contract.*
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

private val logger = KotlinLogging.logger {}

/** Start work only when the HTTP writer collects the stream, so cancellation always reaches its finally. */
internal fun waitStream(block: suspend () -> CliResult.Text): CliResult.Stream = CliResult.Stream(flow {
    val result = try {
        block()
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        cliBusinessFailure(when (failure) {
            is BusinessRejected -> failure.code
            is AgentOperationRejected -> failure.code
            is AskUserUnavailable -> BusinessErrorCode.ASK_UNAVAILABLE
            is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
            is RevertClockMismatchException -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
            is DynamicEventException -> BusinessErrorCode.valueOf(failure.code.wireCode)
            else -> {
                logger.warn(failure) { "Wait service unavailable" }
                BusinessErrorCode.UNAVAILABLE
            }
        })
    }
    emit(if (result.exitCode == 0) CliStreamFrame.TerminalResult(result.body, "", 0)
        else CliStreamFrame.TerminalResult("", result.body, result.exitCode))
})

private fun EventOutcome.cliOutput(): CliResult.Text {
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), this).jsonObject
    if (this !is EventOutcome.Occurred) return cliJson(encoded)
    return cliJson(JsonObject(encoded - "payload_json" + ("payload" to CliJson.parseToJsonElement(payloadJson))))
}

public fun CliHandlers.registerCliEventAwaitCommand(
    database: EventDatabase,
    turns: TurnStore,
    isAcpRunner: suspend (AgentId) -> Boolean,
    awaitExternal: suspend (List<DynamicEventId>, Duration?) -> EventOutcome,
): Unit {
    command(CliCommandId.EventAwait) { args ->
        val ids = args.values("--event")
        val targets = ids.map { parseDynamicEventIdOrNull(it) ?: rejectBusiness(BusinessErrorCode.INVALID_EVENT_ID) }
        if (ids.distinct().size != ids.size) cliUsage("Specify each --event ID only once.")
        val timeout = args.option("--timeout")?.toLong()?.seconds
        val agent = host?.takeIf { it.terminalId == null }?.agentId
        if (agent == null || !isAcpRunner(agent)) {
            if (ids.isEmpty()) cliUsage("External event await requires at least one --event ID.")
            waitStream { awaitExternal(targets, timeout).cliOutput() }
        } else {
            if (timeout == null) cliUsage("Managed ACP event await requires --timeout SEC.")
            waitStream { database.awaitPrompt(turns, agent, ids, timeout) }
        }
    }
}

private fun PendingEvent.toOccurredOrNull(): EventOutcome.Occurred? = payload?.let { fact ->
    EventOutcome.Occurred(
        eventId,
        deadline?.minus(DefaultOccurredEventRetention),
        DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), fact),
        fact.ownerAgentId,
    )
}

private suspend fun EventDatabase.awaitPrompt(
    turns: TurnStore, agent: AgentId, ids: List<String>, timeout: Duration,
): CliResult.Text {
    val active = turns.getTurnState(agent) as? TurnState.Active ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
    val turn = active.turnClock ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
    if (active.promptSeq == 0L || active.phase is TurnPhase.Cancelling) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
    var job: Pair<JobRef<AwaitTimeoutJobPayload>, Version>? = null
    val registered = mutableListOf<String>()
    try {
        val immediate = withContext(NonCancellable) {
            suspendTransactionRetryingDrift {
                val host = agentLocks.lockSingleAgentInTree(this, agent) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
                if (host.turnClock != turn) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                val ledger = PostgresEventLedger(this, schema)
                registered.clear()
                val inputOrder = ids.withIndex().associate { (index, id) -> id to index }
                val preExisting = HashSet<String>()
                for (id in ids) {
                    val snapshot = ledger.read(id) ?: continue
                    snapshot.toOccurredOrNull()?.let { return@suspendTransactionRetryingDrift it }
                    if (agent in snapshot.listeners) preExisting.add(id)
                }
                var bestHit: Pair<Int, EventOutcome.Occurred>? = null
                for (id in ids.sortedWith(CollateCComparator)) {
                    val index = inputOrder.getValue(id)
                    if (bestHit == null) {
                        val occurred = ledger.listen(id, agent)
                        if (occurred == null) {
                            if (id !in preExisting) registered.add(id)
                        } else {
                            bestHit = index to checkNotNull(occurred.toOccurredOrNull())
                        }
                    } else if (index < bestHit.first) {
                        val occurred = ledger.read(id)?.toOccurredOrNull()
                        if (occurred != null) {
                            bestHit = index to occurred
                        }
                    }
                }
                if (bestHit != null) {
                    for (previous in registered) ledger.unlisten(previous, agent)
                    registered.clear()
                    return@suspendTransactionRetryingDrift bestHit.second
                }
                val anchor = AwaitTimeoutAnchor.Acp(host.revertClock.value, turn.value, active.promptSeq, ids)
                val payload = AwaitTimeoutJobPayload(agent, anchor)
                val ref = JobRef(AwaitTimeoutJob, AwaitTimeoutJob.key(payload))
                job = withJobs {
                    val write = upsert(AwaitTimeoutJob, payload, ScheduleSpec.OneShot(now + timeout), Guard.Missing)
                    if (write !is Mutation.Written) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                    ref to write.version
                }
                null
            }
        }
        if (immediate != null) return immediate.cliOutput()
        // The worker, not this SSE client, delivers a newly occurred fact or timeout to the next prompt.
        turns.subscribeTurnState(agent).first {
            it !is TurnState.Active || it.leaseId != active.leaseId || it.promptSeq != active.promptSeq ||
                it.phase is TurnPhase.Cancelling
        }
        return CliResult.Text("")
    } finally {
        job?.let { (ref, version) ->
            withContext(NonCancellable) {
                try {
                    suspendTransaction {
                        val ledger = PostgresEventLedger(this, schema)
                        for (id in registered.sortedWith(CollateCComparator)) ledger.unlisten(id, agent)
                        withJobs { cancel(ref, version) }
                    }
                } catch (failure: Exception) {
                    logger.warn(failure) { "Could not release event listeners for Agent $agent" }
                }
            }
        }
    }
}
