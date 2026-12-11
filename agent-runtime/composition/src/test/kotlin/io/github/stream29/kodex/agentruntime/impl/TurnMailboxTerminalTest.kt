package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.plan.updatePlanTool
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalStart
import io.github.stream29.kodex.tool.unifiedexec.TerminalExecutionStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecToolException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val turnMailboxTerminalTest by testSuite {
    test("instant exit, zero timeout, and start failure complete once without replacing the pending call") {
        for (status in listOf(TerminalExecutionStatus.Exited, TerminalExecutionStatus.Running, null)) {
            val terminal = TerminalFixture()
            val call = spawnCall(if (status == TerminalExecutionStatus.Running) 0 else 5)
            terminal.start = {
                if (status == null) throw UnifiedExecToolException("Cannot start terminal")
                SpawnTerminalStart(terminal.id, terminal.output(status))
            }
            scriptedBatch(listOf(call)) { provider, samples ->
                fixture(provider, execClient = terminal) { f ->
                    f.startBatch()
                    assertEquals(2, samples.size)
                    assertEquals(1, terminal.starts)
                    assertTrue(terminal.snapshots.isEmpty())
                    val result = f.commandResult()
                    if (status == null) {
                        assertContains(assertIs<StableCommandExecutionResult.Failure>(result).message, "Cannot start terminal")
                    } else {
                        val output = assertIs<StableCommandExecutionResult.Output>(result).value
                        assertEquals(status, output.status)
                        assertEquals(terminal.id, output.terminalId)
                    }
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                    assertTrue(f.errors.isEmpty())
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
                        assertEquals(
                            PendingSpawnTerminalAwait(spawn.callId, spawn.itemId, terminal.args, terminal.id, testNow, testNow + 5.seconds),
                            waiting.events.single(),
                        )
                        assertEquals(1, f.commits(AgentCommitType.PlanUpdate).size)
                        assertTrue(f.commits(AgentCommitType.ToolCommandExecution).isEmpty())
                        assertEquals(1, samples.size)
                        assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

                        val interrupt = if (interruptByTerminal) TurnControl.Steer("other-terminal", events = listOf(
                            terminalExit(EnvironmentTerminalRef.random()),
                        )) else steer("user-interrupt")
                        f.store.enqueueControl(testAgent, interrupt)
                        f.runtime.drainControls()
                        assertEquals(interrupt.events, samples.last().inputs)
                        val commitType = if (interruptByTerminal) AgentCommitType.EventTerminalExited else AgentCommitType.UserMessage
                        assertEquals(interrupt.events.single(), f.commits(commitType).last())
                        val result = assertIs<StableCommandExecutionResult.Output>(f.commandResult()).value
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
        for (status in listOf(TerminalExecutionStatus.Exited, TerminalExecutionStatus.Disconnected)) coroutineScope {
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
                        if (status == TerminalExecutionStatus.Exited) it
                        else it.copy(status = StableTerminalExitedEvent.Status.Disconnected, exitCode = null)
                    }
                    val otherInputs = if (status == TerminalExecutionStatus.Disconnected) steer("also queued").events else emptyList()
                    f.store.enqueueControl(testAgent, TurnControl.Steer("self-exit", events = listOf(event) + otherInputs))
                    returned.complete(Unit)
                    withTimeout(5_000) { worker.await() }
                    assertEquals(2, samples.size)
                    assertEquals(otherInputs, samples.last().inputs)
                    assertTrue(f.commits(AgentCommitType.EventTerminalExited).isEmpty())
                    assertEquals(status, assertIs<StableCommandExecutionResult.Output>(f.commandResult()).value.status)
                    assertEquals(1, terminal.starts)
                    assertEquals(listOf(false), terminal.snapshots)
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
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
                val result = assertIs<StableCommandExecutionResult.Output>(f.commandResult()).value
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
                val result = assertIs<StableCommandExecutionResult.Failure>(f.commandResult())
                assertContains(result.message, "Terminal ${terminal.id.value} is no longer available")
                assertEquals(1, terminal.starts)
                assertEquals(2, samples.size)
                assertTrue(f.errors.isEmpty())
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

private suspend fun RuntimeFixture.commandResult(): StableCommandExecutionResult =
    assertIs<StableCommandExecution>(commits(AgentCommitType.ToolCommandExecution).single()).result

private fun spawnCall(timeout: Long = 5) = PendingCommandExecution(
    "spawn", action = PendingCommandExecutionAction.SpawnTerminal(
        SpawnTerminalArguments("printf test", "Run test command", timeout, notifyOnExit = timeout > 0, maxOutputTokens = 128),
    ),
)

private fun terminalExit(id: EnvironmentTerminalRef) =
    StableTerminalExitedEvent(terminalId = id, name = "Run test command", command = "printf test", exitCode = 0)

private class TerminalFixture : UnifiedExecClient by NoopUnifiedExecClient {
    val id = EnvironmentTerminalRef.random()
    lateinit var args: SpawnTerminalArguments
    var starts = 0
    val snapshots = mutableListOf<Boolean>()
    var snapshotStatus: TerminalExecutionStatus? = TerminalExecutionStatus.Running
    var start: suspend () -> SpawnTerminalStart = { SpawnTerminalStart(id, null) }

    override suspend fun spawnTerminal(arguments: SpawnTerminalArguments): SpawnTerminalStart {
        starts++
        args = arguments
        return start()
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef, maxOutputTokens: Long, startedAt: Instant, timedOut: Boolean,
    ): UnifiedExecOutput? {
        assertEquals(id, terminalId)
        assertEquals(args.maxOutputTokens, maxOutputTokens)
        assertEquals(testNow, startedAt)
        snapshots += timedOut
        return snapshotStatus?.let { output(it, timedOut) }
    }

    fun output(status: TerminalExecutionStatus, timedOut: Boolean = false) = UnifiedExecOutput(
        "chunk", 0.0, exitCode = 0.takeIf { status == TerminalExecutionStatus.Exited },
        originalTokenCount = 1, output = "test", terminalId = id, status = status, timedOut = timedOut,
    )
}
