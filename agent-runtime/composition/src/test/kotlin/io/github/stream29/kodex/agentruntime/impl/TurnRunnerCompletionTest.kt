package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

private val completionRequired = ResumeReason.SubagentCompletionRequired

val turnRunnerCompletionTest by testSuite {
    test("ACP samples again after a final answer, then a silent completion finishes without error") {
        coroutineScope {
            val turns = mutableListOf<ProviderTurn>()
            var outcome: AgentCompletionOutcome? = null
            val provider = ScriptedProvider { turn ->
                turns += turn
                when (turns.size) {
                    1 -> append(listOf(finalAnswer()))
                    2 -> outcome = AgentCompletionOutcome.Success
                    else -> error("Completed ACP child must not sample again")
                }
                RequestFinish.Finish
            }
            fixture(storage = acpStorage(), acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
                isSubagent = true, readCompletionStatus = { outcome },
            ) { f ->
                f.drain(steer("finish the task"))
                assertEquals(listOf(null, completionRequired), turns.map { it.resumeReason })
                assertEquals(null, turns.last().beforeInputsIndex)
                f.assertCompletionQuiet()
            }
        }
    }

    test("a skipped ACP request and an empty durable phase do not arm completion recovery") {
        coroutineScope {
            var samples = 0
            val acp = ScriptedProvider { ++samples; RequestFinish.Skipped }
            fixture(storage = acpStorage(), acpFactory = AcpProviderFactory { _, _, _, _ -> acp },
                isSubagent = true, readCompletionStatus = { null },
            ) { f ->
                f.drain(TurnControl.Resume("empty"), steer("skip this request"))
                assertEquals(1, samples)
                f.assertCompletionQuiet()
            }
        }
    }

    test("ordinary root finish and subsequent empty wake do not query completion status") {
        coroutineScope {
            var reads = 0
            var samples = 0
            fixture(ScriptedProvider {
                ++samples
                append(listOf(finalAnswer()))
                RequestFinish.Finish
            }, readCompletionStatus = { ++reads; null }) { f ->
                f.drain(steer("root input"))
                f.drain()
                assertEquals(1, samples)
                assertEquals(0, reads)
                f.assertCompletionQuiet()
            }
        }
    }

    test("maintenance runs before reminder while a real Resume withdraws reminder without being dropped") {
        for (mode in listOf("aborted", "compact_only", "compact_and_resume")) coroutineScope {
            val reasons = mutableListOf<ResumeReason?>()
            val order = mutableListOf<String>()
            var readsAfterFinish = 0
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val provider = compactingProvider { turn ->
                reasons += turn.resumeReason
                when (reasons.size) {
                    1 -> {
                        append(listOf(if (mode == "aborted") StableTurnAborted(TurnAbortReason.Cancelled, "cancelled") else finalAnswer()))
                        if (mode == "aborted") f.store.enqueueControl(testAgent, TurnControl.Compact("compact-after-abort", null))
                    }
                    2 -> {
                        if (mode == "compact_and_resume") {
                            order += "resume sample"
                            append(listOf(finalAnswer()))
                        } else {
                            order += "completion sample"
                            outcome = AgentCompletionOutcome.Success
                        }
                    }
                    3 -> {
                        order += "completion sample"
                        outcome = AgentCompletionOutcome.Success
                    }
                    else -> error("Unexpected sampling")
                }
                RequestFinish.Finish
            }.also { it.onCompact = { order += "compact" } }
            fixture(provider, isSubagent = true, readCompletionStatus = {
                if (mode != "aborted" && reasons.size == 1 && ++readsAfterFinish == 2) {
                    f.store.enqueueControl(testAgent, TurnControl.Compact("compact-before-send", null))
                    if (mode == "compact_and_resume") {
                        f.store.enqueueControl(testAgent, TurnControl.Resume("late-resume", reason = ResumeReason.RecoveryAfterDisconnect))
                    }
                }
                outcome
            }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                when (mode) {
                    "aborted" -> {
                        assertEquals(listOf<ResumeReason?>(null), reasons)
                        assertEquals(listOf("compact"), order)
                    }
                    "compact_only" -> {
                        assertEquals(listOf(null, completionRequired), reasons)
                        assertEquals(listOf("compact", "completion sample"), order)
                    }
                    "compact_and_resume" -> {
                        assertEquals(listOf(null, ResumeReason.RecoveryAfterDisconnect, completionRequired), reasons)
                        assertEquals(listOf("compact", "resume sample", "completion sample"), order)
                    }
                }
                f.assertCompletionQuiet()
            }
        }
    }

    test("a real finish survives queued compaction and execution reconfiguration") {
        coroutineScope {
            val reasons = mutableListOf<ResumeReason?>()
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val provider = compactingProvider { turn ->
                reasons += turn.resumeReason
                when (reasons.size) {
                    1 -> {
                        append(listOf(finalAnswer()))
                        f.store.enqueueControl(testAgent, TurnControl.Compact("after-finish", null))
                        f.store.enqueueControl(testAgent, reconfigureCompletionTest())
                    }
                    2 -> outcome = AgentCompletionOutcome.Success
                    else -> error("Unexpected sampling")
                }
                RequestFinish.Finish
            }
            fixture(provider, isSubagent = true, readCompletionStatus = { outcome }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(listOf(null, completionRequired), reasons)
                assertEquals(1, provider.compactions)
                f.assertCompletionQuiet()
            }
        }
    }

    test("the send fence sees a new A-track ask, parks an await, and gives a real steer priority") {
        for (input in listOf("ask", "await", "steer")) coroutineScope {
            val turns = mutableListOf<ProviderTurn>()
            var readsAfterFinish = 0
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("next", "Next step", "Which next step?")))
            val await = pendingAwait("parked")
            val takeOver = steer("take over")
            fixture(ScriptedProvider { turn ->
                turns += turn
                when (turns.size) {
                    1 -> append(listOf(finalAnswer()))
                    2 -> outcome = AgentCompletionOutcome.Success
                    else -> error("Unexpected sampling")
                }
                RequestFinish.Finish
            }, isSubagent = true, readCompletionStatus = {
                if (turns.size == 1) when (++readsAfterFinish) {
                    1 -> if (input == "await") {
                        val activeLease = (f.store.getTurnState(testAgent) as TurnState.Active).leaseId.value
                        val at = f.storage.currentMainTrackFrontier()
                        f.storage.commitIfAt(at.revertClock, at.turnClock, at.mainTrackIndex, listOf(UnstableSnapshot(listOf(await))), expectedLeaseId = activeLease)
                    } else Unit
                    2 -> when (input) {
                        "ask" -> f.storage.createAskUser(questions)
                        "steer" -> f.store.enqueueControl(testAgent, takeOver)
                        else -> Unit
                    }
                    else -> Unit
                }
                outcome
            }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(if (input == "steer") 2 else 1, turns.size, input)
                if (input == "steer") {
                    val b = requireNotNull(turns.last().beforeInputsIndex)
                    val persisted = f.storage.getCommitsIn(
                        (b + 1)..f.storage.latestIndex(),
                        AgentCommitType.InboundSteerTypes,
                    ).map { it.commit }
                    assertEquals(takeOver.events, persisted)
                    assertEquals(null, turns.last().resumeReason)
                }
                if (input == "await") assertEquals(listOf(await), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                f.assertCompletionQuiet()
            }
        }
    }

    test("only a deferred completion request retains its reason across a concurrent reconfiguration") {
        for (acp in listOf(false, true)) for (result in listOf(RequestFinish.Deferred, RequestFinish.Continue)) coroutineScope {
            val turns = mutableListOf<ProviderTurn>()
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val provider = ScriptedProvider { turn ->
                turns += turn
                when (turns.size) {
                    1 -> {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    2 -> {
                        if (result == RequestFinish.Continue) {
                            append(listOf(if (acp) StableAssistantMessage(
                                listOf(ContentItem.OutputText("partial ACP output")), phase = MessagePhase.Commentary,
                            ) else StableSummaryCompaction("compacted before preemption")))
                        }
                        f.store.enqueueControl(testAgent, reconfigureCompletionTest())
                        observePreemptingControl().first()
                        result
                    }
                    3 -> {
                        outcome = AgentCompletionOutcome.Success
                        RequestFinish.Finish
                    }
                    else -> error("Unexpected sampling")
                }
            }
            fixture(provider, storage = if (acp) acpStorage() else InMemoryKodexAgentStorage(testSettings, testAgent),
                acpFactory = if (acp) AcpProviderFactory { _, _, _, _ -> provider } else null,
                isSubagent = true, readCompletionStatus = { outcome },
            ) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                val expected = if (result == RequestFinish.Deferred) completionRequired else ResumeReason.ExecutionReconfigured
                assertEquals(listOf(null, completionRequired, expected), turns.map { it.resumeReason })
                f.assertCompletionQuiet()
            }
        }
    }

    test("real preemption resets the seven-attempt no-progress counter while fake Deferred without controls fails at eight") {
        coroutineScope {
            // Case 1: Real queued control dequeued on attempt 8 resets noProgress so 16 total attempts succeed.
            run {
                var samples = 0
                lateinit var f: RuntimeFixture
                val provider = ScriptedProvider {
                    when (++samples) {
                        in 1..7, in 9..15 -> RequestFinish.Continue
                        8 -> {
                            f.store.enqueueControl(testAgent, reconfigureCompletionTest())
                            RequestFinish.Deferred
                        }
                        16 -> RequestFinish.Skipped
                        else -> error("Unexpected sampling")
                    }
                }
                fixture(provider, isSubagent = true, readCompletionStatus = { null }) { runtime ->
                    f = runtime
                    f.drain(steer("initial"))
                    assertEquals(16, samples)
                    f.assertCompletionQuiet()
                }
            }

            // Case 2: Repeated Deferred with no queued control cannot evade the 8-attempt no-progress limit.
            run {
                var samples = 0
                val provider = ScriptedProvider {
                    ++samples
                    RequestFinish.Deferred
                }
                fixture(provider, isSubagent = true, readCompletionStatus = { null }) { f ->
                    val failure = assertFailsWith<IllegalStateException> { f.drain(steer("initial")) }
                    assertTrue(failure.message.orEmpty().contains("no progress"))
                    assertEquals(8, samples)
                }
            }
        }
    }

    test("deferred completion reminder never arms ordinary continuation if completed or ask opens during reconfiguration") {
        for (interrupter in listOf("complete", "ask")) coroutineScope {
            val turns = mutableListOf<ProviderTurn>()
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val askQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Check", "Proceed?")))
            val hooks = object : ExecutionReconfigureHooks by ExecutionReconfigureHooks.NoOp {
                override suspend fun onReconfigured(
                    agentId: AgentId,
                    previous: KodexAgentSettings,
                    applied: KodexAgentSettings,
                    continuationReused: Boolean,
                ) {
                    if (interrupter == "complete") outcome = AgentCompletionOutcome.Success
                    else f.storage.createAskUser(askQuestions)
                }
            }
            val provider = ScriptedProvider { turn ->
                turns += turn
                when (turns.size) {
                    1 -> {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    2 -> {
                        // Leave a requestable phase (Commentary) before deferral to prove ordinary continuation was NOT armed.
                        append(listOf(StableAssistantMessage(
                            listOf(ContentItem.OutputText("partial reminder output")), phase = MessagePhase.Commentary,
                        )))
                        f.store.enqueueControl(testAgent, reconfigureCompletionTest())
                        observePreemptingControl().first()
                        RequestFinish.Deferred
                    }
                    else -> error("Deferred reminder must not fall back to an ordinary continuation sample ($interrupter)")
                }
            }
            fixture(provider, reconfigureHooks = hooks, isSubagent = true, readCompletionStatus = { outcome }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(listOf(null, completionRequired), turns.map { it.resumeReason })
                f.assertCompletionQuiet()
            }
        }
    }

    test("R10: reconfigure settling an await revokes any pending completion reminder and resumes with ExecutionReconfigured") {
        coroutineScope {
            val turns = mutableListOf<ProviderTurn>()
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val provider = ScriptedProvider { turn ->
                turns += turn
                when (turns.size) {
                    1 -> {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    2 -> {
                        // Reminder deferred after parking a real await, then ReconfigureExecution settles the await.
                        append(listOf(UnstableSnapshot(listOf(pendingAwait("await-revokes-reminder")))))
                        f.store.enqueueControl(testAgent, reconfigureCompletionTest())
                        RequestFinish.Deferred
                    }
                    3 -> {
                        outcome = AgentCompletionOutcome.Success
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    else -> error("Unexpected extra sample after reminder revocation")
                }
            }
            fixture(provider, isSubagent = true, readCompletionStatus = { outcome }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(
                    listOf(null, completionRequired, ResumeReason.ExecutionReconfigured),
                    turns.map { it.resumeReason },
                )
                assertEquals(ContinuationObligation.SettledWork, turns.last().continuationObligation)
                f.assertCompletionQuiet()
            }
        }
    }

    test("completedLlmFinish resets after skipped idle check and on ClearPending so later maintenance does not re-trigger reminder") {
        coroutineScope {
            // Case 1: Idle check skips because of an open AskUser and resets completedLlmFinish = false.
            InMemoryTurnStore().use { rawStore ->
                mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                    ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                        val askQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Wait", "Approve?")))
                        var samples = 0
                        val provider = compactingProvider {
                            ++samples
                            append(listOf(finalAnswer()))
                            createAskUser(askQuestions, AskUserDeliveryMode.SteerTurn)
                            RequestFinish.Finish
                        }
                        var interceptedFinish = false
                        val store = object : TurnStore by rawStore {
                            override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean {
                                if (!interceptedFinish) {
                                    interceptedFinish = true
                                    // Clear the AskUser and queue Compact right after the skipped idle check.
                                    storage.cancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected)
                                    rawStore.enqueueControl(agentId, TurnControl.Compact("compact-after-skip", null))
                                    return false
                                }
                                return rawStore.finishTurnIfIdle(agentId, leaseId)
                            }
                        }
                        val runtime = runtimeForTest(
                            storage, store, catalog, client, provider = provider,
                            isSubagent = true, readCompletionStatus = { null },
                        )
                        rawStore.enqueueControl(testAgent, steer("ask and finish"))
                        runtime.drainControls()
                        assertEquals(1, samples)
                        assertEquals(1, provider.compactions)
                    }
                }
            }

            // Case 2: ClearPending resets completedLlmFinish = false before a following Compact.
            var samples = 0
            lateinit var f: RuntimeFixture
            val provider = compactingProvider {
                ++samples
                append(listOf(finalAnswer()))
                f.store.enqueueControl(testAgent, TurnControl.ClearPending("clear-resets-finish", null))
                f.store.enqueueControl(testAgent, TurnControl.Compact("compact-after-clear", null))
                RequestFinish.Finish
            }
            fixture(provider, isSubagent = true, readCompletionStatus = { null }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(1, samples)
                assertEquals(1, provider.compactions)
                f.assertCompletionQuiet()
            }
        }
    }

    test("in-flight completion reminder already inside provider is never cancelled by concurrent complete") {
        coroutineScope {
            val enteredReminder = CompletableDeferred<Unit>()
            val finishReminder = CompletableDeferred<Unit>()
            var outcome: AgentCompletionOutcome? = null
            val reasons = mutableListOf<ResumeReason?>()
            val provider = ScriptedProvider { turn ->
                reasons += turn.resumeReason
                when (reasons.size) {
                    1 -> {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    2 -> {
                        enteredReminder.complete(Unit)
                        finishReminder.await()
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    else -> error("Completed subagent must not trigger a second reminder")
                }
            }
            fixture(provider, isSubagent = true, readCompletionStatus = { outcome }) { f ->
                val worker = async { f.drain(steer("initial")) }
                try {
                    withTimeout(5_000) { enteredReminder.await() }
                    outcome = AgentCompletionOutcome.Success
                } finally {
                    finishReminder.complete(Unit)
                }
                withTimeout(5_000) { worker.await() }
                assertEquals(listOf(null, completionRequired), reasons)
                f.assertCompletionQuiet()
            }
        }
    }

    test("an already completed subagent still samples from Steer, background events, Resume, and Continue without reminder") {
        for (initiallyCompleted in listOf(true, false)) coroutineScope {
            var outcome = AgentCompletionOutcome.Failure.takeIf { initiallyCompleted }
            val turns = mutableListOf<ProviderTurn>()
            fixture(ScriptedProvider { turn ->
                turns += turn
                outcome = AgentCompletionOutcome.Failure
                if (turns.size == 1) RequestFinish.Continue
                else {
                    append(listOf(finalAnswer()))
                    RequestFinish.Finish
                }
            }, isSubagent = true, readCompletionStatus = { outcome }) { f ->
                f.storage.append(steer("existing replayable input").events.single())
                val background = TurnControl.Steer("bg-child", events = listOf(StableSubagentCompletedEvent(AgentId(202))))
                f.drain(steer("ordinary input"))
                f.drain(background, TurnControl.Resume("ordinary-resume"))
                // 1) Steer -> Continue -> 2) continuation -> Finish (no reminder because completed)
                // 3) background Steer -> Finish (no reminder because completed)
                // 4) Resume on AssistantFinal does not sample, but is never rejected/short-circuited before checking phase.
                assertEquals(3, turns.size)
                assertTrue(turns.none { it.resumeReason == completionRequired })
                val b = requireNotNull(turns.last().beforeInputsIndex)
                val persistedBg = f.storage.getCommitsIn(
                    (b + 1)..f.storage.latestIndex(),
                    AgentCommitType.InboundSteerTypes,
                ).map { it.commit }
                assertEquals(background.events, persistedBg)
                f.assertCompletionQuiet()
            }
        }
    }

    test("completion, Stop, and execution failure never close the ACP bridge registry") {
        for (mode in listOf("idle_complete", "stop", "execution_failure")) coroutineScope {
            val backing = acpStorage()
            var outcome: AgentCompletionOutcome? = if (mode == "idle_complete") AgentCompletionOutcome.Success else null
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun commitIfAt(
                    revertClock: RevertClock,
                    turnClock: TurnClock,
                    mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>,
                    timestamp: Instant,
                    replayThrough: Int?,
                    expectedLeaseId: String?,
                    pendingDrafts: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft>?,
                    sourceEventIds: Map<Int, String>,
                ): Int = backing.commitIfAt(
                    revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough, expectedLeaseId, pendingDrafts, sourceEventIds,
                ).also {
                    // Simulate a subagent concurrently marked completed when StableError lands.
                    if (commits.any { it is StableError }) outcome = AgentCompletionOutcome.Failure
                }
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var bridgeClosures = 0
            val provider = ScriptedProvider { turn ->
                when (mode) {
                    "idle_complete" -> {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    }
                    else -> if (turn.resumeReason != completionRequired) {
                        append(listOf(finalAnswer()))
                        RequestFinish.Finish
                    } else {
                        entered.complete(Unit)
                        release.await()
                        if (mode == "stop") awaitCancellation() else error("provider execution failed")
                    }
                }
            }
            val registry = recordingBridge { bridgeClosures++ }
            fixture(
                storage = storage,
                acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
                acpBridgeRegistry = registry,
                isSubagent = true,
                readCompletionStatus = { outcome },
            ) { f ->
                if (mode == "idle_complete") {
                    f.drain(steer("completed subagent still runs"))
                    assertEquals(0, bridgeClosures)
                    f.assertCompletionQuiet()
                } else {
                    val worker = async {
                        if (mode == "stop") assertFailsWith<CancellationException> { f.drain(steer("initial")) }
                        else assertFailsWith<IllegalStateException> { f.drain(steer("initial")) }
                    }
                    try {
                        withTimeout(5_000) { entered.await() }
                        val active = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                        if (mode == "stop") assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, active.leaseId))
                    } finally {
                        release.complete(Unit)
                    }
                    withTimeout(5_000) { worker.await() }
                    assertEquals(0, bridgeClosures, "Completion/Stop/failure must never close ACP bridge ($mode)")
                    assertEquals(if (mode == "stop") "CANCELLED" else "EXECUTION_FAILED", f.errors.single().code)
                    assertEquals(1, f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).size)
                    assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
            }
        }
    }
}

internal fun acpStorage() =
    InMemoryKodexAgentStorage(testSettings.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("profile"))), testAgent)

internal fun finalAnswer() = StableAssistantMessage(
    listOf(ContentItem.OutputText("finished model output")), phase = MessagePhase.FinalAnswer,
)

internal suspend fun RuntimeFixture.drain(vararg commands: TurnControl) {
    for (command in commands) store.enqueueControl(testAgent, command)
    runtime.drainControls()
}

internal suspend fun RuntimeFixture.assertCompletionQuiet() {
    assertTrue(errors.isEmpty(), errors.toString())
    assertTrue(storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.Error)).isEmpty())
    assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
    assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
}

private fun reconfigureCompletionTest() =
    TurnControl.ReconfigureExecution("reconfigure", null, Workspace(ExecutionWorkspace("updated")))

private fun recordingBridge(onClose: suspend (AgentId) -> Unit): AcpBridgeRegistry = object : AcpBridgeRegistry {
    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long) = false
    override fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>> = emptyFlow()
    override suspend fun onEnvironmentDisconnected(envId: String, generation: Long) = Unit
    override suspend fun closeAgent(agentId: AgentId) = onClose(agentId)
    override suspend fun close() = Unit
}

private fun compactingProvider(sample: suspend ProviderHost.(ProviderTurn) -> RequestFinish) =
    object : ScriptedProvider(sample) {
        var onCompact: () -> Unit = {}
        var compactions = 0

        override suspend fun compact(
            host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
        ): Int {
            ++compactions
            onCompact()
            return host.append(listOf(StableSummaryCompaction("task context")))
        }
    }
