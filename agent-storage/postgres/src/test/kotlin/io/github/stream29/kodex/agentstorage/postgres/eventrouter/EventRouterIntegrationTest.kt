package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.insertTestAgent
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.net.Socket
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val eventRouterIntegrationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("out-of-order registrations, competing emitters and durable deadlines leave exactly one winner") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 10) { db ->
            coroutineScope {
                db.transaction { insertTestAgent(1) }
                val router = EventRouter(db)
                EventRouterNotifications(db, router, this).use { notifications ->
                    EventRouterWorkers(db, router, this, notifications).use {
                        val start = CompletableDeferred<Unit>()
                        val groups = List(96) { UUID.randomUUID() }
                        val keys = listOf("left", "right", "never")
                        val requests = groups.mapIndexed { index, id ->
                            async(Dispatchers.Default) {
                                start.await()
                                val members = if (index % 3 == 0) listOf("never")
                                else if (index % 2 == 0) keys else keys.reversed()
                                router.await(EventAwaitRequest(
                                    id, members, AgentId(1), 1, "call-$index",
                                    timeoutAt = Clock.System.now() + 400.milliseconds,
                                ))
                            }
                        }
                        val producers = listOf("left", "right").map { key ->
                            async { start.await(); delay(30.milliseconds); router.emit(key, JsonPrimitive(key)) }
                        }
                        start.complete(Unit)
                        withTimeout(15.seconds) {
                            requests.awaitAll()
                            producers.awaitAll()
                            val winners = groups.map { id -> async { winner(router, notifications, id) } }.awaitAll()
                            assertTrue(winners.any { it.eventKey == EventRouter.TIMEOUT_EVENT_KEY })
                            assertTrue(winners.any { it.eventKey in listOf("left", "right") })
                        }
                        assertEquals(0, db.count("pending_event_waiters"))
                        assertEquals(groups.size, db.count("pg_wakeup_outbox"))
                        assertEquals(groups.size, db.count("await_select_groups", "status = 'WON'"))
                    }
                }
            }
        }
    }

    test("transaction rollback leaves neither a winner nor an outbox; committed winner survives dispatcher restart") {
        withIsolatedPostgresDatabaseSuspend { db ->
            coroutineScope {
                db.transaction { insertTestAgent(1) }
                val router = EventRouter(db)
                val id = UUID.randomUUID()
                router.await(EventAwaitRequest(id, listOf("crash"), AgentId(1), 1, "pending-1"))
                assertFailsWith<IllegalStateException> {
                    db.suspendTransaction {
                        router.emitInTransaction(this, "crash", JsonPrimitive("ready"))
                        error("crash before commit")
                    }
                }
                assertEquals(EventSelectResult.Pending, router.read(id))
                assertEquals(0, db.count("pg_wakeup_outbox"))
                router.emit("crash", JsonPrimitive("ready"))
                assertEquals(0, db.count("pending_event_waiters"))
                assertEquals(1, db.count("pg_wakeup_outbox"))
                val listKey = "t11a:$id:controls"
                val seenKey = "t11a:$id:seen"
                val attempts = CompletableDeferred<Unit>()
                val recovered = CompletableDeferred<WakeupOutboxEntry>()
                val script = """
                    if redis.call('SADD',KEYS[2],ARGV[1]) == 1 then
                        redis.call('RPUSH',KEYS[1],ARGV[2])
                    end
                    return 1
                """.trimIndent()
                suspend fun deliver(row: WakeupOutboxEntry) {
                    assertEquals("1", redis("EVAL", script, "2", listKey, seenKey, row.commandId, row.payload.toString()))
                }
                try {
                    EventRouterNotifications(db, router, this).use { notifications ->
                        EventRouterWorkers(db, router, this, notifications, delivery = {
                            deliver(it)
                            attempts.complete(Unit)
                            error("receipt lost after Redis admission")
                        }).use {
                            withTimeout(10.seconds) { attempts.await() }
                        }
                        assertEquals(1, db.count("pg_wakeup_outbox"))
                        EventRouterWorkers(db, router, this, notifications, delivery = {
                            deliver(it)
                            recovered.complete(it)
                        }, outboxSweepInterval = 30.milliseconds).use {
                            withTimeout(10.seconds) {
                                val row = recovered.await()
                                assertEquals(id.toString(), row.commandId)
                                assertEquals(JsonPrimitive("pending-1"), row.payload.jsonObject["pendingCallId"])
                                assertEquals(JsonPrimitive(1), row.payload.jsonObject["epoch"])
                                while (db.count("pg_wakeup_outbox") != 0) delay(10.milliseconds)
                            }
                        }
                    }
                    assertEquals("1", redis("LLEN", listKey))
                } finally {
                    redis("DEL", listKey, seenKey)
                }
            }
        }
    }

    test("revert cancels old waiters and isolates a reused AskUser ID") {
        withIsolatedPostgresDatabaseSuspend { db ->
            db.transaction { insertTestAgent(1) }
            val agent = AgentId(1)
            val router = EventRouter(db)
            val oldKey = EventRouter.askUserAnsweredEventKey(agent, 1, "reused")
            val newKey = EventRouter.askUserAnsweredEventKey(agent, 2, "reused")
            val old = UUID.randomUUID()
            router.emit(oldKey, JsonPrimitive("old answer"))
            val abandoned = UUID.randomUUID()
            router.await(EventAwaitRequest(abandoned, listOf("never"), agent, 1, "abandoned"))
            assertEquals(EventSelectResult.Won(oldKey, JsonPrimitive("old answer")),
                router.await(EventAwaitRequest(old, listOf(oldKey))))
            db.suspendTransaction {
                exec("UPDATE agents SET cache_nonce = 2 WHERE agent_id = 1")
                assertEquals(1, router.cancelWaitersForAgentInTransaction(this, agent))
            }
            assertEquals(EventSelectResult.Cancelled, router.read(abandoned))
            val next = UUID.randomUUID()
            assertEquals(EventSelectResult.Pending, router.await(EventAwaitRequest(next, listOf(newKey), agent, 2, "new")))
            router.emit(oldKey, JsonPrimitive("old answer"))
            assertEquals(EventSelectResult.Pending, router.read(next))
            router.emit(newKey, JsonPrimitive("new answer"))
            assertEquals(EventSelectResult.Won(newKey, JsonPrimitive("new answer")), router.read(next))
        }
    }

    test("a stale stopped edge cannot win during the next turn with the same cache nonce") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val router = EventRouter(db)
            val firstKey = "agent:1:turn:20:stopped"
            val secondKey = "agent:1:turn:21:stopped"
            val id = UUID.randomUUID()
            router.await(EventAwaitRequest(id, listOf(firstKey)))
            router.emit(firstKey, JsonNull)
            assertEquals(EventSelectResult.Pending, router.read(id))
            assertEquals(EventSelectResult.Pending, router.rearm(id, firstKey, secondKey))
            router.emit(firstKey, JsonNull)
            assertEquals(EventSelectResult.Pending, router.read(id))
            router.emit(secondKey, JsonNull)
            val stopped = EventSelectResult.Won(secondKey, JsonPrimitive("cache-nonce=7"))
            assertEquals(stopped, router.resolve(id, secondKey, stopped.payload))
            assertEquals(stopped, router.read(id))
        }
    }

    test("an SSE segment heartbeats and reconnects to the same durable winner") {
        withIsolatedPostgresDatabaseSuspend { db ->
            coroutineScope {
                val router = EventRouter(db)
                val id = UUID.randomUUID()
                val deadline = Clock.System.now() + 10.seconds
                val request = EventAwaitRequest(id, listOf("ready"), timeoutAt = deadline, expiresAt = deadline + 10.seconds)
                router.await(request)
                EventRouterNotifications(db, router, this).use { notifications ->
                    val first = eventWaitSegment(
                        id, deadline, shutdown = null, maxSegment = 80.milliseconds, heartbeat = 15.milliseconds,
                    ) { winner(router, notifications, id) }.toList()
                    assertTrue(first.dropLast(1).any { it == EventWaitFrame.KeepAlive })
                    assertEquals(": keepalive\n\n", EventWaitFrame.KeepAlive.toSse())
                    val reconnect = assertIs<EventWaitFrame.Reconnect>(first.last())
                    assertEquals(id, reconnect.selectGroupId)
                    assertTrue(reconnect.toSse().startsWith("event: reconnect\ndata: "))
                    assertEquals(EventSelectResult.Pending, router.read(id))
                    router.emit("ready", JsonPrimitive("selected once"))
                    val result = router.await(request)
                    assertEquals(EventSelectResult.Won("ready", JsonPrimitive("selected once")), result)
                    assertEquals<List<EventWaitFrame<EventSelectResult>>>(listOf(EventWaitFrame.Result(result)), eventWaitSegment(
                        reconnect.selectGroupId, deadline, shutdown = null,
                    ) { winner(router, notifications, id) }.toList())
                }
            }
        }
    }

    test("an earlier registered deadline interrupts the sleeping timer and terminal groups expire") {
        withIsolatedPostgresDatabaseSuspend { db ->
            coroutineScope {
                val router = EventRouter(db)
                EventRouterNotifications(db, router, this).use { notifications ->
                    EventRouterWorkers(db, router, this, notifications).use {
                        router.await(EventAwaitRequest(UUID.randomUUID(), emptyList(), timeoutAt = Clock.System.now() + 20.seconds))
                        delay(50.milliseconds)
                        val id = UUID.randomUUID()
                        val timeout = Clock.System.now() + 120.milliseconds
                        router.await(EventAwaitRequest(id, emptyList(), timeoutAt = timeout, expiresAt = timeout + 400.milliseconds))
                        withTimeout(2.seconds) {
                            assertEquals(EventSelectResult.Won(EventRouter.TIMEOUT_EVENT_KEY, JsonNull), winner(router, notifications, id))
                            while (router.read(id) != null) delay(10.milliseconds)
                        }
                        assertNull(router.read(id))
                    }
                }
            }
        }
    }
}

private suspend fun winner(
    router: EventRouter,
    notifications: EventRouterNotifications,
    id: UUID,
): EventSelectResult.Won = notifications.withSubscription(id) { signals ->
    var result = router.read(id)
    while (result == EventSelectResult.Pending) {
        signals.receive()
        result = router.read(id)
    }
    assertIs<EventSelectResult.Won>(result)
}

private suspend fun PostgresDatabase.count(table: String, where: String = "true"): Int =
    suspendTransaction {
        exec("SELECT count(*) FROM $table WHERE $where") { rows ->
            check(rows.next())
            rows.getInt(1)
        } ?: error("Count query did not run")
    }

// Minimal RESP for the fixture's integer-returning commands; production uses the Redis adapter.
private suspend fun redis(vararg args: String): String = withContext(Dispatchers.IO) {
    val port = System.getenv("KODEX_TEST_REDIS_PORT")?.toIntOrNull() ?: 56721
    Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 3_000
        val output = socket.getOutputStream().buffered()
        output.write("*${args.size}\r\n".encodeToByteArray())
        for (arg in args) {
            val bytes = arg.encodeToByteArray()
            output.write("\$${bytes.size}\r\n".encodeToByteArray())
            output.write(bytes)
            output.write("\r\n".encodeToByteArray())
        }
        output.flush()
        val reply = checkNotNull(socket.getInputStream().bufferedReader().readLine())
        check(reply.startsWith(':')) { reply }
        reply.drop(1)
    }
}
