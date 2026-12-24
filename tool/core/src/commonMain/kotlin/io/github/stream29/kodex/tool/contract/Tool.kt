package io.github.stream29.kodex.tool.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.openai.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/**
 * Creates a resource-free [Tool] that accepts one concrete pending clean-event
 * shape. [select] keeps the downcast at the contract boundary so tool business
 * logic receives its typed pending model directly and receives the caller's
 * dispatch permit unchanged.
 */
public actual fun <Pending : PendingToolCall> typedTool(
    spec: ToolSpec,
    select: (PendingToolCall) -> Pending?,
    handler: suspend (Pending, ToolDispatchPermit?) -> AgentCommit.CompletedTool,
): Tool =
    object : Tool {
        override val spec: ToolSpec = spec

        override suspend fun handle(
            pending: PendingToolCall,
            permit: ToolDispatchPermit?,
        ): AgentCommit.CompletedTool {
            currentCoroutineContext().ensureActive()
            val typedPending = requireNotNull(select(pending)) {
                "Tool $spec cannot handle pending event ${pending::class.simpleName}."
            }
            return try {
                handler(typedPending, permit).also { currentCoroutineContext().ensureActive() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                throw failure
            }
        }

        override fun close(): Unit = Unit
    }
