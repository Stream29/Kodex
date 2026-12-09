package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpClientConfigServiceTest {
    @Test
    fun inMemoryStoreEnforcesLaunchIdentityAndActiveSessionGuards() = runTest {
        var activeRefs = setOf<String>()
        val store = InMemoryAcpClientConfigStore(hasActiveSessionReference = { it in activeRefs })

        val created = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex",
            environmentId = "env-1",
            command = "codex-acp",
            args = listOf("--stdio"),
            defaults = mapOf("model" to "gpt-5"),
        )
        assertEquals("codex-1", created.id)
        assertEquals(listOf(created), store.listClientConfigs())

        // Updating name & defaults with identical launch identity succeeds.
        val updated = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex Renamed",
            environmentId = "env-1",
            command = "codex-acp",
            args = listOf("--stdio"),
            defaults = mapOf("model" to "gpt-5.1"),
        )
        assertEquals("Codex Renamed", updated.name)
        assertEquals(mapOf("model" to "gpt-5.1"), updated.defaults)

        // Changing launch identity (command, args, or environmentId) is rejected.
        assertFailsWith<AcpClientConfigConflict> {
            store.upsertClientConfig("codex-1", "Codex", "env-1", "other-cmd", listOf("--stdio"), emptyMap())
        }
        assertFailsWith<AcpClientConfigConflict> {
            store.upsertClientConfig("codex-1", "Codex", "env-2", "codex-acp", listOf("--stdio"), emptyMap())
        }
        assertFailsWith<AcpClientConfigConflict> {
            store.upsertClientConfig("codex-1", "Codex", "env-1", "codex-acp", listOf("--other"), emptyMap())
        }

        // Caching options requires matching launch identity.
        val opts = listOf(AcpConfigOption(id = "model", name = "Model", currentValue = "gpt-5", options = listOf(AcpConfigChoice("gpt-5", "GPT-5"))))
        assertNotNull(store.cacheClientConfigOptions(updated, opts))
        assertNull(store.cacheClientConfigOptions(updated.copy(command = "stale"), opts))

        // Active session reference blocks delete until cleared.
        activeRefs = setOf("codex-1")
        assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("codex-1") }
        activeRefs = emptySet()
        assertTrue(store.deleteClientConfig("codex-1"))
        assertFalse(store.deleteClientConfig("codex-1"))
    }

    @Test
    fun serviceProbesAndFiltersAgyModeOptionWhileAdvancingCatalogNonce() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var online = true
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
                listOf(AcpEnvironmentDescriptor("env-1", "MacBook", online = online, agyAcp = true, generation = 1L))

            override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.displayName == name }

            override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> = 1L to ProbeTransport()
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        val initialNonce = service.streamCatalogNonce().first()

        assertEquals(listOf("MacBook"), service.listEnvironments().map { it.environmentName })
        assertFailsWith<IllegalArgumentException> {
            service.upsertClientConfig(null, " ", "env-1", "agy", emptyList(), emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            service.upsertClientConfig(null, "Agy", "env-1", "agy\u0000", emptyList(), emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            service.upsertClientConfig(null, "Agy", "missing-env", "agy", emptyList(), emptyMap())
        }

        val registered = service.upsertClientConfig(
            id = "agy-1",
            name = "  Antigravity  ",
            environmentId = "env-1",
            command = "/usr/local/bin/agy",
            args = listOf("acp"),
            defaults = emptyMap(),
        )
        assertEquals("Antigravity", registered.name)
        assertEquals("MacBook", registered.environmentName)
        assertTrue(registered.online)
        assertTrue(isAgyCommand(registered.command))
        assertTrue(service.streamCatalogNonce().first() > initialNonce)

        val probed = service.probeClientConfigOptions("agy-1", cwd = "/repo")
        // `mode` must be filtered out for agy profiles while `model` stays visible.
        assertEquals(listOf("model"), probed.cachedConfigOptions.map { it.id })

        online = false
        assertFailsWith<IllegalStateException> {
            service.probeClientConfigOptions("agy-1")
        }
    }
}

private class ProbeTransport : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    override val bridgeId: String = "probe-transport"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        val id = message["id"] ?: return
        val result: JsonObject = when (method) {
            "initialize" -> AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}""").jsonObject
            "session/new" -> AcpContractJson.parseToJsonElement(
                """
                {
                  "sessionId": "ext-probe",
                  "configOptions": [
                    {"id":"mode","name":"Mode","currentValue":"accept-edits","options":[{"value":"accept-edits","name":"Accept Edits"}]},
                    {"id":"model","name":"Model","currentValue":"gemini-pro","options":[{"value":"gemini-pro","name":"Gemini Pro"}]}
                  ]
                }
                """.trimIndent(),
            ).jsonObject
            else -> buildJsonObject {}
        }
        incoming.send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }.toString(),
        )
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
