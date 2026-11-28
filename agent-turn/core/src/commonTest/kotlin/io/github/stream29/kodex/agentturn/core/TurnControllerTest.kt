package io.github.stream29.kodex.agentturn.core

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.contract.TurnWakeupEvent
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun userMsg(text: String): StableUserMessage =
    StableUserMessage(content = listOf(ContentItem.InputText(text)))

private fun assistantMsg(text: String): StableAssistantMessage =
    StableAssistantMessage(content = listOf(ContentItem.OutputText(text)))

private fun sampleSettings(name: String = "initial", model: String = "gpt-5"): KodexAgentSettings =
    KodexAgentSettings(model = OpenAiModelId(model), name = name)

private fun nonAwaitTool(callId: String = "tool-1"): PendingFunctionToolCall =
    PendingFunctionToolCall(
        callId = callId,
        name = "read_file",
        arguments = JsonObject(emptyMap()),
    )

private fun awaitTool(callId: String = "await-1"): PendingAwait =
    PendingAwait(
        callId = callId,
        arguments = AwaitEventArguments(
            events = listOf(AwaitEventInput.Timeout(60_000)),
            name = "wait for user",
        ),
        timeoutAt = kotlin.time.Instant.fromEpochSeconds(1_000_000L),
    )

private fun initializedStorage(
    agentId: AgentId = AgentId(1),
    settings: KodexAgentSettings = sampleSettings(),
): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(
    initialSettings = settings,
    agentId = agentId,
)

private suspend fun drainOneWakeup(mq: MqBroker, timeoutMs: Long = 1_000L): TurnWakeupEvent? {
    mq.declareQueue(TurnWakeupQueue)
    return withTimeoutOrNull(timeoutMs) {
        var result: TurnWakeupEvent? = null
        mq.consumeQueue(TurnWakeupQueue, prefetch = 1).take(1).collect { delivery ->
            result = TurnControlJson.decodeFromString(
                TurnWakeupEvent.serializer(),
                delivery.message.body.decodeToString(),
            )
            delivery.ack()
        }
        result
    }
}

private class FakeTurnAgentDriver(
    override val agentId: AgentId,
    override val storage: MutableKodexAgentStorage,
) : TurnAgentDriver {
    val trace: MutableList<String> = mutableListOf()
    val llmTurnIds: MutableList<String> = mutableListOf()
    val consumedSteerBatches: MutableList<List<AgentCommit.Steerable>> = mutableListOf()
    val executedToolBatches: MutableList<String> = mutableListOf()
    val clearedReasons: MutableList<String> = mutableListOf()
    val completedAwaits: MutableList<Pair<String, String>> = mutableListOf()
    var cancelledCount: Int = 0
    var parked: Boolean = false

    var onExecuteLlm: suspend (ActiveTurnHandle) -> TurnLlmStepOutcome = { _ ->
        storage.commit(assistantMsg("ok"))
        parked = true
        TurnLlmStepOutcome.Completed
    }
    var onExecuteTools: suspend (ActiveTurnHandle, String) -> TurnToolStepOutcome = { _, _ ->
        storage.commit(UnstableSnapshot(emptyList()))
        parked = false
        TurnToolStepOutcome.Completed
    }
    var onConsumeSteer: suspend (ActiveTurnHandle, List<AgentCommit.Steerable>) -> Unit = { _, events ->
        for (event in events) {
            storage.commit(event)
        }
        parked = false
    }
    var onCompact: suspend (ActiveTurnHandle) -> Unit = { _ ->
        trace.add("compact")
    }
    var onUpdateSettings: suspend (ActiveTurnHandle, KodexAgentSettings, KodexAgentSettings) -> Unit =
        { _, expected, next ->
            val latest = storage.latestIndex()
            val actual = storage.getSettingsAt(latest)
            if (actual != expected) {
                throw IllegalStateException("Settings mismatch")
            }
            storage.commit(next)
        }
    var onAppendUserMessage: suspend (ActiveTurnHandle, StableUserMessage) -> Unit = { _, commit ->
        storage.commit(commit)
        parked = false
    }
    var onCompleteAwait: suspend (ActiveTurnHandle, String, String) -> Unit = { _, callId, _ ->
        val latest = storage.latestIndex()
        val remaining = storage.getUnstableAtOrNull(latest).orEmpty()
            .filterNot { it is PendingToolCall && it.callId == callId }
        storage.commit(UnstableSnapshot(remaining))
        parked = false
    }

    override suspend fun inspectState(): TurnAgentSnapshot {
        val frontier = storage.currentFrontier()
        val pending = if (frontier.latestIndex >= 0) {
            storage.getUnstableAtOrNull(frontier.latestIndex).orEmpty().filterIsInstance<PendingToolCall>()
        } else {
            emptyList()
        }
        val hasNonAwait = pending.any { it !is PendingAwait }
        val hasOnlyAwait = pending.isNotEmpty() && !hasNonAwait
        return TurnAgentSnapshot(
            frontier = frontier,
            hasNonAwaitPending = hasNonAwait,
            hasOnlyAwaitPending = hasOnlyAwait,
            isLegallyParked = parked || hasOnlyAwait,
            pendingCalls = pending,
        )
    }

    override suspend fun executeLlmStep(turn: ActiveTurnHandle): TurnLlmStepOutcome {
        llmTurnIds.add(turn.turnId)
        trace.add("llm")
        return onExecuteLlm(turn)
    }

    override suspend fun executePendingTools(turn: ActiveTurnHandle, batchId: String): TurnToolStepOutcome {
        executedToolBatches.add(batchId)
        trace.add("tools:$batchId")
        return onExecuteTools(turn, batchId)
    }

    override suspend fun clearPendingTools(turn: ActiveTurnHandle, reason: String) {
        clearedReasons.add(reason)
        trace.add("clear:$reason")
        storage.commit(UnstableSnapshot(emptyList()))
        parked = false
    }

    override suspend fun consumeSteerEvents(turn: ActiveTurnHandle, events: List<AgentCommit.Steerable>) {
        consumedSteerBatches.add(events)
        trace.add("steer:${events.size}")
        onConsumeSteer(turn, events)
    }

    override suspend fun executeCompact(turn: ActiveTurnHandle) {
        onCompact(turn)
    }

    override suspend fun executeUpdateSettings(
        turn: ActiveTurnHandle,
        expected: KodexAgentSettings,
        newSettings: KodexAgentSettings,
    ) {
        trace.add("update_settings:${newSettings.name}")
        onUpdateSettings(turn, expected, newSettings)
    }

    override suspend fun executeAppendUserMessage(turn: ActiveTurnHandle, commit: StableUserMessage) {
        trace.add("append_user")
        onAppendUserMessage(turn, commit)
    }

    override suspend fun executeCompleteAwait(turn: ActiveTurnHandle, callId: String, reason: String) {
        completedAwaits.add(callId to reason)
        trace.add("complete_await:$callId")
        onCompleteAwait(turn, callId, reason)
    }

    override suspend fun onTurnCancelled(turn: ActiveTurnHandle) {
        cancelledCount++
        trace.add("cancelled")
    }
}

private class InterceptingTurnStore(
    private val delegate: TurnStore,
    private val beforeFinishNonForce: suspend (AgentId, String) -> Unit,
) : TurnStore by delegate {
    override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) {
        if (!force) {
            beforeFinishNonForce(agentId, turnId)
        }
        delegate.finishTurn(agentId, turnId, force)
    }
}

val turnControllerTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("unified FIFO control queue executes Steer, Compact, UpdateSettings, AppendUserMessage, CompleteAwait, ClearPending, Resume, RevertTo") {
        val agentId = AgentId(101)
        val storage = initializedStorage(agentId, sampleSettings("v1"))
        val initialSettings = storage.getSettingsAt(storage.latestIndex())
        val updatedSettings = initialSettings.copy(model = OpenAiModelId("gpt-5-mini"), name = "v2")
        val store = InMemoryTurnStore()
        val mq = InMemoryMqBroker()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            var compactSawCompactingState = false
            driver.onCompact = { turn ->
                val state = turn.checkTurn()
                compactSawCompactingState = state is TurnState.Compacting.Running
                driver.trace.add("compact")
            }

            val controller = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = true),
            )

            // Queue multiple controls in FIFO order before driving a single Turn.
            val appendMsg = userMsg("appended")
            store.enqueueControl(
                agentId,
                TurnControl.UpdateSettings(
                    commandId = "cmd-settings",
                    targetEpoch = 1L,
                    expectedSettings = initialSettings,
                    newSettings = updatedSettings,
                    replyNeeded = true,
                ),
            )
            store.enqueueControl(
                agentId,
                TurnControl.AppendUserMessage(
                    commandId = "cmd-append",
                    targetEpoch = 1L,
                    commit = appendMsg,
                    replyNeeded = true,
                ),
            )
            store.enqueueControl(
                agentId,
                TurnControl.Compact(commandId = "cmd-compact", targetEpoch = 1L),
            )
            store.enqueueControl(
                agentId,
                TurnControl.Steer(commandId = "cmd-steer", targetEpoch = 1L, events = listOf(userMsg("hello"))),
            )

            val cancelled = controller.driveTurn()
            assertFalse(cancelled)
            assertTrue(compactSawCompactingState)
            assertEquals(
                listOf("update_settings:v2", "append_user", "compact", "steer:1", "llm"),
                driver.trace,
            )

            val settingsReply = store.awaitCommandReply("cmd-settings", 500L)
            assertNotNull(settingsReply)
            assertTrue(settingsReply.ok)
            assertEquals(updatedSettings, storage.getSettingsAt(storage.latestIndex()))

            val appendReply = store.awaitCommandReply("cmd-append", 500L)
            assertNotNull(appendReply)
            assertTrue(appendReply.ok)

            // Now test CompleteAwait + ClearPending + Resume + RevertTo via embedded controller methods.
            val embeddedController = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )
            storage.commit(UnstableSnapshot(listOf(awaitTool("await-9"))))
            embeddedController.completeAwait("await-9", "event_fired")
            assertEquals(listOf("await-9" to "event_fired"), driver.completedAwaits)
            assertEquals("llm", driver.trace.last())

            // ClearPending on await-only pending clears it cleanly without running LLM.
            storage.commit(UnstableSnapshot(listOf(awaitTool("await-10"))))
            val llmCountBeforeClear = driver.llmTurnIds.size
            embeddedController.clearPending()
            assertEquals(listOf("clear pending"), driver.clearedReasons)
            assertEquals(llmCountBeforeClear, driver.llmTurnIds.size)

            // Resume when not parked runs LLM.
            driver.parked = false
            embeddedController.resume()
            assertEquals(llmCountBeforeClear + 1, driver.llmTurnIds.size)

            // RevertTo succeeds and advances epoch.
            val revertReply = embeddedController.revertTo(
                expectedEpoch = storage.cacheNonce(),
                untilExclusive = 1,
            )
            assertTrue(revertReply.ok)
            assertEquals(2L, revertReply.newEpoch)
            assertEquals(0, revertReply.latestIndex)
        } finally {
            store.close()
        }
    }

    test("steer preemption mid-LLM drains batched steers in SAME Turn and writes PG before ACKing Redis") {
        val agentId = AgentId(102)
        val storage = initializedStorage(agentId)
        val store = InMemoryTurnStore()
        val mq = InMemoryMqBroker()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val firstLlmEntered = CompletableDeferred<Unit>()
            val releaseFirstLlm = CompletableDeferred<Unit>()
            var llmInvocation = 0
            var redisControlsCountDuringPgCommit = -1
            var sawSteeredInsideLlm = false

            driver.onExecuteLlm = { turn ->
                llmInvocation++
                if (llmInvocation == 1) {
                    val flowId = turn.openStreaming(
                        epoch = storage.cacheNonce(),
                        latestIndex = storage.latestIndex(),
                        streamingType = TurnStreamingType.AssistantMessage,
                    )
                    turn.appendStreamChunk(flowId, "partial ")
                    firstLlmEntered.complete(Unit)
                    releaseFirstLlm.await()
                    sawSteeredInsideLlm = turn.isCancellingOrSteered()
                    TurnLlmStepOutcome.Steered
                } else {
                    storage.commit(assistantMsg("final after steer"))
                    driver.parked = true
                    TurnLlmStepOutcome.Completed
                }
            }

            driver.onConsumeSteer = { _, events ->
                // Assert steers are STILL in Redis before PG commit finishes!
                if (llmInvocation == 1) {
                    redisControlsCountDuringPgCommit = store.listControls(agentId).size
                }
                for (event in events) {
                    storage.commit(event)
                }
                driver.parked = false
            }

            val controller = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )

            coroutineScope {
                val initialJob = async { controller.submit(listOf(userMsg("initial"))) }
                withTimeout(2_000L) { firstLlmEntered.await() }

                // Submit two steers while LLM step #1 is in flight.
                controller.submit(listOf(userMsg("steer-1")))
                controller.submit(listOf(userMsg("steer-2")))
                assertEquals(2, store.listControls(agentId).size)
                assertTrue(store.getTurnState(agentId) is TurnState.RequestLlm.Steered)

                releaseFirstLlm.complete(Unit)
                initialJob.await()
            }

            assertTrue(sawSteeredInsideLlm)
            assertEquals(2, redisControlsCountDuringPgCommit)
            assertEquals(2, driver.llmTurnIds.size)
            // Both LLM steps executed in the EXACT SAME Turn!
            assertEquals(driver.llmTurnIds[0], driver.llmTurnIds[1])
            // Leading steers were drained as one FIFO batch after initial submit!
            assertEquals(2, driver.consumedSteerBatches.size)
            assertEquals(
                listOf(userMsg("steer-1"), userMsg("steer-2")),
                driver.consumedSteerBatches[1],
            )
            assertTrue(store.listControls(agentId).isEmpty())
            assertEquals(TurnState.NotActive, store.getTurnState(agentId))
        } finally {
            store.close()
        }
    }

    test("PG failure in consumeSteerEvents preserves steers in Redis without ACKing") {
        val agentId = AgentId(103)
        val storage = initializedStorage(agentId)
        val store = InMemoryTurnStore()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            driver.onConsumeSteer = { _, _ ->
                throw IllegalStateException("PG transient failure")
            }
            val controller = TurnController(
                turnStore = store,
                mq = null,
                driver = driver,
                config = TurnControllerConfig(externalWorker = true),
            )
            controller.submit(listOf(userMsg("must-not-lose")))
            assertFailsWith<IllegalStateException> {
                controller.driveTurn()
            }
            // Steer remains intact in Redis and Turn lease was force-released.
            assertEquals(listOf(userMsg("must-not-lose")), store.listPendingSteers(agentId))
            assertEquals(TurnState.NotActive, store.getTurnState(agentId))
        } finally {
            store.close()
        }
    }

    test("tail-end race protection keeps Turn alive when new steer arrives right before finishTurn(force = false)") {
        val agentId = AgentId(104)
        val storage = initializedStorage(agentId)
        val rawStore = InMemoryTurnStore()
        var injected = false
        val spyStore = InterceptingTurnStore(rawStore) { id, _ ->
            if (!injected) {
                injected = true
                rawStore.enqueueControl(
                    agentId = id,
                    control = TurnControl.Steer(
                        commandId = "tail-steer",
                        targetEpoch = storage.cacheNonce(),
                        events = listOf(userMsg("late-arrival")),
                    ),
                    interruptMode = TurnControlInterruptMode.Steer,
                )
            }
        }

        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val controller = TurnController(
                turnStore = spyStore,
                mq = null,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )

            controller.submit(listOf(userMsg("first")))

            assertTrue(injected)
            assertEquals(2, driver.llmTurnIds.size)
            assertEquals(driver.llmTurnIds[0], driver.llmTurnIds[1])
            assertEquals<List<List<AgentCommit.Steerable>>>(
                listOf(listOf(userMsg("first")), listOf(userMsg("late-arrival"))),
                driver.consumedSteerBatches,
            )
            assertTrue(rawStore.listControls(agentId).isEmpty())
            assertEquals(TurnState.NotActive, rawStore.getTurnState(agentId))
        } finally {
            rawStore.close()
        }
    }

    test("stop() bypasses control queue, cancels in-flight work, clears pending, republishes wakeup for post-stop control, and is no-op when idle") {
        val agentId = AgentId(105)
        val storage = initializedStorage(agentId)
        val store = InMemoryTurnStore()
        val mq = InMemoryMqBroker()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val controller = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = true),
            )

            // Idle stop() is a no-op and enqueues nothing.
            assertFalse(controller.stop())
            assertTrue(store.listControls(agentId).isEmpty())

            // Seed LLM -> SealedToolBatch -> long-running tool execution.
            val toolStarted = CompletableDeferred<Unit>()
            val releaseTool = CompletableDeferred<Unit>()
            driver.onExecuteLlm = {
                storage.commit(UnstableSnapshot(listOf(nonAwaitTool("call-stop"))))
                TurnLlmStepOutcome.SealedToolBatch("batch-stop")
            }
            driver.onExecuteTools = { turn, _ ->
                assertTrue(turn.checkTurn() is TurnState.ExecuteTool.Executing)
                toolStarted.complete(Unit)
                releaseTool.await()
                assertTrue(turn.checkTurn().isCancelling)
                TurnToolStepOutcome.Cancelled
            }

            controller.submit(listOf(userMsg("run-tool")))
            // Drain the initial submit wakeup so we can verify post-stop wakeup republishing cleanly.
            assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))

            coroutineScope {
                val driveDeferred = async { controller.driveTurn() }
                withTimeout(2_000L) { toolStarted.await() }

                // stop() bypasses control queue.
                assertTrue(controller.stop())
                assertTrue(store.listControls(agentId).isEmpty())
                // Duplicate stop() is a no-op.
                assertFalse(controller.stop())

                // Enqueue a post-stop steer before cancellation finishes to verify wakeup republish.
                store.enqueueControl(
                    agentId,
                    TurnControl.Steer(commandId = "post-stop", targetEpoch = 1L, events = listOf(userMsg("after-stop"))),
                    TurnControlInterruptMode.Steer,
                )

                releaseTool.complete(Unit)
                val wasCancelled = driveDeferred.await()
                assertTrue(wasCancelled)
            }

            assertEquals(1, driver.cancelledCount)
            assertEquals(listOf("user interrupt"), driver.clearedReasons)
            assertEquals(TurnState.NotActive, store.getTurnState(agentId))
            assertEquals(listOf(userMsg("after-stop")), store.listPendingSteers(agentId))
            // Post-stop control triggered a fresh MQ wakeup!
            assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))
        } finally {
            store.close()
        }
    }

    test("ownedBatchId guard prevents re-executing crash-leftover non-await pending tools on Steer, rejects other controls, and recovers on Resume or ClearPending") {
        val agentId = AgentId(106)
        val initialSettings = sampleSettings("s1")
        val storage = initializedStorage(agentId, initialSettings)
        // Simulate crash-leftover non-await pending tool in PG.
        storage.commit(UnstableSnapshot(listOf(nonAwaitTool("stale-call-1"))))

        val store = InMemoryTurnStore()
        val mq = InMemoryMqBroker()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val controller = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )

            // 1. Submit steer while crash-leftover non-await pending exists.
            controller.submit(listOf(userMsg("queued-during-stale")))
            // Drain initial submit wakeup, then verify NO tight-loop wakeup was republished.
            assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))
            assertNull(drainOneWakeup(mq, timeoutMs = 150L))

            assertTrue(driver.executedToolBatches.isEmpty())
            assertTrue(driver.llmTurnIds.isEmpty())
            // Steer remains visible in Redis queue!
            assertEquals(listOf(userMsg("queued-during-stale")), store.listPendingSteers(agentId))
            assertEquals(TurnState.NotActive, store.getTurnState(agentId))

            // 2. Non-steer/non-recovery control gets pending_tool_calls_exist reply.
            val settingsReply = controller.updateSettings(initialSettings, sampleSettings("s2"))
            assertFalse(settingsReply.ok)
            assertEquals("pending_tool_calls_exist", settingsReply.errorCode)
            // Steer is STILL preserved in Redis!
            assertEquals(listOf(userMsg("queued-during-stale")), store.listPendingSteers(agentId))

            // 3. Explicit Resume clears crash-leftover pending, drains waiting Steer, and runs LLM!
            controller.resume()
            assertEquals(listOf("tool call cleared on resume"), driver.clearedReasons)
            assertTrue(driver.executedToolBatches.isEmpty())
            assertEquals<List<List<AgentCommit.Steerable>>>(
                listOf(listOf(userMsg("queued-during-stale"))),
                driver.consumedSteerBatches,
            )
            assertEquals(1, driver.llmTurnIds.size)
            assertTrue(store.listControls(agentId).isEmpty())

            // 4. Contrast: Turn-owned SealedToolBatch DOES execute tools via Dispatched -> Executing.
            val seenToolStates = mutableListOf<TurnState>()
            var step = 0
            driver.onExecuteLlm = {
                step++
                if (step == 1) {
                    storage.commit(UnstableSnapshot(listOf(nonAwaitTool("owned-call-1"))))
                    TurnLlmStepOutcome.SealedToolBatch("owned-batch-1")
                } else {
                    storage.commit(assistantMsg("done after owned tool"))
                    driver.parked = true
                    TurnLlmStepOutcome.Completed
                }
            }
            driver.onExecuteTools = { turn, _ ->
                seenToolStates.add(turn.checkTurn())
                storage.commit(UnstableSnapshot(emptyList()))
                driver.parked = false
                TurnToolStepOutcome.Completed
            }

            controller.submit(listOf(userMsg("trigger-owned-tool")))
            assertEquals(listOf("owned-batch-1"), driver.executedToolBatches)
            assertEquals(1, seenToolStates.size)
            assertTrue(seenToolStates[0] is TurnState.ExecuteTool.Executing)
        } finally {
            store.close()
        }
    }

    test("RevertTo cancels active Turn, reverts storage, prunes stale-epoch controls while keeping newer-epoch controls, and replies") {
        val agentId = AgentId(107)
        val initialSettings = sampleSettings("s1")
        val storage = initializedStorage(agentId, initialSettings)
        val idxUser = storage.commit(userMsg("keep-me"))
        storage.commit(assistantMsg("revert-me"))
        val oldEpoch = storage.cacheNonce()

        val store = InMemoryTurnStore()
        val mq = InMemoryMqBroker()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val llmEntered = CompletableDeferred<Unit>()
            val releaseLlm = CompletableDeferred<Unit>()
            driver.onExecuteLlm = { turn ->
                llmEntered.complete(Unit)
                releaseLlm.await()
                if (turn.checkTurn().isCancelling) TurnLlmStepOutcome.Cancelled else TurnLlmStepOutcome.Completed
            }

            val controller = TurnController(
                turnStore = store,
                mq = mq,
                driver = driver,
                config = TurnControllerConfig(externalWorker = true),
            )

            controller.submit(listOf(userMsg("in-flight")))
            // Drain submit wakeup.
            assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))

            coroutineScope {
                val driveJob = async { controller.driveTurn() }
                withTimeout(2_000L) { llmEntered.await() }

                // Enqueue a stale-epoch Steer, a stale-epoch UpdateSettings (replyNeeded=true), and a newer-epoch Steer.
                store.enqueueControl(
                    agentId,
                    TurnControl.Steer(commandId = "stale-steer", targetEpoch = oldEpoch, events = listOf(userMsg("stale"))),
                )
                store.enqueueControl(
                    agentId,
                    TurnControl.UpdateSettings(
                        commandId = "stale-settings",
                        targetEpoch = oldEpoch,
                        expectedSettings = initialSettings,
                        newSettings = sampleSettings("should-prune"),
                        replyNeeded = true,
                    ),
                )
                store.enqueueControl(
                    agentId,
                    TurnControl.Steer(
                        commandId = "future-steer",
                        targetEpoch = oldEpoch + 1L,
                        events = listOf(userMsg("keep-future")),
                    ),
                )

                val revertDeferred = async {
                    controller.revertTo(expectedEpoch = oldEpoch, untilExclusive = idxUser + 1)
                }
                // Wait until RevertTo has signalled cancellation on the active Turn.
                withTimeout(2_000L) {
                    while (!store.getTurnState(agentId).isCancelling) {
                        delay(10L)
                    }
                }
                // Drain RevertTo's wakeup before releasing LLM.
                assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))

                releaseLlm.complete(Unit)

                val wasCancelled = driveJob.await()
                assertFalse(wasCancelled) // Handled RevertTo cleanly!

                val revertReply = revertDeferred.await()
                assertTrue(revertReply.ok)
                assertEquals(oldEpoch + 1L, revertReply.newEpoch)
                assertEquals(idxUser, revertReply.latestIndex)
            }

            // Stale-epoch controls were pruned (and stale UpdateSettings got epoch_mismatch reply!).
            val prunedReply = store.awaitCommandReply("stale-settings", 500L)
            assertNotNull(prunedReply)
            assertFalse(prunedReply.ok)
            assertEquals("epoch_mismatch", prunedReply.errorCode)

            // Newer-epoch Steer was preserved AND MQ wakeup was republished!
            assertEquals(listOf(userMsg("keep-future")), store.listPendingSteers(agentId))
            assertEquals(TurnWakeupEvent(agentId), drainOneWakeup(mq))

            // Mismatched expectedEpoch returns epoch_mismatch reply without mutating storage.
            val embeddedController = TurnController(
                turnStore = store,
                mq = null,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )
            store.clearControls(agentId)
            val mismatchReply = embeddedController.revertTo(expectedEpoch = oldEpoch, untilExclusive = 1)
            assertFalse(mismatchReply.ok)
            assertEquals("epoch_mismatch", mismatchReply.errorCode)
            assertEquals(oldEpoch + 1L, storage.cacheNonce())
        } finally {
            store.close()
        }
    }

    test("heartbeat detects lease eviction and immediately cancels active Turn job") {
        val agentId = AgentId(108)
        val storage = initializedStorage(agentId)
        var fakeNow = 1_000L
        val store = InMemoryTurnStore(leaseTtlMs = 200L, claimTtlMs = 500L, nowMs = { fakeNow })
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val llmEntered = CompletableDeferred<Unit>()
            driver.onExecuteLlm = {
                llmEntered.complete(Unit)
                // Suspend until cancelled by heartbeat eviction.
                delay(10_000L)
                TurnLlmStepOutcome.Completed
            }

            val controller = TurnController(
                turnStore = store,
                mq = null,
                driver = driver,
                config = TurnControllerConfig(heartbeatIntervalMs = 25L, externalWorker = true),
            )

            controller.submit(listOf(userMsg("will-be-evicted")))
            supervisorScope {
                val driveJob = async { controller.driveTurn() }
                withTimeout(2_000L) { llmEntered.await() }

                // Simulate watchdog evicting the expired lease externally.
                fakeNow += 500L
                val claimed = store.claimExpiredWatchdog()
                assertEquals(1, claimed.size)

                assertFailsWith<TurnInvalidException> {
                    driveJob.await()
                }
            }
        } finally {
            store.close()
        }
    }

    test("steer closes await-only pending call before consuming steer events") {
        val agentId = AgentId(109)
        val storage = initializedStorage(agentId)
        storage.commit(UnstableSnapshot(listOf(awaitTool("await-wake-1"))))

        val store = InMemoryTurnStore()
        try {
            val driver = FakeTurnAgentDriver(agentId, storage)
            val controller = TurnController(
                turnStore = store,
                mq = null,
                driver = driver,
                config = TurnControllerConfig(externalWorker = false),
            )

            controller.submit(listOf(userMsg("wake-up-agent")))

            assertEquals(listOf("await-wake-1" to "woken by steer"), driver.completedAwaits)
            assertEquals<List<List<AgentCommit.Steerable>>>(
                listOf(listOf(userMsg("wake-up-agent"))),
                driver.consumedSteerBatches,
            )
            assertEquals(1, driver.llmTurnIds.size)
            assertEquals(listOf("complete_await:await-wake-1", "steer:1", "llm"), driver.trace)
        } finally {
            store.close()
        }
    }
}
