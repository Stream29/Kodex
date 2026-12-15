package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.BoundPendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.TerminalAwaitTransition
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolName
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.utils.logging.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal enum class ToolDispatchOutcome {
    /** All dispatchable ordinary calls in the current pending batch have been processed. */
    BatchCompleted,

    /** Yielded before dispatching the next ordinary call because an actionable control candidate exists. */
    YieldedForControl,
}

/**
 * Dispatches pending local tools against a static borrowed [tools] catalog.
 */
internal class KodexToolRuntime(
    private val host: ProviderHost,
    tools: List<Tool>,
    private val spawnTerminalClient: SpawnTerminalClient,
    private val clock: Clock,
    private val logger: KLogger,
    private val completeToolCall: suspend (AgentCommit.CompletedTool) -> Int,
    private val bindPendingSpawnTerminal: suspend (PendingSpawnTerminal, String, String, Instant) -> BoundPendingSpawnTerminal,
    private val replacePendingWithTerminalAwait: suspend (PendingSpawnTerminal, Instant, Long) -> TerminalAwaitTransition,
    private val hasActionableControl: suspend () -> Boolean = { false },
) {
    private val toolsByName: Map<ToolName, Tool> = ToolRouting.index(tools)

    suspend fun handlePendingTools(): ToolDispatchOutcome {
        while (true) {
            host.requireActiveTurn()
            val frontier = host.currentFrontier()
            val phase = host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
            if (phase !is AgentState.ToolPending) return ToolDispatchOutcome.BatchCompleted
            val nextOrdinary = phase.events.asSequence()
                .filterIsInstance<PendingToolCall>()
                .firstOrNull { it !is PendingAwaitRecord }
                ?: return ToolDispatchOutcome.BatchCompleted
            if (hasActionableControl()) return ToolDispatchOutcome.YieldedForControl
            host.requireActiveTurn()
            when (nextOrdinary) {
                is PendingInvalidToolCall -> {
                    logger
                        .tool(nextOrdinary.toolName, nextOrdinary.callId)
                        .runToolCall {
                            warn { "Tool call input is invalid." }
                            completeToolCall(nextOrdinary.completedEvent())
                        }
                }

                is PendingSpawnTerminal -> {
                    val toolName = ToolRouting.requireName(nextOrdinary)
                    logger.tool(toolName.toString(), nextOrdinary.callId).runToolCall {
                        spawnTerminal(nextOrdinary)
                    }
                }

                else -> {
                    val toolName = ToolRouting.requireName(nextOrdinary)
                    logger.tool(toolName.toString(), nextOrdinary.callId).runToolCall {
                        handleToolCall(nextOrdinary) {
                            toolsByName[toolName]?.handle(nextOrdinary)
                                ?: nextOrdinary.toFailedToolEvent("Unsupported tool call: $toolName")
                        }
                    }
                }
            }
        }
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private suspend fun KLogger.spawnTerminal(pending: PendingSpawnTerminal) {
        val args = pending.arguments
        val frontier = host.currentFrontier()
        val environmentId = if (frontier.mainTrackIndex >= 0) {
            host.storage.getSettingsAtOrNull(frontier.mainTrackIndex)?.cwd?.environmentId.orEmpty()
        } else {
            ""
        }
        val dispatchTicket = pending.dispatchTicket ?: Uuid.random().toString()
        val now = clock.now()
        // Step 1 (§四.4): Durably allocate terminal_ref_seq UUIDv8 + preparing ticket BEFORE remote/local spawn.
        val prepareDeadline = now + 60.seconds
        val bound = bindPendingSpawnTerminal(pending, dispatchTicket, environmentId, prepareDeadline)
        val boundPending = bound.updatedPending

        suspend fun complete(result: StableSpawnTerminalResult) {
            completeToolCall(
                StableSpawnTerminal(
                    boundPending.callId,
                    boundPending.itemId,
                    args,
                    result,
                ),
            )
        }

        if (pending.terminalId != null || bound.commitIndex == null) {
            when (val recovered = spawnTerminalClient.recoverBoundTerminal(args, bound.terminalId, bound.dispatchTicket)) {
                is BoundTerminalRecoveryResult.Exited -> complete(StableSpawnTerminalResult.Output(recovered.output))
                is BoundTerminalRecoveryResult.UnknownOutcome -> complete(StableSpawnTerminalResult.Failure(recovered.message))
                BoundTerminalRecoveryResult.Running -> if (args.timeout > 0) {
                    replacePendingWithTerminalAwait(boundPending, clock.now(), args.timeout)
                } else {
                    val snapshot = spawnTerminalClient.snapshotTerminal(
                        bound.terminalId, args.maxOutputTokens, now, timedOut = false,
                    )
                    complete(
                        snapshot?.let { StableSpawnTerminalResult.Output(it) }
                            ?: StableSpawnTerminalResult.Failure("Unknown outcome: no snapshot for terminal ${bound.terminalId.value}."),
                    )
                }
            }
            return
        }
        val start = try {
            spawnTerminalClient.spawnTerminal(args, bound.terminalId, bound.dispatchTicket, prepareDeadline)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            error(failure) { "Terminal start failed." }
            complete(StableSpawnTerminalResult.Failure(openAiFailureSummary(failure)))
            return
        }
        val immediate = start.immediateResult
        if (immediate != null) {
            complete(StableSpawnTerminalResult.Output(immediate))
        } else {
            check(args.timeout > 0) { "A zero-timeout terminal start must return an immediate result." }
            // Step 2 (§四.4): Atomically replace PendingSpawnTerminal -> PendingSpawnTerminalAwait + register W/ExpireAwait.
            replacePendingWithTerminalAwait(boundPending, clock.now(), args.timeout)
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
        val storage = host.storage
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
