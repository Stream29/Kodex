package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private fun AskUserEntry.answerOutput(): CliResult.Text =
    cliJson(RequestUserInputResponse.serializer(), answer?.response ?: rejectBusiness(BusinessErrorCode.ASK_UNAVAILABLE))

public fun CliHandlers.registerCliAskWaitCommands(asks: AskOperations): Unit {
    createAskAndWait = { args ->
        args.operands(0)
        val target = agentOrDefaultTarget(args)
        if (host != null && target != host.agentId) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        waitStream {
            // Once admission starts, obtain the address even if the socket closes during commit.
            val (created, epoch) = withContext(NonCancellable) {
                asks.createAskUserWithRevertClock(target, parsed, AskUserDeliveryMode.SynchronousCli)
            }
            try {
                asks.awaitAskUserAnswer(target, created.askId, epoch).answerOutput()
            } finally {
                asks.disconnectSynchronousAsk(target, created.askId, epoch)
            }
        }
    }
    command(CliCommandId.AskWait) { args ->
        args.operands(1)
        val (target, ask) = parseAskAddress(args.operand(0, "ask-id"))
        waitStream {
            val (entry, epoch) = asks.readAskUserAtCurrentEpoch(target, ask) ?: rejectBusiness(BusinessErrorCode.ASK_UNAVAILABLE)
            if (entry.isPending) asks.awaitAskUserAnswer(target, ask, epoch).answerOutput() else entry.answerOutput()
        }
    }
}
