package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun validEntry(index: Int, control: TurnControl): QueuedControlEntry.Valid =
    QueuedControlEntry.Valid(rawToken = "tok-$index", index = index, control = control)

private fun corruptedEntry(index: Int): QueuedControlEntry.Corrupted =
    QueuedControlEntry.Corrupted(rawToken = "bad-$index", index = index, errorMessage = "malformed")

private fun noteControl(id: String, epoch: Long, message: String = id): TurnControl.ProgressNote =
    TurnControl.ProgressNote(id, RevertClock(epoch), message)

private fun steerControl(id: String, epoch: Long? = null, text: String = id): TurnControl.Steer =
    TurnControl.Steer(id, epoch?.let(::RevertClock), listOf(StableUserMessage(listOf(ContentItem.InputText(text)))))

private fun revertControl(id: String, epoch: Long): TurnControl.Revert =
    TurnControl.Revert(id, RevertClock(epoch), untilExclusive = 1L, resume = false)

private fun pendingSpawnTerminalAwait(callId: String = "spawn-1"): PendingSpawnTerminalAwait =
    PendingSpawnTerminalAwait(
        callId = callId,
        arguments = SpawnTerminalArguments(cmd = "echo ok", name = "build", timeout = 10),
        terminalId = EnvironmentTerminalRef.forAgent(1, 1L),
        startedAt = Instant.fromEpochSeconds(10),
        timeoutAt = Instant.fromEpochSeconds(20),
    )

private fun pendingOrdinaryTool(callId: String = "read-1"): PendingReadMedia =
    PendingReadMedia(callId = callId, arguments = ReadMediaToolArguments(path = "a.png"))

private fun pendingEventAwait(callId: String = "aw-1"): PendingAwait =
    PendingAwait(callId = callId, arguments = AwaitEventArguments("wait", 10), timeoutAt = Instant.fromEpochSeconds(20))

val controlSelectionPolicyTest by testSuite {
    test("selectRunnable satisfies all five selection rules deterministically") {
        val cur = RevertClock(5)
        val stale = RevertClock(4)
        val readPending = listOf(pendingOrdinaryTool())
        val termPending = listOf(pendingSpawnTerminalAwait())
        val eventPending = listOf(pendingEventAwait())

        // Rule 1: Earliest Corrupted entry wins across all phases, even after valid entries.
        val withCorrupted = RawControlsSnapshot(
            1L,
            listOf(validEntry(0, noteControl("n1", 5)), corruptedEntry(1), corruptedEntry(2)),
        )
        for (phase in listOf(
            AgentState.ToolPending(readPending),
            AgentState.AwaitPending(termPending),
            AgentState.ToolCompleted,
            AgentState.Completed.Success,
        )) {
            val selected = selectRunnable(phase, emptyList(), withCorrupted, cur)
            assertEquals(1, selected?.index)
            assertIs<QueuedControlEntry.Corrupted>(selected?.entry)
        }

        // Rule 2: Stale ProgressNote (targetEpoch != revertClock) wins before ready notes or main-track controls.
        val withStaleNote = RawControlsSnapshot(
            2L,
            listOf(
                validEntry(0, steerControl("s1", 5)),
                validEntry(1, noteControl("stale-1", 4)),
                validEntry(2, noteControl("stale-2", 3)),
            ),
        )
        for (phase in listOf(AgentState.ToolPending(readPending), AgentState.AwaitPending(termPending), AgentState.ToolCompleted)) {
            val selected = selectRunnable(phase, termPending, withStaleNote, cur)
            assertEquals(1, selected?.index)
            assertEquals("stale-1", (selected?.entry as QueuedControlEntry.Valid).control.commandId)
        }

        // Rule 3: ToolPending only yields to effective Revert at front of non-ProgressNote controls.
        val toolPending = AgentState.ToolPending(readPending)
        val noteThenRevert = RawControlsSnapshot(
            3L,
            listOf(validEntry(0, noteControl("n1", 5)), validEntry(1, revertControl("rev-1", 5))),
        )
        assertEquals(1, selectRunnable(toolPending, readPending, noteThenRevert, cur)?.index)

        val noteThenStaleRevert = RawControlsSnapshot(
            4L,
            listOf(validEntry(0, noteControl("n1", 5)), validEntry(1, revertControl("rev-stale", 4))),
        )
        assertNull(selectRunnable(toolPending, readPending, noteThenStaleRevert, cur))

        val steerThenRevert = RawControlsSnapshot(
            5L,
            listOf(validEntry(0, steerControl("s1", 5)), validEntry(1, revertControl("rev-1", 5))),
        )
        assertNull(selectRunnable(toolPending, readPending, steerThenRevert, cur))

        val noteOnly = RawControlsSnapshot(6L, listOf(validEntry(0, noteControl("n1", 5))))
        assertNull(selectRunnable(toolPending, readPending, noteOnly, cur))

        // Rule 4: PendingSpawnTerminalAwait skips all ready ProgressNotes, selecting first main-track control or null.
        val termPhase = AgentState.AwaitPending(termPending)
        assertNull(selectRunnable(termPhase, termPending, noteOnly, cur))
        val noteThenSteer = RawControlsSnapshot(
            7L,
            listOf(
                validEntry(0, noteControl("n1", 5)),
                validEntry(1, noteControl("n2", 5)),
                validEntry(2, steerControl("s1", 5)),
                validEntry(3, TurnControl.Compact("c1", cur, resume = false)),
            ),
        )
        assertEquals(2, selectRunnable(termPhase, termPending, noteThenSteer, cur)?.index)

        // Rule 5: Stable phases (including AwaitPending with only PendingAwait) prioritize effective front Revert,
        // else ready ProgressNotes (strict FIFO), else first main-track control (strict FIFO).
        for ((phase, pending) in listOf(
            AgentState.ToolCompleted to emptyList(),
            AgentState.UserMessage to emptyList(),
            AgentState.Completed.Success to emptyList(),
            AgentState.Empty to emptyList(),
            AgentState.AwaitPending(eventPending) to eventPending,
        )) {
            // Effective front Revert beats ProgressNote.
            assertEquals(1, selectRunnable(phase, pending, noteThenRevert, cur)?.index)
            // Ready ProgressNote beats Steer / Compact / ReconfigureExecution (even if Steer arrived first).
            val steerThenNotes = RawControlsSnapshot(
                8L,
                listOf(
                    validEntry(0, steerControl("s1", 5)),
                    validEntry(1, noteControl("n1", 5)),
                    validEntry(2, noteControl("n2", 5)),
                ),
            )
            assertEquals(1, selectRunnable(phase, pending, steerThenNotes, cur)?.index)
            // Strict FIFO among main-track controls when no ready ProgressNote exists.
            val mainTrackOnly = RawControlsSnapshot(
                9L,
                listOf(validEntry(0, steerControl("s1", 5)), validEntry(1, TurnControl.Compact("c1", cur, false))),
            )
            assertEquals(0, selectRunnable(phase, pending, mainTrackOnly, cur)?.index)
        }
        assertEquals(RevertClock(4), stale)
    }

    test("hasValidPreemptingHead ignores ProgressNote without shadowing subsequent Steer or Revert") {
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val frontier = storage.currentMainTrackFrontier()
        val epoch = frontier.revertClock
        assertFalse(storage.hasValidPreemptingHead(listOf(noteControl("n1", epoch.value)), frontier))
        assertTrue(
            storage.hasValidPreemptingHead(
                listOf(noteControl("n1", epoch.value), steerControl("s1", epoch.value)),
                frontier,
            ),
        )
        assertTrue(
            storage.hasValidPreemptingHead(
                listOf(noteControl("n1", epoch.value), revertControl("r1", epoch.value)),
                frontier,
            ),
        )
        assertFalse(
            storage.hasValidPreemptingHead(
                listOf(noteControl("n1", epoch.value), TurnControl.Resume("res-1", epoch)),
                frontier,
            ),
        )
    }

    test("idle pure ProgressNote drains silently without bumping turnClock or firing turn callbacks") {
        val scope = CoroutineScope(SupervisorJob())
        val catalog = scope.ownedProviderModelCatalog(
            OfflineModelClient,
            config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "tok")),
        )
        val wakes = mutableListOf<AgentId>()
        val store = InMemoryTurnStore(onWakeup = { wakes += it })
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        var completedCallbacks = 0
        var terminatedCallbacks = 0
        val callbacks = object : TurnNotificationCallbacks {
            override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { completedCallbacks++ }
            override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { terminatedCallbacks++ }
        }
        try {
            val runtime = runtimeForTest(
                storage = storage,
                store = store,
                catalog = catalog,
                client = OfflineModelClient,
                provider = ScriptedProvider { error("Provider must not run for idle ProgressNote") },
                turnNotificationCallbacks = callbacks,
            )
            val beforeFrontier = storage.currentMainTrackFrontier()
            assertEquals(TurnClock(0), beforeFrontier.turnClock)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, noteControl("pn-idle-1", 0L, "idle note")))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, noteControl("pn-idle-2", 0L, "second note")))
            wakes.clear()

            runtime.drainControls()

            val afterFrontier = storage.currentMainTrackFrontier()
            assertEquals(beforeFrontier, afterFrontier, "Idle ProgressNote drain must not bump turnClock or mainTrackIndex")
            assertEquals(0, completedCallbacks, "Idle ProgressNote drain must not invoke onTurnCompleted")
            assertEquals(0, terminatedCallbacks, "Idle ProgressNote drain must not invoke onTurnTerminated")
            assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
            assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
            assertTrue(wakes.isEmpty())
            val notes = storage.getCommitsIn(1L..storage.latestIndex(), setOf(CommitType.IndexEventNoSteer))
                .map { assertIs<IndexEvent.NoSteer.ProgressNote>(it.commit).message }
            assertEquals(listOf("idle note", "second note"), notes)
        } finally {
            store.close()
            catalog.close()
            scope.cancel()
        }
    }

    test("PendingSpawnTerminalAwait parks cleanly with deferred ProgressNote and orders concurrent Steer strictly as StableSpawnTerminal -> ProgressNote -> UserMessage") {
        val scope = CoroutineScope(SupervisorJob())
        val catalog = scope.ownedProviderModelCatalog(
            OfflineModelClient,
            config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "tok")),
        )
        var nowMs = 1_000L
        val wakes = mutableListOf<AgentId>()
        val store = InMemoryTurnStore(nowMs = { nowMs }, onWakeup = { wakes += it })
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val termRef = EnvironmentTerminalRef.forAgent(testAgent.value, 1L)
        val termAwait = PendingSpawnTerminalAwait(
            callId = "term-1",
            arguments = SpawnTerminalArguments(cmd = "make test", name = "test", timeout = 30),
            terminalId = termRef,
            startedAt = Instant.fromEpochSeconds(10),
            timeoutAt = Instant.fromEpochSeconds(40),
        )
        val (_, f1) = storage.beginTurn()
        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(Snapshot.PendingTools(listOf(termAwait))))
        storage.stopTurn(f1.turnClock)
        val fakeTerminalClient = object : SpawnTerminalClient {
            override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> =
                MutableStateFlow(emptyMap())

            override suspend fun spawnTerminal(
                arguments: SpawnTerminalArguments,
                terminalId: EnvironmentTerminalRef,
                dispatchTicket: String,
            ): SpawnTerminalStart = error("Unexpected spawn")

            override suspend fun snapshotTerminal(
                terminalId: EnvironmentTerminalRef,
                maxOutputTokens: Long,
                startedAt: Instant,
                timedOut: Boolean,
            ): SpawnTerminalOutput = SpawnTerminalOutput(
                chunkId = "c1",
                wallTimeSeconds = 1.0,
                exitCode = 0,
                originalTokenCount = 1L,
                output = "ok",
                terminalId = terminalId,
                status = TerminalExecutionStatus.Exited,
                timedOut = timedOut,
            )

            override fun close() {}
        }
        try {
            val runtime = runtimeForTest(
                storage = storage,
                store = store,
                catalog = catalog,
                client = OfflineModelClient,
                spawnTerminalClient = fakeTerminalClient,
                provider = ScriptedProvider {
                    commit(
                        currentFrontier(),
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)),
                    )
                    RequestFinish.Finish
                },
            )
            // Enqueue deferred ProgressNote while parked in PendingSpawnTerminalAwait -> must park silently with zero wake/watchdog.
            val deferred = noteControl("pn-term", 0L, "build green")
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, deferred))
            wakes.clear()
            runtime.drainControls()
            assertEquals(f1.turnClock, storage.currentMainTrackFrontier().turnClock, "Deferred park must not bump turnClock")
            assertEquals(listOf(deferred), store.listControlsWithVersion(testAgent).commands)
            assertTrue(wakes.isEmpty())
            nowMs += 30_000L
            assertTrue(store.claimExpiredWatchdog().isEmpty(), "Deferred park must not re-arm Watchdog")

            // Enqueue concurrent Steer(UserMessage) behind deferred ProgressNote -> must settle as StableSpawnTerminal -> ProgressNote -> UserMessage.
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, steerControl("u-next", 0L, "next step")))
            runtime.drainControls()

            val allCommits = storage.getCommitsIn(1L..storage.latestIndex())
            val termIdx = allCommits.indexOfFirst { it.commit is StableSpawnTerminal }
            val noteIdx = allCommits.indexOfFirst {
                (it.commit as? IndexEvent.NoSteer.ProgressNote)?.message == "build green"
            }
            val userIdx = allCommits.indexOfFirst {
                (it.commit as? StableUserMessage)?.content?.filterIsInstance<ContentItem.InputText>()?.firstOrNull()?.text == "next step"
            }
            assertTrue(termIdx in 0 until noteIdx && noteIdx < userIdx, "Expected StableSpawnTerminal ($termIdx) < ProgressNote ($noteIdx) < UserMessage ($userIdx)")
            assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
        } finally {
            store.close()
            catalog.close()
            scope.cancel()
        }
    }

    test("active Stop flushes current-epoch ProgressNote before TurnAborted and Completed.Failure and leaves queue clean") {
        val scope = CoroutineScope(SupervisorJob())
        val catalog = scope.ownedProviderModelCatalog(
            OfflineModelClient,
            config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "tok")),
        )
        val store = InMemoryTurnStore()
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        try {
            val runtime = runtimeForTest(
                storage = storage,
                store = store,
                catalog = catalog,
                client = OfflineModelClient,
                provider = ScriptedProvider {
                    store.enqueueControl(testAgent, noteControl("pn-before-stop", 0L, "almost done"))
                    val active = store.getTurnState(testAgent) as TurnState.Active
                    store.signalCancel(testAgent, active.leaseId)
                    awaitCancellation()
                },
            )
            store.enqueueControl(testAgent, steerControl("u-start", 0L, "go"))
            try {
                runtime.drainControls()
            } catch (_: CancellationException) {
                // Expected cancellation path
            }
            val commits = storage.getCommitsIn(1L..storage.latestIndex()).map { it.commit }
            val notePos = commits.indexOfFirst { it is IndexEvent.NoSteer.ProgressNote && it.message == "almost done" }
            val abortedPos = commits.indexOfFirst { it is IndexEvent.Steer.TurnAborted }
            val failurePos = commits.indexOfFirst { it is Completed.Failure }
            assertTrue(notePos in 0 until abortedPos && abortedPos < failurePos, "Expected ProgressNote ($notePos) < TurnAborted ($abortedPos) < Completed.Failure ($failurePos)")
            assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
            assertEquals(
                setOf("control:pn-before-stop"),
                storage.findCommittedSourceEventIds(setOf("control:pn-before-stop"), RevertClock(0)),
            )
        } finally {
            store.close()
            catalog.close()
            scope.cancel()
        }
    }
}
