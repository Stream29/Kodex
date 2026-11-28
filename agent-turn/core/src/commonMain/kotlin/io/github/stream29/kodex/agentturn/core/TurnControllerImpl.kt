@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnSteeredException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

private val controllerLogger = KotlinLogging.logger {}

public actual fun TurnController(
    turnStore: TurnStore,
    mq: MqBroker?,
    driver: TurnAgentDriver,
    config: TurnControllerConfig,
): TurnController = TurnControllerImpl(
    turnStore = turnStore,
    mq = mq,
    driver = driver,
    config = config,
)

private class ActiveTurnHandleImpl(
    override val agentId: AgentId,
    override val turnId: String,
    override val turnStore: TurnStore,
) : ActiveTurnHandle {
    override suspend fun checkTurn(): TurnState =
        turnStore.checkTurn(agentId, turnId)

    override suspend fun transitionState(
        expectedKind: String?,
        nextState: TurnState,
    ) {
        turnStore.transitionTurnState(agentId, turnId, expectedKind, nextState)
    }

    override suspend fun openStreaming(
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String = turnStore.openStreaming(agentId, turnId, epoch, latestIndex, streamingType)

    override suspend fun appendStreamChunk(
        flowId: String,
        chunk: String,
    ) {
        turnStore.appendStreamChunk(agentId, turnId, flowId, chunk)
    }

    override suspend fun isCancellingOrSteered(): Boolean {
        val state = turnStore.checkTurn(agentId, turnId)
        return state.isCancelling || state is TurnState.RequestLlm.Steered
    }
}

private class TurnControllerImpl(
    private val turnStore: TurnStore,
    private val mq: MqBroker?,
    private val driver: TurnAgentDriver,
    override val config: TurnControllerConfig,
) : TurnController {
    private val agentId: AgentId get() = driver.agentId

    override suspend fun submit(events: List<AgentCommit.Steerable>): String {
        val commandId = newCommandId()
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Steer(
                commandId = commandId,
                targetEpoch = epoch,
                events = events,
            ),
            interruptMode = TurnControlInterruptMode.Steer,
        )
        publishWakeupIfConfigured()
        driveEmbeddedIfNeeded()
        return commandId
    }

    override suspend fun submitAsync(
        events: List<AgentCommit.Steerable>,
        scope: CoroutineScope,
    ): String {
        val commandId = newCommandId()
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Steer(
                commandId = commandId,
                targetEpoch = epoch,
                events = events,
            ),
            interruptMode = TurnControlInterruptMode.Steer,
        )
        publishWakeupIfConfigured()
        launchEmbeddedIfNeeded(scope)
        return commandId
    }

    override suspend fun resume() {
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Resume(
                commandId = newCommandId(),
                targetEpoch = epoch,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        driveEmbeddedIfNeeded()
    }

    override suspend fun resumeAsync(scope: CoroutineScope) {
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Resume(
                commandId = newCommandId(),
                targetEpoch = epoch,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        launchEmbeddedIfNeeded(scope)
    }

    override suspend fun compact() {
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Compact(
                commandId = newCommandId(),
                targetEpoch = epoch,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        driveEmbeddedIfNeeded()
    }

    override suspend fun clearPending() {
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.ClearPending(
                commandId = newCommandId(),
                targetEpoch = epoch,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        driveEmbeddedIfNeeded()
    }

    override suspend fun revertTo(
        expectedEpoch: Long,
        untilExclusive: Int,
        timeoutMs: Long,
    ): TurnControlReply {
        val commandId = newCommandId()
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.RevertTo(
                commandId = commandId,
                targetEpoch = expectedEpoch,
                expectedEpoch = expectedEpoch,
                untilExclusive = untilExclusive,
                replyNeeded = true,
            ),
            interruptMode = TurnControlInterruptMode.Cancel,
        )
        publishWakeupIfConfigured()
        return driveAndAwaitReply(commandId, timeoutMs)
    }

    override suspend fun updateSettings(
        expected: KodexAgentSettings,
        newSettings: KodexAgentSettings,
        timeoutMs: Long,
    ): TurnControlReply {
        val commandId = newCommandId()
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.UpdateSettings(
                commandId = commandId,
                targetEpoch = epoch,
                expectedSettings = expected,
                newSettings = newSettings,
                replyNeeded = true,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        return driveAndAwaitReply(commandId, timeoutMs)
    }

    override suspend fun appendUserMessage(
        commit: StableUserMessage,
        timeoutMs: Long,
    ): TurnControlReply {
        val commandId = newCommandId()
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.AppendUserMessage(
                commandId = commandId,
                targetEpoch = epoch,
                commit = commit,
                replyNeeded = true,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        return driveAndAwaitReply(commandId, timeoutMs)
    }

    override suspend fun completeAwait(
        callId: String,
        reason: String,
    ) {
        val epoch = driver.storage.currentFrontier().epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.CompleteAwait(
                commandId = newCommandId(),
                targetEpoch = epoch,
                callId = callId,
                reason = reason,
            ),
            interruptMode = TurnControlInterruptMode.None,
        )
        publishWakeupIfConfigured()
        driveEmbeddedIfNeeded()
    }

    override suspend fun stop(): Boolean =
        turnStore.signalCancel(agentId)

    override suspend fun driveTurn(): Boolean {
        val initialFrontier = driver.storage.currentFrontier()
        val turnId = newCommandId()
        turnStore.startTurn(
            agentId = agentId,
            turnId = turnId,
            initialState = TurnState.RequestLlm.Streaming(
                epoch = initialFrontier.epoch,
                latestIndex = initialFrontier.latestIndex,
                streamingType = null,
                flowId = null,
            ),
        )

        val handle = ActiveTurnHandleImpl(agentId, turnId, turnStore)
        var released = false
        var wasCancelled = false
        var evictedCause: TurnInvalidException? = null

        try {
            coroutineScope {
                val turnJob = launch {
                    wasCancelled = executeActiveTurn(
                        handle = handle,
                        markReleased = { released = true },
                    )
                }
                val heartbeatJob = launch {
                    while (isActive) {
                        delay(config.heartbeatIntervalMs)
                        try {
                            turnStore.heartbeatTurn(agentId, turnId)
                        } catch (e: TurnInvalidException) {
                            evictedCause = e
                            turnJob.cancel(CancellationException("Turn $turnId evicted", e))
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            controllerLogger.warn(e) { "Heartbeat failed for agent=${agentId.value} turn=$turnId" }
                        }
                    }
                }
                try {
                    turnJob.join()
                } finally {
                    heartbeatJob.cancelAndJoin()
                }
            }
            evictedCause?.let { throw it }
            return wasCancelled
        } finally {
            if (!released) {
                withContext(NonCancellable) {
                    try {
                        turnStore.finishTurn(agentId, turnId, force = true)
                    } catch (_: TurnInvalidException) {
                        // Already evicted or finished.
                    } catch (e: Throwable) {
                        controllerLogger.warn(e) { "Force finishTurn failed for agent=${agentId.value} turn=$turnId" }
                    }
                    republishWakeupIfControlsPending()
                }
            }
        }
    }

    private suspend fun executeActiveTurn(
        handle: ActiveTurnHandle,
        markReleased: () -> Unit,
    ): Boolean {
        var ownedBatchId: String? = null
        var shouldRunLlm = false

        while (true) {
            // 1. Check lease ownership and cooperative cancellation.
            val currentState = turnStore.checkTurn(agentId, handle.turnId)
            if (currentState.isCancelling) {
                driver.onTurnCancelled(handle)
                val cancelSnapshot = driver.inspectState()
                if (cancelSnapshot.hasNonAwaitPending) {
                    driver.clearPendingTools(handle, "user interrupt")
                }
                val handledRevert = tryProcessQueuedRevert(handle)
                try {
                    turnStore.finishTurn(agentId, handle.turnId, force = true)
                } catch (_: TurnInvalidException) {
                    // Already evicted.
                }
                markReleased()
                republishWakeupIfControlsPending()
                return !handledRevert
            }

            // 2. Inspect durable PG snapshot.
            val snapshot = driver.inspectState()

            // Branch A: Non-await pending tool calls exist.
            if (snapshot.hasNonAwaitPending) {
                val activeBatchId = ownedBatchId
                if (activeBatchId != null) {
                    // Respect high-priority head controls before launching our sealed tool batch.
                    val head = turnStore.peekControl(agentId)
                    if (head != null) {
                        when (val cmd = head.control) {
                            is TurnControl.RevertTo -> {
                                executeRevertControl(handle, head, cmd, isHead = true)
                                ownedBatchId = null
                                shouldRunLlm = false
                                continue
                            }

                            is TurnControl.ClearPending -> {
                                driver.clearPendingTools(handle, "clear pending")
                                turnStore.ackControlHead(agentId, head.raw)
                                ownedBatchId = null
                                continue
                            }

                            is TurnControl.Resume -> {
                                driver.clearPendingTools(handle, "tool call cleared on resume")
                                turnStore.ackControlHead(agentId, head.raw)
                                ownedBatchId = null
                                shouldRunLlm = true
                                continue
                            }

                            else -> Unit
                        }
                    }

                    ownedBatchId = null
                    val transitioned = transitionToExecutingTools(handle, currentState, snapshot.frontier)
                    if (!transitioned) {
                        // Cancelled before execution started; loop back so step 1 handles cleanup.
                        continue
                    }

                    val outcome = try {
                        driver.executePendingTools(handle, activeBatchId)
                    } catch (_: TurnCancellingException) {
                        TurnToolStepOutcome.Cancelled
                    }
                    when (outcome) {
                        TurnToolStepOutcome.Cancelled -> continue
                        TurnToolStepOutcome.Completed -> {
                            shouldRunLlm = true
                            continue
                        }
                    }
                } else {
                    // Crash-leftover non-await pending NOT owned by this Turn: NEVER re-execute stale tools!
                    val controls = turnStore.listControls(agentId)
                    if (controls.isEmpty()) {
                        try {
                            turnStore.finishTurn(agentId, handle.turnId, force = false)
                        } catch (_: TurnHasPendingControlsException) {
                            continue
                        }
                        markReleased()
                        return false
                    }

                    var handledControl = false
                    for ((index, envelope) in controls.withIndex()) {
                        val isHead = index == 0
                        when (val cmd = envelope.control) {
                            is TurnControl.RevertTo -> {
                                executeRevertControl(handle, envelope, cmd, isHead = isHead)
                                shouldRunLlm = false
                                handledControl = true
                            }

                            is TurnControl.ClearPending -> {
                                driver.clearPendingTools(handle, "clear pending")
                                ackOrRemoveControl(envelope, isHead = isHead)
                                handledControl = true
                            }

                            is TurnControl.Resume -> {
                                driver.clearPendingTools(handle, "tool call cleared on resume")
                                ackOrRemoveControl(envelope, isHead = isHead)
                                shouldRunLlm = true
                                handledControl = true
                            }

                            is TurnControl.Steer -> {
                                // Keep pending steers in Redis so subscribePendingSteers() remains accurate
                                // while parked on crash-leftover non-await pending tools.
                                continue
                            }

                            is TurnControl.Compact,
                            is TurnControl.UpdateSettings,
                            is TurnControl.AppendUserMessage,
                            is TurnControl.CompleteAwait,
                            -> {
                                ackOrRemoveControl(envelope, isHead = isHead)
                                replyErrorIfNeeded(
                                    cmd = cmd,
                                    errorCode = "pending_tool_calls_exist",
                                    errorMessage = "Pending non-await tool calls exist.",
                                )
                                handledControl = true
                            }
                        }
                        if (handledControl) break
                    }
                    if (handledControl) {
                        continue
                    }

                    // Only TurnControl.Steer entries remain; park cleanly without a tight-loop wakeup.
                    try {
                        turnStore.finishTurn(agentId, handle.turnId, force = true)
                    } catch (_: TurnInvalidException) {
                        // Already evicted.
                    }
                    markReleased()
                    if (hasActionableControlForStalePending()) {
                        publishWakeupIfConfigured()
                    }
                    return false
                }
            }

            // Branch B: Safe point (!snapshot.hasNonAwaitPending).
            val head = turnStore.peekControl(agentId)
            if (head != null) {
                when (val cmd = head.control) {
                    is TurnControl.Steer -> {
                        val consumed = consumeLeadingSteers(handle, currentState, snapshot)
                        if (consumed) {
                            shouldRunLlm = true
                        }
                        continue
                    }

                    is TurnControl.Resume -> {
                        turnStore.ackControlHead(agentId, head.raw)
                        shouldRunLlm = true
                        continue
                    }

                    is TurnControl.Compact -> {
                        val startedCompacting = try {
                            turnStore.transitionTurnState(
                                agentId = agentId,
                                turnId = handle.turnId,
                                expectedKind = null,
                                nextState = TurnState.Compacting.Running(
                                    epoch = snapshot.frontier.epoch,
                                    latestIndex = snapshot.frontier.latestIndex,
                                ),
                            )
                            true
                        } catch (_: TurnCancellingException) {
                            false
                        }
                        if (!startedCompacting) {
                            continue
                        }
                        try {
                            driver.executeCompact(handle)
                            turnStore.ackControlHead(agentId, head.raw)
                        } catch (_: TurnCancellingException) {
                            turnStore.ackControlHead(agentId, head.raw)
                        }
                        continue
                    }

                    is TurnControl.ClearPending -> {
                        if (snapshot.pendingCalls.isNotEmpty()) {
                            try {
                                driver.clearPendingTools(handle, "clear pending")
                            } catch (_: TurnCancellingException) {
                                continue
                            }
                        }
                        turnStore.ackControlHead(agentId, head.raw)
                        continue
                    }

                    is TurnControl.RevertTo -> {
                        executeRevertControl(handle, head, cmd, isHead = true)
                        shouldRunLlm = false
                        continue
                    }

                    is TurnControl.UpdateSettings -> {
                        executeSafePointReplyCommand(head, cmd) {
                            driver.executeUpdateSettings(handle, cmd.expectedSettings, cmd.newSettings)
                        }
                        continue
                    }

                    is TurnControl.AppendUserMessage -> {
                        executeSafePointReplyCommand(head, cmd) {
                            driver.executeAppendUserMessage(handle, cmd.commit)
                        }
                        continue
                    }

                    is TurnControl.CompleteAwait -> {
                        val succeeded = try {
                            driver.executeCompleteAwait(handle, cmd.callId, cmd.reason)
                            turnStore.ackControlHead(agentId, head.raw)
                            true
                        } catch (e: TurnInvalidException) {
                            throw e
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: TurnCancellingException) {
                            false
                        } catch (e: Throwable) {
                            controllerLogger.warn(e) {
                                "CompleteAwait failed for agent=${agentId.value} callId=${cmd.callId}"
                            }
                            turnStore.ackControlHead(agentId, head.raw)
                            false
                        }
                        if (succeeded) {
                            shouldRunLlm = true
                        }
                        continue
                    }
                }
            }

            // Execute LLM step if triggered and the agent is not legally parked or await-only pending.
            if (shouldRunLlm) {
                shouldRunLlm = false
                if (!snapshot.isLegallyParked && !snapshot.hasOnlyAwaitPending) {
                    val readyForLlm = try {
                        ensureStreamingReady(handle.turnId, snapshot.frontier)
                        true
                    } catch (_: TurnCancellingException) {
                        false
                    } catch (_: TurnSteeredException) {
                        shouldRunLlm = true
                        false
                    }
                    if (!readyForLlm) {
                        continue
                    }

                    val outcome = try {
                        driver.executeLlmStep(handle)
                    } catch (_: TurnSteeredException) {
                        TurnLlmStepOutcome.Steered
                    } catch (_: TurnCancellingException) {
                        TurnLlmStepOutcome.Cancelled
                    }
                    when (outcome) {
                        is TurnLlmStepOutcome.SealedToolBatch -> {
                            ownedBatchId = outcome.batchId
                            continue
                        }

                        TurnLlmStepOutcome.Steered -> continue
                        TurnLlmStepOutcome.Cancelled -> continue
                        TurnLlmStepOutcome.Completed -> Unit
                    }
                }
            }

            // Idle release check: atomic guard rejects release if a new control arrived concurrently.
            try {
                turnStore.finishTurn(agentId, handle.turnId, force = false)
            } catch (_: TurnHasPendingControlsException) {
                continue
            }
            markReleased()
            return false
        }
    }

    private suspend fun transitionToExecutingTools(
        handle: ActiveTurnHandle,
        currentState: TurnState,
        frontier: StorageFrontier,
    ): Boolean {
        return try {
            if (currentState !is TurnState.ExecuteTool.Dispatched) {
                turnStore.transitionTurnState(
                    agentId = agentId,
                    turnId = handle.turnId,
                    expectedKind = null,
                    nextState = TurnState.ExecuteTool.Dispatched(
                        epoch = frontier.epoch,
                        latestIndex = frontier.latestIndex,
                    ),
                )
            }
            turnStore.transitionTurnState(
                agentId = agentId,
                turnId = handle.turnId,
                expectedKind = TurnState.KIND_EXECUTE_TOOL_DISPATCHED,
                nextState = TurnState.ExecuteTool.Executing(
                    epoch = frontier.epoch,
                    latestIndex = frontier.latestIndex,
                ),
            )
            true
        } catch (_: TurnCancellingException) {
            false
        }
    }

    private suspend fun consumeLeadingSteers(
        handle: ActiveTurnHandle,
        currentState: TurnState,
        snapshot: TurnAgentSnapshot,
    ): Boolean {
        val allControls = turnStore.listControls(agentId)
        val leadingSteers = allControls.takeWhile { it.control is TurnControl.Steer }
        if (leadingSteers.isEmpty()) {
            return false
        }

        if (snapshot.hasOnlyAwaitPending) {
            val awaitCalls = snapshot.pendingCalls.filterIsInstance<PendingAwait>()
                .ifEmpty { snapshot.pendingCalls }
            for (call in awaitCalls) {
                try {
                    driver.executeCompleteAwait(handle, call.callId, "woken by steer")
                } catch (_: TurnCancellingException) {
                    return false
                }
            }
        }

        val allEvents = leadingSteers.flatMap { (it.control as TurnControl.Steer).events }
        if (allEvents.isNotEmpty()) {
            try {
                driver.consumeSteerEvents(handle, allEvents)
            } catch (_: TurnCancellingException) {
                return false
            }
        }

        // ONLY remove from Redis AFTER PG commit succeeds.
        turnStore.removeControlsBatch(agentId, leadingSteers.map { it.raw })

        if (currentState is TurnState.RequestLlm.Steered) {
            val postFrontier = driver.storage.currentFrontier()
            try {
                turnStore.transitionTurnState(
                    agentId = agentId,
                    turnId = handle.turnId,
                    expectedKind = TurnState.KIND_REQUEST_LLM_STEERED,
                    nextState = TurnState.RequestLlm.Streaming(
                        epoch = postFrontier.epoch,
                        latestIndex = postFrontier.latestIndex,
                    ),
                )
            } catch (_: TurnCancellingException) {
                return false
            }
        }
        return true
    }

    private suspend fun ensureStreamingReady(
        turnId: String,
        frontier: StorageFrontier,
    ) {
        val state = turnStore.checkTurn(agentId, turnId)
        if (state.isCancelling) {
            throw TurnCancellingException("Turn $turnId is cancelling")
        }
        if (state is TurnState.RequestLlm.Steered) {
            throw TurnSteeredException("Turn $turnId was steered before LLM step")
        }
        if (state is TurnState.RequestLlm.Streaming &&
            state.epoch == frontier.epoch &&
            state.latestIndex == frontier.latestIndex &&
            state.streamingType == null &&
            state.flowId == null
        ) {
            return
        }
        turnStore.transitionTurnState(
            agentId = agentId,
            turnId = turnId,
            expectedKind = null,
            nextState = TurnState.RequestLlm.Streaming(
                epoch = frontier.epoch,
                latestIndex = frontier.latestIndex,
                streamingType = null,
                flowId = null,
            ),
        )
    }

    private suspend fun tryProcessQueuedRevert(handle: ActiveTurnHandle): Boolean {
        val controls = turnStore.listControls(agentId)
        val indexed = controls.withIndex().firstOrNull { it.value.control is TurnControl.RevertTo }
            ?: return false
        val envelope = indexed.value
        val cmd = envelope.control as TurnControl.RevertTo
        executeRevertControl(handle, envelope, cmd, isHead = indexed.index == 0)
        return true
    }

    private suspend fun executeRevertControl(
        handle: ActiveTurnHandle,
        envelope: TurnControlEnvelope,
        cmd: TurnControl.RevertTo,
        isHead: Boolean,
    ) {
        turnStore.checkTurn(agentId, handle.turnId)

        val newEpoch = try {
            driver.storage.revertIfAt(cmd.expectedEpoch, cmd.untilExclusive)
        } catch (e: StorageFrontierMismatchException) {
            ackOrRemoveControl(envelope, isHead = isHead)
            if (cmd.replyNeeded) {
                turnStore.publishCommandReply(
                    commandId = cmd.commandId,
                    reply = TurnControlReply(
                        ok = false,
                        errorCode = "epoch_mismatch",
                        errorMessage = e.message,
                    ),
                )
            }
            return
        } catch (e: IllegalArgumentException) {
            ackOrRemoveControl(envelope, isHead = isHead)
            if (cmd.replyNeeded) {
                turnStore.publishCommandReply(
                    commandId = cmd.commandId,
                    reply = TurnControlReply(
                        ok = false,
                        errorCode = "invalid_commit_range",
                        errorMessage = e.message,
                    ),
                )
            }
            return
        }

        ackOrRemoveControl(envelope, isHead = isHead)

        val pruned = turnStore.pruneControls(agentId, cmd.expectedEpoch)
        for (dropped in pruned) {
            replyErrorIfNeeded(
                cmd = dropped.control,
                errorCode = "epoch_mismatch",
                errorMessage = "Command pruned after revert to epoch $newEpoch.",
            )
        }

        val postFrontier = driver.storage.currentFrontier()
        if (cmd.replyNeeded) {
            turnStore.publishCommandReply(
                commandId = cmd.commandId,
                reply = TurnControlReply(
                    ok = true,
                    newEpoch = newEpoch,
                    latestIndex = postFrontier.latestIndex,
                ),
            )
        }
    }

    private suspend fun executeSafePointReplyCommand(
        envelope: TurnControlEnvelope,
        cmd: TurnControl,
        action: suspend () -> Unit,
    ) {
        val reply = try {
            action()
            val postFrontier = driver.storage.currentFrontier()
            TurnControlReply(
                ok = true,
                newEpoch = postFrontier.epoch,
                latestIndex = postFrontier.latestIndex,
            )
        } catch (e: TurnInvalidException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: TurnCancellingException) {
            return
        } catch (e: Throwable) {
            TurnControlReply(
                ok = false,
                errorCode = errorCodeFor(e),
                errorMessage = e.message,
            )
        }

        turnStore.ackControlHead(agentId, envelope.raw)
        if (cmd.isReplyNeeded()) {
            turnStore.publishCommandReply(cmd.commandId, reply)
        }
    }

    private suspend fun ackOrRemoveControl(
        envelope: TurnControlEnvelope,
        isHead: Boolean,
    ) {
        if (isHead) {
            if (!turnStore.ackControlHead(agentId, envelope.raw)) {
                turnStore.removeControlMatching(agentId, envelope.raw)
            }
        } else {
            turnStore.removeControlMatching(agentId, envelope.raw)
        }
    }

    private suspend fun replyErrorIfNeeded(
        cmd: TurnControl,
        errorCode: String,
        errorMessage: String?,
    ) {
        if (!cmd.isReplyNeeded()) return
        turnStore.publishCommandReply(
            commandId = cmd.commandId,
            reply = TurnControlReply(
                ok = false,
                errorCode = errorCode,
                errorMessage = errorMessage,
            ),
        )
    }

    private suspend fun driveEmbeddedIfNeeded() {
        if (config.externalWorker) return
        try {
            driveTurn()
        } catch (_: TurnAlreadyActiveException) {
            // An active Turn is already running and will observe our enqueued control.
        }
    }

    private fun launchEmbeddedIfNeeded(scope: CoroutineScope) {
        if (config.externalWorker) return
        scope.launch {
            try {
                driveTurn()
            } catch (_: TurnAlreadyActiveException) {
                // Active Turn already owns the lease.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                controllerLogger.warn(e) { "Async embedded driveTurn failed for agent=${agentId.value}" }
            }
        }
    }

    private suspend fun driveAndAwaitReply(
        commandId: String,
        timeoutMs: Long,
    ): TurnControlReply {
        if (!config.externalWorker) {
            try {
                driveTurn()
            } catch (_: TurnAlreadyActiveException) {
                // If the active Turn finished right as we collided, try once more if now idle.
                if (turnStore.getTurnState(agentId) == TurnState.NotActive && turnStore.hasPendingControls(agentId)) {
                    try {
                        driveTurn()
                    } catch (_: TurnAlreadyActiveException) {
                        // Another Turn took ownership and will publish the reply.
                    }
                }
            }
        }
        return turnStore.awaitCommandReply(commandId, timeoutMs)
            ?: TurnControlReply(
                ok = false,
                errorCode = "timeout",
                errorMessage = "Timed out after ${timeoutMs}ms waiting for control reply ($commandId).",
            )
    }

    private suspend fun publishWakeupIfConfigured() {
        val broker = mq ?: return
        publishTurnWakeup(broker, agentId)
    }

    private suspend fun republishWakeupIfControlsPending() {
        if (mq == null) return
        try {
            if (turnStore.hasPendingControls(agentId)) {
                publishTurnWakeup(mq, agentId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            controllerLogger.warn(e) { "Failed to republish wakeup for agent=${agentId.value}" }
        }
    }

    private suspend fun hasActionableControlForStalePending(): Boolean =
        turnStore.listControls(agentId).any { it.control !is TurnControl.Steer }

    private fun TurnControl.isReplyNeeded(): Boolean = when (this) {
        is TurnControl.RevertTo -> replyNeeded
        is TurnControl.UpdateSettings -> replyNeeded
        is TurnControl.AppendUserMessage -> replyNeeded
        else -> false
    }

    private fun errorCodeFor(error: Throwable): String = when (error) {
        is StorageFrontierMismatchException -> "epoch_mismatch"
        is IllegalArgumentException -> "invalid_argument"
        is IllegalStateException -> "invalid_state"
        else -> "internal"
    }

    private fun newCommandId(): String = Uuid.generateV7().toString()
}
