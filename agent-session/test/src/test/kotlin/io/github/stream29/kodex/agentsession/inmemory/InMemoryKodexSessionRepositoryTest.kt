@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchBoundary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.historyReadInstruction
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val inMemoryKodexSessionRepositoryTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("Agent read snapshot shares persisted child and parent facts with batch metadata") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(), InMemorySessionStore())
            val root = repository.createInitialized(fixtureSettings("root"))
            val child = repository.spawnSubagent(root, fixtureSettings("worker"), userMessage()).agentId
            val missing = AgentId(child.value + 1)
            assertNull(repository.withAgentReadSnapshot(missing) { Unit })
            val metadata = repository.readAgentMetadata(listOf(child, missing, root))
            assertEquals(setOf(child, root), metadata.keys)
            val escaped = assertNotNull(repository.withAgentReadSnapshot(child) {
                val head = storage.currentHead()
                val neighborhood = assertNotNull(readNeighborhood(child, false, emptySet()))
                assertEquals(metadata[child], neighborhood)
                assertEquals(root, neighborhood.parent?.identity?.agentId)
                assertEquals(storage.getCommitAtOrBefore(head.headIndex)?.createdAt, neighborhood.selected?.updatedAt)
                assertEquals("worker", storage.getSettingsAt(head.headIndex).name)
                storage
            })
            assertFailsWith<IllegalStateException> { escaped.currentHead() }
        }

        test("completed subagent has zero runtime cleanup, allows spawning children and AskUsers, and notifies already-completed parents") {
            val store = InMemorySessionStore()
            val dependencies = testKodexAgentDependencies()
            val repository = InMemoryKodexSessionRepository(dependencies, store)
            val peer = InMemoryKodexSessionRepository(dependencies, store)
            val root = repository.createInitialized(fixtureSettings("root"))
            val child = repository.spawnSubagent(root, fixtureSettings("child"), userMessage()).agentId
            val storage = assertNotNull(repository.storageOrNull(child))
            val wait = PendingAwait(
                "wait-call",
                arguments = AwaitEventArguments("Wait for input", 60),
                timeoutAt = Instant.parse("2040-01-01T00:00:00Z"),
            )
            storage.append(UnstableSnapshot(listOf(wait)))

            val completed = peer.completeAgent(child, AgentCompletionOutcome.Success, null)
            assertTrue(completed.transitioned)
            assertEquals(AgentCompletionOutcome.Success, completed.outcome)
            // Zero cleanup: initial steer stays, no ClearPending injected, pending await stays intact.
            assertTrue(peer.turnStore.listControlsWithVersion(child).commands.none { it is TurnControl.ClearPending })
            assertEquals(listOf(wait), storage.getUnstableAtOrNull(storage.latestIndex()))

            // Completed subagent may still spawn children and create AskUsers.
            val grandchild = repository.spawnSubagent(child, fixtureSettings("grandchild"), userMessage("nested")).agentId
            val ask = repository.create(
                child,
                RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Ask", "Continue?"))),
                AskUserDeliveryMode.SynchronousCli,
            )
            assertTrue(ask.isPending)

            // Completing grandchild still notifies its already-completed direct parent.
            assertTrue(peer.completeAgent(grandchild, AgentCompletionOutcome.Success, null).transitioned)
            val noticesToChild = peer.turnStore.listControlsWithVersion(child).commands
                .filterIsInstance<TurnControl.Steer>()
                .flatMap { it.events }
                .filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(
                listOf(StableSubagentCompletedEvent(grandchild, completionEventId = "agent:${grandchild.value}:completed:0")),
                noticesToChild,
            )
        }

        test("a timeout enqueued by one host wakes only its original Agent on another host") {
            runTest {
                val store = InMemorySessionStore()
                val firstHost = backgroundScope.supervisorChildScope()
                var now = Instant.fromEpochSeconds(1_700_000_000)
                val deadline = now + 1.seconds
                val client = mockOpenAiClient {
                    createResponse { _ -> flowOf(ResponsesStreamEvent.Completed(Response(id = "after_wait", endTurn = true))) }
                }
                testKodexAgentDependencies(client, clock = object : Clock {
                    override fun now(): Instant = now
                }).use { dependencies ->
                    val first = firstHost.InMemoryKodexSessionRepository(dependencies, store)
                    val id = first.createInitialized()
                    val storage = assertNotNull(first.storageOrNull(id))
                    val wait = PendingAwait("deadline", arguments = AwaitEventArguments("Wait for deadline", 1), timeoutAt = deadline)
                    val index = storage.append(UnstableSnapshot(listOf(wait)))
                    assertEquals(TurnState.NotActive, first.turnStore.getTurnState(id))
                    val peer = backgroundScope.InMemoryKodexSessionRepository(dependencies, store)
                    val timeline = assertNotNull(peer.getAgentStorage(id))
                    assertEquals(listOf(wait), timeline.getUnstableAtOrNull(index))
                    val forkId = assertNotNull(peer.createAgentFork(id, untilExclusive = null)).rootAgentId
                    assertTrue(peer.turnStore.listControlsWithVersion(id).commands.isEmpty())
                    now = deadline
                    testScheduler.advanceTimeBy(1.seconds)
                    testScheduler.runCurrent()
                    firstHost.cancelAndJoin()
                    assertFailsWith<IllegalStateException> { storage.latestIndex() }

                    val timeout = assertIs<TurnControl.AwaitTimeout>(peer.turnStore.listControlsWithVersion(id).commands.single())
                    assertEquals(timeline.currentHead().revertClock, timeout.targetEpoch)
                    assertEquals(wait.callId, timeout.callId)
                    assertTrue(peer.turnStore.listControlsWithVersion(forkId).commands.isEmpty())
                    peer.drainControls(id)

                    val settled = timeline.getCommitsIn(0..timeline.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent)).single()
                    val result = assertIs<StableAwait>(settled.commit)
                    assertEquals(wait.callId, result.callId)
                    assertTrue(assertIs<StableAwaitEventResult.Output>(result.result).value.timedOut)
                    assertEquals(emptyList(), timeline.getUnstableAtOrNull(settled.index))
                    assertTrue(peer.turnStore.listControlsWithVersion(id).commands.isEmpty())
                    assertEquals(TurnState.NotActive, peer.turnStore.getTurnState(id))
                }
            }
        }

        test("a sparse fork keeps the checkpoint but not a continuation or wait, and rewinds independently") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val sourceId = repository.createInitialized(fixtureSettings("source"))
            val source = assertNotNull(repository.storageOrNull(sourceId))
            val old = source.append(StableAssistantMessage(listOf(ContentItem.OutputText("outside"))))
            val frontier = source.currentMainTrackFrontier()
            val currentEpoch = source.revertTo(frontier.revertClock, frontier.turnClock, old).revertClock
            val wait = PendingAwait(
                callId = "source-only",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(1000)), "Wait for deadline"),
                timeoutAt = Instant.parse("2030-01-01T00:00:00Z"),
                armedForAgentId = sourceId,
            )
            source.append(UnstableSnapshot(listOf(wait)))
            val continuation = StableContinuation(
                ContinuationCursor.Responses(
                    providerId = "test-provider",
                    model = OpenAiModelId("test-model"),
                    cwd = source.getSettingsAt(0).cwd,
                    previousResponseId = "source_response",
                ),
                revertClock = currentEpoch.value,
            )
            val checkpoint = StableContextCompaction(encryptedContent = "compact")
            val packedAt = source.append(checkpoint, continuation)
            val sourceHead = source.currentHead()
            assertFailsWith<RevertClockMismatchException> {
                repository.createAgentFork(sourceId, untilExclusive = null, expectedRevertClock = frontier.revertClock)
            }
            assertEquals(listOf(sourceId), repository.listEntries().map { it.rootAgentId })

            val fork = assertNotNull(repository.createAgentFork(sourceId, packedAt + 1, sourceHead.revertClock))
            assertEquals("source", fork.boundarySettings.name)
            val target = assertNotNull(repository.storageOrNull(fork.rootAgentId))
            assertEquals(packedAt, target.latestIndex())
            assertTrue(target.getCommitExact(old).isEmpty())
            assertEquals(checkpoint, target.getCommitExact(packedAt, AgentCommitType.IndexTypes).single().commit)
            assertEquals(
                listOf(StableContinuationInvalid("fork")),
                target.getCommitsIn(0..packedAt, AgentCommitType.ContinuationTypes).map { it.commit },
            )
            assertEquals(emptyList(), target.getUnstableAtOrNull(packedAt))
            assertEquals(AgentState.Compacted, target.projectState())

            assertEquals(packedAt + 1, target.append(userMessage("fork reply")))
            assertEquals(AgentState.UserMessage, target.projectState())
            val targetFrontier = target.currentMainTrackFrontier()
            target.revertTo(targetFrontier.revertClock, targetFrontier.turnClock, packedAt)
            assertEquals(AgentState.Compacted, target.projectState())
            val rewound = target.currentMainTrackFrontier()
            target.revertTo(rewound.revertClock, rewound.turnClock, packedAt - 1)
            assertEquals(0, target.latestIndex())
            assertEquals(AgentState.Empty, target.projectState())
            assertEquals(sourceHead, source.currentHead())
            assertTrue(source.getCommitExact(old).isNotEmpty())
            assertEquals(continuation, source.getCommitAtOrBefore(packedAt, AgentCommitType.ContinuationTypes)?.commit)
            assertEquals(listOf(wait), source.getUnstableAtOrNull(packedAt))
        }

        test("catalog samples the shared lease rather than queued work or runtime creation") {
            val store = InMemorySessionStore()
            val dependencies = testKodexAgentDependencies()
            val repository = InMemoryKodexSessionRepository(dependencies, store)
            val peer = InMemoryKodexSessionRepository(dependencies, store)
            val id = repository.createInitialized(fixtureSettings("root"))
            val idle = repository.getEntry(id)
            assertFalse(idle.running)
            repository.newRuntime(id)
            val control = TurnControl.Resume("queued")
            assertEquals(ControlAdmission.Accepted, repository.enqueue(id, control))
            assertFalse(repository.listEntries().single().running)
            assertEquals(listOf(control), repository.turnStore.listControlsWithVersion(id).commands)

            idle.archive()
            val remoteLease = TurnLeaseId("remote-lease")
            peer.turnStore.startTurn(id, remoteLease)
            try {
                assertTrue(repository.listEntries(includeArchived = false).isEmpty())
                val running = repository.listEntries(includeArchived = true).single()
                assertTrue(running.lifecycle.isArchived)
                assertTrue(running.running)
                assertTrue(repository.getEntry(id).running)
                assertFalse(idle.lifecycle.isArchived)
                assertFalse(idle.running)
                assertFailsWith<TurnAlreadyActiveException> { repository.drainControls(id) }
                assertFailsWith<AgentForkRejected.Running> { repository.createAgentFork(id, untilExclusive = null) }
                assertEquals(listOf(id), repository.listEntries().map { it.rootAgentId })
                assertEquals(remoteLease, assertIs<TurnState.Active>(repository.turnStore.getTurnState(id)).leaseId)
                assertEquals(listOf(control), repository.turnStore.listControlsWithVersion(id).commands)

                peer.turnStore.releaseAndWake(id, remoteLease)
                assertFalse(repository.getEntry(id).running)
                assertTrue(running.running)
                assertTrue(running.lifecycle.isArchived)
            } finally {
                if ((peer.turnStore.getTurnState(id) as? TurnState.Active)?.leaseId == remoteLease) {
                    peer.turnStore.releaseAndWake(id, remoteLease)
                }
            }
        }

        test("creates an uninitialized root timeline") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val settings = fixtureSettings("root")
            val id = repository.create(settings.cwd, settings.runner.providerConfig)
            val storage = assertNotNull(repository.storageOrNull(id))

            assertEquals(id, storage.agentId)
            assertEquals(-1, storage.latestIndex())
            assertNull(repository.getEntry(id).name)
            assertFailsWith<AgentForkRejected.Uninitialized> { repository.createAgentFork(id, untilExclusive = null) }
            storage.initialize(settings)
            assertEquals(0, storage.latestIndex())
            assertEquals(0L, assertNotNull(storage.getLlmRequestMetaAtOrNull(0)).totalTokens)
        }

        test("creates monotonically numbered roots and returns immutable catalog snapshots") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val first = repository.createInitialized(fixtureSettings("First"))
            val second = repository.createInitialized(fixtureSettings("Named"))
            val before = repository.getEntry(first)
            val firstLastActivityAt = Instant.parse("2026-07-31T10:00:00Z")
            val secondLastActivityAt = Instant.parse("2026-07-31T10:05:00Z")
            for ((id, timestamp) in listOf(first to firstLastActivityAt, second to secondLastActivityAt)) {
                val storage = assertNotNull(repository.storageOrNull(id))
                val frontier = storage.currentMainTrackFrontier()
                val settings = storage.getSettingsAt(0)
                storage.commitIfAt(
                    frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                    listOf(settings.copy(name = if (id == first) "Renamed" else settings.name)), timestamp,
                )
            }

            assertEquals(AgentId(0), first)
            assertEquals(AgentId(1), second)
            assertEquals("First", before.name)
            assertEquals(before.createdAt, before.lastActivityAt)
            assertEquals(
                listOf(Triple(first, "Renamed", firstLastActivityAt), Triple(second, "Named", secondLastActivityAt)),
                repository.listEntries().map { Triple(it.rootAgentId, it.name, it.lastActivityAt) },
            )
        }

        test("archives and unarchives roots idempotently without changing the inventory") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val archived = repository.createInitialized(fixtureSettings("archived"))
            val active = repository.createInitialized(fixtureSettings("active"))
            val entry = repository.getEntry(archived)

            entry.archive()
            entry.archive()

            assertEquals(listOf(active), repository.listEntries(includeArchived = false).map { it.rootAgentId })
            val all = repository.listEntries(includeArchived = true)
            assertEquals(listOf(archived, active), all.map { it.rootAgentId })
            assertEquals(listOf("archived", "active"), all.map { it.name })
            assertEquals(listOf(true, false), all.map { it.lifecycle.isArchived })

            entry.unarchive()
            entry.unarchive()

            assertEquals(listOf(archived, active), repository.listEntries(includeArchived = false).map { it.rootAgentId })
            assertTrue(all.first().lifecycle.isArchived)
        }

        test("archived roots remain readable, forkable, and deletable without reusing IDs") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val source = repository.createInitialized(fixtureSettings("source"))
            repository.getEntry(source).archive()

            val storage = assertNotNull(repository.getAgentStorage(source))
            assertEquals("source", storage.getSettingsAt(0).name)
            val fork = assertNotNull(repository.createAgentFork(source, untilExclusive = null)).rootAgentId
            assertEquals(AgentId(1), fork)
            assertFalse(repository.getEntry(fork).lifecycle.isArchived)

            repository.delete(source)
            assertNull(repository.getAgentRecord(source))
            assertNull(repository.getAgentStorage(source))
            assertFailsWith<IllegalStateException> { storage.latestIndex() }
            assertNull(repository.createAgentFork(source, untilExclusive = null))
            val created = repository.createInitialized()
            assertEquals(AgentId(2), created)
            assertFalse(repository.getEntry(created).lifecycle.isArchived)
            assertEquals(listOf(fork, created), repository.listEntries().map { it.rootAgentId })
        }

        test("fork preserves delayed switch input and readback until an independent compaction") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val settings = fixtureSettings("switch")
            val sourceId = repository.createInitialized(settings)
            val source = assertNotNull(repository.storageOrNull(sourceId))
            val original = userMessage("original task")
            val first = source.append(original)
            val switched = source.append(settings, StableSwitchHandoff(SwitchMode.Replay, 2))
            val cutoff = HistoryPosition(switched, 1)
            val input = userMessage("new input")
            source.append(input)
            val summary = StableSummaryCompaction("old task", handoff = SwitchBoundary(cutoff))
            val compacted = source.append(summary, settings, StableSwitchHandoff(SwitchMode.Compact, 1, through = cutoff))
            val read = StableSummaryCompaction("read history", handoff = SwitchBoundary(cutoff, readHistory = true))
            val recovered = source.append(read, settings, StableSwitchHandoff(SwitchMode.ReadHistory, 0, through = cutoff))
            val independent = source.append(StableSummaryCompaction("later independent window"))

            suspend fun forkAt(index: Int) = assertNotNull(
                repository.storageOrNull(assertNotNull(repository.createAgentFork(sourceId, index + 1)).rootAgentId),
            )
            assertEquals(listOf(summary, input), forkAt(compacted).activeMessageWindowAt(compacted))
            val target = forkAt(recovered)
            assertEquals(original, target.getCommitExact(first).single().commit)
            val instruction = target.historyReadInstruction(cutoff, target.currentHead().revertClock)
            assertEquals(listOf(read.copy(summary = instruction), input), target.activeMessageWindowAt(recovered))
            assertTrue(forkAt(independent).getCommitExact(first).isEmpty())
        }

        test("fork copies only the bounded source history, not its descendants") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val sourceId = repository.createInitialized(fixtureSettings("Source"))
            val source = assertNotNull(repository.storageOrNull(sourceId))
            val copied = userMessage("copied")
            val included = source.append(copied)
            val child = repository.spawnSubagent(sourceId, fixtureSettings("child"), userMessage())
            val anchor = source.latestIndex()
            source.append(userMessage("excluded"))

            val targetId = assertNotNull(repository.createAgentFork(sourceId, anchor + 1)).rootAgentId
            val target = assertNotNull(repository.storageOrNull(targetId))
            assertEquals(anchor, target.latestIndex())
            assertEquals(listOf(included), target.getCommitsIn(0..anchor, AgentCommitType.IndexTypes).map { it.index })
            assertEquals(copied, target.getCommitAtOrBefore(anchor, AgentCommitType.IndexTypes)?.commit)
            assertTrue(assertNotNull(repository.readAgentNeighborhood(targetId)).children.isEmpty())
            assertEquals(listOf(child), assertNotNull(repository.readAgentNeighborhood(sourceId)).children.map { it.identity })
            assertEquals(listOf(sourceId, targetId), repository.listEntries().map { it.rootAgentId })
            target.append(target.getSettingsAt(anchor).copy(name = "[fork] Source"))
            assertEquals("[fork] Source", repository.getEntry(targetId).name)
            assertEquals("Source", repository.getEntry(sourceId).name)
        }

        test("spawn and completion persist their history and wakeup obligations without running") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val root = repository.createInitialized(fixtureSettings("root"))
            val parentStorage = assertNotNull(repository.getAgentStorage(root))
            val message = userMessage("child task")
            val child = repository.spawnSubagent(root, fixtureSettings("worker"), message)
            val childStorage = assertNotNull(repository.getAgentStorage(child.agentId))
            assertEquals(AgentId(1), child.agentId)
            assertEquals(root, child.parentAgentId)
            assertEquals(root, child.rootAgentId)
            assertFalse(child.completed)
            assertEquals("worker", childStorage.getSettingsAt(0).name)
            assertEquals(0, childStorage.latestIndex())
            assertEquals(
                StableSubagentCreatedEvent(child.agentId, "worker"),
                parentStorage.getCommitAtOrBefore(parentStorage.latestIndex(), setOf(AgentCommitType.EventSubagentCreated))?.commit,
            )
            val initial = assertIs<TurnControl.Steer>(
                repository.turnStore.listControlsWithVersion(child.agentId).commands.single(),
            )
            assertEquals(listOf(message), initial.events)
            assertEquals(childStorage.currentHead().revertClock, initial.targetEpoch)
            assertTrue(repository.turnStore.listControlsWithVersion(root).commands.isEmpty())
            assertEquals(TurnState.NotActive, repository.turnStore.getTurnState(child.agentId))

            val completed = repository.completeAgent(child.agentId)
            assertEquals(child, completed.copy(completionStatus = null))
            assertTrue(completed.completed)
            assertEquals(completed, repository.getAgentRecord(child.agentId))
            assertEquals(completed, repository.completeAgent(child.agentId))
            val notice = assertIs<TurnControl.Steer>(repository.turnStore.listControlsWithVersion(root).commands.single())
            assertEquals(
                listOf(StableSubagentCompletedEvent(child.agentId, completionEventId = "agent:${child.agentId.value}:completed:0")),
                notice.events,
            )
            assertEquals(parentStorage.currentHead().revertClock, notice.targetEpoch)
            assertEquals(TurnState.NotActive, repository.turnStore.getTurnState(root))
            assertEquals(ControlAdmission.Accepted,
                repository.enqueue(child.agentId, TurnControl.ClearPending("completed", notice.targetEpoch)))
            assertEquals(child.agentId, repository.newRuntime(child.agentId).agentId)
            assertTrue(repository.reopenChildIfCompleted(child.agentId))
            assertFalse(repository.reopenChildIfCompleted(child.agentId))
            assertTrue(repository.markChildCompleted(child.agentId).transitioned)
            assertEquals(2, repository.turnStore.listControlsWithVersion(root).commands.map { it.commandId }.distinct().size)
            assertFalse(repository.getEntry(root).lifecycle.isArchived)
            assertFailsWith<IllegalArgumentException> { repository.completeAgent(root) }
            assertFailsWith<IllegalArgumentException> { repository.reopenAgent(root) }
            assertEquals(SessionLifecycle.Active, repository.getEntry(root).lifecycle)
            assertNull(repository.getAgentRecord(root)?.completionStatus)
        }

        test("deletion rejects leased descendants, then removes the family and cancels its timeouts") {
            val deleted = mutableListOf<Set<AgentId>>()
            val store = InMemorySessionStore()
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(), store, onDelete = { deleted += it })
            val root = repository.createInitialized()
            val child = repository.spawnSubagent(root, fixtureSettings("child"), userMessage()).agentId
            val rootStorage = assertNotNull(repository.storageOrNull(root))
            val childStorage = assertNotNull(repository.storageOrNull(child))
            childStorage.append(UnstableSnapshot(listOf(PendingAwait(
                callId = "child-call",
                arguments = AwaitEventArguments("Wait for input", 60),
                timeoutAt = Clock.System.now() + 60.seconds,
            ))))
            val timeout = store.agents.getValue(child).timeouts.values.single()
            val lease = TurnLeaseId("child-lease")
            repository.turnStore.startTurn(child, lease)
            try {
                assertFailsWith<RunningSubagentsPreventDeletion> { repository.delete(root) }
                assertEquals(root, repository.getAgentRecord(child)?.rootAgentId)
                assertTrue(timeout.isActive)
                assertTrue(deleted.isEmpty())
            } finally {
                repository.turnStore.releaseAndWake(child, lease)
            }

            repository.delete(root)
            assertTrue(repository.listEntries().isEmpty())
            assertNull(repository.getAgentRecord(child))
            assertNull(repository.storageOrNull(child))
            assertFailsWith<IllegalStateException> { rootStorage.latestIndex() }
            assertFailsWith<IllegalStateException> { childStorage.latestIndex() }
            assertTrue(timeout.isCancelled)
            assertEquals(listOf(setOf(root, child)), deleted)
            assertEquals(AgentId(2), repository.createInitialized())
        }

        test("child completion leaves delayed timeout active and pending AskUsers open") {
            val store = InMemorySessionStore()
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(), store)
            val root = repository.createInitialized()
            val child = repository.spawnSubagent(root, fixtureSettings("child"), userMessage()).agentId
            val storage = assertNotNull(repository.storageOrNull(child))
            val ask = storage.createAskUser(RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Ask", "Proceed?"))))
            storage.append(UnstableSnapshot(listOf(PendingAwait(
                callId = "parked-child",
                arguments = AwaitEventArguments("Wait for input", 60),
                timeoutAt = Clock.System.now() + 60.seconds,
            ))))
            val timeouts = store.agents.getValue(child).timeouts
            val timeout = timeouts.values.single()
            assertTrue(timeout.isActive)

            val result = repository.markChildCompleted(child)
            assertTrue(result.transitioned)
            assertTrue(timeout.isActive)
            val storedAsk = storage.getAskUsersAt(Int.MAX_VALUE).single()
            assertEquals(ask.askId, storedAsk.askId)
            assertTrue(storedAsk.isPending)
            assertNull(storedAsk.cancelled)
            assertFalse(repository.markChildCompleted(child).transitioned)
        }

        test("draining a wakeup retains neither an execution owner nor a lease") {
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            val id = repository.createInitialized(fixtureSettings("root"))
            val storage = assertNotNull(repository.storageOrNull(id))
            val head = storage.currentHead()
            val jobs = repository.coroutineContext.job.children.toSet()
            val first = repository.newRuntime(id)
            assertEquals(id, first.agentId)
            assertEquals(id, first.storage.agentId)
            assertTrue(first.spawnTerminalClient.activeSessions.value.isEmpty())
            first.drainControls()

            val next = repository.newRuntime(id)
            assertNotSame(first, next)
            assertNotEquals(first.invocationId, next.invocationId)
            assertEquals(head, next.storage.currentHead())
            assertEquals(jobs, repository.coroutineContext.job.children.toSet())
            assertEquals(TurnState.NotActive, repository.turnStore.getTurnState(id))
            assertFalse(repository.getEntry(id).running)
            assertEquals("root", storage.getSettingsAt(0).name)
        }

        test("stop discards an incomplete provider call and preserves unclaimed controls") {
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val client = mockOpenAiClient {
                    createResponse { _ ->
                        flow {
                            emit(ResponsesStreamEvent.OutputItemDone(
                                outputIndex = 0,
                                item = ResponseItem.FunctionCall(name = "unfinished", arguments = "{}", callId = "call_1"),
                            ))
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
                testKodexAgentDependencies(client).use { dependencies ->
                    val repository = InMemoryKodexSessionRepository(dependencies)
                    val id = repository.createInitialized()
                    val message = userMessage("Start a turn.")
                    repository.enqueue(id, TurnControl.Steer("start", events = listOf(message)))
                    val turn = async { repository.drainControls(id) }
                    try {
                        withTimeout(5.seconds) { entered.await() }
                        val live = assertIs<TurnState.Active>(repository.turnStore.getTurnState(id))
                        val untouched = TurnControl.Steer("later", events = listOf(userMessage("Later.")))
                        repository.enqueue(id, untouched)
                        assertEquals(StopResult.Requested, repository.stop(id, live.leaseId))
                        withTimeout(5.seconds) { assertFailsWith<CancellationException> { turn.await() } }

                        val storage = assertNotNull(repository.getAgentStorage(id))
                        assertEquals(message, storage.getCommitAtOrBefore(storage.latestIndex(), setOf(AgentCommitType.UserMessage))?.commit)
                        assertNull(storage.getUnstableAtOrNull(storage.latestIndex()))
                        assertNull(storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.WorkTypes))
                        assertEquals(listOf(untouched), repository.turnStore.listControlsWithVersion(id).commands)
                        assertEquals(TurnState.NotActive, repository.turnStore.getTurnState(id))
                    } finally {
                        turn.cancelJobAndJoin()
                    }
                }
            }
        }

        test("clear pending settles an already persisted call without sampling the provider") {
            val client = mockOpenAiClient { createResponse { _ -> error("ClearPending must not sample") } }
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(client))
            val id = repository.createInitialized()
            val storage = assertNotNull(repository.storageOrNull(id))
            val pending = PendingInvalidToolCall(
                callId = "persisted",
                invocation = PendingInvalidToolInvocation.Function(name = "unhandled", arguments = "{}"),
                message = "unsupported tool call",
            )
            storage.append(UnstableSnapshot(listOf(pending)))
            repository.enqueue(id, TurnControl.ClearPending("clear", storage.currentHead().revertClock))

            repository.drainControls(id)

            val failure = assertIs<StableInvalidToolCall>(
                storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.WorkTypes)?.commit,
            )
            assertEquals(pending.callId, failure.callId)
            assertEquals("tool execution interrupted before completion", failure.message)
            assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
            assertEquals(AgentState.ToolCompleted, storage.projectState())
            assertEquals(TurnState.NotActive, repository.turnStore.getTurnState(id))
        }

        test("unified catalog and managed schedules project live leases, asks, awaits, error, and online status") {
            coroutineScope {
                val groupsNonce = MutableStateFlow(0L)
                val store = InMemorySessionStore()
                val schedules = InMemoryScheduleRepository(store = store)
                val envDescriptor = EnvironmentDescriptor(
                    environmentId = EnvironmentId(TestDaemonId),
                    displayName = "Test Daemon",
                    osPlatform = OsPlatform.Macos,
                    hostname = "localhost",
                    status = EnvironmentStatus.Online,
                )
                val environments = MutableStateFlow(listOf(envDescriptor))
                val repository = InMemoryKodexSessionRepository(
                    testKodexAgentDependencies(),
                    store = store,
                    onSessionGroupsChanged = { groupsNonce.value++ },
                )
                val catalog = InMemoryUnifiedSessionCatalog(repository, schedules) { environments.value }
                val askingId = repository.createInitialized(fixtureSettings("asking"))
                val runningId = repository.createInitialized(fixtureSettings("running"))
                val waitingId = repository.createInitialized(fixtureSettings("waiting"))
                val errorId = repository.createInitialized(fixtureSettings("errored"))

                repository.create(
                    askingId,
                    RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "H", question = "Q?"))),
                    AskUserDeliveryMode.SteerTurn,
                )
                assertNotNull(repository.storageOrNull(waitingId)).append(
                    UnstableSnapshot(listOf(
                        PendingAwait(
                            callId = "wait-1",
                            arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(5_000)), "Wait"),
                            timeoutAt = Instant.parse("2030-01-01T00:00:00Z"),
                            armedForAgentId = waitingId,
                        ),
                    )),
                )
                assertNotNull(repository.storageOrNull(errorId)).append(StableError("root failed"))
                assertNull(repository.getAgentRecord(errorId)?.completionStatus)
                val now = Instant.parse("2026-12-11T00:00:00Z")
                val schedule = schedules.create(askingId, ScheduleTriggerSpec.At(now + 60.seconds), "Check reply")

                val initialSeen = CompletableDeferred<Long>()
                val afterLeaseSeen = CompletableDeferred<Long>()
                val collector = async {
                    catalog.changes(groupsNonce, environments).collect { nonce ->
                        if (!initialSeen.isCompleted) initialSeen.complete(nonce)
                        else if (!afterLeaseSeen.isCompleted) afterLeaseSeen.complete(nonce)
                    }
                }
                val lease = TurnLeaseId("catalog-lease")
                try {
                    val initialNonce = withTimeout(5.seconds) { initialSeen.await() }
                    assertEquals(1L, initialNonce)
                    repository.turnStore.startTurn(runningId, lease)
                    assertTrue(withTimeout(5.seconds) { afterLeaseSeen.await() } > initialNonce)
                    val head = catalog.heads().single()
                    assertEquals(TestDaemonId, head.environmentId)
                    assertEquals(setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Scheduled), head.partitions.keys)
                    assertTrue(head.partitions.getValue(SessionLifecycleKind.Active).hasRunning)
                    assertTrue(head.partitions.getValue(SessionLifecycleKind.Active).hasError)
                    assertFalse(head.partitions.getValue(SessionLifecycleKind.Scheduled).hasError)

                    val page = catalog.page(UnifiedSessionGroupQuery(TestDaemonId, ".", includeArchived = false, includeScheduled = false, limit = 1))
                    assertEquals(1, page.entries.size)
                    assertEquals(2, page.hiddenCount)

                    val tasks = catalog.tasks(UnifiedTasksQuery(includeArchived = false, includeScheduled = true)).entries
                    assertEquals(
                        listOf(
                            askingId to TaskSessionStatus.AwaitingReply,
                            runningId to TaskSessionStatus.Running,
                            waitingId to TaskSessionStatus.AwaitingEvent,
                            errorId to TaskSessionStatus.Error,
                        ),
                        tasks.map { it.rootAgentId to it.taskStatus },
                    )
                    assertTrue(tasks.all { it.environmentOnline })

                    val managed = repository.listManagedSchedules(schedules, setOf(TestDaemonId)).single()
                    assertEquals(schedule.scheduleId, managed.record.scheduleId)
                    assertEquals("asking", managed.sessionName)
                    assertTrue(managed.sessionHasPendingAsk)
                    assertFalse(managed.sessionAwaitingEvent)
                    assertFalse(managed.sessionHasError)
                    assertTrue(managed.environmentOnline)
                    assertEquals(SessionLifecycle.Scheduled, assertNotNull(repository.readAgentNeighborhood(askingId)).selectedSessionLifecycle)
                } finally {
                    collector.cancelJobAndJoin()
                    if ((repository.turnStore.getTurnState(runningId) as? TurnState.Active)?.leaseId == lease) {
                        repository.turnStore.releaseAndWake(runningId, lease)
                    }
                }
            }
        }

        test("three-state lifecycle enforces Scheduled != Archived, interactive admission, AskUser unarchive, and role-scoped StableError") {
            val store = InMemorySessionStore()
            val schedules = InMemoryScheduleRepository(store = store)
            val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(), store = store)
            val root = repository.createInitialized(fixtureSettings("root"))
            val child = repository.spawnSubagent(root, fixtureSettings("child"), userMessage()).agentId

            // Archiving a scheduled session is rejected; creating a schedule unarchives an archived session.
            val now = Clock.System.now()
            val firstSchedule = schedules.create(root, ScheduleTriggerSpec.At(now + 60.seconds), "check")
            assertEquals(SessionLifecycle.Scheduled, repository.getEntry(root).lifecycle)
            assertFailsWith<SchedulesPreventArchiving> { repository.archiveSession(root) }
            assertTrue(schedules.delete(firstSchedule.scheduleId))
            assertEquals(SessionLifecycle.Active, repository.getEntry(root).lifecycle)

            val archived = assertNotNull(repository.archiveSession(root))
            assertTrue(archived.changed)
            assertIs<SessionLifecycle.Archived>(archived.lifecycle)
            assertFalse(assertNotNull(repository.archiveSession(root)).changed)

            val secondSchedule = schedules.create(root, ScheduleTriggerSpec.At(now + 120.seconds), "revive")
            assertEquals(SessionLifecycle.Scheduled, repository.getEntry(root).lifecycle)
            assertTrue(schedules.delete(secondSchedule.scheduleId))
            assertNotNull(repository.archiveSession(root))

            // Interactive admission reverses only the target's own domain on Accepted (not AlreadyAccepted or PayloadConflict),
            // and child interactive admission never unarchives root.
            assertFailsWith<IllegalArgumentException> { repository.completeAgent(root, AgentCompletionOutcome.Success, null) }
            assertFailsWith<IllegalArgumentException> { repository.reopenAgent(root) }
            assertNull(assertNotNull(repository.readAgentNeighborhood(child)).selectedSessionLifecycle)
            repository.completeAgent(child, AgentCompletionOutcome.Success, null)
            val duplicate = assertNotNull(repository.admitInteractiveControl(root) { ControlAdmission.AlreadyAccepted })
            assertFalse(duplicate.reopenedAgent || duplicate.unarchivedSession)
            assertTrue(repository.getEntry(root).lifecycle.isArchived)

            val childDuplicate = assertNotNull(repository.admitInteractiveControl(child) { ControlAdmission.AlreadyAccepted })
            assertFalse(childDuplicate.reopenedAgent || childDuplicate.unarchivedSession)
            assertEquals(AgentCompletionOutcome.Success, repository.getAgentRecord(child)?.completionStatus)

            val childAdmitted = assertNotNull(repository.admitInteractiveControl(child) { ControlAdmission.Accepted })
            assertTrue(childAdmitted.reopenedAgent)
            assertFalse(childAdmitted.unarchivedSession)
            assertTrue(repository.getEntry(root).lifecycle.isArchived)
            assertNull(repository.getAgentRecord(child)?.completionStatus)

            val rootAdmitted = assertNotNull(repository.admitInteractiveControl(root) { ControlAdmission.Accepted })
            assertFalse(rootAdmitted.reopenedAgent)
            assertTrue(rootAdmitted.unarchivedSession)
            assertEquals(SessionLifecycle.Active, repository.getEntry(root).lifecycle)
            assertNull(repository.getAgentRecord(root)?.completionStatus)

            // AskUser creation succeeds on completed subagents; answering soft-reopens subagents or unarchives roots.
            repository.completeAgent(child, AgentCompletionOutcome.Success, null)
            val childAsk = repository.create(
                child,
                RequestUserInputArgs(listOf(RequestUserInputQuestion("cq", "H", "Q?"))),
                AskUserDeliveryMode.SynchronousCli,
            )
            assertNotNull(repository.archiveSession(root))
            repository.answer(child, childAsk.askId, RequestUserInputResponse(mapOf("cq" to RequestUserInputAnswer(listOf("ok")))))
            assertNull(repository.getAgentRecord(child)?.completionStatus)
            assertTrue(repository.getEntry(root).lifecycle.isArchived)

            val rootAsk = repository.create(
                root,
                RequestUserInputArgs(listOf(RequestUserInputQuestion("q3", "H", "Q3?"))),
                AskUserDeliveryMode.SynchronousCli,
            )
            repository.answer(root, rootAsk.askId, RequestUserInputResponse(mapOf("q3" to RequestUserInputAnswer(listOf("yes")))))
            assertEquals(SessionLifecycle.Active, repository.getEntry(root).lifecycle)

            // StableError terminates only Open children (never root, and never overwrites a completed child's outcome).
            assertNotNull(repository.storageOrNull(root)).append(StableError("root error"))
            assertNull(repository.getAgentRecord(root)?.completionStatus)
            assertTrue(repository.getEntry(root).hasError)
            assertNotNull(repository.storageOrNull(child)).append(StableError("child error"))
            assertEquals(AgentCompletionOutcome.Failure, repository.getAgentRecord(child)?.completionStatus)

            // Monotonic terminal state: an already-Success child stays Success on StableError without re-notifying parent.
            assertTrue(repository.reopenAgent(child))
            assertTrue(repository.completeAgent(child, AgentCompletionOutcome.Success, null).transitioned)
            val noticesBefore = repository.turnStore.listControlsWithVersion(root).commands.size
            assertNotNull(repository.storageOrNull(child)).append(StableError("late child error"))
            assertEquals(AgentCompletionOutcome.Success, repository.getAgentRecord(child)?.completionStatus)
            assertEquals(noticesBefore, repository.turnStore.listControlsWithVersion(root).commands.size)
        }
    }
}
