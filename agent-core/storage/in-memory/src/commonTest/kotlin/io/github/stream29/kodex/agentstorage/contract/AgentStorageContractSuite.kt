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
        runner = AgentRunnerSettings.fresh(LlmConfig.Acp(clientConfigId = "test-acp-client", overrides = emptyMap())),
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
        val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Ship?")))
        val invalidForm = RequestUserInputArgs(emptyList())
        val withInvalid = fixtureFactory().invoke()
        val withoutInvalid = fixtureFactory().invoke()
        val initialTimestamp = Clock.System.now()
        try {
            withInvalid.primary.commitInitial(RevertClock(0), listOf(contractSettings()), initialTimestamp)
            withoutInvalid.primary.commitInitial(RevertClock(0), listOf(contractSettings()), initialTimestamp)
            val beforeInvalid = withInvalid.primary.currentHead()
            assertFailsWith<InvalidAskUserException> { withInvalid.primary.createAskUser(invalidForm) }
            assertEquals(beforeInvalid, withInvalid.primary.currentHead())
            val firstAfterInvalid = withInvalid.primary.createAskUser(questions).askId
            val firstWithoutInvalid = withoutInvalid.primary.createAskUser(questions).askId
            assertEquals(firstWithoutInvalid, firstAfterInvalid)
        } finally {
            withInvalid.close()
            withoutInvalid.close()
        }

        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            val settings = contractSettings()
            db.commitInitial(RevertClock(0), listOf(settings), Clock.System.now())
            val (_, turnFrontier) = db.beginTurn()
            val sourceA = AskUserSource.AcpNative("contract-session", "ask-a")
            val cursorIndex = db.commitIfAt(
                turnFrontier.revertClock,
                turnFrontier.turnClock,
                turnFrontier.mainTrackIndex,
                listOf(
                    Continuation.Acp(
                        clientConfigId = "test-acp-client",
                        cwd = settings.cwd,
                        externalSessionId = sourceA.externalSessionId,
                        lastDispatchedCommitIndex = turnFrontier.mainTrackIndex,
                        waitingForAskIds = emptySet(),
                    ),
                ),
            )
            val f = turnFrontier.copy(mainTrackIndex = cursorIndex)
            val fenceA = AcpNativeAskDispatchFence(
                revertClock = f.revertClock,
                turnClock = f.turnClock,
                cursorCommitIndex = cursorIndex,
                cursorPartIndex = 0,
                externalSessionId = sourceA.externalSessionId,
                expectedLeaseId = null,
            )
            val createdA = db.createAskUser(
                questions,
                Clock.System.now(),
                AskUserDeliveryMode.SteerTurn,
                expectedRevertClock = null,
                source = sourceA,
                acpDispatchFence = fenceA,
            )
            assertTrue(createdA.created)
            assertEquals(f.revertClock, createdA.revertClock)
            val a = createdA.entry
            val replay = db.createAskUser(invalidForm, Clock.System.now(), AskUserDeliveryMode.SteerTurn, f.revertClock, sourceA, fenceA)
            assertFalse(replay.created)
            assertEquals(a, replay.entry)
            val b = db.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            val cut = db.latestIndex()
            assertTrue(db.removePendingAskUser(b.askId, f.revertClock))
            val afterWithdraw = db.latestIndex()
            assertFalse(db.removePendingAskUser(b.askId, f.revertClock))
            assertFalse(db.removePendingAskUser(a.askId, f.revertClock))
            assertEquals(afterWithdraw, db.latestIndex())
            assertFailsWith<AskUserUnavailable> { db.answerAskUser(b.askId, contractAnswer("no")) }
            val invalidAnswer = contractAnswer(" ")
            val beforeAnswer = db.currentHead()
            assertFailsWith<AskUserUnavailable> { db.answerAskUser(b.askId, invalidAnswer) }
            assertFailsWith<InvalidAskUserException> { db.answerAskUser(a.askId, invalidAnswer) }
            assertEquals(beforeAnswer, db.currentHead())
            assertEquals(listOf(a), db.getAskUsersAt(beforeAnswer.headIndex))
            val answered = db.answerAskUser(a.askId, contractAnswer("yes"))
            assertNotNull(answered.answer)
            assertFalse(db.removePendingAskUser(a.askId, f.revertClock))
            assertFailsWith<AskUserAlreadyAnswered> { db.answerAskUser(a.askId, contractAnswer("no")) }
            assertFailsWith<AskUserAlreadyAnswered> { db.answerAskUser(a.askId, invalidAnswer) }
            assertEquals(f, db.currentMainTrackFrontier())
            val head = db.revertTo(f.revertClock, f.turnClock, cut, resume = false)
            assertNotEquals(f.revertClock, head.revertClock)
            assertEquals(emptyList(), db.getAskUsersAt(head.headIndex))
            assertFailsWith<RevertClockMismatchException> {
                db.createAskUser(invalidForm, Clock.System.now(), AskUserDeliveryMode.SteerTurn, f.revertClock, sourceA, fenceA)
            }
            assertFailsWith<RevertClockMismatchException> {
                db.answerAskUser(b.askId, invalidAnswer, expectedRevertClock = f.revertClock)
            }
            assertFailsWith<RevertClockMismatchException> {
                db.createAskUser(
                    questions,
                    Clock.System.now(),
                    AskUserDeliveryMode.SteerTurn,
                    expectedRevertClock = null,
                    source = sourceA,
                    acpDispatchFence = fenceA,
                )
            }
            assertFailsWith<RevertClockMismatchException> {
                db.createAskUser(
                    questions,
                    Clock.System.now(),
                    AskUserDeliveryMode.SteerTurn,
                    expectedRevertClock = f.revertClock,
                    source = sourceA,
                    acpDispatchFence = fenceA,
                )
            }
            val afterRevert = db.createAskUser(
                questions,
                Clock.System.now(),
                AskUserDeliveryMode.SteerTurn,
                expectedRevertClock = null,
                source = null,
            )
            assertTrue(afterRevert.created)
            assertTrue(afterRevert.entry.askId > b.askId)
            assertEquals(head.revertClock, afterRevert.revertClock)
            assertFailsWith<RevertClockMismatchException> {
                db.removePendingAskUser(b.askId, f.revertClock)
            }
            val c = db.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
            db.answerAskUser(c.askId, contractAnswer("done"))
            val afterAnsweredSync = db.latestIndex()
            assertFalse(db.removePendingAskUser(c.askId, head.revertClock))
            assertEquals(afterAnsweredSync, db.latestIndex())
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
