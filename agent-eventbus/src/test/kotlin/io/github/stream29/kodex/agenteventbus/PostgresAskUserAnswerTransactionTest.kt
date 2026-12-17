package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockDynamicEventsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import org.postgresql.PGConnection
import java.sql.Connection
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val postgresAskUserAnswerTransactionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (mode in AskUserDeliveryMode.entries) {
        test("$mode commits Resolved with its answer head; only the Owner receives a wakeup") {
            withPostgresAgent { db, storage ->
                val ask = storage.createAskUser(pgQuestions, deliveryMode = mode)
                val before = storage.currentHead()
                val expectedHead = before.copy(headIndex = before.headIndex + 1)
                val eventId = DynamicEventId.Resolved(storage.agentId, before.revertClock, ask.askId).encode()
                assertTrue(db.event(eventId).isPlainPending)
                val channel = outboxReadyChannel(db.config.schema)
                val published = mutableListOf<TimelineHead>()
                db.jdbcDataSource.connection.use { listener ->
                    val pg = listener.listen(channel)
                    val transaction = postgresAskUserAnswerTransaction(onAfterCommit = { agentId, head ->
                        assertEquals(storage.agentId, agentId)
                        assertEquals(expectedHead, head)
                        // Read from a fresh transaction, not the connection that wrote the answer.
                        val snapshot = storage.getCommitExact(head.headIndex).single().commit as AskUserSnapshot
                        val answer = assertNotNull(snapshot.entries.single().answer)
                        assertEquals(pgResponse, answer.response)
                        assertEquals(head.revertClock, answer.resolvedEpoch)
                        val event = db.event(eventId)
                        assertEquals(answer.answeredAt, event.occurredAt)
                        assertEquals(
                            DynamicEventRecordPayload(
                                ownerAgentId = agentId.takeIf { mode == AskUserDeliveryMode.SteerTurn },
                                authScope = DynamicEventAuthScope(rootAgentId = agentId, agentId = agentId),
                                body = DynamicEventBody.AskAnswered(
                                    agentId, head.revertClock, ask.askId, pgQuestions, pgResponse, answer.answeredAt,
                                ),
                            ),
                            DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), assertNotNull(event.payloadJson)),
                        )
                        if (mode == AskUserDeliveryMode.SteerTurn) {
                            val id = "event:$eventId:${agentId.value}"
                            assertEquals(
                                listOf(OutboxRow(agentId, id, eventId, TurnControl.Steer(
                                    commandId = id,
                                    targetEpoch = head.revertClock,
                                    events = listOf(StableAskUserEvent(ask.askId, pgQuestions, pgResponse)),
                                    sourceEventId = eventId,
                                    ownerAgentId = agentId,
                                ), deliverImmediately = true)),
                                db.readOutbox(),
                            )
                            val notification = pg.getNotifications(2_000).orEmpty().single()
                            assertEquals(channel, notification.name)
                            assertEquals("", notification.parameter)
                        } else {
                            assertTrue(db.readOutbox().isEmpty())
                            listener.assertNoNotification(pg)
                        }
                        published += head
                    })

                    val answered = transaction.answer(storage, ask.askId, pgResponse, before.revertClock)
                    assertEquals(pgResponse, answered.answer?.response)
                    assertEquals(listOf(expectedHead), published)
                    val committed = db.event(eventId)
                    val outbox = db.readOutbox()
                    assertFailsWith<AskUserAlreadyAnswered> { transaction.answer(storage, ask.askId, pgResponse) }
                    assertEquals(listOf(expectedHead), published)
                    assertEquals(expectedHead, storage.currentHead())
                    assertEquals(committed, db.event(eventId))
                    assertEquals(outbox, db.readOutbox())
                    listener.assertNoNotification(pg)
                    if (mode == AskUserDeliveryMode.SteerTurn) {
                        val wakeups = mutableListOf<AgentId>()
                        InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                            val row = outbox.single()
                            val scope = ControlDeduplicationScope.System
                            assertEquals(ControlAdmission.Accepted, store.enqueueControl(row.agentId, row.control, scope))
                            val queued = store.listControlsWithVersion(row.agentId)
                            assertEquals(listOf(row.control), queued.commands)
                            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(row.agentId, row.control, scope))
                            assertEquals(queued, store.listControlsWithVersion(row.agentId))
                            assertEquals(listOf(storage.agentId), wakeups)
                            assertEquals(expectedHead, storage.currentHead())
                        }
                    }
                }
            }
        }
    }

    test("a failure at commit rolls back the answer, outbox, and notification without publishing a head") {
        withPostgresAgent { db, storage ->
            val ask = storage.createAskUser(pgQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)
            val before = storage.currentHead()
            val eventId = DynamicEventId.Resolved(storage.agentId, before.revertClock, ask.askId).encode()
            val pending = db.event(eventId)
            assertTrue(pending.isPlainPending)
            db.transaction {
                exec(
                    """
                    CREATE FUNCTION reject_answer_wakeup() RETURNS trigger LANGUAGE plpgsql AS
                    'BEGIN RAISE EXCEPTION ''reject answer wakeup at commit''; END;'
                    """.trimIndent(),
                )
                exec(
                    """
                    CREATE CONSTRAINT TRIGGER reject_answer_wakeup
                    AFTER INSERT ON pg_wakeup_outbox DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW EXECUTE FUNCTION reject_answer_wakeup()
                    """.trimIndent(),
                )
            }

            var publications = 0
            val transaction = postgresAskUserAnswerTransaction(onAfterCommit = { _, _ -> publications++ })
            db.jdbcDataSource.connection.use { listener ->
                val pg = listener.listen(outboxReadyChannel(db.config.schema))
                val failure = assertFailsWith<PostgresFailure> { transaction.answer(storage, ask.askId, pgResponse) }
                assertTrue(failure.message.orEmpty().contains("reject answer wakeup at commit"))
                assertEquals(0, publications)
                assertEquals(before, storage.currentHead())
                assertNull(storage.getAskUsersAt(before.headIndex).single().answer)
                assertEquals(pending, db.event(eventId))
                assertTrue(db.readOutbox().isEmpty())
                listener.assertNoNotification(pg)
            }
        }
    }

    for (mode in AskUserDeliveryMode.entries) {
        test("root $mode answer unarchives without changing execution state; duplicate answer after re-archive is a no-op") {
            withPostgresAgent { db, storage ->
                val ask = storage.createAskUser(pgQuestions, deliveryMode = mode)
                db.transaction {
                    exec("UPDATE agents SET session_type = 'Root.Archived', archived_at = TIMESTAMPTZ '2026-01-01T00:00:00Z' WHERE agent_id = 17")
                }

                val transaction = postgresAskUserAnswerTransaction()
                assertEquals(pgResponse, transaction.answer(storage, ask.askId, pgResponse).answer?.response)
                assertEquals("empty" to null, db.readRootStatus(AgentId(17)))

                // Re-archive; answering the same askId again must throw without mutating archived_at.
                db.transaction {
                    exec("UPDATE agents SET session_type = 'Root.Archived', archived_at = TIMESTAMPTZ '2026-01-02T00:00:00Z' WHERE agent_id = 17")
                }
                assertFailsWith<AskUserAlreadyAnswered> { transaction.answer(storage, ask.askId, pgResponse) }
                val (statusAfterDup, archivedAfterDup) = db.readRootStatus(AgentId(17))
                assertEquals("empty", statusAfterDup)
                assertNotNull(archivedAfterDup)
            }
        }
    }

    test("child answer soft-reopens the child without unarchiving its archived root session") {
        withPostgresAgent { db, _ ->
            db.transaction {
                exec(
                    """
                    INSERT INTO agents (agent_id, session_type, parent_agent_id, name, cwd_environment, cwd_path, provider_config)
                    VALUES (18, 'Subagent', 17, 'child', 'test-env', '/work', '{"type":"acp","clientConfigId":"test-acp"}')
                    """.trimIndent(),
                )
            }
            val childStorage = PostgresAgentStorage.open(db, AgentId(18))
            childStorage.initialize(pgTestSettings("child"))
            val ask = childStorage.createAskUser(pgQuestions, deliveryMode = AskUserDeliveryMode.SteerTurn)
            db.transaction {
                val result = markAgentCompletedInTransaction(childStorage.agentId, AgentCompletionOutcome.Success, null, db.config.schema)
                assertTrue(assertNotNull(result).transitioned)
                exec("UPDATE agents SET session_type = 'Root.Archived', archived_at = TIMESTAMPTZ '2026-01-01T00:00:00Z' WHERE agent_id = 17")
            }

            val transaction = postgresAskUserAnswerTransaction()
            assertEquals(pgResponse, transaction.answer(childStorage, ask.askId, pgResponse).answer?.response)

            val childStatus = db.suspendTransaction {
                exec("SELECT agent_history_frontier(18)") { rows ->
                    check(rows.next())
                    rows.getString(1)
                }
            }
            assertEquals("resuming", childStatus)
            assertEquals(StableAgentReopened(), childStorage.getCommitExact(childStorage.latestIndex() - 1).single().commit)
            val (_, rootArchivedAt) = db.readRootStatus(AgentId(17))
            assertNotNull(rootArchivedAt, "Child answer must not unarchive the root session")
        }
    }
}

private val pgQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("choice", "Color", "Pick a color")))
private val pgResponse = RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("blue"))))
private fun pgTestSettings(name: String): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/work"),
    name = name,
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("test-acp")),
)

private data class OutboxRow(
    val agentId: AgentId,
    val commandId: String,
    val eventId: String,
    val control: TurnControl,
    val deliverImmediately: Boolean,
)

private suspend fun PostgresDatabase.event(id: String) = suspendTransaction {
    lockDynamicEventsAscending(listOf(id)).getValue(id)
}

private suspend fun PostgresDatabase.readRootStatus(rootAgentId: AgentId): Pair<String, String?> = suspendTransaction {
    checkNotNull(exec(
        """
        SELECT agent_history_frontier(agent_id), archived_at::text
        FROM agents WHERE agent_id = ${rootAgentId.value} AND parent_agent_id IS NULL
        """.trimIndent(),
    ) { rows ->
        check(rows.next())
        rows.getString(1) to rows.getString(2)
    })
}

private suspend fun PostgresDatabase.readOutbox(): List<OutboxRow> = suspendTransaction {
    checkNotNull(exec(
        "SELECT agent_id, command_id, event_id, payload_json, next_attempt_at <= statement_timestamp() FROM pg_wakeup_outbox",
    ) { rows ->
        buildList {
            while (rows.next()) add(OutboxRow(
                AgentId(rows.getInt(1)),
                rows.getString(2),
                rows.getString(3),
                TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(4)),
                rows.getBoolean(5),
            ))
        }
    })
}

private fun Connection.listen(channel: String): PGConnection {
    createStatement().use { it.execute("LISTEN $channel") }
    return unwrap(PGConnection::class.java)
}

private fun Connection.assertNoNotification(pg: PGConnection) {
    // A round trip also processes any notification already queued on the connection.
    createStatement().use { it.execute("SELECT 1") }
    assertTrue(pg.notifications.orEmpty().isEmpty())
}

private suspend fun withPostgresAgent(block: suspend (PostgresDatabase, PostgresAgentStorage) -> Unit) {
    val config = PostgresConfig(
        host = System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
            ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL eventbus tests."),
        database = System.getenv("KODEX_TEST_PG_DB") ?: "kodex_test",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 2, minimumIdle = 0),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: "kodex_app",
        System.getenv("KODEX_TEST_PG_PASSWORD") ?: "kodex_app_secret_pw",
    )
    val schema = "test_eventbus_${Random.nextLong().toULong().toString(16)}"
    PostgresDatabase.open(config, credentials).use { admin ->
        admin.transaction { exec("CREATE SCHEMA $schema") }
        try {
            PostgresDatabase.open(config.copy(schema = schema), credentials).use { db ->
                initializeKodexPostgresSchema(db)
                db.transaction {
                    exec(
                        """
                        INSERT INTO agents (agent_id, session_type, name, cwd_environment, cwd_path, provider_config)
                        VALUES (17, 'Root.Active', 'root', 'test-env', '/work', '{"type":"acp","clientConfigId":"test-acp"}')
                        """.trimIndent(),
                    )
                }
                val storage = PostgresAgentStorage.open(db, AgentId(17))
                storage.initialize(pgTestSettings("root"))
                block(db, storage)
            }
        } finally {
            admin.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}
