@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class CliSessionListCommandTest {
    private val expectedRowKeys = setOf(
        "root_agent_id",
        "name",
        "lifecycle",
        "has_error",
        "running",
        "is_active",
        "created_at",
        "updated_at",
    )

    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private fun context(vararg args: String): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        return CliContext(
            CallerIdentity.OperatorBearer(credential),
            CliInvocation.Command(args.toList(), cwd = "/repo"),
        )
    }

    private suspend fun CliEngine.runEnvelope(vararg args: String): JsonObject {
        val result = assertIs<CliResult.Text>(execute(context(*args)))
        assertEquals(0, result.exitCode, result.body)
        val envelope = Json.parseToJsonElement(result.body).jsonObject
        assertEquals(JsonPrimitive(true), envelope["ok"])
        return envelope.getValue("result").jsonObject
    }

    @Test
    fun sessionListCallsSummariesOnlyAndEmitsExactEightFieldsWithIsActiveFalse() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val created = Instant.fromEpochSeconds(1_700_000_000L)
        val updated = Instant.fromEpochSeconds(1_700_000_120L)
        val archivedAt = Instant.fromEpochSeconds(1_700_000_240L)
        val activeSummaries = listOf(
            SessionCatalogSummary(
                rootAgentId = AgentId(10),
                name = "active-running",
                lifecycle = SessionLifecycle.Active,
                hasError = false,
                running = true,
                createdAt = created,
                updatedAt = updated,
            ),
            SessionCatalogSummary(
                rootAgentId = AgentId(9),
                name = null,
                lifecycle = SessionLifecycle.Scheduled,
                hasError = true,
                running = false,
                createdAt = null,
                updatedAt = null,
            ),
            SessionCatalogSummary(
                rootAgentId = AgentId(8),
                name = "error-running",
                lifecycle = SessionLifecycle.Active,
                hasError = true,
                running = true,
                createdAt = created,
                updatedAt = updated,
            ),
        )
        val allSummaries = activeSummaries + SessionCatalogSummary(
            rootAgentId = AgentId(7),
            name = "archived-idle",
            lifecycle = SessionLifecycle.Archived(archivedAt),
            hasError = false,
            running = false,
            createdAt = created,
            updatedAt = updated,
        )

        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> {
                    calls += includeArchived
                    return if (includeArchived) allSummaries else activeSummaries
                }
            })
        })

        val defaultResult = engine.runEnvelope("session", "list")
        assertEquals(listOf(false), calls)
        val defaultRows = defaultResult.getValue("sessions").jsonArray.map { it.jsonObject }
        assertEquals(3, defaultRows.size)
        defaultRows.forEach { row ->
            assertEquals(expectedRowKeys, row.keys)
            assertEquals(JsonPrimitive(false), row["is_active"])
        }
        assertEquals(
            buildJsonObject {
                put("root_agent_id", 10)
                put("name", "active-running")
                put("lifecycle", buildJsonObject { put("type", "active") })
                put("has_error", false)
                put("running", true)
                put("is_active", false)
                put("created_at", created.toString())
                put("updated_at", updated.toString())
            },
            defaultRows[0],
        )
        assertEquals(
            buildJsonObject {
                put("root_agent_id", 9)
                put("name", JsonNull)
                put("lifecycle", buildJsonObject { put("type", "scheduled") })
                put("has_error", true)
                put("running", false)
                put("is_active", false)
                put("created_at", JsonNull)
                put("updated_at", JsonNull)
            },
            defaultRows[1],
        )
        assertEquals(
            buildJsonObject {
                put("root_agent_id", 8)
                put("name", "error-running")
                put("lifecycle", buildJsonObject { put("type", "active") })
                put("has_error", true)
                put("running", true)
                put("is_active", false)
                put("created_at", created.toString())
                put("updated_at", updated.toString())
            },
            defaultRows[2],
        )

        val archivedResult = engine.runEnvelope("session", "list", "--include-archived")
        assertEquals(listOf(false, true), calls)
        val archivedRows = archivedResult.getValue("sessions").jsonArray.map { it.jsonObject }
        assertEquals(4, archivedRows.size)
        archivedRows.forEach { row ->
            assertEquals(expectedRowKeys, row.keys)
            assertEquals(JsonPrimitive(false), row["is_active"])
        }
        assertEquals(
            buildJsonObject {
                put("root_agent_id", 7)
                put("name", "archived-idle")
                put("lifecycle", buildJsonObject {
                    put("type", "archived")
                    put("at", archivedAt.toString())
                })
                put("has_error", false)
                put("running", false)
                put("is_active", false)
                put("created_at", created.toString())
                put("updated_at", updated.toString())
            },
            archivedRows[3],
        )
    }

    @Test
    fun emptyListAndExtraPositionalArgumentBehaveAsSpecified() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> {
                    calls += includeArchived
                    return emptyList()
                }
            })
        })

        val empty = engine.runEnvelope("session", "list")
        assertEquals(setOf("sessions"), empty.keys)
        assertEquals(emptyList(), empty.getValue("sessions").jsonArray.toList())
        assertEquals(listOf(false), calls)

        val usage = assertIs<CliResult.Text>(engine.execute(context("session", "list", "unexpected")))
        assertEquals(2, usage.exitCode, usage.body)
        assertEquals(listOf(false), calls)
    }
}
