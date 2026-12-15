@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.FireScheduleJob

import com.zaxxer.hikari.HikariDataSource
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ExpireAwaitJob
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.PostgresListenHub
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.PostgresListenStatus
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ownerEventCommandId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ref
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerBuiltinWaitLockedInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.waitDeliveryCommandId
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.postgres.PgEffect
import io.github.stream29.kodex.scheduler.postgres.PgHandlers
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.scheduler.postgres.withJobs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.postgresql.PGConnection
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private suspend fun <T> withIsolatedSchedulePostgres(block: suspend (PostgresDatabase) -> T): T =
    openScheduleTestDatabase().use { block(it.database) }

private fun openScheduleTestDatabase(): ScheduleTestDatabase {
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
    val admin = PostgresDatabase.open(adminConfig, creds)
    try {
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = adminConfig.copy(
            schema = schemaName,
            socketTimeoutSeconds = 15,
            appPool = PostgresPoolConfig(poolName = "sched-$schemaName", maximumPoolSize = 5, minimumIdle = 1),
        )
        val db = PostgresDatabase.open(testConfig, creds)
        try {
            initializeKodexPostgresSchema(db)
            return ScheduleTestDatabase(admin, schemaName, db, creds)
        } catch (failure: Throwable) {
            runCatching { db.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    } catch (failure: Throwable) {
        runCatching { dropScheduleTestSchema(admin, schemaName) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { admin.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

private class ScheduleTestDatabase(
    private val admin: PostgresDatabase,
    private val schema: String,
    val database: PostgresDatabase,
    private val credentials: PostgresCredentials,
) : AutoCloseable {
    private val useLock = Mutex()

    suspend fun <T> withCleanSchedules(block: suspend (PostgresDatabase) -> T): T = useLock.withLock {
        database.transaction {
            exec("TRUNCATE agents, sessions, schedules, dynamic_events, scheduled_jobs RESTART IDENTITY CASCADE")
        }
        block(database)
    }

    fun openPeer(name: String, maximumPoolSize: Int = 3): PostgresDatabase = PostgresDatabase.open(
        database.config.copy(
            applicationName = "$schema-$name",
            appPool = PostgresPoolConfig(poolName = "$schema-$name", maximumPoolSize = maximumPoolSize, minimumIdle = 0),
        ),
        credentials,
    )

    override fun close() = admin.use {
        try {
            database.close()
        } finally {
            dropScheduleTestSchema(admin, schema)
        }
    }
}

private fun dropScheduleTestSchema(admin: PostgresDatabase, schema: String) {
    admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
}

private fun JdbcTransaction.seedAgent(id: Int, root: Int = id, parent: Int? = null) {
    AgentsTable.insert {
        it[agentId] = id
        it[rootAgentId] = root
        it[parentAgentId] = parent
        it[cwdEnvironment] = "test"
        it[cwdPath] = "/work"
        it[providerConfig] = AgentProviderConfig.Responses(providerId = "schedule-test", model = OpenAiModelId("synthetic"))
    }
}

private fun JdbcTransaction.seedRoot(id: Int) {
    seedAgent(id)
    SessionsTable.insert {
        it[rootAgentId] = id
        it[cwdEnvironment] = "test"
        it[cwdPath] = "/work"
    }
}

private data class ScheduleOutboxRow(
    val agentId: AgentId,
    val commandId: String,
    val eventId: String?,
    val event: StableScheduleEvent,
)

private suspend fun PostgresDatabase.readScheduleOutbox(): List<ScheduleOutboxRow> = suspendTransaction {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        "SELECT agent_id, command_id, event_id, payload_json FROM pg_wakeup_outbox ORDER BY id ASC",
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val agentId = AgentId(rs.getInt(1))
                    val commandId = rs.getString(2)
                    val eventId = rs.getString(3)
                    val control = assertIs<TurnControl.Steer>(
                        TurnControlJson.decodeFromString(TurnControl.serializer(), rs.getString(4)),
                    )
                    assertEquals(commandId, control.commandId)
                    assertEquals(eventId, control.sourceEventId)
                    assertEquals(agentId, control.ownerAgentId)
                    add(
                        ScheduleOutboxRow(
                            agentId = agentId,
                            commandId = commandId,
                            eventId = eventId,
                            event = assertIs<StableScheduleEvent>(control.events.single()),
                        ),
                    )
                }
            }
        }
    }
}

private suspend fun PostgresDatabase.readBuiltinWaitOutbox(): List<Triple<AgentId, String?, TurnControl.BuiltinAwaitEvent>> =
    suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            "SELECT agent_id, event_id, payload_json FROM pg_wakeup_outbox WHERE command_id LIKE 'wait:%' ORDER BY id ASC",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val agentId = AgentId(rs.getInt(1))
                        val eventId = rs.getString(2)
                        val control = assertIs<TurnControl.BuiltinAwaitEvent>(
                            TurnControlJson.decodeFromString(TurnControl.serializer(), rs.getString(3)),
                        )
                        add(Triple(agentId, eventId, control))
                    }
                }
            }
        }
    }

private data class EventInterestSummary(
    val ownerAgentId: AgentId?,
    val awaitId: AwaitId?,
    val ownerEpoch: Long?,
    val position: Int?,
)

private suspend fun PostgresDatabase.interestsForEvent(eventId: String): List<EventInterestSummary> = suspendTransaction {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        SELECT owner_agent_id, await_id, owner_epoch, position
        FROM event_interests
        WHERE event_id = ?
        ORDER BY owner_agent_id NULLS LAST, await_id NULLS LAST
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val owner = rs.getInt(1).let { if (rs.wasNull()) null else AgentId(it) }
                    val awaitId = rs.getLong(2).let { if (rs.wasNull()) null else AwaitId(it) }
                    val ownerEpoch = rs.getLong(3).let { if (rs.wasNull()) null else it }
                    val position = rs.getInt(4).let { if (rs.wasNull()) null else it }
                    add(EventInterestSummary(owner, awaitId, ownerEpoch, position))
                }
            }
        }
    }
}

private data class DynamicEventSummary(
    val eventId: String,
    val payloadJson: String?,
    val occurred: Boolean,
    val hasDeadline: Boolean,
)

private suspend fun PostgresDatabase.dynamicEventSummary(eventId: String): DynamicEventSummary? = suspendTransaction {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        "SELECT event_id, payload_json, occurred_at IS NOT NULL, deadline IS NOT NULL FROM dynamic_events WHERE event_id = ?",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                DynamicEventSummary(
                    eventId = rs.getString(1),
                    payloadJson = rs.getString(2),
                    occurred = rs.getBoolean(3),
                    hasDeadline = rs.getBoolean(4),
                )
            }
        }
    }
}

private suspend fun PostgresDatabase.sessionLifecycle(rootAgentId: Int): String = suspendTransaction {
    SessionCatalogViewTable
        .select(SessionCatalogViewTable.sessionLifecycle)
        .where { SessionCatalogViewTable.rootAgentId eq rootAgentId }
        .single()[SessionCatalogViewTable.sessionLifecycle]
}

private suspend fun <T> eventually(timeout: Duration = 5.seconds, step: Duration = 25.milliseconds, probe: suspend () -> T?): T =
    withTimeout(timeout) {
        while (true) {
            val found = probe()
            if (found != null) return@withTimeout found
            delay(step)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

private suspend fun <T> withScheduleEngine(
    db: PostgresDatabase,
    externalWakeups: Flow<Unit>? = null,
    transactions: PgTransactionRunner = object : PgTransactionRunner {
        override suspend fun <R> write(block: JdbcTransaction.() -> R): R = db.suspendTransaction(block)
    },
    options: EngineOptions = EngineOptions(
        capacity = 2,
        lease = 10.seconds,
        heartbeat = 3.seconds,
        rescan = 100.milliseconds,
    ),
    configure: PgHandlers.() -> Unit = { bindScheduleJob(db.config.schema) },
    block: suspend () -> T,
): T = coroutineScope {
    val engine = postgresScheduler(
        transactions = transactions,
        connections = db.jdbcDataSource,
        schema = db.config.schema,
        options = options,
        externalWakeups = externalWakeups,
        configure = configure,
    )
    val job = launch { engine.run() }
    try {
        block()
    } finally {
        withContext(NonCancellable) {
            job.cancelAndJoin()
        }
    }
}

private suspend fun <T> PostgresDatabase.withHeldTestTransaction(block: suspend (Connection) -> T): T =
    jdbcDataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            block(connection)
        } finally {
            connection.rollback()
        }
    }

private suspend fun PostgresDatabase.awaitBlockedBackend(blockerPid: Int): Int = withTimeout(5.seconds) {
    var blockedPid: Int?
    do {
        blockedPid = suspendTransaction {
            exec("SELECT pid FROM pg_stat_activity WHERE $blockerPid = ANY(pg_blocking_pids(pid))") { rows ->
                if (rows.next()) rows.getInt(1) else null
            }
        }
        if (blockedPid == null) delay(20.milliseconds)
    } while (blockedPid == null)
    checkNotNull(blockedPid)
}

val postgresScheduleRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val shared = testFixture { openScheduleTestDatabase() } closeWith { close() }

    test("create registers Fired(schedule, 1) Pending + root Owner + L0 job, unarchives root, rejects child, and enforces ordering/validation") {
        runTest {
            shared().withCleanSchedules { db ->
                val archivedAt = Instant.parse("2026-12-10T00:00:00Z")
                db.transaction {
                    seedRoot(1)
                    seedRoot(2)
                    seedAgent(11, root = 1, parent = 1)
                    SessionsTable.update({ SessionsTable.rootAgentId eq 1 }) {
                        it[SessionsTable.archivedAt] = archivedAt
                    }
                }

                val repo = backgroundScope.PostgresScheduleRepository(db, StandardTestDispatcher(testScheduler))
                val late = Instant.parse("2026-12-20T10:05:00.123456789Z")
                val early = Instant.parse("2026-12-20T10:05:00.000000Z")
                val mid = Instant.parse("2026-12-20T10:05:00.500000Z")

                assertEquals(0L, repo.changesNonce.value)
                assertEquals("archived", db.sessionLifecycle(1))

                // Creating a schedule on an archived root clears sessions.archived_at in the same tx.
                val first = repo.create(AgentId(1), ScheduleTriggerSpec.At(late), "first root")
                assertEquals(1L, first.scheduleId)
                assertEquals(Instant.parse("2026-12-20T10:05:00.123457Z"), first.triggerAt)
                assertNull(first.cron)
                assertNull(first.zoneId)
                assertEquals(DynamicEventId.Fired(1L, 1L).encode(), first.nextFireEventId)
                assertNull(first.deadLetterError)
                assertEquals(1L, repo.changesNonce.value)
                assertNull(db.transaction {
                    SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 1 }.single()[SessionsTable.archivedAt]
                })
                assertEquals("scheduled", db.sessionLifecycle(1))

                // Fired(1, 1) is registered as plain Pending with root Owner interest and L0 FireScheduleJob.
                val firstEventId = DynamicEventId.Fired(1L, 1L).encode()
                val eventRow = assertNotNull(db.dynamicEventSummary(firstEventId))
                assertFalse(eventRow.occurred)
                assertFalse(eventRow.hasDeadline)
                assertNull(eventRow.payloadJson)
                assertEquals(
                    listOf(EventInterestSummary(ownerAgentId = AgentId(1), awaitId = null, ownerEpoch = null, position = null)),
                    db.interestsForEvent(firstEventId),
                )
                val job1 = assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(1L)) } })
                assertTrue(job1.version.revision > 0L)
                assertEquals(1L, job1.version.fireSeq)
                assertEquals(JobStatus.Scheduled, job1.status)

                // DelaySeconds & Cron with explicit TimeZone.
                val earlier = repo.create(AgentId(2), ScheduleTriggerSpec.At(early), "second root")
                val delayed = repo.create(AgentId(2), ScheduleTriggerSpec.DelaySeconds(300L), "delayed")
                val cron = repo.create(
                    agentId = AgentId(1),
                    trigger = ScheduleTriggerSpec.Cron(" */5 * * * * "),
                    description = "cron-shanghai",
                    zone = TimeZone.of("Asia/Shanghai"),
                )
                assertEquals("*/5 * * * *", cron.cron)
                assertEquals("Asia/Shanghai", cron.zoneId)
                assertEquals(DynamicEventId.Fired(cron.scheduleId, 1L).encode(), cron.nextFireEventId)
                assertTrue(delayed.triggerAt > delayed.createdAt)
                assertEquals(earlier, repo.get(earlier.scheduleId))

                val midSchedule = repo.create(AgentId(1), ScheduleTriggerSpec.At(mid), "mid")
                assertEquals(
                    listOf(first, midSchedule, cron).sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId }),
                    repo.list(AgentId(1)),
                )
                assertEquals(
                    listOf(earlier, first, midSchedule, delayed, cron).sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId }),
                    repo.listAll(),
                )

                // Child target rejected with NonRootScheduleTargetException; invalid triggers rejected before writing.
                val invalidChild = assertFailsWith<NonRootScheduleTargetException> {
                    repo.create(AgentId(11), ScheduleTriggerSpec.At(early), "child")
                }
                assertEquals(AgentId(11), invalidChild.agentId)
                assertTrue(repo.list(AgentId(11)).isEmpty())
                assertFailsWith<IllegalArgumentException> {
                    repo.create(AgentId(1), ScheduleTriggerSpec.Cron("bad cron"), "invalid")
                }
                assertFailsWith<IllegalArgumentException> {
                    ScheduleTriggerSpec.DelaySeconds(0L)
                }

                // Schedule IDs stay monotonic even after deleting every schedule.
                for (id in listOf(first.scheduleId, earlier.scheduleId, delayed.scheduleId, cron.scheduleId, midSchedule.scheduleId)) {
                    assertTrue(repo.delete(id))
                }
                assertTrue(repo.listAll().isEmpty())
                val afterEmpty = repo.create(AgentId(1), ScheduleTriggerSpec.At(early), "monotonic")
                assertEquals(6L, afterEmpty.scheduleId)
            }
        }
    }

    test("update reschedules trigger and/or description preserving fire_seq and Fired(s, n) interests, advancing only L0 revision including dead-letter recovery") {
        runTest {
            shared().withCleanSchedules { db ->
                db.transaction {
                    seedRoot(7)
                    seedRoot(8)
                }
                val repo = backgroundScope.PostgresScheduleRepository(db, StandardTestDispatcher(testScheduler))
                val t1 = Instant.parse("2026-12-20T10:05:00Z")
                val t2 = Instant.parse("2026-12-20T10:15:00Z")
                val t3 = Instant.parse("2026-12-20T10:30:00Z")

                val created = repo.create(AgentId(7), ScheduleTriggerSpec.At(t1), "original")
                val event1 = DynamicEventId.Fired(created.scheduleId, 1L).encode()
                assertEquals(event1, created.nextFireEventId)
                val initialVersion = assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(created.scheduleId)) } }).version
                assertTrue(initialVersion.revision > 0L)
                assertEquals(1L, initialVersion.fireSeq)

                // Register a cross-tree Builtin Wait on Fired(s, 1) to prove update preserves BOTH Owner and Wait interests.
                val waitId = db.transaction {
                    acquireSessionTreeSharedLock(AgentId(8))
                    val watcher = lockAgentsAscending(mapOf(AgentId(8) to RowLockMode.KeyShare)).getValue(AgentId(8))
                    val (id, immediate) = registerBuiltinWaitLockedInTx(
                        schema = db.config.schema,
                        agentId = watcher.agentId,
                        epoch = watcher.revertClock,
                        callId = "call-watch-sched",
                        targetEventIds = listOf(event1),
                        expiresAt = null,
                        now = pgClockTimestamp(),
                    )
                    assertNull(immediate)
                    id
                }

                // 1. A description-only update preserves the entire job version.
                val renamed = assertNotNull(repo.update(created.scheduleId, description = "renamed"))
                assertEquals("renamed", renamed.description)
                assertEquals(t1, renamed.triggerAt)
                assertEquals(event1, renamed.nextFireEventId)
                assertEquals(initialVersion, db.transaction { withJobs { inspect(fireScheduleJobRef(created.scheduleId)) } }?.version)

                // 2. Rescheduling takes a new shared ticket and preserves fire_seq and all interests.
                val rescheduled = assertNotNull(
                    repo.update(
                        scheduleId = created.scheduleId,
                        trigger = ScheduleTriggerSpec.Cron("*/10 * * * *"),
                        description = "cron-v2",
                        zone = TimeZone.of("America/New_York"),
                    ),
                )
                assertEquals("*/10 * * * *", rescheduled.cron)
                assertEquals("America/New_York", rescheduled.zoneId)
                assertEquals("cron-v2", rescheduled.description)
                assertEquals(event1, rescheduled.nextFireEventId)
                val jobAfterReschedule = assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(created.scheduleId)) } })
                assertTrue(jobAfterReschedule.version.revision > initialVersion.revision)
                assertEquals(1L, jobAfterReschedule.version.fireSeq)
                assertEquals(
                    listOf(
                        EventInterestSummary(ownerAgentId = AgentId(7), awaitId = null, ownerEpoch = null, position = null),
                        EventInterestSummary(ownerAgentId = null, awaitId = waitId, ownerEpoch = null, position = 1),
                    ),
                    db.interestsForEvent(event1),
                )

                // 3. Simulate Cron advanced to fire_seq=2 and then dead-lettered; update replaces dead-letter while preserving fire_seq=2!
                db.transaction {
                    exec(
                        """
                        UPDATE scheduled_jobs
                        SET fire_seq = 2, status = 'dead_letter', attempt = 6,
                            lease_owner = NULL, lease_until = NULL, last_error = 'SIMULATED_ERROR'
                        WHERE kind = 'schedule.fire' AND job_key = '${created.scheduleId}'
                        """.trimIndent(),
                    )
                }
                val deadView = assertNotNull(repo.get(created.scheduleId))
                assertEquals(DynamicEventId.Fired(created.scheduleId, 2L).encode(), deadView.nextFireEventId)
                assertEquals("SIMULATED_ERROR", deadView.deadLetterError)

                val recovered = assertNotNull(
                    repo.update(
                        scheduleId = created.scheduleId,
                        trigger = ScheduleTriggerSpec.At(t2),
                        description = "recovered",
                    ),
                )
                assertNull(recovered.deadLetterError)
                assertNull(recovered.cron)
                assertEquals(t2, recovered.triggerAt)
                assertEquals(DynamicEventId.Fired(created.scheduleId, 2L).encode(), recovered.nextFireEventId)
                val jobAfterRecovery = assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(created.scheduleId)) } })
                assertEquals(JobStatus.Scheduled, jobAfterRecovery.status)
                assertTrue(jobAfterRecovery.version.revision > jobAfterReschedule.version.revision)
                assertEquals(2L, jobAfterRecovery.version.fireSeq)

                // Invalid cron and absent ID leave state & changesNonce unchanged.
                val nonceBefore = repo.changesNonce.value
                assertFailsWith<IllegalArgumentException> {
                    repo.update(created.scheduleId, trigger = ScheduleTriggerSpec.Cron("bad"), description = "nope")
                }
                assertNull(repo.update(Long.MAX_VALUE, trigger = ScheduleTriggerSpec.At(t3), description = "absent"))
                assertNull(repo.get(Long.MAX_VALUE))
                assertEquals(nonceBefore, repo.changesNonce.value)
                assertEquals(recovered, repo.get(created.scheduleId))
            }
        }
    }

    test("L0 FireScheduleJob OneShot deletes only schedules inside effect while L0 deletes scheduled_jobs, emits Fired(s, 1), and leaves archived/completion state untouched") {
        shared().withCleanSchedules { db ->
            val archivedAt = Instant.parse("2026-12-10T00:00:00Z")
            db.transaction {
                seedRoot(7)
                seedRoot(8)
            }
            coroutineScope {
                val repo = PostgresScheduleRepository(db)
                val now = db.transaction { pgClockTimestamp() }

                // Part A: Direct effect contract — fireScheduleInTx deletes ONLY schedules, NEVER scheduled_jobs.
                val direct = repo.create(AgentId(7), ScheduleTriggerSpec.At(now + 1.hours), "direct-oneshot")
                val directEventId = DynamicEventId.Fired(direct.scheduleId, 1L).encode()
                db.transaction {
                    fireScheduleInTx(
                        schema = db.config.schema,
                        scheduleId = direct.scheduleId,
                        fireSeq = 1L,
                        scheduledAt = direct.triggerAt,
                        now = pgClockTimestamp(),
                    )
                }
                // schedules row is gone, dynamic_events is Occurred, Owner outbox written, yet scheduled_jobs STILL exists!
                assertNull(repo.get(direct.scheduleId))
                assertEquals(0, db.transaction {
                    exec("SELECT COUNT(*) FROM schedules WHERE schedule_id = ${direct.scheduleId}") { rs ->
                        check(rs.next()); rs.getInt(1)
                    }
                })
                assertNotNull(
                    db.transaction { withJobs { inspect(fireScheduleJobRef(direct.scheduleId)) } },
                    "fireScheduleInTx must NOT self-delete scheduled_jobs; L0 JobStore.succeed owns scheduled_jobs deletion",
                )
                val directEvent = assertNotNull(db.dynamicEventSummary(directEventId))
                assertTrue(directEvent.occurred)
                assertTrue(directEvent.hasDeadline)
                assertTrue(db.interestsForEvent(directEventId).isEmpty())
                val decodedPayload = DynamicEventJson.decodeFromString(
                    DynamicEventRecordPayload.serializer(),
                    assertNotNull(directEvent.payloadJson),
                )
                assertEquals(AgentId(7), decodedPayload.ownerAgentId)
                assertEquals(
                    DynamicEventBody.ScheduleFired(
                        scheduleId = direct.scheduleId,
                        rootAgentId = AgentId(7),
                        fireSeq = 1L,
                        description = "direct-oneshot",
                        scheduledAt = direct.triggerAt,
                    ),
                    decodedPayload.body,
                )
                assertEquals(
                    listOf(
                        ScheduleOutboxRow(
                            agentId = AgentId(7),
                            commandId = ownerEventCommandId(directEventId, AgentId(7)),
                            eventId = directEventId,
                            event = StableScheduleEvent(direct.scheduleId, "direct-oneshot"),
                        ),
                    ),
                    db.readScheduleOutbox(),
                )
                // Clean up leftover L0 job from Part A before launching the real L0 engine.
                db.transaction { withJobs { cancelIfPresent(fireScheduleJobRef(direct.scheduleId)) } }

                // Part B: Full L0 postgresScheduler + bindScheduleJob execution deletes BOTH schedules and scheduled_jobs
                // while preserving sessions.archived_at and agents.completion_status = NULL.
                val real = repo.create(AgentId(8), ScheduleTriggerSpec.At(now - 2.seconds), "engine-oneshot")
                db.transaction {
                    SessionsTable.update({ SessionsTable.rootAgentId eq 8 }) {
                        it[SessionsTable.archivedAt] = archivedAt
                    }
                }
                val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
                withScheduleEngine(db, externalWakeups = wakeups) {
                    eventually {
                        val job = db.transaction { withJobs { inspect(fireScheduleJobRef(real.scheduleId)) } }
                        Unit.takeIf { job == null }
                    }
                }

                val realEventId = DynamicEventId.Fired(real.scheduleId, 1L).encode()
                assertNull(repo.get(real.scheduleId))
                assertNull(db.transaction { withJobs { inspect(fireScheduleJobRef(real.scheduleId)) } })
                assertTrue(assertNotNull(db.dynamicEventSummary(realEventId)).occurred)
                assertNull(db.transaction {
                    AgentsTable.select(AgentsTable.completionStatus).where { AgentsTable.agentId eq 8 }.single()[AgentsTable.completionStatus]
                })
                assertEquals(
                    archivedAt,
                    db.transaction {
                        SessionsTable.select(SessionsTable.archivedAt).where { SessionsTable.rootAgentId eq 8 }.single()[SessionsTable.archivedAt]
                    },
                )
                assertEquals(
                    listOf(
                        ScheduleOutboxRow(
                            agentId = AgentId(7),
                            commandId = ownerEventCommandId(directEventId, AgentId(7)),
                            eventId = directEventId,
                            event = StableScheduleEvent(direct.scheduleId, "direct-oneshot"),
                        ),
                        ScheduleOutboxRow(
                            agentId = AgentId(8),
                            commandId = ownerEventCommandId(realEventId, AgentId(8)),
                            eventId = realEventId,
                            event = StableScheduleEvent(real.scheduleId, "engine-oneshot"),
                        ),
                    ),
                    db.readScheduleOutbox(),
                )
            }
        }
    }

    test("L0 FireScheduleJob Cron emits Fired(s, n), atomically pre-registers Fired(s, n+1) root Owner, and advances fire_seq across consecutive firings") {
        shared().withCleanSchedules { db ->
            db.transaction { seedRoot(7) }
            coroutineScope {
                val repo = PostgresScheduleRepository(db)
                val cron = repo.create(AgentId(7), ScheduleTriggerSpec.Cron("* * * * *"), "every-minute", zone = TimeZone.UTC)
                val sId = cron.scheduleId
                val event1 = DynamicEventId.Fired(sId, 1L).encode()
                val event2 = DynamicEventId.Fired(sId, 2L).encode()
                val event3 = DynamicEventId.Fired(sId, 3L).encode()

                assertEquals(event1, cron.nextFireEventId)
                assertNotNull(db.dynamicEventSummary(event1))
                assertNull(db.dynamicEventSummary(event2))

                // Make firing #1 immediately due.
                db.transaction {
                    exec(
                        """
                        UPDATE scheduled_jobs
                        SET scheduled_at = clock_timestamp() - interval '2 minutes',
                            ready_at = clock_timestamp() - interval '2 minutes'
                        WHERE kind = 'schedule.fire' AND job_key = '$sId'
                        """.trimIndent(),
                    )
                }

                val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
                withScheduleEngine(db, externalWakeups = wakeups) {
                    val afterFirst = eventually {
                        repo.get(sId)?.takeIf { it.nextFireEventId == event2 }
                    }
                    assertEquals("every-minute", afterFirst.description)
                    assertEquals("* * * * *", afterFirst.cron)
                    assertEquals("UTC", afterFirst.zoneId)

                    // Fired(s, 1) is Occurred with Owner interest cleared and outbox enqueued;
                    // Fired(s, 2) is ALREADY pre-registered as plain Pending with root Owner interest!
                    assertTrue(assertNotNull(db.dynamicEventSummary(event1)).occurred)
                    assertTrue(db.interestsForEvent(event1).isEmpty())
                    val pending2 = assertNotNull(db.dynamicEventSummary(event2))
                    assertFalse(pending2.occurred)
                    assertFalse(pending2.hasDeadline)
                    assertEquals(
                        listOf(EventInterestSummary(ownerAgentId = AgentId(7), awaitId = null, ownerEpoch = null, position = null)),
                        db.interestsForEvent(event2),
                    )
                    val jobAfterFirst = assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(sId)) } })
                    assertEquals(JobStatus.Scheduled, jobAfterFirst.status)
                    assertEquals(2L, jobAfterFirst.version.fireSeq)

                    // Make firing #2 due immediately and nudge engine.
                    db.transaction {
                        exec(
                            """
                            UPDATE scheduled_jobs
                            SET scheduled_at = clock_timestamp() - interval '1 minute',
                                ready_at = clock_timestamp() - interval '1 minute'
                            WHERE kind = 'schedule.fire' AND job_key = '$sId'
                            """.trimIndent(),
                        )
                    }
                    wakeups.tryEmit(Unit)

                    eventually {
                        repo.get(sId)?.takeIf { it.nextFireEventId == event3 }
                    }
                }

                assertTrue(assertNotNull(db.dynamicEventSummary(event2)).occurred)
                assertTrue(db.interestsForEvent(event2).isEmpty())
                val pending3 = assertNotNull(db.dynamicEventSummary(event3))
                assertFalse(pending3.occurred)
                assertEquals(
                    listOf(EventInterestSummary(ownerAgentId = AgentId(7), awaitId = null, ownerEpoch = null, position = null)),
                    db.interestsForEvent(event3),
                )
                assertEquals(
                    listOf(
                        ScheduleOutboxRow(AgentId(7), ownerEventCommandId(event1, AgentId(7)), event1, StableScheduleEvent(sId, "every-minute")),
                        ScheduleOutboxRow(AgentId(7), ownerEventCommandId(event2, AgentId(7)), event2, StableScheduleEvent(sId, "every-minute")),
                    ),
                    db.readScheduleOutbox(),
                )
            }
        }
    }

    test("L0 FireScheduleJob rolls back entire Cron and OneShot transactions atomically on lost lease") {
        shared().withCleanSchedules { db ->
            db.transaction {
                seedRoot(7)
                seedRoot(8)
            }
            coroutineScope {
                val repo = PostgresScheduleRepository(db)

                // Part A: Cron lost lease rolls back Fired(c, 1) emit, Fired(c, 2) pre-registration, and outbox atomically.
                val cron = repo.create(AgentId(7), ScheduleTriggerSpec.Cron("* * * * *"), "cron-lost-lease", zone = TimeZone.UTC)
                val cId = cron.scheduleId
                val cEvent1 = DynamicEventId.Fired(cId, 1L).encode()
                val cEvent2 = DynamicEventId.Fired(cId, 2L).encode()
                db.transaction {
                    exec(
                        """
                        UPDATE scheduled_jobs
                        SET scheduled_at = clock_timestamp() - interval '2 minutes',
                            ready_at = clock_timestamp() - interval '2 minutes'
                        WHERE kind = 'schedule.fire' AND job_key = '$cId'
                        """.trimIndent(),
                    )
                }

                run {
                    val effectWritten = CompletableDeferred<Unit>()
                    val allowSettle = CountDownLatch(1)
                    val settleRolledBack = CompletableDeferred<Unit>()
                    val runner = object : PgTransactionRunner {
                        override suspend fun <R> write(block: JdbcTransaction.() -> R): R =
                            try {
                                db.suspendTransaction { block() }
                            } catch (t: Throwable) {
                                if (effectWritten.isCompleted) settleRolledBack.complete(Unit)
                                throw t
                            }
                    }
                    withScheduleEngine(
                        db = db,
                        externalWakeups = MutableSharedFlow(extraBufferCapacity = 4),
                        transactions = runner,
                        options = EngineOptions(capacity = 1, lease = 30.seconds, heartbeat = 10.seconds, rescan = 100.milliseconds),
                        configure = {
                            bind(FireScheduleJob) { firing ->
                                PgEffect { now ->
                                    fireScheduleInTx(
                                        schema = db.config.schema,
                                        scheduleId = firing.payload,
                                        fireSeq = firing.id.version.fireSeq,
                                        scheduledAt = firing.due,
                                        now = now,
                                    )
                                    effectWritten.complete(Unit)
                                    check(allowSettle.await(10, TimeUnit.SECONDS)) { "test did not release Cron settlement" }
                                }
                            }
                        },
                    ) {
                        try {
                            withTimeout(5.seconds) { effectWritten.await() }
                            // Nothing is externally visible before JobStore.succeed commits.
                            assertTrue(db.readScheduleOutbox().isEmpty())
                            assertNull(db.dynamicEventSummary(cEvent2))
                            // Replace the lease ticket on another connection while keeping lease_until unexpired.
                            db.transaction {
                                exec(
                                    """
                                    UPDATE scheduled_jobs
                                    SET lease_owner = nextval('scheduler_ticket_seq')
                                    WHERE kind = 'schedule.fire' AND job_key = '$cId'
                                    """.trimIndent(),
                                )
                            }
                        } finally {
                            allowSettle.countDown()
                        }
                        withTimeout(5.seconds) { settleRolledBack.await() }
                    }
                }

                // Entire Cron effect rolled back: Fired(c, 1) still Pending with Owner interest, Fired(c, 2) absent, outbox empty, fire_seq=1.
                val cRow1 = assertNotNull(db.dynamicEventSummary(cEvent1))
                assertFalse(cRow1.occurred)
                assertEquals(
                    listOf(EventInterestSummary(ownerAgentId = AgentId(7), awaitId = null, ownerEpoch = null, position = null)),
                    db.interestsForEvent(cEvent1),
                )
                assertNull(db.dynamicEventSummary(cEvent2))
                assertTrue(db.interestsForEvent(cEvent2).isEmpty())
                assertTrue(db.readScheduleOutbox().isEmpty())
                assertEquals(1L, assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(cId)) } }).version.fireSeq)

                // Clean up cron job before Part B.
                assertTrue(repo.delete(cId))

                // Part B: OneShot lost lease rolls back schedules deletion, Fired(o, 1) emit, and outbox atomically.
                val now = db.transaction { pgClockTimestamp() }
                val oneShot = repo.create(AgentId(8), ScheduleTriggerSpec.At(now - 2.seconds), "oneshot-lost-lease")
                val oId = oneShot.scheduleId
                val oEvent1 = DynamicEventId.Fired(oId, 1L).encode()

                run {
                    val effectWritten = CompletableDeferred<Unit>()
                    val allowSettle = CountDownLatch(1)
                    val settleRolledBack = CompletableDeferred<Unit>()
                    val runner = object : PgTransactionRunner {
                        override suspend fun <R> write(block: JdbcTransaction.() -> R): R =
                            try {
                                db.suspendTransaction { block() }
                            } catch (t: Throwable) {
                                if (effectWritten.isCompleted) settleRolledBack.complete(Unit)
                                throw t
                            }
                    }
                    withScheduleEngine(
                        db = db,
                        externalWakeups = MutableSharedFlow(extraBufferCapacity = 4),
                        transactions = runner,
                        options = EngineOptions(capacity = 1, lease = 30.seconds, heartbeat = 10.seconds, rescan = 100.milliseconds),
                        configure = {
                            bind(FireScheduleJob) { firing ->
                                PgEffect { effNow ->
                                    fireScheduleInTx(
                                        schema = db.config.schema,
                                        scheduleId = firing.payload,
                                        fireSeq = firing.id.version.fireSeq,
                                        scheduledAt = firing.due,
                                        now = effNow,
                                    )
                                    effectWritten.complete(Unit)
                                    check(allowSettle.await(10, TimeUnit.SECONDS)) { "test did not release OneShot settlement" }
                                }
                            }
                        },
                    ) {
                        try {
                            withTimeout(5.seconds) { effectWritten.await() }
                            assertNotNull(repo.get(oId), "OneShot schedules deletion must not be visible before commit")
                            db.transaction {
                                exec(
                                    """
                                    UPDATE scheduled_jobs
                                    SET lease_owner = nextval('scheduler_ticket_seq')
                                    WHERE kind = 'schedule.fire' AND job_key = '$oId'
                                    """.trimIndent(),
                                )
                            }
                        } finally {
                            allowSettle.countDown()
                        }
                        withTimeout(5.seconds) { settleRolledBack.await() }
                    }
                }

                // Entire OneShot tx rolled back: schedules row still exists, Fired(o, 1) still Pending, outbox empty.
                assertNotNull(repo.get(oId))
                val oRow1 = assertNotNull(db.dynamicEventSummary(oEvent1))
                assertFalse(oRow1.occurred)
                assertEquals(
                    listOf(EventInterestSummary(ownerAgentId = AgentId(8), awaitId = null, ownerEpoch = null, position = null)),
                    db.interestsForEvent(oEvent1),
                )
                assertTrue(db.readScheduleOutbox().isEmpty())
            }
        }
    }

    test("delete retires unfulfilled Fired(s, n), resolves cross-tree Wait with SCHEDULE_DELETED, cancels L0 jobs in Level 9, and restores session_catalog_view lifecycle") {
        shared().withCleanSchedules { db ->
            db.transaction {
                seedRoot(7)
                seedRoot(8)
            }
            coroutineScope {
                val repo = PostgresScheduleRepository(db)
                val now = db.transaction { pgClockTimestamp() }
                val s = repo.create(AgentId(7), ScheduleTriggerSpec.At(now + 1.hours), "to-delete")
                val eventId = DynamicEventId.Fired(s.scheduleId, 1L).encode()
                assertEquals("scheduled", db.sessionLifecycle(7))

                // Register a cross-tree managed Builtin Wait on root 8 watching Fired(s, 1) with an ExpireAwait L0 job.
                val waitId = db.transaction {
                    acquireSessionTreeSharedLock(AgentId(8))
                    val watcher = lockAgentsAscending(mapOf(AgentId(8) to RowLockMode.KeyShare)).getValue(AgentId(8))
                    val (id, immediate) = registerBuiltinWaitLockedInTx(
                        schema = db.config.schema,
                        agentId = watcher.agentId,
                        epoch = watcher.revertClock,
                        callId = "call-cross-tree-wait",
                        targetEventIds = listOf(eventId),
                        expiresAt = now + 30.minutes,
                        now = now,
                    )
                    assertNull(immediate)
                    id
                }
                assertNotNull(db.transaction { withJobs { inspect(ExpireAwaitJob.ref(waitId.value)) } })
                assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(s.scheduleId)) } })

                // Also verify root schedule listing helper before delete.
                assertEquals(
                    listOf(s.scheduleId to eventId),
                    db.transaction { listRootScheduleIdsAndCurrentEvents(AgentId(7)) },
                )

                assertTrue(repo.delete(s.scheduleId))
                assertFalse(repo.delete(s.scheduleId))

                // schedules row deleted, session_catalog_view returns to 'active'.
                assertNull(repo.get(s.scheduleId))
                assertEquals("active", db.sessionLifecycle(7))

                // Level 9: BOTH FireScheduleJob AND cross-tree ExpireAwaitJob are cancelled.
                assertNull(db.transaction { withJobs { inspect(fireScheduleJobRef(s.scheduleId)) } })
                assertNull(db.transaction { withJobs { inspect(ExpireAwaitJob.ref(waitId.value)) } })

                // Plain Pending Fired(s, 1) and private Timeout(waitId) shells are cleaned up; zero interests remain.
                assertNull(db.dynamicEventSummary(eventId))
                assertNull(db.dynamicEventSummary(DynamicEventId.Timeout(waitId).encode()))
                assertTrue(db.interestsForEvent(eventId).isEmpty())

                // Surviving cross-tree Wait resolved as Retired("SCHEDULE_DELETED") with wait:<W> outbox (event_id = NULL).
                val waitOutbox = db.readBuiltinWaitOutbox()
                assertEquals(1, waitOutbox.size)
                val (recipient, outboxEventId, control) = waitOutbox.single()
                assertEquals(AgentId(8), recipient)
                assertNull(outboxEventId)
                assertEquals(waitDeliveryCommandId(waitId), control.commandId)
                assertEquals(waitId, control.awaitId)
                assertEquals("call-cross-tree-wait", control.callId)
                assertEquals(EventOutcome.Retired(eventId = eventId, reason = "SCHEDULE_DELETED"), control.outcome)

                // Verify batch Level 9 cancelScheduleJobsInOrder helper directly.
                val s2 = repo.create(AgentId(7), ScheduleTriggerSpec.At(now + 2.hours), "batch-cancel-a")
                val s3 = repo.create(AgentId(7), ScheduleTriggerSpec.At(now + 3.hours), "batch-cancel-b")
                db.transaction { cancelScheduleJobsInOrder(listOf(s3.scheduleId, s2.scheduleId, s2.scheduleId)) }
                assertNull(db.transaction { withJobs { inspect(fireScheduleJobRef(s2.scheduleId)) } })
                assertNull(db.transaction { withJobs { inspect(fireScheduleJobRef(s3.scheduleId)) } })
            }
        }
    }

    test("failed writes and deferred outbox failures roll back schedule, dynamic_events, and L0 jobs atomically without bumping changesNonce") {
        withIsolatedSchedulePostgres { db ->
            db.transaction {
                seedRoot(7)
                exec(
                    """
                    CREATE FUNCTION reject_sched_fn() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        RAISE EXCEPTION 'injected schedule failure' USING ERRCODE = '23514';
                    END;
                    $$
                    """.trimIndent(),
                )
            }
            coroutineScope {
                val repo = PostgresScheduleRepository(db)
                val now = db.transaction { pgClockTimestamp() }
                val firstAt = now + 10.minutes
                val secondAt = now + 20.minutes

                // Trigger rollback on schedules INSERT leaves dynamic_events, scheduled_jobs, and changesNonce clean.
                db.transaction { exec("CREATE TRIGGER reject_insert AFTER INSERT ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.create(AgentId(7), ScheduleTriggerSpec.At(firstAt), "rollback") }
                assertEquals(0L, repo.changesNonce.value)
                assertTrue(repo.list(AgentId(7)).isEmpty())
                assertEquals(0, db.transaction { exec("SELECT COUNT(*) FROM scheduled_jobs") { rs -> check(rs.next()); rs.getInt(1) } })
                assertEquals(0, db.transaction { exec("SELECT COUNT(*) FROM dynamic_events") { rs -> check(rs.next()); rs.getInt(1) } })

                db.transaction { exec("DROP TRIGGER reject_insert ON schedules") }
                val saved = repo.create(AgentId(7), ScheduleTriggerSpec.At(firstAt), "saved")
                assertEquals(1L, repo.changesNonce.value)

                // Trigger rollback on schedules UPDATE leaves trigger/L0 revision/changesNonce clean.
                db.transaction { exec("CREATE TRIGGER reject_update AFTER UPDATE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.update(saved.scheduleId, ScheduleTriggerSpec.At(secondAt), "rollback") }
                assertEquals(1L, repo.changesNonce.value)
                assertEquals(saved, repo.get(saved.scheduleId))
                assertEquals(1L, assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(saved.scheduleId)) } }).version.revision)

                // Trigger rollback on schedules DELETE leaves event/L0 job/changesNonce clean.
                db.transaction { exec("DROP TRIGGER reject_update ON schedules") }
                db.transaction { exec("CREATE TRIGGER reject_delete AFTER DELETE ON schedules FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()") }
                assertFailsWith<PostgresFailure> { repo.delete(saved.scheduleId) }
                assertEquals(1L, repo.changesNonce.value)
                assertEquals(saved, repo.get(saved.scheduleId))
                assertNotNull(db.transaction { withJobs { inspect(fireScheduleJobRef(saved.scheduleId)) } })
                db.transaction { exec("DROP TRIGGER reject_delete ON schedules") }

                // Deferred constraint trigger on pg_wakeup_outbox rolls back both OneShot deletion and Cron Fired(s, 2) pre-registration.
                db.transaction {
                    exec(
                        """
                        CREATE CONSTRAINT TRIGGER reject_outbox
                        AFTER INSERT ON pg_wakeup_outbox DEFERRABLE INITIALLY DEFERRED
                        FOR EACH ROW EXECUTE FUNCTION reject_sched_fn()
                        """.trimIndent(),
                    )
                }
                val cron = repo.create(AgentId(7), ScheduleTriggerSpec.Cron("*/5 * * * *"), "cron-outbox-fail", zone = TimeZone.UTC)
                val oneShotFailure = assertFailsWith<PostgresFailure> {
                    db.transaction {
                        fireScheduleInTx(db.config.schema, saved.scheduleId, 1L, saved.triggerAt, pgClockTimestamp())
                    }
                }
                assertEquals("23514", oneShotFailure.sqlState)
                assertEquals(saved, repo.get(saved.scheduleId))
                assertFalse(assertNotNull(db.dynamicEventSummary(DynamicEventId.Fired(saved.scheduleId, 1L).encode())).occurred)

                val cronFailure = assertFailsWith<PostgresFailure> {
                    db.transaction {
                        fireScheduleInTx(db.config.schema, cron.scheduleId, 1L, cron.triggerAt, pgClockTimestamp())
                    }
                }
                assertEquals("23514", cronFailure.sqlState)
                assertFalse(assertNotNull(db.dynamicEventSummary(DynamicEventId.Fired(cron.scheduleId, 1L).encode())).occurred)
                assertNull(db.dynamicEventSummary(DynamicEventId.Fired(cron.scheduleId, 2L).encode()))
                assertTrue(db.readScheduleOutbox().isEmpty())
            }
        }
    }

    test("shared PostgresListenHub scheduleWakeups advances changesNonce without dedicated LISTEN connections and description edit serializes cleanly behind firing") {
        openScheduleTestDatabase().use { fixture ->
            val db = fixture.database
            db.transaction { seedRoot(7) }
            fixture.openPeer("listen-peer", maximumPoolSize = 3).use { peerDb ->
                coroutineScope {
                    val hub = PostgresListenHub(peerDb, this)
                    val writer = PostgresScheduleRepository(db)
                    val reader = PostgresScheduleRepository(peerDb, scheduleWakeups = hub.scheduleWakeups)
                    try {
                        withTimeout(5.seconds) { hub.status.first { it == PostgresListenStatus.Listening } }
                        // Only the shared PostgresListenHub borrows a connection; PostgresScheduleRepository borrows 0 extra LISTEN connections.
                        val pool = peerDb.jdbcDataSource.unwrap(HikariDataSource::class.java)
                        assertEquals(1, pool.hikariPoolMXBean.activeConnections)

                        val now = db.transaction { pgClockTimestamp() }
                        val baseNonce = withTimeout(5.seconds) { reader.changesNonce.first { it >= 1L } }

                        val s = writer.create(AgentId(7), ScheduleTriggerSpec.Cron("*/5 * * * *"), "before edit", zone = TimeZone.UTC)
                        val afterCreate = withTimeout(5.seconds) { reader.changesNonce.first { it > baseNonce } }
                        assertEquals(s, reader.get(s.scheduleId))

                        // Description-only update blocked behind fireScheduleInTx holding schedules FOR UPDATE preserves both edits.
                        db.withHeldTestTransaction { blocker ->
                            val blockerPid = blocker.unwrap(PGConnection::class.java).backendPID
                            blocker.createStatement().use { it.execute("LOCK TABLE pg_wakeup_outbox IN ACCESS EXCLUSIVE MODE") }

                            val fireJob = async {
                                db.suspendTransaction {
                                    fireScheduleInTx(db.config.schema, s.scheduleId, 1L, s.triggerAt, pgClockTimestamp())
                                }
                            }
                            val firePid = db.awaitBlockedBackend(blockerPid)
                            val editJob = async { writer.update(s.scheduleId, description = "after edit") }
                            db.awaitBlockedBackend(firePid)
                            blocker.commit()

                            withTimeout(5.seconds) {
                                fireJob.await()
                                val edited = assertNotNull(editJob.await())
                                assertEquals("after edit", edited.description)
                            }
                        }

                        val afterEdit = withTimeout(5.seconds) { reader.changesNonce.first { it > afterCreate } }
                        assertEquals(
                            listOf(
                                ScheduleOutboxRow(
                                    agentId = AgentId(7),
                                    commandId = ownerEventCommandId(DynamicEventId.Fired(s.scheduleId, 1L).encode(), AgentId(7)),
                                    eventId = DynamicEventId.Fired(s.scheduleId, 1L).encode(),
                                    event = StableScheduleEvent(s.scheduleId, "before edit"),
                                ),
                            ),
                            db.readScheduleOutbox(),
                        )

                        // Explicit notifyChangesInTransaction broadcasts across peers even on custom transactions.
                        db.transaction { writer.notifyChangesInTransaction(this) }
                        val afterManualNotify = withTimeout(5.seconds) { reader.changesNonce.first { it > afterEdit } }

                        assertTrue(writer.delete(s.scheduleId))
                        withTimeout(5.seconds) { reader.changesNonce.first { it > afterManualNotify } }
                        assertNull(reader.get(s.scheduleId))
                    } finally {
                        withContext(NonCancellable) {
                            reader.closeAndJoin()
                            hub.closeAndJoin()
                        }
                    }
                }
            }
        }
    }
}
