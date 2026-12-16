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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val turnTerminalCompletionTest by testSuite {
    test("subagent completion mid-tool-batch never stops remaining tools, clears awaits, or cancels pending asks") {
        coroutineScope {
            val first = terminalAwait("first")
            val sibling = terminalAwait("sibling")
            val firstSpawn = PendingSpawnTerminal(first.callId, arguments = first.arguments)
            val siblingSpawn = PendingSpawnTerminal(sibling.callId, arguments = sibling.arguments)
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var outcome: AgentCompletionOutcome? = null
            val terminal = OrthogonalTerminalClient().apply {
                start = { args, allocatedId ->
                    if (args.name == first.arguments.name) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        SpawnTerminalStart(allocatedId, null)
                    } else {
                        SpawnTerminalStart(allocatedId, null)
                    }
                }
            }
            val sample = ScriptedProvider {
                append(listOf(UnstableSnapshot(listOf(firstSpawn, siblingSpawn))))
                RequestFinish.Continue
            }
            mockOpenAiClient {}.use { client ->
                fixture(
                    orthogonalProvider(ResponsesLlmProvider(client), sample),
                    execClient = terminal,
                    clock = testClock(),
                    isSubagent = true,
                    readCompletionStatus = { outcome },
                ) { f ->
                    val ask = f.storage.createAskUser(
                        RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Pending", "Still waiting?"))),
                    )
                    val work = async { f.drain(steer("start both tools")) }
                    try {
                        withTimeout(5_000) { firstStarted.await() }
                        // Subagent completes while tool 1 is starting; completion must have zero runtime side effects.
                        outcome = AgentCompletionOutcome.Success
                    } finally {
                        releaseFirst.complete(Unit)
                    }
                    withTimeout(5_000) { work.await() }

                    assertEquals(listOf(first.arguments, sibling.arguments), terminal.starts)
                    val head = f.storage.currentHead()
                    val parked = assertIs<AgentState.AwaitPending>(f.storage.getStateAt(head.revertClock, head.headIndex))
                    assertEquals(terminal.startedIds, parked.events.map { assertIs<PendingSpawnTerminalAwait>(it).terminalId })
                    assertTrue(f.storage.getAskUsersAt(head.headIndex).single { it.askId == ask.askId }.isPending)
                    assertTrue(f.terminalResults().isEmpty())
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("completed subagent settles PendingSpawnTerminalAwait normally on terminal exit, timeout, and user steer") {
        for (wake in listOf("terminal_exit", "timeout", "user_steer")) coroutineScope {
            val notifyOnExit = wake != "timeout"
            val awaited = terminalAwait("t1", notifyOnExit = notifyOnExit)
            val terminal = OrthogonalTerminalClient().apply {
                snapshotStatus = if (wake == "terminal_exit") TerminalExecutionStatus.Exited else TerminalExecutionStatus.Running
            }
            val turns = mutableListOf<ProviderTurn>()
            val sample = ScriptedProvider { turn ->
                turns += turn
                append(listOf(finalAnswer()))
                RequestFinish.Finish
            }
            mockOpenAiClient {}.use { client ->
                fixture(
                    orthogonalProvider(ResponsesLlmProvider(client), sample),
                    execClient = terminal,
                    clock = testClock(),
                    isSubagent = true,
                    readCompletionStatus = { AgentCompletionOutcome.Success },
                ) { f ->
                    f.storage.append(UnstableSnapshot(listOf(awaited)))
                    val control = when (wake) {
                        "terminal_exit" -> TurnControl.Steer(
                            "exit-1",
                            events = listOf(
                                StableTerminalExitedEvent(
                                    terminalId = awaited.terminalId,
                                    name = awaited.arguments.name,
                                    command = awaited.arguments.cmd,
                                    exitCode = 0,
                                ),
                            ),
                        )
                        "timeout" -> TurnControl.AwaitTimeout("timeout-1", f.storage.currentHead().revertClock, awaited.callId)
                        else -> steer("user-wake")
                    }
                    f.drain(control)

                    assertEquals(listOf(awaited.terminalId to (wake == "timeout")), terminal.snapshots)
                    assertTrue(f.pendingRecords().isEmpty())
                    val result = assertIs<StableSpawnTerminalResult.Output>(f.terminalResults().single().result).value
                    assertEquals(awaited.terminalId, result.terminalId)
                    assertEquals(wake == "timeout", result.timedOut)
                    if (wake == "terminal_exit") {
                        assertEquals(TerminalExecutionStatus.Exited, result.status)
                        assertTrue(
                            f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.EventTerminalExited)).isEmpty(),
                            "Self terminal exit must still be absorbed into its tool result",
                        )
                    } else {
                        assertEquals(TerminalExecutionStatus.Running, result.status)
                    }
                    assertEquals(if (!notifyOnExit) listOf(awaited.terminalId) else emptyList(), terminal.disabled)
                    // Completed subagent samples normally for the settled await, then exits without completion reminder.
                    assertEquals(1, turns.size)
                    assertTrue(turns.none { it.resumeReason == ResumeReason.SubagentCompletionRequired })
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("completed subagent handles explicit ClearPending and unclaimed ToolPending cleanup without cancelling AskUser") {
        coroutineScope {
            val awaited = terminalAwait("await-keep")
            val pendingTool = pendingPlan("unclaimed-plan")
            mockOpenAiClient {}.use { client ->
                val provider = orthogonalProvider(ResponsesLlmProvider(client), ScriptedProvider { error("Unexpected sampling") })
                fixture(
                    provider,
                    clock = testClock(),
                    isSubagent = true,
                    readCompletionStatus = { AgentCompletionOutcome.Success },
                ) { f ->
                    val ask = f.storage.createAskUser(
                        RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Open", "Keep open?"))),
                    )
                    f.storage.append(UnstableSnapshot(listOf(pendingTool, awaited)))

                    // Unclaimed ToolPending on a completed subagent still clears tools and leaves awaits intact.
                    f.drain()
                    assertEquals(listOf(awaited), f.pendingRecords())
                    assertEquals(1, f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate)).size)
                    assertTrue(f.storage.getAskUsersAt(f.storage.latestIndex()).single { it.askId == ask.askId }.isPending)

                    // Explicit user ClearPending(includeAwaits = true) still clears awaits while leaving AskUser pending.
                    f.drain(TurnControl.ClearPending("user-clear-all", f.storage.currentHead().revertClock, includeAwaits = true))
                    assertTrue(f.pendingRecords().isEmpty())
                    assertIs<StableSpawnTerminalResult.Failure>(f.terminalResults().single().result)
                    assertTrue(f.storage.getAskUsersAt(f.storage.latestIndex()).single { it.askId == ask.askId }.isPending)
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("R6: completed subagent parked in PendingSpawnTerminalAwait reconfigures cleanly and honors notify_on_exit dedup") {
        for (notifyOnExit in listOf(false, true)) coroutineScope {
            val awaited = terminalAwait("reconf-sub-$notifyOnExit", notifyOnExit = notifyOnExit)
            val terminal = OrthogonalTerminalClient().apply { snapshotStatus = TerminalExecutionStatus.Running }
            val turns = mutableListOf<ProviderTurn>()
            val sample = ScriptedProvider { turn ->
                turns += turn
                append(listOf(finalAnswer()))
                RequestFinish.Finish
            }
            mockOpenAiClient {}.use { client ->
                fixture(
                    orthogonalProvider(ResponsesLlmProvider(client), sample),
                    execClient = terminal,
                    clock = testClock(),
                    isSubagent = true,
                    readCompletionStatus = { AgentCompletionOutcome.Success },
                ) { f ->
                    f.storage.append(UnstableSnapshot(listOf(awaited)))
                    val epoch = f.storage.currentHead().revertClock
                    f.drain(TurnControl.ReconfigureExecution("reconf-$notifyOnExit", epoch, ResponsesPatch(model = OpenAiModelId("m-$notifyOnExit"))))
                    assertEquals(1, turns.size)
                    assertEquals(ResumeReason.ExecutionReconfigured, turns.single().resumeReason)
                    assertEquals(ContinuationObligation.SettledWork, turns.single().continuationObligation)
                    assertEquals(OpenAiModelId("m-$notifyOnExit"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                    assertEquals(if (!notifyOnExit) listOf(awaited.terminalId) else emptyList(), terminal.disabled)

                    // Subsequent TerminalExited(ref): suppressed when notifyOnExit=false, delivered when notifyOnExit=true.
                    val lateExit = TurnControl.Steer(
                        "late-exit-$notifyOnExit",
                        targetEpoch = null,
                        events = listOf(
                            StableTerminalExitedEvent(
                                terminalId = awaited.terminalId,
                                name = awaited.arguments.name,
                                command = awaited.arguments.cmd,
                                exitCode = 0,
                            ),
                        ),
                    )
                    f.drain(lateExit)
                    assertEquals(if (notifyOnExit) 2 else 1, turns.size)
                    assertEquals(
                        if (notifyOnExit) 1 else 0,
                        f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.EventTerminalExited)).size,
                    )
                    assertTrue(turns.none { it.resumeReason == ResumeReason.SubagentCompletionRequired })
                    f.assertCompletionQuiet()
                }
            }
        }
    }
}

private fun orthogonalProvider(responses: ResponsesLlmProvider, sample: ScriptedProvider) =
    object : AgentLlmProvider by sample {
        override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
            responses.completeToolCall(host, completed)

        override suspend fun clearPending(
            host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
        ): Int = responses.clearPending(host, message, includeAwaits, onCommitted)
    }

private suspend fun RuntimeFixture.terminalResults() =
    storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.ToolSpawnTerminal))
        .map { assertIs<StableSpawnTerminal>(it.commit) }

private suspend fun RuntimeFixture.pendingRecords() = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()

private fun terminalAwait(callId: String, notifyOnExit: Boolean = true) = PendingSpawnTerminalAwait(
    callId,
    arguments = SpawnTerminalArguments("printf done", "Run $callId", 5L, notifyOnExit = notifyOnExit, maxOutputTokens = 128),
    terminalId = EnvironmentTerminalRef.random(),
    startedAt = testNow,
    timeoutAt = testNow + 5.seconds,
)

private class OrthogonalTerminalClient : SpawnTerminalClient by NoopSpawnTerminalClient {
    val starts = mutableListOf<SpawnTerminalArguments>()
    val startedIds = mutableListOf<EnvironmentTerminalRef>()
    val snapshots = mutableListOf<Pair<EnvironmentTerminalRef, Boolean>>()
    val disabled = mutableListOf<EnvironmentTerminalRef>()
    var snapshotStatus: TerminalExecutionStatus? = TerminalExecutionStatus.Running
    var start: suspend (SpawnTerminalArguments, EnvironmentTerminalRef) -> SpawnTerminalStart = { _, _ -> error("Unexpected terminal started") }

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart {
        starts += arguments
        startedIds += terminalId
        return start(arguments, terminalId)
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? {
        assertEquals(128L, maxOutputTokens)
        assertEquals(testNow, startedAt)
        snapshots += terminalId to timedOut
        return snapshotStatus?.let { status ->
            SpawnTerminalOutput(
                "chunk", 0.0, exitCode = 0.takeIf { status == TerminalExecutionStatus.Exited },
                originalTokenCount = 1, output = "done", terminalId = terminalId, status = status, timedOut = timedOut,
            )
        }
    }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        disabled += terminalId
    }
}
