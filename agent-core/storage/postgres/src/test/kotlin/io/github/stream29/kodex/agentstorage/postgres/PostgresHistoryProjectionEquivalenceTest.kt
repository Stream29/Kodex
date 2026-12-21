package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.Target
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun pgEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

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

private fun acpWork(callId: String): StableAcpToolCall =
    StableAcpToolCall(toolCallId = callId, title = "acp_$callId")

private fun note(message: String, todo: List<PlanItemArg>? = null): IndexEvent.NoSteer.ProgressNote =
    IndexEvent.NoSteer.ProgressNote(message = message, todo = todo)

private suspend fun MutableKodexAgentStorage.appendCommits(
    commits: List<AgentCommit>,
    timestamp: Instant,
): Long {
    val (_, frontier) = beginTurn()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits, timestamp)
}

private suspend fun KodexAgentStorage.readAllBackward(head: TimelineHead, size: Int): List<UnitRow> {
    val rows = mutableListOf<UnitRow>()
    var before = head.headIndex
    while (true) {
        val page = readHistoryWindow(WindowQuery.Older(head, before, size), head)
        rows += page.items
        val next = (page.older as? PageContinuation.MoreVisible)?.cursor ?: return rows
        assertTrue(next < before)
        before = next
    }
}

private suspend fun KodexAgentStorage.readAllForward(head: TimelineHead, size: Int): List<UnitRow> {
    val rows = mutableListOf<UnitRow>()
    var after = 0L
    while (true) {
        val page = readHistoryWindow(WindowQuery.Newer(head, after, size), head)
        rows.addAll(0, page.items)
        val next = (page.newer as? PageContinuation.MoreVisible)?.cursor ?: return rows
        assertTrue(next > after)
        after = next
    }
}

internal val postgresHistoryProjectionEquivalenceTest by testSuite(
    testConfig = if (pgEnv("DATABASE").isNullOrBlank()) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("PostgresStorage and InMemoryKodexAgentStorage produce identical three-level history projections") {
        val schema = "histproj_${UUID.randomUUID().toString().replace("-", "")}"
        val config = PostgresConfig(
            host = pgEnv("HOST") ?: "127.0.0.1",
            port = pgEnv("PORT")?.toInt() ?: 5432,
            database = checkNotNull(pgEnv("DATABASE")),
            schema = schema,
            sslMode = PostgresSslMode.Disable,
        )
        val credentials = PostgresCredentials(pgEnv("USER") ?: System.getProperty("user.name"), pgEnv("PASSWORD").orEmpty())
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                ensureKodexPostgresSchema(db)
                val root = AgentId(1)
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("test-env", "/test"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
                )
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = root.value
                        it[sessionType] = PostgresSessionType.Active.wireName
                        it[cwdEnvironment] = settings.cwd.environmentId
                        it[cwdPath] = settings.cwd.path
                        it[providerConfig] = settings.runner.providerConfig
                    }
                }
                val pg = PostgresAgentStorage.open(db, root)
                val mem = InMemoryKodexAgentStorage.empty(root)
                val both = listOf<MutableKodexAgentStorage>(pg, mem)

                suspend fun onBoth(block: suspend MutableKodexAgentStorage.() -> Long): Long {
                    val results = both.map { it.block() }
                    assertEquals(results[0], results[1])
                    return results[0]
                }

                // Initialize index 1 with identical settings & timestamp.
                for (store in both) {
                    store.commitInitial(store.currentHead().revertClock, listOf(settings), ts(0))
                }

                var sec = 10L
                val u1 = onBoth { appendCommits(listOf(userMsg("turn 1")), ts(sec)) }
                sec += 2
                // Leading multi-part work + ProgressNote + nested work + consecutive ProgressNote + all 5 other NoSteer anchors.
                val leadWorkIdx = onBoth { appendCommits(listOf(toolWork("lead-a"), toolWork("lead-b")), ts(sec)) }
                sec += 3
                val sealedNoteWithWork = onBoth {
                    appendMessageCommit("sealed note 1", ts(sec), todo = listOf(PlanItemArg("s1", StepStatus.InProgress))).commitIndex
                }
                sec += 3
                val nestedWorkIdx = onBoth { appendCommits(listOf(acpWork("nested-call-1")), ts(sec)) }
                sec += 2
                val sealedNoteEmpty = onBoth { appendMessageCommit("sealed note 2", ts(sec)).commitIndex }
                sec += 4
                val failureAnchor = onBoth { appendCommits(listOf(IndexEvent.NoSteer.FailureNotice("fail")), ts(sec)) }

                // Note-only group (0 work items, 70 consecutive ProgressNotes) sealed by PlanUpdate,
                // verifying payload->>'type' pushdown before LIMIT in PG distinct commit_index subquery.
                var firstBulkNote = 0L
                var lastBulkNote = 0L
                for (i in 1..70) {
                    sec += 1
                    val idx = onBoth { appendMessageCommit("bulk-$i", ts(sec)).commitIndex }
                    if (i == 1) firstBulkNote = idx
                    lastBulkNote = idx
                }
                assertTrue(firstBulkNote > 0 && lastBulkNote > firstBulkNote)
                sec += 2
                val planAnchor = onBoth {
                    appendCommits(
                        listOf(
                            IndexEvent.NoSteer.PlanUpdate(
                                UpdatePlanArgs("plan", listOf(PlanItemArg("p1", StepStatus.Completed))),
                            ),
                        ),
                        ts(sec),
                    )
                }

                // Remaining 3 NoSteer outer anchors.
                sec += 2
                onBoth { appendMessageCommit("before compaction rejected", ts(sec)).commitIndex }
                sec += 2
                onBoth {
                    appendCommits(
                        listOf(
                            IndexEvent.NoSteer.CompactionRejected(
                                "busy",
                                ManualCompactionResult("c1", ManualCompactionResult.Status.Rejected),
                            ),
                        ),
                        ts(sec),
                    )
                }
                sec += 2
                onBoth { appendMessageCommit("before subagent created", ts(sec)).commitIndex }
                sec += 2
                onBoth { appendCommits(listOf(IndexEvent.NoSteer.SubagentCreated(AgentId(2), "worker", "go")), ts(sec)) }
                sec += 2
                onBoth { appendMessageCommit("before legacy dev", ts(sec)).commitIndex }
                sec += 2
                val legacyDevAnchor = onBoth {
                    appendCommits(listOf(IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("dev")))), ts(sec))
                }
                sec += 2
                val finalAnchor = onBoth { appendCommits(listOf(finalMsg("sealed turn")), ts(sec)) }

                // Within-commit multi-anchor & note interleaving:
                // 1) Work0 -> Commentary A -> Reasoning -> Commentary B (Agent 3789 case 1 + leading work).
                sec += 2
                val interleavedBatch = onBoth {
                    appendCommits(
                        listOf(
                            toolWork("same-commit-lead"),
                            commentaryMsg("same-commit-A"),
                            reasoningWork("between-A-and-B"),
                            commentaryMsg("same-commit-B"),
                        ),
                        ts(sec),
                    )
                }
                // 2) Commentary C -> ProgressNote -> Work -> Commentary D (same-commit sealed note targeting right anchor D).
                sec += 2
                val sameCommitNoteBatch = onBoth {
                    appendCommits(
                        listOf(
                            commentaryMsg("same-commit-C"),
                            note("sealed-between-C-and-D"),
                            acpWork("same-commit-nested-call"),
                            commentaryMsg("same-commit-D"),
                        ),
                        ts(sec),
                    )
                }
                // 3) Cross-commit span where earliest matching partIndex (2) > latest matching partIndex (0)
                // to verify PG ORDER BY (commit_index, part_index) ASC/DESC LIMIT 1 (not independent MIN/MAX).
                sec += 2
                val highPartFirstIdx = onBoth {
                    appendCommits(
                        listOf(
                            commentaryMsg("anchor-before-high-part"),
                            commentaryMsg("anchor-adjacent"),
                            reasoningWork("high-part-2"),
                        ),
                        ts(sec),
                    )
                }
                sec += 3
                val lowPartLastIdx = onBoth {
                    appendCommits(
                        listOf(
                            toolWork("low-part-0"),
                        ),
                        ts(sec),
                    )
                }

                // Open interval with leading work + multi-part settlePending ProgressNote (partIndex = 1) + work + active ProgressNote + work.
                sec += 2
                onBoth { appendCommits(listOf(toolWork("open-lead")), ts(sec)) }
                val pending = PendingAcpToolCall(toolCallId = "todo-call", title = "update_steps")
                sec += 2
                onBoth {
                    val (_, f) = beginTurn()
                    addPendingIfAt(f.revertClock, f.turnClock, pending, ts(sec))
                }
                sec += 2
                val openPart1NoteIdx = onBoth {
                    val (_, f) = beginTurn()
                    settlePendingIfAt(
                        f.revertClock,
                        f.turnClock,
                        pending,
                        completed = null,
                        timestamp = ts(sec),
                        trailingCommits = listOf(note("open folded part1", listOf(PlanItemArg("t1", StepStatus.InProgress)))),
                    )
                }
                sec += 3
                onBoth { appendCommits(listOf(toolWork("owned-by-part1")), ts(sec)) }
                val beforeSecondOpenHead = pg.currentHead()
                assertEquals(beforeSecondOpenHead, mem.currentHead())

                sec += 2
                val activeOpenNoteIdx = onBoth { appendMessageCommit("active open note", ts(sec)).commitIndex }
                sec += 3
                onBoth { appendCommits(listOf(toolWork("active-work-1"), toolWork("active-work-2")), ts(sec)) }

                val head = pg.currentHead()
                assertEquals(head, mem.currentHead())

                // 1. Narrow scope reads with small limit (including skipping 70 consecutive ProgressNotes & PositionSpan bounds!).
                for (scope in HistoryProjectionScope.entries) {
                    for (limit in listOf(1, 2, 3, Int.MAX_VALUE)) {
                        assertEquals(
                            mem.getFirstHistoryCommitsIn(1L..head.headIndex, scope, limit, head.revertClock),
                            pg.getFirstHistoryCommitsIn(1L..head.headIndex, scope, limit, head.revertClock),
                            "getFirstHistoryCommitsIn mismatch for scope=$scope limit=$limit",
                        )
                        assertEquals(
                            mem.getLastHistoryCommitsIn(1L..head.headIndex, scope, limit, head.revertClock),
                            pg.getLastHistoryCommitsIn(1L..head.headIndex, scope, limit, head.revertClock),
                            "getLastHistoryCommitsIn mismatch for scope=$scope limit=$limit",
                        )
                    }
                    val subSpans = listOf(
                        PositionSpan(HistoryPosition(interleavedBatch, 1), HistoryPosition(interleavedBatch, 3)),
                        PositionSpan(HistoryPosition(sameCommitNoteBatch, 1), HistoryPosition(sameCommitNoteBatch, 2)),
                        PositionSpan(HistoryPosition(highPartFirstIdx, 2), HistoryPosition(lowPartLastIdx, 0)),
                        PositionSpan(HistoryPosition(1L, 0), HistoryPosition(sameCommitNoteBatch, 2)),
                    )
                    for (span in subSpans) {
                        for (limit in listOf(1, 2, Int.MAX_VALUE)) {
                            assertEquals(
                                mem.getFirstHistoryCommitsIn(span, scope, limit, head.revertClock),
                                pg.getFirstHistoryCommitsIn(span, scope, limit, head.revertClock),
                                "getFirstHistoryCommitsIn(PositionSpan) mismatch for scope=$scope span=$span limit=$limit",
                            )
                            assertEquals(
                                mem.getLastHistoryCommitsIn(span, scope, limit, head.revertClock),
                                pg.getLastHistoryCommitsIn(span, scope, limit, head.revertClock),
                                "getLastHistoryCommitsIn(PositionSpan) mismatch for scope=$scope span=$span limit=$limit",
                            )
                        }
                    }
                }
                assertEquals(
                    listOf(failureAnchor),
                    pg.getLastHistoryCommitsIn(1L until planAnchor, HistoryProjectionScope.OuterAnchors, 1, head.revertClock)
                        .map { it.commitIndex },
                )
                assertEquals(
                    listOf(planAnchor),
                    pg.getFirstHistoryCommitsIn((failureAnchor + 1)..head.headIndex, HistoryProjectionScope.OuterAnchors, 1, head.revertClock)
                        .map { it.commitIndex },
                )

                // 2. Batch summarizeWorkIntervals equivalence across empty, work-only, note-only, mixed, and within-commit ranges.
                val summaryRanges = listOf(
                    PositionSpan.ofCommits(u1 + 1, failureAnchor),
                    PositionSpan.ofCommits(failureAnchor + 1, planAnchor),
                    PositionSpan.ofCommit(planAnchor),
                    PositionSpan.ofCommits(legacyDevAnchor + 1, finalAnchor),
                    PositionSpan(HistoryPosition(interleavedBatch, 2), HistoryPosition(interleavedBatch, 2)),
                    PositionSpan(HistoryPosition(sameCommitNoteBatch, 1), HistoryPosition(sameCommitNoteBatch, 2)),
                    PositionSpan(HistoryPosition(highPartFirstIdx, 2), HistoryPosition(lowPartLastIdx, 0)),
                    PositionSpan.ofCommits(activeOpenNoteIdx + 1, head.headIndex),
                )
                val memSummaries = mem.summarizeWorkIntervals(summaryRanges, head.revertClock)
                val pgSummaries = pg.summarizeWorkIntervals(summaryRanges, head.revertClock)
                assertEquals(memSummaries, pgSummaries)
                // Explicitly assert real first/last positions when firstPart (2) > lastPart (0).
                val crossSummary = pgSummaries[6]
                assertEquals(HistoryPosition(highPartFirstIdx, 2), crossSummary.firstPosition)
                assertEquals(HistoryPosition(lowPartLastIdx, 0), crossSummary.lastPosition)
                assertEquals(2, crossSummary.itemCount)
                assertFailsWith<RevertClockMismatchException> {
                    pg.summarizeWorkIntervals(summaryRanges, RevertClock(head.revertClock.value + 1))
                }
                assertFailsWith<RevertClockMismatchException> {
                    pg.summarizeWorkIntervals(emptyList(), RevertClock(head.revertClock.value + 1))
                }

                // 3. Full window, bidirectional multi-page scans, Tail/Newer rewind & expandCallIds equivalence.
                assertEquals(
                    mem.readHistoryWindow(InitialWindow.Latest(64), head),
                    pg.readHistoryWindow(InitialWindow.Latest(64), head),
                )
                for (pageSize in listOf(1, 2, 5)) {
                    val memBack = mem.readAllBackward(head, pageSize)
                    val pgBack = pg.readAllBackward(head, pageSize)
                    val memFwd = mem.readAllForward(head, pageSize)
                    val pgFwd = pg.readAllForward(head, pageSize)
                    assertEquals(memBack, pgBack, "Backward pageSize=$pageSize mismatch")
                    assertEquals(memFwd, pgFwd, "Forward pageSize=$pageSize mismatch")
                    assertEquals(pgBack, pgFwd, "PG backward vs forward pageSize=$pageSize mismatch")
                }

                // Tail & Newer with previousOpenProgressNote rewind.
                val tailQuery = WindowQuery.Tail(
                    head,
                    beforeSecondOpenHead.headIndex,
                    size = 64,
                    previousOpenProgressNote = Row(openPart1NoteIdx, 1),
                )
                assertEquals(mem.readHistoryWindow(tailQuery, head), pg.readHistoryWindow(tailQuery, head))
                val newerQuery = WindowQuery.Newer(
                    head,
                    beforeSecondOpenHead.headIndex,
                    size = 64,
                    previousOpenProgressNote = Row(openPart1NoteIdx, 1),
                )
                assertEquals(mem.readHistoryWindow(newerQuery, head), pg.readHistoryWindow(newerQuery, head))

                // Tail with expandCallIds hitting tools nested inside sealed ProgressNotes (cross-commit and same-commit).
                val expandTail = WindowQuery.Tail(
                    head,
                    u1,
                    size = 64,
                    expandCallIds = listOf("nested-call-1", "same-commit-nested-call"),
                )
                val memExpand = mem.readHistoryWindow(expandTail, head)
                val pgExpand = pg.readHistoryWindow(expandTail, head)
                assertEquals(memExpand, pgExpand)
                assertEquals(
                    listOf(HistoryPosition(sameCommitNoteBatch, 3), HistoryPosition(failureAnchor, 0)),
                    pgExpand.expandedGroups.map { it.anchorPosition },
                )
                assertEquals(
                    listOf(Row(sameCommitNoteBatch, 1), Row(sealedNoteWithWork, 0)),
                    pgExpand.expandedGroups.flatMap { it.expandedProgressNotes }.map { it.row },
                )

                // 4. Around targeting sealed ProgressNote (with work, 0-work, same-commit), folded open (partIndex=1), active open, outer anchor.
                val aroundTargets = listOf(
                    Target.ByRow(sealedNoteWithWork, 0, exactAnchor = true),
                    Target.ByRow(sealedNoteEmpty, 0, exactAnchor = true),
                    Target.ByRow(sameCommitNoteBatch, 1, exactAnchor = true),
                    Target.ByRow(firstBulkNote, 0, exactAnchor = true),
                    Target.ByRow(lastBulkNote, 0, exactAnchor = true),
                    Target.ByRow(openPart1NoteIdx, 1, exactAnchor = true),
                    Target.ByRow(activeOpenNoteIdx, 0, exactAnchor = true),
                    Target.ByRow(planAnchor, 0, exactAnchor = true),
                )
                for (target in aroundTargets) {
                    val q = InitialWindow.Around(head.revertClock, target, olderSize = 8, newerSize = 8)
                    assertEquals(mem.readHistoryWindow(q, head), pg.readHistoryWindow(q, head), "Around mismatch for $target")
                }

                // 5. Group outer & secondary expand (cross-commit & same-commit) + IndexPage (still contains all ProgressNotes!).
                val outerGroupQuery = AgentHistoryQuery.Group(
                    head,
                    PositionSpan(HistoryPosition(leadWorkIdx, 0), HistoryPosition(sealedNoteEmpty, 0)),
                )
                val memGroup = assertIs<AgentHistoryResult.Group>(mem.readHistory(outerGroupQuery, head))
                val pgGroup = assertIs<AgentHistoryResult.Group>(pg.readHistory(outerGroupQuery, head))
                assertEquals(memGroup, pgGroup)
                val secondaryQuery = AgentHistoryQuery.Group(
                    head,
                    PositionSpan(HistoryPosition(nestedWorkIdx, 0), HistoryPosition(nestedWorkIdx, 0)),
                )
                assertEquals(mem.readHistory(secondaryQuery, head), pg.readHistory(secondaryQuery, head))
                val sameCommitGroupQuery = AgentHistoryQuery.Group(
                    head,
                    PositionSpan(HistoryPosition(sameCommitNoteBatch, 1), HistoryPosition(sameCommitNoteBatch, 2)),
                )
                assertEquals(mem.readHistory(sameCommitGroupQuery, head), pg.readHistory(sameCommitGroupQuery, head))
                val sameCommitSecondaryQuery = AgentHistoryQuery.Group(
                    head,
                    PositionSpan(HistoryPosition(sameCommitNoteBatch, 2), HistoryPosition(sameCommitNoteBatch, 2)),
                )
                assertEquals(mem.readHistory(sameCommitSecondaryQuery, head), pg.readHistory(sameCommitSecondaryQuery, head))

                val indexQuery = AgentHistoryQuery.IndexPage(head, Span(1L, head.headIndex), limit = null)
                assertEquals(mem.readHistory(indexQuery, head), pg.readHistory(indexQuery, head))

                // 6. Repeatable-read agentSnapshotStorage matches live PostgresAgentStorage & InMemory.
                db.suspendTransaction {
                    exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                    val snap = checkNotNull(agentSnapshotStorage(root) {})
                    runBlocking {
                        assertEquals(
                            mem.readHistoryWindow(InitialWindow.Latest(64), head),
                            snap.readHistoryWindow(InitialWindow.Latest(64), head),
                        )
                        assertEquals(
                            memSummaries,
                            snap.summarizeWorkIntervals(summaryRanges, head.revertClock),
                        )
                        val aroundSameCommitNote = InitialWindow.Around(
                            head.revertClock,
                            Target.ByRow(sameCommitNoteBatch, 1, exactAnchor = true),
                            olderSize = 4,
                            newerSize = 4,
                        )
                        assertEquals(
                            mem.readHistoryWindow(aroundSameCommitNote, head),
                            snap.readHistoryWindow(aroundSameCommitNote, head),
                        )
                        val aroundBulk = InitialWindow.Around(
                            head.revertClock,
                            Target.ByRow(firstBulkNote, 0, exactAnchor = true),
                            olderSize = 4,
                            newerSize = 4,
                        )
                        assertEquals(
                            mem.readHistoryWindow(aroundBulk, head),
                            snap.readHistoryWindow(aroundBulk, head),
                        )
                    }
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    test("PostgresStorage and InMemoryKodexAgentStorage produce identical OpenWorkGroupSummary and openPendingCount across all WindowQuery modes") {
        val schema = "histopen_${UUID.randomUUID().toString().replace("-", "")}"
        val config = PostgresConfig(
            host = pgEnv("HOST") ?: "127.0.0.1",
            port = pgEnv("PORT")?.toInt() ?: 5432,
            database = checkNotNull(pgEnv("DATABASE")),
            schema = schema,
            sslMode = PostgresSslMode.Disable,
        )
        val credentials = PostgresCredentials(pgEnv("USER") ?: System.getProperty("user.name"), pgEnv("PASSWORD").orEmpty())
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                ensureKodexPostgresSchema(db)
                val root = AgentId(1)
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("test-env", "/test"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
                )
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = root.value
                        it[sessionType] = PostgresSessionType.Active.wireName
                        it[cwdEnvironment] = settings.cwd.environmentId
                        it[cwdPath] = settings.cwd.path
                        it[providerConfig] = settings.runner.providerConfig
                    }
                }
                val pg = PostgresAgentStorage.open(db, root)
                val mem = InMemoryKodexAgentStorage.empty(root)
                val both = listOf<MutableKodexAgentStorage>(pg, mem)

                suspend fun onBoth(block: suspend MutableKodexAgentStorage.() -> Long): Long {
                    val results = both.map { it.block() }
                    assertEquals(results[0], results[1])
                    return results[0]
                }

                for (store in both) {
                    store.commitInitial(store.currentHead().revertClock, listOf(settings), ts(0))
                }

                var sec = 10L
                // 1. Mixed open interval (leading work + folded note with work + active open note + work) with 2 active pending tools.
                onBoth { appendCommits(listOf(userMsg("mixed-anchor")), ts(sec)) }
                val mixedAnchorSec = sec
                sec += 2
                val mixedFirst = onBoth { appendCommits(listOf(toolWork("open-lead")), ts(sec)) }
                sec += 2
                onBoth { appendMessageCommit("folded-note", ts(sec)).commitIndex }
                sec += 2
                onBoth { appendCommits(listOf(toolWork("folded-work")), ts(sec)) }
                sec += 2
                onBoth { appendMessageCommit("active-note", ts(sec)).commitIndex }
                sec += 2
                val mixedLastWork = onBoth { appendCommits(listOf(toolWork("active-w1"), toolWork("active-w2")), ts(sec)) }
                val mixedLastSec = sec
                val livePending1 = PendingAcpToolCall(toolCallId = "pg-p1", title = "Compile")
                val livePending2 = PendingAcpToolCall(toolCallId = "pg-p2", title = "Test")
                sec += 2
                onBoth {
                    val (_, f) = beginTurn()
                    addPendingIfAt(f.revertClock, f.turnClock, livePending1, ts(sec))
                }
                sec += 1
                onBoth {
                    val (_, f) = beginTurn()
                    addPendingIfAt(f.revertClock, f.turnClock, livePending2, ts(sec))
                }
                val pendingHead = pg.currentHead()
                assertEquals(pendingHead, mem.currentHead())
                val pendingLatestPg = pg.readHistoryWindow(InitialWindow.Latest(64), pendingHead)
                assertEquals(mem.readHistoryWindow(InitialWindow.Latest(64), pendingHead), pendingLatestPg)
                assertEquals(2, pendingLatestPg.openBoundary.openPendingCount)
                assertEquals(
                    OpenWorkGroupSummary(
                        positionRange = PositionSpan(HistoryPosition(mixedFirst, 0), HistoryPosition(mixedLastWork, 1)),
                        itemCount = 4,
                        progressNoteCount = 2,
                        elapsed = (mixedLastSec - mixedAnchorSec).seconds,
                    ),
                    pendingLatestPg.openBoundary.openWorkGroupSummary,
                )
                assertEquals(
                    pendingLatestPg,
                    pg.readHistoryWindow(InitialWindow.Latest(64), pendingHead, knownPendingCount = 2),
                )

                // Settle both pending tools and verify atomic openPendingCount -> 0.
                sec += 2
                onBoth {
                    val (_, f) = beginTurn()
                    settlePendingIfAt(f.revertClock, f.turnClock, livePending1, completed = toolWork("settled-p1"), timestamp = ts(sec))
                }
                sec += 2
                onBoth {
                    val (_, f) = beginTurn()
                    settlePendingIfAt(f.revertClock, f.turnClock, livePending2, completed = toolWork("settled-p2"), timestamp = ts(sec))
                }
                val settledHead = pg.currentHead()
                val settledPg = pg.readHistoryWindow(InitialWindow.Latest(64), settledHead)
                assertEquals(mem.readHistoryWindow(InitialWindow.Latest(64), settledHead), settledPg)
                assertEquals(0, settledPg.openBoundary.openPendingCount)
                assertEquals(6, settledPg.openBoundary.openWorkGroupSummary?.itemCount)

                // 2. Pure progress-note open group (0 work, 2 notes).
                sec += 2
                onBoth { appendCommits(listOf(finalMsg("seal-before-pure-notes")), ts(sec)) }
                sec += 2
                val pureNote1 = onBoth { appendMessageCommit("pure-note-1", ts(sec)).commitIndex }
                sec += 3
                val pureNote2 = onBoth { appendMessageCommit("pure-note-2", ts(sec)).commitIndex }
                val pureHead = pg.currentHead()
                val purePg = pg.readHistoryWindow(InitialWindow.Latest(64), pureHead)
                assertEquals(mem.readHistoryWindow(InitialWindow.Latest(64), pureHead), purePg)
                assertEquals(
                    OpenWorkGroupSummary(
                        positionRange = PositionSpan(HistoryPosition(pureNote1, 0), HistoryPosition(pureNote2, 0)),
                        itemCount = 0,
                        progressNoteCount = 2,
                        elapsed = 5.seconds,
                    ),
                    purePg.openBoundary.openWorkGroupSummary,
                )

                // 3. Same-commit open suffix after last outer anchor.
                sec += 2
                val suffixBatch = onBoth {
                    appendCommits(listOf(commentaryMsg("suffix-anchor"), toolWork("suffix-tool")), ts(sec))
                }
                val suffixHead = pg.currentHead()
                val suffixPg = pg.readHistoryWindow(InitialWindow.Latest(64), suffixHead)
                assertEquals(mem.readHistoryWindow(InitialWindow.Latest(64), suffixHead), suffixPg)
                assertEquals(
                    OpenWorkGroupSummary(
                        positionRange = PositionSpan(HistoryPosition(suffixBatch, 1), HistoryPosition(suffixBatch, 1)),
                        itemCount = 1,
                        progressNoteCount = 0,
                        elapsed = kotlin.time.Duration.ZERO,
                    ),
                    suffixPg.openBoundary.openWorkGroupSummary,
                )

                // 4. 200 completed open tools (> InitialLoadSize = 192) + 1 active pending across all 5 WindowQuery types & repeatable-read snap.
                sec += 2
                val largeAnchorIdx = onBoth { appendCommits(listOf(userMsg("large-open-anchor")), ts(sec)) }
                val largeAnchorSec = sec
                var firstLargeTool = 0L
                var lastLargeTool = 0L
                for (i in 1..200) {
                    sec += 1
                    val idx = onBoth { appendCommits(listOf(toolWork("bulk-open-$i")), ts(sec)) }
                    if (i == 1) firstLargeTool = idx
                    lastLargeTool = idx
                }
                val lastLargeToolSec = sec
                val bulkPending = PendingAcpToolCall(toolCallId = "bulk-p1", title = "Finishing")
                sec += 1
                onBoth {
                    val (_, f) = beginTurn()
                    addPendingIfAt(f.revertClock, f.turnClock, bulkPending, ts(sec))
                }
                val largeHead = pg.currentHead()
                assertEquals(largeHead, mem.currentHead())
                val expectedLargeSummary = OpenWorkGroupSummary(
                    positionRange = PositionSpan(HistoryPosition(firstLargeTool, 0), HistoryPosition(lastLargeTool, 0)),
                    itemCount = 200,
                    progressNoteCount = 0,
                    elapsed = (lastLargeToolSec - largeAnchorSec).seconds,
                )
                val largeQueries: List<WindowQuery> = listOf(
                    InitialWindow.Latest(HistoryPaging.InitialLoadSize),
                    WindowQuery.Older(largeHead, firstLargeTool + 40, size = 64),
                    WindowQuery.Newer(largeHead, largeAnchorIdx, size = 64),
                    WindowQuery.Tail(largeHead, lastLargeTool - 10, size = 64),
                    InitialWindow.Around(
                        largeHead.revertClock,
                        Target.ByRow(largeAnchorIdx, 0, exactAnchor = true),
                        olderSize = 8,
                        newerSize = 8,
                    ),
                )
                for (q in largeQueries) {
                    val memView = mem.readHistoryWindow(q, largeHead)
                    val pgView = pg.readHistoryWindow(q, largeHead)
                    assertEquals(memView, pgView, "PG vs InMemory mismatch for large open query $q")
                    assertEquals(expectedLargeSummary, pgView.openBoundary.openWorkGroupSummary)
                    assertEquals(1, pgView.openBoundary.openPendingCount)
                    assertEquals(pgView, pg.readHistoryWindow(q, largeHead, knownPendingCount = 1))
                }
                db.suspendTransaction {
                    exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                    val snap = checkNotNull(agentSnapshotStorage(root) {})
                    runBlocking {
                        for (q in largeQueries) {
                            assertEquals(
                                mem.readHistoryWindow(q, largeHead),
                                snap.readHistoryWindow(q, largeHead),
                                "PG repeatable-read snapshot mismatch for $q",
                            )
                        }
                    }
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    test("readCommitGroupPage matches InMemoryKodexAgentStorage across PostgresAgentStorage and repeatable-read agentSnapshotStorage") {
        val schema = "readpageeq_${UUID.randomUUID().toString().replace("-", "")}"
        val config = PostgresConfig(
            host = pgEnv("HOST") ?: "127.0.0.1",
            port = pgEnv("PORT")?.toInt() ?: 5432,
            database = checkNotNull(pgEnv("DATABASE")),
            schema = schema,
            sslMode = PostgresSslMode.Disable,
        )
        val credentials = PostgresCredentials(pgEnv("USER") ?: System.getProperty("user.name"), pgEnv("PASSWORD").orEmpty())
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                ensureKodexPostgresSchema(db)
                val root = AgentId(1)
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("test-env", "/test"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
                )
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = root.value
                        it[sessionType] = PostgresSessionType.Active.wireName
                        it[cwdEnvironment] = settings.cwd.environmentId
                        it[cwdPath] = settings.cwd.path
                        it[providerConfig] = settings.runner.providerConfig
                    }
                }
                val pg = PostgresAgentStorage.open(db, root)
                val mem = InMemoryKodexAgentStorage.empty(root)
                val both = listOf<MutableKodexAgentStorage>(pg, mem)

                suspend fun onBoth(block: suspend MutableKodexAgentStorage.() -> Long): Long {
                    val results = both.map { it.block() }
                    assertEquals(results[0], results[1])
                    return results[0]
                }

                for (store in both) {
                    store.commitInitial(store.currentHead().revertClock, listOf(settings), ts(0))
                }

                // Group A (index 2): 1 matching IndexEventSteer part + 1 work part.
                val groupA = onBoth { appendCommits(listOf(userMsg("A-0"), toolWork("A-work")), ts(10)) }
                // Non-steer group (index 3): ProgressNote only.
                val middleNote = onBoth { appendMessageCommit("middle-note", ts(12)).commitIndex }
                // Group B (index 4): 3 matching IndexEventSteer parts interleaved with a work part.
                val groupB = onBoth {
                    appendCommits(
                        listOf(userMsg("B-0"), toolWork("B-work"), userMsg("B-2"), userMsg("B-3")),
                        ts(14),
                    )
                }
                // Group C (index 5): 2 matching IndexEventSteer parts + 1 ProgressNote.
                val groupC = onBoth {
                    appendCommits(
                        listOf(userMsg("C-0"), note("C-note"), userMsg("C-2")),
                        ts(16),
                    )
                }
                val head = pg.currentHead()
                assertEquals(head, mem.currentHead())
                assertEquals(2L, groupA)
                assertEquals(3L, middleNote)
                assertEquals(4L, groupB)
                assertEquals(5L, groupC)

                val ranges = listOf(
                    LongRange.EMPTY,
                    4L..2L,
                    0L..0L,
                    1L..1L,
                    groupA..groupB,
                    middleNote..groupB,
                    1L..head.headIndex,
                    1L..Long.MAX_VALUE,
                    (head.headIndex + 1)..(head.headIndex + 5),
                )
                val typeSets = listOf(
                    emptySet(),
                    setOf(CommitType.IndexEventSteer),
                    setOf(CommitType.IndexEventNoSteer),
                    setOf(CommitType.IndexEventSteer, CommitType.IndexEventNoSteer),
                    setOf(CommitType.WorkCompletedTool, CommitType.SnapshotLlmSettings),
                    CommitType.entries.toSet(),
                )
                val limits = listOf(0, 1, 2, 3, Int.MAX_VALUE)

                for (range in ranges) {
                    for (types in typeSets) {
                        for (limit in limits) {
                            for (direction in CommitGroupPageDirection.entries) {
                                val expected = mem.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                                val actualPg = pg.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                                assertEquals(
                                    expected,
                                    actualPg,
                                    "PostgresAgentStorage mismatch for range=$range types=$types limit=$limit direction=$direction",
                                )
                            }
                        }
                    }
                }

                // Verify snapshot equivalence, snapshot upper-bound clamping, and empty-clamped range handling.
                db.suspendTransaction {
                    exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                    val snap = checkNotNull(agentSnapshotStorage(root) {})
                    // Insert an extra commit visible inside the same tx beyond snap's captured headIndex
                    // to verify agentSnapshotStorage strictly clamps upperBound(range.last) to snapshot.headIndex.
                    AgentCommitsTable.insert {
                        it[agentId] = root.value
                        it[commitIndex] = head.headIndex + 1
                        it[partIndex] = 0
                        it[commitType] = CommitType.IndexEventSteer.wireName
                        it[createdAt] = ts(20)
                        it[payload] = userMsg("after-snapshot").encodePayloadJson()
                    }
                    runBlocking {
                        for (range in ranges) {
                            for (types in typeSets) {
                                for (limit in limits) {
                                    for (direction in CommitGroupPageDirection.entries) {
                                        val expected = mem.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                                        val actualSnap = snap.readCommitGroupPage(range, types, limit, direction, head.revertClock)
                                        assertEquals(
                                            expected,
                                            actualSnap,
                                            "agentSnapshotStorage mismatch for range=$range types=$types limit=$limit direction=$direction",
                                        )
                                    }
                                }
                            }
                        }
                        // Mismatched revertClock fails on both normal, empty, and snapshot-clamped empty ranges.
                        val wrongClock = RevertClock(head.revertClock.value + 1)
                        assertFailsWith<RevertClockMismatchException> {
                            snap.readCommitGroupPage(1L..head.headIndex, setOf(CommitType.IndexEventSteer), 1, CommitGroupPageDirection.First, wrongClock)
                        }
                        assertFailsWith<RevertClockMismatchException> {
                            snap.readCommitGroupPage(LongRange.EMPTY, setOf(CommitType.IndexEventSteer), 1, CommitGroupPageDirection.First, wrongClock)
                        }
                        assertFailsWith<RevertClockMismatchException> {
                            snap.readCommitGroupPage((head.headIndex + 1)..(head.headIndex + 5), setOf(CommitType.IndexEventSteer), 1, CommitGroupPageDirection.Last, wrongClock)
                        }
                    }
                    // Roll back the synthetic tx-local row by deleting it before commit.
                    exec("DELETE FROM agent_commits WHERE agent_id = ${root.value} AND commit_index = ${head.headIndex + 1}")
                }

                // Standalone expectedRevertClock mismatch and negative argument checks.
                val wrongClock = RevertClock(head.revertClock.value + 1)
                for (direction in CommitGroupPageDirection.entries) {
                    assertFailsWith<RevertClockMismatchException> {
                        pg.readCommitGroupPage(1L..head.headIndex, setOf(CommitType.IndexEventSteer), 1, direction, wrongClock)
                    }
                    assertFailsWith<RevertClockMismatchException> {
                        pg.readCommitGroupPage(LongRange.EMPTY, setOf(CommitType.IndexEventSteer), 1, direction, wrongClock)
                    }
                    assertFailsWith<RevertClockMismatchException> {
                        pg.readCommitGroupPage(1L..head.headIndex, emptySet(), 1, direction, wrongClock)
                    }
                    assertFailsWith<IllegalArgumentException> {
                        pg.readCommitGroupPage(1L..head.headIndex, setOf(CommitType.IndexEventSteer), -1, direction, head.revertClock)
                    }
                    assertFailsWith<IllegalArgumentException> {
                        pg.readCommitGroupPage((-1L)..head.headIndex, setOf(CommitType.IndexEventSteer), 1, direction, head.revertClock)
                    }
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    test("readCommitGroupPage does not fetch or decode out-of-page probe group payload in PostgreSQL") {
        val schema = "readpageprobe_${UUID.randomUUID().toString().replace("-", "")}"
        val config = PostgresConfig(
            host = pgEnv("HOST") ?: "127.0.0.1",
            port = pgEnv("PORT")?.toInt() ?: 5432,
            database = checkNotNull(pgEnv("DATABASE")),
            schema = schema,
            sslMode = PostgresSslMode.Disable,
        )
        val credentials = PostgresCredentials(pgEnv("USER") ?: System.getProperty("user.name"), pgEnv("PASSWORD").orEmpty())
        PostgresDatabase.open(config, credentials).use { db ->
            db.transaction { exec("CREATE SCHEMA $schema") }
            try {
                ensureKodexPostgresSchema(db)
                val root = AgentId(1)
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("test-env", "/test"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
                )
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = root.value
                        it[sessionType] = PostgresSessionType.Active.wireName
                        it[cwdEnvironment] = settings.cwd.environmentId
                        it[cwdPath] = settings.cwd.path
                        it[providerConfig] = settings.runner.providerConfig
                    }
                }
                val pg = PostgresAgentStorage.open(db, root)
                pg.commitInitial(pg.currentHead().revertClock, listOf(settings), ts(0))
                val groupA = pg.appendMessageCommit("visible-group-A", ts(10))
                assertEquals(2L, groupA.commitIndex)

                // Group B (index 3, 3 parts): satisfies all PG table CHECK constraints, but lacks required "message"
                // so decodePayloadJson throws SerializationException if fetched and decoded.
                val badGroupIndex = 3L
                db.transaction {
                    for (part in 0..2) {
                        AgentCommitsTable.insert {
                            it[agentId] = root.value
                            it[commitIndex] = badGroupIndex
                            it[partIndex] = part
                            it[commitType] = CommitType.IndexEventNoSteer.wireName
                            it[createdAt] = ts(20)
                            it[payload] = """{"type":"IndexEvent.NoSteer.ProgressNote"}"""
                        }
                    }
                }
                val head = pg.currentHead()
                assertEquals(badGroupIndex, head.headIndex)

                suspend fun verifyProbeIsolation(storage: KodexAgentStorage, label: String) {
                    val singleType = setOf(CommitType.IndexEventNoSteer)
                    val multiType = setOf(CommitType.IndexEventNoSteer, CommitType.IndexEventSteer)
                    for (types in listOf(singleType, multiType)) {
                        // limit=1 First: only A is visible, B is the probe-only group -> succeeds with [A] and hasMore=true.
                        val firstOne = storage.readCommitGroupPage(
                            1L..badGroupIndex,
                            types,
                            limit = 1,
                            direction = CommitGroupPageDirection.First,
                            expectedRevertClock = head.revertClock,
                        )
                        assertTrue(firstOne.hasMore, "$label ($types): expected hasMore=true")
                        assertEquals(listOf(listOf(groupA)), firstOne.groups, "$label ($types): expected only group A")

                        // limit=0 probe in both directions never decodes B yet still reports hasMore=true.
                        for (direction in CommitGroupPageDirection.entries) {
                            val probeOnly = storage.readCommitGroupPage(
                                1L..badGroupIndex,
                                types,
                                limit = 0,
                                direction = direction,
                                expectedRevertClock = head.revertClock,
                            )
                            assertEquals(CommitGroupPage(emptyList(), hasMore = true), probeOnly, "$label ($types, $direction)")
                        }

                        // Making B visible (limit=1 Last or limit=2 First) must fetch and strictly decode B -> SerializationException.
                        assertFailsWith<SerializationException>("$label ($types): limit=1 Last must decode visible group B") {
                            storage.readCommitGroupPage(
                                1L..badGroupIndex,
                                types,
                                limit = 1,
                                direction = CommitGroupPageDirection.Last,
                                expectedRevertClock = head.revertClock,
                            )
                        }
                        assertFailsWith<SerializationException>("$label ($types): limit=2 First must decode visible group B") {
                            storage.readCommitGroupPage(
                                1L..badGroupIndex,
                                types,
                                limit = 2,
                                direction = CommitGroupPageDirection.First,
                                expectedRevertClock = head.revertClock,
                            )
                        }
                    }
                }

                verifyProbeIsolation(pg, "PostgresAgentStorage")
                db.suspendTransaction {
                    exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                    val snap = checkNotNull(agentSnapshotStorage(root) {})
                    runBlocking {
                        verifyProbeIsolation(snap, "agentSnapshotStorage")
                    }
                }
            } finally {
                db.transaction { exec("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
