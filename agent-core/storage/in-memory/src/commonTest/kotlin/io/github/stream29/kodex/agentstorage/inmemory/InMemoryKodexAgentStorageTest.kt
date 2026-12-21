package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

private fun settings(model: String = "initial-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun storage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(settings())
private fun timestamp(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)
private fun userMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))

val inMemoryKodexAgentStorageTest by testSuite {
    test("initialized settings are the only part of group one") {
        val db = storage()
        assertEquals(1L, db.latestIndexFlow.value)
        assertEquals(0L, db.cacheNonce.value)
        assertEquals(CommitType.SnapshotLlmSettings, db.getCommitExact(1).single().commit.commitType)
        val (_, f) = db.beginTurn()
        val updated = settings("new")
        db.commitIfAt(f.revertClock, f.turnClock, 1, listOf(updated))
        assertEquals(updated.runner.providerConfig, db.getExecutionBinding().second)
        db.revertTo(f.revertClock, f.turnClock, 1, resume = false)
        assertEquals(settings().runner.providerConfig, db.getExecutionBinding().second)
    }

    test("sparse imports preserve Long and part positions and reject overflow") {
        val last = IndexedAgentCommit(Long.MAX_VALUE, userMessage("last"), timestamp(1), 17)
        val db = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = listOf(last))
        assertEquals(listOf(last), db.getLastCommitsIn(1L..Long.MAX_VALUE))
        assertFailsWith<IllegalStateException> { db.appendMessageCommit("overflow") }
        assertEquals(0L, db.revertTo(RevertClock(0), TurnClock(0), 0, resume = false).headIndex)
    }

    test("only actual NUL is replaced") {
        val row = storage().appendMessageCommit("a\u0000b\\u0000")
        assertEquals("a\uFFFDb\\u0000", assertIs<IndexEvent.NoSteer.ProgressNote>(row.commit).message)
    }

    test("history projection scopes filter before limit and summarize work spans accurately") {
        val db = storage()
        val (_, f1) = db.beginTurn()
        val u1 = db.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(userMessage("start")), timestamp(10))
        val w1 = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            u1,
            listOf(StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))),
            timestamp(12),
        )
        val noteIndexes = (1..70).map { offset ->
            db.appendMessageCommit("note-$offset", timestamp(12L + offset)).commitIndex
        }
        val failureIdx = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            w1,
            listOf(IndexEvent.NoSteer.FailureNotice("outer anchor")),
            timestamp(90),
        )
        val head = db.currentHead()

        // OuterAnchors must skip all 70 ProgressNotes before applying limit = 1.
        assertEquals(
            listOf(u1),
            db.getLastHistoryCommitsIn(1L until failureIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        assertEquals(
            listOf(failureIdx),
            db.getFirstHistoryCommitsIn((u1 + 1)..head.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // ProgressNotes excludes FailureNotice.
        assertEquals(
            listOf(noteIndexes.last()),
            db.getLastHistoryCommitsIn(1L..head.headIndex, HistoryProjectionScope.ProgressNotes, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // WorkSpan includes W and P, excludes FailureNotice.
        val summary = db.summarizeWorkIntervals(
            listOf(
                PositionSpan.ofCommits(u1 + 1, failureIdx),
                PositionSpan.ofCommits(noteIndexes.first(), failureIdx),
                PositionSpan.ofCommit(failureIdx),
            ),
            expectedRevertClock = head.revertClock,
        )
        assertEquals(
            listOf(
                WorkIntervalSummary(
                    HistoryPosition(w1, 0),
                    HistoryPosition(noteIndexes.last(), 0),
                    itemCount = 1,
                    lastCreatedAt = timestamp(82),
                    progressNoteCount = 70,
                ),
                WorkIntervalSummary(
                    HistoryPosition(noteIndexes.first(), 0),
                    HistoryPosition(noteIndexes.last(), 0),
                    itemCount = 0,
                    lastCreatedAt = timestamp(82),
                    progressNoteCount = 70,
                ),
                WorkIntervalSummary(),
            ),
            summary,
        )
        // PositionSpan filtering isolates parts within one commit across all scopes.
        val mixedIdx = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            w1,
            listOf(
                AssistantMessage.Commentary(listOf(ContentItem.OutputText("A"))),
                StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
                IndexEvent.NoSteer.ProgressNote("mid-note"),
                AssistantMessage.Commentary(listOf(ContentItem.OutputText("B"))),
            ),
            timestamp(95),
        )
        val head2 = db.currentHead()
        assertEquals(
            listOf(HistoryPosition(mixedIdx, 1)),
            db.getFirstHistoryCommitsIn(
                PositionSpan(HistoryPosition(mixedIdx, 1), HistoryPosition(mixedIdx, 2)),
                HistoryProjectionScope.WorkItems,
                expectedRevertClock = head2.revertClock,
            ).map { it.position },
        )
        assertEquals(
            listOf(HistoryPosition(mixedIdx, 0), HistoryPosition(mixedIdx, 2)),
            db.getLastHistoryCommitsIn(
                PositionSpan(HistoryPosition(1L, 0), HistoryPosition(mixedIdx, 2)),
                HistoryProjectionScope.IndexCommits,
                limit = 1,
                expectedRevertClock = head2.revertClock,
            ).map { it.position },
        )
        assertEquals(
            listOf(
                WorkIntervalSummary(
                    firstPosition = HistoryPosition(mixedIdx, 1),
                    lastPosition = HistoryPosition(mixedIdx, 2),
                    itemCount = 1,
                    lastCreatedAt = timestamp(95),
                    progressNoteCount = 1,
                ),
            ),
            db.summarizeWorkIntervals(
                listOf(PositionSpan(HistoryPosition(mixedIdx, 1), HistoryPosition(mixedIdx, 2))),
                expectedRevertClock = head2.revertClock,
            ),
        )
        assertFailsWith<RevertClockMismatchException> {
            db.getLastHistoryCommitsIn(1L..head2.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, RevertClock(99))
        }
        assertFailsWith<RevertClockMismatchException> {
            db.summarizeWorkIntervals(listOf(PositionSpan.ofCommit(mixedIdx)), expectedRevertClock = RevertClock(99))
        }
        assertFailsWith<RevertClockMismatchException> {
            db.summarizeWorkIntervals(emptyList(), expectedRevertClock = RevertClock(99))
        }
    }

    test("commitIfAt with expectedPending enforces exact head and pending snapshot equality") {
        val db = storage()
        val (_, f) = db.beginTurn()
        val await = PendingAwait(
            callId = "aw-1",
            arguments = AwaitEventArguments("wait", 10),
            timeoutAt = timestamp(20),
        )
        val pendingIdx = db.addPendingIfAt(f.revertClock, f.turnClock, await, timestamp(10))
        val settled = StableAwait(
            callId = await.callId,
            arguments = await.arguments,
            result = StableAwaitEventResult.Output(AwaitEventOutput(timestamp(15), interrupted = true)),
        )
        val batch = listOf(Snapshot.PendingTools(emptyList()), settled, settings("new-model"))

        // Mismatched expectedPending fails without advancing head.
        assertFailsWith<MainTrackFrontierMismatchException> {
            db.commitIfAt(
                f.revertClock,
                f.turnClock,
                pendingIdx,
                batch,
                timestamp(15),
                replayThrough = pendingIdx,
                expectedPending = emptyList(),
            )
        }
        assertEquals(pendingIdx, db.latestIndex())

        // Non-main-track drift past replayThrough fails without advancing head.
        val noteIdx = db.appendMessageCommit("non-main-track", timestamp(12)).commitIndex
        assertEquals(pendingIdx, db.currentMainTrackFrontier().mainTrackIndex)
        assertFailsWith<MainTrackFrontierMismatchException> {
            db.commitIfAt(
                f.revertClock,
                f.turnClock,
                pendingIdx,
                batch,
                timestamp(15),
                replayThrough = pendingIdx,
                expectedPending = listOf(await),
            )
        }
        assertEquals(noteIdx, db.latestIndex())

        // validateCommitBatch remains strict when Snapshot.PendingTools(emptyList()) is omitted.
        assertFailsWith<IllegalArgumentException> {
            db.commitIfAt(
                f.revertClock,
                f.turnClock,
                pendingIdx,
                listOf(settings("new-model"), Resume()),
                timestamp(15),
                replayThrough = noteIdx,
                expectedPending = listOf(await),
            )
        }
        assertEquals(noteIdx, db.latestIndex())

        // Matching frontier, exact replayThrough, and expectedPending commits atomically.
        val committed = db.commitIfAt(
            f.revertClock,
            f.turnClock,
            pendingIdx,
            batch,
            timestamp(15),
            replayThrough = noteIdx,
            expectedPending = listOf(await),
        )
        assertEquals(noteIdx + 1, committed)
        assertEquals(emptyList(), db.getPendingToolsAtOrNull(committed))
        assertEquals(settings("new-model").runner.providerConfig, db.getExecutionBinding().second)
    }

    test("settleParkedAwaitStopIfAt settles AwaitPending atomically without advancing turnClock and excludes pending asks and ordinary tools") {
        val db = storage()
        val (_, f) = db.beginTurn()
        val awaitCall = PendingAwait(
            callId = "aw-stop-1",
            arguments = AwaitEventArguments("wait", 30, eventIds = listOf("agent:9:stopped:1")),
            timeoutAt = timestamp(40),
        )
        val termRef = EnvironmentTerminalRef.forAgent(1, 1L)
        val termAwait = PendingSpawnTerminalAwait(
            callId = "term-stop-1",
            arguments = SpawnTerminalArguments(cmd = "sleep 30", name = "slow", timeout = 30),
            terminalId = termRef,
            startedAt = timestamp(10),
            timeoutAt = timestamp(40),
        )
        val pendingIdx = db.commitIfAt(
            f.revertClock,
            f.turnClock,
            f.mainTrackIndex,
            listOf(Snapshot.PendingTools(listOf(awaitCall, termAwait))),
            timestamp(10),
        )
        assertTrue(db.stopTurn(f.turnClock))

        // Mismatched epoch, pendingSnapshotIndex, expectedTurnClock, or non-positive index all return null.
        assertNull(db.settleParkedAwaitStopIfAt(RevertClock(f.revertClock.value + 1), pendingIdx, f.turnClock))
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx - 1, f.turnClock))
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, 0L, f.turnClock))
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, TurnClock(f.turnClock.value + 1)))
        assertEquals(pendingIdx, db.latestIndex())

        // Built-in SteerTurn AskUser excludes parked Stop until answered.
        val askArgs = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Confirm", "Continue?")))
        val builtinAsk = db.createAskUser(askArgs, timestamp(11), AskUserDeliveryMode.SteerTurn, f.revertClock)
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock))
        db.answerAskUser(
            builtinAsk.askId,
            RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
            timestamp(12),
            f.revertClock,
        )

        // ACP native AskUser also excludes parked Stop until answered.
        val acpAsk = db.createAskUser(
            askArgs,
            timestamp(13),
            AskUserDeliveryMode.SteerTurn,
            f.revertClock,
            AskUserSource.AcpNative("ext-session-1", "acp-call-1"),
        ).entry
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock))
        db.answerAskUser(
            acpAsk.askId,
            RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("ok")))),
            timestamp(14),
            f.revertClock,
        )

        // Exact match settles atomically without advancing turnClock.
        val settledIdx = assertNotNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock))
        assertEquals(f.turnClock, db.currentMainTrackFrontier().turnClock)
        assertEquals(f.turnClock, db.currentTurnStop().turnClock)
        assertEquals(emptyList(), db.getPendingToolsAtOrNull(settledIdx))
        val commits = db.getCommitExact(settledIdx).map { it.commit }
        val failedAwait = assertIs<StableAwait>(commits.single { it is StableAwait })
        assertIs<StableAwaitEventResult.Failure>(failedAwait.result)
        val failedTerm = assertIs<StableSpawnTerminal>(commits.single { it is StableSpawnTerminal })
        val termFailure = assertIs<StableSpawnTerminalResult.Failure>(failedTerm.result)
        assertTrue(termRef.value in termFailure.message)
        assertEquals(emptyList(), assertIs<Snapshot.PendingTools>(commits.single { it is Snapshot.PendingTools }).items)
        val aborted = assertIs<IndexEvent.Steer.TurnAborted>(commits.single { it is IndexEvent.Steer.TurnAborted })
        assertEquals(TurnAbortReason.Cancelled, aborted.abortReason)
        val failure = assertIs<Completed.Failure>(commits.single { it is Completed.Failure })
        assertTrue(failure.wasCancelled)

        // Re-settling after completion returns null.
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock))

        // Mixed ToolPending (ordinary tool + await) is rejected.
        val (_, f2) = db.beginTurn()
        val mixedIdx = db.commitIfAt(
            f2.revertClock,
            f2.turnClock,
            f2.mainTrackIndex,
            listOf(Snapshot.PendingTools(listOf(PendingAcpToolCall("acp-1", "read"), awaitCall))),
            timestamp(20),
        )
        assertNull(db.settleParkedAwaitStopIfAt(f2.revertClock, mixedIdx, f2.turnClock))
        assertEquals(mixedIdx, db.latestIndex())
    }
}
