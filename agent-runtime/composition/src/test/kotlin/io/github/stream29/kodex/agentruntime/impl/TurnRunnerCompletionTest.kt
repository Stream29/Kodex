package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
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
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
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
                assertTrue(turns.last().inputs.isEmpty())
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

    test("maintenance discovered at the send fence runs before the armed continuation") {
        for (aborted in listOf(false, true)) coroutineScope {
            val reasons = mutableListOf<ResumeReason?>()
            val order = mutableListOf<String>()
            var readsAfterFinish = 0
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val provider = compactingProvider { turn ->
                reasons += turn.resumeReason
                when (reasons.size) {
                    1 -> {
                        append(listOf(if (aborted) StableTurnAborted(TurnAbortReason.Cancelled, "cancelled") else finalAnswer()))
                        if (aborted) f.store.enqueueControl(testAgent, TurnControl.Compact("compact-after-abort", null))
                    }
                    2 -> {
                        order += "completion sample"
                        outcome = AgentCompletionOutcome.Success
                    }
                    else -> error("Unexpected sampling")
                }
                RequestFinish.Finish
            }.also { it.onCompact = { order += "compact" } }
            fixture(provider, isSubagent = true, readCompletionStatus = {
                if (!aborted && reasons.size == 1 && ++readsAfterFinish == 2) {
                    f.store.enqueueControl(testAgent, TurnControl.Compact("compact-before-send", null))
                    f.store.enqueueControl(testAgent, TurnControl.Resume("late-resume", reason = ResumeReason.RecoveryAfterDisconnect))
                }
                outcome
            }) { runtime ->
                f = runtime
                f.drain(steer("initial"))
                assertEquals(if (aborted) listOf(null) else listOf(null, completionRequired), reasons)
                assertEquals(if (aborted) listOf("compact") else listOf("compact", "completion sample"), order)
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
                    1 -> if (input == "await") f.storage.append(UnstableSnapshot(listOf(await))) else Unit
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
                    assertEquals(takeOver.events, turns.last().inputs)
                    assertEquals(null, turns.last().resumeReason)
                }
                if (input == "await") assertEquals(listOf(await), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                f.assertCompletionQuiet()
            }
        }
    }

    test("only a preempted completion request retains its reason across a concurrent reconfiguration") {
        for (acp in listOf(false, true)) for (result in listOf(RequestFinish.Preempted, RequestFinish.Continue)) coroutineScope {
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
                        append(listOf(if (acp) StableAssistantMessage(
                            listOf(ContentItem.OutputText("partial ACP output")), phase = MessagePhase.Commentary,
                        ) else StableSummaryCompaction("compacted before preemption")))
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
                val expected = if (result == RequestFinish.Preempted) completionRequired else ResumeReason.ExecutionReconfigured
                assertEquals(listOf(null, completionRequired, expected), turns.map { it.resumeReason })
                f.assertCompletionQuiet()
            }
        }
    }

    test("preemption without a history write resets the seven-attempt no-progress counter") {
        coroutineScope {
            var samples = 0
            val provider = ScriptedProvider {
                when (++samples) {
                    in 1..7, in 9..15 -> RequestFinish.Continue
                    8 -> RequestFinish.Preempted
                    16 -> RequestFinish.Skipped
                    else -> error("Unexpected sampling")
                }
            }
            fixture(provider, isSubagent = true, readCompletionStatus = { null }) { f ->
                f.drain(steer("initial"))
                assertEquals(16, samples)
                f.assertCompletionQuiet()
            }
        }
    }

    test("an already completed child cannot sample from Steer or Resume, or after normal Continue") {
        for (initiallyCompleted in listOf(true, false)) coroutineScope {
            var outcome = AgentCompletionOutcome.Failure.takeIf { initiallyCompleted }
            var samples = 0
            fixture(ScriptedProvider {
                ++samples
                outcome = AgentCompletionOutcome.Failure
                RequestFinish.Continue
            }, isSubagent = true, readCompletionStatus = { outcome }) { f ->
                f.storage.append(steer("existing replayable input").events.single())
                f.drain(steer("ordinary input"), TurnControl.Resume("ordinary-resume"))
                assertEquals(if (initiallyCompleted) 0 else 1, samples)
                f.assertCompletionQuiet()
            }
        }
    }

    test("an ACP completion control retires an idle archived root bridge inside the new lease") {
        coroutineScope {
            val leases = mutableListOf<TurnState.Active>()
            var outcome: AgentCompletionOutcome? = null
            lateinit var f: RuntimeFixture
            val registry = recordingBridge { id ->
                assertEquals(testAgent, id)
                leases += assertIs<TurnState.Active>(f.store.getTurnState(id))
                error("Retirement failure must not turn an already completed agent into StableError")
            }
            val provider = ScriptedProvider { error("Completed ACP root must not sample for a cleanup") }
            fixture(storage = acpStorage(), acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
                acpBridgeRegistry = registry, readCompletionStatus = { outcome },
            ) { runtime ->
                f = runtime
                f.drain()
                assertTrue(leases.isEmpty())
                outcome = AgentCompletionOutcome.Success
                f.drain(TurnControl.ClearPending("archived-root", f.storage.currentHead().revertClock,
                    fromCompletion = true, allowedPendingKeys = emptyList()))
                assertEquals(1, leases.size)
                f.assertCompletionQuiet()
            }
        }
    }

    test("Stop and execution failure retire the ACP bridge in the failed turn's original lease") {
        for (stop in listOf(false, true)) coroutineScope {
            val backing = acpStorage()
            var outcome: AgentCompletionOutcome? = null
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun commitIfAt(
                    revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>, timestamp: Instant,
                ): Int = backing.commitIfAt(revertClock, turnClock, mainTrackIndex, commits, timestamp).also {
                    // The production session repository marks a child failed in the StableError transaction.
                    if (commits.any { it is StableError }) outcome = AgentCompletionOutcome.Failure
                }
            }
            val enteredCompletion = CompletableDeferred<Unit>()
            val leaveCompletion = CompletableDeferred<Unit>()
            val closeLeases = mutableListOf<TurnState.Active>()
            lateinit var f: RuntimeFixture
            val provider = ScriptedProvider { turn ->
                if (turn.resumeReason != completionRequired) {
                    append(listOf(finalAnswer()))
                    RequestFinish.Finish
                } else {
                    enteredCompletion.complete(Unit)
                    leaveCompletion.await()
                    if (stop) awaitCancellation() else error("provider execution failed")
                }
            }
            val registry = recordingBridge { id ->
                assertEquals(testAgent, id)
                assertEquals(AgentCompletionOutcome.Failure, outcome)
                closeLeases += assertIs<TurnState.Active>(f.store.getTurnState(id))
                assertEquals(1, f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).size)
                error("ACP bridge did not close cleanly")
            }
            fixture(storage = storage, acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
                acpBridgeRegistry = registry, isSubagent = true, readCompletionStatus = { outcome },
            ) { runtime ->
                f = runtime
                val worker = async {
                    if (stop) assertFailsWith<CancellationException> { f.drain(steer("initial")) }
                    else assertFailsWith<IllegalStateException> { f.drain(steer("initial")) }
                }
                val original = try {
                    withTimeout(5_000) { enteredCompletion.await() }
                    assertIs<TurnState.Active>(f.store.getTurnState(testAgent)).also {
                        if (stop) assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, it.leaseId))
                    }
                } finally {
                    leaveCompletion.complete(Unit)
                }
                withTimeout(5_000) { worker.await() }
                assertEquals(listOf(original.leaseId), closeLeases.map { it.leaseId })
                assertEquals(if (stop) "CANCELLED" else "EXECUTION_FAILED", f.errors.single().code)
                assertEquals(1, f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).size)
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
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
    TurnControl.ReconfigureExecution("reconfigure", null, Patch.WorkingDirectory("updated"))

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
            host: ProviderHost, turn: ProviderTurn, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
        ): Int {
            ++compactions
            onCompact()
            return host.append(listOf(StableSummaryCompaction("task context")))
        }
    }
