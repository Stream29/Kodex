package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val turnRunnerTest by testSuite {
    test("an empty wake binds a durable clock and releases without sampling") {
        coroutineScope {
            fixture(ScriptedProvider { error("Wake is not Resume") }) { f ->
                repeat(2) {
                    f.runtime.drainControls {
                        // The callback acknowledges ownership; the following observation sees the same clock.
                    }
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
                assertEquals(TurnClock(2), f.storage.currentMainTrackFrontier().turnClock)
            }
        }
    }

    test("lease loss cancels sampling and rejects an escaped stream frame and history callback") {
        coroutineScope {
            val now = AtomicLong()
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val frames = mutableListOf<AgentStreamEvent>()
            var lateFrame: (suspend () -> Unit)? = null
            var lateWrite: (suspend () -> Unit)? = null
            val provider = ScriptedProvider {
                lateWrite = { append(listOf(StableError("late"))) }
                withStreamingOutput {
                    emit(AgentStreamEvent.TextDelta(delta = "live"))
                    lateFrame = { emit(AgentStreamEvent.TextDelta(delta = "late")) }
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
            fixture(provider, nowMs = now::get, publisher = TurnStreamPublisher { _, _, _, event -> frames += event }) { f ->
                f.store.enqueueControl(testAgent, steer("first"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                assertFailsWith<TurnAlreadyActiveException> { f.runtime.drainControls() }
                now.set(10_000)
                f.store.claimExpiredWatchdog()
                val replacement = TurnLeaseId("replacement")
                f.store.startTurn(testAgent, replacement)
                withTimeout(5_000) { cancelled.await() }
                assertFailsWith<CancellationException> { work.await() }
                assertFailsWith<CancellationException> { checkNotNull(lateFrame).invoke() }
                assertFailsWith<CancellationException> { checkNotNull(lateWrite).invoke() }
                assertEquals(listOf<AgentStreamEvent>(AgentStreamEvent.TextDelta(delta = "live")), frames)
                assertEquals(replacement, assertIs<TurnState.Active>(f.store.getTurnState(testAgent)).leaseId)
            }
        }
    }

    test("stop preempts sampling without removing the untouched queue") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            fixture(ScriptedProvider { entered.complete(Unit); awaitCancellation() }) { f ->
                f.store.enqueueControl(testAgent, steer("first"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                val state = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                f.store.enqueueControl(testAgent, steer("next"))
                f.store.signalCancel(testAgent, state.leaseId)
                assertFailsWith<CancellationException> { withTimeout(5_000) { work.await() } }
                assertEquals(listOf(steer("next")), f.store.listControlsWithVersion(testAgent).commands)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("provider output is a single fenced stream with zero-based offsets, including observation writes") {
        coroutineScope {
            val frames = mutableListOf<Pair<TurnStream, Long>>()
            var first: ProviderStreamSink? = null
            val provider = ScriptedProvider {
                withStreamingOutput {
                    first = this
                    emit(AgentStreamEvent.TextDelta(delta = "a"))
                    append(listOf(StableMessageCommit("observation only")))
                    emit(AgentStreamEvent.PartEnded)
                }
                withStreamingOutput {
                    assertFailsWith<CancellationException> { checkNotNull(first).emit(AgentStreamEvent.PartEnded) }
                    emit(AgentStreamEvent.PartEnded)
                }
                RequestFinish.Finish
            }
            fixture(provider, publisher = TurnStreamPublisher { _, stream, offset, _ -> frames += stream to offset }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                f.runtime.drainControls()
                assertEquals(listOf(0L, 1L, 0L), frames.map { it.second })
                assertEquals(frames[0].first, frames[1].first)
                assertNotEquals(frames[1].first.flowId, frames[2].first.flowId)
            }
        }
    }

    test("a stable provider part retires its display cursor while the same ACP-style prompt can continue") {
        coroutineScope {
            val frames = mutableListOf<Pair<TurnStream, Long>>()
            val provider = ScriptedProvider {
                withStreamingOutput {
                    emit(AgentStreamEvent.TextDelta(delta = "part one"))
                    append(listOf(
                        StableAssistantMessage(listOf(ContentItem.OutputText("part one")), phase = MessagePhase.Commentary),
                    ))
                    emit(AgentStreamEvent.PartEnded)
                    emit(AgentStreamEvent.TextDelta(delta = "part two"))
                }
                RequestFinish.Finish
            }
            fixture(provider, publisher = TurnStreamPublisher { _, stream, offset, _ -> frames += stream to offset }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                f.runtime.drainControls()
                assertEquals(listOf(0L, 0L, 1L), frames.map { it.second })
                assertNotEquals(frames[0].first.flowId, frames[1].first.flowId)
                assertEquals(frames[1].first, frames[2].first)
                assertTrue(frames[1].first.mainTrackIndex > frames[0].first.mainTrackIndex)
            }
        }
    }

    test("a durable await parks without a lease, watchdog entry, or resident coroutine; mailbox input wakes it") {
        coroutineScope {
            val now = AtomicLong()
            var requests = 0
            fixture(ScriptedProvider { requests++; RequestFinish.Finish }, nowMs = now::get) { f ->
                val wait = pendingAwait("wait")
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val parent = coroutineContext[kotlinx.coroutines.Job]!!
                val childrenBefore = parent.children.toSet()
                f.runtime.drainControls()
                assertEquals(childrenBefore, parent.children.toSet())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                val head = f.storage.currentHead()
                assertEquals(listOf(wait), assertIs<AgentState.AwaitPending>(f.storage.getStateAt(head.revertClock, head.headIndex)).events)
                assertEquals(0, requests)
                now.set(30_000)
                assertEquals(emptyList(), f.store.claimExpiredWatchdog())

                f.store.enqueueControl(testAgent, steer("wake"))
                f.runtime.drainControls()
                val stable = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent))
                    .single().commit
                val output = assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(stable).result).value
                assertFalse(output.timedOut)
                assertEquals(1, requests)
            }
        }
    }

    test("revert truncates history and prunes only the old queue generation") {
        coroutineScope {
            fixture(ScriptedProvider { error("Revert must park") }) { f ->
                f.storage.append(UnstableSnapshot(listOf(pendingAwait("reverted"))))
                f.runtime.drainControls()
                val old = f.storage.currentHead().revertClock
                val new = RevertClock(old.value + 1)
                f.store.enqueueControl(testAgent, TurnControl.Revert("revert", old, 1))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("pruned", old, "reverted"))
                f.store.enqueueControl(testAgent, steer("new").copy(targetEpoch = new))
                f.store.enqueueControl(testAgent, steer("unscoped"))
                f.runtime.drainControls()
                assertEquals(TimelineHead(new, 0), f.storage.currentHead())
                assertEquals(listOf("new", "unscoped"), f.store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("unmatched, settled, and post-Revert timeouts are silent even when a new wait reuses the call ID") {
        coroutineScope {
            var requests = 0
            fixture(ScriptedProvider { requests++; RequestFinish.Finish }) { f ->
                val wait = pendingAwait("reused")
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val old = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("unknown", old, "missing"))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("matching", old, wait.callId))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("settled", old, wait.callId))
                f.runtime.drainControls()
                assertEquals(1, requests)
                f.store.enqueueControl(testAgent, TurnControl.Revert("revert", old, 1))
                f.runtime.drainControls()
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("late", old, wait.callId))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(1, requests)
                assertTrue(f.errors.isEmpty())
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
            }
        }
    }

    test("provider failure is committed once and published without losing its diagnostic") {
        val message = "provider rejected the turn\n" + "detail ".repeat(500) + "\nlast line"
        fixture(ScriptedProvider { error(message) }) { f ->
            f.store.enqueueControl(testAgent, steer("failed-request"))
            assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
            val head = f.storage.currentHead()
            val record = f.storage.getLastCommitsIn(
                0..head.headIndex, setOf(AgentCommitType.Error), 1, head.revertClock,
            ).single().commit
            assertEquals(StableError(message), record)
            assertEquals(message, f.errors.single().message)
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
        }
    }

    val backgroundEvents = mapOf<String, AgentCommit.Steerable>(
        "terminal exit" to StableTerminalExitedEvent(sessionId = 7, name = "Background work", command = "fixture", exitCode = 0),
        "child completion" to StableSubagentCompletedEvent(AgentId(102)),
        "schedule" to StableScheduleEvent(3L, "Check progress"),
    )
    for ((label, event) in backgroundEvents) {
        test("an admitted $label leaves Error, is persisted, and samples once") {
            var beforeConsumeCalls = 0
            var requests = 0
            val provider = object : ScriptedProvider({ turn ->
                requests++
                assertEquals(listOf(event), turn.inputs)
                val frontier = currentFrontier()
                val rows = storage.getCommitsIn(
                    (turn.beforeInputsIndex + 1)..frontier.mainTrackIndex, setOf(event.commitType), frontier.revertClock,
                )
                assertEquals(listOf(event), rows.map { it.commit })
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("Handled")))))
                RequestFinish.Finish
            }) {
                override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
                    beforeConsumeCalls++
                    val frontier = host.currentFrontier()
                    assertEquals(AgentState.Error, host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
                }
            }
            fixture(provider) { f ->
                f.storage.append(StableError("previous turn failed"))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.Steer("event", before.revertClock, listOf(event)))
                f.runtime.drainControls()
                assertEquals(1, beforeConsumeCalls)
                assertEquals(1, requests)
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertTrue(f.errors.isEmpty())
                val after = f.storage.currentHead()
                assertEquals(AgentState.AssistantFinal, f.storage.getStateAt(after.revertClock, after.headIndex))
            }
        }
    }

    test("an empty Error wake and execution reconfiguration do not sample") {
        fixture(ScriptedProvider { error("A parked Error must not sample without runnable input") }) { f ->
            f.storage.append(StableError("previous turn failed"))
            val before = f.storage.currentHead()
            assertEquals(AgentState.Error, f.storage.getStateAt(before.revertClock, before.headIndex))
            f.runtime.drainControls()
            assertEquals(before, f.storage.currentHead())
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

            val model = OpenAiModelId("changed-while-parked")
            f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("model", before.revertClock, Patch.Model(model)))
            f.runtime.drainControls()
            val after = f.storage.currentHead()
            val runner = assertIs<AgentRunnerSettings.Responses>(f.storage.getSettingsAt(after.headIndex).runner)
            assertEquals(model, runner.providerConfig.model)
            assertEquals(AgentState.Error, f.storage.getStateAt(after.revertClock, after.headIndex))
            assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            assertTrue(f.errors.isEmpty())
        }
    }

    test("a rejected control is removed and reports a live error without altering history") {
        coroutineScope {
            fixture(ScriptedProvider()) { f ->
                val before = f.storage.currentHead()
                val error = async(start = CoroutineStart.UNDISPATCHED) { f.store.subscribeTurnErrors(testAgent).first() }
                val stale = TurnControl.Revert("stale", RevertClock(before.revertClock.value + 1), 0)
                f.store.enqueueControl(testAgent, stale)
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                val observed = withTimeout(5_000) { error.await() }
                assertEquals("revert", observed.kind)
                assertEquals("STALE_EPOCH", observed.code)
            }
        }
    }

    test("execution patches apply against the latest committed settings without sampling") {
        coroutineScope {
            fixture(ScriptedProvider { error("Configuration must not sample") }) { f ->
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("model", epoch, Patch.Model(OpenAiModelId("changed"))))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("tier", epoch, Patch.Tier(ServiceTier.Fast)))
                f.runtime.drainControls()
                val next = assertIs<AgentRunnerSettings.Responses>(f.storage.getSettingsAt(f.storage.latestIndex()).runner)
                assertEquals(OpenAiModelId("changed"), next.providerConfig.model)
                assertEquals(ServiceTier.Fast, next.providerConfig.serviceTier)
            }
        }
    }

    test("a leading reconfiguration preempts RequestLlm and resumes under the committed settings") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            var requests = 0
            fixture(ScriptedProvider { turn ->
                if (++requests == 1) {
                    entered.complete(Unit)
                    observePreemptingControl().first()
                    assertTrue(hasValidPreemptingControl())
                    assertFalse(hasValidLeadingSteer())
                    RequestFinish.Continue
                } else {
                    assertEquals(ResumeReason.ExecutionReconfigured, turn.resumeReason)
                    assertTrue(turn.inputs.isEmpty())
                    assertEquals("/test/new", storage.getSettingsAt(storage.latestIndex()).cwd.path)
                    RequestFinish.Finish
                }
            }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("new")))
                withTimeout(5_000) { work.await() }
                assertEquals(2, requests)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("reconfiguration cannot validate, settle, or resume a parked await") {
        coroutineScope {
            val hooks = testHooks { _, _, _, _ -> error("A parked await is not a reconfiguration safe point") }
            fixture(ScriptedProvider { error("A parked await must not sample") }, reconfigureHooks = hooks) { f ->
                f.storage.append(UnstableSnapshot(listOf(pendingAwait("parked"))))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("new")))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(SwitchLlmRejection.PendingTools.name, f.errors.single().code)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("the normalized binding is committed with the guard held and the callback runs after release") {
        coroutineScope {
            val calls = mutableListOf<String>()
            val normalized = testSettings.cwd.copy(path = "/normalized")
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val initial = backing.getSettingsAt(backing.latestIndex())
            val sourceConfig = (initial.runner as AgentRunnerSettings.Responses).providerConfig
            val config = sourceConfig.copy(providerId = "normalized")
            val cursor = ContinuationCursor.Responses(sourceConfig.providerId, sourceConfig.model, initial.cwd, turnState = "test-cursor")
            backing.append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                StableContinuation(cursor, backing.currentHead().revertClock.value),
            )
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun commitIfAt(
                    revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>, timestamp: Instant,
                ): Int {
                    assertEquals(listOf("validate"), calls)
                    return backing.commitIfAt(revertClock, turnClock, mainTrackIndex, commits, timestamp).also { calls += "commit" }
                }
            }
            val hooks = object : ExecutionReconfigureHooks by testHooks({ previous, cwd, _, continuation ->
                assertEquals(initial, previous)
                assertEquals("/test/requested", cwd.path)
                assertEquals(cursor, continuation)
                calls += "validate"
                ExecutionReconfigureHooks.Validation.Accepted(normalized, config) { calls += "release" }
            }) {
                override suspend fun onReconfigured(
                    agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                ) {
                    assertEquals(listOf("validate", "commit", "release"), calls)
                    assertEquals(testAgent, agentId)
                    assertEquals(initial, previous)
                    assertEquals(normalized, applied.cwd)
                    assertEquals(config, applied.runner.providerConfig)
                    assertEquals(applied, backing.getSettingsAt(backing.latestIndex()))
                    assertFalse(continuationReused)
                    calls += "callback"
                }
            }
            fixture(ScriptedProvider { error("Idle configuration must not sample") }, storage = storage, reconfigureHooks = hooks) { f ->
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("requested")))
                f.runtime.drainControls()
                assertEquals(listOf("validate", "commit", "release", "callback"), calls)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("hook rejection preserves history and a switch rejection still releases the guard") {
        coroutineScope {
            for (accept in listOf(false, true)) {
                var releases = 0
                val hooks = testHooks { _, cwd, _, _ ->
                    if (accept) ExecutionReconfigureHooks.Validation.Accepted(
                        cwd, AgentProviderConfig.Acp("unavailable"),
                    ) { releases++ }
                    else ExecutionReconfigureHooks.Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "Not a directory")
                }
                fixture(ScriptedProvider { error("Idle configuration must not sample") }, reconfigureHooks = hooks) { f ->
                    val before = f.storage.currentHead()
                    // ACP target has no provider in this fixture.
                    val target = ExecutionConfigurationIntent.Target(testSettings.cwd, ExecutionRunnerTarget.Acp("unavailable"))
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, target))
                    f.runtime.drainControls()
                    assertEquals(before, f.storage.currentHead())
                    assertEquals(if (accept) 1 else 0, releases)
                    val error = f.errors.single()
                    assertEquals(if (accept) "TargetUnavailable" else "InvalidWorkspace", error.code)
                    if (!accept) assertEquals("Not a directory", error.message)
                }
            }
        }
    }

    test("cancellation during the switch attempt releases the admission guard without committing") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            var releases = 0
            val hooks = testHooks { _, cwd, config, _ ->
                ExecutionReconfigureHooks.Validation.Accepted(cwd, config) { releases++ }
            }
            val delegate = ScriptedProvider { error("Idle configuration must not sample") }
            val provider = object : AgentLlmProvider by delegate {
                override val switchCodec = object : SwitchCodec by delegate.switchCodec {
                    override suspend fun validateReplay(
                        window: List<AgentCommit>, target: SwitchLlmRequest,
                        targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
                    ): Nothing {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            fixture(provider, reconfigureHooks = hooks) { f ->
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("new")))
                val worker = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                worker.cancel()
                assertFailsWith<CancellationException> { worker.await() }
                assertEquals(1, releases)
                assertEquals(before, f.storage.currentHead())
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("ACP multi-option and single-option patches use the same guarded switch without sampling") {
        coroutineScope {
            val config = AgentProviderConfig.Acp("profile", mapOf("old" to "remove", "mode" to "slow"))
            val storage = InMemoryKodexAgentStorage(testSettings.copy(runner = AgentRunnerSettings.Acp(config)), testAgent)
            val cursor = ContinuationCursor.Acp(config.clientConfigId, testSettings.cwd, "external")
            storage.append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                StableContinuation(cursor, storage.currentHead().revertClock.value),
            )
            val delegate = ScriptedProvider { error("Idle ACP configuration must not sample") }
            val provider = object : AgentLlmProvider by delegate {
                override val switchCodec = object : SwitchCodec by delegate.switchCodec {
                    override suspend fun canReuseContinuation(
                        source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
                    ): Boolean = continuation == cursor && target.cwd == source.cwd
                }
            }
            val validated = mutableListOf<AgentProviderConfig>()
            val appliedConfigs = mutableListOf<AgentProviderConfig>()
            val hooks = object : ExecutionReconfigureHooks by testHooks({ _, cwd, target, continuation ->
                assertEquals(cursor, continuation)
                validated += target
                ExecutionReconfigureHooks.Validation.Accepted(cwd, target)
            }) {
                override suspend fun onReconfigured(
                    agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                ) {
                    assertTrue(continuationReused)
                    appliedConfigs += applied.runner.providerConfig
                }
            }
            fixture(storage = storage, reconfigureHooks = hooks, acpFactory = AcpProviderFactory { _, _, _, _ -> provider }) { f ->
                val crossEnvironment = Patch.Workspace(testSettings.cwd.copy(environmentId = "other"))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("workspace", null, crossEnvironment))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(SwitchLlmRejection.AcpEnvironmentMismatch.name, f.errors.single().code)
                assertTrue(validated.isEmpty())
                val multi = Patch.AcpOptions(mapOf("old" to null, "mode" to "fast", "added" to "yes"))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("multi", null, multi))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("single", null, Patch.AcpOption("mode", "safe")))
                f.runtime.drainControls()
                val expected = listOf(
                    config.copy(configOverrides = mapOf("mode" to "fast", "added" to "yes")),
                    config.copy(configOverrides = mapOf("mode" to "safe", "added" to "yes")),
                )
                assertEquals<List<AgentProviderConfig>>(expected, validated)
                assertEquals(validated, appliedConfigs)
                assertEquals(expected.last(), f.storage.getSettingsAt(f.storage.latestIndex()).runner.providerConfig)
                assertEquals(1, f.errors.size)
            }
        }
    }

    test("a recovery Resume whose inference already finished does not sample again") {
        coroutineScope {
            fixture(ScriptedProvider { error("Completed work must not replay") }) { f ->
                val input = f.storage.append(steer("input").events.single())
                f.storage.append(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
                f.store.enqueueControl(testAgent, TurnControl.Resume("recovery", interruptedAtIndex = input))
                f.runtime.drainControls()
                val head = f.storage.currentHead()
                assertEquals(AgentState.AssistantFinal, f.storage.getStateAt(head.revertClock, head.headIndex))
            }
        }
    }
}

private fun testHooks(
    validate: suspend (KodexAgentSettings, AgentCwd, AgentProviderConfig, ContinuationCursor?) -> ExecutionReconfigureHooks.Validation,
) = object : ExecutionReconfigureHooks {
    override suspend fun validateAndNormalize(
        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig, continuation: ContinuationCursor?,
    ) = validate(previous, targetCwd, targetConfig, continuation)
}
