package io.github.stream29.kodex.agentstorage.contract

import de.infix.testBalloon.framework.core.TestFixture
import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

internal interface StorageContractFixture {
    val primary: MutableObservableKodexAgentStorage
    suspend fun openHandle(): MutableObservableKodexAgentStorage
    suspend fun close() {}
}

private fun contractSettings(): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("initial-model"))),
    )
private fun contractPending(callId: String): PendingReadMedia =
    PendingReadMedia(callId = callId, arguments = ReadMediaToolArguments(path = "/work/$callId.png"))
private fun contractAnswer(text: String): RequestUserInputResponse =
    RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf(text))))

internal fun TestSuiteScope.registerAgentStorageContract(
    fixtureFactory: TestFixture<suspend () -> StorageContractFixture>,
    seedOverride: Long? = null,
) {
    test("empty head, main-track CAS and source identity") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            val other = fixture.openHandle()
            assertEquals(TimelineHead(RevertClock(0), 0L), db.currentHead())
            val (_, f) = db.beginTurn()
            assertEquals(0L, f.mainTrackIndex)
            val noteIdx = other.appendProgressNoteIfAt(f.revertClock, f.turnClock, "concurrent", "control:concurrent")
            assertEquals(1L, noteIdx)
            assertEquals(1L, other.appendProgressNoteIfAt(f.revertClock, f.turnClock, "concurrent", "control:concurrent"))
            assertEquals(f, db.currentMainTrackFrontier())
            val index = db.commitIfAt(f.revertClock, f.turnClock, 0, listOf(Resume()), sourceEventIds = mapOf(0 to "resume"))
            assertEquals(2L, index)
            assertEquals(setOf("resume"), other.findCommittedSourceEventIds(setOf("resume", "unknown")))
            assertFailsWith<MainTrackFrontierMismatchException> {
                other.commitIfAt(f.revertClock, f.turnClock, 0, listOf(Completed.Success))
            }
            assertTrue(db.stopTurn(f.turnClock))
            assertFalse(other.stopTurn(f.turnClock))
        } finally { fixture.close() }
    }

    test("completion clears pending in the same group and wins over later state parts") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            for (result in listOf(Completed.Success, Completed.Failure("error"))) {
                val (_, f) = db.beginTurn()
                val pending = contractPending("read")
                val before = db.addPendingIfAt(f.revertClock, f.turnClock, pending, Clock.System.now())
                assertEquals(listOf(pending), db.getPendingToolsAtOrNull(before))
                val final = AssistantMessage.Final(listOf(ContentItem.OutputText("done")))
                val index = db.commitIfAt(f.revertClock, f.turnClock, before, listOf(result, final))
                val rows = db.getCommitExact(index)
                assertEquals(listOf(0, 1, 2), rows.map { it.partIndex })
                assertEquals(Snapshot.PendingTools(emptyList()), rows.last().commit)
                assertEquals(result, rows.executionPositionInGroup { it.commit.commitType }?.commit)
                assertTrue(db.getPendingToolsAtOrNull(index)?.isEmpty() == true)
                assertFailsWith<IllegalArgumentException> {
                    db.commitIfAt(f.revertClock, f.turnClock, index, listOf(result, Resume()))
                }
                assertEquals(index, db.latestIndex())
            }
        } finally { fixture.close() }
    }

    test("two-state asks, single withdrawal and rewind preserve independent questions") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            db.commitInitial(RevertClock(0), listOf(contractSettings()), Clock.System.now())
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Ship?")))
            val (_, f) = db.beginTurn()
            val a = db.createAskUser(questions)
            val b = db.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            val cut = db.latestIndex()
            assertTrue(db.removePendingAskUser(b.askId, f.revertClock))
            assertFalse(db.removePendingAskUser(b.askId, f.revertClock))
            assertFailsWith<AskUserUnavailable> { db.answerAskUser(b.askId, contractAnswer("no")) }
            val answered = db.answerAskUser(a.askId, contractAnswer("yes"))
            assertNotNull(answered.answer)
            assertFalse(db.removePendingAskUser(a.askId, f.revertClock))
            assertFailsWith<AskUserAlreadyAnswered> { db.answerAskUser(a.askId, contractAnswer("no")) }
            assertEquals(f, db.currentMainTrackFrontier())
            val head = db.revertTo(f.revertClock, f.turnClock, cut, resume = false)
            assertEquals(listOf(a), db.getAskUsersAt(head.headIndex))
            assertTrue(db.createAskUser(questions).askId > b.askId)
            assertFailsWith<RevertClockMismatchException> {
                db.appendProgressNoteIfAt(f.revertClock, f.turnClock, "late", "control:late")
            }
        } finally { fixture.close() }
    }

    test("concurrent handles serialize writers without losing pending records") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            val handles = listOf(db, fixture.openHandle())
            val (_, f) = db.beginTurn()
            val winners = coroutineScope {
                handles.map { handle -> async {
                    try {
                        handle.commitIfAt(f.revertClock, f.turnClock, f.mainTrackIndex, listOf(Resume()))
                        true
                    } catch (_: MainTrackFrontierMismatchException) { false }
                } }.map { it.await() }
            }
            assertEquals(1, winners.count { it })
            val pending = handles.indices.map { contractPending("${seedOverride ?: 0L}-$it") }
            coroutineScope {
                handles.mapIndexed { i, handle -> async {
                    handle.addPendingIfAt(f.revertClock, f.turnClock, pending[i], Clock.System.now())
                } }.forEach { it.await() }
            }
            assertEquals(pending.toSet(), db.getPendingToolsAtOrNull(db.latestIndex())?.toSet())
            for (record in pending) db.settlePendingIfAt(f.revertClock, f.turnClock, record, null)
            assertTrue(db.getPendingToolsAtOrNull(db.latestIndex())?.isEmpty() == true)
        } finally { fixture.close() }
    }
}
