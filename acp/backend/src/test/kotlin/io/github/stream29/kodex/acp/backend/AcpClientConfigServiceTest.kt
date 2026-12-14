package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun probeRejectsAgyEmptyCatalogWithoutTouchingCacheClosesSessionAndAllowsUnactivatedAgyAndEmptyNonAgy() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var nextTransport: () -> ProbeTransport = { ProbeTransport() }
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
                listOf(AcpEnvironmentDescriptor("env-1", "MacBook", online = true, generation = 1L))

            override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.displayName == name }

            override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> = 1L to nextTransport()
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        val agy = service.upsertClientConfig("agy-1", "Agy", "env-1", "/usr/local/bin/agy", listOf("acp"), mapOf("model" to "gemini-pro"))
        val nonAgy = service.upsertClientConfig("codex-1", "Codex", "env-1", "codex-acp", listOf("--stdio"), emptyMap())

        // 1) Seed valid cache via healthy agy probe with blank currentValue (probe does not require active model).
        val unactivatedHealthy = ProbeTransport(
            newSessionResultJson = """
                {
                  "sessionId": "ext-probe-unactivated",
                  "configOptions": [
                    {"id":"mode","name":"Mode","currentValue":"accept-edits","options":[{"value":"accept-edits","name":"Accept Edits"}]},
                    {"id":"model","name":"Model","currentValue":"","options":[{"group":"Gemini","options":[{"value":"gemini-pro","name":"Gemini Pro"},{"value":"  ","name":"Blank"},{"value":"gemini-pro","name":"Dup"}]}]}
                  ]
                }
            """.trimIndent(),
        )
        nextTransport = { unactivatedHealthy }
        val seeded = service.probeClientConfigOptions(agy.id, cwd = "/repo")
        assertEquals(listOf("model"), seeded.cachedConfigOptions.map { it.id })
        assertEquals("", seeded.cachedConfigOptions.single().currentValue)
        assertEquals(listOf("initialize", "session/new", "session/close"), unactivatedHealthy.methods)
        assertFalse(unactivatedHealthy.isOpen)
        val nonceAfterHealthy = service.streamCatalogNonce().first()

        // 2) Every empty agy catalog form rejects with IllegalStateException (G105 UNAVAILABLE),
        // executes session/close, preserves close cleanup error as suppressed, never writes CAS or bumps nonce.
        val emptyPayloads = listOf(
            """{"sessionId":"ext-absent"}""",
            """{"sessionId":"ext-empty","configOptions":[]}""",
            """{"sessionId":"ext-no-model","configOptions":[{"id":"thought_level","currentValue":"high","options":[{"value":"high","name":"High"}]}]}""",
            """{"sessionId":"ext-blank-choices","configOptions":[{"id":"model","currentValue":"","options":[{"value":""},{"value":"   "},{"value":null}]}]}""",
        )
        for ((idx, payload) in emptyPayloads.withIndex()) {
            val transport = ProbeTransport(
                newSessionResultJson = payload,
                failCloseMessage = if (idx == 0) "close failed during cleanup" else null,
            )
            nextTransport = { transport }
            val failure = assertFailsWith<AcpEmptyModelCatalogException> {
                service.probeClientConfigOptions(agy.id, cwd = "/repo")
            }
            assertTrue(agy.id in failure.message.orEmpty())
            assertTrue("env-1" in failure.message.orEmpty())
            assertEquals(listOf("initialize", "session/new", "session/close"), transport.methods)
            assertFalse(transport.isOpen)
            if (idx == 0) {
                assertTrue(failure.suppressedExceptions.any { "close failed during cleanup" in it.message.orEmpty() })
            }
            assertEquals(nonceAfterHealthy, service.streamCatalogNonce().first())
            assertEquals(seeded.cachedConfigOptions, store.getClientConfig(agy.id)!!.cachedConfigOptions)
        }

        // 3) Non-agy empty catalog still succeeds legally and caches empty list.
        val nonAgyEmpty = ProbeTransport(newSessionResultJson = """{"sessionId":"ext-non-agy","configOptions":[]}""")
        nextTransport = { nonAgyEmpty }
        val probedNonAgy = service.probeClientConfigOptions(nonAgy.id, cwd = "/repo")
        assertTrue(probedNonAgy.cachedConfigOptions.isEmpty())
        assertEquals(listOf("initialize", "session/new", "session/close"), nonAgyEmpty.methods)
        assertEquals(nonceAfterHealthy + 1L, service.streamCatalogNonce().first())

        // 4) Caller cancellation during probe propagates CancellationException, closes transport, zero CAS/nonce bump.
        val probeStarted = CompletableDeferred<Unit>()
        val hangingTransport = ProbeTransport(
            onNewSession = {
                probeStarted.complete(Unit)
                awaitCancellation()
            },
        )
        nextTransport = { hangingTransport }
        val nonceBeforeCancel = service.streamCatalogNonce().first()
        var caught: Throwable? = null
        val job = launch {
            try {
                service.probeClientConfigOptions(agy.id, cwd = "/repo")
            } catch (t: Throwable) {
                caught = t
                throw t
            }
        }
        probeStarted.await()
        job.cancelAndJoin()
        assertIs<CancellationException>(caught)
        assertFalse(hangingTransport.isOpen)
        assertEquals(nonceBeforeCancel, service.streamCatalogNonce().first())
        assertEquals(seeded.cachedConfigOptions, store.getClientConfig(agy.id)!!.cachedConfigOptions)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun probeNeverRetriesAgySessionNewInternalErrorAndClosesBridgeOnErrorAnd25sTimeout() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var opens = 0
        var nextTransport: () -> ProbeTransport = { ProbeTransport() }
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
                listOf(AcpEnvironmentDescriptor("env-1", "MacBook", online = true, generation = 1L))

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
                opens++
                return 1L to nextTransport()
            }
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        val agy = service.upsertClientConfig(
            id = "agy-probe",
            name = "Agy",
            environmentId = "env-1",
            command = "agy",
            args = listOf("acp", "--process-per-session"),
            defaults = emptyMap(),
        )
        // Seed healthy cached options first so we can prove failures leave cache and nonce intact.
        val healthy = ProbeTransport()
        nextTransport = { healthy }
        val seeded = service.probeClientConfigOptions(agy.id, cwd = "/repo")
        assertEquals(1, opens)
        assertEquals(listOf("model"), seeded.cachedConfigOptions.map { it.id })
        val nonceBeforeFailures = service.streamCatalogNonce().first()

        // 1) agy session/new returns -32603 "Failed to start Antigravity conversation":
        // single bridge open & close, zero retry, no session/close (no sid), zero CAS/nonce bump.
        opens = 0
        val internalErrorTransport = ProbeTransport(
            onNewSessionWithId = { id ->
                replyError(id, -32603, AgySessionNewInternalErrorMessage)
            },
        )
        nextTransport = { internalErrorTransport }
        val rpcFailure = assertFailsWith<AcpRpcException> {
            service.probeClientConfigOptions(agy.id, cwd = "/repo")
        }
        assertEquals("-32603", rpcFailure.code)
        assertEquals(AgySessionNewInternalErrorMessage, rpcFailure.rpcMessage)
        assertEquals(1, opens, "Probe must NEVER retry agy session/new internal error")
        assertEquals(listOf("initialize", "session/new"), internalErrorTransport.methods)
        assertFalse(internalErrorTransport.isOpen)
        assertEquals(nonceBeforeFailures, service.streamCatalogNonce().first())
        assertEquals(seeded.cachedConfigOptions, store.getClientConfig(agy.id)!!.cachedConfigOptions)

        // 2) Probe hanging past 25 s outer timeout closes the single bridge, throws IllegalStateException, zero CAS/nonce bump.
        opens = 0
        val slowTransport = ProbeTransport(
            onNewSession = { awaitCancellation() },
        )
        nextTransport = { slowTransport }
        val timedOut = async {
            assertFailsWith<IllegalStateException> {
                service.probeClientConfigOptions(agy.id, cwd = "/repo")
            }
        }
        advanceTimeBy(25.seconds)
        runCurrent()
        val timeoutErr = timedOut.await()
        assertTrue("timed out" in timeoutErr.message.orEmpty(), timeoutErr.message)
        assertEquals(1, opens)
        assertFalse(slowTransport.isOpen)
        assertEquals(nonceBeforeFailures, service.streamCatalogNonce().first())
        assertEquals(seeded.cachedConfigOptions, store.getClientConfig(agy.id)!!.cachedConfigOptions)
    }
}

private class ProbeTransport(
    private val newSessionResultJson: String = """
        {
          "sessionId": "ext-probe",
          "configOptions": [
            {"id":"mode","name":"Mode","currentValue":"accept-edits","options":[{"value":"accept-edits","name":"Accept Edits"}]},
            {"id":"model","name":"Model","currentValue":"gemini-pro","options":[{"value":"gemini-pro","name":"Gemini Pro"}]}
          ]
        }
    """.trimIndent(),
    private val failCloseMessage: String? = null,
    private val onNewSession: (suspend () -> Unit)? = null,
    private val onNewSessionWithId: (suspend ProbeTransport.(JsonElement) -> Unit)? = null,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val methods = mutableListOf<String>()
    override val bridgeId: String = "probe-transport"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        methods += method
        val id = message["id"] ?: return
        if (method == "session/new" && onNewSessionWithId != null) {
            onNewSessionWithId.invoke(this, id)
            return
        }
        if (method == "session/new" && onNewSession != null) {
            onNewSession.invoke()
            return
        }
        if (method == "session/close" && failCloseMessage != null) {
            incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", -32000)
                            put("message", failCloseMessage)
                        },
                    )
                }.toString(),
            )
            return
        }
        val result: JsonObject = when (method) {
            "initialize" -> AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}""").jsonObject
            "session/new" -> AcpContractJson.parseToJsonElement(newSessionResultJson).jsonObject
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

    suspend fun replyError(id: JsonElement, code: Int, message: String) {
        incoming.send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", message)
                    },
                )
            }.toString(),
        )
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
