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

    test("explicit main sources reject replay and in-batch duplicates atomically without writing null rows") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            val userA = StableUserMessage(listOf(ContentItem.InputText("a")))
            val userB = StableUserMessage(listOf(ContentItem.InputText("b")))
            val (_, f) = db.beginTurn()
            val committedIdx = db.commitIfAt(
                f.revertClock,
                f.turnClock,
                f.mainTrackIndex,
                listOf(userA, userB),
                sourceEventIds = mapOf(0 to "cmd:a"),
            )
            val pending = contractPending("keep-pending")
            val headAfterPending = db.addPendingIfAt(f.revertClock, f.turnClock, pending, Clock.System.now())
            val headBefore = db.currentHead()
            val frontierBefore = db.currentMainTrackFrontier()
            val rowsBefore = db.getCommitsIn(1L..headBefore.headIndex)

            assertEquals(userA, db.findSourceRow("cmd:a", headBefore)?.commit)
            assertEquals(
                "cmd:a",
                assertFailsWith<DuplicateSourceEventException> {
                    db.commitIfAt(
                        frontierBefore.revertClock,
                        frontierBefore.turnClock,
                        frontierBefore.mainTrackIndex,
                        listOf(userB),
                        sourceEventIds = mapOf(0 to "cmd:a"),
                    )
                }.sourceEventId,
            )
            assertEquals(
                "cmd:a",
                assertFailsWith<DuplicateSourceEventException> {
                    db.commitIfAt(
                        frontierBefore.revertClock,
                        frontierBefore.turnClock,
                        frontierBefore.mainTrackIndex,
                        listOf(userA, userB),
                        sourceEventIds = mapOf(0 to "cmd:fresh", 1 to "cmd:a"),
                    )
                }.sourceEventId,
            )
            assertEquals(
                "cmd:dup",
                assertFailsWith<DuplicateSourceEventException> {
                    db.commitIfAt(
                        frontierBefore.revertClock,
                        frontierBefore.turnClock,
                        frontierBefore.mainTrackIndex,
                        listOf(userA, userB),
                        sourceEventIds = mapOf(0 to "cmd:dup", 1 to "cmd:dup"),
                    )
                }.sourceEventId,
            )
            assertEquals(
                "cmd:a",
                assertFailsWith<DuplicateSourceEventException> {
                    db.settlePendingIfAt(
                        frontierBefore.revertClock,
                        frontierBefore.turnClock,
                        pending,
                        completed = null,
                        trailingCommits = listOf(userA),
                        sourceEventIds = mapOf(0 to "cmd:a"),
                    )
                }.sourceEventId,
            )

            assertEquals(1L, committedIdx)
            assertEquals(headAfterPending, frontierBefore.mainTrackIndex)
            assertEquals(headAfterPending, headBefore.headIndex)
            assertEquals(headBefore, db.currentHead())
            assertEquals(frontierBefore, db.currentMainTrackFrontier())
            assertEquals(rowsBefore, db.getCommitsIn(1L..db.latestIndex()))
            assertEquals(listOf(pending), db.getPendingToolsAtOrNull(db.latestIndex()))
            assertEquals(setOf("cmd:a"), db.findCommittedSourceEventIds(setOf("cmd:a", "cmd:fresh", "cmd:dup")))
        } finally { fixture.close() }
    }

    test("commitFailureBatchIfAt absorbs duplicate user notes, checks primary receipt type, and preserves exact ackable sets") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            db.commitInitial(RevertClock(0), listOf(contractSettings()), Clock.System.now())
            val (_, f) = db.beginTurn()
            val oldNote = IndexEvent.NoSteer.ProgressNote("old")
            val oldNoteIdx = db.appendProgressNoteIfAt(f.revertClock, f.turnClock, "old", "pn:old")
            val existingSys = IndexEvent.NoSteer.ProgressNote("existing-sys", systemNotice = true)
            db.commitIfAt(f.revertClock, f.turnClock, f.mainTrackIndex, listOf(existingSys), sourceEventIds = mapOf(0 to "sys:1"))
            db.commitIfAt(f.revertClock, f.turnClock, db.currentMainTrackFrontier().mainTrackIndex, listOf(Resume()), sourceEventIds = mapOf(0 to "res:1"))
            val pending = contractPending("fail-pending")
            db.addPendingIfAt(f.revertClock, f.turnClock, pending, Clock.System.now())
            val headBefore = db.currentHead()
            val frontierBefore = db.currentMainTrackFrontier()
            val rowsBefore = db.getCommitsIn(1L..headBefore.headIndex)
            val failure = Completed.Failure("boom")
            val freshNote = IndexEvent.NoSteer.ProgressNote("fresh")
            val newSys = IndexEvent.NoSteer.ProgressNote("new-sys", systemNotice = true)
            val failNotice = IndexEvent.NoSteer.FailureNotice("fn")
            val aborted = IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled)

            // Pre-committed system notice and non-failure primary source receipts are rejected without mutating state.
            assertEquals(
                "sys:1",
                assertFailsWith<DuplicateSourceEventException> {
                    db.commitFailureBatchIfAt(
                        frontierBefore.revertClock,
                        frontierBefore.turnClock,
                        frontierBefore.mainTrackIndex,
                        FailureBatchInput(listOf(existingSys, failure), mapOf(0 to "sys:1", 1 to "fail:sys"), "fail:sys"),
                    )
                }.sourceEventId,
            )
            for (wrongPrimary in listOf("pn:old", "res:1")) {
                assertEquals(
                    wrongPrimary,
                    assertFailsWith<DuplicateSourceEventException> {
                        db.commitFailureBatchIfAt(
                            frontierBefore.revertClock,
                            frontierBefore.turnClock,
                            frontierBefore.mainTrackIndex,
                            FailureBatchInput(listOf(failure), mapOf(0 to wrongPrimary), wrongPrimary),
                        )
                    }.sourceEventId,
                )
            }
            val validBatch = FailureBatchInput(
                commits = listOf(oldNote, aborted, freshNote, failNotice, newSys, failure),
                sourceEventIds = mapOf(0 to "pn:old", 2 to "pn:fresh", 3 to "fn:1", 4 to "sys:new", 5 to "fail:1"),
                primarySourceEventId = "fail:1",
            )
            assertFailsWith<MainTrackFrontierMismatchException> {
                db.commitFailureBatchIfAt(
                    frontierBefore.revertClock,
                    frontierBefore.turnClock,
                    frontierBefore.mainTrackIndex - 1L,
                    validBatch,
                )
            }
            assertEquals(headBefore, db.currentHead())
            assertEquals(rowsBefore, db.getCommitsIn(1L..db.latestIndex()))
            assertEquals(listOf(pending), db.getPendingToolsAtOrNull(db.latestIndex()))

            val written = assertIs<FailureBatchReceipt.Written>(
                db.commitFailureBatchIfAt(
                    frontierBefore.revertClock,
                    frontierBefore.turnClock,
                    frontierBefore.mainTrackIndex,
                    validBatch,
                ),
            )
            val failureIndex = written.commitIndex
            assertEquals(listOf(aborted, freshNote, failNotice, newSys, failure, Snapshot.PendingTools(emptyList())), written.commits)
            assertEquals(setOf("pn:old", "pn:fresh", "fn:1", "sys:new", "fail:1"), written.ackableSourceEventIds)
            val headAfterWrite = db.currentHead()
            assertEquals(oldNoteIdx, db.findSourceRow("pn:old", headAfterWrite)?.commitIndex)
            assertEquals(freshNote, db.findSourceRow("pn:fresh", headAfterWrite)?.commit)
            assertEquals(failNotice, db.findSourceRow("fn:1", headAfterWrite)?.commit)
            assertEquals(newSys, db.findSourceRow("sys:new", headAfterWrite)?.commit)
            assertEquals(failure, db.findSourceRow("fail:1", headAfterWrite)?.commit)
            assertEquals(emptyList(), db.getPendingToolsAtOrNull(failureIndex))

            // Replay remains valid after a later main-track commit, acks only confirmed IDs, and rejects future mainTrackIndex.
            val afterIdx = db.commitIfAt(f.revertClock, f.turnClock, db.currentMainTrackFrontier().mainTrackIndex, listOf(Resume()))
            val replayBatch = FailureBatchInput(
                commits = listOf(oldNote, IndexEvent.NoSteer.ProgressNote("late"), freshNote, failure),
                sourceEventIds = mapOf(0 to "pn:old", 1 to "pn:late", 2 to "pn:fresh", 3 to "fail:1"),
                primarySourceEventId = "fail:1",
            )
            val replayed = assertIs<FailureBatchReceipt.AlreadyCommitted>(
                db.commitFailureBatchIfAt(f.revertClock, f.turnClock, frontierBefore.mainTrackIndex, replayBatch),
            )
            assertEquals(failureIndex, replayed.commitIndex)
            assertEquals(setOf("pn:old", "pn:fresh", "fail:1"), replayed.ackableSourceEventIds)
            assertFailsWith<MainTrackFrontierMismatchException> {
                db.commitFailureBatchIfAt(f.revertClock, f.turnClock, afterIdx + 1L, replayBatch)
            }
        } finally { fixture.close() }
    }

    test("revertTo rejects retained-prefix source conflicts atomically while allowing deleted-suffix source reuse") {
        val fixture = fixtureFactory().invoke()
        try {
            val db = fixture.primary
            db.commitInitial(RevertClock(0), listOf(contractSettings()), Clock.System.now())
            val (_, f) = db.beginTurn()
            val user2 = StableUserMessage(listOf(ContentItem.InputText("u2")))
            val user3 = StableUserMessage(listOf(ContentItem.InputText("u3")))
            val user4 = StableUserMessage(listOf(ContentItem.InputText("u4")))
            val pending = contractPending("rev-pending")
            val idx2 = db.commitIfAt(f.revertClock, f.turnClock, 1L, listOf(user2), sourceEventIds = mapOf(0 to "control:cmd-2"))
            val idx3 = db.commitIfAt(
                f.revertClock,
                f.turnClock,
                idx2,
                listOf(user3, Snapshot.PendingTools(listOf(pending))),
                sourceEventIds = mapOf(0 to "control:cmd-3"),
            )
            val idx4 = db.commitIfAt(f.revertClock, f.turnClock, idx3, listOf(user4), sourceEventIds = mapOf(0 to "control:cmd-4"))
            val headBefore = db.currentHead()
            val frontierBefore = db.currentMainTrackFrontier()
            val rowsBefore = db.getCommitsIn(1L..idx4)

            // Both strict prefix (cmd-2) and inclusive boundary (cmd-3) reject without truncating or advancing revertClock.
            for (resume in listOf(false, true)) {
                for (conflictId in listOf("cmd-2", "cmd-3")) {
                    assertEquals(
                        "control:$conflictId",
                        assertFailsWith<DuplicateSourceEventException> {
                            db.revertTo(f.revertClock, f.turnClock, idx3, resume = resume, commandId = conflictId)
                        }.sourceEventId,
                    )
                    assertEquals(headBefore, db.currentHead())
                    assertEquals(frontierBefore, db.currentMainTrackFrontier())
                    assertEquals(rowsBefore, db.getCommitsIn(1L..db.latestIndex()))
                    assertEquals(listOf(pending), db.getPendingToolsAtOrNull(db.latestIndex()))
                }
            }

            // Source present only in the deleted suffix (idx4 = idx3 + 1) succeeds and lands on the revert decision part.
            val rewound = db.revertTo(f.revertClock, f.turnClock, idx3, resume = false, commandId = "cmd-4")
            assertEquals(RevertClock(f.revertClock.value + 1L), rewound.revertClock)
            assertEquals(Completed.Success, db.findSourceRow("control:cmd-4", rewound)?.commit)
            assertEquals(emptyList(), db.getPendingToolsAtOrNull(rewound.headIndex))
        } finally { fixture.close() }

        // When revert emits decision == null (retained state is terminal), retained-prefix conflict still rejects
        // atomically and deleted-suffix reuse attaches control:<commandId> to the system notice.
        val terminalFixture = fixtureFactory().invoke()
        try {
            val db = terminalFixture.primary
            db.commitInitial(RevertClock(0), listOf(contractSettings()), Clock.System.now())
            val (_, f) = db.beginTurn()
            val finalIdx = db.commitIfAt(
                f.revertClock,
                f.turnClock,
                1L,
                listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("done")))),
                sourceEventIds = mapOf(0 to "control:keep-final"),
            )
            val noteIdx = db.appendProgressNoteIfAt(f.revertClock, f.turnClock, "suffix", "control:drop-suffix")
            val headBefore = db.currentHead()
            val rowsBefore = db.getCommitsIn(1L..noteIdx)

            assertEquals(
                "control:keep-final",
                assertFailsWith<DuplicateSourceEventException> {
                    db.revertTo(f.revertClock, f.turnClock, finalIdx, resume = false, commandId = "keep-final")
                }.sourceEventId,
            )
            assertEquals(headBefore, db.currentHead())
            assertEquals(rowsBefore, db.getCommitsIn(1L..db.latestIndex()))

            val rewound = db.revertTo(f.revertClock, f.turnClock, finalIdx, resume = false, commandId = "drop-suffix")
            assertEquals(RevertClock(f.revertClock.value + 1L), rewound.revertClock)
            assertEquals(
                IndexEvent.NoSteer.ProgressNote("History reverted.", systemNotice = true),
                db.findSourceRow("control:drop-suffix", rewound)?.commit,
            )
        } finally { terminalFixture.close() }
    }
}
