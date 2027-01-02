package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionWindowState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.ExecutionWrite
import io.github.stream29.kodex.agentstorage.contract.FailureBatchInput
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.LocalCompactionPlan
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.SampleGroup
import io.github.stream29.kodex.provider.llm.WindowPrice
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun pendingReadMediaForTest(id: String) = PendingReadMedia(
    callId = id,
    arguments = ReadMediaToolArguments(path = "step-$id.png"),
)

private fun reconfigureModelControl(id: String, model: String, resume: Boolean? = false): TurnControl.ReconfigureExecution =
    TurnControl.ReconfigureExecution(
        commandId = id,
        targetRevertClock = null,
        intent = Target(config = LlmConfig.Codex("test-provider", OpenAiModelId(model), ReasoningEffort.Medium)),
        resume = resume,
    )

private suspend fun MutableKodexAgentStorage.seedTurnAndSeal(
    targetStatus: TurnStatus,
    vararg commits: AgentCommit,
) {
    val (_, frontier) = beginTurn()
    commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
    assertTrue(sealTurnIfAt(executionBoundary(), targetStatus))
}

private suspend fun MutableKodexAgentStorage.currentCodexModel(): String {
    val settings = getSettingsAt(currentHead().headIndex)
    return ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value.model.value
}

val turnRunnerSafepointStateMachineTest by testSuite {
    test("cancellationSuccessLowerBound uses I in E, J only in E+1, and avoids Long.MAX_VALUE overflow") {
        val bigRevertClock = RevertClock(9_007_199_254_740_993L)
        val withTail = TurnWorkBoundary(bigRevertClock, mainTrackIndex = 10L, revertedHeadIndex = 7L)
        assertEquals(10L, withTail.cancellationSuccessLowerBound(bigRevertClock))
        assertEquals(7L, withTail.cancellationSuccessLowerBound(RevertClock(bigRevertClock.value + 1L)))
        assertNull(withTail.cancellationSuccessLowerBound(RevertClock(bigRevertClock.value + 2L)))
        assertNull(withTail.cancellationSuccessLowerBound(RevertClock(bigRevertClock.value - 1L)))

        val maxEdge = TurnWorkBoundary(RevertClock(Long.MAX_VALUE), mainTrackIndex = 10L, revertedHeadIndex = 7L)
        assertEquals(10L, maxEdge.cancellationSuccessLowerBound(RevertClock(Long.MAX_VALUE)))
        assertNull(maxEdge.cancellationSuccessLowerBound(RevertClock(0L)))
        assertNull(maxEdge.cancellationSuccessLowerBound(RevertClock(Long.MAX_VALUE - 1L)))

        val withoutTail = TurnWorkBoundary(RevertClock(5L), mainTrackIndex = 10L, revertedHeadIndex = null)
        assertEquals(10L, withoutTail.cancellationSuccessLowerBound(RevertClock(5L)))
        assertNull(withoutTail.cancellationSuccessLowerBound(RevertClock(6L)))
    }

    test("RL33 six-layer runtime drains Steer, commits AssistantMessage.Final, notifies completion, and releases lease") {
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        var completedCalls = 0
        var failedCalls = 0
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
                completedCalls++
            }

            override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                failedCalls++
            }
        }
        store.enqueueControl(testAgent, steer("hello-rl33"))
        val provider = ScriptedProvider { _, _ -> finalReplyGroup("hello-back") }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            runtime.drainControls()
            val commits = storage.getCommitsIn(1L..Long.MAX_VALUE).map { it.commit }
            val finals = commits.filterIsInstance<AssistantMessage.Final>()
            assertEquals(1, finals.size)
            assertEquals("hello-back", finals.single().text)
            assertTrue(commits.none { it is Completed.Failure })
            assertEquals(1, completedCalls)
            assertEquals(0, failedCalls)
            assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
        } finally {
            store.close()
        }
    }

    test("LlmSamplingLayer rejects Cancelling before commit entry and ControlLayer protects an in-progress commit from preemption") {
        // Part A: LlmSamplingLayer rejects TurnPhase.Cancelling before sampling and before commitExecutionIfAt entry.
        run {
            val memory = InMemoryKodexAgentStorage(testSettings, testAgent)
            val (_, frontier) = memory.beginTurn()
            memory.commitIfAt(
                frontier.revertClock,
                frontier.turnClock,
                frontier.mainTrackIndex,
                listOf(StableUserMessage(listOf(ContentItem.InputText("u")))),
            )
            val lease = TurnLeaseId("commit")
            var phase: TurnPhase = TurnPhase.Cancelling()
            val rawStore = InMemoryTurnStore(nowMs = { 0L })
            val store = object : TurnStore by rawStore {
                override suspend fun getTurnState(agentId: AgentId): TurnState =
                    TurnState.Active(lease, frontier.turnClock, phase)
            }
            val leaseContext = TurnLeaseContext(testAgent, store).apply {
                attach(lease)
                bindTurn(frontier, testSettings.cwd, testSettings.runner)
            }
            var commitEntered = false
            val storage = object : MutableKodexAgentStorage by memory {
                override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
                    commitEntered = true
                    return memory.commitExecutionIfAt(write)
                }
            }
            val samplingState = object : SamplingStateAccess {
                override val storage: MutableKodexAgentStorage get() = storage
                override val prefix: AgentContextPrefixSource = AgentContextPrefixSource { _, _ ->
                    error("Unexpected prefix resolve.")
                }
                override suspend fun verifyOwnership(): TurnLeaseId = leaseContext.verifyOwnership()
                override suspend fun verifyBinding(position: DurablePosition, settings: KodexAgentSettings): Boolean =
                    leaseContext.matchesOpeningBinding(position, settings)
                override suspend fun isPreempted(): Boolean = false
            }
            val turn = object : LlmTurn {
                override suspend fun price(input: ModelInput): WindowPrice = error("Unexpected price.")
                override suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup {
                    phase = TurnPhase.Cancelling()
                    return finalReplyGroup("blocked-before-commit")
                }
                override suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact? = null
                override fun close() = Unit
            }
            val layer = LlmSamplingLayer(state = samplingState, turn = turn, advertisedToolNames = emptySet())
            try {
                assertFailsWith<TurnStopRequested> { layer.resume() }
                assertFalse(commitEntered)
                phase = TurnPhase.Running
                assertFailsWith<TurnStopRequested> { layer.resume() }
                assertFalse(commitEntered)
            } finally {
                rawStore.close()
            }
        }

        // Part B: An in-progress sampling commit guarded by ControlLayer.withProtectedWrite completes despite concurrent Steer preemption.
        coroutineScope {
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val rawStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var firstBlocked = false
            val storage = object : MutableKodexAgentStorage by rawStorage {
                override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
                    if (!firstBlocked && write.commits.any { it is AssistantMessage.Final }) {
                        firstBlocked = true
                        entered.complete(Unit)
                        release.await()
                    }
                    return rawStorage.commitExecutionIfAt(write)
                }
            }
            rawStore.enqueueControl(testAgent, steer("first"))
            var replyCount = 0
            val provider = ScriptedProvider { _, _ -> finalReplyGroup("reply-${++replyCount}") }
            val runtime = runtimeForTest(storage, rawStore, provider, object : TurnNotificationCallbacks {})
            try {
                val worker = launch { runtime.drainControls() }
                entered.await()
                rawStore.enqueueControl(testAgent, steer("second"))
                repeat(5) { yield() }
                assertTrue(worker.isActive, "Protected sampling commit must not be cancelled mid-write by preempting Steer.")
                release.complete(Unit)
                worker.join()
                val finals = rawStorage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? AssistantMessage.Final }
                assertEquals(listOf("reply-1", "reply-2"), finals.map { it.text })
                assertTrue(rawStorage.getCommitsIn(1L..Long.MAX_VALUE).none { it.commit is Completed.Failure })
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
            } finally {
                rawStore.close()
            }
        }
    }

    test("pre-commit cancellation settles Completed.Failure with Cancelled once and releases lease") {
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val failedErrors = mutableListOf<TurnError>()
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                failedErrors += error
            }
        }
        store.enqueueControl(testAgent, steer("cancel-before-commit"))
        val provider = ScriptedProvider { _, _ ->
            val active = store.getTurnState(testAgent) as TurnState.Active
            store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
            throw CancellationException("stopped during sample")
        }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            runCatching { runtime.drainControls() }
            val failures = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? Completed.Failure }
            assertEquals(1, failures.size)
            assertEquals(TurnAbortReason.Cancelled, failures.single().abortReason)
            assertEquals(listOf("CANCELLED"), failedErrors.map(TurnError::code))
            assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
        } finally {
            store.close()
        }
    }

    test("late cancellation after same-turn Final commit preserves success without writing Completed.Failure") {
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val rawStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
        var failedCalls = 0
        var cancelSignalled = false
        val storage = object : MutableKodexAgentStorage by rawStorage {
            override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
                val committedIndex = rawStorage.commitExecutionIfAt(write)
                if (!cancelSignalled && write.commits.any { it is AssistantMessage.Final }) {
                    cancelSignalled = true
                    val active = store.getTurnState(testAgent) as TurnState.Active
                    store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                }
                return committedIndex
            }
        }
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                failedCalls++
            }
        }
        store.enqueueControl(testAgent, steer("late-cancel"))
        val provider = ScriptedProvider { _, _ -> finalReplyGroup("already-done") }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            runCatching { runtime.drainControls() }
            assertTrue(cancelSignalled, "Late cancellation should trigger right after Final commit.")
            val commits = rawStorage.getCommitsIn(1L..Long.MAX_VALUE).map { it.commit }
            assertEquals(1, commits.filterIsInstance<AssistantMessage.Final>().size)
            assertTrue(commits.none { it is Completed.Failure }, "Same-turn committed success must not be overwritten by Completed.Failure.")
            assertEquals(0, failedCalls)
            assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
        } finally {
            store.close()
        }
    }

    test("late cancellation preserves same-turn committed success across final, explicit, compacted, release collision, takeover and repeated success") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)
        val transparentCp = CompactionPoint(emptyList(), artifact = null, active = emptyList(), windowState = CompactionWindowState(v = 1))
        val cases = listOf(
            "final",
            "explicit-plus-transparent",
            "compacted-plus-transparent",
            "repeated-success",
            "release-collision",
            "watchdog-takeover",
        )
        for (name in cases) {
            val now = AtomicLong(1_000L)
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val errors = mutableListOf<TurnError>()
            var completedCalls = 0
            var failedCalls = 0
            var terminatedCalls = 0
            var collide = name == "release-collision"
            val trailing = TurnControl.Resume("keep-queued")
            val store = object : TurnStore by rawStore {
                override suspend fun finishTurnIfIdle(
                    agentId: AgentId,
                    leaseId: TurnLeaseId,
                    expectedControlsVersion: Long,
                    preserveSealedStream: Boolean,
                ): Boolean {
                    if (collide) {
                        collide = false
                        rawStore.signalCancel(agentId, leaseId, TurnStopReason.Cancelled)
                        rawStore.enqueueControl(agentId, trailing)
                        throw TurnCancellingException()
                    }
                    return rawStore.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion, preserveSealedStream)
                }

                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                    errors += error
                    rawStore.publishTurnError(agentId, error)
                }
            }
            val rawStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
            rawStorage.seedTurnAndSeal(TurnStatus.Interrupted, user)
            var hooked = false
            var finalCount = 0
            val storage = object : MutableKodexAgentStorage by rawStorage {
                override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
                    val index = rawStorage.commitExecutionIfAt(write)
                    when (name) {
                        "final" -> if (!hooked && write.commits.any { it is AssistantMessage.Final }) {
                            hooked = true
                            val active = rawStore.getTurnState(testAgent) as TurnState.Active
                            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                            rawStore.enqueueControl(testAgent, trailing)
                        }
                        "explicit-plus-transparent" -> if (!hooked && write.commits.any { it is Completed.Success }) {
                            hooked = true
                            rawStorage.commitExecutionIfAt(
                                ExecutionWrite(rawStorage.executionBoundary(), write.leaseId, listOf(transparentCp), emptyMap()),
                            )
                            val active = rawStore.getTurnState(testAgent) as TurnState.Active
                            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("stop-reason"))
                            rawStore.enqueueControl(testAgent, trailing)
                        }
                        "compacted-plus-transparent" -> if (!hooked && write.commits.any { it is CompactionPoint }) {
                            hooked = true
                            rawStorage.commitExecutionIfAt(
                                ExecutionWrite(rawStorage.executionBoundary(), write.leaseId, listOf(transparentCp), emptyMap()),
                            )
                            val active = rawStore.getTurnState(testAgent) as TurnState.Active
                            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                            rawStore.enqueueControl(testAgent, trailing)
                        }
                        "repeated-success" -> if (write.commits.any { it is AssistantMessage.Final }) {
                            finalCount++
                            if (finalCount == 1) {
                                rawStore.enqueueControl(testAgent, steer("second-input"))
                            } else if (!hooked) {
                                hooked = true
                                val active = rawStore.getTurnState(testAgent) as TurnState.Active
                                rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                                rawStore.enqueueControl(testAgent, trailing)
                            }
                        }
                        "watchdog-takeover" -> if (!hooked && write.commits.any { it is AssistantMessage.Final }) {
                            hooked = true
                            val active = rawStore.getTurnState(testAgent) as TurnState.Active
                            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("boom"))
                            rawStore.enqueueControl(testAgent, trailing)
                            now.addAndGet(30_000L)
                            val claim = rawStore.claimExpiredWatchdog().single()
                            assertTrue(rawStore.wakeWatchdogWorkIfClaimed(claim))
                        }
                    }
                    return index
                }
            }
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { completedCalls++ }
                override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) { failedCalls++ }
                override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { terminatedCalls++ }
            }
            val provider = scriptedProvider(
                priceInput = { input ->
                    if (name == "compacted-plus-transparent" && input.window.suffix.any { it.commit is AssistantMessage.Final }) {
                        WindowPrice(inputTokens = 100L, reservedOutputTokens = 100L, capacity = 10_000L, autoCompactThreshold = 50L)
                    } else {
                        WindowPrice(inputTokens = 100L, reservedOutputTokens = 100L, capacity = 10_000L)
                    }
                },
                planLocal = { _, _ ->
                    if (name == "compacted-plus-transparent") {
                        LocalCompactionPlan.Selected(
                            checkpoint = CompactionPoint(
                                retainedItems = emptyList(),
                                artifact = CompactionPoint.Summary("sum"),
                                active = emptyList(),
                                windowState = CompactionWindowState(v = 1),
                            ),
                            projectedCost = 50L,
                        )
                    } else {
                        LocalCompactionPlan.Unchanged
                    }
                },
                sampleGroup = { _, _ ->
                    if (name == "explicit-plus-transparent") {
                        SampleGroup(
                            parts = listOf(
                                AssistantMessage.Commentary(listOf(ContentItem.OutputText("ok"))),
                                Completed.Success,
                            ),
                            tools = emptyList(),
                        )
                    } else {
                        SampleGroup(parts = listOf(final), tools = emptyList())
                    }
                },
            )
            val runtime = runtimeForTest(storage, store, provider, callbacks)
            try {
                runCatching { runtime.drainControls() }
                if (name == "watchdog-takeover") runtime.drainControls()

                if (name == "release-collision") {
                    assertFalse(collide, "$name must trigger release collision.")
                } else {
                    assertTrue(hooked, "$name must trigger cancellation hook.")
                }
                if (name == "repeated-success") assertEquals(2, finalCount, name)
                val commits = rawStorage.getCommitsIn(1L..Long.MAX_VALUE)
                if (name == "compacted-plus-transparent") {
                    assertEquals(2, commits.count { it.commit is CompactionPoint }, name)
                }
                assertTrue(commits.none { it.commit is Completed.Failure }, "$name must not emit Completed.Failure")
                assertTrue(commits.none { it.commit is IndexEvent.Steer.TurnAborted }, "$name must not emit TurnAborted")
                assertTrue(errors.isEmpty(), "$name must not publish TurnError")
                assertEquals(0, failedCalls, "$name must not invoke onTurnFailed")
                assertEquals(0, completedCalls, "$name must not invoke onTurnCompleted")
                if (name != "watchdog-takeover") assertEquals(1, terminatedCalls, "$name must invoke onTurnTerminated")
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent), name)
                val stop = rawStorage.currentTurnStop()
                assertEquals(stop.turnClock, stop.lastStopped, name)
                assertEquals(listOf(trailing), rawStore.listControlsWithVersion(testAgent).commands, name)
            } finally {
                rawStore.close()
            }
        }
    }

    test("protected commit landing before cancellation failure write skips opposite failure") {
        val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = { 1_000L })
        val errors = mutableListOf<TurnError>()
        var failedCalls = 0
        val store = object : TurnStore by rawStore {
            override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                errors += error
                rawStore.publishTurnError(agentId, error)
            }
        }
        val memory = InMemoryKodexAgentStorage(testSettings, testAgent)
        memory.seedTurnAndSeal(TurnStatus.Interrupted, StableUserMessage(listOf(ContentItem.InputText("u"))))
        var injected = false
        val storage = object : MutableKodexAgentStorage by memory {
            override suspend fun commitFailureBatchIfAt(
                revertClock: RevertClock,
                turnClock: TurnClock,
                mainTrackIndex: MainTrackCommitIndex,
                batch: FailureBatchInput,
                timestamp: Instant,
                expectedLeaseId: String?,
                verifyLease: (() -> Unit)?,
            ): FailureBatchReceipt {
                if (!injected && batch.commits.any { it is Completed.Failure }) {
                    injected = true
                    val at = memory.currentMainTrackFrontier()
                    memory.commitIfAt(
                        at.revertClock,
                        at.turnClock,
                        at.mainTrackIndex,
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("won")), phase = MessagePhase.FinalAnswer)),
                    )
                }
                return memory.commitFailureBatchIfAt(
                    revertClock,
                    turnClock,
                    mainTrackIndex,
                    batch,
                    timestamp,
                    expectedLeaseId,
                    verifyLease,
                )
            }
        }
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                failedCalls++
            }
        }
        val provider = ScriptedProvider { _, _ ->
            val active = rawStore.getTurnState(testAgent) as TurnState.Active
            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
            throw CancellationException("stopped")
        }
        try {
            runCatching { runtimeForTest(storage, store, provider, callbacks).drainControls() }
            assertTrue(injected)
            val commits = memory.getCommitsIn(1L..Long.MAX_VALUE)
            assertTrue(commits.none { it.commit is Completed.Failure })
            assertTrue(commits.none { it.commit is IndexEvent.Steer.TurnAborted })
            assertTrue(errors.isEmpty())
            assertEquals(0, failedCalls)
            assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
            val stop = memory.currentTurnStop()
            assertEquals(stop.turnClock, stop.lastStopped)
        } finally {
            rawStore.close()
        }
    }

    test("cancellation still fails once for old success, subsequent input or resume, real pending, or pre-commit stop") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("old")), phase = MessagePhase.FinalAnswer)
        for (caseName in listOf("old-success", "new-input", "new-resume", "pending-await", "pre-commit")) {
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = { 1_000L })
            val errors = mutableListOf<TurnError>()
            var failedCalls = 0
            var cancelOnList = caseName == "old-success"
            val store = object : TurnStore by rawStore {
                override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
                    val snap = rawStore.listRawControlsWithVersion(agentId)
                    val live = rawStore.getTurnState(agentId) as? TurnState.Active
                    if (cancelOnList && live?.workBoundary != null) {
                        cancelOnList = false
                        rawStore.signalCancel(agentId, live.leaseId, TurnStopReason.Failed("reason-1"))
                    }
                    return snap
                }

                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                    errors += error
                    rawStore.publishTurnError(agentId, error)
                }
            }
            val rawStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
            if (caseName == "old-success") {
                rawStorage.seedTurnAndSeal(TurnStatus.Parked, user, final)
                rawStore.enqueueControl(testAgent, TurnControl.Resume("next-turn"))
            } else {
                rawStorage.seedTurnAndSeal(TurnStatus.Interrupted, user)
            }
            var hooked = false
            val storage = object : MutableKodexAgentStorage by rawStorage {
                override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
                    val index = rawStorage.commitExecutionIfAt(write)
                    if (!hooked && write.commits.any { it is AssistantMessage.Final }) {
                        val followup: AgentCommit? = when (caseName) {
                            "new-input" -> user
                            "new-resume" -> Resume()
                            "pending-await" -> Snapshot.PendingTools(listOf(pendingAwait("aw-real")))
                            else -> null
                        }
                        if (followup != null) {
                            hooked = true
                            rawStorage.commitExecutionIfAt(
                                ExecutionWrite(rawStorage.executionBoundary(), write.leaseId, listOf(followup), emptyMap()),
                            )
                            val active = rawStore.getTurnState(testAgent) as TurnState.Active
                            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("reason-1"))
                        }
                    }
                    return index
                }
            }
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                    failedCalls++
                }
            }
            val provider = ScriptedProvider { _, _ ->
                when (caseName) {
                    "old-success" -> error("Should cancel before sampling")
                    "pre-commit" -> {
                        val active = rawStore.getTurnState(testAgent) as TurnState.Active
                        rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("reason-1"))
                        throw CancellationException("stopped")
                    }
                    else -> SampleGroup(parts = listOf(final), tools = emptyList())
                }
            }
            try {
                runCatching { runtimeForTest(storage, store, provider, callbacks).drainControls() }
                val failures = rawStorage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? Completed.Failure }
                assertEquals(1, failures.size, "$caseName must emit exactly one Completed.Failure")
                assertEquals(TurnAbortReason.Failed, failures.single().abortReason, caseName)
                assertEquals(listOf("EXECUTION_FAILED"), errors.map { it.code }, caseName)
                assertEquals(1, failedCalls, caseName)
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent), caseName)
                val stop = rawStorage.currentTurnStop()
                assertEquals(stop.turnClock, stop.lastStopped, caseName)
            } finally {
                rawStore.close()
            }
        }
    }

    test("workBoundary binding CAS failure aborts before onLeaseAcquired without business failure") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("old")), phase = MessagePhase.FinalAnswer)
        for (mode in listOf("cancel-on-clock", "cancel-on-boundary", "lost-on-boundary", "unknown-on-boundary")) {
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = { 1_000L })
            var acquired = 0
            val store = object : TurnStore by rawStore {
                override suspend fun transitionTurnState(
                    agentId: AgentId,
                    expected: TurnState.Active,
                    next: TurnState.Active,
                ): Boolean {
                    if (mode == "cancel-on-clock" && expected.turnClock == null && next.turnClock != null) {
                        rawStore.signalCancel(agentId, expected.leaseId, TurnStopReason.Cancelled)
                        return false
                    }
                    if (expected.turnClock != null && expected.workBoundary == null && next.workBoundary != null) {
                        return when (mode) {
                            "cancel-on-boundary" -> {
                                rawStore.signalCancel(agentId, expected.leaseId, TurnStopReason.Cancelled)
                                false
                            }
                            "lost-on-boundary" -> {
                                rawStore.releaseAndWake(agentId, expected.leaseId)
                                false
                            }
                            "unknown-on-boundary" -> error("redis disconnected")
                            else -> error("unexpected mode")
                        }
                    }
                    return rawStore.transitionTurnState(agentId, expected, next)
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Parked, user, final)
            rawStore.enqueueControl(testAgent, TurnControl.Resume("next"))
            val provider = ScriptedProvider { _, _ -> error("Must not sample before boundary binds") }
            val runtime = runtimeForTest(
                storage = storage,
                store = store,
                provider = provider,
                turnNotificationCallbacks = object : TurnNotificationCallbacks {},
                recoverInterruptedTurns = mode == "unknown-on-boundary",
            )
            try {
                when (mode) {
                    "cancel-on-clock" -> {
                        assertFailsWith<TurnStopRequested> { runtime.drainControls { acquired++ } }
                        val retained = rawStore.getTurnState(testAgent) as TurnState.Active
                        assertNull(retained.turnClock)
                        assertNull(retained.workBoundary)
                        assertTrue(retained.phase is TurnPhase.Cancelling)
                        assertTrue(storage.getCommitsIn(1L..Long.MAX_VALUE).none { it.commit is Completed.Failure })
                    }
                    "cancel-on-boundary" -> {
                        assertFailsWith<TurnStopRequested> { runtime.drainControls { acquired++ } }
                        assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
                        assertEquals(1, storage.getCommitsIn(1L..Long.MAX_VALUE).count { it.commit is Completed.Failure })
                    }
                    "lost-on-boundary" -> {
                        assertFailsWith<TurnOwnershipLost> { runtime.drainControls { acquired++ } }
                        assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
                        assertTrue(storage.getCommitsIn(1L..Long.MAX_VALUE).none { it.commit is Completed.Failure })
                    }
                    "unknown-on-boundary" -> {
                        assertFailsWith<RecoverableTurnInterruptionException> { runtime.drainControls { acquired++ } }
                        val retained = rawStore.getTurnState(testAgent) as TurnState.Active
                        assertNotNull(retained.turnClock)
                        assertNull(retained.workBoundary)
                        assertTrue(storage.getCommitsIn(1L..Long.MAX_VALUE).none { it.commit is Completed.Failure })
                    }
                }
                assertEquals(0, acquired, mode)
            } finally {
                rawStore.close()
            }
        }
    }

    test("safepoint priority drains notes without binding, defers notes behind terminal await, and flushes notes on stop") {
        // 1. Committed note replayed before ACK keeps one source without opening a turn clock.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            var notifications = 0
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
                override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
            }
            val frontier = storage.currentMainTrackFrontier()
            store.enqueueControl(testAgent, TurnControl.ProgressNote("written", frontier.revertClock, "written"))
            storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, "written", "control:written")
            try {
                runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("No sample expected") }, callbacks).drainControls()
                assertEquals(0L, storage.currentMainTrackFrontier().turnClock.value)
                assertEquals(0, notifications)
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(
                    listOf("written"),
                    storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { (it.commit as? IndexEvent.NoSteer.ProgressNote)?.message },
                )
            } finally {
                store.close()
            }
        }

        // 2. Idle notes drain FIFO without opening a turn clock or leaving a Watchdog entry.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            var notifications = 0
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
                override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
            }
            store.enqueueControl(testAgent, TurnControl.ProgressNote("n1", RevertClock(0), "n1"))
            store.enqueueControl(testAgent, TurnControl.ProgressNote("n2", RevertClock(0), "n2"))
            try {
                runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("No sample expected") }, callbacks).drainControls()
                assertEquals(0L, storage.currentMainTrackFrontier().turnClock.value)
                assertEquals(0, notifications)
                assertEquals(
                    listOf("n1", "n2"),
                    storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { (it.commit as? IndexEvent.NoSteer.ProgressNote)?.message },
                )
                now.addAndGet(30_000L)
                assertTrue(store.claimExpiredWatchdog().isEmpty())
            } finally {
                store.close()
            }
        }

        // 3. PendingSpawnTerminalAwait defers notes until terminal settlement, then flushes notes before Steer.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Parked, Snapshot.PendingTools(listOf(pendingSpawnTerminalAwait("term"))))
            store.enqueueControl(testAgent, TurnControl.ProgressNote("n1", RevertClock(0), "n1"))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> finalReplyGroup("after-term") }, object : TurnNotificationCallbacks {})
            try {
                runtime.drainControls()
                assertEquals(1L, storage.currentMainTrackFrontier().turnClock.value)
                assertEquals(listOf("n1"), store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                now.addAndGet(30_000L)
                assertTrue(store.claimExpiredWatchdog().isEmpty())

                store.enqueueControl(testAgent, steer("input"))
                store.enqueueControl(testAgent, TurnControl.ProgressNote("n2", RevertClock(0), "n2"))
                runtime.drainControls()

                assertEquals(2L, storage.currentMainTrackFrontier().turnClock.value)
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                val order = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull {
                    when (val commit = it.commit) {
                        is StableSpawnTerminal -> "terminal:${commit.callId}"
                        is IndexEvent.NoSteer.ProgressNote -> "note:${commit.message}"
                        is StableUserMessage -> "user:${commit.content.filterIsInstance<ContentItem.InputText>().single().text}"
                        is AssistantMessage.Final -> "final:${commit.text}"
                        else -> null
                    }
                }
                assertEquals(listOf("terminal:term", "note:n1", "note:n2", "user:input", "final:after-term"), order)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }

        // 4. Stop during sampling flushes queued ProgressNote before TurnAborted and Completed.Failure.
        run {
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val errors = mutableListOf<TurnError>()
            val wrappedStore = object : TurnStore by store {
                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                    errors += error
                    store.publishTurnError(agentId, error)
                }
            }
            store.enqueueControl(testAgent, steer("input"))
            val provider = ScriptedProvider { _, _ ->
                store.enqueueControl(testAgent, TurnControl.ProgressNote("last", RevertClock(0), "last"))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                throw CancellationException("stopped during sample")
            }
            try {
                runCatching { runtimeForTest(storage, wrappedStore, provider, object : TurnNotificationCallbacks {}).drainControls() }
                val order = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull {
                    when (val commit = it.commit) {
                        is StableUserMessage -> "user:${commit.content.filterIsInstance<ContentItem.InputText>().single().text}"
                        is IndexEvent.NoSteer.ProgressNote -> "note:${commit.message}"
                        is IndexEvent.Steer.TurnAborted -> "abort"
                        is Completed.Failure -> "failure"
                        else -> null
                    }
                }
                assertEquals(listOf("user:input", "note:last", "abort", "failure"), order)
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(listOf("stop" to "CANCELLED"), errors.map { it.kind to it.code })
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }
    }

    test("safepoint cancellation keeps remaining FIFO controls intact before dequeue and during sample") {
        // 1. Cancellation before dequeue preserves full [Steer, Resume, Reconfigure] FIFO for the next drain.
        run {
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
            var cancelBeforeDequeue = true
            val store = object : TurnStore by rawStore {
                override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
                    val snapshot = rawStore.listRawControlsWithVersion(agentId)
                    val active = rawStore.getTurnState(agentId) as? TurnState.Active
                    if (cancelBeforeDequeue && active?.workBoundary != null && snapshot.entries.isNotEmpty()) {
                        cancelBeforeDequeue = false
                        rawStore.signalCancel(agentId, active.leaseId, TurnStopReason.Cancelled)
                        throw TurnCancellingException()
                    }
                    return snapshot
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            rawStore.enqueueControl(testAgent, steer("s1"))
            rawStore.enqueueControl(testAgent, TurnControl.Resume("r1"))
            rawStore.enqueueControl(testAgent, reconfigureModelControl("cfg1", "m-after-cancel", resume = false))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("Reconfigure pauses before sample") }, object : TurnNotificationCallbacks {})
            try {
                runCatching { runtime.drainControls() }
                assertEquals(listOf("s1", "r1", "cfg1"), rawStore.listControlsWithVersion(testAgent).commands.map { it.commandId })
                assertEquals(1, storage.getCommitsIn(1L..Long.MAX_VALUE).count { it.commit is Completed.Failure })
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))

                runtime.drainControls()
                assertTrue(rawStore.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals("m-after-cancel", storage.currentCodexModel())
                assertTrue(storage.readDurablePosition().paused)
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
            } finally {
                rawStore.close()
            }
        }

        // 2. Cancellation during sample preserves remaining [Steer, Reconfigure] FIFO for the next drain.
        run {
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            store.enqueueControl(testAgent, steer("s1"))
            var cancelled = false
            val provider = ScriptedProvider { _, _ ->
                if (!cancelled) {
                    cancelled = true
                    store.enqueueControl(testAgent, steer("s2"))
                    store.enqueueControl(testAgent, reconfigureModelControl("cfg1", "m-after-s2", resume = false))
                    val active = store.getTurnState(testAgent) as TurnState.Active
                    store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                    throw CancellationException("stopped during sample")
                }
                error("Reconfigure pauses before second sample")
            }
            val runtime = runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {})
            try {
                runCatching { runtime.drainControls() }
                assertEquals(listOf("s2", "cfg1"), store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                assertEquals(1, storage.getCommitsIn(1L..Long.MAX_VALUE).count { it.commit is Completed.Failure })
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))

                runtime.drainControls()
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals("m-after-s2", storage.currentCodexModel())
                assertTrue(storage.readDurablePosition().paused)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }
    }

    test("safepoint ToolPending settles interrupted ordinary tools before FIFO controls and parks remaining AwaitPending") {
        // 1. Interrupted ToolPending settles ordinary tool before draining queued Steer and Reconfigure in strict FIFO.
        run {
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Interrupted, Snapshot.PendingTools(listOf(pendingReadMediaForTest("t1"))))
            store.enqueueControl(testAgent, steer("s1"))
            store.enqueueControl(testAgent, reconfigureModelControl("cfg1", "m-after-tool", resume = false))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("Paused by cfg1") }, object : TurnNotificationCallbacks {})
            try {
                runtime.drainControls()
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                val commits = storage.getCommitsIn(1L..Long.MAX_VALUE).map { it.commit }
                val toolIdx = commits.indexOfFirst { it is AgentCommit.CompletedTool }
                val userIdx = commits.indexOfFirst { it is StableUserMessage }
                assertTrue(toolIdx in 0 until userIdx, "Interrupted ordinary tool must settle before Steer.")
                assertEquals("m-after-tool", storage.currentCodexModel())
                assertTrue(storage.readDurablePosition().paused)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }

        // 2. Mixed ToolPending (Await + ordinary tool) settles only the ordinary tool, parks AwaitPending without Watchdog, then wakes on AwaitTimeout.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(
                TurnStatus.Interrupted,
                Snapshot.PendingTools(listOf(pendingAwait("aw1"), pendingReadMediaForTest("t1"))),
            )
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> finalReplyGroup("after-timeout") }, object : TurnNotificationCallbacks {})
            try {
                runtime.drainControls()
                val midHead = storage.currentHead()
                assertTrue(storage.getStateAt(midHead.revertClock, midHead.headIndex) is AgentState.AwaitPending)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
                now.addAndGet(30_000L)
                assertTrue(store.claimExpiredWatchdog().isEmpty())

                store.enqueueControl(
                    testAgent,
                    TurnControl.AwaitTimeout("aw1-timeout", midHead.revertClock, AwaitTimeoutAnchor.Builtin(midHead.revertClock.value, "aw1")),
                )
                runtime.drainControls()
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                val finals = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? AssistantMessage.Final }
                assertEquals(listOf("after-timeout"), finals.map { it.text })
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }
    }

    test("safepoint AwaitPending parks cleanly without watchdog or leaked children, wakes on Steer or Reconfigure, drains stale controls silently, and rejects Resume") {
        // 1. Model emits await_event draft -> parks AwaitPending with no lease/Watchdog/leaked children -> wakes on Steer.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            store.enqueueControl(testAgent, steer("s1"))
            var sampleCalls = 0
            val provider = ScriptedProvider { _, _ ->
                if (++sampleCalls == 1) {
                    SampleGroup(
                        parts = listOf(AssistantMessage.Commentary(listOf(ContentItem.OutputText("waiting")))),
                        tools = listOf(
                            PendingToolDraft.Await(
                                PendingAwaitIntent("aw-park", arguments = AwaitEventArguments("Wait for wake", 10)),
                            ),
                        ),
                    )
                } else {
                    finalReplyGroup("resumed-after-await")
                }
            }
            val runtime = runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {})
            try {
                val parentJob = currentCoroutineContext()[Job]
                val childrenBefore = parentJob?.children?.toSet().orEmpty()
                runtime.drainControls()
                val leaked = (parentJob?.children?.toSet().orEmpty() - childrenBefore).count { it.isActive }
                assertEquals(0, leaked, "Parking on AwaitPending must not leak active child coroutines.")
                val parkedHead = storage.currentHead()
                assertTrue(storage.getStateAt(parkedHead.revertClock, parkedHead.headIndex) is AgentState.AwaitPending)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
                now.addAndGet(30_000L)
                assertTrue(store.claimExpiredWatchdog().isEmpty())

                store.enqueueControl(testAgent, steer("aw-park-wake"))
                runtime.drainControls()
                assertEquals(2, sampleCalls)
                val finals = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? AssistantMessage.Final }
                assertEquals(listOf("resumed-after-await"), finals.map { it.text })
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }

        // 2. Stale AwaitTimeout and no-op Reconfigure drain silently without advancing turnClock; model-changing Reconfigure settles AwaitPending and parks.
        run {
            val now = AtomicLong(1_000L)
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L, nowMs = now::get)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Parked, Snapshot.PendingTools(listOf(pendingAwait("aw-reconf"))))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("No sample expected") }, object : TurnNotificationCallbacks {})
            try {
                store.enqueueControl(
                    testAgent,
                    TurnControl.AwaitTimeout("stale-to", RevertClock(0), AwaitTimeoutAnchor.Builtin(0L, "other-await")),
                )
                runtime.drainControls()
                assertEquals(1L, storage.currentMainTrackFrontier().turnClock.value)
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())

                store.enqueueControl(testAgent, reconfigureModelControl("cfg-aw", "m-after-aw", resume = false))
                runtime.drainControls()
                assertEquals(2L, storage.currentMainTrackFrontier().turnClock.value)
                assertEquals("m-after-aw", storage.currentCodexModel())
                assertTrue(storage.readDurablePosition().paused)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
                now.addAndGet(30_000L)
                assertTrue(store.claimExpiredWatchdog().isEmpty())

                store.enqueueControl(testAgent, reconfigureModelControl("cfg-noop", "m-after-aw", resume = false))
                runtime.drainControls()
                assertEquals(2L, storage.currentMainTrackFrontier().turnClock.value)
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
            } finally {
                store.close()
            }
        }

        // 3. Steer followed by Reconfigure(resume=false) on AwaitPending follows strict FIFO without sampling.
        run {
            val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Parked, Snapshot.PendingTools(listOf(pendingAwait("aw2"))))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("Reconfigure pauses before sample") }, object : TurnNotificationCallbacks {})
            try {
                store.enqueueControl(testAgent, steer("s1"))
                store.enqueueControl(testAgent, reconfigureModelControl("cfg1", "m-after-await", resume = false))
                runtime.drainControls()
                assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals("m-after-await", storage.currentCodexModel())
                assertTrue(storage.readDurablePosition().paused)
                assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            } finally {
                store.close()
            }
        }

        // 4. RL33 ControlLayer rejects Resume on AwaitPending with PRECONDITION_FAILED without clearing the pending wait.
        run {
            val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
            val errors = mutableListOf<TurnError>()
            val store = object : TurnStore by rawStore {
                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                    errors += error
                    rawStore.publishTurnError(agentId, error)
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            storage.seedTurnAndSeal(TurnStatus.Parked, Snapshot.PendingTools(listOf(pendingAwait("aw-block"))))
            rawStore.enqueueControl(testAgent, TurnControl.Resume("res-blocked"))
            val runtime = runtimeForTest(storage, store, ScriptedProvider { _, _ -> error("No sample expected") }, object : TurnNotificationCallbacks {})
            try {
                runtime.drainControls()
                assertTrue(rawStore.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(listOf("res-blocked" to "PRECONDITION_FAILED"), errors.map { it.commandId to it.code })
                val head = storage.currentHead()
                assertTrue(storage.getStateAt(head.revertClock, head.headIndex) is AgentState.AwaitPending)
                assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
            } finally {
                rawStore.close()
            }
        }
    }

    test("computeRetryDelayMs honors exponential jitter bounds, Retry-After floor, and maxDelayMs cap") {
        val rng = Random(42)
        val first = computeRetryDelayMs(retryNumber = 1, retryAfterMs = null, baseDelayMs = 1_000L, maxDelayMs = 30_000L, random = rng)
        assertTrue(first in 900L..1_100L)
        val withRetryAfter = computeRetryDelayMs(retryNumber = 1, retryAfterMs = 5_000L, baseDelayMs = 1_000L, maxDelayMs = 30_000L, random = rng)
        assertEquals(5_000L, withRetryAfter)
        val capped = computeRetryDelayMs(retryNumber = 20, retryAfterMs = 99_000L, baseDelayMs = 1_000L, maxDelayMs = 30_000L, random = rng)
        assertEquals(30_000L, capped)
    }
}
