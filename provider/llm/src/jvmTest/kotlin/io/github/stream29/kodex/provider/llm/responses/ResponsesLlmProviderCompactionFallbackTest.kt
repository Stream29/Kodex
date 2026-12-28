package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.provider.llm.*
import kotlinx.coroutines.CancellationException
import kotlin.test.*
import kotlin.time.Instant

val responsesLlmProviderCompactionFallbackTest by testSuite {
    test("delivery ends before the response group; each rejection removes cost without splitting protected work") {
        val settings = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(503))
        val history = testUserMessage("history".repeat(2000))
        val previous = testAssistantMessage("answer".repeat(1000))
        val user = testUserMessage("u".repeat(1200))
        val call = testFunctionCall("scan", "call-1")
        val image = "t".repeat(400)
        val tool = testCompletedTool(call, image)
        storage.appendTestCommits(history)
        storage.appendTestCommits(previous, StableResponsesObservation(TokenCountDiagnostics(
            responses = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList()),
        )))
        storage.appendTestCommits(user, tool)
        val frontier = storage.currentMainTrackFrontier()
        val epoch = frontier.revertClock
        val head = storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, "ordinary",
            "control:ordinary", Instant.parse("2026-12-20T01:00:00Z"))
        val through = HistoryPosition(head, Int.MAX_VALUE)
        val evidence = storage.responsesSlots(TimelineHead(epoch, head))
        val progress = IndexEvent.NoSteer.ProgressNote("ordinary")
        assertEquals(listOf(history, previous, user, tool, progress), evidence.work.map { it.item })
        assertEquals(listOf(true, false, false, false, false), evidence.work.map { it.delivered })
        assertEquals(listOf(true, false, true, false, false), evidence.work.map { it.inbound })
        assertTrue(evidence.work.all { it.origin != null })
        assertTrue(evidence.history.isEmpty())
        assertNull(evidence.artifact)
        assertFalse(evidence.ambiguous)
        var current = evidence
        val protocol = OpenAiResponsesProtocol.CodexApi
        val config = ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value
        val window = ResponsesWindow(settings, config, protocol, "", emptyList(), storage.agentId, epoch.value)
        val pointer = pureHandoffCheckpoint(through)
        val protected = listOf(
            ResponseItem.Message(role = MessageRole.User, content = user.content),
            call,
            ResponseItem.FunctionCallOutput(callId = call.callId, output = FunctionCallOutputPayload(
                body = FunctionCallOutputBody.ContentItems(listOf(
                    FunctionCallOutputContentItem.InputImage("data:image/png;base64,$image", ImageDetail.High),
                )),
                success = true,
            )),
        )
        fun projectedCost(): Long {
            val request = window.project(current)
            assertEquals(protected, request.input.takeLast(protected.size))
            return request.cost(protocol)
        }
        val cost = projectedCost()
        // Phase-1 gate: writeNewFormat=false must not drop active Inbound Pending group metadata.
        assertNull(window.select(current, pointer, null, HandoffCause.Rejected, null))

        // Phase-2 R6 invariants: each rejection strictly reduces cost while keeping active work and group metadata intact.
        val phase2Window = ResponsesWindow(
            settings, config, protocol, "", emptyList(), storage.agentId, epoch.value, writeNewFormat = true,
        )
        val firstPoint = assertIs<CompactionPoint.Pruned>(
            phase2Window.select(current, pointer, null, HandoffCause.Rejected, null),
        )
        assertEquals(listOf(pointer, previous, user, tool, progress), firstPoint.items)
        val firstGroup = CompactionGroup(1, 2, CompactionRole.Inbound, CompactionDelivery.Pending)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(firstGroup)), firstPoint.windowState)
        current = ModelWindow(IndexedAgentCommit(head + 1L, firstPoint), emptyList()).responsesSlots()
        assertEquals(listOf(previous, user, tool, progress), current.work.map { it.item })
        assertEquals(listOf(false, true, false, false), current.work.map { it.inbound })
        assertTrue(current.work.none { it.delivered })
        assertEquals(listOf(firstGroup), current.groups)
        assertNull(window.select(current, pointer, null, HandoffCause.Rejected, null))
        val firstCost = projectedCost()
        assertTrue(firstCost < cost)

        val secondPoint = assertIs<CompactionPoint.Pruned>(
            phase2Window.select(current, pointer, null, HandoffCause.Rejected, null),
        )
        assertEquals(listOf(pointer, user, tool, progress), secondPoint.items)
        val secondGroup = CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(secondGroup)), secondPoint.windowState)
        current = ModelWindow(IndexedAgentCommit(head + 2L, secondPoint), emptyList()).responsesSlots()
        assertEquals(listOf(user, tool, progress), current.work.map { it.item })
        assertEquals(listOf(true, false, false), current.work.map { it.inbound })
        assertTrue(current.work.none { it.delivered })
        assertEquals(listOf(secondGroup), current.groups)
        assertTrue(projectedCost() < firstCost)

        assertNull(phase2Window.select(current, pointer, null, HandoffCause.Rejected, null))
    }

    test("primary failure distinguishes unchanged frontier, lost receipt and control failures") {
        val storage = testStateStorage()
        val user = testUserMessage("input")
        storage.appendTestCommits(user)
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val host = owner.modelRequest()
        val rejected = IllegalStateException("rejected")
        val settings = testResponsesSettings()
        val point = CompactionPoint.Native(encryptedContent = "native")
        val head = storage.currentHead().headIndex
        suspend fun remote(
            purpose: RemoteCompactionPurpose,
            failure: Exception,
            allowCipherRecovery: Boolean = true,
            blocksCompaction: Boolean = false,
        ): Long? =
            host.commitRemoteResponsesWindow(frontier, settings, head, purpose, listOf(point, user), allowCipherRecovery,
                compact = { throw failure }, recoverCipher = { fail("unexpected cipher recovery") },
                blocksCompaction = blocksCompaction)
        assertSame(rejected, assertFails {
            remote(RemoteCompactionPurpose.Manual, rejected)
        })
        assertNull(remote(RemoteCompactionPurpose.AutoSoft, IllegalStateException("must not run"), blocksCompaction = true))
        val cipherRejected = ResponsesAttemptFailure(
            OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 400, errorCode = "invalid_encrypted_content"),
        )
        assertSame(cipherRejected, assertFails {
            remote(RemoteCompactionPurpose.Manual, cipherRejected, allowCipherRecovery = false)
        })
        assertTrue(storage.getCommitsIn(1L..storage.currentHead().headIndex).none { it.commit is CompactionPoint })
        suspend fun attempt(purpose: RemoteCompactionPurpose, failure: Exception): Boolean =
            LocalCompactionFallback().tryPreCompaction(host, frontier, {
                checkNotNull(remote(purpose, failure))
            }, {})
        assertFalse(attempt(RemoteCompactionPurpose.AutoSoft, rejected))
        assertEquals(frontier, storage.currentMainTrackFrontier())
        for (purpose in listOf(RemoteCompactionPurpose.AutoSoft, RemoteCompactionPurpose.AutoForced)) {
            for (failure in listOf(
                CancellationException("cancelled"), TurnInvalidException("evicted"), TurnCancellingException("cancelling"),
                MainTrackFrontierMismatchException(TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(2), 2L)),
                RevertClockMismatchException(RevertClock(0), RevertClock(1)),
            )) {
                assertSame(failure, assertFails { attempt(purpose, failure) })
            }
        }
        val fallback = LocalCompactionFallback()
        assertTrue(fallback.tryPreCompaction(host, frontier, {
            storage.appendTestCommits(point)
            error("lost acknowledgement")
        }, { throw it }))
        assertFalse(fallback.tryPreCompaction(host, frontier, { fail("duplicate write") }, { throw it }))
        assertEquals(listOf<AgentCommit>(point), storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex))
    }
}
