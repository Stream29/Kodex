package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventAuthScope
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import java.sql.Connection
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.toJavaInstant

private fun pgReconfEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

private fun reconfTs(seconds: Long): Instant = Instant.fromEpochSeconds(1_710_000_000L + seconds)

private fun reconfSettings(model: String = "model-1"): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId(model))),
)

private fun reconfUser(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun JdbcTransaction.outboxCommandIds(agent: AgentId): List<String> {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        "SELECT command_id FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id ASC",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getString(1)) }
        }
    }
}

private fun JdbcTransaction.scheduledJobCount(): Int {
    val jdbc = connection.connection as Connection
    return jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT COUNT(*) FROM scheduled_jobs").use { rs ->
            check(rs.next())
            rs.getInt(1)
        }
    }
}

private fun JdbcTransaction.readFrontierSql(agent: AgentId, throughIndex: Long): String {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement("SELECT agent_history_frontier(?, ?)").use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.setLong(2, throughIndex)
        stmt.executeQuery().use { rs ->
            check(rs.next())
            rs.getString(1)
        }
    }
}

private fun JdbcTransaction.insertOutboxRow(
    agent: AgentId,
    commandId: String,
    control: TurnControl,
    createdAt: Instant,
    claimToken: String? = null,
    claimUntil: Instant? = null,
) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, claim_token, claim_until, created_at)
        VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.setString(2, commandId)
        stmt.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), control))
        stmt.setString(4, claimToken)
        stmt.setObject(5, claimUntil?.toJavaInstant()?.atOffset(ZoneOffset.UTC))
        stmt.setObject(6, createdAt.toJavaInstant().atOffset(ZoneOffset.UTC))
        stmt.executeUpdate()
    }
}

private suspend fun withReconfTestDb(block: suspend (PostgresDatabase, String) -> Unit) {
    val schema = "reconf_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = pgReconfEnv("HOST") ?: "127.0.0.1",
        port = pgReconfEnv("PORT")?.toInt() ?: 5432,
        database = checkNotNull(pgReconfEnv("DATABASE")),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
    )
    val credentials = PostgresCredentials(
        pgReconfEnv("USER") ?: System.getProperty("user.name"),
        pgReconfEnv("PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            ensureKodexPostgresSchema(db)
            block(db, schema)
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

private fun JdbcTransaction.insertAgentRow(
    id: AgentId,
    settings: KodexAgentSettings,
    parent: AgentId? = null,
) {
    AgentsTable.insert {
        it[agentId] = id.value
        it[parentAgentId] = parent?.value
        it[sessionType] = if (parent == null) PostgresSessionType.Active.wireName else PostgresSessionType.Subagent.wireName
        it[cwdEnvironment] = settings.cwd.environmentId
        it[cwdPath] = settings.cwd.path
        it[providerConfig] = settings.runner.providerConfig
    }
}

internal val postgresReconfigureAndAwaitFenceTest by testSuite(
    testConfig = if (pgReconfEnv("DATABASE").isNullOrBlank()) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("agent_history_position excludes only Repaired, Pruned, and Handoff switch checkpoints and matches InMemory") {
        withReconfTestDb { db, _ ->
            val root = AgentId(1)
            val initial = reconfSettings("m0")
            val switched = reconfSettings("m1")
            db.transaction { insertAgentRow(root, initial) }

            val pg = PostgresAgentStorage.open(db, root)
            val mem = InMemoryKodexAgentStorage.empty(root)
            val both = listOf<MutableKodexAgentStorage>(pg, mem)
            for (store in both) {
                store.commitInitial(store.currentHead().revertClock, listOf(initial), reconfTs(0))
            }

            suspend fun appendBoth(commits: List<AgentCommit>, sec: Long): Long {
                val results = both.map { store ->
                    val (_, f) = store.beginTurn()
                    store.commitIfAt(f.revertClock, f.turnClock, f.mainTrackIndex, commits, reconfTs(sec))
                }
                assertEquals(results[0], results[1])
                return results[0]
            }

            val repaired = CompactionPoint.Repaired(listOf(reconfUser("r")))
            val pruned = CompactionPoint.Pruned(listOf(reconfUser("p")))
            val handoff = CompactionPoint.Handoff(1L, 0)

            // 1. Transparent checkpoints over Empty stay Empty.
            val emptySwitched = appendBoth(listOf(switched, handoff, Continuation.Invalid("switch_llm")), 1)
            assertEquals(AgentState.Empty, mem.getStateAt(mem.currentHead().revertClock, emptySwitched))
            assertEquals(AgentState.Empty, pg.getStateAt(pg.currentHead().revertClock, emptySwitched))
            db.transaction {
                assertEquals(AgentState.Empty, (connection.connection as Connection).readAgentState(root))
                assertEquals("empty", readFrontierSql(root, emptySwitched))
            }

            // 2. Failure preserved across consecutive Repaired -> Pruned -> Handoff checkpoints.
            appendBoth(listOf(Completed.Failure("boom")), 2)
            appendBoth(listOf(switched, repaired, Continuation.Invalid("switch_llm")), 3)
            appendBoth(listOf(switched, pruned, Continuation.Invalid("switch_llm")), 4)
            val afterHandoff = appendBoth(listOf(switched, handoff, Continuation.Invalid("switch_llm")), 5)
            val expectedFailure = AgentState.Completed.Failure("boom", cancelled = false)
            assertEquals(expectedFailure, mem.getStateAt(mem.currentHead().revertClock, afterHandoff))
            assertEquals(expectedFailure, pg.getStateAt(pg.currentHead().revertClock, afterHandoff))
            db.transaction {
                assertEquals(expectedFailure, (connection.connection as Connection).readAgentState(root))
                assertEquals("error", readFrontierSql(root, afterHandoff))
            }

            // 3. Same-group settled StableAwait + transparent Handoff projects to ToolCompleted.
            val settled = StableAwait(
                callId = "aw-sql",
                arguments = AwaitEventArguments("wait", 10),
                result = StableAwaitEventResult.Output(AwaitEventOutput(reconfTs(6), interrupted = true)),
            )
            val sameGroupIdx = appendBoth(
                listOf(Snapshot.PendingTools(emptyList()), settled, switched, handoff, Continuation.Invalid("switch_llm")),
                6,
            )
            assertEquals(AgentState.ToolCompleted, mem.getStateAt(mem.currentHead().revertClock, sameGroupIdx))
            assertEquals(AgentState.ToolCompleted, pg.getStateAt(pg.currentHead().revertClock, sameGroupIdx))
            db.transaction {
                assertEquals(AgentState.ToolCompleted, (connection.connection as Connection).readAgentState(root))
                assertEquals("tool_completed", readFrontierSql(root, sameGroupIdx))
            }

            // 4. Native and Summary still project to Completed.Success.
            val nativeIdx = appendBoth(listOf(CompactionPoint.Native(encryptedContent = "enc")), 7)
            assertEquals(AgentState.Completed.Success, pg.getStateAt(pg.currentHead().revertClock, nativeIdx))
            db.transaction { assertEquals("completed_success", readFrontierSql(root, nativeIdx)) }
            val summaryIdx = appendBoth(listOf(CompactionPoint.Summary("sum")), 8)
            assertEquals(AgentState.Completed.Success, pg.getStateAt(pg.currentHead().revertClock, summaryIdx))
            db.transaction { assertEquals("completed_success", readFrontierSql(root, summaryIdx)) }
        }
    }

    test("expectedPending rejects concurrent drift with full rollback and commits atomically on match") {
        withReconfTestDb { db, schema ->
            val root = AgentId(1)
            val other = AgentId(2)
            val initial = reconfSettings("m0")
            val switched = reconfSettings("m1")
            db.transaction {
                insertAgentRow(root, initial)
                insertAgentRow(other, initial)
            }
            val storage = PostgresAgentStorage.open(db, root)
            storage.commitInitial(storage.currentHead().revertClock, listOf(initial), reconfTs(0))

            val targetEvent = DynamicEventId.Stopped(other, TurnClock(1L)).encode()
            val await = PendingAwait(
                callId = "aw-pg-1",
                arguments = AwaitEventArguments(message = "wait other", timeoutSeconds = 60, eventIds = listOf(targetEvent)),
                timeoutAt = reconfTs(60),
            )
            val (_, f1) = storage.beginTurn()
            val pendingIdx = storage.addPendingIfAt(f1.revertClock, f1.turnClock, await, reconfTs(10))
            db.transaction {
                assertEquals(listOf(root), PostgresEventLedger(this, schema).read(targetEvent)?.listeners)
                assertEquals(1, scheduledJobCount())
            }

            val settled = StableAwait(
                callId = await.callId,
                arguments = await.arguments,
                result = StableAwaitEventResult.Output(AwaitEventOutput(reconfTs(15), interrupted = true)),
            )
            val switchBatch = listOf(
                Snapshot.PendingTools(emptyList()),
                settled,
                switched,
                CompactionPoint.Repaired(listOf(settled)),
                Continuation.Invalid("switch_llm"),
            )

            // 1. Concurrent non-main-track commit moves currentHead > replayThrough -> MainTrackFrontierMismatchException + full rollback.
            val noteIdx = storage.appendMessageCommit("progress", reconfTs(11)).commitIndex
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.commitIfAt(
                    f1.revertClock,
                    f1.turnClock,
                    pendingIdx,
                    switchBatch,
                    reconfTs(15),
                    replayThrough = pendingIdx,
                    expectedPending = listOf(await),
                )
            }
            assertEquals(noteIdx, storage.latestIndex())
            assertEquals(listOf(await), storage.getPendingToolsAtOrNull(noteIdx))
            db.transaction {
                assertEquals(listOf(root), PostgresEventLedger(this, schema).read(targetEvent)?.listeners)
                assertEquals(1, scheduledJobCount())
            }

            // 2. Wrong expectedPending at exact replayThrough -> MainTrackFrontierMismatchException + full rollback.
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.commitIfAt(
                    f1.revertClock,
                    f1.turnClock,
                    pendingIdx,
                    switchBatch,
                    reconfTs(15),
                    replayThrough = noteIdx,
                    expectedPending = emptyList(),
                )
            }
            assertEquals(noteIdx, storage.latestIndex())

            // 3. Concurrent emit + settleBuiltinAwaitsBatchIfAt advances frontier -> stale expectedPending fails cleanly.
            val otherStoppedPayload = DynamicEventRecordPayload(
                ownerAgentId = null,
                authScope = DynamicEventAuthScope(rootAgentId = other, agentId = other),
                body = DynamicEventBody.AgentStopped(other, TurnClock(1L)),
            )
            db.transaction {
                assertTrue(PostgresEventLedger(this, schema).emit(targetEvent, otherStoppedPayload, reconfTs(12)))
                assertEquals(listOf("event:$targetEvent:$root"), outboxCommandIds(root))
            }

            // Emit alone left pending unchanged, so committing with exact head + expectedPending succeeds atomically,
            // clears pending, deletes the unclaimed pure-listener outbox row, and cancels AwaitTimeoutJob!
            val committedIdx = storage.commitIfAt(
                f1.revertClock,
                f1.turnClock,
                pendingIdx,
                switchBatch,
                reconfTs(15),
                replayThrough = noteIdx,
                expectedPending = listOf(await),
            )
            assertEquals(noteIdx + 1, committedIdx)
            assertEquals(emptyList(), storage.getPendingToolsAtOrNull(committedIdx))
            assertEquals(AgentState.ToolCompleted, storage.getStateAt(f1.revertClock, committedIdx))
            db.transaction {
                assertEquals(emptyList(), outboxCommandIds(root))
                assertEquals(0, scheduledJobCount())
            }

            // 4. Stale retry after commit (or after concurrent settlement) throws MainTrackFrontierMismatchException.
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.commitIfAt(
                    f1.revertClock,
                    f1.turnClock,
                    pendingIdx,
                    switchBatch,
                    reconfTs(16),
                    replayThrough = noteIdx,
                    expectedPending = listOf(await),
                )
            }
        }
    }

    test("deleteUnclaimedListenerWakeups deletes only unclaimed single-event pure-listener rows and preserves Owner, claimed, multi-event, and non-target rows") {
        withReconfTestDb { db, _ ->
            val agent = AgentId(1)
            val other = AgentId(2)
            val initial = reconfSettings("m0")
            db.transaction {
                insertAgentRow(agent, initial)
                insertAgentRow(other, initial)
            }

            val evListenerNullOwner = "agent:2:stopped:1"
            val evListenerOtherOwner = "agent:2:completed"
            val evOwnerSameAgent = "agent:3:completed"
            val evOwnerDynamicObserved = "agent:4:stopped:1"
            val evMultiEvent = "agent:5:stopped:1"
            val evClaimed = "agent:6:stopped:1"
            val evOtherTarget = "agent:7:stopped:1"
            val evOtherCompletedTarget = "agent:8:completed"

            db.transaction {
                // 1. Unclaimed pure listener (ownerAgentId = null) -> DELETE
                insertOutboxRow(
                    agent,
                    "event:$evListenerNullOwner:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evListenerNullOwner:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evListenerNullOwner, "stopped")),
                        sourceEventId = "event:$evListenerNullOwner:$agent",
                        ownerAgentId = null,
                    ),
                    reconfTs(1),
                )
                // 2. Unclaimed legacy pure listener (ownerAgentId = other != agent) -> DELETE
                insertOutboxRow(
                    agent,
                    "event:$evListenerOtherOwner:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evListenerOtherOwner:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evListenerOtherOwner, "completed")),
                        sourceEventId = "event:$evListenerOtherOwner:$agent",
                        ownerAgentId = other,
                    ),
                    reconfTs(2),
                )
                // 3. Owner notification with StableSubagentCompletedEvent -> KEEP
                insertOutboxRow(
                    agent,
                    "event:$evOwnerSameAgent:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evOwnerSameAgent:$agent",
                        events = listOf(StableSubagentCompletedEvent(AgentId(3), AgentCompletionOutcome.Success)),
                        sourceEventId = "event:$evOwnerSameAgent:$agent",
                        ownerAgentId = agent,
                    ),
                    reconfTs(3),
                )
                // 4. Owner notification even if body is DynamicEventObserved -> KEEP (ownerAgentId == agent)
                insertOutboxRow(
                    agent,
                    "event:$evOwnerDynamicObserved:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evOwnerDynamicObserved:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evOwnerDynamicObserved, "owner")),
                        sourceEventId = "event:$evOwnerDynamicObserved:$agent",
                        ownerAgentId = agent,
                    ),
                    reconfTs(4),
                )
                // 5. Multi-event Steer -> KEEP
                insertOutboxRow(
                    agent,
                    "event:$evMultiEvent:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evMultiEvent:$agent",
                        events = listOf(
                            Work.Event.DynamicEventObserved(evMultiEvent, "one"),
                            reconfUser("user"),
                        ),
                        sourceEventId = "event:$evMultiEvent:$agent",
                        ownerAgentId = null,
                    ),
                    reconfTs(5),
                )
                // 6. Claimed pure listener (claim_token IS NOT NULL) -> KEEP
                insertOutboxRow(
                    agent,
                    "event:$evClaimed:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evClaimed:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evClaimed, "claimed")),
                        sourceEventId = "event:$evClaimed:$agent",
                        ownerAgentId = null,
                    ),
                    reconfTs(6),
                    claimToken = "claim-1",
                    claimUntil = reconfTs(60),
                )
                // 7. Unclaimed pure listener for a non-removed target -> KEEP
                insertOutboxRow(
                    agent,
                    "event:$evOtherTarget:$agent",
                    TurnControl.Steer(
                        commandId = "event:$evOtherTarget:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evOtherTarget, "other")),
                        sourceEventId = "event:$evOtherTarget:$agent",
                        ownerAgentId = null,
                    ),
                    reconfTs(7),
                )
                // 8. Unclaimed per-commit pure listener for evListenerOtherOwner -> DELETE
                insertOutboxRow(
                    agent,
                    "event:completion-commit:101:$agent",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:101:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evListenerOtherOwner, "completed commit 101")),
                        sourceEventId = "event:completion-commit:101:$agent",
                        ownerAgentId = other,
                    ),
                    reconfTs(8),
                )
                // 9. Unclaimed per-commit Owner notification (StableSubagentCompletedEvent) -> KEEP
                insertOutboxRow(
                    agent,
                    "event:completion-commit:102:$agent",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:102:$agent",
                        events = listOf(StableSubagentCompletedEvent(AgentId(3), AgentCompletionOutcome.Success, completionEventId = evOwnerSameAgent)),
                        sourceEventId = "event:completion-commit:102:$agent",
                        ownerAgentId = agent,
                    ),
                    reconfTs(9),
                )
                // 10. Unclaimed per-commit Owner notification (DynamicEventObserved with ownerAgentId == agent) -> KEEP
                insertOutboxRow(
                    agent,
                    "event:completion-commit:103:$agent",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:103:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evOwnerSameAgent, "owner observed")),
                        sourceEventId = "event:completion-commit:103:$agent",
                        ownerAgentId = agent,
                    ),
                    reconfTs(10),
                )
                // 11. Claimed per-commit pure listener -> KEEP
                insertOutboxRow(
                    agent,
                    "event:completion-commit:104:$agent",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:104:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evListenerOtherOwner, "claimed commit 104")),
                        sourceEventId = "event:completion-commit:104:$agent",
                        ownerAgentId = other,
                    ),
                    reconfTs(11),
                    claimToken = "claim-2",
                    claimUntil = reconfTs(60),
                )
                // 12. Unclaimed per-commit pure listener for another non-removed Completed target -> KEEP
                insertOutboxRow(
                    agent,
                    "event:completion-commit:105:$agent",
                    TurnControl.Steer(
                        commandId = "event:completion-commit:105:$agent",
                        events = listOf(Work.Event.DynamicEventObserved(evOtherCompletedTarget, "other completed")),
                        sourceEventId = "event:completion-commit:105:$agent",
                        ownerAgentId = other,
                    ),
                    reconfTs(12),
                )

                assertEquals(0, deleteUnclaimedListenerWakeups(agent, emptySet()))
                assertEquals(0, deleteUnclaimedListenerWakeups(agent, setOf("agent:99:stopped:1")))
                val deleted = deleteUnclaimedListenerWakeups(
                    agent,
                    setOf(
                        evListenerNullOwner,
                        evListenerOtherOwner,
                        evOwnerSameAgent,
                        evOwnerDynamicObserved,
                        evMultiEvent,
                        evClaimed,
                    ),
                )
                assertEquals(3, deleted)
                assertEquals(
                    listOf(
                        "event:$evOwnerSameAgent:$agent",
                        "event:$evOwnerDynamicObserved:$agent",
                        "event:$evMultiEvent:$agent",
                        "event:$evClaimed:$agent",
                        "event:$evOtherTarget:$agent",
                        "event:completion-commit:102:$agent",
                        "event:completion-commit:103:$agent",
                        "event:completion-commit:104:$agent",
                        "event:completion-commit:105:$agent",
                    ),
                    outboxCommandIds(agent),
                )
            }
        }
    }

    test("subagent ReconfigureExecution(resume=false) with transparent switch checkpoints never emits SubagentCompleted while Summary still emits") {
        withReconfTestDb { db, schema ->
            val root = AgentId(1)
            val child = AgentId(2)
            val initial = reconfSettings("m0")
            val switched = reconfSettings("m1")
            db.transaction {
                insertAgentRow(root, initial)
                insertAgentRow(child, initial, parent = root)
            }
            val childStorage = PostgresAgentStorage.open(db, child)
            childStorage.commitInitial(childStorage.currentHead().revertClock, listOf(initial), reconfTs(0))

            val (_, f1) = childStorage.beginTurn()
            val u1 = childStorage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reconfUser("work")), reconfTs(1))

            // Standalone Repaired, Pruned, Handoff switch batches (resume=false) must NOT emit SubagentCompleted.
            var lastMain = u1
            for ((offset, point) in listOf(
                CompactionPoint.Repaired(listOf(reconfUser("work"))),
                CompactionPoint.Pruned(listOf(reconfUser("work"))),
                CompactionPoint.Handoff(u1, 0),
            ).withIndex()) {
                lastMain = childStorage.commitIfAt(
                    f1.revertClock,
                    f1.turnClock,
                    lastMain,
                    listOf(switched, point, Continuation.Invalid("switch_llm")),
                    reconfTs(2L + offset),
                )
            }

            // AwaitPending settled + Handoff (resume=false) must NOT emit SubagentCompleted.
            val await = PendingAwait("aw-sub", arguments = AwaitEventArguments("wait", 10), timeoutAt = reconfTs(20))
            val pendingIdx = childStorage.addPendingIfAt(f1.revertClock, f1.turnClock, await, reconfTs(5))
            val settled = StableAwait(
                callId = await.callId,
                arguments = await.arguments,
                result = StableAwaitEventResult.Output(AwaitEventOutput(reconfTs(6), interrupted = true)),
            )
            lastMain = childStorage.commitIfAt(
                f1.revertClock,
                f1.turnClock,
                pendingIdx,
                listOf(Snapshot.PendingTools(emptyList()), settled, switched, CompactionPoint.Handoff(pendingIdx, 0), Continuation.Invalid("switch_llm")),
                reconfTs(6),
                replayThrough = pendingIdx,
                expectedPending = listOf(await),
            )
            val completedEventId = DynamicEventId.Completed(child).encode()
            db.transaction {
                assertNull(PostgresEventLedger(this, schema).read(completedEventId)?.payload)
                assertEquals(emptyList(), outboxCommandIds(root))
            }

            // Manual CompactionPoint.Summary (without Resume) STILL emits SubagentCompleted(Success) to parent.
            childStorage.commitIfAt(
                f1.revertClock,
                f1.turnClock,
                lastMain,
                listOf(CompactionPoint.Summary("manual summary")),
                reconfTs(7),
            )
            db.transaction {
                val payload = assertNotNull(PostgresEventLedger(this, schema).read(completedEventId)?.payload)
                val body = payload.body as DynamicEventBody.SubagentCompleted
                assertEquals(AgentCompletionOutcome.Success, body.outcome)
                val sourceEventId = assertNotNull(body.sourceEventId)
                assertTrue(sourceEventId.startsWith("completion-commit:"))
                assertEquals(listOf("event:$sourceEventId:$root"), outboxCommandIds(root))
            }
        }
    }

    test("settleBuiltinAwaitsBatchIfAt deduplicates SubagentCompleted per commit and neither Postgres nor InMemory falls back to completionEventId as source_event_id") {
        withReconfTestDb { db, schema ->
            val root = AgentId(1)
            val child = AgentId(2)
            val initial = reconfSettings("m0")
            db.transaction {
                insertAgentRow(root, initial)
                insertAgentRow(child, initial, parent = root)
            }
            val rootPg = PostgresAgentStorage.open(db, root)
            val childPg = PostgresAgentStorage.open(db, child)
            val rootMem = InMemoryKodexAgentStorage.empty(root)
            rootPg.commitInitial(rootPg.currentHead().revertClock, listOf(initial), reconfTs(0))
            childPg.commitInitial(childPg.currentHead().revertClock, listOf(initial), reconfTs(0))
            rootMem.commitInitial(rootMem.currentHead().revertClock, listOf(initial), reconfTs(0))

            val completedEventId = DynamicEventId.Completed(child).encode()

            // 1. Neither Postgres nor InMemory derives source_event_id from StableSubagentCompletedEvent.completionEventId.
            for (store in listOf<MutableKodexAgentStorage>(rootPg, rootMem)) {
                val (_, f) = store.beginTurn()
                val idx1 = store.commitIfAt(
                    f.revertClock,
                    f.turnClock,
                    f.mainTrackIndex,
                    listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "r0", completedEventId)),
                    reconfTs(1),
                )
                store.commitIfAt(
                    f.revertClock,
                    f.turnClock,
                    idx1,
                    listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Success, null, completedEventId)),
                    reconfTs(2),
                )
                assertTrue(store.findCommittedSourceEventIds(setOf(completedEventId, "event:$completedEventId:$root")).isEmpty())
            }

            // 2. Builtin await settlement deduplicates concurrent emit trailing commit using event:completion-commit:<id>:<root>.
            val (_, rf1) = rootPg.beginTurn()
            val aw1 = PendingAwait(
                callId = "aw-c1",
                arguments = AwaitEventArguments("wait child 1", 60, eventIds = listOf(completedEventId)),
                timeoutAt = reconfTs(100),
            )
            rootPg.addPendingIfAt(rf1.revertClock, rf1.turnClock, aw1, reconfTs(10))

            val (_, cf1) = childPg.beginTurn()
            childPg.commitIfAt(cf1.revertClock, cf1.turnClock, cf1.mainTrackIndex, listOf(Completed.Failure("f1")), reconfTs(11))
            val source1 = db.transaction {
                val body = assertNotNull(PostgresEventLedger(this, schema).read(completedEventId)?.payload?.body as? DynamicEventBody.SubagentCompleted)
                assertNotNull(body.sourceEventId)
            }
            val key1 = "event:$source1:$root"

            val res1 = rootPg.settleBuiltinAwaitsBatchIfAt(
                revertClock = rf1.revertClock,
                turnClock = rf1.turnClock,
                expectedLeaseId = null,
                targets = listOf(aw1),
                trailingCommits = listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "f1", completedEventId)),
                trailingSourceEventIds = mapOf(0 to key1),
                buildCompletedCommit = { record, outcome, pgNow ->
                    val wait = record as PendingAwait
                    val occurred = outcome as? EventOutcome.Occurred
                    StableAwait(
                        wait.callId,
                        wait.itemId,
                        wait.arguments,
                        StableAwaitEventResult.Output(AwaitEventOutput(pgNow, eventId = occurred?.eventId)),
                    )
                },
                timestamp = reconfTs(12),
            )
            assertTrue(res1.resolvedOutcomes[aw1.callId] is EventOutcome.Occurred)
            val afterFirst = rootPg.getCommitsIn(1L..rootPg.latestIndex(), setOf(CommitType.IndexEventSteer))
                .map { it.commit }
                .filterIsInstance<StableSubagentCompletedEvent>()
            // 2 from step 1 + exactly 1 (deduplicated) from res1.
            assertEquals(3, afterFirst.size)
            assertEquals(setOf(key1), rootPg.findCommittedSourceEventIds(setOf(key1, completedEventId, "event:$completedEventId:$root")))

            // 3. Subsequent completion supplements a new StableSubagentCompletedEvent via per-commit key when trailingCommits is empty.
            val (_, cf2) = childPg.beginTurn()
            childPg.commitIfAt(cf2.revertClock, cf2.turnClock, cf2.mainTrackIndex, listOf(Completed.Success), reconfTs(20))
            val source2 = db.transaction {
                val body = assertNotNull(PostgresEventLedger(this, schema).read(completedEventId)?.payload?.body as? DynamicEventBody.SubagentCompleted)
                assertNotNull(body.sourceEventId)
            }
            assertNotEquals(source1, source2)
            val key2 = "event:$source2:$root"

            val aw2 = PendingAwait(
                callId = "aw-c2",
                arguments = AwaitEventArguments("wait child 2", 60, eventIds = listOf(completedEventId)),
                timeoutAt = reconfTs(120),
            )
            rootPg.addPendingIfAt(rf1.revertClock, rf1.turnClock, aw2, reconfTs(21))
            val res2 = rootPg.settleBuiltinAwaitsBatchIfAt(
                revertClock = rf1.revertClock,
                turnClock = rf1.turnClock,
                expectedLeaseId = null,
                targets = listOf(aw2),
                trailingCommits = emptyList(),
                trailingSourceEventIds = emptyMap(),
                buildCompletedCommit = { record, outcome, pgNow ->
                    val wait = record as PendingAwait
                    val occurred = outcome as? EventOutcome.Occurred
                    StableAwait(
                        wait.callId,
                        wait.itemId,
                        wait.arguments,
                        StableAwaitEventResult.Output(AwaitEventOutput(pgNow, eventId = occurred?.eventId)),
                    )
                },
                timestamp = reconfTs(22),
            )
            assertTrue(res2.resolvedOutcomes[aw2.callId] is EventOutcome.Occurred)
            val afterSecond = rootPg.getCommitsIn(1L..rootPg.latestIndex(), setOf(CommitType.IndexEventSteer))
                .map { it.commit }
                .filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(4, afterSecond.size)
            assertEquals(AgentCompletionOutcome.Success, afterSecond.last().outcome)
            assertEquals(setOf(key1, key2), rootPg.findCommittedSourceEventIds(setOf(key1, key2, completedEventId, "event:$completedEventId:$root")))
        }
    }
}
