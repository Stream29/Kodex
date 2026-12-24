@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Compact protocol, capability-routing, attach-evidence, and prompt-boundary invariants for ACP.
 */
class AcpAttachModelTest {
    private val fixedInstant = Instant.parse("2026-12-21T00:00:00Z")
    private val defaultEnvId = "env-1"
    private val defaultCwd = AgentCwd(defaultEnvId, "/repo")
    private val defaultAgentId = AgentId(100)

    private fun clientConfig(id: String, command: String = "custom-acp") = AcpClientConfig(
        id = id,
        name = id,
        environmentId = defaultEnvId,
        environmentName = "mac",
        command = command,
        args = if (command == "agy") listOf("acp") else emptyList(),
        defaults = emptyMap(),
        online = true,
        updatedAt = fixedInstant,
    )

    private fun configOptionsJson(
        activeModel: String = "gemini-4-neon",
        thoughtLevel: String = "medium",
    ): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("id", "model"); put("name", "Model"); put("currentValue", activeModel)
            put("options", buildJsonArray {
                for (m in listOf("gemini-4-neon", "gemini-4-pro")) {
                    add(buildJsonObject { put("value", m); put("name", m) })
                }
            })
        })
        add(buildJsonObject {
            put("id", "thought_level"); put("name", "Thought Level"); put("currentValue", thoughtLevel)
            put("options", buildJsonArray {
                for (level in listOf("low", "medium", "high")) {
                    add(buildJsonObject { put("value", level); put("name", level) })
                }
            })
        })
        add(buildJsonObject {
            put("id", "mode"); put("name", "Mode"); put("currentValue", "accept-edits")
            put("options", buildJsonArray {
                add(buildJsonObject { put("value", "accept-edits"); put("name", "accept-edits") })
            })
        })
    }

    private fun dualCapabilitiesInit(): JsonObject = buildJsonObject {
        put("agentCapabilities", buildJsonObject {
            put("loadSession", true)
            put("sessionCapabilities", buildJsonObject {
                put("resume", buildJsonObject {})
                put("load", buildJsonObject {})
            })
        })
    }

    private fun rpcOk(id: JsonElement, result: JsonObject): String = AcpContractJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) },
    )

    private fun rpcError(id: JsonElement, code: String, message: String): String = AcpContractJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id)
            put("error", buildJsonObject {
                put("code", code.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(code))
                put("message", message)
            })
        },
    )

    private fun updateLine(sessionId: String, update: JsonObject): String = AcpContractJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("jsonrpc", "2.0"); put("method", "session/update")
            put("params", buildJsonObject { put("sessionId", sessionId); put("update", update) })
        },
    )

    private fun messageChunk(text: String) = buildJsonObject {
        put("sessionUpdate", "agent_message_chunk")
        put("content", buildJsonObject { put("type", "text"); put("text", text) })
    }

    private inner class StubTransport(
        override val bridgeId: String,
        private val onSend: suspend (JsonObject, StubTransport) -> Unit,
    ) : AcpTransport {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        private val open = AtomicBoolean(true)
        val sentMethods = mutableListOf<String>()

        override val isOpen: Boolean get() = open.get()
        override val incomingLines: Flow<String> = flow { for (line in incoming) emit(line) }

        override suspend fun sendLine(jsonRpcLine: String) {
            if (!open.get()) throw CancellationException("Transport $bridgeId closed")
            val parsed = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
            parsed.stringField("method")?.let(sentMethods::add)
            try {
                onSend(parsed, this)
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }

        fun replyOk(req: JsonObject, result: JsonObject = buildJsonObject {}) {
            incoming.trySend(rpcOk(req.getValue("id"), result))
        }

        fun replyError(req: JsonObject, code: String, message: String) {
            incoming.trySend(rpcError(req.getValue("id"), code, message))
        }

        fun pushUpdate(sessionId: String, update: JsonObject) {
            incoming.trySend(updateLine(sessionId, update))
        }

        fun closeEof() {
            open.set(false)
            incoming.close()
        }

        override fun close() {
            if (open.compareAndSet(true, false)) incoming.close()
        }
    }

    private inner class StubConfigStore(client: AcpClientConfig) : AcpClientConfigStore {
        private val configs = mutableMapOf(client.id to client)
        override suspend fun listClientConfigs() = configs.values.toList()
        override suspend fun getClientConfig(id: String) = configs[id]
        override suspend fun upsertClientConfig(
            id: String?, name: String, environmentId: String, command: String,
            args: List<String>, defaults: Map<String, String>,
        ) = error("unused")
        override suspend fun deleteClientConfig(id: String) = false
        override suspend fun cacheClientConfigOptions(observed: AcpClientConfig, options: List<AcpConfigOption>) =
            configs[observed.id]?.copy(cachedConfigOptions = options)?.also { configs[observed.id] = it }
    }

    private inner class StubEnvProvider(
        private val open: suspend (Int) -> AcpTransport,
    ) : AcpEnvironmentBridgeProvider {
        val openCount = AtomicInteger(0)
        private val desc = AcpEnvironmentDescriptor(defaultEnvId, "mac", online = true, generation = 1L)
        override fun listAcpEnvironments() = listOf(desc)
        override fun resolveEnvironmentById(environmentId: String) = desc.takeIf { it.environmentId == environmentId }
        override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
            1L to open(openCount.incrementAndGet())
        override suspend fun openTransport(
            environmentId: String, command: String, args: List<String>, agentId: AgentId, invocationId: String,
        ) = 1L to open(openCount.incrementAndGet())
    }

    private fun TestScope.newHandle(client: AcpClientConfig, env: AcpEnvironmentBridgeProvider): AcpBridgeHandle =
        AcpBridgeHandle(
            scope = backgroundScope,
            agentId = defaultAgentId,
            configService = AcpClientConfigService(backgroundScope, StubConfigStore(client), env, probe = ::probeAcpConfigOptions),
            envProvider = env,
            expectedGeneration = 1L,
            timeSource = testScheduler.timeSource,
        )

    // -------------------------------------------------------------------------
    // 1. Capability parsing & resume/load routing matrix
    // -------------------------------------------------------------------------

    @Test
    fun capabilityParsingAndResumeRoutingMatrix() = runTest {
        // JsonNull falls back to snake_case alias; dual capability falls back resume -> load ONLY on -32601;
        // session/load history replay does not leak into the subsequent live prompt stream.
        run {
            val client = clientConfig("cap-alias-dual")
            lateinit var transport: StubTransport
            val env = StubEnvProvider {
                StubTransport("cap-alias-dual") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, buildJsonObject {
                            put("agentCapabilities", buildJsonObject {
                                put("loadSession", JsonNull)
                                put("load_session", true)
                                put("sessionCapabilities", JsonNull)
                                put("session_capabilities", buildJsonObject {
                                    put("resume", buildJsonObject {})
                                    put("system_prompt", buildJsonObject { put("append", true) })
                                })
                            })
                        })
                        "session/resume" -> t.replyError(req, MethodNotFound, "Method not found")
                        "session/load" -> {
                            t.pushUpdate("ext-1", messageChunk("replayed-history"))
                            t.replyOk(req)
                        }
                        "session/prompt" -> {
                            t.pushUpdate("ext-1", messageChunk("live-answer"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }.also { transport = it }
            }
            newHandle(client, env).use { handle ->
                val attached = assertIs<AcpAttachResult.Resumed>(
                    handle.ensureAttached(client, defaultCwd.path, "ext-1", emptyMap(), systemPromptAppend = "STATIC"),
                )
                assertEquals(AcpSystemPromptDelivery.Applied, attached.systemPromptDelivery)
                assertEquals(listOf("initialize", "session/resume", "session/load"), transport.sentMethods)
                val observed = mutableListOf<String>()
                handle.prompt(
                    externalSessionId = "ext-1",
                    parts = listOf(AcpPromptPart.Text("ping")),
                    preemptingControlChanges = MutableSharedFlow(),
                    onUpdate = { upd -> (upd.updateObject["content"] as? JsonObject)?.stringField("text")?.let(observed::add) },
                )
                assertEquals(listOf("live-answer"), observed)
            }
        }

        // Canonical loadSession=false beats alias load_session=true; dual capability never blindly falls back on non--32601.
        for ((initResult, resumeError, expectedSent) in listOf(
            Triple(
                buildJsonObject {
                    put("agentCapabilities", buildJsonObject {
                        put("loadSession", false); put("load_session", true)
                        put("sessionCapabilities", buildJsonObject { put("resume", buildJsonObject {}); put("load", buildJsonObject {}) })
                    })
                },
                MethodNotFound,
                listOf("initialize", "session/resume"),
            ),
            Triple(dualCapabilitiesInit(), "-32002", listOf("initialize", "session/resume")),
            Triple(dualCapabilitiesInit(), InvalidParams, listOf("initialize", "session/resume")),
            Triple(buildJsonObject {}, MethodNotFound, listOf("initialize", "session/resume")),
        )) {
            val t = StubTransport("cap-no-fallback") { req, tr ->
                when (req.stringField("method")) {
                    "initialize" -> tr.replyOk(req, initResult)
                    "session/resume" -> tr.replyError(req, resumeError, "rejected")
                }
            }
            AcpV1Bridge(backgroundScope, t).use { bridge ->
                assertEquals(resumeError, assertFailsWith<AcpRpcException> { bridge.resumeSession("ext-1", "/repo") }.code)
                assertEquals(expectedSent, t.sentMethods)
            }
        }

        // Load-only skips session/resume; explicit resume=false & load=false throws non-retryable without restore RPC;
        // malformed fields degrade gracefully without blocking session/new.
        run {
            val loadOnly = StubTransport("load-only") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {
                        put("agentCapabilities", buildJsonObject {
                            put("sessionCapabilities", buildJsonObject { put("load", buildJsonObject {}) })
                        })
                    })
                    "session/load" -> t.replyOk(req)
                }
            }
            AcpV1Bridge(backgroundScope, loadOnly).use { it.resumeSession("ext-load", "/repo") }
            assertEquals(listOf("initialize", "session/load"), loadOnly.sentMethods)

            val explicitDisabled = StubTransport("disabled") { req, t ->
                if (req.stringField("method") == "initialize") {
                    t.replyOk(req, buildJsonObject {
                        put("agentCapabilities", buildJsonObject {
                            put("loadSession", false)
                            put("sessionCapabilities", buildJsonObject { put("resume", false) })
                        })
                    })
                }
            }
            AcpV1Bridge(backgroundScope, explicitDisabled).use { bridge ->
                val ex = assertFailsWith<AcpAttachFailure> { bridge.resumeSession("ext-no", "/repo") }
                assertFalse(ex.retryable)
                assertEquals("session_resume", ex.stage)
                assertEquals(listOf("initialize"), explicitDisabled.sentMethods)
            }

            val malformed = StubTransport("malformed") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {
                        put("agentCapabilities", buildJsonObject {
                            put("loadSession", "yes")
                            put("sessionCapabilities", buildJsonObject { put("resume", 123); put("systemPrompt", buildJsonObject { put("append", "true") }) })
                        })
                    })
                    "session/new" -> t.replyOk(req, buildJsonObject { put("sessionId", "new-1") })
                }
            }
            AcpV1Bridge(backgroundScope, malformed).use { bridge ->
                val created = bridge.newSession("/repo", "STATIC")
                assertEquals("new-1", created.externalSessionId)
                assertEquals(AcpSystemPromptDelivery.FallbackRequired, created.systemPromptDelivery)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. External-missing & write-ownership-loss truth tables
    // -------------------------------------------------------------------------

    @Test
    fun externalMissingAndWriteOwnershipLossClassifiersMatchContract() = runTest {
        val methodNotFoundWithSuppressed = AcpRpcException(MethodNotFound, "Method not found").apply {
            addSuppressed(AcpRpcException("-32002", "Session not found"))
        }
        val resourceNotFoundWithSuppressed = AcpRpcException("-32002", "Resource not found").apply {
            addSuppressed(AcpRpcException("-32002", "Session not found"))
        }
        for (nonMissing in listOf(
            methodNotFoundWithSuppressed,
            resourceNotFoundWithSuppressed,
            AcpRpcException(MethodNotFound, "Session not found"),
            AcpRpcException(InvalidParams, "session not found"),
            AcpRpcException("-32002", "Resource not found"),
            AcpRpcException("-32002", "Resource not found for session s-1"),
            AcpRpcException("-32603", "configuration not found"),
            AcpRpcException("-32603", "configuration not found for session s-1"),
            AcpRpcException("-32603", "model not found"),
            AcpRpcException("-32603", "model not found for session s-1"),
            AcpRpcException("-32603", "session model not found"),
            AcpRpcException("-32603", "session resource not found"),
            AcpRpcException("-32603", "Method not found"),
            AcpRpcException("-32001", "Permission denied for session s-1"),
            AcpRpcException("-32603", "Session s-1 timed out"),
            AcpRpcException("-32603", "Session s-1 disconnected"),
        )) {
            assertFalse(
                AcpBridgeHandle.isExternalMissingError(nonMissing),
                "Expected non-missing for (${nonMissing.code}): ${nonMissing.rpcMessage}",
            )
        }
        for (missing in listOf(
            AcpRpcException("-32002", "Session not found"),
            AcpRpcException("-32002", "Session not found: ext-1"),
            AcpRpcException("-32002", "Session 'ext-1' was not found"),
            AcpRpcException("-32603", "unknown session s-1"),
            AcpRpcException("-32603", "No such session"),
            AcpRpcException("-32603", "SESSION_NOT_FOUND"),
            AcpRpcException("-32603", "Conversation c-1 not found"),
            AcpRpcException("-32603", "Session ext-1 does not exist"),
            AcpRpcException("-32603", "Could not find session ext-1"),
        )) {
            assertTrue(
                AcpBridgeHandle.isExternalMissingError(missing),
                "Expected external-missing for (${missing.code}): ${missing.rpcMessage}",
            )
        }

        // Write-ownership-loss classification: same-clock !stopped drift is false; stopped, turnClock change, and revert are true.
        val clock1 = TurnClock(1L)
        val clock2 = TurnClock(2L)
        val sameClockDrift = MainTrackFrontierMismatchException(clock1, 1L, MainTrackFrontier(RevertClock(0L), clock1, 2L), stopped = false)
        assertFalse(sameClockDrift.isProviderWriteOwnershipLost())
        val stoppedMismatch = MainTrackFrontierMismatchException(clock1, 2L, MainTrackFrontier(RevertClock(0L), clock1, 2L), stopped = true)
        assertTrue(stoppedMismatch.isProviderWriteOwnershipLost())
        val turnClockChanged = MainTrackFrontierMismatchException(clock1, 2L, MainTrackFrontier(RevertClock(0L), clock2, 2L), stopped = false)
        assertTrue(turnClockChanged.isProviderWriteOwnershipLost())
        assertTrue(RevertClockMismatchException(RevertClock(0L), RevertClock(1L)).isProviderWriteOwnershipLost())
        assertFalse(IllegalStateException("unknown storage error").isProviderWriteOwnershipLost())
    }

    // -------------------------------------------------------------------------
    // 3. Attach evidence stability, stage timeout, and live config reconciliation
    // -------------------------------------------------------------------------

    @Test
    fun attachEvidenceClassifiesConfirmedRejectionsSilentEofInvalidOpenAndStageTimeouts() = runTest {
        data class Rejection(val sid: String?, val stage: String, val respond: (JsonObject, StubTransport) -> Unit)
        val rejections = listOf(
            Rejection("ext-1", "initialize") { req, t ->
                if (req.stringField("method") == "initialize") { t.replyError(req, "-32001", "Unauthorized"); t.closeEof() }
            },
            Rejection(null, "session_new") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req)
                    "session/new" -> { t.replyError(req, InvalidParams, "bad workspace"); t.closeEof() }
                }
            },
            Rejection(null, "session_new") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req)
                    "session/new" -> { t.replyOk(req); t.closeEof() } // missing sessionId + immediate EOF
                }
            },
            Rejection("ext-1", "session_resume") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req)
                    "session/resume" -> { t.replyError(req, "-32001", "Forbidden"); t.closeEof() }
                }
            },
        )
        for ((i, c) in rejections.withIndex()) {
            val client = clientConfig("rej-$i")
            newHandle(client, StubEnvProvider { StubTransport("rej-$i", c.respond) }).use { handle ->
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(client, defaultCwd.path, c.sid, emptyMap())
                }
                assertFalse(ex.retryable)
                assertEquals(c.stage, ex.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
            }
        }

        // Silent EOF without RPC reply yields RecoverableTurnInterruptionException.
        run {
            val client = clientConfig("silent-eof")
            newHandle(client, StubEnvProvider {
                StubTransport("silent-eof") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req)
                        "session/resume" -> t.closeEof()
                    }
                }
            }).use { handle ->
                assertFailsWith<RecoverableTurnInterruptionException> {
                    handle.ensureAttached(client, defaultCwd.path, "ext-1", emptyMap())
                }
            }
        }

        // openTransport IllegalArgumentException is non-retryable open_transport failure, not offline disconnect.
        run {
            val client = clientConfig("bad-open")
            newHandle(client, StubEnvProvider { throw IllegalArgumentException("blank command") }).use { handle ->
                val ex = assertFailsWith<AcpAttachFailure> { handle.ensureAttached(client, defaultCwd.path, null, emptyMap()) }
                assertFalse(ex.retryable)
                assertEquals("open_transport", ex.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
            }
        }

        // Non-AGY stage hang (both in sendLine and reply) terminates at 30s with zero reopens.
        for (hangInSend in listOf(true, false)) {
            val client = clientConfig("timeout-$hangInSend")
            val env = StubEnvProvider {
                StubTransport("timeout-$hangInSend") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req)
                        "session/resume" -> if (hangInSend) awaitCancellation()
                    }
                }
            }
            newHandle(client, env).use { handle ->
                val start = testScheduler.currentTime
                val ex = assertFailsWith<AcpAttachFailure> { handle.ensureAttached(client, defaultCwd.path, "ext-1", emptyMap()) }
                assertFalse(ex.retryable)
                assertEquals("session_resume", ex.stage)
                assertEquals(1, env.openCount.get())
                assertEquals(30_000L, testScheduler.currentTime - start)
            }
        }
    }

    @Test
    fun liveConfigReconciliationProtectsEchoIntegrityPreservesHealthyBridgeOnRejectAndClosesOnTimeout() = runTest {
        // Empty {} response does not forge a confirmed option value.
        run {
            val client = clientConfig("cfg-empty", command = "agy")
            val env = StubEnvProvider {
                StubTransport("cfg-empty") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                        "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", configOptionsJson()) })
                        "session/set_config_option" -> t.replyOk(req)
                    }
                }
            }
            newHandle(client, env).use { handle ->
                handle.ensureAttached(client, defaultCwd.path, "s1", emptyMap())
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(client, defaultCwd.path, "s1", mapOf("model" to "gemini-4-pro"))
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:model", ex.stage)
                assertEquals("", assertNotNull(handle.sessionConfig.value?.options?.firstOrNull { it.id == "model" }).currentValue)
            }
        }

        // Ordinary rejection preserves the live bridge; 30s write timeout retires it.
        for (timeout in listOf(false, true)) {
            val client = clientConfig("cfg-$timeout", command = "agy")
            val env = StubEnvProvider {
                StubTransport("cfg-$timeout") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                        "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", configOptionsJson()) })
                        "session/set_config_option" -> if (!timeout) t.replyError(req, InvalidParams, "unsupported")
                    }
                }
            }
            newHandle(client, env).use { handle ->
                handle.ensureAttached(client, defaultCwd.path, "s1", emptyMap())
                val start = testScheduler.currentTime
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.reconcileConfigOverrides(client, defaultCwd, "s1", mapOf("thought_level" to "high")) {}
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:thought_level", ex.stage)
                if (timeout) {
                    assertEquals(30_000L, testScheduler.currentTime - start)
                    assertFalse(handle.isAttached)
                } else {
                    assertTrue(handle.isAttached)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. Prompt send boundary: pre-send update gating, pre-send abort preserves bridge,
    //    and post-onSendEntered write timeout never leaks CancellationException
    // -------------------------------------------------------------------------

    @Test
    fun promptBoundaryGatesPreSendUpdatesPreservesBridgeBeforeSendAndWrapsPostSendWriteTimeout() = runTest {
        val client = clientConfig("prompt-boundary", command = "agy")
        lateinit var transport: StubTransport
        var hangPromptSend = false
        val env = StubEnvProvider {
            StubTransport("prompt-boundary") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                    "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", configOptionsJson(thoughtLevel = "medium")) })
                    "session/prompt" -> if (hangPromptSend) {
                        awaitCancellation()
                    } else {
                        t.pushUpdate("s-p", messageChunk("post-send"))
                        t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                    }
                }
            }.also { transport = it }
        }
        newHandle(client, env).use { handle ->
            handle.ensureAttached(client, defaultCwd.path, "s-p", emptyMap(), systemPromptAppend = "STATIC")
            val id = assertNotNull(handle.currentAttachmentIdentity("s-p"))

            // Pre-send config_option_update updates bridge cache while withholding business onUpdate until onSendEntered.
            val received = mutableListOf<String>()
            val completed = handle.prompt(
                externalSessionId = "s-p",
                parts = listOf(AcpPromptPart.Text("hi")),
                preemptingControlChanges = MutableSharedFlow(),
                beforeWireSend = {
                    transport.pushUpdate("s-p", buildJsonObject {
                        put("sessionUpdate", "config_option_update")
                        put("configOptions", configOptionsJson(thoughtLevel = "high"))
                    })
                    handle.sessionConfig.first { it?.options?.any { o -> o.id == "thought_level" && o.currentValue == "high" } == true }
                    runCurrent()
                    assertTrue(received.isEmpty())
                },
                onUpdate = { received += it.updateType },
            )
            assertIs<AcpPromptOutcome.Completed>(completed)
            assertEquals(listOf("agent_message_chunk"), received)

            // Pre-send abort leaves the healthy bridge attached and the fallback unconsumed.
            val pending = handle.pendingPromptPrefix(id)
            assertEquals(listOf(AcpPromptPart.Text("STATIC")), pending)
            val abort = assertFailsWith<IllegalStateException> {
                handle.prompt(
                    externalSessionId = "s-p",
                    parts = pending,
                    preemptingControlChanges = MutableSharedFlow(),
                    beforeWireSend = { throw IllegalStateException("frontier drifted") },
                )
            }
            assertEquals("frontier drifted", abort.message)
            assertTrue(handle.isAttached && transport.isOpen)
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(pending, handle.pendingPromptPrefix(id))

            // Post-onSendEntered write timeout at 30s closes bridge and throws non-CancellationException.
            hangPromptSend = true
            val start = testScheduler.currentTime
            val thrown = assertFailsWith<Exception> {
                handle.prompt(
                    externalSessionId = "s-p",
                    parts = listOf(AcpPromptPart.Text("timeout-me")),
                    preemptingControlChanges = MutableSharedFlow(),
                )
            }
            assertFalse(thrown is CancellationException)
            assertEquals(30_000L, testScheduler.currentTime - start)
            assertFalse(transport.isOpen)
        }
    }

    // -------------------------------------------------------------------------
    // 5. Frozen default model & RuntimeDefault tolerance matrix
    // -------------------------------------------------------------------------

    @Test
    fun frozenDefaultModelAndRuntimeDefaultToleranceMatrix() = runTest {
        // Unique resolveExpectedAcpModel precedence: PersistedOverride > FrozenDefault > RuntimeDefault (only when allowed).
        assertEquals(
            "override-m" to AcpConfigOptionSource.PersistedOverride,
            resolveExpectedAcpModel(mapOf("model" to "override-m"), "frozen-m", mapOf("model" to "runtime-m"), allowRuntimeDefault = true),
        )
        assertEquals(
            "frozen-m" to AcpConfigOptionSource.FrozenDefault,
            resolveExpectedAcpModel(emptyMap(), "frozen-m", mapOf("model" to "runtime-m"), allowRuntimeDefault = true),
        )
        assertEquals(
            "frozen-m" to AcpConfigOptionSource.FrozenDefault,
            resolveExpectedAcpModel(emptyMap(), "frozen-m", mapOf("model" to "runtime-m"), allowRuntimeDefault = false),
        )
        assertEquals(
            "runtime-m" to AcpConfigOptionSource.RuntimeDefault,
            resolveExpectedAcpModel(emptyMap(), null, mapOf("model" to "runtime-m"), allowRuntimeDefault = true),
        )
        assertEquals(
            null to null,
            resolveExpectedAcpModel(emptyMap(), null, mapOf("model" to "runtime-m"), allowRuntimeDefault = false),
        )

        // Dynamic config options helper: model B does NOT support thought_level=xhigh, whereas model A does.
        fun modelScopedOptions(activeModel: String, thoughtLevel: String): JsonArray = buildJsonArray {
            add(buildJsonObject {
                put("id", "model"); put("name", "Model"); put("currentValue", activeModel)
                put("options", buildJsonArray {
                    for (m in listOf("model-A", "model-B", "model-C")) {
                        add(buildJsonObject { put("value", m); put("name", m) })
                    }
                })
            })
            add(buildJsonObject {
                put("id", "thought_level"); put("name", "Thought Level"); put("currentValue", thoughtLevel)
                put("options", buildJsonArray {
                    val levels = if (activeModel == "model-B") listOf("low", "medium") else listOf("low", "medium", "xhigh")
                    for (level in levels) {
                        add(buildJsonObject { put("value", level); put("name", level) })
                    }
                })
            })
            add(buildJsonObject {
                put("id", "mode"); put("name", "Mode"); put("currentValue", "accept-edits")
                put("options", buildJsonArray {
                    add(buildJsonObject { put("value", "accept-edits"); put("name", "accept-edits") })
                })
            })
        }

        // Case 1: Explicit model=B with client.defaults thought_level=xhigh skips unsupported RuntimeDefault after activating B;
        // explicit PersistedOverride thought_level=xhigh still hard-fails.
        run {
            val client = clientConfig("tol-agy", command = "agy").copy(
                defaults = mapOf("model" to "model-A", "thought_level" to "xhigh"),
            )
            val setCalls = mutableListOf<Pair<String, String>>()
            val env = StubEnvProvider {
                var activeModel = "model-A"
                var activeThought = "medium"
                StubTransport("tol-agy") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                        "session/new" -> t.replyOk(req, buildJsonObject {
                            put("sessionId", "s-tol")
                            put("configOptions", modelScopedOptions(activeModel, activeThought))
                        })
                        "session/set_config_option" -> {
                            val params = req.getValue("params").jsonObject
                            val cfgId = params.stringField("configId")!!
                            val value = params.stringField("value")!!
                            setCalls += cfgId to value
                            if (cfgId == "model") activeModel = value else if (cfgId == "thought_level") activeThought = value
                            t.replyOk(req, buildJsonObject {
                                put("configOptions", modelScopedOptions(activeModel, activeThought))
                            })
                        }
                    }
                }
            }
            newHandle(client, env).use { handle ->
                val created = assertIs<AcpAttachResult.Created>(
                    handle.ensureAttached(client, defaultCwd.path, null, mapOf("model" to "model-B"), frozenDefaultModel = null),
                )
                assertEquals("s-tol", created.externalSessionId)
                assertEquals("model-B", created.configOptions.first { it.id == "model" }.currentValue)
                assertEquals(listOf("model" to "model-B"), setCalls)
            }
            newHandle(client, env).use { handle ->
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(
                        client, defaultCwd.path, null,
                        mapOf("model" to "model-B", "thought_level" to "xhigh"),
                        frozenDefaultModel = null,
                    )
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:thought_level", ex.stage)
            }
        }

        // Case 2: Frozen default model A stays required even after profile defaults change to C;
        // when A is unavailable, both agy and non-agy fail with non-retryable AcpAttachFailure without switching to C.
        for (command in listOf("agy", "custom-acp")) {
            val client = clientConfig("frozen-unavail-$command", command = command).copy(
                defaults = mapOf("model" to "model-C"),
            )
            val env = StubEnvProvider {
                StubTransport("frozen-unavail-$command") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                        "session/new" -> t.replyOk(req, buildJsonObject {
                            put("sessionId", "s-f")
                            put("configOptions", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", "model"); put("name", "Model"); put("currentValue", "model-C")
                                    put("options", buildJsonArray {
                                        add(buildJsonObject { put("value", "model-C"); put("name", "model-C") })
                                    })
                                })
                            })
                        })
                    }
                }
            }
            newHandle(client, env).use { handle ->
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(client, defaultCwd.path, null, emptyMap(), frozenDefaultModel = "model-A")
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:model", ex.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
                assertTrue(ex.message.orEmpty().contains("frozen default model", ignoreCase = true))
            }
        }

        // Case 3: Resume and reuse do NOT reapply non-model client.defaults; legacy premerged overrides stay strict;
        // compactNative enforces FrozenDefault model consistency.
        run {
            val client = clientConfig("resume-no-defaults", command = "agy").copy(
                defaults = mapOf("model" to "model-C", "thought_level" to "xhigh"),
            )
            val setCalls = mutableListOf<Pair<String, String>>()
            val env = StubEnvProvider {
                StubTransport("resume-no-defaults") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, dualCapabilitiesInit())
                        "session/resume" -> {
                            t.pushUpdate("s-r", buildJsonObject {
                                put("sessionUpdate", "available_commands_update")
                                put("availableCommands", buildJsonArray {
                                    add(buildJsonObject { put("name", "compact") })
                                })
                            })
                            t.replyOk(req, buildJsonObject {
                                put("configOptions", modelScopedOptions(activeModel = "model-A", thoughtLevel = "medium"))
                            })
                        }
                        "session/set_config_option" -> {
                            val params = req.getValue("params").jsonObject
                            setCalls += params.stringField("configId")!! to params.stringField("value")!!
                            t.replyOk(req, buildJsonObject {
                                put("configOptions", modelScopedOptions(activeModel = "model-A", thoughtLevel = "medium"))
                            })
                        }
                    }
                }
            }
            newHandle(client, env).use { handle ->
                // Resume with frozenDefaultModel=model-A already active on bridge: 0 RPC writes, xhigh not applied.
                assertIs<AcpAttachResult.Resumed>(
                    handle.ensureAttached(client, defaultCwd.path, "s-r", emptyMap(), frozenDefaultModel = "model-A"),
                )
                // Reuse likewise does not reapply client.defaults thought_level=xhigh.
                assertIs<AcpAttachResult.Reused>(
                    handle.ensureAttached(client, defaultCwd.path, "s-r", emptyMap(), frozenDefaultModel = "model-A"),
                )
                assertEquals(emptyList(), setCalls)

                // compactNative enforces the same frozen default model source when active model mismatches.
                val compactFailure = assertFailsWith<AcpAttachFailure> {
                    handle.compactNative(
                        externalSessionId = "s-r",
                        expectedModelTarget = "model-B",
                        expectedModelSource = AcpConfigOptionSource.FrozenDefault,
                    )
                }
                assertFalse(compactFailure.retryable)
                assertEquals("config_option:model", compactFailure.stage)
                assertTrue(compactFailure.message.orEmpty().contains("frozen default model", ignoreCase = true))

                // Legacy premerged override with frozenDefaultModel=null still fails strictly when unsupported.
                val legacyFailure = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(
                        client, defaultCwd.path, "s-r",
                        mapOf("thought_level" to "nonexistent"),
                        frozenDefaultModel = null,
                    )
                }
                assertFalse(legacyFailure.retryable)
                assertEquals("config_option:thought_level", legacyFailure.stage)
            }
        }
    }
}
