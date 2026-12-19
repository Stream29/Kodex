package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.tool.requestuserinput.AskWaits
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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

public fun CliHandlers.registerCliAskWaitCommands(
    asks: AskWaits, waits: CliEventWaits,
    globalOutcome: suspend (suspend () -> CliResult.Stream) -> CliResult.Stream,
): Unit {
    createAskAndWait = { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        if (args.option("--json") != null && args.hasFile) cliUsage("--json and --file are mutually exclusive.")
        if (args.option("--json") == null && !args.hasFile) cliUsage("Specify --json or --file.")
        if (host != null && target != host.agentId) {
            rejectBusiness(
                BusinessErrorCode.FORBIDDEN,
                "An Agent may only create questions for itself; users may only target a root Agent.",
            )
        }
        if (waits.draining.isCompleted) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        waitRequest {
            withContext(NonCancellable) {
                val created = asks.create(target, parsed, waitPrincipal, invocationId)
                waits.attached(created.awaitRecord, created.ticket, ask = true)
            }
        }
    }
    command(CliCommandId.AskWait) { args ->
        args.operands(1)
        val (target, ask) = parseAskAddress(args.operand(0, "ask-id"))
        waitRequest {
            globalOutcome {
                waits.external(asks.observe(target, ask, askObserverPrincipal, homeEventReader), ask = true)
            }
        }
    }
}
