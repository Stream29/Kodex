package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolName
import io.github.stream29.kodex.utils.logging.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Dispatches pending local tools against a static borrowed [tools] catalog.
 */
internal class KodexToolRuntime(
    private val storage: KodexAgentStorage,
    tools: List<Tool>,
    private val logger: KLogger,
    private val completeToolCall: suspend (AgentCommit.CompletedTool) -> Int,
) {
    private val toolsByName: Map<ToolName, Tool> = ToolRouting.index(tools)

    suspend fun handlePendingTools(pending: AgentState.ToolPending, requireActiveTurn: suspend () -> Unit) {
        for (pendingEvent in pending.events) {
            requireActiveTurn()
            when (pendingEvent) {
                is PendingAwait -> Unit
                is PendingInvalidToolCall -> {
                    logger
                        .tool(pendingEvent.toolName, pendingEvent.callId)
                        .runToolCall {
                            warn { "Tool call input is invalid." }
                            completeToolCall(pendingEvent.completedEvent())
                        }
                }

                is PendingToolCall -> {
                    val toolName = ToolRouting.requireName(pendingEvent)
                    val tool = toolsByName[toolName]
                    val toolLogger = logger.tool(toolName.toString(), pendingEvent.callId)
                    toolLogger.runToolCall {
                        handleToolCall(pendingEvent) {
                            tool?.handle(pendingEvent)
                                ?: pendingEvent.toFailedToolEvent("Unsupported tool call: $toolName")
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private suspend fun KLogger.handleToolCall(
        pending: PendingToolCall,
        operation: suspend () -> AgentCommit.CompletedTool,
    ) {
        var executionFailure: Exception? = null
        val completed = try {
            operation().also { result ->
                currentCoroutineContext().ensureActive()
                // [C8] Exact call-id identity validation prevents a tool from completing another pending call.
                require(result.callId == pending.callId) {
                    "Tool returned mismatched call id: expected ${pending.callId}, got ${result.callId}."
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            executionFailure = failure
            error(failure) { "Tool execution failed." }
            pending.toFailedToolEvent(openAiFailureSummary(failure))
        }
        // State-bound tools may atomically persist their own specialized output.
        val remainsPending = storage.getUnstableAtOrNull(storage.currentMainTrackFrontier().mainTrackIndex)
            ?.contains(pending) == true
        if (remainsPending) {
            try {
                completeToolCall(completed)
            } catch (failure: Throwable) {
                executionFailure?.let { if (it !== failure) failure.addSuppressed(it) }
                throw failure
            }
        }
    }
}

private fun PendingInvalidToolCall.completedEvent(): StableInvalidToolCall =
    StableInvalidToolCall(
        callId = callId,
        itemId = itemId,
        invocation = invocation.toStableInvocation(),
        message = message,
    )

private fun PendingInvalidToolInvocation.toStableInvocation(): InvalidToolInvocation =
    when (this) {
        is PendingInvalidToolInvocation.Function ->
            InvalidToolInvocation.Function(
                name = name,
                namespace = namespace,
                arguments = arguments,
            )

        is PendingInvalidToolInvocation.Custom ->
            InvalidToolInvocation.Custom(
                name = name,
                namespace = namespace,
                input = input,
            )
    }

private suspend fun <Result> KLogger.runToolCall(
    block: suspend KLogger.() -> Result,
): Result {
    info { "Tool call started." }
    return try {
        block().also {
            info { "Tool call completed." }
        }
    } catch (cancellation: CancellationException) {
        info { "Tool call cancelled." }
        throw cancellation
    } catch (failure: Throwable) {
        error(failure) { "Tool call failed." }
        throw failure
    }
}
