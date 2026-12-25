package io.github.stream29.kodex.cli.server.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.EventDatabase
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import kotlin.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

private val logger = KotlinLogging.logger {}

/** Bind the wait to collection by the HTTP writer. */
internal fun CliContext.waitStream(
    cancelOnDrain: Boolean = false,
    block: suspend () -> CliResult.Text,
): CliResult.Stream = CliResult.Stream(
    frames = flow {
        val result = try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val rejection = when (failure) {
                is BusinessRejected -> failure
                is AgentOperationRejected -> BusinessRejected(failure.code, BusinessEffect.NotApplied, message = failure.message)
                is AgentNotActive -> BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
                is BackendStopping -> BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                else -> BusinessRejected(failure.cliDomainBusinessErrorCodeOrNull() ?: run {
                    logger.warn(forLog(failure)) { "Wait service unavailable" }
                    BusinessErrorCode.UNAVAILABLE
                })
            }
            // Only explicit business diagnostics belong in the terminal frame.
            cliBusinessFailure(rejection, describe = { "" })
        }
        emit(if (result.exitCode == 0) CliStreamFrame.TerminalResult(result.body, "", 0)
            else CliStreamFrame.TerminalResult("", result.body, result.exitCode))
    },
    cancelOnDrain = cancelOnDrain,
)

private fun EventOutcome.cliOutput(): CliResult.Text {
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), this).jsonObject
    if (this !is EventOutcome.Occurred) return cliJson(encoded)
    return cliJson(JsonObject(encoded - "payload_json" - "owner_agent_id" + ("payload" to awaitPayloadElement())))
}

public fun CliHandlers.registerCliEventAwaitCommand(
    database: EventDatabase,
    awaitExternal: suspend (List<DynamicEventId>, Duration?) -> EventOutcome,
    awaitManaged: suspend (AgentId, List<DynamicEventId>, Duration, String?) -> EventOutcome?,
): Unit {
    command(CliCommandId.EventAwait) { args ->
        val ids = args.values("--event")
        val targets = ids.map { parseDynamicEventIdOrNull(it) ?: rejectBusiness(BusinessErrorCode.INVALID_EVENT_ID) }
        if (ids.distinct().size != ids.size) cliUsage("Specify each --event ID only once.")
        val timeout = args.requireParsed<ParsedStaticArgs.EventAwait>().timeout
        val managedAgent = host?.takeIf { it.terminalId == null }?.agentId?.takeIf { agent ->
            database.suspendTransaction { database.agentLocks.isAcpRunner(this, agent) }
                ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        }
        if (managedAgent == null) {
            if (ids.isEmpty()) cliUsage("External event await requires at least one --event ID.")
            waitStream { awaitExternal(targets, timeout).cliOutput() }
        } else {
            if (timeout == null) cliUsage("Managed ACP event await requires --timeout SEC.")
            val message = args.option("--message")
            waitStream { awaitManaged(managedAgent, targets, timeout, message)?.cliOutput() ?: CliResult.Text("") }
        }
    }
}
