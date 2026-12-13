package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TerminalCompletionPreemptedException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val turnTerminalCompletionTest by testSuite {
    test("an idle completing terminal settles by short wait before notification retirement, even when retirement fails") {
        for (status in listOf(TerminalExecutionStatus.Exited, TerminalExecutionStatus.Running, null)) coroutineScope {
            val first = terminalAwait("first")
            val terminal = CompletionTerminalClient().apply { shortStatus = status }
            fixture(ScriptedProvider { error("Completion cleanup must not sample") }, execClient = terminal, clock = testClock(),
                isSubagent = true, readCompletionStatus = { AgentCompletionOutcome.Success },
            ) { f ->
                f.storage.append(UnstableSnapshot(listOf(first)))
                terminal.onDisable = { id ->
                    assertEquals(first.terminalId, id)
                    assertTrue(f.pendingRecords().isEmpty())
                    assertEquals(1, f.terminalResults().size)
                    assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                    error("Notification service unavailable after durable settlement")
                }
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                f.drain(f.completionClear("complete", first.terminalId, listOf(first)))
                assertEquals(listOf(ShortWait(first.terminalId, false)), terminal.waits)
                assertTrue(terminal.snapshots.isEmpty())
                assertEquals(listOf(first.terminalId), terminal.disabled)
                val result = f.terminalResults().single().result
                if (status == null) {
                    val message = assertIs<StableSpawnTerminalResult.Failure>(result).message
                    assertContains(message, "Agent completed via terminal ${first.terminalId.value}")
                    assertFalse("interrupted before completion" in message)
                } else {
                    val output = assertIs<StableSpawnTerminalResult.Output>(result).value
                    assertEquals(status, output.status)
                    assertEquals(if (status == TerminalExecutionStatus.Exited) 0 else null, output.exitCode)
                    assertFalse(output.timedOut)
                }
                f.assertCompletionQuiet()
            }
        }
    }

    test("completion before replacePending still settles the started terminal and never starts the next tool") {
        coroutineScope {
            val first = terminalAwait("first")
            val spawn = PendingSpawnTerminal(first.callId, arguments = first.arguments)
            val next = terminalAwait("sibling")
            val sibling = PendingSpawnTerminal(next.callId, arguments = next.arguments)
            val started = CompletableDeferred<Unit>()
            val returnStart = CompletableDeferred<Unit>()
            var outcome: AgentCompletionOutcome? = null
            val terminal = CompletionTerminalClient().apply {
                start = {
                    assertEquals(1, starts.size)
                    started.complete(Unit)
                    returnStart.await()
                    SpawnTerminalStart(first.terminalId, null)
                }
            }
            val sample = ScriptedProvider {
                append(listOf(UnstableSnapshot(listOf(spawn, sibling))))
                RequestFinish.Continue
            }
            mockOpenAiClient {}.use { client ->
                fixture(completionProvider(ResponsesLlmProvider(client), sample), execClient = terminal, clock = testClock(),
                    isSubagent = true, readCompletionStatus = { outcome },
                ) { f ->
                    val work = async { f.drain(steer("start tools")) }
                    try {
                        withTimeout(5_000) { started.await() }
                        assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                        assertEquals(listOf(spawn, sibling), f.pendingRecords())
                        outcome = AgentCompletionOutcome.Success
                        f.store.enqueueControl(testAgent, f.completionClear("early-complete", first.terminalId, listOf(spawn, sibling)))
                    } finally {
                        returnStart.complete(Unit)
                    }
                    withTimeout(5_000) { work.await() }
                    assertEquals(1, terminal.starts.size)
                    assertEquals(listOf(ShortWait(first.terminalId, false)), terminal.waits)
                    val results = f.terminalResults().associateBy { it.callId }
                    assertExited(results.getValue(first.callId), first.terminalId)
                    assertIs<StableSpawnTerminalResult.Failure>(results.getValue(sibling.callId).result)
                    assertTrue(f.pendingRecords().isEmpty())
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("late completion cleanup cannot cancel a new terminal reusing the same call ID") {
        for (originWasSpawn in listOf(false, true)) coroutineScope {
            val first = terminalAwait("reused")
            val next = terminalAwait(first.callId)
            val firstSpawn = PendingSpawnTerminal(first.callId, arguments = first.arguments)
            val origin = if (originWasSpawn) firstSpawn else first
            var outcome: AgentCompletionOutcome? = AgentCompletionOutcome.Success
            val terminal = CompletionTerminalClient().apply { start = { SpawnTerminalStart(next.terminalId, null) } }
            var samples = 0
            val sample = ScriptedProvider {
                assertEquals(1, ++samples)
                append(listOf(UnstableSnapshot(listOf(PendingSpawnTerminal(next.callId, arguments = next.arguments)))))
                RequestFinish.Continue
            }
            mockOpenAiClient {}.use { client ->
                fixture(completionProvider(ResponsesLlmProvider(client), sample), execClient = terminal, clock = testClock(),
                    isSubagent = true, readCompletionStatus = { outcome },
                    hasPendingCompletionForTerminal = { _, id -> id == first.terminalId },
                ) { f ->
                    f.storage.append(UnstableSnapshot(listOf(origin)))
                    val oldClear = f.completionClear("round-1", first.terminalId, listOf(origin))
                    if (originWasSpawn) f.storage.append(UnstableSnapshot(listOf(first)))
                    outcome = null
                    f.drain(steer("reopened round"))
                    assertEquals(listOf(next), f.pendingRecords())
                    assertExited(f.terminalResults().single(), first.terminalId)

                    outcome = AgentCompletionOutcome.Success
                    f.drain(oldClear)
                    assertEquals(listOf(next), f.pendingRecords())
                    assertEquals(1, f.terminalResults().size)
                    f.drain(f.completionClear("round-2", next.terminalId, listOf(next)))
                    assertEquals(listOf(ShortWait(first.terminalId, false), ShortWait(next.terminalId, false)), terminal.waits)
                    assertExited(f.terminalResults().last(), next.terminalId)
                    assertTrue(f.pendingRecords().isEmpty())
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("reopened cleanup only settles its own terminal, including reopening during short wait") {
        for (reopenDuringWait in listOf(false, true)) coroutineScope {
            val first = terminalAwait("first")
            val second = terminalAwait("second")
            var outcome = AgentCompletionOutcome.Success.takeIf { reopenDuringWait }
            val terminal = CompletionTerminalClient().apply { onWait = { outcome = null } }
            mockOpenAiClient {}.use { client ->
                val responses = ResponsesLlmProvider(client)
                val noSample = ScriptedProvider { error("ClearPending must not sample") }
                fixture(completionProvider(responses, noSample), execClient = terminal, clock = testClock(),
                    isSubagent = true, readCompletionStatus = { outcome },
                ) { f ->
                    f.storage.append(UnstableSnapshot(listOf(first, second)))
                    f.drain(f.completionClear("complete-then-reopen", first.terminalId, listOf(first, second)))
                    assertEquals(listOf(second), f.pendingRecords())
                    assertExited(f.terminalResults().single(), first.terminalId)
                    if (!reopenDuringWait) assertTrue(terminal.disabled.isEmpty())
                    f.drain(TurnControl.ClearPending("explicit-user-clear", f.storage.currentHead().revertClock))
                    assertTrue(f.pendingRecords().isEmpty())
                    assertIs<StableSpawnTerminalResult.Failure>(f.terminalResults().last().result)
                    assertEquals(listOf(ShortWait(first.terminalId, false)), terminal.waits)
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("a missing completion head only authorizes globally unique await keys") {
        coroutineScope {
            val first = terminalAwait("first")
            val unrelated = pendingAwait("old-await")
            val terminal = CompletionTerminalClient()
            mockOpenAiClient {}.use { client ->
                val provider = completionProvider(ResponsesLlmProvider(client), ScriptedProvider { error("Unexpected sampling") })
                fixture(provider, execClient = terminal, clock = testClock(),
                    isSubagent = true, readCompletionStatus = { AgentCompletionOutcome.Success },
                ) { f ->
                    f.storage.append(UnstableSnapshot(listOf(first, unrelated)))
                    val clear = f.completionClear("no-head", null, listOf(first, unrelated)).copy(completionHeadIndex = null)
                    f.drain(clear)
                    assertEquals(listOf(unrelated), f.pendingRecords())
                    assertIs<StableSpawnTerminalResult.Failure>(f.terminalResults().single().result)
                    assertTrue(terminal.waits.isEmpty())
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("a late clear cannot cross an empty snapshot and retire a reused ordinary tool") {
        coroutineScope {
            val plan = pendingPlan("reused-plan")
            mockOpenAiClient {}.use { client ->
                val provider = completionProvider(ResponsesLlmProvider(client), ScriptedProvider { error("Unexpected sampling") })
                fixture(provider, isSubagent = true, readCompletionStatus = { AgentCompletionOutcome.Success }) { f ->
                    f.storage.append(UnstableSnapshot(listOf(plan)))
                    val old = f.completionClear("old-plan", null, listOf(plan))
                    f.storage.append(UnstableSnapshot(emptyList()))
                    f.storage.append(UnstableSnapshot(listOf(plan)))
                    f.drain(old)
                    assertEquals(listOf(plan), f.pendingRecords())
                    assertTrue(f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate)).isEmpty())
                    f.drain(f.completionClear("new-plan", null, listOf(plan)))
                    assertTrue(f.pendingRecords().isEmpty())
                    assertEquals(1, f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate)).size)
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("revert prunes stale completion controls without discarding cleanup signed for the new epoch") {
        for (scenario in RevertedCompletion.entries) coroutineScope {
            val first = terminalAwait("first")
            val second = terminalAwait("second")
            val caller = if (scenario == RevertedCompletion.BackgroundCaller) EnvironmentTerminalRef.random() else first.terminalId
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val terminal = CompletionTerminalClient()
            val outcome = AgentCompletionOutcome.Success.takeUnless { scenario == RevertedCompletion.Reopened }
            lateinit var f: RuntimeFixture
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun revertTo(
                    expectedRevertClock: RevertClock, expectedTurnClock: TurnClock, commitIndex: Int,
                ): TimelineHead = backing.revertTo(expectedRevertClock, expectedTurnClock, commitIndex).also {
                    // Storage owns which obligations survive. Deliver only its new-epoch
                    // result here; the runner must not prune it with the old controls.
                    when (scenario) {
                        RevertedCompletion.Truncated -> Unit
                        RevertedCompletion.Completed ->
                            f.store.enqueueControl(testAgent, f.completionClear("carried", first.terminalId, listOf(first, second)))
                        RevertedCompletion.Reopened ->
                            f.store.enqueueControl(testAgent, f.completionClear("carried", first.terminalId, emptyList()))
                        RevertedCompletion.BackgroundCaller ->
                            f.store.enqueueControl(testAgent, f.completionClear("carried", caller, listOf(second)))
                    }
                }
            }
            mockOpenAiClient {}.use { client ->
                val provider = completionProvider(ResponsesLlmProvider(client), ScriptedProvider { error("Unexpected sampling") })
                fixture(provider, storage = storage, execClient = terminal, clock = testClock(),
                    isSubagent = true, readCompletionStatus = { outcome },
                ) { runtime ->
                    f = runtime
                    val withoutWaits = f.storage.latestIndex()
                    val authorized = if (scenario == RevertedCompletion.BackgroundCaller) listOf(second) else listOf(first, second)
                    val retained = f.storage.append(UnstableSnapshot(authorized))
                    f.storage.appendMessageCommit("later A-track commit")
                    val stale = f.completionClear("old-epoch", caller, authorized)
                    val boundary = if (scenario == RevertedCompletion.Truncated) withoutWaits else retained
                    f.drain(TurnControl.Revert("rewind", checkNotNull(stale.targetEpoch), boundary + 1), stale)
                    assertEquals(if (scenario == RevertedCompletion.Truncated) emptyList() else listOf("carried"),
                        f.store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                    assertTrue(f.terminalResults().isEmpty())
                    f.drain()
                    val results = f.terminalResults().associateBy { it.callId }
                    when (scenario) {
                        RevertedCompletion.Truncated -> assertTrue(results.isEmpty())
                        RevertedCompletion.Completed -> {
                            assertExited(results.getValue(first.callId), first.terminalId)
                            assertIs<StableSpawnTerminalResult.Failure>(results.getValue(second.callId).result)
                        }
                        RevertedCompletion.Reopened -> assertExited(results.getValue(first.callId), first.terminalId)
                        RevertedCompletion.BackgroundCaller -> {
                            assertIs<StableSpawnTerminalResult.Failure>(results.getValue(second.callId).result)
                            assertTrue(terminal.waits.isEmpty())
                        }
                    }
                    assertEquals(if (scenario == RevertedCompletion.Reopened) listOf(second) else emptyList(), f.pendingRecords())
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("the final persistence fence catches completion after both fast reads, including complete-reopen-deliver ABA") {
        for (wake in SettlementWake.entries) for (race in CompletionRace.entries) coroutineScope {
            val first = terminalAwait("first")
            val ordinarySibling = terminalAwait("sibling")
            val pending = if (wake == SettlementWake.User || race == CompletionRace.Reopened) {
                listOf(first, ordinarySibling)
            } else {
                listOf(first)
            }
            val terminal = CompletionTerminalClient()
            var outcome: AgentCompletionOutcome? = null
            var guarded = false
            val atFence = CompletableDeferred<Unit>()
            val continueFence = CompletableDeferred<Unit>()
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val guardedAttempts = mutableListOf<EnvironmentTerminalRef>()
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun settlePendingIfNotCompletedByTerminal(
                    revertClock: RevertClock, turnClock: TurnClock, pending: PendingRecord,
                    completed: AgentCommit.CompletedTool?, timestamp: Instant, trailingCommits: List<AgentCommit>,
                    patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
                    rejectIfTerminalGuarded: EnvironmentTerminalRef, rejectIfCompleted: Boolean,
                ): Int {
                    assertEquals(wake != SettlementWake.User, rejectIfCompleted)
                    guardedAttempts += rejectIfTerminalGuarded
                    assertEquals(TerminalExecutionStatus.Running,
                        assertIs<StableSpawnTerminalResult.Output>(assertIs<StableSpawnTerminal>(completed).result).value.status)
                    if (rejectIfTerminalGuarded == first.terminalId) {
                        atFence.complete(Unit)
                        continueFence.await()
                        if (guarded) throw TerminalCompletionPreemptedException(first.terminalId)
                    }
                    return backing.settlePendingIfAt(revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings)
                }
            }
            val statusReads = mutableListOf<AgentCompletionOutcome?>()
            val fastGuardReads = mutableListOf<Boolean>()
            fixture(ScriptedProvider { RequestFinish.Skipped }, storage = storage, execClient = terminal, clock = testClock(),
                isSubagent = true, readCompletionStatus = { outcome.also { statusReads += it } },
                hasPendingCompletionForTerminal = { _, id -> (id == first.terminalId && guarded).also { fastGuardReads += it } },
            ) { f ->
                f.storage.append(UnstableSnapshot(pending))
                val clear = f.completionClear("outbox", first.terminalId, pending)
                val control = when (wake) {
                    SettlementWake.User -> steer("user wake")
                    SettlementWake.Timeout -> TurnControl.AwaitTimeout("timeout", f.storage.currentHead().revertClock, first.callId)
                    SettlementWake.Background -> TurnControl.Steer("terminal exit", events = listOf(
                        StableTerminalExitedEvent(terminalId = first.terminalId, name = "first", command = "printf done", exitCode = 0),
                    ))
                }
                val worker = async { f.drain(control) }
                try {
                    withTimeout(5_000) { atFence.await() }
                    assertTrue(statusReads.isNotEmpty())
                    assertTrue(statusReads.all { it == null })
                    assertEquals(listOf(false), fastGuardReads)
                    assertEquals(listOf(first.terminalId), terminal.snapshots)
                    assertTrue(terminal.waits.isEmpty())
                    assertTrue(f.terminalResults().isEmpty())
                    outcome = AgentCompletionOutcome.Success
                    guarded = true
                    if (race == CompletionRace.Reopened) outcome = null
                    if (race != CompletionRace.OutboxPaused) f.store.enqueueControl(testAgent, clear)
                    // This is the runner boundary: a non-disappearing guard remains even
                    // after the publisher delivers and removes its outbox row.
                } finally {
                    continueFence.complete(Unit)
                }
                withTimeout(5_000) { worker.await() }
                val handedOff = wake != SettlementWake.User && race != CompletionRace.Reopened
                if (race == CompletionRace.OutboxPaused) {
                    if (handedOff) assertTrue(f.terminalResults().isEmpty())
                    f.drain(clear)
                }
                val expectedTimedOut = wake == SettlementWake.Timeout && !handedOff
                assertEquals(listOf(ShortWait(first.terminalId, expectedTimedOut)), terminal.waits, "$wake / $race")
                val results = f.terminalResults().associateBy { it.callId }
                val firstResult = results.getValue(first.callId)
                assertExited(firstResult, first.terminalId)
                assertEquals(expectedTimedOut, assertIs<StableSpawnTerminalResult.Output>(firstResult.result).value.timedOut)
                if (ordinarySibling in pending) {
                    assertEquals(listOf(first.terminalId, ordinarySibling.terminalId), guardedAttempts)
                    assertEquals(TerminalExecutionStatus.Running,
                        assertIs<StableSpawnTerminalResult.Output>(results.getValue(ordinarySibling.callId).result).value.status)
                } else {
                    assertEquals(listOf(first.terminalId), guardedAttempts)
                }
                assertTrue(f.storage.getCommitsIn(
                    0..f.storage.latestIndex(), setOf(AgentCommitType.EventTerminalExited),
                ).isEmpty(), "T1's exit wake must not duplicate its tool result")
                assertTrue(f.pendingRecords().isEmpty())
                f.assertCompletionQuiet()
            }
        }
    }
}

private enum class SettlementWake { User, Timeout, Background }
private enum class CompletionRace { OutboxPaused, OutboxDelivered, Reopened }
private enum class RevertedCompletion { Truncated, Completed, Reopened, BackgroundCaller }

private fun completionProvider(responses: ResponsesLlmProvider, sample: ScriptedProvider) =
    object : AgentLlmProvider by sample {
        override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
            responses.completeToolCall(host, completed)

        override suspend fun clearPending(
            host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
        ): Int = responses.clearPending(host, message, includeAwaits, onCommitted)

        override suspend fun clearPendingMatching(
            host: ProviderHost, message: String, includeAwaits: Boolean,
            shouldClear: (PendingRecord) -> Boolean, onCommitted: (Int) -> Unit,
        ): Int = responses.clearPendingMatching(host, message, includeAwaits, shouldClear, onCommitted)
    }

private suspend fun RuntimeFixture.terminalResults() =
    storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.ToolSpawnTerminal)).map { assertIs<StableSpawnTerminal>(it.commit) }

private suspend fun RuntimeFixture.pendingRecords() = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()

private suspend fun RuntimeFixture.completionClear(
    id: String, terminal: EnvironmentTerminalRef?, authorized: List<PendingRecord>,
): TurnControl.ClearPending {
    val head = storage.currentHead()
    return TurnControl.ClearPending(id, head.revertClock,
        completedByTerminalId = terminal, fromCompletion = true,
        allowedPendingKeys = authorized.map { it.completionScopeKey() }, completionHeadIndex = head.headIndex,
    )
}

private fun assertExited(result: StableSpawnTerminal, terminal: EnvironmentTerminalRef) {
    val output = assertIs<StableSpawnTerminalResult.Output>(result.result).value
    assertEquals(terminal, output.terminalId)
    assertEquals(TerminalExecutionStatus.Exited, output.status)
    assertEquals(0, output.exitCode)
}

private fun terminalAwait(callId: String) = PendingSpawnTerminalAwait(
    callId, arguments = SpawnTerminalArguments("printf done", "Complete $callId", 5L, notifyOnExit = true, maxOutputTokens = 128),
    terminalId = EnvironmentTerminalRef.random(), startedAt = testNow, timeoutAt = testNow + 5.seconds,
)

private data class ShortWait(val terminal: EnvironmentTerminalRef, val timedOut: Boolean)

private class CompletionTerminalClient : SpawnTerminalClient by NoopSpawnTerminalClient {
    val starts = mutableListOf<SpawnTerminalArguments>()
    val snapshots = mutableListOf<EnvironmentTerminalRef>()
    val waits = mutableListOf<ShortWait>()
    val disabled = mutableListOf<EnvironmentTerminalRef>()
    var shortStatus: TerminalExecutionStatus? = TerminalExecutionStatus.Exited
    var start: suspend () -> SpawnTerminalStart = { error("Unexpected terminal started") }
    var onWait: suspend () -> Unit = {}
    var onDisable: suspend (EnvironmentTerminalRef) -> Unit = {}

    override suspend fun spawnTerminal(arguments: SpawnTerminalArguments): SpawnTerminalStart {
        starts += arguments
        return start()
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef, maxOutputTokens: Long, startedAt: Instant, timedOut: Boolean,
    ): SpawnTerminalOutput {
        snapshots += terminalId
        return output(terminalId, TerminalExecutionStatus.Running, timedOut)
    }

    override suspend fun awaitTerminalSnapshot(
        terminalId: EnvironmentTerminalRef, maxOutputTokens: Long, startedAt: Instant, timedOut: Boolean, timeoutMs: Long,
    ): SpawnTerminalOutput? {
        assertEquals(128L, maxOutputTokens)
        assertEquals(testNow, startedAt)
        assertEquals(1_500L, timeoutMs)
        waits += ShortWait(terminalId, timedOut)
        onWait()
        return shortStatus?.let { output(terminalId, it, timedOut) }
    }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        disabled += terminalId
        onDisable(terminalId)
    }

    private fun output(terminal: EnvironmentTerminalRef, status: TerminalExecutionStatus, timedOut: Boolean) = SpawnTerminalOutput(
        "chunk", 0.0, exitCode = 0.takeIf { status == TerminalExecutionStatus.Exited }, originalTokenCount = 1,
        output = "done", terminalId = terminal, status = status, timedOut = timedOut,
    )
}
