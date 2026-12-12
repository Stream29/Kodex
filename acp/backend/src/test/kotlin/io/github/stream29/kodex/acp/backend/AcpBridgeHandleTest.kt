package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpBridgeHandleTest {
    @Test
    fun resumedAttachmentReconcilesOnlyMismatchedPersistedOverrides() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false, openConfig = mapOf("model" to "default", "thought_level" to "high"), manualConfig = true,
        )
        val (handle, client) = createHandle(backgroundScope, transport)
        handle.use {
            val attaching = async {
                handle.ensureAttached(client, "/repo", "external", mapOf("model" to "saved", "thought_level" to "high"))
            }
            val call = transport.configCalls.receive()
            assertEquals("model", call.params.getValue("configId").jsonPrimitive.content)
            assertEquals("saved", call.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(call, "model" to "saved", "thought_level" to "high")
            val resumed = assertIs<AcpAttachResult.Resumed>(attaching.await())
            assertEquals("saved", resumed.configOptions.first().currentValue)
            assertEquals(resumed.configOptions, handle.sessionConfig.value?.options)
            assertTrue(transport.configCalls.tryReceive().isFailure)
        }
    }

    @Test
    fun reusedAttachmentReconcilesChangedOverridesWithoutRestartingTheSession() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("model" to "old", "thought_level" to "low", "mode" to "normal"),
            manualConfig = true,
        )
        val (handle, client) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(client, "/repo", "external", emptyMap())
            val desired = mapOf("mode" to "normal", "model" to "new", "thought_level" to "high")
            val attaching = async { handle.ensureAttached(client, "/repo", "external", desired) }
            val model = transport.configCalls.receive()
            assertEquals("model", model.params.getValue("configId").jsonPrimitive.content)
            assertEquals("new", model.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(model, "model" to "new", "thought_level" to "low", "mode" to "normal")
            val thought = transport.configCalls.receive()
            assertEquals("thought_level", thought.params.getValue("configId").jsonPrimitive.content)
            assertEquals("high", thought.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(thought, "model" to "new", "thought_level" to "high", "mode" to "normal")

            val reused = assertIs<AcpAttachResult.Reused>(attaching.await())
            assertEquals("external", reused.externalSessionId)
            assertEquals(desired, reused.configOptions.associate { it.id to it.currentValue })
            assertEquals(reused.configOptions, handle.sessionConfig.value?.options)
            assertEquals(reused, handle.ensureAttached(client, "/repo", "external", desired))
            assertEquals(
                listOf("initialize", "session/resume", "session/set_config_option", "session/set_config_option"),
                transport.calls.map { it.first },
            )
        }
    }

    @Test
    fun supportsNativeCompactReflectsAttachedSessionCommands() = runTest {
        val transport = HandleCompactTransport(advertiseCompact = true)
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            assertTrue(handle.supportsNativeCompact)
            val result = handle.compactNative("external")
            assertEquals("end_turn", result.stopReason)
            assertEquals("external", transport.calls.last().second.getValue("sessionId").jsonPrimitive.content)
            assertTrue(handle.isAttached)
        }
    }

    @Test
    fun steerCancelAndExplicitStopRaceSendsOneFencedCancel() = runTest {
        val cancelStarted = CompletableDeferred<Unit>()
        val finishCancel = CompletableDeferred<Unit>()
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            onCancel = {
                cancelStarted.complete(Unit)
                finishCancel.await()
            },
            hangPrompt = true,
        )
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            assertFalse(handle.supportsNativeCompact)
            val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val prompt = async {
                handle.prompt("external", emptyList(), steers, canPreempt = { true })
            }
            transport.promptSent.await()
            steers.subscriptionCount.first { it > 0 }
            steers.emit(Unit)
            cancelStarted.await()
            prompt.cancel()
            finishCancel.complete(Unit)
            prompt.cancelAndJoin()
            assertEquals(1, transport.cancelCount)
        }
    }

    @Test
    fun disconnectRacingSteerDoesNotWriteCancelOnRetiredTransport() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            hangPrompt = true,
        )
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val prompt = async {
                runCatching {
                    handle.prompt("external", emptyList(), steers, canPreempt = { true })
                }
            }
            transport.promptSent.await()
            handle.onEnvironmentDisconnected("env", generation = 1L)
            steers.emit(Unit)
            prompt.await()
            assertEquals(0, transport.cancelCount)
            assertFalse(handle.isAttached)
        }
    }

    private fun createHandle(
        scope: CoroutineScope,
        transport: HandleCompactTransport,
    ): Pair<AcpBridgeHandle, AcpClientConfig> {
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(
                AcpEnvironmentDescriptor("env", "Test", online = true, agyAcp = false, generation = 1L),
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
            ): Pair<Long, AcpTransport> = 1L to transport
        }
        val service = AcpClientConfigService(scope, InMemoryAcpClientConfigStore(), provider)
        val config = AcpClientConfig(
            id = "config",
            name = "Test",
            environmentId = "env",
            command = "test",
            updatedAt = kotlin.time.Clock.System.now(),
        )
        return AcpBridgeHandle(
            scope = scope,
            agentId = null,
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
        ) to config
    }
}

private class HandleCompactTransport(
    private val advertiseCompact: Boolean,
    private val onPrompt: suspend () -> Unit = {},
    private val onCancel: suspend () -> Unit = {},
    private val hangPrompt: Boolean = false,
    private val openConfig: Map<String, String> = emptyMap(),
    private val manualConfig: Boolean = false,
) : AcpTransport {
    data class ConfigCall(val id: kotlinx.serialization.json.JsonElement, val params: JsonObject)
    private val incoming = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val configCalls = Channel<ConfigCall>(Channel.UNLIMITED)
    private lateinit var promptId: kotlinx.serialization.json.JsonElement
    val promptSent = CompletableDeferred<Unit>()
    var cancelCount = 0
        private set
    override val bridgeId: String = "handle-compact-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val request = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = request.getValue("method").jsonPrimitive.content
        val params = request["params"]?.jsonObject ?: buildJsonObject {}
        calls += method to params
        if (method == "session/cancel") {
            cancelCount++
            onCancel()
            return
        }
        if (method == "session/prompt") {
            promptId = request.getValue("id")
            promptSent.complete(Unit)
            onPrompt()
            if (hangPrompt) return
        }
        if (method == "session/set_config_option" && manualConfig) {
            configCalls.send(ConfigCall(request.getValue("id"), params))
            return
        }
        val result = when (method) {
            "initialize" -> buildJsonObject { put("agentCapabilities", buildJsonObject {}) }
            "session/prompt" -> buildJsonObject { put("stopReason", "end_turn") }
            "session/resume", "session/load" -> buildJsonObject {
                put("sessionId", "external")
                put("configOptions", options(openConfig))
                if (advertiseCompact) {
                    incoming.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        put("params", buildJsonObject {
                            put("sessionId", "external")
                            put("update", AcpContractJson.parseToJsonElement(
                                """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}""",
                            ))
                        })
                    }.toString())
                }
            }
            else -> buildJsonObject {}
        }
        reply(request.getValue("id"), result)
    }

    suspend fun finishPrompt(reason: String = "end_turn") =
        reply(promptId, buildJsonObject { put("stopReason", reason) })

    suspend fun replyConfig(call: ConfigCall, vararg values: Pair<String, String>) =
        reply(call.id, buildJsonObject { put("configOptions", options(values.toMap())) })

    private fun options(values: Map<String, String>) = kotlinx.serialization.json.JsonArray(values.map { (id, value) ->
        buildJsonObject { put("id", id); put("currentValue", value) }
    })

    private suspend fun reply(id: kotlinx.serialization.json.JsonElement, result: JsonObject) {
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString())
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
