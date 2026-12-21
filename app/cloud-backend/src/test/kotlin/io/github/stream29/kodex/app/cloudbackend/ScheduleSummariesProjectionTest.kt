@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentschedule.ManagedScheduleCatalogPort
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSessionCatalog
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

private val scheduleSummaryDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private suspend fun withScheduleSummarySchema(
    turnStore: TurnStore,
    block: suspend CoroutineScope.(PostgresDatabase, PostgresKodexSessionRepository) -> Unit,
) = coroutineScope {
    val schema = "schedsum_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(scheduleSummaryDatabase),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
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
            ownedProviderModelCatalog(OfflineModelClient, provider).use { models ->
                val dependencies = KodexAgentDependencies(
                    OfflineModelClient,
                    models,
                    TestAgentContextSettings,
                    turnStore = turnStore,
                )
                val sessions = PostgresKodexSessionRepository(
                    database = db,
                    dependencies = dependencies,
                    catalogNotifier = SessionGroupNonces(),
                )
                try {
                    block(db, sessions)
                } finally {
                    sessions.closeAndJoin()
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

val postgresScheduleSummariesProjectionTest by testSuite(
    testConfig = if (scheduleSummaryDatabase == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("scheduleSummaries skips environments and TurnStore probes while preserving CLI projection and keeping managedSchedules intact") {
        InMemoryTurnStore(nowMs = { 1_000_000L }).use { baseTurnStore ->
            var failOnProbe = false
            var turnStoreProbeCalls = 0
            var environmentProbeCalls = 0

            val probingTurnStore = object : TurnStore by baseTurnStore {
                override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> {
                    turnStoreProbeCalls += 1
                    if (failOnProbe) error("Unexpected TurnStore.listActiveAgents call during scheduleSummaries")
                    return baseTurnStore.listActiveAgents(agentIds)
                }

                override suspend fun getTurnState(agentId: AgentId): TurnState {
                    turnStoreProbeCalls += 1
                    if (failOnProbe) error("Unexpected TurnStore.getTurnState call during scheduleSummaries")
                    return baseTurnStore.getTurnState(agentId)
                }
            }

            val envDescriptors = listOf(
                EnvironmentDescriptor(
                    environmentId = EnvironmentId("env-online"),
                    displayName = "Online Host",
                    osPlatform = OsPlatform.Linux,
                    hostname = "online-box",
                    status = EnvironmentStatus.Online,
                ),
                EnvironmentDescriptor(
                    environmentId = EnvironmentId("env-offline"),
                    displayName = "Offline Host",
                    osPlatform = OsPlatform.Macos,
                    hostname = "offline-box",
                    status = EnvironmentStatus.Offline,
                ),
            )

            withScheduleSummarySchema(probingTurnStore) { db, sessions ->
                val provider = AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))
                val rootOps = sessions.create(AgentCwd("env-online", "/workspace/ops"), provider, "Ops Root")
                val rootBlank = sessions.create(AgentCwd("env-offline", "/workspace/blank"), provider, "WillBeBlank")

                val opsCreatedAt = Instant.parse("2025-01-01T00:00:00Z")
                val opsUpdatedAt = Instant.parse("2025-01-02T03:04:05Z")
                val blankCreatedAt = Instant.parse("2025-02-01T00:00:00Z")
                val blankUpdatedAt = Instant.parse("2025-02-02T06:07:08Z")

                db.transaction {
                    exec(
                        """
                        UPDATE agents
                        SET created_at = '$opsCreatedAt'::timestamptz,
                            updated_at = '$opsUpdatedAt'::timestamptz
                        WHERE agent_id = ${rootOps.value}
                        """.trimIndent(),
                    )
                    exec(
                        """
                        UPDATE agents
                        SET name = '   ',
                            created_at = '$blankCreatedAt'::timestamptz,
                            updated_at = '$blankUpdatedAt'::timestamptz
                        WHERE agent_id = ${rootBlank.value}
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO agent_commits (agent_id, commit_index, part_index, commit_type, created_at, payload)
                        VALUES (${rootOps.value}, 1, 0, 'Snapshot.AskUser', now(),
                                '{"type":"Snapshot.AskUser","entries":[{"answer":null}]}'::jsonb),
                               (${rootOps.value}, 2, 0, 'Snapshot.PendingTools', now(),
                                '{"type":"Snapshot.PendingTools","items":[{"type":"await_event"}]}'::jsonb),
                               (${rootBlank.value}, 1, 0, 'Completed.Failure', now(),
                                '{"type":"Completed.Failure"}'::jsonb)
                        """.trimIndent(),
                    )
                }

                val liveLease = baseTurnStore.startTurn(rootOps, TurnLeaseId("ops-live")).leaseId
                val catalog = PostgresUnifiedSessionCatalog(
                    database = db,
                    dispatcher = db.ioDispatcher,
                    sessions = sessions,
                    environments = {
                        environmentProbeCalls += 1
                        if (failOnProbe) error("Unexpected environments() call during scheduleSummaries")
                        envDescriptors
                    },
                    scope = this,
                    catalogWakeups = emptyFlow(),
                    fallbackRefreshInterval = Duration.INFINITE,
                )

                try {
                    PostgresScheduleStore(db, scope = this).use { store ->
                        val schedules = ScheduleService(
                            store = store,
                            targetGuard = PostgresScheduleTargetGuard(db),
                            wakeup = PostgresScheduleWakeupPort(db),
                            managedCatalog = object : ManagedScheduleCatalogPort {
                                override suspend fun listAll(): List<ManagedScheduleEntry> = catalog.managedSchedules()
                                override suspend fun listSummaries(): List<ScheduleSummary> = catalog.scheduleSummaries()
                            },
                        )

                        // Same root (rootOps): enabled zoned cron + paused one-shot + dead-letter enabled one-shot.
                        val sCron = schedules.create(
                            agentId = rootOps,
                            trigger = ScheduleTriggerSpec.Cron("CRON_TZ=Asia/Shanghai 0 9 * * 1-5"),
                            description = "ops-cron",
                            message = "check metrics",
                        )
                        val sPaused = schedules.create(
                            agentId = rootOps,
                            trigger = ScheduleTriggerSpec.At(Instant.parse("2090-06-01T00:00:00Z")),
                            description = "ops-paused",
                            message = "manual run",
                        ).let { created -> schedules.update(created.scheduleId, enabled = false) }
                        val sDeadLetter = schedules.create(
                            agentId = rootOps,
                            trigger = ScheduleTriggerSpec.At(Instant.parse("2085-01-01T00:00:00Z")),
                            description = "ops-dead-letter",
                            message = "retry failed",
                        )
                        // Second root (rootBlank): whitespace session name, offline env, earlier one-shot.
                        val sBlank = schedules.create(
                            agentId = rootBlank,
                            trigger = ScheduleTriggerSpec.At(Instant.parse("2080-01-01T00:00:00Z")),
                            description = "blank-root-timer",
                            message = "wake unnamed",
                        )

                        db.transaction {
                            exec(
                                """
                                UPDATE scheduled_jobs
                                SET status = 'dead_letter', attempt = 1, last_error = 'worker crashed'
                                WHERE kind = 'schedule.fire' AND job_key = '${sDeadLetter.scheduleId}'
                                """.trimIndent(),
                            )
                        }

                        val expectedOrder = listOf(
                            sCron.scheduleId,
                            sBlank.scheduleId,
                            sDeadLetter.scheduleId,
                            sPaused.scheduleId,
                        )

                        val cli = object : CliCoreBackend by unusedPorts {
                            override suspend fun listAllSchedules(): List<ScheduleSummary> = schedules.listSummaries()
                        }.engine()

                        // Arm zero-call probes for both environments() and TurnStore.
                        turnStoreProbeCalls = 0
                        environmentProbeCalls = 0
                        failOnProbe = true

                        val directSummaries = catalog.scheduleSummaries()
                        val serviceSummaries = schedules.listSummaries()
                        val cliBody = cli.runCliText("schedule", "list", "--all")

                        assertEquals(0, environmentProbeCalls, "scheduleSummaries must not invoke environments()")
                        assertEquals(0, turnStoreProbeCalls, "scheduleSummaries must not invoke TurnStore")
                        assertEquals(directSummaries, serviceSummaries)
                        assertEquals(expectedOrder, directSummaries.map { it.record.scheduleId })

                        val byId = directSummaries.associateBy { it.record.scheduleId }

                        val cronSummary = byId.getValue(sCron.scheduleId)
                        assertEquals(rootOps, cronSummary.record.agentId)
                        assertEquals("CRON_TZ=Asia/Shanghai 0 9 * * 1-5", cronSummary.record.cron)
                        assertNotNull(cronSummary.record.triggerAt)
                        assertEquals(sCron.createdAt, cronSummary.record.createdAt)
                        assertNotEquals(opsCreatedAt, cronSummary.record.createdAt)
                        assertNull(cronSummary.record.deadLetterError)
                        assertEquals("Ops Root", cronSummary.sessionName)
                        assertEquals("/workspace/ops", cronSummary.cwd)
                        assertEquals("env-online", cronSummary.environmentId)

                        val pausedSummary = byId.getValue(sPaused.scheduleId)
                        assertEquals(rootOps, pausedSummary.record.agentId)
                        assertFalse(pausedSummary.record.enabled)
                        assertEquals(Instant.parse("2090-06-01T00:00:00Z"), pausedSummary.record.triggerAt)
                        assertEquals("Ops Root", pausedSummary.sessionName)
                        assertEquals("/workspace/ops", pausedSummary.cwd)
                        assertEquals("env-online", pausedSummary.environmentId)

                        val deadLetterSummary = byId.getValue(sDeadLetter.scheduleId)
                        assertEquals("worker crashed", deadLetterSummary.record.deadLetterError)
                        assertEquals("Ops Root", deadLetterSummary.sessionName)

                        val blankSummary = byId.getValue(sBlank.scheduleId)
                        assertEquals(rootBlank, blankSummary.record.agentId)
                        assertEquals(sBlank.createdAt, blankSummary.record.createdAt)
                        assertNotEquals(blankCreatedAt, blankSummary.record.createdAt)
                        assertNull(blankSummary.sessionName)
                        assertEquals("/workspace/blank", blankSummary.cwd)
                        assertEquals("env-offline", blankSummary.environmentId)

                        val cliRows = Json.parseToJsonElement(cliBody).jsonArray.map { it.jsonObject }
                        assertEquals(4, cliRows.size)
                        val expectedKeys = setOf("record", "root_agent_id", "session_name", "cwd", "environment_id")
                        cliRows.forEach { row -> assertEquals(expectedKeys, row.keys) }
                        assertEquals(
                            expectedOrder.map(::JsonPrimitive),
                            cliRows.map { it.getValue("record").jsonObject.getValue("schedule_id") },
                        )
                        assertEquals(JsonPrimitive("Ops Root"), cliRows[0]["session_name"])
                        assertEquals(JsonPrimitive("/workspace/ops"), cliRows[0]["cwd"])
                        assertEquals(JsonPrimitive("env-online"), cliRows[0]["environment_id"])
                        assertEquals(JsonNull, cliRows[1]["session_name"])
                        assertEquals(JsonPrimitive("/workspace/blank"), cliRows[1]["cwd"])
                        assertEquals(JsonPrimitive("env-offline"), cliRows[1]["environment_id"])
                        assertEquals(
                            JsonPrimitive("worker crashed"),
                            cliRows[2].getValue("record").jsonObject["dead_letter_error"],
                        )

                        // Disarm failure and verify managedSchedules() / listAll() still populates full session state.
                        failOnProbe = false
                        val managed = schedules.listAll()
                        assertTrue(environmentProbeCalls > 0, "managedSchedules should still sample environments()")
                        assertTrue(turnStoreProbeCalls > 0, "managedSchedules should still sample TurnStore running agents")
                        assertEquals(expectedOrder, managed.map { it.record.scheduleId })

                        val managedById = managed.associateBy { it.record.scheduleId }
                        val managedOps = managedById.getValue(sCron.scheduleId)
                        assertTrue(managedOps.sessionRunning)
                        assertTrue(managedOps.sessionHasPendingAsk)
                        assertTrue(managedOps.sessionAwaitingEvent)
                        assertFalse(managedOps.sessionHasError)
                        assertTrue(managedOps.environmentOnline)
                        assertEquals(opsCreatedAt, managedOps.createdAt)
                        assertEquals(opsUpdatedAt, managedOps.updatedAt)
                        assertEquals(sCron.createdAt, managedOps.record.createdAt)

                        val managedBlank = managedById.getValue(sBlank.scheduleId)
                        assertFalse(managedBlank.sessionRunning)
                        assertFalse(managedBlank.sessionHasPendingAsk)
                        assertFalse(managedBlank.sessionAwaitingEvent)
                        assertTrue(managedBlank.sessionHasError)
                        assertFalse(managedBlank.environmentOnline)
                        assertNull(managedBlank.sessionName)
                        assertEquals("/workspace/blank", managedBlank.cwd)
                        assertEquals("env-offline", managedBlank.environmentId)
                        assertEquals(blankCreatedAt, managedBlank.createdAt)
                        assertEquals(blankUpdatedAt, managedBlank.updatedAt)
                    }
                } finally {
                    catalog.closeAndJoin()
                    baseTurnStore.releaseAndWake(rootOps, liveLease)
                }
            }
        }
    }

    test("scheduleSummaries does not invoke agent_history_frontier while managedSchedules still relies on it") {
        InMemoryTurnStore(nowMs = { 1_000_000L }).use { turnStore ->
            withScheduleSummarySchema(turnStore) { db, sessions ->
                val provider = AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))
                val root = sessions.create(AgentCwd("env-1", "/repo"), provider, "Guard Root")
                val catalog = PostgresUnifiedSessionCatalog(
                    database = db,
                    dispatcher = db.ioDispatcher,
                    sessions = sessions,
                    environments = { emptyList() },
                    scope = this,
                    catalogWakeups = emptyFlow(),
                    fallbackRefreshInterval = Duration.INFINITE,
                )
                try {
                    PostgresScheduleStore(db, scope = this).use { store ->
                        val schedules = ScheduleService(
                            store = store,
                            targetGuard = PostgresScheduleTargetGuard(db),
                            wakeup = PostgresScheduleWakeupPort(db),
                        )
                        val created = schedules.create(
                            agentId = root,
                            trigger = ScheduleTriggerSpec.DelaySeconds(60),
                            description = "guard-test",
                            message = "ping",
                        )

                        db.transaction {
                            exec(
                                """
                                CREATE OR REPLACE FUNCTION agent_history_frontier(
                                    target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
                                ) RETURNS TEXT LANGUAGE plpgsql STABLE AS 'BEGIN
                                    RAISE EXCEPTION ''agent_history_frontier must not be called by scheduleSummaries'';
                                END;'
                                """.trimIndent(),
                            )
                        }

                        val summary = catalog.scheduleSummaries().single()
                        assertEquals(created.scheduleId, summary.record.scheduleId)
                        assertEquals("Guard Root", summary.sessionName)
                        assertEquals("/repo", summary.cwd)
                        assertEquals("env-1", summary.environmentId)

                        val managedFailure = assertFailsWith<PostgresFailure> { catalog.managedSchedules() }
                        assertTrue(
                            "agent_history_frontier must not be called by scheduleSummaries" in managedFailure.message.orEmpty(),
                            "Unexpected PostgresFailure: ${managedFailure.message}",
                        )
                    }
                } finally {
                    catalog.closeAndJoin()
                }
            }
        }
    }
}
