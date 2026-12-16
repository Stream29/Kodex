package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.plan.updatePlanTool
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalToolException
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val turnMailboxTerminalTest by testSuite {
    test("instant exit, zero timeout, and start failure complete once without replacing the pending call") {
        for (status in listOf(TerminalExecutionStatus.Exited, TerminalExecutionStatus.Running, null)) {
            val terminal = TerminalFixture()
            val call = spawnCall(if (status == TerminalExecutionStatus.Running) 0 else 5)
            terminal.start = {
                if (status == null) throw SpawnTerminalToolException("Cannot start terminal")
                SpawnTerminalStart(terminal.id, terminal.output(status))
            }
            scriptedBatch(listOf(call)) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    assertEquals(2, samples.size)
                    assertEquals(1, terminal.starts)
                    assertEquals(testNow + 60.seconds, terminal.deadline)
                    assertTrue(terminal.snapshots.isEmpty())
                    val result = f.commandResult()
                    if (status == null) {
                        assertContains(assertIs<StableSpawnTerminalResult.Failure>(result).message, "Cannot start terminal")
                    } else {
                        val output = assertIs<StableSpawnTerminalResult.Output>(result).value
                        assertEquals(status, output.status)
                        assertEquals(terminal.id, output.terminalId)
                    }
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                    assertTrue(f.errors.isEmpty())
                }
            }
        }
    }

    test("bound terminals recover without dispatch, including missing zero-timeout snapshots") {
        val running = BoundTerminalRecoveryResult.Running
        for ((recovery, timeout, snapshot) in listOf(
            Triple(BoundTerminalRecoveryResult.Exited(TerminalFixture().output(TerminalExecutionStatus.Exited)), 5L, null),
            Triple(BoundTerminalRecoveryResult.UnknownOutcome("Unknown outcome: lost"), 5L, null),
            Triple(running, 5L, null),
            Triple(running, 0L, TerminalExecutionStatus.Running),
            Triple(running, 0L, null),
        )) {
            val terminal = TerminalFixture()
            terminal.recovery = recovery
            terminal.snapshotStatus = snapshot
            if (recovery is BoundTerminalRecoveryResult.Exited) terminal.id = checkNotNull(recovery.output.terminalId)
            val call = spawnCall(timeout).copy(terminalId = terminal.id, dispatchTicket = "bound-ticket")
            scriptedBatch(listOf(call)) { provider, _ ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    assertEquals(0, terminal.starts)
                    assertEquals(listOf("bound-ticket"), terminal.recoveredTickets)
                    assertEquals(if (timeout == 0L) listOf(false) else emptyList(), terminal.snapshots)
                    when (recovery) {
                        is BoundTerminalRecoveryResult.Exited ->
                            assertEquals(recovery.output, assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value)
                        is BoundTerminalRecoveryResult.UnknownOutcome ->
                            assertEquals(recovery.message, assertIs<StableSpawnTerminalResult.Failure>(f.commandResult()).message)
                        BoundTerminalRecoveryResult.Running -> if (timeout > 0) {
                            val head = f.storage.currentHead()
                            val waiting = assertIs<AgentState.AwaitPending>(f.storage.getStateAt(head.revertClock, head.headIndex))
                            val await = assertIs<PendingSpawnTerminalAwait>(waiting.events.single())
                            assertEquals(terminal.id, await.terminalId)
                            assertEquals(testNow + timeout.seconds, await.timeoutAt)
                        } else if (snapshot != null) {
                            assertEquals(snapshot, assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value.status)
                        } else {
                            assertContains(assertIs<StableSpawnTerminalResult.Failure>(f.commandResult()).message, "Unknown outcome")
                        }
                    }
                }
            }
        }
    }

    test("ordinary tools settle before a two-stage spawn releases the lease; an interrupting event survives") {
        for (interruptByTerminal in listOf(false, true)) {
            val terminal = TerminalFixture()
            val spawn = spawnCall()
            val plan = pendingPlan("plan")
            val calls = if (interruptByTerminal) listOf(spawn, plan) else listOf(plan, spawn)
            scriptedBatch(calls) { provider, samples ->
                updatePlanTool().use { tool ->
                    fixture(provider, execClient = terminal, clock = testClock(), tools = listOf(tool)) { f ->
                        f.startBatch()
                        val head = f.storage.currentHead()
                        val waiting = assertIs<AgentState.AwaitPending>(f.storage.getStateAt(head.revertClock, head.headIndex))
                        val actualAwait = assertIs<PendingSpawnTerminalAwait>(waiting.events.single())
                        assertNotNull(actualAwait.awaitId)
                        assertEquals(
                            PendingSpawnTerminalAwait(spawn.callId, spawn.itemId, terminal.args, terminal.id, testNow, testNow + 5.seconds),
                            actualAwait.copy(awaitId = null),
                        )
                        assertEquals(1, f.commits(AgentCommitType.PlanUpdate).size)
                        assertTrue(f.commits(AgentCommitType.ToolSpawnTerminal).isEmpty())
                        assertEquals(1, samples.size)
                        assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

                        val interrupt = if (interruptByTerminal) TurnControl.Steer("other-terminal", events = listOf(
                            terminalExit(EnvironmentTerminalRef.random()),
                        )) else steer("user-interrupt")
                        f.store.enqueueControl(testAgent, interrupt)
                        f.runtime.drainControls()
                        val b = requireNotNull(samples.last().beforeInputsIndex)
                        val persistedInterrupt = f.storage.getCommitsIn(
                            (b + 1)..f.storage.latestIndex(),
                            AgentCommitType.InboundSteerTypes,
                        ).map { it.commit }
                        assertEquals(interrupt.events, persistedInterrupt)
                        val commitType = if (interruptByTerminal) AgentCommitType.EventTerminalExited else AgentCommitType.UserMessage
                        assertEquals(interrupt.events.single(), f.commits(commitType).last())
                        val result = assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value
                        assertEquals(TerminalExecutionStatus.Running, result.status)
                        assertFalse(result.timedOut)
                        assertEquals(1, terminal.starts)
                        assertEquals(listOf(false), terminal.snapshots)
                        assertTrue(f.errors.isEmpty())
                    }
                }
            }
        }
    }

    test("a terminal event arriving before lease release is absorbed when it settles its own spawn") {
        for (status in listOf(TerminalExecutionStatus.Exited, TerminalExecutionStatus.Killed, TerminalExecutionStatus.Disconnected)) coroutineScope {
            val terminal = TerminalFixture().apply { snapshotStatus = status }
            val started = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            terminal.start = {
                started.complete(Unit)
                returned.await()
                SpawnTerminalStart(terminal.id, null)
            }
            scriptedBatch(listOf(spawnCall())) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    val worker = async { f.startBatch() }
                    withTimeout(5_000) { started.await() }
                    assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                    val event = terminalExit(terminal.id).let {
                        when (status) {
                            TerminalExecutionStatus.Exited -> it
                            TerminalExecutionStatus.Killed -> it.copy(status = StableTerminalExitedEvent.Status.Killed, exitCode = null)
                            else -> it.copy(status = StableTerminalExitedEvent.Status.Disconnected, exitCode = null)
                        }
                    }
                    val otherInputs = if (status == TerminalExecutionStatus.Disconnected) steer("also queued").events else emptyList()
                    f.store.enqueueControl(testAgent, TurnControl.Steer("self-exit", events = listOf(event) + otherInputs))
                    returned.complete(Unit)
                    withTimeout(5_000) { worker.await() }
                    assertEquals(2, samples.size)
                    val lastTurn = samples.last()
                    if (otherInputs.isEmpty()) {
                        assertEquals(null, lastTurn.beforeInputsIndex)
                        assertEquals(ContinuationObligation.SettledWork, lastTurn.continuationObligation)
                    } else {
                        val b = requireNotNull(lastTurn.beforeInputsIndex)
                        val persistedOther = f.storage.getCommitsIn(
                            (b + 1)..f.storage.latestIndex(),
                            AgentCommitType.InboundSteerTypes,
                        ).map { it.commit }
                        assertEquals(otherInputs, persistedOther)
                    }
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                    assertEquals(status, assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value.status)
                    assertEquals(1, terminal.starts)
                    assertEquals(listOf(false), terminal.snapshots)
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
            }
        }
    }

    test("timeout with notify_on_exit=false disables future background notifications when still running") {
        val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Running }
        var now = testNow
        val spawn = PendingSpawnTerminal(
            "spawn",
            arguments = SpawnTerminalArguments("sleep 30", "Wait without exit notify", timeout = 5L, notifyOnExit = false, maxOutputTokens = 128),
        )
        scriptedBatch(listOf(spawn)) { provider, samples ->
            fixture(provider, execClient = terminal, clock = testClock { now }) { f ->
                f.startBatch()
                now = testNow + 5.seconds
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("timeout-no-notify", f.storage.currentHead().revertClock, "spawn"))
                f.runtime.drainControls()
                assertEquals(listOf(terminal.id), terminal.disabledNotifications)
                assertEquals(2, samples.size)
                val out = assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value
                assertEquals(TerminalExecutionStatus.Running, out.status)
                assertTrue(out.timedOut)
            }
        }
    }

    test("timeout settles the matching spawn, expired sibling waits, and live sibling waits in one wakeup") {
        val terminal = TerminalFixture()
        var now = testNow
        val spawn = spawnCall()
        val waits = listOf(pendingAwait("expired", 1), pendingAwait("live", 10))
        scriptedBatch(listOf(spawn) + waits) { provider, samples ->
            fixture(provider, execClient = terminal, clock = testClock { now }) { f ->
                f.startBatch()
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                now += 2.seconds
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("timeout", f.storage.currentHead().revertClock, spawn.callId))
                f.runtime.drainControls()
                assertEquals(2, samples.size)
                assertEquals(listOf(true), terminal.snapshots)
                val result = assertIs<StableSpawnTerminalResult.Output>(f.commandResult()).value
                assertTrue(result.timedOut)
                assertEquals(TerminalExecutionStatus.Running, result.status)
                val outcomes = f.commits(AgentCommitType.ToolAwaitEvent).map { assertIs<StableAwait>(it) }.associate {
                    val output = assertIs<StableAwaitEventResult.Output>(it.result).value
                    assertEquals(now, output.timestamp)
                    it.callId to output.timedOut
                }
                assertEquals(mapOf("expired" to true, "live" to false), outcomes)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("a missing terminal snapshot completes the spawn as a failure instead of respawning") {
        val terminal = TerminalFixture().apply { snapshotStatus = null }
        scriptedBatch(listOf(spawnCall())) { provider, samples ->
            fixture(provider, execClient = terminal, clock = testClock()) { f ->
                f.startBatch()
                f.store.enqueueControl(testAgent, steer("wake"))
                f.runtime.drainControls()
                val result = assertIs<StableSpawnTerminalResult.Failure>(f.commandResult())
                assertContains(result.message, "Terminal ${terminal.id.value} is no longer available")
                assertEquals(1, terminal.starts)
                assertEquals(2, samples.size)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("R1: fresh lease with empty X receiving only ReconfigureExecution immediately snapshots parked spawn_terminal(timeout>0) and resumes") {
        val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Running }
        val spawn = PendingSpawnTerminal(
            "spawn-r1",
            arguments = SpawnTerminalArguments("sleep 30", "Long command", timeout = 30L, notifyOnExit = false, maxOutputTokens = 128),
        )
        scriptedBatch(listOf(spawn)) { provider, samples ->
            fixture(provider, execClient = terminal, clock = testClock()) { f ->
                f.startBatch()
                val parkedIdx = f.storage.latestIndex()
                assertIs<AgentState.AwaitPending>(f.storage.getStateAt(f.storage.currentHead().revertClock, parkedIdx))
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

                // Snapshot exception must NOT fake "not found" and must preserve parked await intact.
                terminal.snapshotFailure = IllegalStateException("transient terminal store error")
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r1-fail", epoch, ResponsesPatch(model = OpenAiModelId("m-r1"))))
                f.runtime.drainControls()
                assertEquals(parkedIdx, f.storage.latestIndex())
                assertIs<AgentState.AwaitPending>(f.storage.getStateAt(epoch, parkedIdx))
                assertEquals(listOf("EXECUTION_FAILED"), f.errors.map { it.code })
                assertTrue(terminal.disabledNotifications.isEmpty())

                // Clear failure: fresh lease with X=empty immediately snapshots Running(timedOut=false) without advancing clock.
                terminal.snapshotFailure = null
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r1-ok", epoch, ResponsesPatch(model = OpenAiModelId("m-r1"))))
                f.runtime.drainControls()

                assertEquals(1, terminal.starts)
                assertEquals(listOf(false), terminal.snapshots)
                assertEquals(listOf(terminal.id), terminal.disabledNotifications)
                val switchGroup = f.storage.getCommitExact(parkedIdx + 1).map { it.commit }
                assertEquals(UnstableSnapshot(emptyList()), switchGroup[0])
                val settled = assertIs<StableSpawnTerminal>(switchGroup[1])
                val out = assertIs<StableSpawnTerminalResult.Output>(settled.result).value
                assertEquals(TerminalExecutionStatus.Running, out.status)
                assertFalse(out.timedOut)
                assertEquals(OpenAiModelId("m-r1"), (assertIs<KodexAgentSettings>(switchGroup[2]).runner as AgentRunnerSettings.Responses).providerConfig.model)
                assertEquals(2, samples.size)
                assertEquals(ResumeReason.ExecutionReconfigured, samples.last().resumeReason)
                assertNull(samples.last().beforeInputsIndex)
                assertEquals(ContinuationObligation.SettledWork, samples.last().continuationObligation)
            }
        }
    }

    test("R6: terminal exit deduplication across [R, exit], [exit, R], mixed Steer, cross-lease notify_on_exit=false/true, failure matching, and post-revert") {
        // 1. [R (snapshots Exited), TerminalExited(ref)]: exit absorbed as no-op, single sample with E and b=null.
        run {
            val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Exited }
            scriptedBatch(listOf(spawnCall())) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r-first", epoch, ResponsesPatch(model = OpenAiModelId("m-r6-1"))))
                    f.store.enqueueControl(testAgent, TurnControl.Steer("late-exit", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertEquals(ResumeReason.ExecutionReconfigured, samples.last().resumeReason)
                    assertNull(samples.last().beforeInputsIndex)
                    assertEquals(ContinuationObligation.SettledWork, samples.last().continuationObligation)
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                }
            }
        }

        // 2. [TerminalExited(ref), R]: reverse order also absorbs exit once and samples once under new model with E.
        run {
            val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Exited }
            scriptedBatch(listOf(spawnCall())) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.Steer("exit-first", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r-second", epoch, ResponsesPatch(model = OpenAiModelId("m-r6-2"))))
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertEquals(ResumeReason.ExecutionReconfigured, samples.last().resumeReason)
                    assertEquals(ContinuationObligation.SettledWork, samples.last().continuationObligation)
                    assertEquals(OpenAiModelId("m-r6-2"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                }
            }
        }

        // 3. notify_on_exit=false settled Running -> cross-lease late TerminalExited is suppressed (no wake, no breaking sibling wait, no preemption),
        //    and mixed Steer absorbs only the duplicate terminal exit while keeping the real user message.
        run {
            val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Running }
            val spawnNoNotify = PendingSpawnTerminal(
                "spawn-no-notify",
                arguments = SpawnTerminalArguments("sleep 30", "Silent bg", timeout = 5L, notifyOnExit = false, maxOutputTokens = 128),
            )
            scriptedBatch(listOf(spawnNoNotify)) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r-silent", epoch, ResponsesPatch(model = OpenAiModelId("m-silent"))))
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertEquals(listOf(terminal.id), terminal.disabledNotifications)
                    val settledHead = f.storage.currentHead()

                    // Cross-lease late already-outboxed TerminalExited(ref) must be pure no-op and non-preempting.
                    val lateExit = TurnControl.Steer("late-silent-exit", targetEpoch = null, events = listOf(terminalExit(terminal.id)))
                    assertFalse(f.storage.hasValidPreemptingHead(listOf(lateExit), f.storage.currentMainTrackFrontier()))
                    f.store.enqueueControl(testAgent, lateExit)
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertEquals(settledHead, f.storage.currentHead())

                    // Must NOT break another unrelated parked AwaitPending either.
                    val siblingAwait = pendingAwait("sibling-wait")
                    val siblingLease = "test-sibling-await"
                    val (_, siblingFrontier) = f.storage.beginTurn(siblingLease)
                    val siblingIdx = f.storage.commitIfAt(
                        siblingFrontier.revertClock,
                        siblingFrontier.turnClock,
                        siblingFrontier.mainTrackIndex,
                        listOf(UnstableSnapshot(listOf(siblingAwait))),
                        expectedLeaseId = siblingLease,
                    )
                    f.storage.stopTurn(siblingFrontier.turnClock, siblingLease)
                    f.store.enqueueControl(testAgent, TurnControl.Steer("late-silent-exit-2", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.runtime.drainControls()
                    assertEquals(siblingIdx, f.storage.latestIndex())
                    assertEquals(listOf(siblingAwait), f.storage.getUnstableAtOrNull(siblingIdx))
                    assertEquals(2, samples.size)

                    // Mixed Steer([duplicate exit, real user]) absorbs only the duplicate exit and commits real user.
                    val idleLease = "test-mixed-idle"
                    val (_, idleFrontier) = f.storage.beginTurn(idleLease)
                    f.storage.commitIfAt(
                        idleFrontier.revertClock,
                        idleFrontier.turnClock,
                        idleFrontier.mainTrackIndex,
                        listOf(UnstableSnapshot(emptyList()), StableAssistantMessage(listOf(ContentItem.OutputText("idle")), phase = MessagePhase.FinalAnswer)),
                        expectedLeaseId = idleLease,
                    )
                    f.storage.stopTurn(idleFrontier.turnClock, idleLease)
                    val realUser = steer("mixed-real").events.single()
                    f.store.enqueueControl(testAgent, TurnControl.Steer("mixed-steer", targetEpoch = null, events = listOf(terminalExit(terminal.id), realUser)))
                    f.runtime.drainControls()
                    assertEquals(3, samples.size)
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                    assertEquals(realUser, f.commits(AgentCommitType.UserMessage).last())
                }
            }
        }

        // 4. notify_on_exit=true settled Running -> does NOT disable notifications; later real exit wakes LLM once (second duplicate suppressed).
        run {
            val terminal = TerminalFixture().apply { snapshotStatus = TerminalExecutionStatus.Running }
            scriptedBatch(listOf(spawnCall(timeout = 5))) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r-notify", epoch, ResponsesPatch(model = OpenAiModelId("m-notify"))))
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertTrue(terminal.disabledNotifications.isEmpty())

                    f.store.enqueueControl(testAgent, TurnControl.Steer("real-exit", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.runtime.drainControls()
                    assertEquals(3, samples.size)
                    assertEquals(1, f.commits(AgentCommitType.EventTerminalExited).size)

                    // Second duplicate notice for the same already-recorded ref is absorbed as no-op.
                    f.store.enqueueControl(testAgent, TurnControl.Steer("dup-real-exit", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.runtime.drainControls()
                    assertEquals(3, samples.size)
                    assertEquals(1, f.commits(AgentCommitType.EventTerminalExited).size)
                }
            }
        }

        // 5. Failed spawn settlement (no ref in Failure output) with notify_on_exit=false matches historical PendingSpawnTerminalAwait by callId,
        //    AND an epochless TerminalExited after Revert rewound past the spawn is conservatively retained.
        run {
            val terminal = TerminalFixture().apply { snapshotStatus = null }
            val spawnFailNoNotify = PendingSpawnTerminal(
                "spawn-fail-no-notify",
                arguments = SpawnTerminalArguments("sleep 30", "Gone bg", timeout = 5L, notifyOnExit = false, maxOutputTokens = 128),
            )
            scriptedBatch(listOf(spawnFailNoNotify)) { provider, samples ->
                fixture(provider, execClient = terminal, clock = testClock()) { f ->
                    f.startBatch()
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r-fail", epoch, ResponsesPatch(model = OpenAiModelId("m-fail"))))
                    f.runtime.drainControls()
                    assertIs<StableSpawnTerminalResult.Failure>(f.commandResult())
                    assertEquals(2, samples.size)

                    // Absorbed via (callId, itemId) link to historical PendingSpawnTerminalAwait (never parsing failure string).
                    f.store.enqueueControl(testAgent, TurnControl.Steer("late-after-fail", targetEpoch = null, events = listOf(terminalExit(terminal.id))))
                    f.runtime.drainControls()
                    assertEquals(2, samples.size)
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())

                    // After Revert rewinds past the spawn/settlement, retained history has no evidence -> conservatively retained!
                    f.store.enqueueControl(testAgent, TurnControl.Revert("rewind-past-spawn", f.storage.currentHead().revertClock, untilExclusive = 1))
                    f.runtime.drainControls()
                    val epochlessAfterRevert = TurnControl.Steer("epochless-after-revert", targetEpoch = null, events = listOf(terminalExit(terminal.id)))
                    assertTrue(f.storage.hasValidPreemptingHead(listOf(epochlessAfterRevert), f.storage.currentMainTrackFrontier()))
                    f.store.enqueueControl(testAgent, epochlessAfterRevert)
                    f.runtime.drainControls()
                    assertEquals(3, samples.size)
                    assertEquals(1, f.commits(AgentCommitType.EventTerminalExited).size)
                }
            }
        }
    }
}

private suspend fun scriptedBatch(
    calls: List<PendingToolCall>,
    block: suspend kotlinx.coroutines.CoroutineScope.(AgentLlmProvider, List<ProviderTurn>) -> Unit,
) = coroutineScope {
    mockOpenAiClient {}.use { client ->
        val responses = ResponsesLlmProvider(client)
        val samples = mutableListOf<ProviderTurn>()
        val provider = object : ScriptedProvider({ turn ->
            samples += turn
            if (samples.size == 1) {
                commit(currentFrontier(), listOf(UnstableSnapshot(calls)))
                RequestFinish.Continue
            } else RequestFinish.Finish
        }) {
            override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
                responses.completeToolCall(host, completed)
        }
        block(provider, samples)
    }
}

private suspend fun RuntimeFixture.startBatch() {
    store.enqueueControl(testAgent, steer("run batch"))
    runtime.drainControls()
}

private suspend fun RuntimeFixture.commits(type: AgentCommitType): List<AgentCommit> =
    storage.getCommitsIn(0..storage.latestIndex(), setOf(type)).map { it.commit }

private suspend fun RuntimeFixture.commandResult(): StableSpawnTerminalResult =
    assertIs<StableSpawnTerminal>(commits(AgentCommitType.ToolSpawnTerminal).single()).result

private fun spawnCall(timeout: Long = 5) = PendingSpawnTerminal(
    "spawn",
    arguments = SpawnTerminalArguments("printf test", "Run test command", timeout, notifyOnExit = timeout > 0, maxOutputTokens = 128),
)

private fun terminalExit(id: EnvironmentTerminalRef) =
    StableTerminalExitedEvent(terminalId = id, name = "Run test command", command = "printf test", exitCode = 0)

private class TerminalFixture : SpawnTerminalClient by NoopSpawnTerminalClient {
    var id = EnvironmentTerminalRef.random()
    lateinit var args: SpawnTerminalArguments
    var starts = 0
    var deadline: Instant? = null
    lateinit var recovery: BoundTerminalRecoveryResult
    val recoveredTickets = mutableListOf<String>()
    val snapshots = mutableListOf<Boolean>()
    val disabledNotifications = mutableListOf<EnvironmentTerminalRef>()
    var snapshotStatus: TerminalExecutionStatus? = TerminalExecutionStatus.Running
    var snapshotFailure: Exception? = null
    var start: suspend () -> SpawnTerminalStart = { SpawnTerminalStart(id, null) }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        disabledNotifications += terminalId
    }

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart {
        deadline = prepareDeadline
        starts++
        args = arguments
        id = terminalId
        return start()
    }

    override suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult {
        assertEquals(id, terminalId)
        args = arguments
        recoveredTickets += dispatchTicket
        return recovery
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef, maxOutputTokens: Long, startedAt: Instant, timedOut: Boolean,
    ): SpawnTerminalOutput? {
        assertEquals(id, terminalId)
        assertEquals(args.maxOutputTokens, maxOutputTokens)
        assertEquals(testNow, startedAt)
        snapshotFailure?.let { throw it }
        snapshots += timedOut
        return snapshotStatus?.let { output(it, timedOut) }
    }

    fun output(status: TerminalExecutionStatus, timedOut: Boolean = false) = SpawnTerminalOutput(
        "chunk", 0.0, exitCode = 0.takeIf { status == TerminalExecutionStatus.Exited },
        originalTokenCount = 1, output = "test", terminalId = id, status = status, timedOut = timedOut,
    )
}
