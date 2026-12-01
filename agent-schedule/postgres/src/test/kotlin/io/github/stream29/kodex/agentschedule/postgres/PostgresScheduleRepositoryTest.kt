@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agenteventbus.SignalDelivery
import io.github.stream29.kodex.agenteventbus.publishSignal
import io.github.stream29.kodex.agenteventbus.subscribeSignals
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqHeaders
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private suspend fun <T> withIsolatedSchedulePostgres(block: suspend (PostgresDatabase) -> T): T {
    val host = System.getenv("KODEX_TEST_PG_HOST")?.takeIf(String::isNotBlank) ?: "127.0.0.1"
    val port = System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
        ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL schedule tests.")
    val database = System.getenv("KODEX_TEST_PG_DB")?.takeIf(String::isNotBlank) ?: "kodex_test"
    val appUser = System.getenv("KODEX_TEST_PG_USER")?.takeIf(String::isNotBlank) ?: "kodex_app"
    val appPassword = System.getenv("KODEX_TEST_PG_PASSWORD")?.takeIf(String::isNotBlank) ?: "kodex_app_secret_pw"
    val creds = PostgresCredentials(appUser, appPassword)
    val schemaName = "sched_${Random.nextLong().toULong().toString(16)}"

    val adminConfig = PostgresConfig(
        host = host,
        port = port,
        database = database,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(poolName = "admin-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
    )
    PostgresDatabase.open(adminConfig, creds).use { admin ->
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = PostgresConfig(
            host = host,
            port = port,
            database = database,
            schema = schemaName,
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            appPool = PostgresPoolConfig(poolName = "sched-$schemaName", maximumPoolSize = 4, minimumIdle = 1),
        )
        try {
            PostgresDatabase.open(testConfig, creds).use { db ->
                initializeKodexPostgresSchema(db)
                return block(db)
            }
        } finally {
            runCatching {
                admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}

val postgresScheduleRepositoryTest by testSuite {
    test("persists schedules in PostgreSQL, preserves sub-second TIMESTAMPTZ ordering, and reloads earliest trigger on reopen") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
                val broker = InMemoryMqBroker()
                val dispatcher = StandardTestDispatcher(testScheduler)
                val repo = backgroundScope.PostgresScheduleRepository(db, broker, dispatcher)
                assertNull(repo.nextTriggerAt.value)

                val created = Instant.parse("2026-11-15T10:00:00Z")
                val exactSecond = Instant.parse("2026-11-15T10:05:00Z")
                val plusHalfSecond = Instant.parse("2026-11-15T10:05:00.500Z")
                val advanced = Instant.parse("2026-11-15T10:10:00Z")

                val later = repo.create(agentId = AgentId(7), triggerAt = plusHalfSecond, cron = "*/5 * * * *", description = "half", createdAt = created)
                val earlier = repo.create(agentId = AgentId(7), triggerAt = exactSecond, cron = null, description = "exact", createdAt = created)

                assertEquals(exactSecond, repo.nextTriggerAt.value)
                assertEquals(listOf(earlier, later), repo.list(agentId = AgentId(7)))
                assertEquals(listOf(earlier), repo.listDue(exactSecond))
                assertEquals(listOf(earlier, later), repo.listDue(plusHalfSecond))

                val reopened = backgroundScope.PostgresScheduleRepository(db, broker, dispatcher)
                assertEquals(exactSecond, reopened.nextTriggerAt.value)

                assertTrue(reopened.delete(earlier.scheduleId))
                assertEquals(plusHalfSecond, reopened.nextTriggerAt.value)

                assertTrue(reopened.advance(later.scheduleId, advanced))
                assertFalse(reopened.advance(999L, advanced))
                assertEquals(advanced, reopened.nextTriggerAt.value)

                assertTrue(reopened.delete(later.scheduleId))
                assertNull(reopened.nextTriggerAt.value)

                // Schedule IDs remain strictly monotonic even after deleting all existing schedules.
                val afterEmpty = reopened.create(agentId = AgentId(7), triggerAt = advanced, cron = null, description = "monotonic", createdAt = created)
                assertEquals(3L, afterEmpty.scheduleId)
                assertTrue(reopened.delete(afterEmpty.scheduleId))

                assertFailsWith<IllegalArgumentException> {
                    reopened.create(agentId = AgentId(7), triggerAt = exactSecond, cron = "bad", description = "x", createdAt = created)
                }
            }
        }
    }

    test("deleteForSessionInTransaction and FK ON DELETE CASCADE remove root and child agent schedules cleanly") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    for (root in listOf(20, 10, 30)) {
                        AgentsTable.insert {
                            it[agentId] = root
                            it[rootAgentId] = root
                        }
                    }
                    AgentsTable.insert {
                        it[agentId] = 11
                        it[rootAgentId] = 20
                        it[parentAgentId] = 20
                    }
                    AgentsTable.insert {
                        it[agentId] = 31
                        it[rootAgentId] = 30
                        it[parentAgentId] = 30
                    }
                }

                val dispatcher = StandardTestDispatcher(testScheduler)
                val repo = backgroundScope.PostgresScheduleRepository(db, InMemoryMqBroker(), dispatcher)
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val t1 = Instant.parse("2026-11-15T10:01:00Z")
                val t2 = Instant.parse("2026-11-15T10:02:00Z")
                val t3 = Instant.parse("2026-11-15T10:03:00Z")

                repo.create(agentId = AgentId(20), triggerAt = t1, cron = null, description = "root", createdAt = created)
                repo.create(agentId = AgentId(11), triggerAt = t2, cron = null, description = "child", createdAt = created)
                val survivor = repo.create(agentId = AgentId(10), triggerAt = t3, cron = null, description = "other-session", createdAt = created)
                assertEquals(t1, repo.nextTriggerAt.value)

                val afterCommit = db.transaction {
                    repo.deleteForSessionInTransaction(this, AgentId(20)).also {
                        AgentsTable.deleteWhere { agentId eq 20 }
                    }
                }
                afterCommit()

                assertTrue(repo.list(AgentId(20)).isEmpty())
                assertTrue(repo.list(AgentId(11)).isEmpty())
                assertEquals(listOf(survivor), repo.list(AgentId(10)))
                assertEquals(t3, repo.nextTriggerAt.value)

                // Direct DELETE FROM agents cascades to schedules via FK ON DELETE CASCADE.
                repo.create(agentId = AgentId(30), triggerAt = t3, cron = null, description = "cascade-root", createdAt = created)
                repo.create(agentId = AgentId(31), triggerAt = t3, cron = null, description = "cascade-child", createdAt = created)
                db.transaction {
                    AgentsTable.deleteWhere { agentId eq 30 }
                }
                assertTrue(repo.list(AgentId(30)).isEmpty())
                assertTrue(repo.list(AgentId(31)).isEmpty())
            }
        }
    }

    test("create, advance, and delete leave the projection and broker unchanged when COMMIT fails") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                    exec(
                        """
                        CREATE FUNCTION reject_sched_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            RAISE EXCEPTION 'injected schedule failure';
                        END;
                        $$
                        """.trimIndent(),
                    )
                }
                val broker = InMemoryMqBroker()
                val observed = mutableListOf<SignalDelivery>()
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    broker.subscribeSignals(setOf(BackendSignalKeys.Schedules), DefaultMqTopicBufferCapacity).collect { observed += it }
                }
                val repo = backgroundScope.PostgresScheduleRepository(db, broker, StandardTestDispatcher(testScheduler))
                val first = Instant.fromEpochSeconds(10)
                val changed = Instant.fromEpochSeconds(20)

                db.transaction { exec("CREATE TRIGGER reject_insert AFTER INSERT ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.create(AgentId(7), first, null, "rollback", first) }
                runCurrent()
                assertNull(repo.nextTriggerAt.value)
                assertTrue(observed.isEmpty())
                assertTrue(repo.list(AgentId(7)).isEmpty())

                db.transaction { exec("DROP TRIGGER reject_insert ON schedules") }
                val saved = repo.create(AgentId(7), first, null, "saved", first)
                runCurrent()
                assertEquals(BackendSignalKeys.Schedules, (observed.single() as SignalDelivery.Signal).routingKey)
                observed.clear()

                db.transaction { exec("CREATE TRIGGER reject_update AFTER UPDATE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.advance(saved.scheduleId, changed) }
                runCurrent()
                assertEquals(first, repo.nextTriggerAt.value)
                assertTrue(observed.isEmpty())

                db.transaction { exec("CREATE TRIGGER reject_delete AFTER DELETE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.delete(saved.scheduleId) }
                runCurrent()
                assertEquals(first, repo.nextTriggerAt.value)
                assertEquals(listOf(saved), repo.list(AgentId(7)))
                assertTrue(observed.isEmpty())
            }
        }
    }

    test("shared broker refreshes scoped peers after schedule writes and session cleanup") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
                val broker = InMemoryMqBroker()
                val dispatcher = StandardTestDispatcher(testScheduler)
                val writer = backgroundScope.PostgresScheduleRepository(db, broker, dispatcher)
                val reader = backgroundScope.PostgresScheduleRepository(db, broker, dispatcher)
                val first = Instant.fromEpochSeconds(10)
                val second = Instant.fromEpochSeconds(20)
                val saved = writer.create(AgentId(7), first, null, "schedule", first)
                runCurrent()
                assertEquals(first, reader.nextTriggerAt.value)
                assertTrue(writer.advance(saved.scheduleId, second))
                runCurrent()
                assertEquals(second, reader.nextTriggerAt.value)
                assertTrue(writer.delete(saved.scheduleId))
                runCurrent()
                assertNull(reader.nextTriggerAt.value)

                writer.create(AgentId(7), first, null, "remove with session", first)
                runCurrent()
                assertFailsWith<IllegalStateException> {
                    db.transaction {
                        writer.deleteForSessionInTransaction(this, AgentId(7))
                        error("outer transaction rolls back")
                    }
                }
                assertEquals(first, writer.nextTriggerAt.value)
                assertEquals(first, reader.nextTriggerAt.value)

                val observed = mutableListOf<SignalDelivery>()
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    broker.subscribeSignals(setOf(BackendSignalKeys.Schedules), DefaultMqTopicBufferCapacity).collect { observed += it }
                }
                val afterCommit = db.transaction { writer.deleteForSessionInTransaction(this, AgentId(7)) }
                assertEquals(first, writer.nextTriggerAt.value, "Do not mutate before after-commit runs")
                afterCommit()
                assertNull(writer.nextTriggerAt.value, "Local projection updates synchronously after commit")
                runCurrent()
                assertNull(reader.nextTriggerAt.value)
                assertEquals(1, observed.size)

                db.transaction { writer.deleteForSessionInTransaction(this, AgentId(7)) }()
                runCurrent()
                assertEquals(1, observed.size, "No signal when session has no schedules")
            }
        }
    }

    test("schedule overflow forces a reread even when the remaining hint is a loopback") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
                val transport = InMemoryMqBroker()
                val limited = object : MqBroker by transport {
                    override fun subscribeTopic(exchange: String, bindingKeys: Set<String>, bufferCapacity: Int) =
                        transport.subscribeTopic(exchange, bindingKeys, bufferCapacity = 1)
                }
                val repo = backgroundScope.PostgresScheduleRepository(db, limited, StandardTestDispatcher(testScheduler))
                val observed = mutableListOf<SignalDelivery.Signal>()
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    transport.subscribeSignals(setOf(BackendSignalKeys.Schedules), DefaultMqTopicBufferCapacity).collect {
                        if (it is SignalDelivery.Signal) observed += it
                    }
                }
                val first = Instant.fromEpochSeconds(10)
                repo.create(AgentId(7), first, null, "schedule", first)
                runCurrent()
                val self = assertNotNull(observed.single().headers[MqHeaders.OriginId])
                val originHeaders = mapOf(MqHeaders.OriginId to self)

                db.transaction { SchedulesTable.deleteAll() }
                transport.publishSignal(BackendSignalKeys.Schedules, originHeaders)
                runCurrent()
                assertEquals(first, repo.nextTriggerAt.value)

                assertTrue(transport.tryPublish(BackendMqExchanges.Broadcast, BackendSignalKeys.Schedules, byteArrayOf()))
                assertTrue(transport.tryPublish(BackendMqExchanges.Broadcast, BackendSignalKeys.Schedules, byteArrayOf(), originHeaders))
                runCurrent()
                assertNull(repo.nextTriggerAt.value)
            }
        }
    }

    test("claimDue uses FOR UPDATE SKIP LOCKED so concurrent replicas never double-fire due one-shot or cron schedules") {
        runTest {
            withIsolatedSchedulePostgres { db ->
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 7
                        it[rootAgentId] = 7
                    }
                }
                val broker = InMemoryMqBroker()
                val replicas = List(4) { backgroundScope.PostgresScheduleRepository(db, broker) }
                val created = Instant.parse("2026-11-15T10:00:00Z")
                val dueAt = Instant.parse("2026-11-15T10:05:00Z")
                val futureAt = Instant.parse("2026-11-15T10:20:00Z")

                val oneShots = (1..8).map { idx ->
                    replicas[0].create(AgentId(7), dueAt, null, "oneshot-$idx", created)
                }
                val recurring = (1..4).map { idx ->
                    replicas[0].create(AgentId(7), dueAt, "*/5 * * * *", "cron-$idx", created)
                }
                val notYetDue = replicas[0].create(AgentId(7), futureAt, null, "future", created)

                val claimedBatches = coroutineScope {
                    (0 until 8).map { worker ->
                        async(db.ioDispatcher) {
                            replicas[worker % replicas.size].claimDue(dueAt, limit = 3)
                        }
                    }.awaitAll()
                }

                val allClaimed = claimedBatches.flatten()
                val expectedIds = (oneShots + recurring).map { it.scheduleId }.toSet()
                assertEquals(expectedIds.size, allClaimed.size, "Expected each due schedule to be claimed exactly once")
                assertEquals(expectedIds, allClaimed.map { it.scheduleId }.toSet())

                // One-shots were deleted; recurring cron schedules were advanced to 10:10:00Z; future schedule untouched.
                val expectedNextCron = Instant.parse("2026-11-15T10:10:00Z")
                val remaining = replicas[0].list(AgentId(7))
                assertEquals(recurring.size + 1, remaining.size)
                assertEquals(expectedNextCron, replicas[0].nextTriggerAt.value)
                assertTrue(remaining.any { it.scheduleId == notYetDue.scheduleId && it.triggerAt == futureAt })
                for (rec in recurring) {
                    val updated = assertNotNull(remaining.firstOrNull { it.scheduleId == rec.scheduleId })
                    assertEquals(expectedNextCron, updated.triggerAt)
                }
            }
        }
    }
}
