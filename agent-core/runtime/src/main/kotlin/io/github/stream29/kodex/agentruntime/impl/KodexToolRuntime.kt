package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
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
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.BoundPendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TerminalAwaitTransition
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolDispatchPermit
import io.github.stream29.kodex.tool.contract.ToolDispatchResult
import io.github.stream29.kodex.tool.contract.ToolDispatchTarget
import io.github.stream29.kodex.tool.contract.ToolName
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

private class YieldToControl : CancellationException("Control selected before tool dispatch.")

/** Survives a control yield, but not completion, loss of the batch, or a new lease. */
private class WorkspaceToolPermit(
    private val workspace: TurnWorkspace,
    private val mount: WorkspaceMount,
    val frontier: MainTrackFrontier,
    val pending: PendingToolCall,
    private val checkControl: suspend () -> Unit,
) : ToolDispatchPermit {
    private class Unsent(val generation: Long, val completion: AgentCommit.CompletedTool)
    private var unsent: Unsent? = null
    private var selected: ToolDispatchTarget? = null

    fun requireOriginalMount() = workspace.checkMount(mount)

    private suspend fun ready() {
        checkControl()
        currentCoroutineContext().ensureActive()
        requireOriginalMount()
    }

    private fun notSent(id: String, owner: WorkspaceOwner?, reason: String): String {
        val name = owner?.displayName?.takeIf { it.isNotBlank() }
        val label = if (name != null) "'$name' ($id)" else "'$id' (display name unavailable)"
        return "FAILED_NOT_DISPATCHED: Environment $label: $reason; command was NOT dispatched and no side effects occurred."
    }

    suspend fun beforeTerminal(id: String): String? {
        val owner = workspace.select(mount, id, workspace.lookup(mount, id), checkControl = checkControl)
        ready()
        return if (owner != null && owner.generation == null) notSent(id, owner, "no active connection") else null
    }

    override suspend fun dispatch(
        target: ToolDispatchTarget,
        revalidate: suspend () -> Boolean,
        failure: (String) -> AgentCommit.CompletedTool,
        attempt: suspend (Long?) -> ToolDispatchResult,
    ): AgentCommit.CompletedTool {
        val original = selected ?: target.also { selected = it }
        val id = original.environmentId
        requireOriginalMount()
        if (target.channelIdentity !== mount.channelIdentity) {
            throw RecoverableTurnInterruptionException("Tool gateway no longer belongs to the original mount.")
        }
        if (target != original) {
            val owner = workspace.lookup(mount, id)
            ready()
            return failure(notSent(id, owner, "original target or path changed"))
        }
        suspend fun authorized(owner: WorkspaceOwner?): AgentCommit.CompletedTool? {
            val sameTarget = revalidate()
            ready()
            return if (sameTarget) null else failure(notSent(id, owner, "original target or path changed"))
        }
        if (unsent == null) {
            val owner = workspace.select(mount, id, workspace.lookup(mount, id), checkControl = checkControl)
            authorized(owner)?.let { return it }
            val generation = owner?.generation
            if (owner != null && generation == null) return failure(notSent(id, owner, "no active connection"))
            val first = attempt(generation)
            if (!first.offlineBeforeDispatch || generation == null) return first.completion
            // The operation (including any file transfer slot) has returned. Store this before
            // checking controls so that a rejected Revert cannot authorize a second first attempt.
            unsent = Unsent(generation, first.completion)
        }
        val prior = checkNotNull(unsent)
        val replacement = workspace.replacement(mount, id, prior.generation, checkControl)
        authorized(replacement)?.let { return it }
        val nextGeneration = replacement?.generation ?: return prior.completion
        return attempt(nextGeneration).completion
    }
}

/**
 * Dispatches pending local tools against a static borrowed [tools] catalog.
 */
internal class KodexToolRuntime(
    private val host: TurnOwner,
    tools: List<Tool>,
    private val spawnTerminalClient: SpawnTerminalClient,
    private val clock: Clock,
    private val logger: KLogger,
    private val completeToolCall: suspend (AgentCommit.CompletedTool) -> Long,
    private val bindPendingSpawnTerminal: suspend (MainTrackFrontier, PendingSpawnTerminal, String) -> BoundPendingSpawnTerminal,
    private val replacePendingWithTerminalAwait: suspend (PendingSpawnTerminal, Instant, Long) -> TerminalAwaitTransition,
    private val hasActionableControl: suspend (MainTrackFrontier, PendingToolCall) -> Boolean,
    private val workspace: TurnWorkspace?,
    private val origin: MainTrackFrontier,
    originalBatch: List<PendingRecord>,
) {
    private val toolsByName: Map<ToolName, Tool> = ToolRouting.index(tools)
    private fun List<PendingRecord>.ordinary() = filterIsInstance<PendingToolCall>().filterNot { it is PendingAwaitRecord }
    private val authorized = originalBatch.ordinary()
    private var consumed = 0
    private var expected: MainTrackFrontier? = origin
    private var permit: WorkspaceToolPermit? = null

    suspend fun handlePendingTools(): ToolDispatchOutcome = try {
        drainBatch()
    } catch (_: YieldToControl) {
        currentCoroutineContext().ensureActive()
        host.requireActiveTurn()
        ToolDispatchOutcome.YieldedForControl
    }

    private suspend fun drainBatch(): ToolDispatchOutcome {
        while (true) {
            host.requireActiveTurn()
            val frontier = recoveryOperation { host.currentFrontier() }
            if (frontier.revertClock != origin.revertClock || frontier.turnClock != origin.turnClock ||
                (expected != null && expected != frontier)
            ) throw RecoverableTurnInterruptionException("Pending batch changed before dispatch.")
            val position = recoveryOperation { host.storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex) }
            val remaining = position.pending.ordinary()
            if (remaining != authorized.subList(consumed, authorized.size)) {
                throw RecoverableTurnInterruptionException("Pending calls no longer match the authorized batch.")
            }
            val nextOrdinary = remaining.firstOrNull() ?: return ToolDispatchOutcome.BatchCompleted
            if (position.state !is AgentState.ToolPending) {
                throw RecoverableTurnInterruptionException("Tool batch is no longer dispatchable.")
            }
            suspend fun checkControl() {
                if (recoveryOperation { hasActionableControl(frontier, nextOrdinary) }) throw YieldToControl()
                if (recoveryOperation { host.currentFrontier() } != frontier) {
                    throw RecoverableTurnInterruptionException("Tool frontier changed before dispatch.")
                }
            }
            expected = frontier
            permit?.let {
                if (it.frontier != frontier || it.pending != nextOrdinary) {
                    throw RecoverableTurnInterruptionException("Pending tool changed after yielding.")
                }
                it.requireOriginalMount()
            }
            checkControl()
            host.requireActiveTurn()
            val needsWorkspace = nextOrdinary is PendingPatch || nextOrdinary is PendingReadMedia ||
                (nextOrdinary is PendingSpawnTerminal && nextOrdinary.terminalId == null)
            if (permit == null && workspace != null && needsWorkspace) {
                permit = workspace.mount()?.let { WorkspaceToolPermit(workspace, it, frontier, nextOrdinary, ::checkControl) }
            }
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
                        spawnTerminal(frontier, nextOrdinary)
                    }
                }

                else -> {
                    val toolName = ToolRouting.requireName(nextOrdinary)
                    logger.tool(toolName.toString(), nextOrdinary.callId).runToolCall {
                        handleToolCall(nextOrdinary) {
                            toolsByName[toolName]?.handle(nextOrdinary, permit)
                                ?: nextOrdinary.toFailedToolEvent("Unsupported tool call: $toolName")
                        }
                    }
                }
            }
            consumed++
            permit = null
            expected = null
        }
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private suspend fun KLogger.spawnTerminal(frontier: MainTrackFrontier, pending: PendingSpawnTerminal) {
        val args = pending.arguments
        if (pending.terminalId == null) {
            permit?.let { grant ->
                val cwd = recoveryOperation { host.storage.getSettingsAt(grant.frontier.mainTrackIndex).cwd }
                val rejection = grant.beforeTerminal(cwd.environmentId)
                if (rejection != null) {
                    recoveryOperation { completeToolCall(pending.toFailedToolEvent(rejection)) }
                    return
                }
            }
        }
        val dispatchTicket = pending.dispatchTicket ?: Uuid.random().toString()
        val now = clock.now()
        // Only compute the storage-aligned prepare deadline on the first unbound dispatch before binding.
        val prepareDeadline = if (pending.terminalId == null) {
            val prepareBase = spawnTerminalClient.currentClockNow() ?: now
            prepareBase + 60.seconds
        } else {
            null
        }
        // Durably bind the terminal address and preparing ticket before dispatch.
        val bound = recoveryOperation { bindPendingSpawnTerminal(frontier, pending, dispatchTicket) }
        val boundPending = bound.updatedPending

        suspend fun complete(result: StableSpawnTerminalResult) {
            completeToolCall(
                StableSpawnTerminal(
                    boundPending.callId,
                    boundPending.itemId,
                    boundPending.arguments,
                    result,
                ),
            )
        }

        if (pending.terminalId != null || bound.commitIndex == null) {
            val current = recoveryOperation { host.currentFrontier() }
            val starts = host.storage.bindingStarts(current, listOf(boundPending))
            recoverBoundPendingSpawnTerminal(
                host = host.Settlement(cleanup = false),
                pending = boundPending,
                spawnTerminalClient = spawnTerminalClient,
                clock = clock,
                startedAt = starts.getValue(boundPending),
                frontier = current,
                complete = ::complete,
            )
            return
        }
        host.requireActiveTurn()
        currentCoroutineContext().ensureActive()
        val start = try {
            spawnTerminalClient.spawnTerminal(args, bound.terminalId, bound.dispatchTicket, prepareDeadline)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            failure.propagateRecoveryFence()
            currentCoroutineContext().ensureActive()
            error(failure) { "Terminal start failed." }
            recoveryOperation { complete(StableSpawnTerminalResult.Failure(openAiFailureSummary(failure))) }
            return
        }
        val immediate = start.immediateResult
        if (immediate != null) {
            recoveryOperation { complete(StableSpawnTerminalResult.Output(immediate)) }
        } else {
            check(args.timeout > 0) { "A zero-timeout terminal start must return an immediate result." }
            // Step 2 (§四.4): Atomically replace PendingSpawnTerminal -> PendingSpawnTerminalAwait + register W/ExpireAwait.
            recoveryOperation { replacePendingWithTerminalAwait(boundPending, clock.now(), args.timeout) }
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
            failure.propagateRecoveryFence()
            currentCoroutineContext().ensureActive()
            executionFailure = failure
            error(failure) { "Tool execution failed." }
            pending.toFailedToolEvent(openAiFailureSummary(failure))
        }
        // State-bound tools may atomically persist their own specialized output.
        val storage = host.storage
        val remainsPending = storage.getPendingToolsAtOrNull(host.currentFrontier().mainTrackIndex)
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
    } catch (yield: YieldToControl) {
        throw yield
    } catch (cancellation: CancellationException) {
        info { "Tool call cancelled." }
        throw cancellation
    } catch (failure: Throwable) {
        error(failure) { "Tool call failed." }
        throw failure
    }
}
