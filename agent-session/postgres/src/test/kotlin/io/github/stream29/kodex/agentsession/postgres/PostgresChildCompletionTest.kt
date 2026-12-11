package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markChildCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import org.postgresql.PGConnection
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val postgresChildCompletionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("child completion, parent outbox and notification commit or roll back together") {
        withIsolatedSessionPostgres { db ->
            val cwd = AgentCwd("daemon", "/completion")
            val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
            val (parent, child) = db.transaction {
                val parentId = createRoot(cwd, provider)
                parentId to createChild(parentId, cwd, provider).agentId
            }
            val commandId = "agent:${child.value}:completed"
            val channel = outboxReadyChannel(db.config.schema)
            db.jdbcDataSource.connection.use { listener ->
                listener.createStatement().use { it.execute("LISTEN $channel") }
                try {
                    val pg = listener.unwrap(PGConnection::class.java)
                    db.transaction {
                        exec("UPDATE agents SET cache_nonce = 7 WHERE agent_id = ${parent.value}")
                        exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_wake CHECK (agent_id <> ${parent.value})")
                    }
                    assertFailsWith<PostgresFailure> { db.transaction { markChildCompleted(child) } }
                    db.transaction {
                        assertFalse(assertNotNull(get(child)).completed)
                        assertEquals(0, exec("SELECT count(*) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) })
                        exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_wake")
                    }
                    assertFailsWith<IllegalStateException> {
                        db.transaction {
                            assertEquals(parent, markChildCompleted(child))
                            error("Roll back after enqueue and notify")
                        }
                    }
                    assertTrue(pg.getNotifications(100).orEmpty().isEmpty())
                    assertEquals(parent, db.transaction { markChildCompleted(child) })
                    assertNull(db.transaction { markChildCompleted(child) })
                    assertEquals(listOf(channel to ""), pg.getNotifications(5_000).orEmpty().map { it.name to it.parameter })
                    db.transaction {
                        assertTrue(assertNotNull(get(child)).completed)
                        exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox") {
                            assertTrue(it.next())
                            assertEquals(parent.value, it.getInt(1))
                            assertEquals(commandId, it.getString(2))
                            val command = assertIs<TurnControl.Steer>(
                                TurnControlJson.decodeFromString(TurnControl.serializer(), it.getString(3)),
                            )
                            assertEquals(commandId, command.commandId)
                            assertEquals(RevertClock(7), command.targetEpoch)
                            assertEquals(listOf(StableSubagentCompletedEvent(child)), command.events)
                            assertFalse(it.next())
                        }
                    }
                } finally {
                    listener.createStatement().use { it.execute("UNLISTEN $channel") }
                }
            }
        }
    }
}
