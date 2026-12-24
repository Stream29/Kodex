package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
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
        var slots = storage.responsesSlots(storage.modelWindowAt(head, epoch), epoch, through,
            emptyList(), deepSeek = false, selecting = true)
        assertEquals(listOf(history, previous, user, tool), slots.map { it.item })
        assertEquals(listOf(true, false, false, false), slots.map { it.delivered })
        val protocol = OpenAiResponsesProtocol.CodexApi
        val window = ResponsesWindow(settings, protocol, "", emptyList(), storage.agentId, epoch.value)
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
            val request = window.project(slots)
            assertEquals(protected, request.input.takeLast(protected.size))
            return request.cost(protocol)
        }
        var cost = projectedCost()
        for (suffix in listOf(listOf(previous, user, tool), listOf(user, tool))) {
            val point = assertIs<CompactionPoint.Pruned>(window.select(slots, pointer, null, HandoffCause.Rejected, null))
            assertEquals(listOf(pointer) + suffix, point.items)
            slots = slots.recoverSlots(point.items)
            val next = projectedCost()
            assertTrue(next < cost)
            cost = next
        }
        assertNull(window.select(slots, pointer, null, HandoffCause.Rejected, null))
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
        suspend fun remote(purpose: RemoteCompactionPurpose, failure: Exception): Long? =
            host.commitRemoteResponsesWindow(frontier, settings, head, purpose, listOf(point, user), true,
                compact = { throw failure }, recoverCipher = { fail("unexpected cipher recovery") })
        assertSame(rejected, assertFails {
            remote(RemoteCompactionPurpose.Manual, rejected)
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
