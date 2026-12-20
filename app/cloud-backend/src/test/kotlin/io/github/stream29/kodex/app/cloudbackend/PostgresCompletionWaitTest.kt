package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.InvocationVerifierPort
import io.github.stream29.kodex.agentsession.asTimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.app.backend.persistence.*
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.cli.server.streaming.*
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.TerminalHttpReportResult
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.sql.Connection
import java.util.UUID
import kotlin.test.*
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.single

internal val integrationConfig = if (System.getenv("KODEX_TEST_PG_DATABASE") == null) TestConfig.disable()
    else TestConfig.testScope(isEnabled = false)

internal fun PostgresDatabase.event(id: String): PendingEvent? = transaction { PostgresEventLedger(this, schema).read(id) }

private fun PostgresDatabase.deliveries(agent: AgentId): List<TurnControl.Steer> = transaction {
    (connection.connection as Connection).prepareStatement(
        "SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ? ORDER BY id",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    val command = TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(1))
                    if (command is TurnControl.Steer) add(command)
                }
            }
        }
    }
}

internal suspend fun CliEngine.waitResult(vararg args: String, caller: AgentId? = null): CliStreamFrame.TerminalResult {
    val context = cliTestContext(*args, caller = caller)
    val stream = assertIs<CliResult.Stream>(execute(context))
    return context.withVerifiedCaller { assertIs<CliStreamFrame.TerminalResult>(stream.frames.single()) }
}

internal val postgresCompletionWaitTest by testSuite(testConfig = integrationConfig) {
    test("completion and stopped wake another session; owner delivery is unique and beginTurn resets completion") {
        withAgentTree { db, sessions, root, child ->
            val storage = PostgresAgentStorage.open(db, child)
            val settings = storage.getSettingsAt(storage.latestIndex())
            val observer = sessions.create(settings.cwd, settings.runner.providerConfig)
            val frontier = storage.beginTurn().second
            val completed = DynamicEventId.Completed(child).encode()
            val stopped = DynamicEventId.Stopped(child, frontier.turnClock).encode()
            db.transaction {
                val ledger = PostgresEventLedger(this, db.schema)
                assertNull(ledger.listen(completed, root))
                assertNull(ledger.listen(completed, observer))
                assertNull(ledger.listen(stopped, observer))
            }
            storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(Completed.Failure("R1")))
            assertTrue(storage.stopTurn(frontier.turnClock))
            assertFalse(storage.stopTurn(frontier.turnClock))
            assertEquals("R1", assertIs<DynamicEventBody.SubagentCompleted>(db.event(completed)?.payload?.body).reason)
            assertTrue(assertNotNull(db.event(completed)).listeners.isEmpty())
            assertEquals(1, db.deliveries(root).count { it.events.single() is StableSubagentCompletedEvent })
            val facts = db.deliveries(observer).map { assertIs<Work.Event.DynamicEventObserved>(it.events.single()) }
            assertEquals(listOf(completed, stopped), facts.map { it.eventId })
            assertIs<DynamicEventBody.AgentStopped>(db.event(stopped)?.payload?.body)
            val next = storage.beginTurn().second
            assertNull(db.event(completed))
            assertEquals(1, reconcileUnclosedTurnsOnce(db, sessions.turnStore))
            assertFalse(storage.stopTurn(next.turnClock))
        }
    }

    test("external CLI listens before the read, leaves no subscription and recognizes a collected stop") {
        withAgentTree { db, sessions, _, child -> coroutineScope {
            val storage = PostgresAgentStorage.open(db, child)
            val frontier = storage.beginTurn().second
            val stopped = DynamicEventId.Stopped(child, frontier.turnClock)
            val hub = PostgresListenHub(db, this)
            try {
                val waits = PostgresEventWaits(db, hub) { false }
                val engine = CliEngine(CliHandlers().apply {
                    registerCliEventAwaitCommand(db, sessions.turnStore, { false }, waits::await)
                })
                val result = async { engine.waitResult("event", "await", "--event", stopped.encode(), "--timeout", "5") }
                withTimeout(5.seconds) { hub.status.first { it == PostgresListenStatus.Listening } }
                assertTrue(assertNotNull(db.event(stopped.encode())).listeners.isEmpty())
                assertTrue(storage.stopTurn(frontier.turnClock))
                assertTrue(result.await().stdout.contains("agent_stopped"))
                db.transaction { PostgresEventLedger(this, db.schema).gc(pgClockTimestamp() + 2.days) }
                assertNull(db.event(stopped.encode()))
                assertIs<EventOutcome.Occurred>(waits.await(listOf(stopped), 1.seconds))
                assertIs<EventOutcome.Retired>(waits.await(listOf(DynamicEventId.Completed(AgentId(Int.MAX_VALUE))), 1.seconds))
            } finally {
                hub.closeAndJoin()
            }
        } }
    }

    test("disconnect withdraws a synchronous ask and wakes observers without an answer event") {
        withAgentTree { db, sessions, root, _ -> coroutineScope {
            val storage = PostgresAgentStorage.open(db, root)
            val created = CompletableDeferred<Unit>()
            val asks = AskOperations(sessions, sessions.turnStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true }) {
                created.complete(Unit)
            }
            val engine = CliEngine(CliHandlers().apply {
                registerCoreSessionAndAgentCommands(unusedPorts)
                registerCliAskWaitCommands(asks)
            })
            val creator = launch {
                engine.waitResult("ask", "create", "--agent=$root", "--wait", "--json",
                    """{"questions":[{"id":"q","header":"Next","question":"What next?"}]}""")
            }
            withTimeout(5.seconds) { created.await() }
            val entry = storage.getAskUsersAt(storage.latestIndex()).single()
            val observer = async { engine.waitResult("ask", "wait", "$root:${entry.askId}") }
            creator.cancelAndJoin()
            assertTrue(storage.getAskUsersAt(storage.latestIndex()).isEmpty())
            val unavailable = withTimeout(5.seconds) { observer.await() }
            assertNotEquals(0, unavailable.exitCode)
            assertTrue("ASK_UNAVAILABLE" in unavailable.stderr)
            assertNull(db.event(DynamicEventId.Resolved(root, storage.currentHead().revertClock, entry.askId).encode()))
        } }
    }
}

private val redisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }

internal val postgresTerminalBridgeTest by testSuite(testConfig = if (redisUrl == null) TestConfig.disable() else integrationConfig) {
    test("early exit survives rollback and bridge restart; no notification still produces a waitable fact") {
        withAgentTree { db, _, root, _ -> coroutineScope {
            val hub = PostgresListenHub(db, this)
            val prefix = "test:exit:${UUID.randomUUID()}"
            try {
                SharedRedisClient.open(RedisConnectionConfig(checkNotNull(redisUrl))).use { redis ->
                    val store = RedisEnvironmentTerminalStore(redis, redis.bus, prefix)
                    val events = PostgresTerminalEvents(db, PostgresEventWaits(db, hub, store::hasPendingExit))
                    val env = EnvironmentId("test")
                    try {
                        val ref = events.allocateRef(root).ref
                        store.reserveTerminalTicket(ref, "ticket", env, root, root, false, "test", "true", "/")
                        assertTrue(store.claimDispatchTicket(ref, "ticket"))
                        assertFalse(store.claimDispatchTicket(ref, "ticket"))
                        assertEquals(TerminalLifecycle.Running, events.awaitExit(ref, 0))
                        assertIs<TerminalHttpReportResult.Accepted>(store.acceptHttpReport(ref, env, 0uL, byteArrayOf(), 7))
                        store.rollbackSpawn(ref, env, root, "ticket")
                        val bridge = store.startLeaseReaper(this, events) { _, _ -> error("Unexpected kill") }
                        try {
                            assertEquals(TerminalLifecycle.Exited(7), events.awaitExit(ref, 5))
                            withTimeout(5.seconds) { while (store.hasPendingExit(ref)) delay(10) }
                            assertFailsWith<IllegalStateException> {
                                store.reserveTerminalTicket(ref, "ticket", env, root, root, false, "test", "true", "/")
                            }
                            val fact = assertNotNull(db.event(DynamicEventId.Exited(ref).encode())?.payload)
                            assertNull(fact.ownerAgentId)
                            assertEquals(7, assertIs<DynamicEventBody.TerminalExited>(fact.body).exitCode)
                            assertTrue(db.deliveries(root).none { it.events.single() is StableTerminalExitedEvent })
                        } finally {
                            bridge.cancelAndJoin()
                        }
                    } finally {
                        store.close()
                        val commands = redis.connectStrings().async()
                        val keys = commands.keys("$prefix:*").awaitRedisCancellable()
                        if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
                    }
                }
            } finally {
                hub.closeAndJoin()
            }
        } }
    }
}

private val readOnlyUser = System.getenv("KODEX_TEST_PG_RO_USER")

internal val postgresAgentSqlRoleTest by testSuite(testConfig = if (readOnlyUser == null) TestConfig.disable() else integrationConfig) {
    test("SQL v3 role can execute all three public functions and cannot read private data or write") {
        val role = checkNotNull(readOnlyUser)
        val credentials = PostgresCredentials(role, System.getenv("KODEX_TEST_PG_RO_PASSWORD").orEmpty())
        withAgentTree(readOnly = credentials) { db, _, root, _ ->
            grantReadOnlySqlRole(db, role, enforceReadOnlyRole = false)
            verifyReadOnlySqlRole(db, role)
            val sql = PostgresBackendAgentSqlService(db, db.ioDispatcher)
            assertEquals(3, sql.schema().queryModelVersion)
            val result = sql.query(
                """SELECT c.commit_type, c.part_index, c.payload->>'type', agent_history_frontier(c.agent_id),
                    is_public_agent_commit(c.commit_type, c.payload), h.state_index
                   FROM agent_commits c CROSS JOIN LATERAL agent_history_position(c.agent_id, c.commit_index) h
                   WHERE c.agent_id = $root""",
            )
            assertNull(result.error)
            assertTrue(assertNotNull(result.rows).isNotEmpty())
            assertNull(sql.query("SELECT * FROM agent_timeline_preview_view LIMIT 1").error)
            assertNotNull(sql.query("SELECT * FROM pending_events").error)
            assertNotNull(sql.query("DELETE FROM agents WHERE false").error)
        }
    }
}
