package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.postgres.bindScheduleJob
import io.github.stream29.kodex.agentschedule.postgres.fireScheduleInTx
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.eventbus.contract.ownerEventCommandId
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.eventbus.postgres.scheduleFireJobRef
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.scheduler.postgres.withJobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val scheduleTestDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private class RecordingCatalogRefreshBus : CatalogRefreshBus {
    private val count = AtomicInteger(0)
    val publishCount: Int get() = count.get()

    override suspend fun publishChange() {
        count.incrementAndGet()
    }

    override fun subscribeChanges(): Flow<Unit> = emptyFlow()
}

private class ScheduleFixture(
    val db: PostgresDatabase,
    val schema: String,
    val root: AgentId,
    val sessions: PostgresKodexSessionRepository,
    val schedules: ScheduleService,
    val catalogRefreshes: RecordingCatalogRefreshBus,
) {
    fun now() = db.transaction { pgClockTimestamp() }
    fun job(id: Long) = db.transaction { withJobs { inspect(scheduleFireJobRef(id)) } }

    fun deliveries(): List<TurnControl.Steer> = db.transaction {
        (connection.connection as Connection).createStatement().use { statement ->
            statement.executeQuery("SELECT event_id, command_id, payload_json FROM pg_wakeup_outbox ORDER BY id").use { rows ->
                buildList {
                    while (rows.next()) {
                        assertNull(rows.getString(1))
                        val command = TurnControlJson.decodeFromString(TurnControl.serializer(), rows.getString(3))
                        assertEquals(command.commandId, rows.getString(2))
                        add(assertIs<TurnControl.Steer>(command))
                    }
                }
            }
        }
    }

    /** Run the production handler and wait for its transaction, including L0 success, to commit. */
    suspend fun fireDue(expectedDeliveries: Int) = coroutineScope {
        val scheduler = postgresScheduler(
            transactions = object : PgTransactionRunner {
                override suspend fun <R> write(block: JdbcTransaction.() -> R): R = db.suspendTransaction { block() }
            },
            connections = db.jdbcDataSource,
            schema = db.config.schema,
            options = EngineOptions(1, 10.seconds, 2.seconds, 50.milliseconds),
            externalWakeups = emptyFlow(),
        ) { bindScheduleJob(schedules, db.config.schema) }
        val worker = launch { scheduler.run() }
        try {
            withTimeout(10.seconds) {
                while (deliveries().size < expectedDeliveries) delay(25.milliseconds)
            }
        } finally {
            worker.cancelAndJoin()
        }
        assertEquals(expectedDeliveries, deliveries().size)
    }
}

private suspend fun withSchedules(block: suspend ScheduleFixture.() -> Unit) = withContext(Dispatchers.Default) {
    val schema = "schedule_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(scheduleTestDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 2),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
            ownedProviderModelCatalog(OfflineModelClient, provider).use { catalog ->
                InMemoryTurnStore().use { store ->
                    val dependencies = KodexAgentDependencies(OfflineModelClient, catalog, TestAgentContextSettings, turnStore = store)
                    val sessions = PostgresKodexSessionRepository(db, dependencies)
                    try {
                        PostgresScheduleStore(db).use { scheduleStore ->
                            val catalogRefreshes = RecordingCatalogRefreshBus()
                            val schedules = ScheduleService(
                                store = scheduleStore,
                                targetGuard = PostgresScheduleTargetGuard(db),
                                wakeup = PostgresScheduleWakeupPort(db),
                                catalogRefresh = catalogRefreshes,
                            )
                            val root = sessions.create(AgentCwd("test", "/"), AgentProviderConfig.Responses("test", OpenAiModelId("test")))
                            ScheduleFixture(db, schema, root, sessions, schedules, catalogRefreshes).block()
                        }
                    } finally {
                        sessions.closeAndJoin()
                    }
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

val postgresScheduleRepositoryTest by testSuite(
    testConfig = if (scheduleTestDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("paused edits keep the rule, block archive and deliver an overdue timer exactly once on resume") {
        withSchedules {
            val before = now()
            val timer = schedules.create(root, ScheduleTriggerSpec.DelaySeconds(60), "old", "old body")
            val id = timer.scheduleId
            assertEquals(1, catalogRefreshes.publishCount)
            assertTrue(assertNotNull(timer.triggerAt) in (before + 60.seconds)..(now() + 60.seconds))
            assertEquals(timer.copy(enabled = false), schedules.update(id, enabled = false))
            assertEquals(2, catalogRefreshes.publishCount)
            assertNull(job(id))
            val past = before - 1.days
            val body = "  run this\nnow  "
            val paused = assertNotNull(schedules.updateOrNull(id, ScheduleTriggerSpec.At(past), "label", body))
            assertEquals(3, catalogRefreshes.publishCount)
            assertFalse(paused.enabled)
            assertEquals(past, paused.triggerAt)
            assertNull(job(id))
            assertEquals(SessionLifecycle.Scheduled, sessions.getEntry(root).lifecycle)
            assertFailsWith<SchedulesPreventArchiving> { sessions.archiveSession(root) }
            db.transaction { fireScheduleInTx(schedules, schema, id, pgClockTimestamp()) }
            assertFalse(schedules.fire(id, now()))
            assertEquals(3, catalogRefreshes.publishCount)
            assertTrue(deliveries().isEmpty())
            val resumedAt = now()
            val active = assertNotNull(schedules.updateOrNull(id, enabled = true))
            assertEquals(4, catalogRefreshes.publishCount)
            assertTrue(active.enabled)
            assertTrue(assertNotNull(active.triggerAt) in resumedAt..now())
            assertEquals(active.triggerAt, assertNotNull(job(id)).scheduledAt)
            fireDue(1)
            val steer = deliveries().single()
            assertEquals(StableScheduleEvent(id, "label", body), steer.events.single())
            assertEquals(root, steer.ownerAgentId)
            assertEquals(RevertClock(1), steer.targetEpoch)
            assertEquals("schedule:$id:fire:1", steer.sourceEventId)
            assertNull(schedules.get(id))
            assertNull(job(id))
            assertEquals(SessionLifecycle.Active, sessions.getEntry(root).lifecycle)
        }
    }

    test("cron restarts in the future with no catch-up and unique source IDs across L0 recreation") {
        withSchedules {
            val cron = "CRON_TZ=Asia/Shanghai 0 9 * * *"
            val record = schedules.create(root, ScheduleTriggerSpec.Cron("  $cron  "), "daily", "first")
            val id = record.scheduleId
            assertEquals(cron, record.cron)
            fun makeDue() = db.transaction {
                exec(
                    """UPDATE scheduled_jobs SET scheduled_at = now() - interval '2 days', ready_at = now()
                       WHERE kind = 'schedule.fire' AND job_key = '$id'""",
                )
            }
            makeDue()
            fireDue(1)
            makeDue()
            val paused = assertNotNull(schedules.updateOrNull(id, enabled = false))
            assertNull(paused.triggerAt)
            assertNull(job(id))
            val edited = assertNotNull(schedules.updateOrNull(id, ScheduleTriggerSpec.Cron("CRON_TZ=+08:00  5 8 * * *"), message = "second"))
            assertFalse(edited.enabled)
            assertEquals("CRON_TZ=+08:00 5 8 * * *", edited.cron)
            assertNull(edited.triggerAt)
            assertNull(job(id))
            val before = now()
            val active = assertNotNull(schedules.updateOrNull(id, enabled = true))
            val next = assertNotNull(active.triggerAt)
            val expression = CronExpression("5 8 * * *")
            val zone = TimeZone.of("+08:00")
            assertTrue(next in nextCronTriggerAt(expression, before, zone)..nextCronTriggerAt(expression, now(), zone))
            assertEquals(next, assertNotNull(job(id)).scheduledAt)
            assertEquals(1, deliveries().size)
            makeDue()
            fireDue(2)
            val commands = deliveries()
            assertEquals(listOf("first", "second"), commands.map { assertIs<StableScheduleEvent>(it.events.single()).message })
            for ((index, command) in commands.withIndex()) {
                val source = "schedule:$id:fire:${index + 1}"
                assertEquals(source, command.sourceEventId)
                assertEquals(ownerEventCommandId(source, root), command.commandId)
            }
            db.transaction {
                exec("SELECT fire_seq, (SELECT count(*) FROM dynamic_events) FROM schedules WHERE schedule_id = $id") { rows ->
                    assertTrue(rows.next())
                    assertEquals(2L, rows.getLong(1))
                    assertEquals(0L, rows.getLong(2))
                }
            }
        }
    }

    test("enabled edits preserve a live job, replace dead letters and reject invalid changes atomically") {
        withSchedules {
            val timer = ScheduleTriggerSpec.DelaySeconds(60)
            assertFailsWith<IllegalArgumentException> { schedules.create(root, timer, " ", "body") }
            assertFailsWith<IllegalArgumentException> { schedules.create(root, timer, "label", "\n") }
            val missingAgentError = assertFailsWith<IllegalArgumentException> {
                schedules.create(AgentId(999_999), timer, "label", "body")
            }
            assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, assertIs<GlobalOperationRejected>(missingAgentError.cause).code)
            assertEquals(0, catalogRefreshes.publishCount)
            val id = schedules.create(root, timer, "label", "body").scheduleId
            val original = assertNotNull(job(id))
            val refreshesAfterCreate = catalogRefreshes.publishCount
            assertFailsWith<IllegalArgumentException> { schedules.update(id) }
            assertFailsWith<IllegalArgumentException> { schedules.update(id, ScheduleTriggerSpec.Cron("0 9 * * *")) }
            assertFailsWith<IllegalArgumentException> { schedules.update(id, ScheduleTriggerSpec.Cron("CRON_TZ=Invalid/Zone 0 9 * * *")) }
            val missingScheduleError = assertFailsWith<IllegalArgumentException> {
                schedules.update(999_999L, enabled = false)
            }
            assertEquals(BusinessErrorCode.SCHEDULE_NOT_FOUND, assertIs<GlobalOperationRejected>(missingScheduleError.cause).code)
            assertNull(schedules.updateOrNull(999_999L, enabled = false))
            assertEquals(refreshesAfterCreate, catalogRefreshes.publishCount)
            schedules.update(id, message = "changed", enabled = true)
            assertEquals(original, job(id))
            schedules.update(id, ScheduleTriggerSpec.DelaySeconds(120))
            assertTrue(assertNotNull(job(id)).scheduledAt > original.scheduledAt)
            db.transaction {
                exec("UPDATE scheduled_jobs SET status = 'dead_letter', attempt = 1, last_error = 'fixture' WHERE kind = 'schedule.fire' AND job_key = '$id'")
            }
            assertEquals("fixture", assertNotNull(schedules.get(id)).deadLetterError)
            val replaced = assertNotNull(schedules.updateOrNull(id, ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *")))
            assertNull(replaced.deadLetterError)
            assertEquals(JobStatus.Scheduled, assertNotNull(job(id)).status)
            val refreshesBeforeDelete = catalogRefreshes.publishCount
            assertTrue(schedules.delete(id))
            assertEquals(refreshesBeforeDelete + 1, catalogRefreshes.publishCount)
            assertNull(job(id))
            assertFalse(schedules.delete(id))
            assertEquals(refreshesBeforeDelete + 1, catalogRefreshes.publishCount)
            assertEquals(SessionLifecycle.Active, sessions.getEntry(root).lifecycle)

            sessions.archiveSession(root)
            val archivedError = assertFailsWith<IllegalArgumentException> {
                schedules.create(root, timer, "label", "body")
            }
            assertEquals(BusinessErrorCode.INVALID_SCHEDULE, assertIs<GlobalOperationRejected>(archivedError.cause).code)
            assertTrue("Unarchive" in archivedError.message.orEmpty())
        }
    }

    test("list sorts active times with ID ties before paused IDs; root deletion cancels all jobs") {
        withSchedules {
            val at = now() + 1.days
            suspend fun create(days: Int) =
                schedules.create(root, ScheduleTriggerSpec.At(at + days.days), "label", "body").scheduleId
            val later = create(2)
            val pausedFirst = create(4)
            val earlier = create(1)
            val pausedLast = create(0)
            val tied = create(1)
            schedules.update(pausedFirst, enabled = false)
            schedules.update(pausedLast, enabled = false)
            val expected = listOf(earlier, tied, later, pausedFirst, pausedLast)
            assertEquals(expected, schedules.list(root).map { it.scheduleId })
            assertEquals(expected, schedules.listAll().map { it.record.scheduleId })
            assertTrue(schedules.delete(pausedFirst))
            assertEquals(SessionLifecycle.Scheduled, sessions.getEntry(root).lifecycle)
            sessions.delete(root)
            assertTrue(schedules.listAll().isEmpty())
            for (id in expected) assertNull(job(id))
        }
    }
}
