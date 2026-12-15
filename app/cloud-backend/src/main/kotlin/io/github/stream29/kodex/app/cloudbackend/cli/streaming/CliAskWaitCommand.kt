package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.app.cloudbackend.cli.core.*
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.rpc.server.BackendAgentService
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

private fun askFailure(reason: String): CliResult.Text = cliBusinessFailure(when (reason) {
    "REVERT_CLOCK_MISMATCH", "REVERTED", "STALE_GENERATION" -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
    "ASK_ALREADY_CANCELLED", "WAITER_DISCONNECTED" -> BusinessErrorCode.ASK_ALREADY_CANCELLED
    else -> BusinessErrorCode.ASK_NOT_FOUND
})

internal fun EventOutcome.askOutput(): CliResult.Text = when (this) {
    is EventOutcome.Occurred -> when (val body = DynamicEventJson.decodeFromString(
        DynamicEventRecordPayload.serializer(), payloadJson,
    ).body) {
        is DynamicEventBody.AskAnswered -> cliJson(RequestUserInputResponse.serializer(), body.response)
        is DynamicEventBody.AskCancelled -> cliBusinessFailure(BusinessErrorCode.ASK_ALREADY_CANCELLED)
        else -> cliBusinessFailure(BusinessErrorCode.INTERNAL)
    }
    is EventOutcome.Retired -> askFailure(reason)
    is EventOutcome.DeliveryFailed -> askFailure(reason)
    is EventOutcome.TimedOut -> cliBusinessFailure(BusinessErrorCode.INTERNAL)
}

internal fun CliHandlers.registerCliAskWaitCommands(
    backend: CliCoreBackend, agent: BackendAgentService, waits: CliEventWaits,
) {
    createAskAndWait = { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        if (waits.draining.isCompleted) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        waitRequest {
            withContext(NonCancellable) {
                val created = agent.createAskUserAndNotify(target) { storage, epoch ->
                    val result = waits.store.createAskUserWithCreatorWait(
                        storage as? PostgresAgentStorage ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE),
                        parsed, waitPrincipal, invocationId ?: UUID.randomUUID().toString(), UUID.randomUUID().toString(), epoch,
                    )
                    result.entry to result
                }
                waits.segment(created.awaitRecord, created.ticket, ask = true)
            }
        }
    }
    command(CliCommandId.AskWait) { args ->
        val raw = args.option("--ask")?.also { args.operands(0) } ?: run {
            args.operands(1)
            args.operand(0, "ask-id")
        }
        val ask = AskId(raw.toIntOrNull()?.takeIf { it > 0 } ?: cliUsage("ask-id must be a positive integer."))
        val target = agentOrDefaultTarget(args)
        waitRequest {
            val (entry, epoch) = backend.readAskUserAtCurrentEpoch(target, ask)
                ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
            val answer = entry.answer?.response
            when {
                answer != null -> cliJson(RequestUserInputResponse.serializer(), answer).stream()
                entry.cancelled != null -> cliBusinessFailure(BusinessErrorCode.ASK_ALREADY_CANCELLED).stream()
                else -> waits.external(waits.store.registerAskObserverWait(
                    askObserverPrincipal, target, ask, epoch, homeEventReader, UUID.randomUUID().toString(),
                ), ask = true)
            }
        }
    }
}
