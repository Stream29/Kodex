package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.Target
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun historyStorage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(
        KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(
                AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")),
            ),
        ),
    )

private fun ts(seconds: Long): Instant = Instant.fromEpochSeconds(1_700_000_000L + seconds)

private fun userMsg(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun finalMsg(text: String): AssistantMessage.Final =
    AssistantMessage.Final(listOf(ContentItem.OutputText(text)))

private fun toolWork(callId: String): StableFallbackJsonTool =
    StableFallbackJsonTool(
        callId = callId,
        name = "tool_$callId",
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("ok"),
        success = true,
    )

private fun acpToolWork(callId: String): StableAcpToolCall =
    StableAcpToolCall(toolCallId = callId, title = "acp_$callId")

private fun noteCommit(message: String, todo: List<PlanItemArg>? = null): IndexEvent.NoSteer.ProgressNote =
    IndexEvent.NoSteer.ProgressNote(message = message, todo = todo)

private suspend fun KodexAgentStorage.readAllBackward(head: TimelineHead, size: Int): List<UnitRow> {
    val result = mutableListOf<UnitRow>()
    var before = head.headIndex
    while (true) {
        val view = readHistoryWindow(WindowQuery.Older(head, before, size), head)
        result += view.items
        val next = (view.older as? PageContinuation.MoreVisible)?.cursor ?: return result
        assertTrue(next < before, "Backward cursor must strictly decrease: $next vs $before")
        before = next
    }
}

private suspend fun KodexAgentStorage.readAllForward(head: TimelineHead, size: Int): List<UnitRow> {
    val result = mutableListOf<UnitRow>()
    var after = 0L
    while (true) {
        val view = readHistoryWindow(WindowQuery.Newer(head, after, size), head)
        result.addAll(0, view.items)
        val next = (view.newer as? PageContinuation.MoreVisible)?.cursor ?: return result
        assertTrue(next > after, "Forward cursor must strictly increase: $next vs $after")
        after = next
    }
}

/** Delegates only raw commit primitives so KodexAgentStorage's default fallback paths are exercised. */
private class RawOnlyStorage(private val delegate: KodexAgentStorage) : KodexAgentStorage {
    val workReadRanges: MutableList<LongRange> = mutableListOf()

    override val agentId: AgentId? get() = delegate.agentId
    override suspend fun currentHead(): TimelineHead = delegate.currentHead()
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = delegate.currentMainTrackFrontier()
    override suspend fun countCommitsIn(
        range: LongRange, types: Set<CommitType>, expectedRevertClock: RevertClock?,
    ): Int = delegate.countCommitsIn(range, types, expectedRevertClock)

    override suspend fun getFirstCommitsIn(
        range: LongRange, types: Set<CommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (types == CommitType.WorkCommitTypes) workReadRanges += range
        return delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock)
    }

    override suspend fun getLastCommitsIn(
        range: LongRange, types: Set<CommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (types == CommitType.WorkCommitTypes) workReadRanges += range
        return delegate.getLastCommitsIn(range, types, limit, expectedRevertClock)
    }
}

val historyProjectionTest by testSuite {
    test("all five non-progress IndexEvent.NoSteer subtypes still seal outer WorkGroups") {
        val otherNoSteerAnchors: List<IndexEvent.NoSteer> = listOf(
            IndexEvent.NoSteer.FailureNotice("boom"),
            IndexEvent.NoSteer.CompactionRejected(
                "rejected",
                ManualCompactionResult("cmd-1", ManualCompactionResult.Status.Rejected, "busy"),
            ),
            IndexEvent.NoSteer.SubagentCreated(AgentId(42), "helper", "do work"),
            IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("dev"))),
            IndexEvent.NoSteer.PlanUpdate(
                UpdatePlanArgs("plan", listOf(PlanItemArg("step 1", StepStatus.InProgress))),
            ),
        )
        for ((idx, anchorEvent) in otherNoSteerAnchors.withIndex()) {
            val db = historyStorage()
            var t = 10L
            db.appendFixture(listOf(userMsg("u-$idx")), ts(t))
            t += 5
            val noteIdx = db.appendFixture(listOf(noteCommit("progress-$idx")), ts(t))
            t += 5
            val anchorIdx = db.appendFixture(listOf(anchorEvent), ts(t))
            val head = db.currentHead()
            val view = db.readHistoryWindow(InitialWindow.Latest(64), head)

            assertEquals(anchorIdx, view.openBoundary.sealedThrough)
            assertNull(view.openBoundary.openProgressNote)
            assertNull(view.openBoundary.openProgressNoteSummary)

            val stables = view.items.filterIsInstance<UnitRow.Stable>()
            assertEquals(anchorEvent, stables.first().row.commit)
            assertTrue(stables.none { it.row.commit is IndexEvent.NoSteer.ProgressNote })

            val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
            assertEquals(Span(noteIdx, noteIdx), group.indexRange)
            assertEquals(0, group.itemCount)
            assertEquals(1, group.progressNoteCount)
            assertEquals(anchorIdx, group.anchorIndex)
            assertEquals(5.seconds, group.elapsed)
            assertEquals(5.seconds, stables.first().elapsed)
        }
    }

    test("sealed group with leading work, multiple progress notes and secondary on-demand expand avoids preloading nested work") {
        val raw = historyStorage()
        val db = RawOnlyStorage(raw)
        val userIdx = raw.appendFixture(listOf(userMsg("start")), ts(10))
        val leadIdx = raw.appendFixture(listOf(toolWork("lead-1"), toolWork("lead-2")), ts(12))
        val note1Idx = raw.appendFixture(listOf(noteCommit("step 1", listOf(PlanItemArg("a", StepStatus.InProgress)))), ts(15))
        val w1Idx = raw.appendFixture(listOf(toolWork("n1-a")), ts(18))
        val w2Idx = raw.appendFixture(listOf(toolWork("n1-b")), ts(22))
        val note2Idx = raw.appendFixture(listOf(noteCommit("step 2 (0 work)")), ts(25))
        val note3Idx = raw.appendFixture(listOf(noteCommit("step 3")), ts(27))
        val w3Idx = raw.appendFixture(listOf(toolWork("n3-a")), ts(31))
        val finalIdx = raw.appendFixture(listOf(finalMsg("done")), ts(35))
        val head = raw.currentHead()

        val view = raw.readHistoryWindow(InitialWindow.Latest(64), head)
        assertEquals(finalIdx, view.openBoundary.sealedThrough)
        assertNull(view.openBoundary.openProgressNote)
        assertEquals(3, view.items.size)
        val finalRow = assertIs<UnitRow.Stable>(view.items[0])
        assertEquals(finalIdx, finalRow.row.commitIndex)
        assertEquals(25.seconds, finalRow.turnDuration)
        assertEquals(4.seconds, finalRow.elapsed)

        val group = assertIs<UnitRow.WorkGroup>(view.items[1])
        assertEquals(Span(leadIdx, w3Idx), group.indexRange)
        assertEquals(5, group.itemCount)
        assertEquals(3, group.progressNoteCount)
        assertEquals(finalIdx, group.anchorIndex)
        assertEquals(21.seconds, group.elapsed)

        val userRow = assertIs<UnitRow.Stable>(view.items[2])
        assertEquals(userIdx, userRow.row.commitIndex)

        // Layered outer Group read loads ONLY leading work, never nested work inside notes.
        db.workReadRanges.clear()
        val expanded = assertIs<AgentHistoryResult.Group>(
            db.readHistory(AgentHistoryQuery.Group(head, group.indexRange), head),
        )
        assertEquals(listOf(leadIdx..leadIdx), db.workReadRanges)
        assertEquals(listOf(0, 1), expanded.items.map { it.row.partIndex })
        assertEquals(listOf(2.seconds, Duration.ZERO), expanded.items.map { it.elapsed })
        assertEquals(ts(10), expanded.previousTimestamp)

        assertEquals(3, expanded.progressNotes.size)
        val n1 = expanded.progressNotes[0]
        assertEquals(note1Idx, n1.row.commitIndex)
        assertEquals(Span(w1Idx, w2Idx), n1.workIndexRange)
        assertEquals(2, n1.itemCount)
        assertEquals(7.seconds, n1.elapsed)

        val n2 = expanded.progressNotes[1]
        assertEquals(note2Idx, n2.row.commitIndex)
        assertNull(n2.workIndexRange)
        assertEquals(0, n2.itemCount)
        assertEquals(Duration.ZERO, n2.elapsed)

        val n3 = expanded.progressNotes[2]
        assertEquals(note3Idx, n3.row.commitIndex)
        assertEquals(Span(w3Idx, w3Idx), n3.workIndexRange)
        assertEquals(1, n3.itemCount)
        assertEquals(4.seconds, n3.elapsed)

        // Secondary expand reads ONLY note 1's work span with elapsed anchored to note 1's timestamp.
        val note1Work = assertIs<AgentHistoryResult.Group>(
            raw.readHistory(AgentHistoryQuery.Group(head, checkNotNull(n1.workIndexRange)), head),
        )
        assertTrue(note1Work.progressNotes.isEmpty())
        assertEquals(listOf(w1Idx, w2Idx), note1Work.items.map { it.row.commitIndex })
        assertEquals(listOf(3.seconds, 4.seconds), note1Work.items.map { it.elapsed })
        assertEquals(ts(15), note1Work.previousTimestamp)

        // IndexPage still returns ALL ProgressNotes alongside outer anchors.
        val indexPage = assertIs<AgentHistoryResult.IndexPage>(
            raw.readHistory(AgentHistoryQuery.IndexPage(head, Span(1L, head.headIndex), limit = null), head),
        )
        assertEquals(listOf(userIdx, note1Idx, note2Idx, note3Idx, finalIdx), indexPage.commits.map { it.commitIndex })
    }

    test("cross-page consecutive notes, leading open work and open note produce identical rows in all scan directions") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("turn 1")), ts(10))
        db.appendFixture(listOf(noteCommit("sealed note 1")), ts(12))
        db.appendFixture(listOf(noteCommit("sealed note 2")), ts(14))
        val anchorIdx = db.appendFixture(listOf(finalMsg("reply 1")), ts(16))
        db.appendFixture(listOf(toolWork("open-lead-1")), ts(20))
        db.appendFixture(listOf(toolWork("open-lead-2")), ts(23))
        val openNote1 = db.appendFixture(listOf(noteCommit("open note 1")), ts(25))
        db.appendFixture(listOf(toolWork("n1-work")), ts(28))
        val openNote2 = db.appendFixture(listOf(noteCommit("open note 2 (consecutive)")), ts(30))
        val openNote3 = db.appendFixture(listOf(noteCommit("open note 3 (active)")), ts(32))
        db.appendFixture(listOf(toolWork("active-work-1")), ts(35))
        db.appendFixture(listOf(toolWork("active-work-2")), ts(39))
        val head = db.currentHead()

        val full = db.readHistoryWindow(InitialWindow.Latest(64), head)
        assertEquals(anchorIdx, full.openBoundary.sealedThrough)
        assertEquals(Row(openNote3, 0), full.openBoundary.openProgressNote)
        assertEquals(
            ProgressNoteSummary(Row(openNote3, 0), itemCount = 2, elapsed = 7.seconds),
            full.openBoundary.openProgressNoteSummary,
        )

        val folded = full.items.filterIsInstance<UnitRow.ProgressNote>()
        assertEquals(listOf(openNote2, openNote1), folded.map { it.row.commitIndex })
        assertNull(folded[0].workIndexRange)
        assertEquals(0, folded[0].itemCount)
        assertEquals(1, folded[1].itemCount)
        assertEquals(3.seconds, folded[1].elapsed)

        assertEquals(full.items, db.readAllBackward(head, size = 1))
        assertEquals(full.items, db.readAllBackward(head, size = 2))
        assertEquals(full.items, db.readAllForward(head, size = 1))
        assertEquals(full.items, db.readAllForward(head, size = 2))
    }

    test("multi-part ProgressNote preserves composite Row(commitIndex, partIndex) across open, folded, sealed and Around") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("u")), ts(10))
        val pending = PendingAcpToolCall(toolCallId = "call-todo", title = "update_steps")
        val (_, f1) = db.beginTurn()
        db.addPendingIfAt(f1.revertClock, f1.turnClock, pending, ts(11))
        val note1Index = db.settlePendingIfAt(
            f1.revertClock,
            f1.turnClock,
            pending,
            completed = null,
            timestamp = ts(12),
            trailingCommits = listOf(noteCommit("from settlePending", listOf(PlanItemArg("x", StepStatus.Pending)))),
        )
        val w1Index = db.appendFixture(listOf(toolWork("after-p1")), ts(15))

        // While open, Boundary carries partIndex = 1.
        val openHead = db.currentHead()
        val openView = db.readHistoryWindow(InitialWindow.Latest(64), openHead)
        assertEquals(Row(note1Index, 1), openView.openBoundary.openProgressNote)
        assertEquals(
            ProgressNoteSummary(Row(note1Index, 1), itemCount = 1, elapsed = 3.seconds),
            openView.openBoundary.openProgressNoteSummary,
        )

        // When a newer note arrives, Tail/Newer rewind folds note1 into UnitRow.ProgressNote with partIndex = 1.
        val note2Index = db.appendFixture(listOf(noteCommit("second note")), ts(18))
        val foldedHead = db.currentHead()
        val tailRewind = db.readHistoryWindow(
            WindowQuery.Tail(foldedHead, openHead.headIndex, size = 64, previousOpenProgressNote = Row(note1Index, 1)),
            foldedHead,
        )
        val rewoundNote = tailRewind.items.filterIsInstance<UnitRow.ProgressNote>().single()
        assertEquals(Row(note1Index, 1), Row(rewoundNote.row.commitIndex, rewoundNote.row.partIndex))
        assertEquals(Span(w1Index, w1Index), rewoundNote.workIndexRange)
        assertEquals(1, rewoundNote.itemCount)

        val newerRewind = db.readHistoryWindow(
            WindowQuery.Newer(foldedHead, openHead.headIndex, size = 64, previousOpenProgressNote = Row(note1Index, 1)),
            foldedHead,
        )
        assertEquals(tailRewind.items, newerRewind.items)
        assertEquals(Row(note2Index, 0), newerRewind.openBoundary.openProgressNote)

        // Around on folded-in-open ProgressNote does not duplicate its owned work in newer.
        val aroundFolded = db.readHistoryWindow(
            InitialWindow.Around(foldedHead.revertClock, Target.ByRow(note1Index, 1, exactAnchor = true), olderSize = 8, newerSize = 8),
            foldedHead,
        )
        assertEquals(TargetResolution.Found(Row(note1Index, 1)), aroundFolded.targetResolution)
        assertTrue(aroundFolded.expandedGroups.isEmpty())
        assertTrue(aroundFolded.items.filterIsInstance<UnitRow.Stable>().none { it.row.commitIndex == w1Index })

        // Seal with an outer anchor, then Around hits sealed note1 (partIndex = 1).
        val finalIndex = db.appendFixture(listOf(finalMsg("sealed")), ts(22))
        val sealedHead = db.currentHead()
        val aroundSealed = db.readHistoryWindow(
            InitialWindow.Around(sealedHead.revertClock, Target.ByRow(note1Index, 1, exactAnchor = true), olderSize = 8, newerSize = 8),
            sealedHead,
        )
        assertEquals(TargetResolution.Found(Row(note1Index, 1)), aroundSealed.targetResolution)
        val expanded = aroundSealed.expandedGroups.single()
        assertEquals(finalIndex, expanded.anchorIndex)
        assertTrue(expanded.expandedProgressNotes.isEmpty())
        val foundInGroup = expanded.group.progressNotes.first { it.row.commitIndex == note1Index }
        assertEquals(1, foundInGroup.row.partIndex)
        assertEquals(Span(w1Index, w1Index), foundInGroup.workIndexRange)
    }

    test("Around hitting a sealed 0-work ProgressNote expands outer WorkGroup without scanning WorkCommitTypes") {
        val raw = historyStorage()
        val probe = RawOnlyStorage(raw)
        raw.appendFixture(listOf(userMsg("u")), ts(10))
        val noteIdx = raw.appendFixture(listOf(noteCommit("note only")), ts(12))
        val anchorIdx = raw.appendFixture(listOf(finalMsg("done")), ts(15))
        val head = raw.currentHead()

        probe.workReadRanges.clear()
        val view = probe.readHistoryWindow(
            InitialWindow.Around(head.revertClock, Target.ByRow(noteIdx, 0, exactAnchor = true), olderSize = 4, newerSize = 4),
            head,
        )
        assertEquals(TargetResolution.Found(Row(noteIdx, 0)), view.targetResolution)
        assertTrue(probe.workReadRanges.isEmpty(), "Expected no WorkCommitTypes scan for 0-work note group: ${probe.workReadRanges}")
        val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(0, group.itemCount)
        assertEquals(1, group.progressNoteCount)
        assertEquals(anchorIdx, group.anchorIndex)
        val expanded = view.expandedGroups.single()
        assertEquals(anchorIdx, expanded.anchorIndex)
        assertTrue(expanded.group.items.isEmpty())
        assertEquals(listOf(noteIdx), expanded.group.progressNotes.map { it.row.commitIndex })
    }

    test("expandCallIds penetrates sealed ProgressNote level without preloading unrelated notes") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("u")), ts(10))
        val beforeTailHead = db.currentHead()
        db.appendFixture(listOf(acpToolWork("lead-call")), ts(11))
        val note1Idx = db.appendFixture(listOf(noteCommit("n1")), ts(12))
        val targetWorkIdx = db.appendFixture(listOf(acpToolWork("nested-call")), ts(14))
        db.appendFixture(listOf(noteCommit("n2")), ts(16))
        db.appendFixture(listOf(acpToolWork("other-call")), ts(18))
        val finalIdx = db.appendFixture(listOf(finalMsg("done")), ts(20))
        val head = db.currentHead()

        val tail = db.readHistoryWindow(
            WindowQuery.Tail(head, beforeTailHead.headIndex, size = 64, expandCallIds = listOf("nested-call")),
            head,
        )
        val expanded = tail.expandedGroups.single()
        assertEquals(finalIdx, expanded.anchorIndex)
        assertEquals(1, expanded.group.items.size)
        assertEquals(2, expanded.group.progressNotes.size)
        val expandedNote = expanded.expandedProgressNotes.single()
        assertEquals(Row(note1Idx, 0), expandedNote.row)
        assertEquals(listOf(targetWorkIdx), expandedNote.items.map { it.row.commitIndex })
        assertEquals(listOf(2.seconds), expandedNote.items.map { it.elapsed })
    }

    test("KodexAgentStorage default fallback skips more than PageSize consecutive ProgressNotes without truncation") {
        val raw = historyStorage()
        val fallback = RawOnlyStorage(raw)
        val anchorIdx = raw.appendFixture(listOf(userMsg("anchor")), ts(10))
        val noteCount = HistoryPaging.PageSize + 10
        for (i in 1..noteCount) {
            raw.appendFixture(listOf(noteCommit("note-$i")), ts(10L + i))
        }
        val finalIdx = raw.appendFixture(listOf(finalMsg("end")), ts(1000))
        val head = raw.currentHead()

        // Limit = 1 backward before finalIdx must skip all 74 ProgressNotes and return anchorIdx.
        assertEquals(
            raw.getLastHistoryCommitsIn(1L until finalIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock),
            fallback.getLastHistoryCommitsIn(1L until finalIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock),
        )
        assertEquals(
            listOf(anchorIdx),
            fallback.getLastHistoryCommitsIn(1L until finalIdx, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        // Limit = 1 forward after anchorIdx must skip all 74 ProgressNotes and return finalIdx.
        assertEquals(
            listOf(finalIdx),
            fallback.getFirstHistoryCommitsIn((anchorIdx + 1)..head.headIndex, HistoryProjectionScope.OuterAnchors, limit = 1, head.revertClock)
                .map { it.commitIndex },
        )
        assertEquals(
            raw.summarizeWorkIntervals(listOf(WorkIntervalRange(anchorIdx + 1, finalIdx))),
            fallback.summarizeWorkIntervals(listOf(WorkIntervalRange(anchorIdx + 1, finalIdx))),
        )
        assertEquals(
            raw.readHistoryWindow(InitialWindow.Latest(64), head),
            fallback.readHistoryWindow(InitialWindow.Latest(64), head),
        )
    }

    test("updated AgentHistory contract types round-trip through JSON serialization") {
        val head = TimelineHead(RevertClock(2), 12)
        val noteRow = IndexedAgentCommit(5, noteCommit("working", listOf(PlanItemArg("check", StepStatus.Completed))), ts(15), partIndex = 1)
        val workRow = IndexedAgentCommit(6, toolWork("c1"), ts(18), partIndex = 0)
        val noteUnit = UnitRow.ProgressNote(noteRow, Span(6, 6), itemCount = 1, elapsed = 3.seconds)
        val workGroup = UnitRow.WorkGroup(Span(5, 6), itemCount = 1, elapsed = 8.seconds, anchorIndex = 7, progressNoteCount = 1)
        val groupResult = AgentHistoryResult.Group(head, listOf(WorkItem(workRow, 3.seconds)), ts(12), listOf(noteUnit))
        val view = WindowView(
            items = listOf(workGroup, noteUnit),
            scannedRange = Span(1, 12),
            older = PageContinuation.Exhausted,
            newer = PageContinuation.Exhausted,
            openBoundary = Boundary(
                sealedThrough = 7,
                openProgressNote = Row(10, 1),
                openProgressNoteSummary = ProgressNoteSummary(Row(10, 1), 2, 4.seconds),
            ),
            targetResolution = TargetResolution.Found(Row(5, 1)),
            subagentCreations = emptyList(),
            expandedGroups = listOf(ExpandedGroup(7, groupResult, listOf(ExpandedProgressNote(Row(5, 1), listOf(WorkItem(workRow, 3.seconds)))))),
        )
        val result: AgentHistoryResult = AgentHistoryResult.Window(head, view, lastStreamInvalidatingIndex = 11)
        val decodedResult = OpenAiJsonCodec.decodeFromString(
            AgentHistoryResult.serializer(),
            OpenAiJsonCodec.encodeToString(AgentHistoryResult.serializer(), result),
        )
        assertEquals(result, decodedResult)

        val query: AgentHistoryQuery = AgentHistoryQuery.Window(
            WindowQuery.Tail(head, newestLoaded = 10, size = 32, expandCallIds = listOf("c1"), previousOpenProgressNote = Row(10, 1)),
        )
        val decodedQuery = OpenAiJsonCodec.decodeFromString(
            AgentHistoryQuery.serializer(),
            OpenAiJsonCodec.encodeToString(AgentHistoryQuery.serializer(), query),
        )
        assertEquals(query, decodedQuery)

        val summary = WorkIntervalSummary(firstIndex = 5, lastIndex = 6, itemCount = 1, lastCreatedAt = ts(18), progressNoteCount = 2)
        val decodedSummary = OpenAiJsonCodec.decodeFromString(
            WorkIntervalSummary.serializer(),
            OpenAiJsonCodec.encodeToString(WorkIntervalSummary.serializer(), summary),
        )
        assertEquals(summary, decodedSummary)
    }
}
