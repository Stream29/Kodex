package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthorizer
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitAttachmentStore
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.RegisterExternalWaitResult
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.collectExpiredEventsAndAwaitsInTx
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

private val child = AgentId(2)
private val completed = DynamicEventId.Completed(child).encode()
private val firstResult = StableAgentCompleted(AgentCompletionOutcome.Failure, "R1")
private val nextResult = StableAgentCompleted(AgentCompletionOutcome.Success)

private fun EventOutcome?.completion(expected: StableAgentCompleted): String {
    val event = assertIs<EventOutcome.Occurred>(this)
    assertEquals(completed, event.eventId)
    val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), event.payloadJson)
    val body = assertIs<DynamicEventBody.SubagentCompleted>(payload.body)
    assertEquals(child, body.childAgentId)
    assertEquals(expected.outcome, body.outcome)
    assertEquals(expected.reason, body.reason)
    return assertNotNull(body.sourceEventId)
}

private class CompletionFixture(val db: PostgresDatabase, val storage: PostgresAgentStorage) {
    private val waits = EventAwaitAttachmentStore(db)

    suspend fun register() = waits.registerExternalWait(
        principal = "observer", rawEventIds = listOf(completed), timeoutDuration = null,
        authorizer = DynamicEventAuthorizer { _, _, _, agent -> agent == child },
        attachHandle = UUID.randomUUID().toString(),
    )

    suspend fun inspect(wait: RegisterExternalWaitResult.Attached) =
        waits.inspectAndResolveExternalOrAskWait(wait.record.awaitId, wait.ticket)

    fun count(query: String): Int = db.transaction {
        (connection.connection as Connection).createStatement().use { stmt ->
            stmt.executeQuery(query).use { rows -> check(rows.next()); rows.getInt(1) }
        }
    }

    fun seedLegacyOccurrence() = db.transaction {
        exec(
            """
            INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline)
            SELECT '$completed', payload_json, occurred_at, deadline
            FROM dynamic_events WHERE event_id LIKE 'completion-commit:%'
            """.trimIndent(),
        )
    }
}

// Opt in with a local database where the test role can create an isolated schema.
private val testDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private suspend fun withCompletedChild(block: suspend CompletionFixture.() -> Unit) {
    val schema = "completion_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(testDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 1),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            db.transaction {
                exec(
                    """
                    INSERT INTO agents (agent_id, parent_agent_id, session_type, cwd_environment, cwd_path, provider_config)
                    VALUES (1, NULL, 'Root.Active', 'test', '/', '{"type":"responses","providerId":"test"}'),
                           (2, 1, 'Subagent', 'test', '/', '{"type":"responses","providerId":"test"}')
                    """.trimIndent(),
                )
            }
            val storage = PostgresAgentStorage.open(db, child)
            val first = storage.beginTurn().second
            storage.commitIfAt(first.revertClock, first.turnClock, first.mainTrackIndex, listOf(firstResult))
            assertTrue(storage.stopTurn(first.turnClock))
            CompletionFixture(db, storage).block()
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

val postgresCompletionWaitTest by testSuite(
    testConfig = if (testDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("stopped result is immediate; a running turn waits for the new commit despite legacy rows") {
        withCompletedChild {
            val original = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(firstResult)
            seedLegacyOccurrence()
            val run = storage.beginTurn().second
            assertEquals(0, count("SELECT count(*) FROM dynamic_events WHERE event_id = '$completed'"))
            seedLegacyOccurrence()
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            assertNull(inspect(wait))
            storage.commitIfAt(run.revertClock, run.turnClock, run.mainTrackIndex, listOf(StableResume()))
            storage.commitIfAt(run.revertClock, run.turnClock, null, listOf(nextResult))
            assertNotEquals(original, inspect(wait).completion(nextResult))
            assertTrue(storage.stopTurn(run.turnClock))
        }
    }

    test("only the current stop settles an unchanged completion and never repeats parent delivery") {
        withCompletedChild {
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            val replacement = storage.beginTurn().second
            assertFalse(db.settleAgentStop(child, run.turnClock))
            assertNull(inspect(wait))
            assertTrue(storage.stopTurn(replacement.turnClock))
            assertFalse(storage.stopTurn(replacement.turnClock))
            inspect(wait).completion(firstResult)
            assertEquals(1, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1"))
        }
    }

    test("watchdog recovers the original commit after GC without reviving the owner") {
        withCompletedChild {
            val original = assertIs<RegisterExternalWaitResult.ImmediateResult>(register()).outcome.completion(firstResult)
            db.transaction {
                exec("DELETE FROM pg_wakeup_outbox WHERE agent_id = 1")
                collectExpiredEventsAndAwaitsInTx(pgClockTimestamp() + 2.days)
            }
            assertEquals(0, count("SELECT count(*) FROM dynamic_events WHERE event_id = '$original'"))
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            assertTrue(db.settleAgentStop(child, run.turnClock))
            val event = assertIs<EventOutcome.Occurred>(inspect(wait))
            assertEquals(original, event.completion(firstResult))
            assertNull(event.ownerAgentId)
            assertEquals(0, count("SELECT count(*) FROM pg_wakeup_outbox WHERE agent_id = 1"))
            assertEquals(0, count("SELECT count(*) FROM event_interests WHERE owner_agent_id = 1"))
        }
    }

    test("parking on an await keeps completion pending until a later turn actually completes") {
        withCompletedChild {
            val run = storage.beginTurn().second
            val wait = assertIs<RegisterExternalWaitResult.Attached>(register())
            storage.commitIfAt(run.revertClock, run.turnClock, run.mainTrackIndex, listOf(StableResume()))
            val intent = PendingAwaitIntent("park", arguments = AwaitEventArguments("Wait for input", 60))
            storage.commitIfAt(
                run.revertClock, run.turnClock, null, emptyList(), pendingDrafts = listOf(PendingToolDraft.Await(intent)),
            )
            assertIs<AgentState.AwaitPending>(db.transaction { (connection.connection as Connection).readAgentState(child) })
            assertTrue(storage.stopTurn(run.turnClock))
            assertNull(inspect(wait))
            val next = storage.beginTurn().second
            storage.commitIfAt(next.revertClock, next.turnClock, next.mainTrackIndex, listOf(UnstableSnapshot(emptyList())))
            storage.commitIfAt(next.revertClock, next.turnClock, null, listOf(nextResult))
            inspect(wait).completion(nextResult)
            assertTrue(storage.stopTurn(next.turnClock))
        }
    }
}
