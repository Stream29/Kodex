@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class CliScheduleListCommandTest {
    private val expectedManagedRowKeys = setOf(
        "record",
        "root_agent_id",
        "session_name",
        "cwd",
        "environment_id",
    )

    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private fun context(vararg args: String, caller: AgentId? = null): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        val identity = if (caller == null) {
            CallerIdentity.OperatorBearer(credential)
        } else {
            CallerIdentity.AgentCli(AgentCliHostKey(caller, "inv-1", EnvironmentId("env-1")), credential)
        }
        return CliContext(identity, CliInvocation.Command(args.toList(), cwd = "/repo"))
    }

    @Test
    fun scheduleListAllEmitsExactFiveJsonFieldsForSameRootAndMultipleRoots() = runBlocking {
        var listAllCalls = 0
        val created = Instant.parse("2026-12-06T00:00:00Z")
        val nextCron = Instant.parse("2026-12-07T01:00:00Z")
        val oneShot = Instant.parse("2026-12-08T00:00:00Z")
        val summaries = listOf(
            ScheduleSummary(
                record = ScheduleRecord(
                    scheduleId = 101L,
                    agentId = AgentId(7),
                    triggerAt = nextCron,
                    cron = "CRON_TZ=Asia/Shanghai 0 9 * * 1-5",
                    description = "ops-cron",
                    message = "check metrics",
                    enabled = true,
                    createdAt = created,
                    deadLetterError = "timeout",
                ),
                sessionName = "Ops",
                cwd = "/workspace/ops",
                environmentId = "env-1",
            ),
            ScheduleSummary(
                record = ScheduleRecord(
                    scheduleId = 102L,
                    agentId = AgentId(7),
                    triggerAt = oneShot,
                    cron = null,
                    description = "ops-paused",
                    message = "manual run",
                    enabled = false,
                    createdAt = created,
                ),
                sessionName = "Ops",
                cwd = "/workspace/ops",
                environmentId = "env-1",
            ),
            ScheduleSummary(
                record = ScheduleRecord(
                    scheduleId = 103L,
                    agentId = AgentId(9),
                    triggerAt = null,
                    cron = "CRON_TZ=UTC 0 12 * * *",
                    description = "unnamed-paused-cron",
                    message = "ping",
                    enabled = false,
                    createdAt = created,
                ),
                sessionName = null,
                cwd = null,
                environmentId = "",
            ),
        )

        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAllSchedules(): List<ScheduleSummary> {
                    listAllCalls += 1
                    return summaries
                }
            })
        })

        val result = assertIs<CliResult.Text>(engine.execute(context("schedule", "list", "--all")))
        assertEquals(0, result.exitCode, result.body)
        assertEquals(1, listAllCalls)

        val rows = Json.parseToJsonElement(result.body).jsonArray.map { it.jsonObject }
        assertEquals(3, rows.size)
        rows.forEach { row ->
            assertEquals(expectedManagedRowKeys, row.keys)
        }

        assertEquals(
            buildJsonObject {
                put(
                    "record",
                    buildJsonObject {
                        put("schedule_id", 101L)
                        put("agent_id", 7)
                        put("trigger_at", nextCron.toString())
                        put("cron", "CRON_TZ=Asia/Shanghai 0 9 * * 1-5")
                        put("description", "ops-cron")
                        put("message", "check metrics")
                        put("enabled", true)
                        put("created_at", created.toString())
                        put("dead_letter_error", "timeout")
                    },
                )
                put("root_agent_id", 7)
                put("session_name", "Ops")
                put("cwd", "/workspace/ops")
                put("environment_id", "env-1")
            },
            rows[0],
        )
        assertEquals(
            buildJsonObject {
                put(
                    "record",
                    buildJsonObject {
                        put("schedule_id", 102L)
                        put("agent_id", 7)
                        put("trigger_at", oneShot.toString())
                        put("cron", JsonNull)
                        put("description", "ops-paused")
                        put("message", "manual run")
                        put("enabled", false)
                        put("created_at", created.toString())
                    },
                )
                put("root_agent_id", 7)
                put("session_name", "Ops")
                put("cwd", "/workspace/ops")
                put("environment_id", "env-1")
            },
            rows[1],
        )
        assertEquals(
            buildJsonObject {
                put(
                    "record",
                    buildJsonObject {
                        put("schedule_id", 103L)
                        put("agent_id", 9)
                        put("trigger_at", JsonNull)
                        put("cron", "CRON_TZ=UTC 0 12 * * *")
                        put("description", "unnamed-paused-cron")
                        put("message", "ping")
                        put("enabled", false)
                        put("created_at", created.toString())
                    },
                )
                put("root_agent_id", 9)
                put("session_name", JsonNull)
                put("cwd", JsonNull)
                put("environment_id", "")
            },
            rows[2],
        )
        assertFalse("dead_letter_error" in rows[1].getValue("record").jsonObject)
    }

    @Test
    fun scheduleListAllReturnsEmptyArrayWhenNoSchedulesExist() = runBlocking {
        var listAllCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAllSchedules(): List<ScheduleSummary> {
                    listAllCalls += 1
                    return emptyList()
                }
            })
        })

        val result = assertIs<CliResult.Text>(engine.execute(context("schedule", "list", "--all")))
        assertEquals(0, result.exitCode, result.body)
        assertEquals(1, listAllCalls)
        assertEquals(emptyList(), Json.parseToJsonElement(result.body).jsonArray.toList())
    }

    @Test
    fun scheduleListRejectsAllWithAgentWithoutCallingBackend() = runBlocking {
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(unusedPorts)
        })

        val operatorUsage = assertIs<CliResult.Text>(engine.execute(context("schedule", "list", "--all", "--agent=7")))
        assertEquals(2, operatorUsage.exitCode, operatorUsage.body)

        val agentUsage = assertIs<CliResult.Text>(
            engine.execute(context("schedule", "list", "--all", "--agent=7", caller = AgentId(7))),
        )
        assertEquals(2, agentUsage.exitCode, agentUsage.body)
    }

    @Test
    fun scheduleListWithoutAllDelegatesToSingleRootListSchedules() = runBlocking {
        val requestedTargets = mutableListOf<AgentId>()
        val created = Instant.parse("2026-12-06T00:00:00Z")
        val recordFor7 = ScheduleRecord(
            scheduleId = 1L,
            agentId = AgentId(7),
            triggerAt = Instant.parse("2026-12-06T01:00:00Z"),
            cron = null,
            description = "check-7",
            message = "ping-7",
            enabled = true,
            createdAt = created,
        )
        val recordFor11 = ScheduleRecord(
            scheduleId = 2L,
            agentId = AgentId(11),
            triggerAt = null,
            cron = "CRON_TZ=UTC 0 9 * * *",
            description = "check-11",
            message = "ping-11",
            enabled = false,
            createdAt = created,
        )

        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> {
                    requestedTargets += agentId
                    return when (agentId) {
                        AgentId(7) -> listOf(recordFor7)
                        AgentId(11) -> listOf(recordFor11)
                        else -> emptyList()
                    }
                }
            })
        })

        val explicit = assertIs<CliResult.Text>(engine.execute(context("schedule", "list", "--agent=7")))
        assertEquals(0, explicit.exitCode, explicit.body)
        assertEquals(listOf(recordFor7), Json.decodeFromString(ListSerializer(ScheduleRecord.serializer()), explicit.body))

        val implicit = assertIs<CliResult.Text>(engine.execute(context("schedule", "list", caller = AgentId(11))))
        assertEquals(0, implicit.exitCode, implicit.body)
        assertEquals(listOf(recordFor11), Json.decodeFromString(ListSerializer(ScheduleRecord.serializer()), implicit.body))

        assertEquals(listOf(AgentId(7), AgentId(11)), requestedTargets)
        val firstJson = Json.parseToJsonElement(explicit.body).jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(1L), firstJson["schedule_id"])
        assertEquals(JsonPrimitive(7), firstJson["agent_id"])
    }
}
