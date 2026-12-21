@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentsession.contract.AgentCatalogItem
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class CliAgentListCommandTest {
    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private fun descriptor(
        id: String,
        displayName: String,
        status: EnvironmentStatus = EnvironmentStatus.Online,
        connectionGeneration: ConnectionGeneration? = null,
        hostname: String = "host-$id",
        osPlatform: OsPlatform = OsPlatform.Linux,
    ): EnvironmentDescriptor = EnvironmentDescriptor(
        environmentId = EnvironmentId(id),
        displayName = displayName,
        osPlatform = osPlatform,
        hostname = hostname,
        status = status,
        connectionGeneration = connectionGeneration,
    )

    private fun catalogItem(
        id: Int,
        cwd: AgentCwd,
        running: Boolean,
        rootId: Int = 100,
        parentId: Int? = 100,
    ): AgentCatalogItem = AgentCatalogItem(
        agentId = AgentId(id),
        rootAgentId = AgentId(rootId),
        parentAgentId = parentId?.let(::AgentId),
        sessionType = if (parentId == null) AgentSessionType.Active.wireName else AgentSessionType.Subagent.wireName,
        name = "agent-$id",
        state = if (running) AgentState.UserMessage else AgentState.Completed.Success,
        running = running,
        cwd = cwd,
        createdAt = Instant.fromEpochSeconds(id.toLong()),
        updatedAt = Instant.fromEpochSeconds(id.toLong() + 10L),
    )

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
    fun nonEmptyPageReadsCwdDisplayInventoryOnceWithoutLiveEnvironmentsAndPreservesCwdAndRunningRules() = runBlocking {
        val inventory = listOf(
            descriptor("env-online", "macbook", status = EnvironmentStatus.Online, connectionGeneration = ConnectionGeneration(3L)),
            descriptor("env-offline", "linux-box", status = EnvironmentStatus.Offline),
            descriptor("env-revoked-named", "retired-mac", status = EnvironmentStatus.Revoked),
            descriptor("env-reborn", "env-reborn", status = EnvironmentStatus.Revoked, hostname = "old-host"),
            descriptor("env-reborn", "reborn-box", status = EnvironmentStatus.Offline, hostname = "new-host"),
            descriptor("env-tombstone", "env-tombstone", status = EnvironmentStatus.Revoked, hostname = "tomb-host"),
            descriptor("env-dup", "dup-a", status = EnvironmentStatus.Online),
            descriptor("env-dup", "dup-b", status = EnvironmentStatus.Offline),
            descriptor("env-blank", "   ", status = EnvironmentStatus.Online),
            descriptor("env-colon", "bad:name", status = EnvironmentStatus.Online),
        )
        val items = listOf(
            catalogItem(id = 1, cwd = AgentCwd("env-online", "/repo/online"), running = false, rootId = 1, parentId = null),
            catalogItem(id = 2, cwd = AgentCwd("env-offline", "/repo/offline"), running = true),
            catalogItem(id = 3, cwd = AgentCwd("env-revoked-named", "/repo/revoked-running"), running = true),
            catalogItem(id = 4, cwd = AgentCwd("env-revoked-named", "/repo/revoked-idle"), running = false),
            catalogItem(id = 5, cwd = AgentCwd("env-reborn", "/repo/reborn"), running = false),
            catalogItem(id = 6, cwd = AgentCwd("env-tombstone", "/repo/tombstone"), running = true),
            catalogItem(id = 7, cwd = AgentCwd("env-missing", "/repo/missing"), running = false),
            catalogItem(id = 8, cwd = AgentCwd("env-dup", "/repo/dup"), running = true),
            catalogItem(id = 9, cwd = AgentCwd("env-blank", "/repo/blank"), running = false),
            catalogItem(id = 10, cwd = AgentCwd("env-colon", "/repo/colon"), running = true),
        )

        var cwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = items, hasMore = true)

                // Deliberately do not override getEnvironments(): unusedPorts fails if live leases are queried.
                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    cwdDisplayCalls += 1
                    return inventory
                }
            })
        })

        val result = engine.runEnvelope("agent", "list")
        assertEquals(1, cwdDisplayCalls)
        assertEquals(JsonPrimitive(true), result["has_more"])

        val actual = result.getValue("items").jsonArray.map { row ->
            val obj = row.jsonObject
            Triple(
                obj.getValue("agent_id").jsonPrimitive.int,
                obj.getValue("cwd").jsonPrimitive.content,
                obj.getValue("running").jsonPrimitive.boolean,
            )
        }
        assertEquals(
            listOf(
                Triple(1, "macbook:/repo/online", false),
                Triple(2, "linux-box:/repo/offline", true),
                Triple(3, "retired-mac:/repo/revoked-running", true),
                Triple(4, "retired-mac:/repo/revoked-idle", false),
                Triple(5, "reborn-box:/repo/reborn", false),
                Triple(6, "<unavailable environment>:/repo/tombstone", true),
                Triple(7, "<unavailable environment>:/repo/missing", false),
                Triple(8, "<unavailable environment>:/repo/dup", true),
                Triple(9, "<unavailable environment>:/repo/blank", false),
                Triple(10, "<unavailable environment>:/repo/colon", true),
            ),
            actual,
        )
    }

    @Test
    fun emptyPageCallsNeitherDisplayNorLiveEnvironmentInventory() = runBlocking {
        var hasMore = false
        var cwdDisplayCalls = 0
        var liveEnvironmentCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = emptyList(), hasMore = hasMore)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    cwdDisplayCalls += 1
                    error("getEnvironmentsForCwdDisplay must not be called for empty pages")
                }

                override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                    liveEnvironmentCalls += 1
                    error("getEnvironments must not be called for empty pages")
                }
            })
        })

        val first = engine.runEnvelope("agent", "list")
        assertEquals(JsonPrimitive(false), first["has_more"])
        assertEquals(emptyList(), first.getValue("items").jsonArray.toList())
        assertEquals(0, cwdDisplayCalls)
        assertEquals(0, liveEnvironmentCalls)

        hasMore = true
        val second = engine.runEnvelope("agent", "list", "--offset=20")
        assertEquals(JsonPrimitive(true), second["has_more"])
        assertEquals(emptyList(), second.getValue("items").jsonArray.toList())
        assertEquals(0, cwdDisplayCalls)
        assertEquals(0, liveEnvironmentCalls)
    }

    @Test
    fun cwdAndRunningStayInvariantAcrossOnlineStatusAndGenerationChanges() = runBlocking {
        val variants = listOf(
            listOf(descriptor("env-mac", "macbook", status = EnvironmentStatus.Offline, connectionGeneration = null)),
            listOf(descriptor("env-mac", "macbook", status = EnvironmentStatus.Online, connectionGeneration = ConnectionGeneration(1L))),
            listOf(descriptor("env-mac", "macbook", status = EnvironmentStatus.Online, connectionGeneration = ConnectionGeneration(2L))),
        )
        val items = listOf(
            catalogItem(id = 41, cwd = AgentCwd("env-mac", "/repo"), running = true, rootId = 41, parentId = null),
            catalogItem(id = 42, cwd = AgentCwd("env-mac", "/repo/sub"), running = false, rootId = 41, parentId = 41),
        )
        var currentInventory = variants.first()
        var cwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = items, hasMore = false)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    cwdDisplayCalls += 1
                    return currentInventory
                }
            })
        })

        val outputs = variants.mapIndexed { index, inventory ->
            currentInventory = inventory
            val response = engine.runEnvelope("agent", "list")
            assertEquals(index + 1, cwdDisplayCalls)
            response
        }
        assertEquals(outputs[0], outputs[1])
        assertEquals(outputs[1], outputs[2])
        assertEquals(
            listOf(
                Triple(41, "macbook:/repo", true),
                Triple(42, "macbook:/repo/sub", false),
            ),
            outputs[0].getValue("items").jsonArray.map { row ->
                val obj = row.jsonObject
                Triple(
                    obj.getValue("agent_id").jsonPrimitive.int,
                    obj.getValue("cwd").jsonPrimitive.content,
                    obj.getValue("running").jsonPrimitive.boolean,
                )
            },
        )
    }
}
