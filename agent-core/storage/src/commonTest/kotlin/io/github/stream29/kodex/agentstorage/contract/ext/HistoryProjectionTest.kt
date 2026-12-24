package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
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

private fun commentaryMsg(text: String): AssistantMessage.Commentary =
    AssistantMessage.Commentary(listOf(ContentItem.OutputText(text)))

private fun reasoningWork(text: String): StableReasoning =
    StableReasoning(
        ResponseItem.Reasoning(
            summary = listOf(ReasoningItemReasoningSummary.SummaryText(text)),
        ),
    )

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

private fun noteCommit(message: String): IndexEvent.NoSteer.ProgressNote =
    IndexEvent.NoSteer.ProgressNote(message = message)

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
    ): List<IndexedAgentCommit> = delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock)

    override suspend fun getLastCommitsIn(
        range: LongRange, types: Set<CommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getLastCommitsIn(range, types, limit, expectedRevertClock)

    // WorkSpan summaries and WorkItems now have the same coarse types; observe the requested scope.
    override suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (scope == HistoryProjectionScope.WorkItems) workReadRanges += span.firstInclusive.commitIndex..span.lastInclusive.commitIndex
        return super.getFirstHistoryCommitsIn(span, scope, limit, expectedRevertClock)
    }

    override suspend fun getLastHistoryCommitsIn(
        span: PositionSpan, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (scope == HistoryProjectionScope.WorkItems) workReadRanges += span.firstInclusive.commitIndex..span.lastInclusive.commitIndex
        return super.getLastHistoryCommitsIn(span, scope, limit, expectedRevertClock)
    }
}

/** Counts summarizeWorkIntervals batches, pending queries, and bounded work reads. */
private class CountingHistoryStorage(private val delegate: KodexAgentStorage) : KodexAgentStorage {
    var summarizeCalls: Int = 0
    val summarizeBatchSizes: MutableList<Int> = mutableListOf()
    var pendingQueries: Int = 0
    var workItemsReadTotal: Int = 0
    var maxWorkReadLimit: Int = 0

    fun resetCounts() {
        summarizeCalls = 0
        summarizeBatchSizes.clear()
        pendingQueries = 0
        workItemsReadTotal = 0
        maxWorkReadLimit = 0
    }

    override val agentId: AgentId? get() = delegate.agentId
    override suspend fun currentHead(): TimelineHead = delegate.currentHead()
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = delegate.currentMainTrackFrontier()
    override suspend fun countCommitsIn(
        range: LongRange, types: Set<CommitType>, expectedRevertClock: RevertClock?,
    ): Int = delegate.countCommitsIn(range, types, expectedRevertClock)

    override suspend fun getFirstCommitsIn(
        range: LongRange, types: Set<CommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (CommitType.SnapshotPendingTools in types) pendingQueries++
        return delegate.getFirstCommitsIn(range, types, limit, expectedRevertClock)
    }

    override suspend fun getLastCommitsIn(
        range: LongRange, types: Set<CommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (CommitType.SnapshotPendingTools in types) pendingQueries++
        return delegate.getLastCommitsIn(range, types, limit, expectedRevertClock)
    }

    override suspend fun getFirstHistoryCommitsIn(
        range: LongRange, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getFirstHistoryCommitsIn(range, scope, limit, expectedRevertClock).also {
        if (scope == HistoryProjectionScope.WorkItems) {
            workItemsReadTotal += it.size
            maxWorkReadLimit = maxOf(maxWorkReadLimit, limit)
        }
    }

    override suspend fun getLastHistoryCommitsIn(
        range: LongRange, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getLastHistoryCommitsIn(range, scope, limit, expectedRevertClock).also {
        if (scope == HistoryProjectionScope.WorkItems) {
            workItemsReadTotal += it.size
            maxWorkReadLimit = maxOf(maxWorkReadLimit, limit)
        }
    }

    override suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getFirstHistoryCommitsIn(span, scope, limit, expectedRevertClock).also {
        if (scope == HistoryProjectionScope.WorkItems) {
            workItemsReadTotal += it.size
            maxWorkReadLimit = maxOf(maxWorkReadLimit, limit)
        }
    }

    override suspend fun getLastHistoryCommitsIn(
        span: PositionSpan, scope: HistoryProjectionScope, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = delegate.getLastHistoryCommitsIn(span, scope, limit, expectedRevertClock).also {
        if (scope == HistoryProjectionScope.WorkItems) {
            workItemsReadTotal += it.size
            maxWorkReadLimit = maxOf(maxWorkReadLimit, limit)
        }
    }

    override suspend fun summarizeWorkIntervals(
        ranges: List<PositionSpan>, expectedRevertClock: RevertClock?,
    ): List<WorkIntervalSummary> {
        summarizeCalls++
        summarizeBatchSizes += ranges.size
        return delegate.summarizeWorkIntervals(ranges, expectedRevertClock)
    }
}

val historyProjectionTest by testSuite {
    test("ordinary non-progress IndexEvent.NoSteer subtypes still seal outer WorkGroups") {
        val otherNoSteerAnchors: List<IndexEvent.NoSteer> = listOf(
            IndexEvent.NoSteer.FailureNotice("boom"),
            IndexEvent.NoSteer.CompactionRejected(
                "rejected",
                ManualCompactionResult("cmd-1", ManualCompactionResult.Status.Rejected, "busy"),
            ),
            IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("dev"))),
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

            assertEquals(HistoryPosition(anchorIdx, 0), view.openBoundary.sealedThrough)

            val stables = view.items.filterIsInstance<UnitRow.Stable>()
            assertEquals(anchorEvent, stables.first().row.commit)
            assertTrue(stables.none { it.row.commit is IndexEvent.NoSteer.ProgressNote })

            val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
            assertEquals(PositionSpan(HistoryPosition(noteIdx, 0), HistoryPosition(noteIdx, 0)), group.positionRange)
            assertEquals(0, group.itemCount)
            assertEquals(1, group.progressNoteCount)
            assertEquals(HistoryPosition(anchorIdx, 0), group.anchorPosition)
            assertEquals(5.seconds, group.elapsed)
            assertEquals(5.seconds, stables.first().elapsed)
        }
    }

    test("anchor, note and work partition preserves the indexed subagent rows without making them boundaries") {
        val child = AgentId(42)
        val anchors = listOf(
            userMsg("from child").copy(authorAgentId = child),
            StableAgentMessage("a", "b", listOf(AgentMessageInputContent.InputText("message"))),
            IndexEvent.NoSteer.ProgressNote("notice", systemNotice = true),
        )
        val notes = listOf(noteCommit("note"))
        val events = listOf<AgentCommit>(
            IndexEvent.NoSteer.SubagentCreated(child),
            StableSubagentCompletedEvent(child),
            StableSubagentAskEvent(child, AskId(1), RevertClock(0)),
        )
        val work = events + toolWork("t")
        for (row in anchors + notes + work) {
            assertEquals(row in anchors, HistoryProjectionScope.OuterAnchors.matches(row))
            assertEquals(row in notes, HistoryProjectionScope.ProgressNotes.matches(row))
            assertEquals(row in work, HistoryProjectionScope.WorkItems.matches(row))
            assertEquals(row in work || row in notes, HistoryProjectionScope.WorkSpan.matches(row))
            assertEquals(row in anchors || row in notes, HistoryProjectionScope.HistoryBoundaries.matches(row))
        }
    }

    test("multipart subagent work has one ordered owner and exact row after revealing only its ancestors") {
        val child = AgentId(42)
        val created = IndexEvent.NoSteer.SubagentCreated(child, "helper", "work")
        val ask = StableSubagentAskEvent(child, AskId(1), RevertClock(0))
        val completed = StableSubagentCompletedEvent(child)
        for (sealed in listOf(false, true)) for (nested in listOf(false, true)) {
            val db = historyStorage()
            db.appendFixture(listOf(userMsg("start")), ts(10))
            val first = db.appendFixture(listOf(created), ts(12))
            val batch = db.appendFixture(buildList {
                add(toolWork("t"))
                add(ask)
                add(completed)
                if (nested) {
                    add(noteCommit("covers four actions"))
                    add(noteCommit("empty"))
                }
                if (sealed) {
                    add(commentaryMsg("seal"))
                    add(finalMsg("end"))
                }
            }, ts(15))
            val head = db.currentHead()
            val actions = listOf(Row(first, 0), Row(batch, 0), Row(batch, 1), Row(batch, 2))
            val anchor = if (sealed) HistoryPosition(batch, if (nested) 5 else 3) else null
            val note = if (nested) Row(batch, 3) else null
            val expectedSummary = WorkIntervalSummary(
                HistoryPosition(first, 0), HistoryPosition(batch, if (nested) 4 else 2),
                itemCount = 4, lastCreatedAt = ts(15), progressNoteCount = if (nested) 2 else 0,
            )
            val range = PositionSpan.ofCommits(first, batch)
            for (source in listOf(db, RawOnlyStorage(db))) {
                assertEquals(listOf(expectedSummary), source.summarizeWorkIntervals(listOf(range), head.revertClock))
            }
            val full = db.readHistoryWindow(InitialWindow.Latest(16), head)
            assertEquals(full.items, db.readAllBackward(head, 1))
            assertEquals(full.items, db.readAllForward(head, 1))
            if (sealed) {
                val group = full.items.filterIsInstance<UnitRow.WorkGroup>().single()
                assertEquals(anchor, group.anchorPosition)
                assertEquals(4, group.itemCount)
                assertEquals(5.seconds, group.elapsed)
            } else {
                val group = assertNotNull(full.openBoundary.openWorkGroupSummary)
                assertEquals(4, group.itemCount)
                assertEquals(5.seconds, group.elapsed)
            }
            val targets = listOf(
                Target.ByRow(first, 0, true) to actions[0],
                Target.ByRow(batch, 1, true) to actions[2],
                Target.ByRow(batch, 2, true) to actions[3],
                Target.ByChild(child, ChildKind.Creation, null, true) to actions[0],
                Target.ByChild(child, ChildKind.Completion, null, true) to actions[3],
            )
            for ((target, key) in targets) {
                val view = db.readHistoryWindow(InitialWindow.Around(head.revertClock, target, 2, 1), head)
                assertEquals(TargetResolution.Found(key), view.targetResolution)
                assertEquals(listOfNotNull(anchor), view.expandedGroups.map { it.anchorPosition })
                val group = view.expandedGroups.singleOrNull()
                val expanded = view.expandedProgressNotes + group?.expandedProgressNotes.orEmpty()
                assertEquals(listOfNotNull(note), expanded.map { it.row })
                if (nested) {
                    val notes = group?.group?.progressNotes ?: view.items.filterIsInstance<UnitRow.ProgressNote>().asReversed()
                    assertEquals(listOf(4, 0), notes.map { it.itemCount })
                    assertEquals(listOf(5.seconds, Duration.ZERO), notes.map { it.elapsed })
                }
                val expandedWork = expanded.flatMap { it.items } + group?.group?.items.orEmpty()
                val visibleWork = expandedWork.map { it.row.key to it.elapsed } +
                    view.items.filterIsInstance<UnitRow.Stable>().asReversed().filter { it.row.commitIndex in first..batch && !sealed }
                        .map { it.row.key to it.elapsed }
                assertEquals(actions, visibleWork.map { it.first })
                assertEquals(listOf(2.seconds, 3.seconds, Duration.ZERO, Duration.ZERO), visibleWork.map { it.second })
            }
        }
    }

    test("systemNotice ProgressNote acts as OuterAnchor, seals prior retained work, and never swallows prior work") {
        val db = historyStorage()
        val u1 = db.appendFixture(listOf(userMsg("prompt")), ts(10))
        val w1 = db.appendFixture(listOf(toolWork("retained-1")), ts(12))
        val w2 = db.appendFixture(listOf(toolWork("retained-2")), ts(15))
        val revertNotice = db.appendFixture(
            listOf(IndexEvent.NoSteer.ProgressNote("History reverted.", systemNotice = true)),
            ts(20),
        )
        val afterWork = db.appendFixture(listOf(toolWork("after-revert")), ts(24))
        val head = db.currentHead()

        val view = db.readHistoryWindow(InitialWindow.Latest(64), head)
        assertEquals(HistoryPosition(revertNotice, 0), view.openBoundary.sealedThrough)
        // Newest-first: afterWork (open), "History reverted." (OuterAnchor Stable), WorkGroup(w1..w2 -> revertNotice), u1.
        assertEquals(4, view.items.size)
        assertEquals(HistoryPosition(afterWork, 0), assertIs<UnitRow.Stable>(view.items[0]).row.position)
        val noticeRow = assertIs<UnitRow.Stable>(view.items[1])
        assertEquals(HistoryPosition(revertNotice, 0), noticeRow.row.position)
        assertTrue(assertIs<IndexEvent.NoSteer.ProgressNote>(noticeRow.row.commit).systemNotice)
        val sealedGroup = assertIs<UnitRow.WorkGroup>(view.items[2])
        assertEquals(PositionSpan(HistoryPosition(w1, 0), HistoryPosition(w2, 0)), sealedGroup.positionRange)
        assertEquals(2, sealedGroup.itemCount)
        assertEquals(0, sealedGroup.progressNoteCount)
        assertEquals(HistoryPosition(revertNotice, 0), sealedGroup.anchorPosition)
        assertEquals(HistoryPosition(u1, 0), assertIs<UnitRow.Stable>(view.items[3]).row.position)
        assertTrue(view.items.none { it is UnitRow.ProgressNote })
        assertEquals(view.items, db.readAllBackward(head, size = 1))
        assertEquals(view.items, db.readAllForward(head, size = 1))
    }

    test("sealed group with forward-folded progress notes, trailing work, and secondary on-demand expand avoids preloading nested work") {
        val raw = historyStorage()
        val db = RawOnlyStorage(raw)
        val userIdx = raw.appendFixture(listOf(userMsg("start")), ts(10))
        val w1Idx = raw.appendFixture(listOf(toolWork("n1-a"), toolWork("n1-b")), ts(12))
        val note1Idx = raw.appendFixture(listOf(noteCommit("step 1")), ts(15))
        val note2Idx = raw.appendFixture(listOf(noteCommit("step 2 (0 work)")), ts(18))
        val w2Idx = raw.appendFixture(listOf(toolWork("n3-a")), ts(21))
        val w3Idx = raw.appendFixture(listOf(toolWork("n3-b")), ts(24))
        val note3Idx = raw.appendFixture(listOf(noteCommit("step 3")), ts(27))
        val trailIdx = raw.appendFixture(listOf(toolWork("trail-1")), ts(31))
        val finalIdx = raw.appendFixture(listOf(finalMsg("done")), ts(35))
        val head = raw.currentHead()

        val view = raw.readHistoryWindow(InitialWindow.Latest(64), head)
        assertEquals(HistoryPosition(finalIdx, 0), view.openBoundary.sealedThrough)
        assertEquals(3, view.items.size)
        val finalRow = assertIs<UnitRow.Stable>(view.items[0])
        assertEquals(finalIdx, finalRow.row.commitIndex)
        assertEquals(25.seconds, finalRow.turnDuration)
        assertEquals(4.seconds, finalRow.elapsed)

        val group = assertIs<UnitRow.WorkGroup>(view.items[1])
        assertEquals(PositionSpan(HistoryPosition(w1Idx, 0), HistoryPosition(trailIdx, 0)), group.positionRange)
        assertEquals(5, group.itemCount)
        assertEquals(3, group.progressNoteCount)
        assertEquals(HistoryPosition(finalIdx, 0), group.anchorPosition)
        assertEquals(21.seconds, group.elapsed)

        val userRow = assertIs<UnitRow.Stable>(view.items[2])
        assertEquals(userIdx, userRow.row.commitIndex)

        // Layered outer Group read scans ONLY positions strictly after the last note (starting at (note3Idx, partIndex+1)
        // so same-commit trailing work isn't missed) and never touches nested work inside notes (w1Idx..w3Idx).
        db.workReadRanges.clear()
        val expanded = assertIs<AgentHistoryResult.Group>(
            db.readHistory(AgentHistoryQuery.Group(head, group.positionRange), head),
        )
        assertEquals(listOf(note3Idx..trailIdx), db.workReadRanges)
        assertEquals(listOf(trailIdx), expanded.items.map { it.row.commitIndex })
        assertEquals(listOf(4.seconds), expanded.items.map { it.elapsed })
        assertEquals(ts(27), expanded.previousTimestamp)

        assertEquals(3, expanded.progressNotes.size)
        val n1 = expanded.progressNotes[0]
        assertEquals(note1Idx, n1.row.commitIndex)
        assertEquals(PositionSpan(HistoryPosition(w1Idx, 0), HistoryPosition(w1Idx, 1)), n1.workPositionRange)
        assertEquals(2, n1.itemCount)
        assertEquals(5.seconds, n1.elapsed)

        val n2 = expanded.progressNotes[1]
        assertEquals(note2Idx, n2.row.commitIndex)
        assertNull(n2.workPositionRange)
        assertEquals(0, n2.itemCount)
        assertEquals(Duration.ZERO, n2.elapsed)

        val n3 = expanded.progressNotes[2]
        assertEquals(note3Idx, n3.row.commitIndex)
        assertEquals(PositionSpan(HistoryPosition(w2Idx, 0), HistoryPosition(w3Idx, 0)), n3.workPositionRange)
        assertEquals(2, n3.itemCount)
        assertEquals(9.seconds, n3.elapsed)

        // Secondary expand reads ONLY note 3's work span with elapsed anchored to note 2's timestamp (left boundary).
        val note3Work = assertIs<AgentHistoryResult.Group>(
            raw.readHistory(AgentHistoryQuery.Group(head, checkNotNull(n3.workPositionRange)), head),
        )
        assertTrue(note3Work.progressNotes.isEmpty())
        assertEquals(listOf(w2Idx, w3Idx), note3Work.items.map { it.row.commitIndex })
        assertEquals(listOf(3.seconds, 3.seconds), note3Work.items.map { it.elapsed })
        assertEquals(ts(18), note3Work.previousTimestamp)

        // IndexPage still returns ALL ProgressNotes alongside outer anchors.
        val indexPage = assertIs<AgentHistoryResult.IndexPage>(
            raw.readHistory(AgentHistoryQuery.IndexPage(head, Span(1L, head.headIndex), limit = null), head),
        )
        assertEquals(listOf(userIdx, note1Idx, note2Idx, note3Idx, finalIdx), indexPage.commits.map { it.commitIndex })
    }

    test("cross-page consecutive forward-folded notes and trailing open work produce identical rows in all scan directions") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("turn 1")), ts(10))
        db.appendFixture(listOf(noteCommit("sealed note 1")), ts(12))
        db.appendFixture(listOf(noteCommit("sealed note 2")), ts(14))
        val anchorIdx = db.appendFixture(listOf(finalMsg("reply 1")), ts(16))
        val openW1 = db.appendFixture(listOf(toolWork("open-w1")), ts(20))
        val openW2 = db.appendFixture(listOf(toolWork("open-w2")), ts(23))
        val openNote1 = db.appendFixture(listOf(noteCommit("open note 1")), ts(25))
        val openW3 = db.appendFixture(listOf(toolWork("open-w3")), ts(28))
        val openNote2 = db.appendFixture(listOf(noteCommit("open note 2")), ts(30))
        val openNote3 = db.appendFixture(listOf(noteCommit("open note 3 (0 work)")), ts(32))
        val trail1 = db.appendFixture(listOf(toolWork("trail-work-1")), ts(35))
        val trail2 = db.appendFixture(listOf(toolWork("trail-work-2")), ts(39))
        val head = db.currentHead()

        val full = db.readHistoryWindow(InitialWindow.Latest(64), head)
        assertEquals(HistoryPosition(anchorIdx, 0), full.openBoundary.sealedThrough)

        val folded = full.items.filterIsInstance<UnitRow.ProgressNote>()
        assertEquals(listOf(openNote3, openNote2, openNote1), folded.map { it.row.commitIndex })
        // openNote3: 0 work after openNote2.
        assertNull(folded[0].workPositionRange)
        assertEquals(0, folded[0].itemCount)
        assertEquals(Duration.ZERO, folded[0].elapsed)
        // openNote2: folds openW3, elapsed from openNote1 (25 -> 30 = 5s).
        assertEquals(PositionSpan(HistoryPosition(openW3, 0), HistoryPosition(openW3, 0)), folded[1].workPositionRange)
        assertEquals(1, folded[1].itemCount)
        assertEquals(5.seconds, folded[1].elapsed)
        // openNote1: folds openW1..openW2, elapsed from anchor (16 -> 25 = 9s).
        assertEquals(PositionSpan(HistoryPosition(openW1, 0), HistoryPosition(openW2, 0)), folded[2].workPositionRange)
        assertEquals(2, folded[2].itemCount)
        assertEquals(9.seconds, folded[2].elapsed)

        // Trailing open work items after openNote3 stay flat with elapsed anchored to openNote3 (32 -> 35 -> 39).
        val trailingStables = full.items.take(2).map { assertIs<UnitRow.Stable>(it) }
        assertEquals(listOf(trail2, trail1), trailingStables.map { it.row.commitIndex })
        assertEquals(listOf(4.seconds, 3.seconds), trailingStables.map { it.elapsed })

        assertEquals(full.items, db.readAllBackward(head, size = 1))
        assertEquals(full.items, db.readAllBackward(head, size = 2))
        assertEquals(full.items, db.readAllForward(head, size = 1))
        assertEquals(full.items, db.readAllForward(head, size = 2))
    }

    test("multi-part ProgressNote preserves composite Row(commitIndex, partIndex) across open, tail-fold, sealed and Around") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("u")), ts(10))
        val w1Index = db.appendFixture(listOf(toolWork("before-p1")), ts(11))
        val pending = PendingAcpToolCall(toolCallId = "call-todo", title = "update_steps")
        val (_, f1) = db.beginTurn()
        db.addPendingIfAt(f1.revertClock, f1.turnClock, pending, ts(11))
        val beforeNoteHead = db.currentHead()
        val note1Index = db.settlePendingIfAt(
            f1.revertClock,
            f1.turnClock,
            pending,
            completed = null,
            timestamp = ts(12),
            trailingCommits = listOf(noteCommit("from settlePending")),
        )
        val openHead = db.currentHead()

        // Immediately upon commit, note1 (partIndex = 1) is an immutable UnitRow.ProgressNote folding w1Index.
        val openView = db.readHistoryWindow(InitialWindow.Latest(64), openHead)
        val foldedNote = openView.items.filterIsInstance<UnitRow.ProgressNote>().single()
        assertEquals(Row(note1Index, 1), Row(foldedNote.row.commitIndex, foldedNote.row.partIndex))
        assertEquals(PositionSpan(HistoryPosition(w1Index, 0), HistoryPosition(w1Index, 0)), foldedNote.workPositionRange)
        assertEquals(1, foldedNote.itemCount)
        assertEquals(2.seconds, foldedNote.elapsed)

        // Tail/Newer after w1Index returns note1 directly without any rewind or extra boundary lookup.
        val tail = db.readHistoryWindow(WindowQuery.Tail(openHead, beforeNoteHead.headIndex, size = 64), openHead)
        val newer = db.readHistoryWindow(WindowQuery.Newer(openHead, beforeNoteHead.headIndex, size = 64), openHead)
        assertEquals(tail.items, newer.items)
        assertEquals(listOf(foldedNote), tail.items)

        // Around on open ProgressNote does not duplicate its folded work in older or newer.
        val aroundOpen = db.readHistoryWindow(
            InitialWindow.Around(openHead.revertClock, Target.ByRow(note1Index, 1, exactAnchor = true), olderSize = 8, newerSize = 8),
            openHead,
        )
        assertEquals(TargetResolution.Found(Row(note1Index, 1)), aroundOpen.targetResolution)
        assertTrue(aroundOpen.expandedGroups.isEmpty())
        assertTrue(aroundOpen.items.filterIsInstance<UnitRow.Stable>().none { it.row.commitIndex == w1Index })

        // Seal with an outer anchor, then Around hits sealed note1 (partIndex = 1).
        val finalIndex = db.appendFixture(listOf(finalMsg("sealed")), ts(22))
        val sealedHead = db.currentHead()
        val aroundSealed = db.readHistoryWindow(
            InitialWindow.Around(sealedHead.revertClock, Target.ByRow(note1Index, 1, exactAnchor = true), olderSize = 8, newerSize = 8),
            sealedHead,
        )
        assertEquals(TargetResolution.Found(Row(note1Index, 1)), aroundSealed.targetResolution)
        val expanded = aroundSealed.expandedGroups.single()
        assertEquals(HistoryPosition(finalIndex, 0), expanded.anchorPosition)
        assertTrue(expanded.expandedProgressNotes.isEmpty())
        val foundInGroup = expanded.group.progressNotes.first { it.row.commitIndex == note1Index }
        assertEquals(1, foundInGroup.row.partIndex)
        assertEquals(PositionSpan(HistoryPosition(w1Index, 0), HistoryPosition(w1Index, 0)), foundInGroup.workPositionRange)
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
        assertTrue(
            probe.workReadRanges.none { noteIdx in it },
            "Expected no WorkCommitTypes scan over 0-work note group ($noteIdx): ${probe.workReadRanges}",
        )
        val group = view.items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(0, group.itemCount)
        assertEquals(1, group.progressNoteCount)
        assertEquals(HistoryPosition(anchorIdx, 0), group.anchorPosition)
        val expanded = view.expandedGroups.single()
        assertEquals(HistoryPosition(anchorIdx, 0), expanded.anchorPosition)
        assertTrue(expanded.group.items.isEmpty())
        assertEquals(listOf(noteIdx), expanded.group.progressNotes.map { it.row.commitIndex })
        probe.workReadRanges.clear()
        val direct = assertIs<AgentHistoryResult.Group>(
            probe.readHistory(AgentHistoryQuery.Group(head, group.positionRange), head),
        )
        assertTrue(direct.items.isEmpty())
        assertTrue(probe.workReadRanges.isEmpty(), "Expected no WorkCommitTypes scan on direct 0-work Group read: ${probe.workReadRanges}")
    }

    test("expandCallIds penetrates sealed and open ProgressNote levels with prevBoundaryTime elapsed without preloading unrelated notes") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("u")), ts(10))
        val beforeTailHead = db.currentHead()
        val targetWorkIdx = db.appendFixture(listOf(acpToolWork("nested-call")), ts(12))
        val note1Idx = db.appendFixture(listOf(noteCommit("n1")), ts(14))
        db.appendFixture(listOf(acpToolWork("other-call")), ts(16))
        db.appendFixture(listOf(noteCommit("n2")), ts(18))
        db.appendFixture(listOf(acpToolWork("trail-call")), ts(19))
        val openHead = db.currentHead()

        // Open-region Tail populates WindowView.expandedProgressNotes for top-level UnitRow.ProgressNote.
        val openTail = db.readHistoryWindow(
            WindowQuery.Tail(openHead, beforeTailHead.headIndex, size = 64, expandCallIds = listOf("nested-call")),
            openHead,
        )
        assertTrue(openTail.expandedGroups.isEmpty())
        val openExpandedNote = openTail.expandedProgressNotes.single()
        assertEquals(Row(note1Idx, 0), openExpandedNote.row)
        assertEquals(listOf(targetWorkIdx), openExpandedNote.items.map { it.row.commitIndex })
        assertEquals(listOf(2.seconds), openExpandedNote.items.map { it.elapsed })

        val finalIdx = db.appendFixture(listOf(finalMsg("done")), ts(20))
        val head = db.currentHead()

        val tail = db.readHistoryWindow(
            WindowQuery.Tail(head, beforeTailHead.headIndex, size = 64, expandCallIds = listOf("nested-call")),
            head,
        )
        val expanded = tail.expandedGroups.single()
        assertEquals(HistoryPosition(finalIdx, 0), expanded.anchorPosition)
        assertEquals(1, expanded.group.items.size)
        assertEquals(2, expanded.group.progressNotes.size)
        val expandedNote = expanded.expandedProgressNotes.single()
        assertEquals(Row(note1Idx, 0), expandedNote.row)
        assertEquals(listOf(targetWorkIdx), expandedNote.items.map { it.row.commitIndex })
        assertEquals(listOf(2.seconds), expandedNote.items.map { it.elapsed })
    }

    test("sealed expansion selects complete disjoint note intervals in position order with independent time origins") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("start")), ts(10))
        db.appendFixture(listOf(toolWork("skip"), noteCommit("unselected")), ts(11))
        db.appendFixture(listOf(noteCommit("empty")), ts(13))
        val other = db.appendFixture(listOf(toolWork("other")), ts(15))
        val hit = db.appendFixture(listOf(acpToolWork("first")), ts(18))
        val firstNote = db.appendFixture(listOf(noteCommit("first")), ts(20))
        val batch = db.appendFixture(
            listOf(IndexEvent.NoSteer.SubagentCreated(AgentId(42)), toolWork("second"), noteCommit("second"), toolWork("tail")),
            ts(25),
        )
        val anchor = HistoryPosition(db.appendFixture(listOf(finalMsg("done")), ts(26)), 0)
        val head = db.currentHead()
        val view = db.readHistoryWindow(
            WindowQuery.Tail(head, 0L, size = 16, expandCallIds = listOf("second", "first")), head,
        )
        val target = Row(batch, 2)
        val first = Row(firstNote, 0) to listOf(HistoryPosition(other, 0) to 2.seconds, HistoryPosition(hit, 0) to 3.seconds)
        val second = target to listOf(HistoryPosition(batch, 0) to 5.seconds, HistoryPosition(batch, 1) to Duration.ZERO)

        val byCall = view.expandedGroups.single()
        val mixed = db.expandedGroups(head, view.items, listOf("first"), anchor, target).single()
        val byTarget = db.expandedGroups(head, view.items, listOf("absent"), anchor, target).single()
        for ((expanded, expected) in listOf(
            byCall to listOf(first, second),
            mixed to listOf(first, second),
            byTarget to listOf(second),
        )) {
            assertEquals(expected, expanded.expandedProgressNotes.map { note ->
                note.row to note.items.map { it.row.position to it.elapsed }
            })
            assertEquals(listOf(HistoryPosition(batch, 3) to Duration.ZERO), expanded.group.items.map { it.row.position to it.elapsed })
        }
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
        val summaryRange = PositionSpan.ofCommits(anchorIdx + 1, finalIdx)
        assertEquals(
            raw.summarizeWorkIntervals(listOf(summaryRange), head.revertClock),
            fallback.summarizeWorkIntervals(listOf(summaryRange), head.revertClock),
        )
        assertEquals(
            raw.readHistoryWindow(InitialWindow.Latest(64), head),
            fallback.readHistoryWindow(InitialWindow.Latest(64), head),
        )
    }

    test("HistoryPosition stepping helpers and PositionSpan handle boundary and overflow invariants") {
        val start = HistoryPosition(1L, 0)
        assertNull(start.previousPositionOrNull())
        assertEquals(HistoryPosition(1L, 1), start.nextPosition())
        assertEquals(start, HistoryPosition(1L, 1).previousPositionOrNull())
        assertEquals(HistoryPosition(2L, 0), HistoryPosition(1L, Int.MAX_VALUE).nextPosition())
        assertEquals(HistoryPosition(1L, Int.MAX_VALUE), HistoryPosition(2L, 0).previousPositionOrNull())
        assertEquals(
            HistoryPosition(Long.MAX_VALUE, Int.MAX_VALUE),
            HistoryPosition(Long.MAX_VALUE, Int.MAX_VALUE - 1).nextPosition(),
        )
        assertFailsWith<IllegalStateException> { HistoryPosition(Long.MAX_VALUE, Int.MAX_VALUE).nextPosition() }

        val commitSpan = PositionSpan.ofCommit(5L)
        assertEquals(Span(5L, 5L), commitSpan.commitSpan)
        assertTrue(HistoryPosition(5L, 0) in commitSpan)
        assertTrue(HistoryPosition(5L, Int.MAX_VALUE) in commitSpan)
        assertFalse(HistoryPosition(4L, Int.MAX_VALUE) in commitSpan)
        assertFalse(HistoryPosition(6L, 0) in commitSpan)
        assertFailsWith<IllegalArgumentException> {
            PositionSpan(HistoryPosition(5L, 2), HistoryPosition(5L, 1))
        }
    }

    test("same-commit interleaved work and multiple anchors project exact per-anchor groups and open suffix") {
        val db = historyStorage()
        val u1 = db.appendFixture(listOf(userMsg("prompt")), ts(10))
        // Work0 -> A -> Work1 -> B -> Work2 inside a single atomic commit.
        val interleaved = db.appendFixture(
            listOf(
                toolWork("w0"),
                commentaryMsg("A"),
                reasoningWork("r1"),
                commentaryMsg("B"),
                toolWork("w2"),
            ),
            ts(15),
        )
        val head1 = db.currentHead()
        val view1 = db.readHistoryWindow(InitialWindow.Latest(64), head1)
        assertEquals(HistoryPosition(interleaved, 3), view1.openBoundary.sealedThrough)

        // Newest-first: Work2 (open), B, WorkGroup(r1 -> B), A, WorkGroup(w0 -> A), u1.
        assertEquals(6, view1.items.size)
        val openW2 = assertIs<UnitRow.Stable>(view1.items[0])
        assertEquals(HistoryPosition(interleaved, 4), openW2.row.position)
        val anchorB = assertIs<UnitRow.Stable>(view1.items[1])
        assertEquals(HistoryPosition(interleaved, 3), anchorB.row.position)
        val groupB = assertIs<UnitRow.WorkGroup>(view1.items[2])
        assertEquals(PositionSpan(HistoryPosition(interleaved, 2), HistoryPosition(interleaved, 2)), groupB.positionRange)
        assertEquals(HistoryPosition(interleaved, 3), groupB.anchorPosition)
        assertEquals(1, groupB.itemCount)
        val anchorA = assertIs<UnitRow.Stable>(view1.items[3])
        assertEquals(HistoryPosition(interleaved, 1), anchorA.row.position)
        val groupA = assertIs<UnitRow.WorkGroup>(view1.items[4])
        assertEquals(PositionSpan(HistoryPosition(interleaved, 0), HistoryPosition(interleaved, 0)), groupA.positionRange)
        assertEquals(HistoryPosition(interleaved, 1), groupA.anchorPosition)
        assertEquals(1, groupA.itemCount)
        assertEquals(HistoryPosition(u1, 0), assertIs<UnitRow.Stable>(view1.items[5]).row.position)

        // On-demand expand isolates each group strictly to its own part range.
        val expandedA = assertIs<AgentHistoryResult.Group>(db.readHistory(AgentHistoryQuery.Group(head1, groupA.positionRange), head1))
        assertEquals(listOf(HistoryPosition(interleaved, 0)), expandedA.items.map { it.row.position })
        assertEquals(ts(10), expandedA.previousTimestamp)
        val expandedB = assertIs<AgentHistoryResult.Group>(db.readHistory(AgentHistoryQuery.Group(head1, groupB.positionRange), head1))
        assertEquals(listOf(HistoryPosition(interleaved, 2)), expandedB.items.map { it.row.position })
        assertEquals(ts(15), expandedB.previousTimestamp)

        // Bidirectional paging parity at size = 1.
        assertEquals(view1.items, db.readAllBackward(head1, size = 1))
        assertEquals(view1.items, db.readAllForward(head1, size = 1))

        // Sealing the same-commit open suffix via Tail produces exact group covering only (interleaved, 4).
        val finalIdx = db.appendFixture(listOf(finalMsg("done")), ts(20))
        val head2 = db.currentHead()
        val tail = db.readHistoryWindow(WindowQuery.Tail(head2, head1.headIndex, size = 64), head2)
        assertEquals(HistoryPosition(finalIdx, 0), tail.openBoundary.sealedThrough)
        assertEquals(2, tail.items.size)
        val sealedGroup = assertIs<UnitRow.WorkGroup>(tail.items[1])
        assertEquals(PositionSpan(HistoryPosition(interleaved, 4), HistoryPosition(interleaved, 4)), sealedGroup.positionRange)
        assertEquals(HistoryPosition(finalIdx, 0), sealedGroup.anchorPosition)
        assertEquals(1, sealedGroup.itemCount)
    }

    test("Agent 3789 cases: same-commit Commentary-Reasoning-Commentary and trailing open Reasoning joined with next-commit Tool") {
        // Case 1: 238:0 Commentary A -> 238:1 Reasoning -> 238:2 Commentary B
        val db1 = historyStorage()
        db1.appendFixture(listOf(userMsg("u")), ts(10))
        val c238 = db1.appendFixture(listOf(commentaryMsg("A"), reasoningWork("think"), commentaryMsg("B")), ts(15))
        val head1 = db1.currentHead()
        val view1 = db1.readHistoryWindow(InitialWindow.Latest(64), head1)
        assertEquals(HistoryPosition(c238, 2), view1.openBoundary.sealedThrough)
        assertEquals(4, view1.items.size)
        assertEquals(HistoryPosition(c238, 2), assertIs<UnitRow.Stable>(view1.items[0]).row.position)
        val midGroup = assertIs<UnitRow.WorkGroup>(view1.items[1])
        assertEquals(PositionSpan(HistoryPosition(c238, 1), HistoryPosition(c238, 1)), midGroup.positionRange)
        assertEquals(HistoryPosition(c238, 2), midGroup.anchorPosition)
        assertEquals(HistoryPosition(c238, 0), assertIs<UnitRow.Stable>(view1.items[2]).row.position)

        // Case 2: 235:0 Commentary A -> 235:1 Commentary B -> 235:2 Reasoning -> 236:1 Tool
        val db2 = historyStorage()
        db2.appendFixture(listOf(userMsg("u")), ts(10))
        val c235 = db2.appendFixture(listOf(commentaryMsg("A"), commentaryMsg("B"), reasoningWork("tail-think")), ts(20))
        val c236 = db2.appendFixture(listOf(LlmRequestMeta.Response(0L, 1_000L, 0), toolWork("t1")), ts(25))
        val head2 = db2.currentHead()
        val view2 = db2.readHistoryWindow(InitialWindow.Latest(64), head2)
        assertEquals(HistoryPosition(c235, 1), view2.openBoundary.sealedThrough)
        assertTrue(view2.items.filterIsInstance<UnitRow.WorkGroup>().isEmpty(), "Adjacent anchors must not create an empty group.")
        val positions = view2.items.filterIsInstance<UnitRow.Stable>().map { it.row.position }
        assertEquals(
            listOf(
                HistoryPosition(c236, 1),
                HistoryPosition(c235, 2),
                HistoryPosition(c235, 1),
                HistoryPosition(c235, 0),
                HistoryPosition(2L, 0),
            ),
            positions,
        )
        // Elapsed of 236:1 must stay identical across single-page and page-size-1 scans (anchored to 235:2, not 235:1).
        assertEquals(5.seconds, assertIs<UnitRow.Stable>(view2.items[0]).elapsed)
        assertEquals(view2.items, db2.readAllBackward(head2, size = 1))
        assertEquals(view2.items, db2.readAllForward(head2, size = 1))
    }

    test("same-commit sealed ProgressNote targets right anchor on Around and same-commit open ProgressNote folds upward immediately") {
        val db = historyStorage()
        db.appendFixture(listOf(userMsg("u")), ts(10))
        val batch = db.appendFixture(
            listOf(
                toolWork("before-a"),
                commentaryMsg("A"),
                toolWork("inside-note"),
                noteCommit("between A and B"),
                commentaryMsg("B"),
                toolWork("open-note-work"),
                noteCommit("open after B"),
            ),
            ts(20),
        )
        val head1 = db.currentHead()
        val view1 = db.readHistoryWindow(InitialWindow.Latest(64), head1)
        assertEquals(HistoryPosition(batch, 4), view1.openBoundary.sealedThrough)
        val openFolded = view1.items.filterIsInstance<UnitRow.ProgressNote>().single()
        assertEquals(HistoryPosition(batch, 6), openFolded.row.position)
        assertEquals(PositionSpan(HistoryPosition(batch, 5), HistoryPosition(batch, 5)), openFolded.workPositionRange)
        assertEquals(1, openFolded.itemCount)
        assertEquals(Duration.ZERO, openFolded.elapsed)

        // Around on sealed ProgressNote at batch:3 must expand ONLY right anchor B (batch:4), never left anchor A (batch:1).
        val around = db.readHistoryWindow(
            InitialWindow.Around(head1.revertClock, Target.ByRow(batch, 3, exactAnchor = true), olderSize = 8, newerSize = 8),
            head1,
        )
        assertEquals(TargetResolution.Found(Row(batch, 3)), around.targetResolution)
        val expanded = around.expandedGroups.single()
        assertEquals(HistoryPosition(batch, 4), expanded.anchorPosition)
        val noteInB = expanded.group.progressNotes.single()
        assertEquals(HistoryPosition(batch, 3), noteInB.row.position)
        assertEquals(PositionSpan(HistoryPosition(batch, 2), HistoryPosition(batch, 2)), noteInB.workPositionRange)
        assertEquals(1, noteInB.itemCount)

        // Appending a newer work item + ProgressNote folds the new work without needing rewind.
        val wAfter = db.appendFixture(listOf(toolWork("after-open-note")), ts(23))
        val nextNoteIdx = db.appendFixture(listOf(noteCommit("newer open note")), ts(25))
        val head2 = db.currentHead()
        val tail = db.readHistoryWindow(WindowQuery.Tail(head2, head1.headIndex, size = 64), head2)
        val newerFolded = tail.items.filterIsInstance<UnitRow.ProgressNote>().single()
        assertEquals(HistoryPosition(nextNoteIdx, 0), newerFolded.row.position)
        assertEquals(PositionSpan(HistoryPosition(wAfter, 0), HistoryPosition(wAfter, 0)), newerFolded.workPositionRange)
        assertEquals(1, newerFolded.itemCount)
        assertEquals(5.seconds, newerFolded.elapsed)
        assertTrue(tail.items.filterIsInstance<UnitRow.Stable>().none { it.row.commitIndex == wAfter })
    }

    test("updated AgentHistory contract types round-trip through JSON serialization") {
        val head = TimelineHead(RevertClock(2), 12)
        val workRow = IndexedAgentCommit(5, toolWork("c1"), ts(15), partIndex = 0)
        val noteRow = IndexedAgentCommit(6, noteCommit("working"), ts(18), partIndex = 1)
        val noteSpan = PositionSpan(HistoryPosition(5, 0), HistoryPosition(5, 0))
        val groupSpan = PositionSpan(HistoryPosition(5, 0), HistoryPosition(6, 1))
        val anchorPos = HistoryPosition(7, 2)
        val noteUnit = UnitRow.ProgressNote(noteRow, noteSpan, itemCount = 1, elapsed = 3.seconds)
        val workGroup = UnitRow.WorkGroup(groupSpan, itemCount = 1, elapsed = 8.seconds, anchorPosition = anchorPos, progressNoteCount = 1)
        val groupResult = AgentHistoryResult.Group(head, listOf(WorkItem(workRow, 3.seconds)), ts(12), listOf(noteUnit))
        val expandedNote = ExpandedProgressNote(Row(6, 1), listOf(WorkItem(workRow, 3.seconds)))
        val view = WindowView(
            items = listOf(workGroup, noteUnit),
            scannedRange = Span(1, 12),
            older = PageContinuation.Exhausted,
            newer = PageContinuation.Exhausted,
            openBoundary = Boundary(
                sealedThrough = anchorPos,
                openWorkGroupSummary = OpenWorkGroupSummary(
                    positionRange = PositionSpan(HistoryPosition(8, 0), HistoryPosition(12, 0)),
                    itemCount = 5,
                    progressNoteCount = 2,
                    elapsed = 9.seconds,
                ),
                openPendingCount = 2,
            ),
            targetResolution = TargetResolution.Found(Row(6, 1)),
            expandedGroups = listOf(
                ExpandedGroup(anchorPos, groupResult, listOf(expandedNote)),
            ),
            expandedProgressNotes = listOf(expandedNote),
        )
        val result: AgentHistoryResult = AgentHistoryResult.Window(head, view, lastStreamInvalidatingIndex = 11)
        val decodedResult = OpenAiJsonCodec.decodeFromString(
            AgentHistoryResult.serializer(),
            OpenAiJsonCodec.encodeToString(AgentHistoryResult.serializer(), result),
        )
        assertEquals(result, decodedResult)

        // Legacy Boundary JSON omitting openWorkGroupSummary and openPendingCount decodes with defaults.
        val legacyBoundary = OpenAiJsonCodec.decodeFromString(
            Boundary.serializer(),
            """{"sealedThrough":{"commitIndex":7,"partIndex":2}}""",
        )
        assertEquals(Boundary(anchorPos), legacyBoundary)
        assertNull(legacyBoundary.openWorkGroupSummary)
        assertEquals(0, legacyBoundary.openPendingCount)

        // OpenWorkGroupSummary and Boundary enforce count and duration invariants.
        assertFailsWith<IllegalArgumentException> {
            OpenWorkGroupSummary(groupSpan, itemCount = 0, progressNoteCount = 0, elapsed = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenWorkGroupSummary(groupSpan, itemCount = -1, progressNoteCount = 1, elapsed = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenWorkGroupSummary(groupSpan, itemCount = 1, progressNoteCount = -1, elapsed = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenWorkGroupSummary(groupSpan, itemCount = 1, progressNoteCount = 0, elapsed = (-1).seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenWorkGroupSummary(groupSpan, itemCount = 1, progressNoteCount = 0, elapsed = Duration.INFINITE)
        }
        assertFailsWith<IllegalArgumentException> {
            Boundary(sealedThrough = null, openPendingCount = -1)
        }

        val query: AgentHistoryQuery = AgentHistoryQuery.Window(
            WindowQuery.Tail(head, newestLoaded = 10, size = 32, expandCallIds = listOf("c1")),
        )
        val decodedQuery = OpenAiJsonCodec.decodeFromString(
            AgentHistoryQuery.serializer(),
            OpenAiJsonCodec.encodeToString(AgentHistoryQuery.serializer(), query),
        )
        assertEquals(query, decodedQuery)

        val groupQuery: AgentHistoryQuery = AgentHistoryQuery.Group(head, groupSpan)
        val decodedGroupQuery = OpenAiJsonCodec.decodeFromString(
            AgentHistoryQuery.serializer(),
            OpenAiJsonCodec.encodeToString(AgentHistoryQuery.serializer(), groupQuery),
        )
        assertEquals(groupQuery, decodedGroupQuery)

        val summary = WorkIntervalSummary(
            firstPosition = HistoryPosition(5, 1),
            lastPosition = HistoryPosition(6, 0),
            itemCount = 1,
            lastCreatedAt = ts(18),
            progressNoteCount = 2,
        )
        val decodedSummary = OpenAiJsonCodec.decodeFromString(
            WorkIntervalSummary.serializer(),
            OpenAiJsonCodec.encodeToString(WorkIntervalSummary.serializer(), summary),
        )
        assertEquals(summary, decodedSummary)

        val decodedSpan = OpenAiJsonCodec.decodeFromString(
            PositionSpan.serializer(),
            OpenAiJsonCodec.encodeToString(PositionSpan.serializer(), groupSpan),
        )
        assertEquals(groupSpan, decodedSpan)
    }

    test("openWorkGroupSummary batches full open span in one summarizeWorkIntervals call without scanning all tool bodies") {
        val raw = historyStorage()
        val spy = CountingHistoryStorage(raw)
        val anchorIdx = raw.appendFixture(listOf(userMsg("prompt")), ts(10))
        var firstToolIdx = 0L
        var lastToolIdx = 0L
        for (i in 1..250) {
            val idx = raw.appendFixture(listOf(toolWork("t-$i")), ts(10L + i))
            if (i == 1) firstToolIdx = idx
            lastToolIdx = idx
        }
        val p1 = PendingAcpToolCall(toolCallId = "p1", title = "Run 1")
        val p2 = PendingAcpToolCall(toolCallId = "p2", title = "Run 2")
        val (_, f1) = raw.beginTurn()
        raw.addPendingIfAt(f1.revertClock, f1.turnClock, p1, ts(300))
        raw.addPendingIfAt(f1.revertClock, f1.turnClock, p2, ts(301))
        val head = raw.currentHead()

        val expectedSummary = OpenWorkGroupSummary(
            positionRange = PositionSpan(HistoryPosition(firstToolIdx, 0), HistoryPosition(lastToolIdx, 0)),
            itemCount = 250,
            progressNoteCount = 0,
            elapsed = 250.seconds,
        )

        spy.resetCounts()
        val latest = spy.readHistoryWindow(InitialWindow.Latest(HistoryPaging.InitialLoadSize), head)
        assertEquals(HistoryPaging.InitialLoadSize, latest.items.size)
        assertEquals(HistoryPosition(anchorIdx, 0), latest.openBoundary.sealedThrough)
        assertEquals(expectedSummary, latest.openBoundary.openWorkGroupSummary)
        assertEquals(2, latest.openBoundary.openPendingCount)
        assertEquals(1, spy.summarizeCalls, "Open summary must be computed in a single summarizeWorkIntervals batch.")
        assertEquals(1, spy.pendingQueries, "Default readHistoryWindow must query pending once at head.")
        assertEquals(
            HistoryPaging.InitialLoadSize + 1,
            spy.maxWorkReadLimit,
            "Bounded Latest(${HistoryPaging.InitialLoadSize}) must cap work read limit at size + 1.",
        )
        assertTrue(
            // size + 1 lookahead plus 1 previousWork timestamp lookup = size + 2, never all 250 tool bodies.
            spy.workItemsReadTotal <= HistoryPaging.InitialLoadSize + 2,
            "Bounded Latest(${HistoryPaging.InitialLoadSize}) must not scan all 250 tool bodies; read ${spy.workItemsReadTotal}.",
        )

        // Supplying knownPendingCount avoids querying Snapshot.PendingTools while returning identical WindowView.
        spy.resetCounts()
        val latestWithKnown = spy.readHistoryWindow(
            InitialWindow.Latest(HistoryPaging.InitialLoadSize),
            head,
            knownPendingCount = 2,
        )
        assertEquals(latest, latestWithKnown)
        assertEquals(0, spy.pendingQueries, "knownPendingCount must skip Snapshot.PendingTools lookup.")
        assertEquals(1, spy.summarizeCalls)

        assertFailsWith<IllegalArgumentException> {
            spy.readHistoryWindow(InitialWindow.Latest(16), head, knownPendingCount = -1)
        }

        // Older, Newer, Tail, and Around at the same head report the exact same OpenWorkGroupSummary and openPendingCount.
        val older = spy.readHistoryWindow(WindowQuery.Older(head, firstToolIdx + 50, size = 32), head)
        assertEquals(expectedSummary, older.openBoundary.openWorkGroupSummary)
        assertEquals(2, older.openBoundary.openPendingCount)

        val newer = spy.readHistoryWindow(WindowQuery.Newer(head, anchorIdx, size = 32), head)
        assertEquals(expectedSummary, newer.openBoundary.openWorkGroupSummary)
        assertEquals(2, newer.openBoundary.openPendingCount)

        val tail = spy.readHistoryWindow(WindowQuery.Tail(head, lastToolIdx - 5, size = 32), head)
        assertEquals(expectedSummary, tail.openBoundary.openWorkGroupSummary)
        assertEquals(2, tail.openBoundary.openPendingCount)

        val around = spy.readHistoryWindow(
            InitialWindow.Around(head.revertClock, Target.ByRow(anchorIdx, 0, exactAnchor = true), olderSize = 8, newerSize = 8),
            head,
        )
        assertEquals(expectedSummary, around.openBoundary.openWorkGroupSummary)
        assertEquals(2, around.openBoundary.openPendingCount)

        // Settling pending tools updates openPendingCount and itemCount atomically at the new head.
        val (_, f2) = raw.beginTurn()
        raw.settlePendingIfAt(f2.revertClock, f2.turnClock, p1, completed = toolWork("t-251"), timestamp = ts(310))
        val lastSettledIdx = raw.settlePendingIfAt(f2.revertClock, f2.turnClock, p2, completed = toolWork("t-252"), timestamp = ts(320))
        val settledHead = raw.currentHead()
        val settledView = raw.readHistoryWindow(InitialWindow.Latest(HistoryPaging.InitialLoadSize), settledHead)
        assertEquals(
            OpenWorkGroupSummary(
                positionRange = PositionSpan(HistoryPosition(firstToolIdx, 0), HistoryPosition(lastSettledIdx, 1)),
                itemCount = 252,
                progressNoteCount = 0,
                elapsed = 310.seconds,
            ),
            settledView.openBoundary.openWorkGroupSummary,
        )
        assertEquals(0, settledView.openBoundary.openPendingCount)
    }

    test("openWorkGroupSummary covers pure progress notes, nested notes without double counting, same-commit suffix, and matches sealed WorkGroup") {
        // 1. Pure progress-note open group (0 work, 3 notes) and zero-jump sealing.
        val db1 = historyStorage()
        db1.appendFixture(listOf(userMsg("u1")), ts(10))
        val n1 = db1.appendFixture(listOf(noteCommit("step 1")), ts(12))
        db1.appendFixture(listOf(noteCommit("step 2")), ts(15))
        val n3 = db1.appendFixture(listOf(noteCommit("step 3")), ts(19))
        val openHead1 = db1.currentHead()
        val openView1 = db1.readHistoryWindow(InitialWindow.Latest(64), openHead1)
        val openSummary1 = assertNotNull(openView1.openBoundary.openWorkGroupSummary)
        assertEquals(PositionSpan(HistoryPosition(n1, 0), HistoryPosition(n3, 0)), openSummary1.positionRange)
        assertEquals(0, openSummary1.itemCount)
        assertEquals(3, openSummary1.progressNoteCount)
        assertEquals(9.seconds, openSummary1.elapsed)

        db1.appendFixture(listOf(finalMsg("done")), ts(25))
        val sealedView1 = db1.readHistoryWindow(InitialWindow.Latest(64), db1.currentHead())
        assertNull(sealedView1.openBoundary.openWorkGroupSummary)
        val sealedGroup1 = sealedView1.items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(openSummary1.positionRange, sealedGroup1.positionRange)
        assertEquals(openSummary1.itemCount, sealedGroup1.itemCount)
        assertEquals(openSummary1.progressNoteCount, sealedGroup1.progressNoteCount)
        assertEquals(openSummary1.elapsed, sealedGroup1.elapsed)

        // 2. Mixed sealed anchors + folded open notes + active open note: single summarizeWorkIntervals batch & zero double counting.
        val raw2 = historyStorage()
        val spy2 = CountingHistoryStorage(raw2)
        raw2.appendFixture(listOf(userMsg("u1")), ts(10))
        raw2.appendFixture(listOf(toolWork("sealed-w")), ts(11))
        raw2.appendFixture(listOf(finalMsg("a1")), ts(12))
        val openLead = raw2.appendFixture(listOf(toolWork("lead-1"), toolWork("lead-2")), ts(15))
        raw2.appendFixture(listOf(noteCommit("open-n1")), ts(16))
        raw2.appendFixture(listOf(toolWork("n1-w1")), ts(18))
        raw2.appendFixture(listOf(toolWork("n1-w2")), ts(20))
        raw2.appendFixture(listOf(noteCommit("open-n2-empty")), ts(22))
        val activeNote = raw2.appendFixture(listOf(noteCommit("open-n3-active")), ts(24))
        raw2.appendFixture(listOf(toolWork("n3-w1")), ts(26))
        val lastOpenWork = raw2.appendFixture(listOf(toolWork("n3-w2"), toolWork("n3-w3")), ts(30))
        val openHead2 = raw2.currentHead()

        spy2.resetCounts()
        val openView2 = spy2.readHistoryWindow(InitialWindow.Latest(64), openHead2)
        assertEquals(1, spy2.summarizeCalls, "Sealed anchors, forward-folded notes, and open work group must share one batch.")
        val openSummary2 = assertNotNull(openView2.openBoundary.openWorkGroupSummary)
        assertEquals(PositionSpan(HistoryPosition(openLead, 0), HistoryPosition(lastOpenWork, 1)), openSummary2.positionRange)
        assertEquals(7, openSummary2.itemCount)
        assertEquals(3, openSummary2.progressNoteCount)
        assertEquals(18.seconds, openSummary2.elapsed)
        val openNotes2 = openView2.items.filterIsInstance<UnitRow.ProgressNote>()
        assertEquals(3, openNotes2.size)
        assertEquals(Row(activeNote, 0), openNotes2[0].row.key)
        assertEquals(0, openNotes2[0].itemCount)
        assertEquals(2, openNotes2[1].itemCount)
        assertEquals(2, openNotes2[2].itemCount)

        raw2.appendFixture(listOf(finalMsg("a2")), ts(35))
        val sealedView2 = raw2.readHistoryWindow(InitialWindow.Latest(64), raw2.currentHead())
        assertNull(sealedView2.openBoundary.openWorkGroupSummary)
        val sealedGroup2 = sealedView2.items.filterIsInstance<UnitRow.WorkGroup>().first()
        assertEquals(openSummary2.positionRange, sealedGroup2.positionRange)
        assertEquals(openSummary2.itemCount, sealedGroup2.itemCount)
        assertEquals(openSummary2.progressNoteCount, sealedGroup2.progressNoteCount)
        assertEquals(openSummary2.elapsed, sealedGroup2.elapsed)

        // 3. Same-commit open suffix after last outer anchor is included in openWorkGroupSummary.
        val db3 = historyStorage()
        db3.appendFixture(listOf(userMsg("u")), ts(10))
        val batchIdx = db3.appendFixture(
            listOf(toolWork("before"), commentaryMsg("A"), noteCommit("open-in-batch"), toolWork("after-in-batch")),
            ts(20),
        )
        val view3 = db3.readHistoryWindow(InitialWindow.Latest(64), db3.currentHead())
        assertEquals(HistoryPosition(batchIdx, 1), view3.openBoundary.sealedThrough)
        assertEquals(
            OpenWorkGroupSummary(
                positionRange = PositionSpan(HistoryPosition(batchIdx, 2), HistoryPosition(batchIdx, 3)),
                itemCount = 1,
                progressNoteCount = 1,
                elapsed = Duration.ZERO,
            ),
            view3.openBoundary.openWorkGroupSummary,
        )

        // 4. Open work before any outer anchor has sealedThrough = null and elapsed = ZERO.
        val db4 = historyStorage()
        val firstWork4 = db4.appendFixture(listOf(toolWork("early-w1")), ts(10))
        val lastWork4 = db4.appendFixture(listOf(toolWork("early-w2")), ts(15))
        val view4 = db4.readHistoryWindow(InitialWindow.Latest(64), db4.currentHead())
        assertNull(view4.openBoundary.sealedThrough)
        assertEquals(
            OpenWorkGroupSummary(
                positionRange = PositionSpan(HistoryPosition(firstWork4, 0), HistoryPosition(lastWork4, 0)),
                itemCount = 2,
                progressNoteCount = 0,
                elapsed = Duration.ZERO,
            ),
            view4.openBoundary.openWorkGroupSummary,
        )
    }
}
