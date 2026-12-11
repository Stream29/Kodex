package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val turnRunnerTest by testSuite {
    test("an empty wake binds a durable clock, never samples, and emits a fresh stopped edge") {
        coroutineScope {
            fixture(ScriptedProvider { error("Wake is not Resume") }) { f ->
                repeat(2) {
                    f.runtime.drainControls {
                        // The callback acknowledges ownership; the following observation sees the same clock.
                    }
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
                assertEquals(TurnClock(2), f.storage.currentMainTrackFrontier().turnClock)
                assertEquals(listOf(stoppedEdge(testAgent, TurnClock(1)), stoppedEdge(testAgent, TurnClock(2))), f.router.emitted)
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
                val expected = currentFrontier()
                lateWrite = { commit(expected, listOf(StableError("late"))) }
                withStreamingOutput(expected) {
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
                assertEquals(emptyList(), f.router.emitted)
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
                assertEquals(listOf(stoppedEdge(testAgent, TurnClock(1))), f.router.emitted)
            }
        }
    }

    test("provider output is a single fenced stream with zero-based offsets, including observation writes") {
        coroutineScope {
            val frames = mutableListOf<Pair<TurnStream, Long>>()
            var first: ProviderStreamSink? = null
            val provider = ScriptedProvider {
                withStreamingOutput(currentFrontier()) {
                    first = this
                    emit(AgentStreamEvent.TextDelta(delta = "a"))
                    commit(currentFrontier(), listOf(StableError("observation only")))
                    emit(AgentStreamEvent.PartEnded)
                }
                withStreamingOutput(currentFrontier()) {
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
                withStreamingOutput(currentFrontier()) {
                    emit(AgentStreamEvent.TextDelta(delta = "part one"))
                    commit(currentFrontier(), listOf(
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

    test("a durable await parks without a lease, watchdog entry, or resident coroutine; a fresh runner consumes the winner") {
        coroutineScope {
            val now = AtomicLong()
            val terminal = EnvironmentTerminalRef.random()
            fixture(ScriptedProvider(), nowMs = now::get) { f ->
                val wait = waitingFor(terminal)
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val parent = coroutineContext[kotlinx.coroutines.Job]!!
                val childrenBefore = parent.children.toSet()
                f.runtime.drainControls()
                assertEquals(childrenBefore, parent.children.toSet())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertEquals(wait.callId, f.router.groups.single().request.target?.pendingCallId)
                now.set(30_000)
                assertEquals(emptyList(), f.store.claimExpiredWatchdog())

                f.router.emit("terminal:${terminal.value}:exited", buildJsonObject {
                    put("status", "exited")
                    put("exitCode", 0)
                })
                f.runtime.drainControls()
                val stable = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent))
                    .single().commit
                val output = assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(stable).result).value
                assertEquals(listOf(AwaitEventTrigger.TerminalExited(terminal, AwaitEventTrigger.TerminalExited.Status.Exited, 0)), output.triggered)
            }
        }
    }

    test("an enqueue during await registration is seen before idle release") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val terminal = EnvironmentTerminalRef.random()
            val samples = mutableListOf<String>()
            fixture(ScriptedProvider { turn ->
                samples += (turn.inputs.single() as io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage).content
                    .filterIsInstance<ContentItem.InputText>().single().text
                RequestFinish.Finish
            }) { f ->
                f.storage.append(UnstableSnapshot(listOf(waitingFor(terminal))))
                f.router.onAwait = {
                    entered.complete(Unit)
                    resume.await()
                }
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                f.store.enqueueControl(testAgent, steer("race"))
                resume.complete(Unit)
                withTimeout(5_000) { work.await() }
                assertEquals(listOf("race"), samples)
                assertEquals(EventSelection.Cancelled, f.router.groups.single().selection)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("revert truncates history, invalidates waiters transactionally, and prunes only the old queue generation") {
        coroutineScope {
            val router = RecordingEventRouter()
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun revertTo(
                    expectedRevertClock: RevertClock, expectedTurnClock: TurnClock, commitIndex: Int,
                ): TimelineHead = backing.revertTo(expectedRevertClock, expectedTurnClock, commitIndex).also {
                    // In-memory storage has no router tables; model the same storage transaction boundary as PG.
                    router.cancelWaitersForAgent(testAgent)
                }
            }
            fixture(ScriptedProvider { error("Revert must park") }, storage, router) { f ->
                backing.append(UnstableSnapshot(listOf(waitingFor(EnvironmentTerminalRef.random()))))
                f.runtime.drainControls()
                val old = backing.currentHead().revertClock
                val new = RevertClock(old.value + 1)
                f.store.enqueueControl(testAgent, TurnControl.Revert("revert", old, 1))
                f.store.enqueueControl(testAgent, steer("old").copy(targetEpoch = old))
                f.store.enqueueControl(testAgent, steer("new").copy(targetEpoch = new))
                f.store.enqueueControl(testAgent, steer("unscoped"))
                f.runtime.drainControls()
                assertEquals(TimelineHead(new, 0), backing.currentHead())
                assertEquals(EventSelection.Cancelled, router.groups.single().selection)
                assertEquals(listOf("new", "unscoped"), f.store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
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

private fun waitingFor(terminal: EnvironmentTerminalRef) = PendingAwait(
    "await-call",
    arguments = AwaitEventArguments(
        listOf(AwaitEventInput.TerminalExited(terminal), AwaitEventInput.UserMessage),
        "wait for terminal or user input",
    ),
)
