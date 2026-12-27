package io.github.stream29.kodex.cli.server.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val logger = KotlinLogging.logger {}

private fun AskUserEntry.answerOutput(): CliResult.Text =
    cliJson(RequestUserInputResponse.serializer(), answer?.response ?: rejectBusiness(BusinessErrorCode.ASK_UNAVAILABLE))

public fun CliHandlers.registerCliAskWaitCommands(asks: AskOperations): Unit {
    createAskAndWait.register { args ->
        val target = agentOrDefaultTarget(args)
        if (host != null && target != host.agentId) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        waitStream(cancelOnDrain = true) {
            currentCoroutineContext().ensureActive()
            // Once admission starts, obtain the address even if the socket closes during commit.
            val created = withContext(NonCancellable) {
                asks.createSynchronousAsk(target, parsed)
            }
            val entry = try {
                currentCoroutineContext().ensureActive()
                asks.awaitAskUserAnswer(target, created.askId, created.revertClock)
            } catch (failure: Throwable) {
                try {
                    created.disconnect()
                } catch (cleanup: Throwable) {
                    logger.warn(forLog(cleanup)) {
                        "Failed to withdraw synchronous ask ${target.value}:${created.askId.value} at revert clock ${created.revertClock.value}."
                    }
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
            entry.answerOutput()
        }
    }
    command(CliCommandId.AskWait) { args ->
        val address = args.requireParsed<ParsedStaticArgs.Ask>().address
        val target = args.requiredAgentId()
        val ask = AskId(address.local)
        waitStream {
            asks.awaitAskUserAnswer(target, ask).answerOutput()
        }
    }
}
