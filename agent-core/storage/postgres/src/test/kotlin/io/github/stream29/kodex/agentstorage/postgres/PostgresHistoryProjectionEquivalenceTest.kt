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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.*
import kotlin.time.Instant

private fun pgEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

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

                // 1. Narrow scope reads with small limit (including skipping 70 consecutive ProgressNotes!).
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

                // 2. Batch summarizeWorkIntervals equivalence across empty, work-only, note-only and mixed ranges.
                val summaryRanges = listOf(
                    WorkIntervalRange(u1 + 1, failureAnchor),
                    WorkIntervalRange(failureAnchor + 1, planAnchor),
                    WorkIntervalRange(planAnchor, planAnchor),
                    WorkIntervalRange(legacyDevAnchor + 1, finalAnchor),
                    WorkIntervalRange(activeOpenNoteIdx + 1, head.headIndex),
                )
                assertEquals(mem.summarizeWorkIntervals(summaryRanges), pg.summarizeWorkIntervals(summaryRanges))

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

                // Tail with expandCallIds hitting a tool nested inside a sealed ProgressNote.
                val expandTail = WindowQuery.Tail(head, u1, size = 64, expandCallIds = listOf("nested-call-1"))
                val memExpand = mem.readHistoryWindow(expandTail, head)
                val pgExpand = pg.readHistoryWindow(expandTail, head)
                assertEquals(memExpand, pgExpand)
                assertEquals(listOf(Row(sealedNoteWithWork, 0)), pgExpand.expandedGroups.single().expandedProgressNotes.map { it.row })

                // 4. Around targeting sealed ProgressNote (with work), sealed ProgressNote (0-work), folded open (partIndex=1), active open, outer anchor.
                val aroundTargets = listOf(
                    Target.ByRow(sealedNoteWithWork, 0, exactAnchor = true),
                    Target.ByRow(sealedNoteEmpty, 0, exactAnchor = true),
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

                // 5. Group outer & secondary expand + IndexPage (still contains all ProgressNotes!).
                val outerGroupQuery = AgentHistoryQuery.Group(head, Span(leadWorkIdx, sealedNoteEmpty))
                val memGroup = assertIs<AgentHistoryResult.Group>(mem.readHistory(outerGroupQuery, head))
                val pgGroup = assertIs<AgentHistoryResult.Group>(pg.readHistory(outerGroupQuery, head))
                assertEquals(memGroup, pgGroup)
                val secondaryQuery = AgentHistoryQuery.Group(head, Span(nestedWorkIdx, nestedWorkIdx))
                assertEquals(mem.readHistory(secondaryQuery, head), pg.readHistory(secondaryQuery, head))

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
}
