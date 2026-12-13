package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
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

        val opts = listOf(AcpConfigOption(id = "model", name = "Model", currentValue = "gpt-5", options = listOf(AcpConfigChoice("gpt-5", "GPT-5"))))
        val cached = assertNotNull(store.cacheClientConfigOptions(updated, opts))
        assertEquals(opts, cached.cachedConfigOptions)

        // Same-environment metadata-only update preserves cached options and does not regress them.
        val renamedAgain = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex Renamed Twice",
            environmentId = "env-1",
            command = "codex-acp",
            args = listOf("--stdio"),
            defaults = mapOf("model" to "gpt-5.2"),
        )
        assertEquals(opts, renamedAgain.cachedConfigOptions)
        assertEquals("Codex Renamed Twice", renamedAgain.name)
        assertEquals(mapOf("model" to "gpt-5.2"), renamedAgain.defaults)

        // Changing environmentId (alone or with command/args) is rejected and leaves stored row/cache intact.
        val envConflict = assertFailsWith<AcpClientConfigConflict> {
            store.upsertClientConfig("codex-1", "Codex", "env-2", "other-cmd", listOf("--secret-arg"), emptyMap())
        }
        assertTrue("environment" in envConflict.message.orEmpty().lowercase())
        assertFalse("--secret-arg" in envConflict.message.orEmpty())
        assertEquals(renamedAgain, store.getClientConfig("codex-1"))

        // Changing command in place on the same environment succeeds and clears cached options.
        val cmdChanged = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex New Cmd",
            environmentId = "env-1",
            command = "other-cmd",
            args = listOf("--stdio"),
            defaults = mapOf("model" to "gpt-5.2"),
        )
        assertEquals("other-cmd", cmdChanged.command)
        assertTrue(cmdChanged.cachedConfigOptions.isEmpty())
        // Stale CAS after launch-key change fails without backfilling.
        assertNull(store.cacheClientConfigOptions(renamedAgain, opts))
        assertTrue(store.getClientConfig("codex-1")!!.cachedConfigOptions.isEmpty())

        // Cache options on new launch key, then verify args order/empty/duplicate/space changes clear cache.
        val cachedOnNewCmd = assertNotNull(store.cacheClientConfigOptions(cmdChanged, opts))
        assertEquals(opts, cachedOnNewCmd.cachedConfigOptions)
        val argsWithOrderAndSpace = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex Args",
            environmentId = "env-1",
            command = "other-cmd",
            args = listOf("--flag", "hello world", "", "--flag"),
            defaults = emptyMap(),
        )
        assertEquals(listOf("--flag", "hello world", "", "--flag"), argsWithOrderAndSpace.args)
        assertTrue(argsWithOrderAndSpace.cachedConfigOptions.isEmpty())
        assertNotNull(store.cacheClientConfigOptions(argsWithOrderAndSpace, opts))
        // Reordering args is a distinct launch key and clears cache.
        val reordered = store.upsertClientConfig(
            id = "codex-1",
            name = "Codex Args",
            environmentId = "env-1",
            command = "other-cmd",
            args = listOf("hello world", "--flag", "", "--flag"),
            defaults = emptyMap(),
        )
        assertTrue(reordered.cachedConfigOptions.isEmpty())
        // Concurrent metadata update on same launch key allows CAS cache write without rolling back metadata.
        val renamedBeforeCas = store.upsertClientConfig(
            id = "codex-1",
            name = "Concurrent Rename",
            environmentId = "env-1",
            command = "other-cmd",
            args = listOf("hello world", "--flag", "", "--flag"),
            defaults = mapOf("thought_level" to "high"),
        )
        val casAfterRename = assertNotNull(store.cacheClientConfigOptions(reordered, opts))
        assertEquals("Concurrent Rename", casAfterRename.name)
        assertEquals(mapOf("thought_level" to "high"), casAfterRename.defaults)
        assertEquals(opts, casAfterRename.cachedConfigOptions)
        assertEquals(renamedBeforeCas.name, store.getClientConfig("codex-1")!!.name)

        // Value-based A -> B -> A permits reusing cached options for A once restored.
        val backToOriginal = store.upsertClientConfig(
            id = "codex-1",
            name = "Restored",
            environmentId = "env-1",
            command = "codex-acp",
            args = listOf("--stdio"),
            defaults = emptyMap(),
        )
        assertTrue(backToOriginal.cachedConfigOptions.isEmpty())
        assertNotNull(store.cacheClientConfigOptions(updated, opts))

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
                listOf(AcpEnvironmentDescriptor("env-1", "MacBook", online = online, generation = 1L))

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

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun servicePrioritizesCrossEnvConflictOverUnknownEnvAllowsOfflineEditAndFailsProbeOnLaunchChange() = runTest {
        val store = InMemoryAcpClientConfigStore()
        val probeOpened = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(
                AcpEnvironmentDescriptor("env-1", "MacBook", online = true, generation = 1L),
                AcpEnvironmentDescriptor("env-2", "ThinkPad", online = false, generation = 2L),
            )

            override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.displayName == name }

            override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> {
                probeOpened.complete(Unit)
                releaseProbe.await()
                return 1L to ProbeTransport()
            }
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)

        // New client (explicit unused ID) on unknown environment is 400 INVALID_REQUEST (IAE), not conflict.
        assertFailsWith<IllegalArgumentException> {
            service.upsertClientConfig("brand-new", "New", "unknown-env", "agy", emptyList(), emptyMap())
        }

        // Registered offline environment can be saved cleanly.
        val offlineClient = service.upsertClientConfig("off-1", "Offline", "env-2", "agy", listOf("acp"), emptyMap())
        assertFalse(offlineClient.online)

        val saved = service.upsertClientConfig("agy-1", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val nonceAfterCreate = service.streamCatalogNonce().first()

        // Existing ID moved to an unknown environment must throw AcpClientConfigConflict (not IAE) with no catalog bump.
        assertFailsWith<AcpClientConfigConflict> {
            service.upsertClientConfig("agy-1", "Agy", "unknown-env", "codex", listOf("--new"), emptyMap())
        }
        assertEquals(nonceAfterCreate, service.streamCatalogNonce().first())
        assertEquals(saved.command, store.getClientConfig("agy-1")!!.command)

        // Existing ID moved to another known environment also throws AcpClientConfigConflict with no catalog bump.
        assertFailsWith<AcpClientConfigConflict> {
            service.upsertClientConfig("agy-1", "Agy", "env-2", "agy", listOf("acp"), emptyMap())
        }
        assertEquals(nonceAfterCreate, service.streamCatalogNonce().first())

        // Launch settings changing mid-probe causes CAS failure with diagnostic and preserves cleared cache.
        val probing = async { runCatching { service.probeClientConfigOptions("agy-1") } }
        probeOpened.await()
        val edited = service.upsertClientConfig("agy-1", "Agy", "env-1", "agy", listOf("acp", "--v2"), emptyMap())
        assertEquals(nonceAfterCreate + 1L, service.streamCatalogNonce().first())
        assertTrue(edited.cachedConfigOptions.isEmpty())
        releaseProbe.complete(Unit)
        val probeFailure = assertFailsWith<IllegalStateException> { probing.await().getOrThrow() }
        assertTrue("launch settings changed during probing" in probeFailure.message.orEmpty())
        assertTrue(store.getClientConfig("agy-1")!!.cachedConfigOptions.isEmpty())
        assertEquals(nonceAfterCreate + 1L, service.streamCatalogNonce().first())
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
