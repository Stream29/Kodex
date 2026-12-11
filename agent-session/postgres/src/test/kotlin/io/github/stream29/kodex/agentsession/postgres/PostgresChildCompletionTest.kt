package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markChildCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouter
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouterNotifications
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val postgresChildCompletionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("runtime EventRouter keeps cancellation scoped and observes durable winners") {
        withIsolatedSessionPostgres { db ->
            coroutineScope {
                val router = EventRouter(db)
                EventRouterNotifications(db, router, this).use { notifications ->
                    val runtime = PostgresRuntimeEventRouter(db, router, notifications)
                    val agentId = db.transaction {
                        createRoot(
                            AgentCwd("daemon", "/await"),
                            AgentProviderConfig.Responses("fixture", OpenAiModelId("test")),
                        )
                    }
                    val target = AwaitTarget(agentId, RevertClock(1), "first")
                    val first = EventSelectionRequest(UUID.randomUUID().toString(), setOf("first"), null, target)
                    val second = EventSelectionRequest(
                        UUID.randomUUID().toString(), setOf("second"), null, target.copy(pendingCallId = "second"),
                    )
                    assertEquals(EventSelection.Pending, runtime.await(first))
                    assertEquals(EventSelection.Pending, runtime.await(second))
                    runtime.cancelWaitersForAgent(agentId, target)
                    assertEquals(EventSelection.Cancelled, runtime.observe(first.groupId).first())
                    val payload = JsonPrimitive("won")
                    runtime.emit("second", payload)
                    assertEquals(listOf(EventSelection.Won.Event("second", payload)), withTimeout(5_000) {
                        runtime.observe(second.groupId).take(2).toList()
                    })
                    val timeout = EventSelectionRequest(
                        UUID.randomUUID().toString(), emptySet(), Instant.fromEpochSeconds(0), null,
                    )
                    assertEquals(EventSelection.Won.Timeout, runtime.await(timeout))
                }
            }
        }
    }

    test("completion, event, and parent outbox commit or roll back together") {
        withIsolatedSessionPostgres { db ->
            val router = EventRouter(db)
            val cwd = AgentCwd("daemon", "/completion")
            val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
            val (parent, child) = db.transaction {
                val parentId = createRoot(cwd, provider)
                parentId to createChild(parentId, cwd, provider).agentId
            }
            val eventKey = "agent:${child.value}:completed"
            val group = "eb1d020f-a70f-4d72-a425-711aa8f28c93"
            db.transaction {
                exec("""
                    INSERT INTO await_select_groups (select_group_id, status, created_at, updated_at)
                    VALUES ('$group', 'PENDING', now(), now())
                """.trimIndent())
                exec("""
                    INSERT INTO pending_event_waiters (id, select_group_id, event_key, created_at)
                    VALUES ('0cb60b98-a316-4f05-87ff-bc12eff9c263', '$group', '$eventKey', now())
                """.trimIndent())
                exec("ALTER TABLE pg_wakeup_outbox ADD CONSTRAINT reject_parent_wake CHECK (agent_id <> ${parent.value})")
            }
            assertFailsWith<PostgresFailure> { db.transaction { markChildCompleted(child, router::emitInTransaction) } }
            db.transaction {
                assertFalse(assertNotNull(get(child)).completed)
                assertEquals(0, exec("SELECT count(*) FROM event_promises") { it.next(); it.getInt(1) })
                assertEquals("PENDING", exec("SELECT status FROM await_select_groups") { it.next(); it.getString(1) })
                exec("ALTER TABLE pg_wakeup_outbox DROP CONSTRAINT reject_parent_wake")
            }
            assertEquals(parent, db.transaction { markChildCompleted(child, router::emitInTransaction) })
            assertNull(db.transaction { markChildCompleted(child, router::emitInTransaction) })
            db.transaction {
                assertTrue(assertNotNull(get(child)).completed)
                assertEquals("RESOLVED", exec("SELECT status FROM event_promises WHERE event_key = '$eventKey'") {
                    it.next(); it.getString(1)
                })
                assertEquals("WON", exec("SELECT status FROM await_select_groups") { it.next(); it.getString(1) })
                assertEquals(0, exec("SELECT count(*) FROM pending_event_waiters") { it.next(); it.getInt(1) })
                exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox") {
                    assertTrue(it.next())
                    assertEquals(parent.value, it.getInt(1))
                    assertEquals(eventKey, it.getString(2))
                    val command = TurnControlJson.decodeFromString(TurnControl.serializer(), it.getString(3))
                    assertEquals(listOf(StableSubagentCompletedEvent(child)), (command as TurnControl.Steer).events)
                    assertFalse(it.next())
                }
            }
        }
    }
}
