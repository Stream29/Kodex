package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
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
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

private fun settings(model: String = "initial-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.fresh(
            LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId(model), effort = ReasoningEffort.Medium),
        ),
    )

private fun storage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(settings())
private fun timestamp(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)
private fun userMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))

val inMemoryKodexAgentStorageTest by testSuite {
    test("initialized settings are the only part of group one") {
        val db = storage()
        assertEquals(1L, db.latestIndexFlow.value)
        assertEquals(0L, db.revertClockFlow.value)
        assertEquals(CommitType.SnapshotLlmSettings, db.getCommitExact(1).single().commit.commitType)
        val (_, f) = db.beginTurn()
        val updated = settings("new")
        db.commitIfAt(f.revertClock, f.turnClock, 1, listOf(updated))
        assertEquals(updated.runner.providerConfig, db.getExecutionBinding().second)
        db.revertTo(f.revertClock, f.turnClock, 1, resume = false)
        assertEquals(settings().runner.providerConfig, db.getExecutionBinding().second)
    }

    test("fresh initialization binds Current while legacy replay preserves Recorded.Legacy across append, revert, and patch") {
        val cwd = AgentCwd("fixture-env", "/synthetic/work")
        val codex = LlmConfig.Codex(
            providerId = "fixture-provider",
            model = OpenAiModelId("fixture-model"),
            effort = ReasoningEffort.High,
            tier = ServiceTier.Fast,
        )
        val freshDb = InMemoryKodexAgentStorage.empty(agentId = null, cwd = cwd, providerConfig = codex)
        assertEquals(cwd to Recorded.Current(codex), freshDb.getExecutionBinding())

        val legacyFlex = FixedLegacyResponses(
            providerId = "deleted-provider",
            model = OpenAiModelId("fixture-model"),
            effort = ReasoningEffort.Medium,
            tier = ServiceTier.Flex,
        )
        val legacySettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacyFlex)),
        )
        val legacyDb = InMemoryKodexAgentStorage(legacySettings)
        assertEquals(cwd to Recorded.Legacy(legacyFlex), legacyDb.getExecutionBinding())

        val (_, fPatch) = legacyDb.beginTurn()
        assertFailsWith<IllegalArgumentException> {
            legacyDb.patchSettingsIfAt(
                expectedRevertClock = fPatch.revertClock,
                expectedTurnClock = fPatch.turnClock,
                trailingCommits = emptyList(),
                timestamp = timestamp(1),
                expectedLeaseId = null,
            ) { current ->
                current.copy(
                    runner = AgentRunnerSettings.fresh(
                        LlmConfig.Codex(
                            providerId = legacyFlex.providerId,
                            model = legacyFlex.model,
                            effort = ReasoningEffort.Medium,
                            tier = ServiceTier.Flex,
                        ),
                    ),
                )
            }
        }
        assertEquals(cwd to Recorded.Legacy(legacyFlex), legacyDb.getExecutionBinding())

        val deepseek = LlmConfig.DeepSeek(
            providerId = "deepseek-provider",
            model = OpenAiModelId("deepseek-model"),
            effort = ReasoningEffort.Low,
        )
        legacyDb.commitIfAt(
            fPatch.revertClock,
            fPatch.turnClock,
            1,
            listOf(KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.fresh(deepseek))),
            timestamp(2),
        )
        assertEquals(cwd to Recorded.Current(deepseek), legacyDb.getExecutionBinding())
        legacyDb.revertTo(fPatch.revertClock, fPatch.turnClock, 1, resume = false)
        assertEquals(cwd to Recorded.Legacy(legacyFlex), legacyDb.getExecutionBinding())

        val legacyCustom = FixedLegacyResponses(
            providerId = "deleted-provider",
            model = OpenAiModelId("fixture-model"),
            effort = ReasoningEffort.Custom("future-effort"),
            tier = null,
        )
        val importedDb = InMemoryKodexAgentStorage.importCommits(
            agentId = null,
            commits = listOf(
                IndexedAgentCommit(
                    commitIndex = 1L,
                    commit = KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacyCustom))),
                    createdAt = timestamp(0),
                    partIndex = 0,
                ),
            ),
        )
        assertEquals(cwd to Recorded.Legacy(legacyCustom), importedDb.getExecutionBinding())
    }

    test("sparse imports preserve Long and part positions and reject overflow") {
        val initial = IndexedAgentCommit(1L, settings(), timestamp(0), 0)
        val last = IndexedAgentCommit(Long.MAX_VALUE, userMessage("last"), timestamp(1), 17)
        val db = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = listOf(initial, last))
        assertEquals(listOf(initial, last), db.getLastCommitsIn(1L..Long.MAX_VALUE))
        assertFailsWith<IllegalStateException> {
            db.appendProgressNoteIfAt(RevertClock(0), TurnClock(0), "overflow", "control:overflow")
        }
        assertFailsWith<IllegalArgumentException> {
            db.revertTo(RevertClock(0), TurnClock(0), 0L, resume = false)
        }
        val observedTails = mutableListOf<Long>()
        assertEquals(
            1L,
            db.revertTo(RevertClock(0), TurnClock(0), 5L, resume = false, verifyLease = observedTails::add).headIndex,
        )
        assertEquals(listOf(1L), observedTails)
        assertEquals(
            1L,
            db.revertTo(RevertClock(1), TurnClock(0), 1L, resume = false, verifyLease = observedTails::add).headIndex,
        )
        assertEquals(listOf(1L, 1L), observedTails)
        assertEquals(CommitType.SnapshotLlmSettings, db.getCommitExact(1L).single().commit.commitType)
    }

    test("revertExecutionDecision enforces initialization first and preserves resume and park truth table") {
        val states: List<CommitType?> = listOf(
            null,
            CommitType.CompletedSuccess,
            CommitType.CompletedFailure,
            CommitType.AssistantMessageFinal,
            CommitType.CompactionPoint,
            CommitType.IndexEventSteer,
            CommitType.AssistantMessageCommentary,
            CommitType.WorkCompletedTool,
            CommitType.Resume,
        )
        val terminalOrEmpty = setOf<CommitType?>(
            null,
            CommitType.CompletedSuccess,
            CommitType.CompletedFailure,
            CommitType.AssistantMessageFinal,
            CommitType.CompactionPoint,
        )
        for (resume in listOf(false, true)) {
            for (state in states) {
                for (hasReplayable in listOf(false, true)) {
                    for (hasPending in listOf(false, true)) {
                        assertFailsWith<RevertInitializationUnavailableException> {
                            revertExecutionDecision(
                                resume = resume,
                                retainedState = state,
                                retainedSettings = false,
                                hasReplayableHistory = hasReplayable,
                                hasPending = hasPending,
                            )
                        }
                        if (resume) {
                            if (!hasReplayable) {
                                assertFailsWith<RevertContinuationUnavailableException> {
                                    revertExecutionDecision(true, state, true, false, hasPending)
                                }
                            } else {
                                assertEquals(Resume(), revertExecutionDecision(true, state, true, true, hasPending))
                            }
                        } else {
                            val expected = if (hasPending || state !in terminalOrEmpty) Completed.Success else null
                            assertEquals(expected, revertExecutionDecision(false, state, true, hasReplayable, hasPending))
                        }
                    }
                }
            }
        }
    }

    test("revertTo rejects boundaries below 1, above head, and histories missing initialization at index 1") {
        val initialized = storage()
        val initialSettings = initialized.getSettingsAt(1L)
        val (_, f1) = initialized.beginTurn()
        val u1 = initialized.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(userMessage("first")), timestamp(10))
        assertEquals(2L, u1)

        // commitIndex <= 0 (untilExclusive <= 1) and commitIndex > headIndex are rejected without mutation.
        for (bad in listOf(-1L, 0L)) {
            assertFailsWith<IllegalArgumentException> {
                initialized.revertTo(f1.revertClock, f1.turnClock, bad, resume = false)
            }
        }
        assertFailsWith<InvalidHistoryBoundaryException> {
            initialized.revertTo(f1.revertClock, f1.turnClock, u1 + 1, resume = false)
        }
        assertEquals(TimelineHead(f1.revertClock, u1), initialized.currentHead())

        // untilExclusive = 2 (commitIndex = 1) with resume = true fails when only initialization settings remain.
        assertFailsWith<RevertContinuationUnavailableException> {
            initialized.revertTo(f1.revertClock, f1.turnClock, 1L, resume = true)
        }
        assertEquals(TimelineHead(f1.revertClock, u1), initialized.currentHead())

        // untilExclusive = 2 (commitIndex = 1) with resume = false clears conversation while preserving group 1 settings.
        val rewound = initialized.revertTo(f1.revertClock, f1.turnClock, 1L, resume = false)
        assertEquals(TimelineHead(RevertClock(f1.revertClock.value + 1), 1L), rewound)
        assertEquals(initialSettings, initialized.getSettingsAt(1L))
        assertEquals(listOf(CommitType.SnapshotLlmSettings), initialized.getCommitsIn(1L..rewound.headIndex).map { it.commit.commitType })

        // Missing initialization at commitIndex = 1 (even if later settings exist at index 2) fails for both resume modes.
        val missingInit = InMemoryKodexAgentStorage.importCommits(
            agentId = null,
            commits = listOf(
                IndexedAgentCommit(1L, userMessage("no-init"), timestamp(1), 0),
                IndexedAgentCommit(2L, settings("late"), timestamp(2), 0),
            ),
        )
        val beforeMissing = missingInit.currentHead()
        for (resume in listOf(false, true)) {
            assertFailsWith<RevertInitializationUnavailableException> {
                missingInit.revertTo(RevertClock(0), TurnClock(0), 2L, resume = resume)
            }
            assertFailsWith<RevertInitializationUnavailableException> {
                missingInit.revertTo(RevertClock(0), TurnClock(0), 1L, resume = resume)
            }
        }
        assertEquals(beforeMissing, missingInit.currentHead())
    }

    test("only actual NUL is replaced") {
        val db = storage()
        val f = db.currentMainTrackFrontier()
        val idx = db.appendProgressNoteIfAt(f.revertClock, f.turnClock, "a\u0000b\\u0000", "control:nul-check")
        val row = db.getCommitExact(idx).single()
        assertEquals("a\uFFFDb\\u0000", assertIs<IndexEvent.NoSteer.ProgressNote>(row.commit).message)
    }

    test("appendProgressNoteIfAt works in idle and active states, enforces frontier and verifyLease, and deduplicates by sourceEventId") {
        val db = storage()
        // Idle state (turnClock = 0).
        val f0 = db.currentMainTrackFrontier()
        val idx0 = db.appendProgressNoteIfAt(f0.revertClock, f0.turnClock, "idle-note", "control:pn-idle", timestamp(5))
        assertEquals(2L, idx0)
        assertEquals(f0, db.currentMainTrackFrontier(), "ProgressNote must not advance mainTrackIndex or turnClock")
        // Idempotent replay with same sourceEventId returns existing index without inserting a duplicate.
        val replay0 = db.appendProgressNoteIfAt(f0.revertClock, f0.turnClock, "idle-note", "control:pn-idle", timestamp(6))
        assertEquals(idx0, replay0)
        assertEquals(idx0, db.latestIndex())

        // Active state (turnClock = 1) + stopped idle state (after stopTurn(1)).
        val (_, f1) = db.beginTurn()
        assertFailsWith<RevertClockMismatchException> {
            db.appendProgressNoteIfAt(RevertClock(f1.revertClock.value + 1), f1.turnClock, "wrong-epoch", "control:bad-ep")
        }
        assertFailsWith<MainTrackFrontierMismatchException> {
            db.appendProgressNoteIfAt(f1.revertClock, TurnClock(f1.turnClock.value + 1), "wrong-turn", "control:bad-tc")
        }
        assertFailsWith<IllegalStateException> {
            db.appendProgressNoteIfAt(f1.revertClock, f1.turnClock, "lost-lease", "control:bad-lease") {
                throw IllegalStateException("lease lost")
            }
        }
        assertEquals(idx0, db.latestIndex())
        val idx1 = db.appendProgressNoteIfAt(f1.revertClock, f1.turnClock, "active-note", "control:pn-active", timestamp(10))
        assertEquals(3L, idx1)
        assertTrue(db.stopTurn(f1.turnClock))
        // Idle state after stopTurn(T) still accepts appendProgressNoteIfAt at (revertClock, T) without checking stopped.
        val idx2 = db.appendProgressNoteIfAt(f1.revertClock, f1.turnClock, "post-stop-idle", "control:pn-post-stop", timestamp(12))
        assertEquals(4L, idx2)
        assertEquals(idx2, db.appendProgressNoteIfAt(f1.revertClock, f1.turnClock, "post-stop-idle", "control:pn-post-stop", timestamp(13)))
        assertEquals(4L, db.latestIndex())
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
            db.appendProgressNoteIfAt(f1.revertClock, f1.turnClock, "note-$offset", "control:note-$offset", timestamp(12L + offset))
        }
        val sysNoticeIdx = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            w1,
            listOf(IndexEvent.NoSteer.ProgressNote("History reverted.", systemNotice = true)),
            timestamp(85),
        )
        val failureIdx = db.commitIfAt(
            f1.revertClock,
            f1.turnClock,
            w1,
            listOf(IndexEvent.NoSteer.FailureNotice("outer anchor")),
            timestamp(90),
        )
        val head = db.currentHead()

        // OuterAnchors includes ProgressNote(systemNotice = true) and skips all 70 user ProgressNotes before limit = 1.
        assertEquals(
            listOf(sysNoticeIdx),
            db.getLastHistoryCommitsIn(1L until failureIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        assertEquals(
            listOf(u1),
            db.getLastHistoryCommitsIn(1L until sysNoticeIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        assertEquals(
            listOf(sysNoticeIdx),
            db.getFirstHistoryCommitsIn((u1 + 1)..head.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // ProgressNotes excludes systemNotice = true and FailureNotice.
        assertEquals(
            listOf(noteIndexes.last()),
            db.getLastHistoryCommitsIn(1L..head.headIndex, HistoryProjectionScope.ProgressNotes, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // WorkSpan includes W and user P, excludes systemNotice = true and FailureNotice.
        val summary = db.summarizeWorkIntervals(
            listOf(
                PositionSpan.ofCommits(u1 + 1, failureIdx),
                PositionSpan.ofCommits(noteIndexes.first(), failureIdx),
                PositionSpan.ofCommit(sysNoticeIdx),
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
                IndexEvent.NoSteer.SubagentCreated(AgentId(42)),
                StableSubagentAskEvent(AgentId(42), AskId(1), f1.revertClock),
                StableSubagentCompletedEvent(AgentId(42)),
                IndexEvent.NoSteer.ProgressNote("mid-note"),
                AssistantMessage.Commentary(listOf(ContentItem.OutputText("B"))),
            ),
            timestamp(95),
        )
        val head2 = db.currentHead()
        assertEquals(
            (1..4).map { HistoryPosition(mixedIdx, it) },
            db.getFirstHistoryCommitsIn(
                PositionSpan(HistoryPosition(mixedIdx, 1), HistoryPosition(mixedIdx, 5)),
                HistoryProjectionScope.WorkItems,
                expectedRevertClock = head2.revertClock,
            ).map { it.position },
        )
        assertEquals(
            listOf(HistoryPosition(mixedIdx, 0), HistoryPosition(mixedIdx, 5)),
            db.getLastHistoryCommitsIn(
                PositionSpan(HistoryPosition(1L, 0), HistoryPosition(mixedIdx, 5)),
                HistoryProjectionScope.HistoryBoundaries,
                limit = 1,
                expectedRevertClock = head2.revertClock,
            ).map { it.position },
        )
        assertEquals(
            listOf(
                WorkIntervalSummary(
                    firstPosition = HistoryPosition(mixedIdx, 1),
                    lastPosition = HistoryPosition(mixedIdx, 5),
                    itemCount = 4,
                    lastCreatedAt = timestamp(95),
                    progressNoteCount = 1,
                ),
            ),
            db.summarizeWorkIntervals(
                listOf(PositionSpan(HistoryPosition(mixedIdx, 1), HistoryPosition(mixedIdx, 5))),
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
        val noteIdx = db.appendProgressNoteIfAt(f.revertClock, f.turnClock, "non-main-track", "control:non-main", timestamp(12))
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
        val termRef = ScriptRunRef.forAgent(1, 1L)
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
        assertNull(db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock) {
            fail("An open turn must be rejected before checking the lease")
        })
        assertEquals(pendingIdx, db.latestIndex())
        assertTrue(db.stopTurn(f.turnClock))
        val lostLease = IllegalStateException("Lease lost")
        assertSame(lostLease, assertFailsWith<IllegalStateException> {
            db.settleParkedAwaitStopIfAt(f.revertClock, pendingIdx, f.turnClock) { throw lostLease }
        })
        assertEquals(pendingIdx, db.latestIndex())

        // Mismatched expectedRevertClock, pendingSnapshotIndex, expectedTurnClock, or non-positive index all return null.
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

        // ACP native AskUser also excludes parked Stop until answered; open a turn, fence creation to C,
        // and hand over non-empty H before stopping so turn sealing keeps the pending native ask.
        val (_, fAcp) = db.beginTurn()
        val acpCwd = AgentCwd("test-env", ".")
        val acpSettings = KodexAgentSettings(
            cwd = acpCwd,
            runner = AgentRunnerSettings.fresh(LlmConfig.Acp(clientConfigId = "test-acp-client", overrides = emptyMap())),
        )
        val acpSource = AskUserSource.AcpNative("ext-session-1", "acp-call-1")
        val acpCursor = Continuation.Acp(
            clientConfigId = "test-acp-client",
            cwd = acpCwd,
            externalSessionId = acpSource.externalSessionId,
            lastDispatchedCommitIndex = fAcp.mainTrackIndex,
            waitingForAskIds = emptySet(),
        )
        val acpCursorIndex = db.commitIfAt(
            fAcp.revertClock,
            fAcp.turnClock,
            fAcp.mainTrackIndex,
            listOf(acpSettings, acpCursor),
            timestamp(13),
        )
        val acpFence = AcpNativeAskDispatchFence(
            revertClock = fAcp.revertClock,
            turnClock = fAcp.turnClock,
            cursorCommitIndex = acpCursorIndex,
            cursorPartIndex = 1,
            externalSessionId = acpSource.externalSessionId,
        )
        val acpAsk = db.createAskUser(
            askArgs,
            timestamp(13),
            AskUserDeliveryMode.SteerTurn,
            fAcp.revertClock,
            acpSource,
            acpFence,
        ).entry
        db.commitIfAt(
            fAcp.revertClock,
            fAcp.turnClock,
            acpCursorIndex,
            listOf(acpCursor.copy(waitingForAskIds = setOf(acpAsk.askId))),
            timestamp(13),
        )
        assertTrue(db.stopTurn(fAcp.turnClock))
        assertEquals(listOf(acpAsk), db.getAskUsersAt(db.latestIndex()).filter(AskUserEntry::isPending))
        assertNull(db.settleParkedAwaitStopIfAt(fAcp.revertClock, pendingIdx, fAcp.turnClock))
        db.answerAskUser(
            acpAsk.askId,
            RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("ok")))),
            timestamp(14),
            fAcp.revertClock,
        )

        // Exact match settles atomically without advancing turnClock, flushing non-duplicate deferred ProgressNotes
        // strictly between Snapshot.PendingTools(emptyList()) and TurnAborted + Completed.Failure.
        val alreadyNoteIdx = db.appendProgressNoteIfAt(
            fAcp.revertClock,
            fAcp.turnClock,
            "already-persisted",
            "control:dup-note",
            timestamp(14),
        )
        assertTrue(alreadyNoteIdx > pendingIdx)
        val settledIdx = assertNotNull(
            db.settleParkedAwaitStopIfAt(
                fAcp.revertClock,
                pendingIdx,
                fAcp.turnClock,
                deferredProgressNotes = listOf(
                    DeferredProgressNote("already-persisted", "control:dup-note"),
                    DeferredProgressNote("deferred-1", "control:pn-1"),
                    DeferredProgressNote("deferred-2", "control:pn-2"),
                ),
            ),
        )
        assertEquals(fAcp.turnClock, db.currentMainTrackFrontier().turnClock)
        assertEquals(fAcp.turnClock, db.currentTurnStop().turnClock)
        assertEquals(emptyList(), db.getPendingToolsAtOrNull(settledIdx))
        val commits = db.getCommitExact(settledIdx).map { it.commit }
        val failedAwait = assertIs<StableAwait>(commits.single { it is StableAwait })
        assertIs<StableAwaitEventResult.Failure>(failedAwait.result)
        val failedTerm = assertIs<StableSpawnTerminal>(commits.single { it is StableSpawnTerminal })
        assertIs<StableSpawnTerminalResult.Failure>(failedTerm.result)
        val pendingClearPos = commits.indexOfFirst { it is Snapshot.PendingTools && it.items.isEmpty() }
        val note1Pos = commits.indexOfFirst { it is IndexEvent.NoSteer.ProgressNote && it.message == "deferred-1" }
        val note2Pos = commits.indexOfFirst { it is IndexEvent.NoSteer.ProgressNote && it.message == "deferred-2" }
        val abortedPos = commits.indexOfFirst { it is IndexEvent.Steer.TurnAborted }
        val failurePos = commits.indexOfFirst { it is Completed.Failure }
        assertTrue(commits.none { it is IndexEvent.NoSteer.ProgressNote && it.message == "already-persisted" })
        assertTrue(pendingClearPos in 0 until note1Pos && note1Pos < note2Pos && note2Pos < abortedPos && abortedPos < failurePos)
        val aborted = assertIs<IndexEvent.Steer.TurnAborted>(commits[abortedPos])
        assertEquals(TurnAbortReason.Cancelled, aborted.abortReason)
        val failure = assertIs<Completed.Failure>(commits[failurePos])
        assertTrue(failure.wasCancelled)
        assertEquals(
            setOf("control:dup-note", "control:pn-1", "control:pn-2"),
            db.findCommittedSourceEventIds(setOf("control:dup-note", "control:pn-1", "control:pn-2"), f.revertClock),
        )

        // Re-settling after completion returns null.
        assertNull(db.settleParkedAwaitStopIfAt(fAcp.revertClock, pendingIdx, fAcp.turnClock))

        // Mixed ToolPending (ordinary tool + await) is rejected.
        val (_, f2) = db.beginTurn()
        val mixedIdx = db.commitIfAt(
            f2.revertClock,
            f2.turnClock,
            f2.mainTrackIndex,
            listOf(Snapshot.PendingTools(listOf(PendingAcpToolCall("acp-1", "read"), awaitCall))),
            timestamp(20),
        )
        assertTrue(db.stopTurn(f2.turnClock))
        assertNull(db.settleParkedAwaitStopIfAt(f2.revertClock, mixedIdx, f2.turnClock))
        assertEquals(mixedIdx, db.latestIndex())
    }

    test("readCommitGroupPage matches reference model across bidirectional paging, part order, probe-only limit=0, empty bounds, and revert clock checks") {
        fun referencePage(
            allGroups: List<List<IndexedAgentCommit>>,
            range: LongRange,
            types: Set<CommitType>,
            limit: Int,
            direction: CommitGroupPageDirection,
        ): CommitGroupPage {
            if (range.isEmpty() || types.isEmpty()) return CommitGroupPage(emptyList(), hasMore = false)
            val matching = allGroups
                .filter { group -> group.first().commitIndex in range }
                .mapNotNull { group -> group.filter { it.commit.commitType in types }.takeIf { it.isNotEmpty() } }
            val hasMore = matching.size > limit
            val visible = when {
                limit == 0 -> emptyList()
                direction == CommitGroupPageDirection.First -> matching.take(limit)
                else -> matching.takeLast(limit)
            }
            return CommitGroupPage(visible, hasMore)
        }

        val initialSettings = settings()
        val rawRows = listOf(
            IndexedAgentCommit(1L, initialSettings, timestamp(1), 0),
            // Group A (index 2): 1 matching IndexEventSteer part + 1 non-matching work part.
            IndexedAgentCommit(2L, userMessage("A-0"), timestamp(2), 0),
            IndexedAgentCommit(2L, StableWebSearchCall(ResponseItem.WebSearchCall(status = "done")), timestamp(2), 1),
            // Non-matching group (index 3) between A and B.
            IndexedAgentCommit(3L, IndexEvent.NoSteer.ProgressNote("between"), timestamp(3), 0),
            // Group B (index 4): 3 matching IndexEventSteer parts (with interleaved non-matching part) to verify partIndex order under Last.
            IndexedAgentCommit(4L, userMessage("B-0"), timestamp(4), 0),
            IndexedAgentCommit(4L, StableWebSearchCall(ResponseItem.WebSearchCall(status = "mid")), timestamp(4), 1),
            IndexedAgentCommit(4L, userMessage("B-2"), timestamp(4), 2),
            IndexedAgentCommit(4L, userMessage("B-3"), timestamp(4), 3),
            // Group C (index 6, sparse gap at 5): 2 matching IndexEventSteer parts + ProgressNote.
            IndexedAgentCommit(6L, userMessage("C-0"), timestamp(6), 0),
            IndexedAgentCommit(6L, IndexEvent.NoSteer.ProgressNote("note-c"), timestamp(6), 1),
            IndexedAgentCommit(6L, userMessage("C-2"), timestamp(6), 2),
        )
        val allGroups = rawRows.groupBy { it.commitIndex }.values.toList()
        val db = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = rawRows)
        val head = db.currentHead()
        assertEquals(6L, head.headIndex)

        // Focused A (1 matching part) / B (3 matching parts) range checks.
        val steerOnly = setOf(CommitType.IndexEventSteer)
        val firstOneAB = db.readCommitGroupPage(2L..4L, steerOnly, limit = 1, CommitGroupPageDirection.First, head.revertClock)
        assertTrue(firstOneAB.hasMore)
        assertEquals(listOf(listOf(2L to 0)), firstOneAB.groups.map { g -> g.map { it.commitIndex to it.partIndex } })

        val lastOneAB = db.readCommitGroupPage(2L..4L, steerOnly, limit = 1, CommitGroupPageDirection.Last, head.revertClock)
        assertTrue(lastOneAB.hasMore)
        assertEquals(
            listOf(listOf(4L to 0, 4L to 2, 4L to 3)),
            lastOneAB.groups.map { g -> g.map { it.commitIndex to it.partIndex } },
        )

        val lastTwoABC = db.readCommitGroupPage(2L..6L, steerOnly, limit = 2, CommitGroupPageDirection.Last, head.revertClock)
        assertTrue(lastTwoABC.hasMore)
        assertEquals(
            listOf(listOf(4L to 0, 4L to 2, 4L to 3), listOf(6L to 0, 6L to 2)),
            lastTwoABC.groups.map { g -> g.map { it.commitIndex to it.partIndex } },
        )

        // Probe-only limit=0 reports hasMore without returning visible groups.
        for (dir in CommitGroupPageDirection.entries) {
            assertEquals(
                CommitGroupPage(emptyList(), hasMore = true),
                db.readCommitGroupPage(2L..4L, steerOnly, limit = 0, dir, head.revertClock),
            )
            assertEquals(
                CommitGroupPage(emptyList(), hasMore = false),
                db.readCommitGroupPage(3L..3L, steerOnly, limit = 0, dir, head.revertClock),
            )
        }

        // Exhaustive matrix equivalence against independent reference model.
        val ranges = listOf(
            LongRange.EMPTY,
            5L..2L,
            0L..0L,
            1L..1L,
            2L..4L,
            3L..5L,
            1L..6L,
            1L..Long.MAX_VALUE,
            7L..10L,
        )
        val typeSets = listOf(
            emptySet(),
            setOf(CommitType.IndexEventSteer),
            setOf(CommitType.IndexEventNoSteer),
            setOf(CommitType.IndexEventSteer, CommitType.IndexEventNoSteer),
            setOf(CommitType.WorkCompletedTool),
            CommitType.entries.toSet(),
        )
        val limits = listOf(0, 1, 2, 3, Int.MAX_VALUE)
        for (range in ranges) {
            for (types in typeSets) {
                for (limit in limits) {
                    for (direction in CommitGroupPageDirection.entries) {
                        val expected = referencePage(allGroups, range, types, limit, direction)
                        val actual = db.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                        assertEquals(
                            expected,
                            actual,
                            "Mismatch for range=$range types=$types limit=$limit direction=$direction",
                        )
                    }
                }
            }
        }

        // Negative arguments are rejected.
        for (direction in CommitGroupPageDirection.entries) {
            assertFailsWith<IllegalArgumentException> {
                db.readCommitGroupPage(1L..6L, steerOnly, limit = -1, direction, head.revertClock)
            }
            assertFailsWith<IllegalArgumentException> {
                db.readCommitGroupPage((-1L)..6L, steerOnly, limit = 1, direction, head.revertClock)
            }
        }

        // Mismatched expectedRevertClock fails even on empty range or empty types.
        val wrongClock = RevertClock(head.revertClock.value + 1)
        for (direction in CommitGroupPageDirection.entries) {
            assertFailsWith<RevertClockMismatchException> {
                db.readCommitGroupPage(1L..6L, steerOnly, limit = 1, direction, wrongClock)
            }
            assertFailsWith<RevertClockMismatchException> {
                db.readCommitGroupPage(LongRange.EMPTY, steerOnly, limit = 1, direction, wrongClock)
            }
            assertFailsWith<RevertClockMismatchException> {
                db.readCommitGroupPage(1L..6L, emptySet(), limit = 1, direction, wrongClock)
            }
        }
    }

    test("commitIfAt resolves inferred terminal exit sources with tool priority without polluting explicit parts or firing callbacks on rejection") {
        val args = SpawnTerminalArguments(cmd = "echo ok", name = "job", timeout = 0)
        fun terminalTool(ref: ScriptRunRef): StableSpawnTerminal =
            StableSpawnTerminal(
                callId = "call-${ref.value}",
                arguments = args,
                result = StableSpawnTerminalResult.Output(
                    SpawnTerminalOutput(
                        chunkId = "c1",
                        wallTimeSeconds = 0.1,
                        exitCode = 0,
                        originalTokenCount = 1L,
                        output = "ok",
                        terminalId = ref,
                        status = TerminalExecutionStatus.Exited,
                    ),
                ),
            )
        fun exitedEvent(ref: ScriptRunRef): StableScriptRunExitedEvent =
            StableScriptRunExitedEvent(
                terminalId = ref,
                name = "job",
                command = "echo ok",
                status = StableScriptRunExitedEvent.Status.Exited,
                exitCode = 0,
            )

        for (owner in listOf(null, AgentId(7))) {
            val callbacks = mutableListOf<IndexedAgentCommit?>()
            val db = InMemoryKodexAgentStorage(settings(), agentId = owner)
                .withAccess(requireAccess = {}, onUnstableChanged = callbacks::add)
            val (_, f) = db.beginTurn()
            val ref1 = ScriptRunRef.forAgent(7, 1L)
            val ref2 = ScriptRunRef.forAgent(7, 2L)
            val ref3 = ScriptRunRef.forAgent(7, 3L)
            fun expectedId(ref: ScriptRunRef): String {
                val base = "terminal:${ref.value}:exited"
                return if (owner == null) base else "event:$base:${owner.value}"
            }

            // Tool result absorber wins even when the exited event precedes it.
            val g1 = db.commitIfAt(f.revertClock, f.turnClock, f.mainTrackIndex, listOf(exitedEvent(ref1), terminalTool(ref1)))
            val head1 = db.currentHead()
            val row1 = assertNotNull(db.findSourceRow(expectedId(ref1), head1))
            assertEquals(HistoryPosition(g1, 1), row1.position)
            assertIs<StableSpawnTerminal>(row1.commit)

            // Explicit source on the event part is preserved; inferred ID attaches to the tool absorber.
            val g2 = db.commitIfAt(
                f.revertClock,
                f.turnClock,
                g1,
                listOf(terminalTool(ref2), exitedEvent(ref2)),
                sourceEventIds = mapOf(1 to "manual:evt-2"),
            )
            val head2 = db.currentHead()
            assertEquals(HistoryPosition(g2, 0), db.findSourceRow(expectedId(ref2), head2)?.position)
            assertEquals(HistoryPosition(g2, 1), db.findSourceRow("manual:evt-2", head2)?.position)

            // Explicit use of the inferred ID suppresses the inferred duplicate on the sibling part.
            val g3 = db.commitIfAt(
                f.revertClock,
                f.turnClock,
                g2,
                listOf(exitedEvent(ref3), terminalTool(ref3)),
                sourceEventIds = mapOf(0 to expectedId(ref3)),
            )
            assertEquals(HistoryPosition(g3, 0), db.findSourceRow(expectedId(ref3), db.currentHead())?.position)

            // Re-emitting the exited event without an explicit ID is absorbed without overwriting row1.
            val g4 = db.commitIfAt(f.revertClock, f.turnClock, g3, listOf(exitedEvent(ref1)))
            assertEquals(HistoryPosition(g1, 1), db.findSourceRow(expectedId(ref1), db.currentHead())?.position)

            // Reusing that same ID explicitly rejects the whole batch and suppresses onUnstableChanged.
            callbacks.clear()
            assertEquals(
                expectedId(ref1),
                assertFailsWith<DuplicateSourceEventException> {
                    db.commitIfAt(
                        f.revertClock,
                        f.turnClock,
                        g4,
                        listOf(exitedEvent(ref1), Snapshot.PendingTools(emptyList())),
                        sourceEventIds = mapOf(0 to expectedId(ref1)),
                    )
                }.sourceEventId,
            )
            assertEquals(g4, db.latestIndexFlow.value)
            assertTrue(callbacks.isEmpty())
        }
    }

    test("revertTo retained-prefix conflict preserves reactive flows, binding, and suppresses unstable notifications") {
        val callbacks = mutableListOf<IndexedAgentCommit?>()
        val db = storage().withAccess(requireAccess = {}, onUnstableChanged = callbacks::add)
        val (_, f) = db.beginTurn()
        val midSettings = settings("mid-model")
        val pending = PendingAcpToolCall("acp-1", "read")
        val idx2 = db.commitIfAt(f.revertClock, f.turnClock, 1L, listOf(midSettings), sourceEventIds = mapOf(0 to "control:keep-2"))
        val idx3 = db.commitIfAt(
            f.revertClock,
            f.turnClock,
            idx2,
            listOf(userMessage("u3"), Snapshot.PendingTools(listOf(pending))),
            sourceEventIds = mapOf(0 to "control:keep-3"),
        )
        val idx4 = db.commitIfAt(f.revertClock, f.turnClock, idx3, listOf(userMessage("u4")), sourceEventIds = mapOf(0 to "control:drop-4"))
        val expectedBinding = midSettings.cwd to midSettings.runner.providerConfig
        callbacks.clear()

        assertEquals(
            "control:keep-3",
            assertFailsWith<DuplicateSourceEventException> {
                db.revertTo(f.revertClock, f.turnClock, idx3, resume = false, commandId = "keep-3")
            }.sourceEventId,
        )
        assertTrue(callbacks.isEmpty())
        assertEquals(0L, db.revertClockFlow.value)
        assertEquals(idx4, db.latestIndexFlow.value)
        assertEquals(expectedBinding, db.getExecutionBinding())
        assertEquals(listOf(1L, idx2, idx3, idx4), db.getCommitsIn(1L..idx4).map { it.commitIndex }.distinct())

        val rewound = db.revertTo(f.revertClock, f.turnClock, idx3, resume = false, commandId = "drop-4")
        assertEquals(1L, db.revertClockFlow.value)
        assertEquals(rewound.headIndex, db.latestIndexFlow.value)
        assertEquals(expectedBinding, db.getExecutionBinding())
        assertEquals(Completed.Success, db.findSourceRow("control:drop-4", rewound)?.commit)
        assertEquals(Snapshot.PendingTools(emptyList()), callbacks.single()?.commit)
    }
}
