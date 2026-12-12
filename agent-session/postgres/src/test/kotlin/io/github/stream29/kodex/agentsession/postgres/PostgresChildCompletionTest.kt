package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.reopenAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentCompletion
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import org.postgresql.PGConnection
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val postgresChildCompletionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("child completion, AskUser cancellation, delayed timeout deletion and notification commit or roll back together") {
        withIsolatedSessionPostgres { db ->
            val cwd = AgentCwd("daemon", "/completion")
            val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
            val (parent, child) = db.transaction {
                val parentId = createRoot(cwd, provider)
                parentId to createChild(parentId, cwd, provider).agentId
            }
            val storage = PostgresAgentStorage(db, child)
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?")))
            val ask = storage.createAskUser(questions)
            val timeoutId = "await-timeout:0:parked"
            db.transaction {
                exec("""
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at, deliver_after)
                    VALUES (${child.value}, '$timeoutId', '{}', now(), now() + interval '1 hour')
                """.trimIndent())
            }
            val channel = outboxReadyChannel(db.config.schema)
            db.jdbcDataSource.connection.use { listener ->
                listener.createStatement().use { it.execute("LISTEN $channel") }
                try {
                    val pg = listener.unwrap(PGConnection::class.java)
                    db.transaction {
                        exec("UPDATE agents SET cache_nonce = 7 WHERE agent_id = ${parent.value}")
                        exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_wake CHECK (agent_id <> ${parent.value})")
                    }
                    assertFailsWith<PostgresFailure> { db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) } }
                    db.transaction {
                        assertFalse(assertNotNull(get(child)).completed)
                        assertEquals(1, exec("SELECT count(*) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) })
                        exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_wake")
                    }
                    assertFailsWith<IllegalStateException> {
                        db.transaction {
                            assertEquals(
                                PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = true),
                                markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null),
                            )
                            error("Roll back after enqueue and notify")
                        }
                    }
                    assertTrue(pg.getNotifications(100).orEmpty().isEmpty())
                    assertEquals(ask, storage.getAskUsersAt(Int.MAX_VALUE).single())
                    assertEquals(1, db.transaction {
                        exec("SELECT count(*) FROM pg_wakeup_outbox WHERE command_id = '$timeoutId'") { it.next(); it.getInt(1) }
                    })
                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = true),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) },
                    )
                    assertEquals(
                        PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = false, askUsersCancelled = false),
                        db.transaction { markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null) },
                    )
                    assertEquals(AskUserCancellationReason.AgentCompleted,
                        storage.getAskUsersAt(Int.MAX_VALUE).single().cancelled?.reason)
                    assertEquals(listOf(channel to ""), pg.getNotifications(5_000).orEmpty().map { it.name to it.parameter })
                    db.transaction {
                        assertTrue(assertNotNull(get(child)).completed)
                        exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox") {
                            assertTrue(it.next())
                            assertEquals(parent.value, it.getInt(1))
                            val commandId = it.getString(2)
                            assertTrue(commandId.startsWith("agent:${child.value}:completed:"))
                            val command = assertIs<TurnControl.Steer>(
                                TurnControlJson.decodeFromString(TurnControl.serializer(), it.getString(3)),
                            )
                            assertEquals(commandId, command.commandId)
                            assertEquals(RevertClock(7), command.targetEpoch)
                            assertEquals(listOf(StableSubagentCompletedEvent(child)), command.events)
                            assertFalse(it.next())
                        }
                    }
                    db.transaction {
                        assertFalse(reopenAgent(parent))
                        assertTrue(reopenAgent(child))
                        assertFalse(reopenAgent(child))
                        assertEquals(
                            PostgresAgentCompletion(AgentCompletionOutcome.Success, transitioned = true, askUsersCancelled = false),
                            markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null),
                        )
                        assertEquals(2, exec("SELECT count(DISTINCT command_id) FROM pg_wakeup_outbox") { it.next(); it.getInt(1) })
                    }
                } finally {
                    listener.createStatement().use { it.execute("UNLISTEN $channel") }
                }
            }
        }
    }

    test("a completed direct parent is not notified when its child completes") {
        withIsolatedSessionPostgres { db ->
            db.transaction {
                val cwd = AgentCwd("daemon", "/completion")
                val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
                val root = createRoot(cwd, provider)
                val parent = createChild(root, cwd, provider).agentId
                val child = createChild(parent, cwd, provider).agentId
                assertTrue(assertNotNull(markAgentCompletedInTransaction(parent, AgentCompletionOutcome.Success, null)).transitioned)
                assertTrue(assertNotNull(markAgentCompletedInTransaction(child, AgentCompletionOutcome.Success, null)).transitioned)
                assertTrue(assertNotNull(get(child)).completed)
                assertEquals(listOf(root.value), exec("SELECT agent_id FROM pg_wakeup_outbox") {
                    buildList { while (it.next()) add(it.getInt(1)) }
                })
            }
        }
    }
}
