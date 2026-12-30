package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.FailureBatchInput
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.provider.llm.CheckpointCommit
import io.github.stream29.kodex.provider.llm.LlmProvider
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.ModelResponse
import io.github.stream29.kodex.provider.llm.ProviderTurn
import io.github.stream29.kodex.provider.llm.RemoteToolWrites
import io.github.stream29.kodex.provider.llm.RequestControl
import io.github.stream29.kodex.provider.llm.RequestWrites
import io.github.stream29.kodex.provider.llm.SteerPreflightResult
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private val defaultTurnRunnerSeeds: List<Long> = (1L..100L).toList()

val turnRunnerSafepointStateMachineTest by testSuite {
    test("model commit rejects Cancelling before entry and finishes a write already in progress") {
        coroutineScope {
            val memory = InMemoryKodexAgentStorage(testSettings, testAgent)
            val frontier = memory.beginTurn().second
            val lease = TurnLeaseId("commit")
            var phase: TurnPhase = TurnPhase.Cancelling()
            val store = object : TurnStore by InMemoryTurnStore(nowMs = { 0L }) {
                override suspend fun getTurnState(agentId: AgentId) = TurnState.Active(lease, frontier.turnClock, phase)
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val storage = object : MutableKodexAgentStorage by memory {
                override suspend fun commitIfAt(
                    revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>, timestamp: Instant, replayThrough: Long?, expectedLeaseId: String?,
                    pendingDrafts: List<PendingToolDraft>?, sourceEventIds: Map<Int, String>,
                    expectedPending: List<PendingRecord>?,
                ): Long {
                    entered.complete(Unit)
                    release.await()
                    return memory.commitIfAt(
                        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough,
                        expectedLeaseId, pendingDrafts, sourceEventIds, expectedPending,
                    )
                }
            }
            val batch = listOf(LlmRequestMeta.Response(1, 1, 1))
            val worker = launch {
                val owner = TurnOwner(
                    storage, store, testAgent, lease, frontier, currentCoroutineContext().job,
                    ControlsMirror(store, testAgent, lease), Clock.System, turnStreamSink = null,
                    admission = scriptedAdmission,
                )
                assertFailsWith<TurnStopRequested> { owner.commitModelResponse(frontier, batch) }
                assertFalse(entered.isCompleted)
                phase = TurnPhase.Running
                owner.commitModelResponse(frontier, batch)
            }
            entered.await()
            worker.cancel()
            release.complete(Unit)
            worker.join()
            assertEquals(batch.single(), memory.getCommitsIn(
                1L..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest),
            ).single().commit)
        }
    }

    test("successLowerBoundFor uses I in E, J only in E+1, and avoids overflow") {
        val bigRevertClock = RevertClock(9_007_199_254_740_993L)
        val withTail = TurnWorkBoundary(bigRevertClock, mainTrackIndex = 10L, revertedHeadIndex = 7L)
        assertEquals(10L, withTail.successLowerBoundFor(bigRevertClock))
        assertEquals(7L, withTail.successLowerBoundFor(RevertClock(bigRevertClock.value + 1L)))
        assertNull(withTail.successLowerBoundFor(RevertClock(bigRevertClock.value + 2L)))
        assertNull(withTail.successLowerBoundFor(RevertClock(bigRevertClock.value - 1L)))

        val withoutTail = TurnWorkBoundary(RevertClock(5L), mainTrackIndex = 10L, revertedHeadIndex = null)
        assertEquals(10L, withoutTail.successLowerBoundFor(RevertClock(5L)))
        assertNull(withoutTail.successLowerBoundFor(RevertClock(6L)))

        val maxRevertClock = TurnWorkBoundary(RevertClock(Long.MAX_VALUE), mainTrackIndex = 10L, revertedHeadIndex = 7L)
        assertEquals(10L, maxRevertClock.successLowerBoundFor(RevertClock(Long.MAX_VALUE)))
        assertNull(maxRevertClock.successLowerBoundFor(RevertClock(0L)))
    }

    test("late cancellation preserves same-turn committed success across final, explicit, compacted, release collision, takeover and repeated success") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)
        val cases = listOf<Triple<String, suspend RequestWrites.(InMemoryTurnStore) -> RequestFinish, String>>(
            Triple("final", { store ->
                commitModelResponse(currentFrontier(), listOf(final))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                RequestFinish.Finish
            }, "direct"),
            Triple("explicit-plus-transparent", { store ->
                commitModelResponse(currentFrontier(), listOf(Completed.Success))
                commit(currentFrontier(), listOf(CompactionPoint.Pruned(emptyList())))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("stop-reason"))
                RequestFinish.Finish
            }, "direct"),
            Triple("compacted-plus-transparent", { store ->
                commitModelResponse(currentFrontier(), listOf(CompactionPoint.Summary("sum", commandId = "c1"), Completed.Success))
                commit(currentFrontier(), listOf(CompactionPoint.Repaired(emptyList())))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                RequestFinish.Finish
            }, "direct"),
            Triple("repeated-success", { store ->
                commitModelResponse(currentFrontier(), listOf(final))
                commit(currentFrontier(), listOf(user))
                commitModelResponse(currentFrontier(), listOf(final))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                RequestFinish.Finish
            }, "direct"),
            Triple("release-collision", { _ ->
                commitModelResponse(currentFrontier(), listOf(final))
                RequestFinish.Finish
            }, "release"),
            Triple("watchdog-takeover", { store ->
                commitModelResponse(currentFrontier(), listOf(final))
                val active = store.getTurnState(testAgent) as TurnState.Active
                store.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("boom"))
                RequestFinish.Finish
            }, "takeover"),
        )
        for ((name, script, mode) in cases) {
            val now = AtomicLong(1_000L)
            val rawStore = InMemoryTurnStore(nowMs = now::get)
            val errors = mutableListOf<TurnError>()
            var completedCalls = 0
            var failedCalls = 0
            var terminatedCalls = 0
            var collide = mode == "release"
            val trailing = TurnControl.Resume("keep-queued")
            val store = object : TurnStore by rawStore {
                override suspend fun finishTurnIfIdle(
                    agentId: AgentId, leaseId: TurnLeaseId, expectedControlsVersion: Long, preserveSealedStream: Boolean,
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
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val seedFrontier = storage.beginTurn().second
            storage.commitIfAt(seedFrontier.revertClock, seedFrontier.turnClock, seedFrontier.mainTrackIndex, listOf(user))
            storage.stopTurn(seedFrontier.turnClock)
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { completedCalls++ }
                override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) { failedCalls++ }
                override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { terminatedCalls++ }
            }
            val provider = ScriptedProvider {
                val finish = script(rawStore)
                if (mode != "release") rawStore.enqueueControl(testAgent, trailing)
                if (mode == "takeover") {
                    now.addAndGet(30_000L)
                    val claim = rawStore.claimExpiredWatchdog().single()
                    assertTrue(rawStore.wakeWatchdogWorkIfClaimed(claim))
                    throw CancellationException("worker lost lease")
                }
                finish
            }
            val runtime = runtimeForTest(storage, store, provider, callbacks)
            runCatching { runtime.drainControls() }
            if (mode == "takeover") runtime.drainControls()

            val commits = storage.getCommitsIn(1L..Long.MAX_VALUE)
            assertTrue(commits.none { it.commit is Completed.Failure }, "$name must not emit Completed.Failure")
            assertTrue(commits.none { it.commit is IndexEvent.Steer.TurnAborted }, "$name must not emit TurnAborted")
            assertTrue(errors.isEmpty(), "$name must not publish TurnError")
            assertEquals(0, failedCalls, "$name must not invoke onTurnFailed")
            assertEquals(0, completedCalls, "$name must not invoke onTurnCompleted")
            if (mode != "takeover") assertEquals(1, terminatedCalls, "$name must invoke onTurnTerminated")
            assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent), name)
            val stop = storage.currentTurnStop()
            assertEquals(stop.turnClock, stop.lastStopped, name)
            assertEquals(listOf(trailing), rawStore.listControlsWithVersion(testAgent).commands, name)
            rawStore.close()
        }
    }

    test("protected commit landing before cancellation failure write skips opposite failure") {
        val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
        val errors = mutableListOf<TurnError>()
        var failedCalls = 0
        val store = object : TurnStore by rawStore {
            override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                errors += error
                rawStore.publishTurnError(agentId, error)
            }
        }
        val memory = InMemoryKodexAgentStorage(testSettings, testAgent)
        val seed = memory.beginTurn().second
        memory.commitIfAt(
            seed.revertClock, seed.turnClock, seed.mainTrackIndex,
            listOf(StableUserMessage(listOf(ContentItem.InputText("u")))),
        )
        memory.stopTurn(seed.turnClock)
        var injected = false
        val storage = object : MutableKodexAgentStorage by memory {
            override suspend fun commitFailureBatchIfAt(
                revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex,
                batch: FailureBatchInput, timestamp: Instant, expectedLeaseId: String?,
            ): FailureBatchReceipt {
                if (!injected && batch.commits.any { it is Completed.Failure }) {
                    injected = true
                    val at = memory.currentMainTrackFrontier()
                    memory.commitIfAt(
                        at.revertClock, at.turnClock, at.mainTrackIndex,
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("won")), phase = MessagePhase.FinalAnswer)),
                    )
                }
                return memory.commitFailureBatchIfAt(
                    revertClock, turnClock, mainTrackIndex, batch, timestamp, expectedLeaseId,
                )
            }
        }
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) { failedCalls++ }
        }
        val provider = ScriptedProvider {
            val active = rawStore.getTurnState(testAgent) as TurnState.Active
            rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
            throw CancellationException("stopped")
        }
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
        rawStore.close()
    }

    test("cancellation still fails once for old success, subsequent input or resume, real pending, or pre-commit stop") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("old")), phase = MessagePhase.FinalAnswer)
        val cases = listOf("old-success", "new-input", "new-resume", "pending-await", "pre-commit")
        for (caseName in cases) {
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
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
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val seed = storage.beginTurn().second
            val seedCommits = when (caseName) {
                "old-success" -> listOf(user, final)
                else -> listOf(user)
            }
            storage.commitIfAt(seed.revertClock, seed.turnClock, seed.mainTrackIndex, seedCommits)
            storage.stopTurn(seed.turnClock)
            if (caseName == "old-success") {
                rawStore.enqueueControl(testAgent, TurnControl.Resume("next-turn"))
            }
            val callbacks = object : TurnNotificationCallbacks {
                override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) { failedCalls++ }
            }
            val provider = ScriptedProvider {
                when (caseName) {
                    "new-input" -> {
                        commitModelResponse(currentFrontier(), listOf(final))
                        commit(currentFrontier(), listOf(user))
                    }
                    "new-resume" -> {
                        commitModelResponse(currentFrontier(), listOf(final))
                        commit(currentFrontier(), listOf(Resume()))
                    }
                    "pending-await" -> {
                        commitModelResponse(currentFrontier(), listOf(final))
                        commit(currentFrontier(), listOf(Snapshot.PendingTools(listOf(pendingAwait("aw-real")))))
                    }
                    "pre-commit" -> Unit
                    "old-success" -> error("Should cancel before sampling")
                }
                val active = rawStore.getTurnState(testAgent) as TurnState.Active
                rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Failed("reason-1"))
                RequestFinish.Finish
            }
            runCatching { runtimeForTest(storage, store, provider, callbacks).drainControls() }
            val failures = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? Completed.Failure }
            assertEquals(1, failures.size, "$caseName must emit exactly one Completed.Failure")
            assertEquals(TurnAbortReason.Failed, failures.single().abortReason, caseName)
            assertEquals(listOf("EXECUTION_FAILED"), errors.map { it.code }, caseName)
            assertEquals(1, failedCalls, caseName)
            assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent), caseName)
            val stop = storage.currentTurnStop()
            assertEquals(stop.turnClock, stop.lastStopped, caseName)
            rawStore.close()
        }
    }

    test("steer preflight rejection flipping to cancellation keeps the steer queued without replacing rejection with failure") {
        val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
        val errors = mutableListOf<TurnError>()
        val store = object : TurnStore by rawStore {
            override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                errors += error
                rawStore.publishTurnError(agentId, error)
            }
        }
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val first = steer("s1")
        val second = steer("s2")
        rawStore.enqueueControl(testAgent, first)
        var sampled = false
        val provider = object : LlmProvider {
            override val admission = scriptedAdmission
            override suspend fun retire(agentId: AgentId) = Unit
            override fun openTurn(
                agentId: AgentId,
                specs: List<ToolSpec>,
                writes: RequestWrites,
                control: RequestControl,
                remote: RemoteToolWrites,
            ): LlmTurn = object : LlmTurn {
                override suspend fun beforeConsumeSteer(settings: KodexAgentSettings, controlsVersion: Long): SteerPreflightResult {
                    if (sampled) {
                        val active = rawStore.getTurnState(testAgent) as TurnState.Active
                        rawStore.signalCancel(testAgent, active.leaseId, TurnStopReason.Cancelled)
                        throw ProviderUnavailableException("test-provider", "media offline")
                    }
                    return SteerPreflightResult.Ready
                }

                override suspend fun requestLlm(
                    settings: KodexAgentSettings,
                    turn: ProviderTurn,
                    prefix: AgentContextPrefixSource,
                    workspacePrefix: AgentContextPrefixSource,
                ): ModelResponse {
                    sampled = true
                    writes.commitModelResponse(
                        writes.currentFrontier(),
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)),
                    )
                    rawStore.enqueueControl(testAgent, second)
                    return ModelResponse(RequestFinish.Finish, batch = null)
                }

                override suspend fun compact(
                    settings: KodexAgentSettings,
                    prefix: AgentContextPrefixSource,
                    commandId: String,
                    checkpoint: CheckpointCommit,
                ): Long = error("Unexpected compaction.")

                override suspend fun reconfigure(
                    frontier: MainTrackFrontier,
                    source: KodexAgentSettings,
                    target: KodexAgentSettings,
                    prefixSource: AgentContextPrefixSource,
                    frozenPending: List<PendingRecord>,
                    settled: List<AgentCommit.CompletedTool>,
                    resume: Boolean,
                    commandId: String,
                    revalidateTarget: (suspend () -> Unit)?,
                    resolvedPrevious: LlmConfig.Responses?,
                    replayThrough: Long?,
                ): SwitchLlmResult = error("Unexpected reconfigure.")

                override fun reset() = Unit
                override fun close() = Unit
            }
        }
        runCatching { runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {}).drainControls() }
        assertTrue(sampled)
        assertEquals(listOf(second), rawStore.listControlsWithVersion(testAgent).commands)
        val commits = storage.getCommitsIn(1L..Long.MAX_VALUE)
        assertTrue(commits.none { it.commit is Completed.Failure })
        assertTrue(commits.none { it.commit is IndexEvent.Steer.TurnAborted })
        assertTrue(errors.isEmpty())
        assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
        val stop = storage.currentTurnStop()
        assertEquals(stop.turnClock, stop.lastStopped)
        rawStore.close()
    }

    test("revert rejection stays on I in E, second revert overwrites J, and E+1 distinguishes preserved from newly written success") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)

        // Subcase 1: rejected revert writes J=1, cancellation in E still uses I=3 and emits failure.
        run {
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val observedBoundaries = mutableListOf<TurnWorkBoundary>()
            var cancelOnFinish = true
            val store = object : TurnStore by rawStore {
                override suspend fun transitionTurnState(
                    agentId: AgentId, expected: TurnState.Active, next: TurnState.Active,
                ): Boolean {
                    next.workBoundary?.let(observedBoundaries::add)
                    return rawStore.transitionTurnState(agentId, expected, next)
                }

                override suspend fun finishTurnIfIdle(
                    agentId: AgentId, leaseId: TurnLeaseId, expectedControlsVersion: Long, preserveSealedStream: Boolean,
                ): Boolean {
                    if (cancelOnFinish) {
                        cancelOnFinish = false
                        rawStore.signalCancel(agentId, leaseId, TurnStopReason.Cancelled)
                        throw TurnCancellingException()
                    }
                    return rawStore.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion, preserveSealedStream)
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val seed = storage.beginTurn().second
            storage.commitIfAt(seed.revertClock, seed.turnClock, seed.mainTrackIndex, listOf(user))
            val atFinal = storage.currentMainTrackFrontier()
            storage.commitIfAt(atFinal.revertClock, atFinal.turnClock, atFinal.mainTrackIndex, listOf(final))
            storage.stopTurn(seed.turnClock)
            rawStore.enqueueControl(testAgent, TurnControl.Revert("r-bad", RevertClock(0), untilExclusive = 2L, resume = true))
            val provider = ScriptedProvider { error("Should stay at Completed.Success after rejected revert") }
            runCatching { runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {}).drainControls() }
            assertEquals(
                listOf(TurnWorkBoundary(RevertClock(0), 3L, null), TurnWorkBoundary(RevertClock(0), 3L, 1L)),
                observedBoundaries.distinct(),
            )
            val failures = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? Completed.Failure }
            assertEquals(1, failures.size)
            assertEquals(TurnAbortReason.Cancelled, failures.single().abortReason)
            rawStore.close()
        }

        // Subcase 2: rejected revert writes J=1, second revert overwrites J=2 and writes new Completed.Success at 3 > 2.
        run {
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val observedBoundaries = mutableListOf<TurnWorkBoundary>()
            var collide = true
            val store = object : TurnStore by rawStore {
                override suspend fun transitionTurnState(
                    agentId: AgentId, expected: TurnState.Active, next: TurnState.Active,
                ): Boolean {
                    next.workBoundary?.let(observedBoundaries::add)
                    return rawStore.transitionTurnState(agentId, expected, next)
                }

                override suspend fun releaseAndWake(
                    agentId: AgentId, leaseId: TurnLeaseId, stopSettled: Boolean, wakeEvenIfIdle: Boolean,
                    preserveSealedStream: Boolean,
                ): TurnReleasePhase {
                    if (collide && !stopSettled) {
                        collide = false
                        rawStore.signalCancel(agentId, leaseId, TurnStopReason.Cancelled)
                    }
                    return rawStore.releaseAndWake(agentId, leaseId, stopSettled, wakeEvenIfIdle, preserveSealedStream)
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val seed = storage.beginTurn().second
            storage.commitIfAt(seed.revertClock, seed.turnClock, seed.mainTrackIndex, listOf(user))
            val atFinal = storage.currentMainTrackFrontier()
            storage.commitIfAt(atFinal.revertClock, atFinal.turnClock, atFinal.mainTrackIndex, listOf(final))
            storage.stopTurn(seed.turnClock)
            rawStore.enqueueControl(testAgent, TurnControl.Revert("r-bad", RevertClock(0), untilExclusive = 2L, resume = true))
            rawStore.enqueueControl(testAgent, TurnControl.Revert("r-good", RevertClock(0), untilExclusive = 3L, resume = false))
            val provider = ScriptedProvider { error("Should not sample during revert") }
            runCatching { runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {}).drainControls() }
            assertEquals(
                listOf(
                    TurnWorkBoundary(RevertClock(0), 3L, null),
                    TurnWorkBoundary(RevertClock(0), 3L, 1L),
                    TurnWorkBoundary(RevertClock(0), 3L, 2L),
                ),
                observedBoundaries.distinct(),
            )
            assertEquals(RevertClock(1), storage.currentHead().revertClock)
            assertTrue(storage.getCommitsIn(1L..Long.MAX_VALUE).none { it.commit is Completed.Failure })
            rawStore.close()
        }

        // Subcase 3: revert preserving only old Final at 3 <= J=3 emits failure when cancelled in E+1.
        run {
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val observedBoundaries = mutableListOf<TurnWorkBoundary>()
            var collide = true
            val store = object : TurnStore by rawStore {
                override suspend fun transitionTurnState(
                    agentId: AgentId, expected: TurnState.Active, next: TurnState.Active,
                ): Boolean {
                    next.workBoundary?.let(observedBoundaries::add)
                    return rawStore.transitionTurnState(agentId, expected, next)
                }

                override suspend fun releaseAndWake(
                    agentId: AgentId, leaseId: TurnLeaseId, stopSettled: Boolean, wakeEvenIfIdle: Boolean,
                    preserveSealedStream: Boolean,
                ): TurnReleasePhase {
                    if (collide && !stopSettled) {
                        collide = false
                        rawStore.signalCancel(agentId, leaseId, TurnStopReason.Cancelled)
                    }
                    return rawStore.releaseAndWake(agentId, leaseId, stopSettled, wakeEvenIfIdle, preserveSealedStream)
                }
            }
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val seed = storage.beginTurn().second
            storage.commitIfAt(seed.revertClock, seed.turnClock, seed.mainTrackIndex, listOf(user))
            val at2 = storage.currentMainTrackFrontier()
            storage.commitIfAt(at2.revertClock, at2.turnClock, at2.mainTrackIndex, listOf(final))
            val at3 = storage.currentMainTrackFrontier()
            storage.commitIfAt(at3.revertClock, at3.turnClock, at3.mainTrackIndex, listOf(user))
            storage.stopTurn(seed.turnClock)
            rawStore.enqueueControl(testAgent, TurnControl.Revert("r-keep", RevertClock(0), untilExclusive = 4L, resume = false))
            val provider = ScriptedProvider { error("Should not sample during revert") }
            runCatching { runtimeForTest(storage, store, provider, object : TurnNotificationCallbacks {}).drainControls() }
            assertEquals(
                listOf(TurnWorkBoundary(RevertClock(0), 4L, null), TurnWorkBoundary(RevertClock(0), 4L, 3L)),
                observedBoundaries.distinct(),
            )
            assertEquals(RevertClock(1), storage.currentHead().revertClock)
            val failures = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull { it.commit as? Completed.Failure }
            assertEquals(1, failures.size)
            assertEquals(TurnAbortReason.Cancelled, failures.single().abortReason)
            rawStore.close()
        }
    }

    test("workBoundary binding CAS failure aborts before onLeaseAcquired without business failure") {
        val user = StableUserMessage(listOf(ContentItem.InputText("u")))
        val final = AssistantMessage.Final(listOf(ContentItem.OutputText("old")), phase = MessagePhase.FinalAnswer)
        for (mode in listOf("cancel-on-boundary", "lost-on-boundary", "unknown-on-boundary", "cancel-on-clock")) {
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            var acquired = 0
            val store = object : TurnStore by rawStore {
                override suspend fun transitionTurnState(
                    agentId: AgentId, expected: TurnState.Active, next: TurnState.Active,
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
            val seed = storage.beginTurn().second
            storage.commitIfAt(seed.revertClock, seed.turnClock, seed.mainTrackIndex, listOf(user, final))
            storage.stopTurn(seed.turnClock)
            rawStore.enqueueControl(testAgent, TurnControl.Resume("next"))
            val provider = ScriptedProvider { error("Must not sample before boundary binds") }
            val runtime = runtimeForTest(
                storage,
                store,
                provider,
                object : TurnNotificationCallbacks {},
                recoverInterruptedTurns = mode == "unknown-on-boundary",
            )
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
                    // Without a bound workBoundary, cancellation follows original settlement rather than treating old success as new.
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
            rawStore.close()
        }
    }

    stateMachineSuite(
        name = "TurnRunner safepoint priority and AwaitPending lease release",
        modelFactory = { SafepointOracleModel() },
        sutFactory = { createTurnRunnerSut() },
        actions = ::generateSafepointTrace,
        applyModel = { model, action -> model.apply(action) },
        applySut = { sut, action -> sut.apply(action) },
        observeModel = { model -> model.observe() },
        observeSut = { sut -> sut.observe() },
        invariants = listOf(
            // Invariant 1: Lease ownership parity with TurnStore state.
            { model, sut ->
                assertEquals(TurnState.NotActive, sut.rawStore.getTurnState(testAgent))
            },
            // Durable state and turn_clock agree with the reference model.
            { model, sut ->
                val frontier = sut.storage.currentMainTrackFrontier()
                assertEquals(model.turnClock, frontier.turnClock.value, "Durable turnClock mismatch")
                assertEquals(model.effectivePhase(), projectPhase(sut.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)))
            },
            // No leaked child coroutines after Drain, including AwaitPending lease release.
            { _, sut ->
                assertEquals(0, sut.leakedChildrenCount, "TurnRunner must not leave resident child coroutines after drainControls")
            },
        ),
        edgeCases = safepointEdgeCases(),
        seeds = defaultTurnRunnerSeeds,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        closeSut = { sut -> sut.close() },
    )

}

private enum class ObservedPhase {
    Empty,
    Resuming,
    UserMessage,
    ToolPending,
    AwaitPending,
    ToolCompleted,
    AssistantFinal,
    Error,
}

private enum class CancelPoint {
    None,
    BeforeDequeue,
    DuringSample,
}

private sealed interface SampleOutcome {
    data object Finish : SampleOutcome
    data class ParkAwait(val callId: String) : SampleOutcome
}

private enum class StepOutcome {
    Ok,
    Finished,
    ParkedAwait,
    Cancelled,
    AlreadyActive,
    WatchdogEvictedLease,
    WatchdogClaimedQueued,
    WatchdogNoEntry,
}

private sealed interface TurnRunnerAction {
    data class EnqueueNote(val id: String, val committedBeforeAck: Boolean = false) : TurnRunnerAction
    data class InjectTerminalAwait(val callId: String) : TurnRunnerAction
    data class EnqueueSteer(val id: String) : TurnRunnerAction
    data class EnqueueResume(val id: String) : TurnRunnerAction
    data class EnqueueReconfigure(val id: String, val model: String) : TurnRunnerAction
    data class InjectPendingTool(val callId: String) : TurnRunnerAction
    data class InjectPendingAwait(val callId: String) : TurnRunnerAction
    data class EnqueueAwaitTimeout(val id: String, val callId: String) : TurnRunnerAction
    data class Drain(
        val cancelPoint: CancelPoint = CancelPoint.None,
        val sampleOutcome: SampleOutcome = SampleOutcome.Finish,
        val noteBeforeStop: String? = null,
    ) : TurnRunnerAction
    data object WatchdogEvict : TurnRunnerAction
}

private data class TurnRunnerObservation(
    val commits: List<String>,
    val phase: ObservedPhase,
    val queue: List<String>,
    val consumed: List<String>,
    val leaseHeld: Boolean,
    val turnClock: Long,
    val activeModel: String,
    val sampleInputs: List<List<String>>,
    val errorCodes: List<Pair<String, String>>,
    val lastOutcome: StepOutcome,
)

private sealed interface QueuedCmd {
    val id: String
    data class Note(override val id: String) : QueuedCmd
    data class Steer(override val id: String) : QueuedCmd
    data class AwaitTimeout(override val id: String, val callId: String) : QueuedCmd
    data class Resume(override val id: String) : QueuedCmd
    data class Reconfigure(override val id: String, val model: String) : QueuedCmd
}

/**
 * Independent pure-Kotlin reference state machine for TurnRunner's safepoint priority:
 *   1. Before binding a turn, parked states discard the stale timeout prefix; cancellation preempts the remaining FIFO
 *   2. ToolPending defers non-Revert controls until ordinary tools are settled
 *   3. Notes precede ordinary inputs but follow terminal settlement. Stop flushes notes before abort.
 *   4. ReconfigureExecution(resume=false) settles AwaitPending atomically, persists pausedThrough for runnable/settled states, and parks
 * AwaitPending parks without a lease or watchdog entry and wakes via an event.
 */
private class SafepointOracleModel {
    private enum class WatchdogState { None, QueuedWork, ExpiredTurnClaim }

    private var basePhase: ObservedPhase = ObservedPhase.Empty
    private var paused: Boolean = false
    private val pendingTools = mutableSetOf<String>()
    private var pendingAwait: String? = null
    private var terminalAwait: String? = null
    private val commits = mutableListOf<String>()
    private val queue = mutableListOf<QueuedCmd>()
    private val consumed = mutableListOf<String>()
    private val admittedIds = mutableSetOf<String>()
    var leaseHeld: Boolean = false
        private set
    private var watchdogState: WatchdogState = WatchdogState.None
    var turnClock: Long = 0L
        private set
    private var activeModel: String = "test-model"
    private val sampleInputs = mutableListOf<List<String>>()
    private val errorCodes = mutableListOf<Pair<String, String>>()
    private var lastOutcome: StepOutcome = StepOutcome.Ok

    fun effectivePhase(): ObservedPhase = when {
        pendingTools.isNotEmpty() -> ObservedPhase.ToolPending
        pendingAwait != null || terminalAwait != null -> ObservedPhase.AwaitPending
        else -> basePhase
    }

    private fun canRequestLlm(phase: ObservedPhase): Boolean =
        phase == ObservedPhase.UserMessage || phase == ObservedPhase.ToolCompleted || phase == ObservedPhase.Resuming

    private fun settleOrdinaryTools() {
        if (pendingTools.isNotEmpty()) {
            pendingTools.clear()
            paused = false
            basePhase = ObservedPhase.ToolCompleted
        }
    }

    private fun flushNotes() {
        for (note in queue.filterIsInstance<QueuedCmd.Note>()) {
            consumed += note.id
            if ("note:${note.id}" !in commits) commits += "note:${note.id}"
        }
        queue.removeAll { it is QueuedCmd.Note }
    }

    private fun settleTerminal() {
        terminalAwait?.let { commits += "terminal:$it" }
        terminalAwait = null
    }

    private fun cancelActiveTurn() {
        settleTerminal()
        flushNotes()
        commits += "abort"
        commits += "failure"
        if (pendingTools.isNotEmpty() || pendingAwait != null) {
            pendingTools.clear()
            pendingAwait = null
        }
        paused = false
        basePhase = ObservedPhase.Error
        errorCodes += "stop" to "CANCELLED"
        leaseHeld = false
        watchdogState = if (queue.isNotEmpty()) WatchdogState.QueuedWork else WatchdogState.None
        lastOutcome = StepOutcome.Cancelled
    }

    fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueNote -> {
                enqueue(QueuedCmd.Note(action.id))
                if (action.committedBeforeAck) commits += "note:${action.id}"
            }
            is TurnRunnerAction.InjectTerminalAwait -> {
                terminalAwait = action.callId
                turnClock++
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueSteer -> enqueue(QueuedCmd.Steer(action.id))
            is TurnRunnerAction.EnqueueResume -> enqueue(QueuedCmd.Resume(action.id))
            is TurnRunnerAction.EnqueueReconfigure -> enqueue(QueuedCmd.Reconfigure(action.id, action.model))
            is TurnRunnerAction.InjectPendingTool -> {
                if (!leaseHeld && action.callId !in pendingTools) {
                    pendingTools += action.callId
                    if (turnClock > 0L) turnClock++
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (!leaseHeld && pendingAwait == null) {
                    pendingAwait = action.callId
                    if (turnClock > 0L) turnClock++
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueAwaitTimeout -> enqueue(QueuedCmd.AwaitTimeout(action.id, action.callId))
            is TurnRunnerAction.Drain -> applyDrain(action.cancelPoint, action.sampleOutcome, action.noteBeforeStop)
            TurnRunnerAction.WatchdogEvict -> {
                lastOutcome = when {
                    leaseHeld -> {
                        leaseHeld = false
                        watchdogState = WatchdogState.ExpiredTurnClaim
                        StepOutcome.WatchdogEvictedLease
                    }
                    watchdogState == WatchdogState.ExpiredTurnClaim -> StepOutcome.WatchdogEvictedLease
                    watchdogState == WatchdogState.QueuedWork -> StepOutcome.WatchdogClaimedQueued
                    else -> StepOutcome.WatchdogNoEntry
                }
            }
        }
    }

    private fun enqueue(cmd: QueuedCmd) {
        if (admittedIds.add(cmd.id)) {
            queue += cmd
        }
        if (!leaseHeld && queue.isNotEmpty()) {
            watchdogState = WatchdogState.QueuedWork
        }
        lastOutcome = StepOutcome.Ok
    }

    private fun applyDrain(cancelPoint: CancelPoint, initialSampleOutcome: SampleOutcome, noteBeforeStop: String?) {
        if (leaseHeld) {
            lastOutcome = StepOutcome.AlreadyActive
            return
        }
        val initialPhase = effectivePhase()
        if (initialPhase == ObservedPhase.Error && queue.isEmpty()) return park(initialPhase)
        var fastPathHandled = false
        var draining = false
        while (true) {
            val prePhase = effectivePhase()
            val canSilentPark = prePhase == ObservedPhase.Empty ||
                prePhase == ObservedPhase.AssistantFinal ||
                prePhase == ObservedPhase.Error ||
                prePhase == ObservedPhase.AwaitPending ||
                (canRequestLlm(prePhase) && paused)
            val selectedIndex = when {
                prePhase == ObservedPhase.ToolPending -> -1
                terminalAwait != null -> queue.indexOfFirst { it !is QueuedCmd.Note }
                else -> queue.indexOfFirst { it is QueuedCmd.Note }.takeIf { it >= 0 }
                    ?: queue.indexOfFirst { it !is QueuedCmd.Note }
            }
            val candidate = queue.getOrNull(selectedIndex)
            val checkingIsolation = candidate is QueuedCmd.Reconfigure ||
                (candidate is QueuedCmd.Note && queue.any { it is QueuedCmd.Reconfigure })
            val parked = (checkingIsolation || draining) &&
                prePhase != ObservedPhase.ToolPending && (prePhase != ObservedPhase.Resuming || paused)
            if (!canSilentPark && !parked) break
            if (selectedIndex < 0) {
                if (!fastPathHandled && queue.isEmpty()) break
                return park(prePhase)
            }
            when (val cmd = queue[selectedIndex]) {
                is QueuedCmd.Note -> {
                    consumed += queue.removeAt(selectedIndex).id
                    if ("note:${cmd.id}" !in commits) commits += "note:${cmd.id}"
                    fastPathHandled = true
                }
                is QueuedCmd.Reconfigure -> {
                    if (!parked || cmd.model != activeModel || (canRequestLlm(prePhase) && !paused)) break
                    draining = true
                    consumed += queue.removeAt(selectedIndex).id
                    fastPathHandled = true
                }
                is QueuedCmd.AwaitTimeout -> {
                    if (prePhase == ObservedPhase.AwaitPending && cmd.callId == pendingAwait) break
                    consumed += queue.removeAt(selectedIndex).id
                    fastPathHandled = true
                }
                is QueuedCmd.Steer, is QueuedCmd.Resume -> break
            }
        }
        turnClock++
        leaseHeld = true
        watchdogState = WatchdogState.QueuedWork

        val pendingSampleInputs = mutableListOf<String>()
        var cancelBeforeDequeueArmed = cancelPoint == CancelPoint.BeforeDequeue
        var cancelDuringSampleArmed = cancelPoint == CancelPoint.DuringSample
        var nextSampleOutcome = initialSampleOutcome

        while (true) {
            val phase = effectivePhase()
            if (cancelBeforeDequeueArmed && queue.isNotEmpty()) {
                // Top of drain loop checks active turn and reads controls before selectRunnable; Cancelling preempts here.
                cancelActiveTurn()
                return
            }
            if (phase != ObservedPhase.ToolPending && terminalAwait == null) flushNotes()
            if (terminalAwait != null && queue.firstOrNull { it !is QueuedCmd.Note } is QueuedCmd.Steer) {
                settleTerminal()
                pendingAwait = null
                basePhase = ObservedPhase.ToolCompleted
                continue
            }
            val candidateIndex: Int = when {
                phase == ObservedPhase.ToolPending -> -1
                else -> queue.indexOfFirst { it !is QueuedCmd.Note }
            }

            if (candidateIndex >= 0) {
                val cmd = queue.removeAt(candidateIndex)
                consumed += cmd.id
                when (cmd) {
                    is QueuedCmd.Note -> error("Notes drain separately")
                    is QueuedCmd.Steer -> {
                        commits += "user:${cmd.id}"
                        if (phase == ObservedPhase.AwaitPending) {
                            pendingAwait = null
                        }
                        paused = false
                        basePhase = ObservedPhase.UserMessage
                        pendingSampleInputs += cmd.id
                        continue
                    }
                    is QueuedCmd.AwaitTimeout -> {
                        if (phase == ObservedPhase.AwaitPending && pendingAwait == cmd.callId) {
                            pendingAwait = null
                            paused = false
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        continue
                    }
                    is QueuedCmd.Resume -> {
                        val postPhase = effectivePhase()
                        if (canRequestLlm(postPhase) || postPhase == ObservedPhase.AssistantFinal || postPhase == ObservedPhase.Error) {
                            paused = false
                            basePhase = ObservedPhase.Resuming
                        }
                        continue
                    }
                    is QueuedCmd.Reconfigure -> {
                        val currentPhase = effectivePhase()
                        val hadPending = pendingAwait != null || terminalAwait != null
                        if (cmd.model == activeModel) {
                            if (canRequestLlm(currentPhase) && !paused) {
                                paused = true
                                leaseHeld = false
                                watchdogState = if (queue.isNotEmpty()) WatchdogState.QueuedWork else WatchdogState.None
                                lastOutcome = StepOutcome.Finished
                                return
                            }
                            continue
                        }
                        settleTerminal()
                        if (pendingAwait != null) {
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        activeModel = cmd.model
                        // ReconfigureExecution(resume=false) persists pausedThrough for runnable/settled states and parks.
                        paused = canRequestLlm(currentPhase) || hadPending
                        leaseHeld = false
                        watchdogState = if (queue.isNotEmpty()) WatchdogState.QueuedWork else WatchdogState.None
                        lastOutcome = StepOutcome.Finished
                        return
                    }
                }
            }

            val phaseAfterCmd = effectivePhase()
            if (phaseAfterCmd == ObservedPhase.ToolPending) {
                settleOrdinaryTools()
                pendingSampleInputs.clear()
                continue
            }

            if (canRequestLlm(phaseAfterCmd)) {
                if (paused) {
                    return park(phaseAfterCmd)
                }
                if (cancelDuringSampleArmed) {
                    noteBeforeStop?.let { enqueue(QueuedCmd.Note(it)) }
                    // Priority 1: Cancelling preempts during sampling; remaining queue stays untouched.
                    cancelActiveTurn()
                    return
                }
                sampleInputs += pendingSampleInputs.toList()
                pendingSampleInputs.clear()
                when (val outcome = nextSampleOutcome) {
                    SampleOutcome.Finish -> {
                        basePhase = ObservedPhase.AssistantFinal
                    }
                    is SampleOutcome.ParkAwait -> {
                        nextSampleOutcome = SampleOutcome.Finish
                        pendingAwait = outcome.callId
                    }
                }
                continue
            }

            return park(phaseAfterCmd)
        }
    }

    private fun park(phase: ObservedPhase) {
        leaseHeld = false
        watchdogState = WatchdogState.None
        lastOutcome = if (phase == ObservedPhase.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
    }

    fun observe(): TurnRunnerObservation = TurnRunnerObservation(
        commits = commits.toList(),
        phase = effectivePhase(),
        queue = queue.map { it.id },
        consumed = consumed.toList(),
        leaseHeld = leaseHeld,
        turnClock = turnClock,
        activeModel = activeModel,
        sampleInputs = sampleInputs.toList(),
        errorCodes = errorCodes.toList(),
        lastOutcome = lastOutcome,
    )
}

private class DrainSignals : TurnNotificationCallbacks {
    var wakes = 0
    var notifications = 0
    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
}

private class HookedTurnStore(
    val delegate: InMemoryTurnStore,
) : TurnStore by delegate {
    var cancelBeforeNextDequeue: Boolean = false
    val consumed = mutableListOf<String>()
    val recordedErrors = mutableListOf<Pair<String, String>>()

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        val snapshot = delegate.listRawControlsWithVersion(agentId)
        val state = delegate.getTurnState(agentId) as? TurnState.Active
        if (cancelBeforeNextDequeue && state?.turnClock != null && snapshot.entries.isNotEmpty()) {
            cancelBeforeNextDequeue = false
            delegate.signalCancel(agentId, state.leaseId)
            throw TurnCancellingException()
        }
        return snapshot
    }

    override suspend fun ackControl(
        agentId: AgentId, leaseId: TurnLeaseId, rawToken: String, expectedVersion: Long?, expectedIndex: Int?,
    ): Boolean {
        val snapshot = delegate.listRawControlsWithVersion(agentId)
        val acknowledged = delegate.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
        if (acknowledged) {
            val entry = snapshot.entries.firstOrNull { it.rawToken == rawToken }
            if (entry is QueuedControlEntry.Valid) consumed += entry.control.commandId
        }
        return acknowledged
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        val id = if (error.kind == "stop") "stop" else error.commandId
        recordedErrors += id to error.code
        delegate.publishTurnError(agentId, error)
    }
}

private class TurnRunnerSut(
    val runtime: AgentRuntime,
    val rawStore: InMemoryTurnStore,
    val store: HookedTurnStore,
    val storage: MutableKodexAgentStorage,
    val nowMs: AtomicLong,
    private val sampleInputs: MutableList<List<String>>,
    private val nextSampleState: SampleController,
    private val signals: DrainSignals,
) {
    var lastOutcome: StepOutcome = StepOutcome.Ok
        private set
    var leakedChildrenCount: Int = 0
        private set

    suspend fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueNote -> {
                val frontier = storage.currentMainTrackFrontier()
                rawStore.enqueueControl(testAgent, TurnControl.ProgressNote(action.id, frontier.revertClock, action.id))
                if (action.committedBeforeAck) {
                    storage.appendProgressNoteIfAt(
                        frontier.revertClock, frontier.turnClock, action.id, "control:${action.id}",
                    )
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectTerminalAwait -> {
                val frontier = storage.beginTurn().second
                try {
                    storage.append(Snapshot.PendingTools(listOf(pendingSpawnTerminalAwait(action.callId))))
                } finally {
                    storage.stopTurn(frontier.turnClock)
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueSteer -> {
                rawStore.enqueueControl(testAgent, steer(action.id))
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueResume -> {
                rawStore.enqueueControl(testAgent, TurnControl.Resume(action.id))
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueReconfigure -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution(
                        action.id,
                        null,
                        Target(config = LlmConfig.Codex("test-provider", OpenAiModelId(action.model), ReasoningEffort.Medium)),
                        resume = false,
                    ),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingTool -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getPendingToolsAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingReadMedia && it.callId == action.callId }) {
                        val snapshot = Snapshot.PendingTools(current + pendingReadMediaForTest(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val (_, nextFrontier) = storage.beginTurn(frontier.turnClock)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot))
                            storage.stopTurn(nextFrontier.turnClock)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getPendingToolsAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingAwait }) {
                        val snapshot = Snapshot.PendingTools(current + pendingAwait(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val (_, nextFrontier) = storage.beginTurn(frontier.turnClock)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot))
                            storage.stopTurn(nextFrontier.turnClock)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueAwaitTimeout -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.AwaitTimeout(action.id, storage.currentHead().revertClock, AwaitTimeoutAnchor.Builtin(storage.currentHead().revertClock.value, action.callId)),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.Drain -> {
                val queue = rawStore.listControlsWithVersion(testAgent).commands
                val before = storage.currentMainTrackFrontier()
                val silent = queue.isNotEmpty() && queue.all { it is TurnControl.ProgressNote } &&
                    when (storage.getStateAt(before.revertClock, before.mainTrackIndex)) {
                        AgentState.Empty, is AgentState.AwaitPending, is AgentState.Completed -> true
                        else -> false
                    }
                val wakes = signals.wakes
                val notifications = signals.notifications
                nextSampleState.noteBeforeStop = action.noteBeforeStop
                store.cancelBeforeNextDequeue = action.cancelPoint == CancelPoint.BeforeDequeue
                nextSampleState.cancelDuringSample = action.cancelPoint == CancelPoint.DuringSample
                nextSampleState.nextOutcome = action.sampleOutcome
                val parentJob = currentCoroutineContext()[Job]
                val childrenBefore = parentJob?.children?.toSet().orEmpty()
                lastOutcome = try {
                    runtime.drainControls()
                    val head = storage.currentHead()
                    val phase = storage.getStateAt(head.revertClock, head.headIndex)
                    if (phase is AgentState.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
                } catch (_: TurnAlreadyActiveException) {
                    StepOutcome.AlreadyActive
                } catch (_: TurnCancellingException) {
                    StepOutcome.Cancelled
                } catch (_: CancellationException) {
                    StepOutcome.Cancelled
                } finally {
                    store.cancelBeforeNextDequeue = false
                    nextSampleState.cancelDuringSample = false
                    nextSampleState.nextOutcome = SampleOutcome.Finish
                    val childrenAfter = parentJob?.children?.toSet().orEmpty()
                    leakedChildrenCount = (childrenAfter - childrenBefore).count { it.isActive }
                }
                if (silent) {
                    assertEquals(before, storage.currentMainTrackFrontier())
                    assertEquals(wakes, signals.wakes)
                    assertEquals(notifications, signals.notifications)
                }
            }
            TurnRunnerAction.WatchdogEvict -> {
                nowMs.addAndGet(30_000L)
                val claims = rawStore.claimExpiredWatchdog()
                lastOutcome = when {
                    claims.isEmpty() -> StepOutcome.WatchdogNoEntry
                    claims.single().expiredTurn != null -> StepOutcome.WatchdogEvictedLease
                    else -> {
                        // Complete queued-only Watchdog handoff so subsequent Drain can acquire a turn lease.
                        rawStore.wakeWatchdogWorkIfClaimed(claims.single())
                        StepOutcome.WatchdogClaimedQueued
                    }
                }
            }
        }
    }

    suspend fun observe(): TurnRunnerObservation {
        val frontier = storage.currentMainTrackFrontier()
        val state = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        val model = ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value.model.value
        val commands = rawStore.listControlsWithVersion(testAgent).commands.map { it.commandId }
        val leaseHeld = rawStore.getTurnState(testAgent) is TurnState.Active
        val sources = mutableSetOf<String>()
        val commits = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull {
            when (val commit = it.commit) {
                is ArchivedLog.SwitchEvidence -> error("A control appended an archive-only log.")
                is StableSpawnTerminal -> "terminal:${commit.callId}"
                is IndexEvent.NoSteer.ProgressNote -> {
                    sources += "control:${commit.message}"
                    "note:${commit.message}"
                }
                is StableUserMessage -> "user:${commit.content.filterIsInstance<ContentItem.InputText>().single().text}"
                is IndexEvent.Steer.TurnAborted -> "abort"
                is Completed.Failure -> "failure"
                else -> null
            }
        }
        if (sources.isNotEmpty()) assertEquals(sources.toSet(), storage.findCommittedSourceEventIds(sources, frontier.revertClock))
        return TurnRunnerObservation(
            commits = commits,
            phase = projectPhase(state),
            queue = commands,
            consumed = store.consumed.toList(),
            leaseHeld = leaseHeld,
            turnClock = frontier.turnClock.value,
            activeModel = model,
            sampleInputs = sampleInputs.toList(),
            errorCodes = store.recordedErrors.toList(),
            lastOutcome = lastOutcome,
        )
    }

    fun close() {
        rawStore.close()
    }
}

private class SampleController {
    var noteBeforeStop: String? = null
    var cancelDuringSample: Boolean = false
    var nextOutcome: SampleOutcome = SampleOutcome.Finish
}

private fun createTurnRunnerSut(
    sampleStopReason: TurnStopReason = TurnStopReason.Cancelled,
): TurnRunnerSut {
    val now = AtomicLong(1_000L)
    val signals = DrainSignals()
    val rawStore = InMemoryTurnStore(nowMs = now::get, onWakeup = { signals.wakes++ })
    val hookedStore = HookedTurnStore(rawStore)
    val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
    val sampleInputs = mutableListOf<List<String>>()
    val controller = SampleController()
    val provider = ScriptedProvider { turn ->
        if (controller.cancelDuringSample) {
            controller.cancelDuringSample = false
            controller.noteBeforeStop?.let {
                rawStore.enqueueControl(testAgent, TurnControl.ProgressNote(it, currentFrontier().revertClock, it))
            }
            val active = rawStore.getTurnState(testAgent) as? TurnState.Active
            if (active != null) {
                rawStore.signalCancel(testAgent, active.leaseId, sampleStopReason)
            }
            awaitCancellation()
        }
        val frontier = currentFrontier()
        val b = turn.beforeInputsIndex
        val texts = if (b != null && b < frontier.mainTrackIndex) {
            storage.getCommitsIn(
                (b + 1)..frontier.mainTrackIndex,
                setOf(CommitType.IndexEventSteer),
                frontier.revertClock,
            ).mapNotNull { it.commit as? StableUserMessage }.map { msg ->
                msg.content.filterIsInstance<ContentItem.InputText>().single().text
            }
        } else {
            emptyList()
        }
        sampleInputs += texts
        when (val outcome = controller.nextOutcome) {
            SampleOutcome.Finish -> {
                commitModelResponse(
                    frontier,
                    listOf(
                        AssistantMessage.Final(
                            listOf(ContentItem.OutputText("ok-${sampleInputs.size}")),
                            phase = MessagePhase.FinalAnswer,
                        ),
                    ),
                )
                RequestFinish.Finish
            }
            is SampleOutcome.ParkAwait -> {
                controller.nextOutcome = SampleOutcome.Finish
                commitModelResponse(frontier, listOf(Snapshot.PendingTools(listOf(pendingAwait(outcome.callId)))))
                RequestFinish.Continue
            }
        }
    }

    val runtime = runtimeForTest(
        storage = storage,
        store = hookedStore,
        provider = provider,
        turnNotificationCallbacks = signals,
    )
    return TurnRunnerSut(runtime, rawStore, hookedStore, storage, now, sampleInputs, controller, signals)
}

private fun projectPhase(state: AgentState): ObservedPhase = when (state) {
    AgentState.Empty -> ObservedPhase.Empty
    AgentState.UserMessage -> ObservedPhase.UserMessage
    is AgentState.ToolPending -> ObservedPhase.ToolPending
    is AgentState.AwaitPending -> ObservedPhase.AwaitPending
    AgentState.ToolCompleted -> ObservedPhase.ToolCompleted
    AgentState.Completed.Success -> ObservedPhase.AssistantFinal
    AgentState.AssistantCommentary -> error("Unexpected AssistantCommentary in safepoint suite")
    AgentState.Resuming -> ObservedPhase.Resuming
    is AgentState.Completed.Failure -> ObservedPhase.Error
}

private fun pendingReadMediaForTest(id: String) = PendingReadMedia(
    callId = id,
    arguments = ReadMediaToolArguments(path = "step-$id.png"),
)

private fun safepointEdgeCases(): Map<String, List<TurnRunnerAction>> = linkedMapOf(
    "committed-note-replayed-before-ack-keeps-one-source" to listOf(
        TurnRunnerAction.EnqueueNote("written", committedBeforeAck = true),
        TurnRunnerAction.Drain(),
    ),
    "idle-notes-drain-fifo-without-binding" to listOf(
        TurnRunnerAction.EnqueueNote("n1"),
        TurnRunnerAction.EnqueueNote("n2"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "terminal-parks-notes-until-settlement-before-steer" to listOf(
        TurnRunnerAction.InjectTerminalAwait("term"),
        TurnRunnerAction.EnqueueNote("n1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("input"),
        TurnRunnerAction.EnqueueNote("n2"),
        TurnRunnerAction.Drain(),
    ),
    "stop-during-sample-flushes-note-before-abort-and-failure" to listOf(
        TurnRunnerAction.EnqueueSteer("input"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.DuringSample, noteBeforeStop = "last"),
        TurnRunnerAction.WatchdogEvict,
    ),
    "cancelling-preempts-before-dequeue-keeps-fifo-queue" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-cancel"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.BeforeDequeue),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.Drain(),
    ),
    "cancelling-preempts-during-sample-keeps-remaining-fifo" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-s2"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.DuringSample),
        TurnRunnerAction.Drain(),
    ),
    "cancelling-preempts-toolpending-resume-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.BeforeDequeue),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-only-first-resume-bypasses-leading-steers" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueResume("r2"),
        TurnRunnerAction.EnqueueSteer("s3"),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-resume-bypasses-mixed-prefix-before-timeout-settlement" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw"),
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueAwaitTimeout("timeout", "aw"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-non-steer-before-resume-blocks-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-blocked"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-head-reconfigure-settles-legacy-pending-and-runs-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-settled-legacy"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg2", "m-applied"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-reconfigure-settles-and-parks-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-reconf"),
        TurnRunnerAction.EnqueueReconfigure("cfg-aw", "m-after-aw"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "mixed-legacy-tool-and-await-reconfigure-settles-both-and-parks" to listOf(
        TurnRunnerAction.InjectPendingTool("legacy-t"),
        TurnRunnerAction.InjectPendingAwait("legacy-aw"),
        TurnRunnerAction.EnqueueReconfigure("cfg-mixed", "m-mixed"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "reconfigure-steer-and-steer-reconfigure-and-consecutive-reconfigure" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-seq"),
        TurnRunnerAction.EnqueueReconfigure("cfg-a", "m-a"),
        TurnRunnerAction.EnqueueSteer("s-mid"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b", "m-b"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b-noop", "m-b"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-mixed-await-resume-transitions-to-awaitpending-and-releases-lease" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw1"),
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueAwaitTimeout("aw1-timeout", "aw1"),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-parks-releases-lease-no-watchdog-and-wakes-on-event" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.Drain(sampleOutcome = SampleOutcome.ParkAwait("aw-park")),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("aw-park-wake"),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-steer-preempts-parked-await-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw2"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-await"),
        TurnRunnerAction.Drain(),
    ),
    "strict-fifo-when-idle-no-resume-bypass" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-mid"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueSteer("s3"),
        TurnRunnerAction.Drain(),
    ),
)

private fun generateSafepointTrace(random: Random): List<TurnRunnerAction> {
    val length = random.nextInt(12, 25)
    var seq = 0
    val models = listOf("model-a", "model-b", "model-c")
    val waitCalls = mutableListOf("unmatched")
    return List(length) {
        val id = "cmd-${++seq}"
        when (random.nextInt(100)) {
            in 0..21 -> TurnRunnerAction.EnqueueSteer("s-$id")
            in 22..35 -> TurnRunnerAction.EnqueueResume("r-$id")
            in 36..44 -> TurnRunnerAction.EnqueueResume("retry-$id")
            in 45..54 -> TurnRunnerAction.EnqueueReconfigure("cfg-$id", models[random.nextInt(models.size)])
            in 55..63 -> TurnRunnerAction.InjectPendingTool("tool-$id")
            in 64..70 -> TurnRunnerAction.InjectPendingAwait("await-$id".also(waitCalls::add))
            in 71..77 -> TurnRunnerAction.EnqueueAwaitTimeout("timeout-$id", waitCalls.random(random))
            in 78..91 -> {
                val cancel = when (random.nextInt(10)) {
                    0 -> CancelPoint.BeforeDequeue
                    1 -> CancelPoint.DuringSample
                    else -> CancelPoint.None
                }
                val sample = if (cancel == CancelPoint.None && random.nextInt(4) == 0) {
                    SampleOutcome.ParkAwait("park-$id".also(waitCalls::add))
                } else {
                    SampleOutcome.Finish
                }
                TurnRunnerAction.Drain(cancelPoint = cancel, sampleOutcome = sample)
            }
            else -> TurnRunnerAction.WatchdogEvict
        }
    }
}
