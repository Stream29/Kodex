@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpAttachModelTest {
    private val fixedInstant = Instant.parse("2026-12-21T00:00:00Z")
    private val defaultEnvId = "env-1"
    private val defaultCwd = AgentCwd(defaultEnvId, "/repo")
    private val defaultAgentId = AgentId(100)

    private fun agyClient(
        id: String = "agy-client",
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig = AcpClientConfig(
        id = id,
        name = "Agy",
        environmentId = defaultEnvId,
        environmentName = "mac",
        command = "agy",
        args = listOf("acp"),
        defaults = defaults,
        online = true,
        updatedAt = fixedInstant,
    )

    private fun nonAgyClient(
        id: String = "custom-client",
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig = AcpClientConfig(
        id = id,
        name = "Custom",
        environmentId = defaultEnvId,
        environmentName = "mac",
        command = "custom-acp",
        args = emptyList(),
        defaults = defaults,
        online = true,
        updatedAt = fixedInstant,
    )

    private fun agyConfigOptionsJson(
        activeModel: String = "gemini-4-neon",
        models: List<String> = listOf("gemini-4-neon", "gemini-4-pro"),
        thoughtLevel: String = "medium",
    ): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("id", "model")
                put("name", "Model")
                put("currentValue", activeModel)
                put(
                    "options",
                    buildJsonArray {
                        for (m in models) {
                            add(
                                buildJsonObject {
                                    put("value", m)
                                    put("name", m)
                                },
                            )
                        }
                    },
                )
            },
        )
        add(
            buildJsonObject {
                put("id", "thought_level")
                put("name", "Thought Level")
                put("currentValue", thoughtLevel)
                put(
                    "options",
                    buildJsonArray {
                        for (level in listOf("low", "medium", "high")) {
                            add(
                                buildJsonObject {
                                    put("value", level)
                                    put("name", level)
                                },
                            )
                        }
                    },
                )
            },
        )
        add(
            buildJsonObject {
                put("id", "mode")
                put("name", "Mode")
                put("currentValue", "accept-edits")
                put(
                    "options",
                    buildJsonArray {
                        add(buildJsonObject { put("value", "accept-edits"); put("name", "accept-edits") })
                    },
                )
            },
        )
    }

    private fun agyInitializeResult(): JsonObject = buildJsonObject {
        put(
            "agentCapabilities",
            buildJsonObject {
                put("loadSession", true)
                put("load_session", true)
                put(
                    "sessionCapabilities",
                    buildJsonObject {
                        put("resume", buildJsonObject {})
                        put("load", buildJsonObject {})
                    },
                )
            },
        )
        put(
            "_meta",
            buildJsonObject {
                put(
                    "antigravity",
                    buildJsonObject {
                        put(
                            "systemPrompt",
                            buildJsonObject {
                                put("append", true)
                            },
                        )
                    },
                )
            },
        )
    }

    private fun rpcResponseLine(id: JsonElement, result: JsonObject): String =
        AcpContractJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            },
        )

    private fun rpcErrorLine(
        id: JsonElement,
        code: String,
        message: String,
        data: JsonElement? = null,
    ): String = AcpContractJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put(
                "error",
                buildJsonObject {
                    put("code", code.toIntOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(code))
                    put("message", message)
                    if (data != null) put("data", data)
                },
            )
        },
    )

    private fun sessionUpdateLine(sessionId: String, update: JsonObject): String =
        AcpContractJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                put(
                    "params",
                    buildJsonObject {
                        put("sessionId", sessionId)
                        put("update", update)
                    },
                )
            },
        )

    private fun assistantMessageUpdate(text: String): JsonObject = buildJsonObject {
        put("sessionUpdate", "agent_message_chunk")
        put(
            "content",
            buildJsonObject {
                put("type", "text")
                put("text", text)
            },
        )
    }

    private fun availableCommandsUpdate(vararg names: String): JsonObject = buildJsonObject {
        put("sessionUpdate", "available_commands_update")
        put(
            "availableCommands",
            buildJsonArray {
                for (name in names) {
                    add(buildJsonObject { put("name", name) })
                }
            },
        )
    }

    private fun configOptionUpdate(options: JsonArray): JsonObject = buildJsonObject {
        put("sessionUpdate", "config_option_update")
        put("configOptions", options)
    }

    private inner class FakeAcpTransport(
        override val bridgeId: String,
        private val onSend: suspend (JsonObject, FakeAcpTransport) -> Unit,
    ) : AcpTransport {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        private val open = AtomicBoolean(true)
        val sentMethods: MutableList<String> = mutableListOf()
        var closedCount: Int = 0
            private set

        override val isOpen: Boolean get() = open.get()

        override val incomingLines: Flow<String> = flow {
            for (line in incoming) emit(line)
        }

        override suspend fun sendLine(jsonRpcLine: String) {
            if (!open.get()) {
                throw CancellationException("Transport $bridgeId closed")
            }
            val parsed = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
            parsed.stringField("method")?.let(sentMethods::add)
            try {
                onSend(parsed, this)
            } catch (failure: Throwable) {
                // Mirror RemoteAcpTransport.sendLine self-closing on any failed/timed-out write.
                close()
                throw failure
            }
        }

        fun pushRaw(line: String) {
            incoming.trySend(line)
        }

        fun replyOk(request: JsonObject, result: JsonObject = buildJsonObject {}) {
            pushRaw(rpcResponseLine(request.getValue("id"), result))
        }

        fun replyError(request: JsonObject, code: String, message: String, data: JsonElement? = null) {
            pushRaw(rpcErrorLine(request.getValue("id"), code, message, data))
        }

        fun pushUpdate(sessionId: String, update: JsonObject) {
            pushRaw(sessionUpdateLine(sessionId, update))
        }

        fun closeEof() {
            open.set(false)
            incoming.close()
        }

        override fun close() {
            if (open.compareAndSet(true, false)) {
                closedCount++
                incoming.close()
            }
        }
    }

    private inner class MemoryRemoteTransportHarness(
        bridgeId: String,
        onSend: suspend (JsonObject, MemoryRemoteTransportHarness) -> Unit,
    ) {
        private val d2c = Channel<ByteArray>(Channel.UNLIMITED)

        val transport: RemoteAcpTransport = RemoteAcpTransport(
            bridgeId = bridgeId,
            send = { bytes ->
                val line = bytes.decodeToString().trimEnd('\r', '\n')
                val parsed = AcpContractJson.parseToJsonElement(line).jsonObject
                onSend(parsed, this)
            },
            consume = { onChunk ->
                for (chunk in d2c) onChunk(chunk)
                ""
            },
            complete = {},
        )

        fun pushLine(line: String) {
            d2c.trySend("$line\n".encodeToByteArray())
        }

        fun replyOk(request: JsonObject, result: JsonObject = buildJsonObject {}) {
            pushLine(rpcResponseLine(request.getValue("id"), result))
        }

        fun pushUpdate(sessionId: String, update: JsonObject) {
            pushLine(sessionUpdateLine(sessionId, update))
        }
    }

    private inner class FakeConfigStore(
        initial: List<AcpClientConfig>,
        private val onCacheOptions: suspend (AcpClientConfig, List<AcpConfigOption>) -> Unit = { _, _ -> },
    ) : AcpClientConfigStore {
        private val configs = initial.associateBy { it.id }.toMutableMap()

        override suspend fun listClientConfigs(): List<AcpClientConfig> = configs.values.toList()

        override suspend fun getClientConfig(id: String): AcpClientConfig? = configs[id]

        override suspend fun upsertClientConfig(
            id: String?,
            name: String,
            environmentId: String,
            command: String,
            args: List<String>,
            defaults: Map<String, String>,
        ): AcpClientConfig {
            val resolvedId = id ?: "cfg-${configs.size + 1}"
            val saved = AcpClientConfig(
                id = resolvedId,
                name = name,
                environmentId = environmentId,
                command = command,
                args = args,
                defaults = defaults,
                updatedAt = fixedInstant,
            )
            configs[resolvedId] = saved
            return saved
        }

        override suspend fun deleteClientConfig(id: String): Boolean = configs.remove(id) != null

        override suspend fun cacheClientConfigOptions(
            observed: AcpClientConfig,
            options: List<AcpConfigOption>,
        ): AcpClientConfig? {
            onCacheOptions(observed, options)
            val current = configs[observed.id] ?: return null
            val updated = current.copy(cachedConfigOptions = options)
            configs[observed.id] = updated
            return updated
        }
    }

    private inner class FakeEnvProvider(
        var online: Boolean = true,
        var generation: Long? = 1L,
        private val open: suspend (Int, String, String, List<String>, AgentId?, String?) -> Pair<Long, AcpTransport>,
    ) : AcpEnvironmentBridgeProvider {
        val openCount = AtomicInteger(0)

        private fun descriptor(): AcpEnvironmentDescriptor =
            AcpEnvironmentDescriptor(defaultEnvId, "mac", online, generation)

        override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(descriptor())

        override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
            descriptor().takeIf { it.displayName == name || it.environmentId == name }

        override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
            descriptor().takeIf { it.environmentId == environmentId }

        override suspend fun openTransport(
            environmentId: String,
            command: String,
            args: List<String>,
            agentId: AgentId?,
        ): Pair<Long, AcpTransport> {
            val idx = openCount.incrementAndGet()
            return open(idx, environmentId, command, args, agentId, null)
        }

        override suspend fun openTransport(
            environmentId: String,
            command: String,
            args: List<String>,
            agentId: AgentId,
            invocationId: String,
        ): Pair<Long, AcpTransport> {
            val idx = openCount.incrementAndGet()
            return open(idx, environmentId, command, args, agentId, invocationId)
        }
    }

    private inner class FakeProviderHost(
        override val storage: MutableKodexAgentStorage,
        private val checkPreempt: suspend () -> Boolean = { false },
    ) : ProviderHost {
        private var owner: MainTrackFrontier? = null
        private var promptSeq = 0L
        val preemptFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

        suspend fun acquire(): MainTrackFrontier = storage.beginTurn().second.also { owner = it }

        override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

        override suspend fun requireActiveTurn() {
            currentCoroutineContext().ensureActive()
            val bound = checkNotNull(owner) { "No active turn bound" }
            val actual = currentFrontier()
            check(actual.revertClock == bound.revertClock && actual.turnClock == bound.turnClock) {
                "Turn ownership changed"
            }
        }

        override fun observePreemptingControl(): Flow<Unit> = preemptFlow

        override suspend fun hasValidPreemptingControl(): Boolean = checkPreempt()

        override suspend fun advancePromptSeq(): Long = ++promptSeq

        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
            block(ProviderStreamSink {})

        override suspend fun commit(
            expected: MainTrackFrontier,
            commits: List<AgentCommit>,
            replayThrough: Long?,
            expectedPending: List<PendingRecord>?,
        ): Long {
            requireActiveTurn()
            return storage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = fixedInstant,
                replayThrough = replayThrough,
                expectedPending = expectedPending,
            )
        }

        override suspend fun append(
            commits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            pendingDrafts: List<PendingToolDraft>?,
        ): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return if (patchSettings == null) {
                storage.commitIfAt(
                    revertClock = bound.revertClock,
                    turnClock = bound.turnClock,
                    mainTrackIndex = null,
                    commits = commits,
                    timestamp = fixedInstant,
                    pendingDrafts = pendingDrafts,
                )
            } else {
                storage.patchSettingsIfAt(
                    expectedRevertClock = bound.revertClock,
                    expectedTurnClock = bound.turnClock,
                    trailingCommits = commits,
                    timestamp = fixedInstant,
                    transform = patchSettings,
                ) ?: currentFrontier().mainTrackIndex
            }
        }

        override suspend fun addPending(pending: PendingRecord): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return storage.addPendingIfAt(bound.revertClock, bound.turnClock, pending, fixedInstant)
        }

        override suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return storage.settlePendingIfAt(
                revertClock = bound.revertClock,
                turnClock = bound.turnClock,
                pending = pending,
                completed = completed,
                timestamp = fixedInstant,
                trailingCommits = trailingCommits,
                patchSettings = patchSettings,
            )
        }

        override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return storage.replacePendingIfAt(bound.revertClock, bound.turnClock, oldPending, newPending, fixedInstant)
        }

        override suspend fun createAskUser(
            questions: RequestUserInputArgs,
            deliveryMode: AskUserDeliveryMode,
            source: AskUserSource?,
        ): AskUserEntry = storage.createAskUser(questions, fixedInstant, deliveryMode, owner?.revertClock, source).entry

        override suspend fun invalidateAcpContinuationIfCurrent(
            externalSessionId: String,
            reason: String,
            historyUpperBound: Long?,
        ): Boolean {
            val frontier = currentFrontier()
            val settings = storage.getLastCommitsIn(
                1L..frontier.mainTrackIndex,
                setOf(CommitType.SnapshotLlmSettings),
                limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).last().commit as KodexAgentSettings
            val active = storage.activeAcpContinuationWithIndex(settings, frontier)
            if (active?.cursor?.externalSessionId != externalSessionId) return false
            commit(frontier, listOf(Continuation.Invalid(reason, historyUpperBound)))
            return true
        }
    }

    private val defaultPrefixSource = AgentContextPrefixSource { settings, _ ->
        AgentContextPrefix(cwd = settings.cwd.path, agentPath = listOf(defaultAgentId.value))
    }

    private suspend fun createStorageWithUserTurn(
        clientConfigId: String,
        overrides: Map<String, String> = emptyMap(),
        existingExternalSessionId: String? = null,
    ): Pair<InMemoryKodexAgentStorage, FakeProviderHost> {
        val settings = KodexAgentSettings(
            cwd = defaultCwd,
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId, overrides)),
        )
        val storage = InMemoryKodexAgentStorage(settings, defaultAgentId)
        val host = FakeProviderHost(storage)
        val frontier = host.acquire()
        val initialCommits = buildList<AgentCommit> {
            add(StableUserMessage(listOf(ContentItem.InputText("hello"))))
            if (existingExternalSessionId != null) {
                add(Continuation.Acp(clientConfigId, defaultCwd, existingExternalSessionId, lastDispatchedCommitIndex = 1L))
            }
        }
        val nextIndex = host.commit(frontier, initialCommits)
        if (existingExternalSessionId != null) {
            host.commit(
                frontier.copy(mainTrackIndex = nextIndex),
                listOf(StableUserMessage(listOf(ContentItem.InputText("follow up")))),
            )
        }
        return storage to host
    }

    private fun TestScope.createRegistry(
        client: AcpClientConfig,
        envProvider: FakeEnvProvider,
        storage: InMemoryKodexAgentStorage,
        onCacheOptions: suspend (AcpClientConfig, List<AcpConfigOption>) -> Unit = { _, _ -> },
    ): Pair<DefaultAcpBridgeRegistry, AcpClientConfigService> {
        val store = FakeConfigStore(listOf(client), onCacheOptions)
        val configService = AcpClientConfigService(backgroundScope, store, envProvider)
        val registry = DefaultAcpBridgeRegistry(
            scope = backgroundScope,
            configService = configService,
            envProvider = envProvider,
            storageForAgent = { storage },
            injectKodexSystemPrompt = true,
            loadAgentPath = { listOf(defaultAgentId.value) },
            timeSource = testScheduler.timeSource,
        )
        return registry to configService
    }

    // -------------------------------------------------------------------------
    // Group 1: Capability parsing, resume routing matrix, and isExternalMissingError
    // -------------------------------------------------------------------------

    @Test
    fun capabilityParsingHandlesAliasesJsonNullMalformedFieldsAndRoutingMatrix() = runTest {
        // 1a. JsonNull falls back to alias, snake_case session_capabilities & system_prompt work,
        // dual capabilities fall back from session/resume to session/load ONLY on -32601,
        // and session/load history replay chunks do not leak into subsequent prompt output.
        run {
            val client = nonAgyClient("cap-alias-dual")
            lateinit var transportRef: FakeAcpTransport
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("cap-alias-dual") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(
                            req,
                            buildJsonObject {
                                put(
                                    "agentCapabilities",
                                    buildJsonObject {
                                        put("loadSession", JsonNull)
                                        put("load_session", true)
                                        put("sessionCapabilities", JsonNull)
                                        put(
                                            "session_capabilities",
                                            buildJsonObject {
                                                put("resume", buildJsonObject {})
                                                put(
                                                    "system_prompt",
                                                    buildJsonObject {
                                                        put("append", true)
                                                    },
                                                )
                                            },
                                        )
                                    },
                                )
                            },
                        )
                        "session/resume" -> t.replyError(req, MethodNotFound, "Method not found")
                        "session/load" -> {
                            t.pushUpdate("ext-1", assistantMessageUpdate("replayed-history"))
                            t.replyOk(req, buildJsonObject {})
                        }
                        "session/prompt" -> {
                            t.pushUpdate("ext-1", assistantMessageUpdate("live-turn-answer"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val configService = AcpClientConfigService(backgroundScope, FakeConfigStore(listOf(client)), env)
            val handle = AcpBridgeHandle(
                scope = backgroundScope,
                agentId = defaultAgentId,
                configService = configService,
                envProvider = env,
                expectedGeneration = 1L,
                timeSource = testScheduler.timeSource,
            )
            try {
                val attached = assertIs<AcpAttachResult.Resumed>(
                    handle.ensureAttached(client, defaultCwd.path, "ext-1", emptyMap(), staticSystemPrompt = "STATIC"),
                )
                assertEquals(AcpSystemPromptDelivery.Applied, attached.systemPromptDelivery)
                assertEquals(listOf("initialize", "session/resume", "session/load"), transportRef.sentMethods)
                val observedTexts = mutableListOf<String>()
                handle.prompt(
                    externalSessionId = "ext-1",
                    parts = listOf(AcpPromptPart.Text("ping")),
                    preemptingControlChanges = MutableSharedFlow(),
                    onUpdate = { update ->
                        val text = (update.updateObject["content"] as? JsonObject)?.stringField("text")
                        if (text != null) observedTexts.add(text)
                    },
                )
                assertEquals(listOf("live-turn-answer"), observedTexts)
            } finally {
                handle.close()
            }
        }

        // 1b. Canonical loadSession=false beats alias load_session=true and sessionCapabilities.load={}.
        run {
            val transport = FakeAcpTransport("cap-canonical-wins") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(
                        req,
                        buildJsonObject {
                            put(
                                "agentCapabilities",
                                buildJsonObject {
                                    put("loadSession", false)
                                    put("load_session", true)
                                    put(
                                        "sessionCapabilities",
                                        buildJsonObject {
                                            put("resume", buildJsonObject {})
                                            put("load", buildJsonObject {})
                                        },
                                    )
                                },
                            )
                        },
                    )
                    "session/resume" -> t.replyError(req, MethodNotFound, "Method not found")
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                val ex = assertFailsWith<AcpRpcException> { bridge.resumeSession("ext-1", "/repo") }
                assertEquals(MethodNotFound, ex.code)
                assertEquals(listOf("initialize", "session/resume"), transport.sentMethods)
            }
        }

        // 1c. Malformed capability field types log warn and NEVER block initialize() or newSession().
        run {
            val transport = FakeAcpTransport("cap-malformed") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(
                        req,
                        buildJsonObject {
                            put(
                                "agentCapabilities",
                                buildJsonObject {
                                    put("loadSession", "yes")
                                    put("load_session", true)
                                    put(
                                        "sessionCapabilities",
                                        buildJsonObject {
                                            put("resume", 123)
                                            put("load", buildJsonArray { add(JsonPrimitive("bad")) })
                                            put(
                                                "systemPrompt",
                                                buildJsonObject {
                                                    put("append", "true")
                                                    put("modes", "append")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                    "session/new" -> t.replyOk(req, buildJsonObject { put("sessionId", "new-1") })
                    "session/resume" -> t.replyError(req, MethodNotFound, "Method not found")
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                val created = bridge.newSession("/repo", "STATIC")
                assertEquals("new-1", created.externalSessionId)
                assertEquals(AcpSystemPromptDelivery.FallbackRequired, created.systemPromptDelivery)
                assertFailsWith<AcpRpcException> { bridge.resumeSession("ext-1", "/repo") }
                assertEquals(listOf("initialize", "session/new", "session/resume"), transport.sentMethods)
            }
        }

        // 1d. load-only (resume=false or absent, load=true) goes straight to session/load.
        run {
            val transport = FakeAcpTransport("cap-load-only") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(
                        req,
                        buildJsonObject {
                            put(
                                "agentCapabilities",
                                buildJsonObject {
                                    put("sessionCapabilities", buildJsonObject { put("load", buildJsonObject {}) })
                                },
                            )
                        },
                    )
                    "session/load" -> t.replyOk(req, buildJsonObject {})
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                bridge.resumeSession("ext-load", "/repo")
                assertEquals(listOf("initialize", "session/load"), transport.sentMethods)
            }
        }

        // 1e. All absent capabilities probe session/resume only and do NOT fall back to session/load.
        run {
            val transport = FakeAcpTransport("cap-absent") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {})
                    "session/resume" -> t.replyError(req, MethodNotFound, "Method not found")
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                assertFailsWith<AcpRpcException> { bridge.resumeSession("ext-old", "/repo") }
                assertEquals(listOf("initialize", "session/resume"), transport.sentMethods)
            }
        }

        // 1f. Explicit resume=false & load=false/absent throws non-retryable AcpAttachFailure without sending restore RPC.
        run {
            val transport = FakeAcpTransport("cap-explicit-false") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(
                        req,
                        buildJsonObject {
                            put(
                                "agentCapabilities",
                                buildJsonObject {
                                    put("loadSession", false)
                                    put("sessionCapabilities", buildJsonObject { put("resume", false) })
                                },
                            )
                        },
                    )
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                val ex = assertFailsWith<AcpAttachFailure> { bridge.resumeSession("ext-no", "/repo") }
                assertFalse(ex.retryable)
                assertEquals("session_resume", ex.stage)
                assertEquals(listOf("initialize"), transport.sentMethods)
            }
        }

        // 1g. Dual capabilities MUST NOT fall back to session/load on non--32601 errors.
        for (code in listOf("-32002", InvalidParams, "-32603", "-32001")) {
            val transport = FakeAcpTransport("cap-no-blind-fallback-$code") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, agyInitializeResult())
                    "session/resume" -> t.replyError(req, code, "rejected $code")
                }
            }
            AcpV1Bridge(backgroundScope, transport).use { bridge ->
                val ex = assertFailsWith<AcpRpcException> { bridge.resumeSession("ext-1", "/repo") }
                assertEquals(code, ex.code)
                assertEquals(listOf("initialize", "session/resume"), transport.sentMethods)
            }
        }
    }

    @Test
    fun externalMissingClassifierRejectsNonSessionErrorsAndMethodNotFound() {
        val methodNotFoundWithSuppressed = AcpRpcException(MethodNotFound, "Method not found").apply {
            addSuppressed(AcpRpcException("-32002", "Session not found"))
        }
        assertFalse(AcpBridgeHandle.isExternalMissingError(methodNotFoundWithSuppressed))
        assertFalse(AcpBridgeHandle.isExternalMissingError(AcpRpcException(InvalidParams, "session not found")))
        assertFalse(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "configuration not found")))
        assertFalse(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "model not found")))
        assertFalse(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "workspace not found")))
        assertFalse(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "Method not found")))

        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32002", "Resource not found")))
        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "unknown session s-1")))
        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "No such session")))
        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "SESSION_NOT_FOUND")))
        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "Session s-1 not found")))
        assertTrue(AcpBridgeHandle.isExternalMissingError(AcpRpcException("-32603", "Conversation c-1 not found")))
    }

    // -------------------------------------------------------------------------
    // Group 2: Deadlines, sendLine self-close, urgent close, and bounded recovery
    // -------------------------------------------------------------------------

    @Test
    fun agyResumeTimeoutClosesOldBridgeUrgentlyAndRecoversWithin45sForBothSendLineAndReplyHang() = runTest {
        for (hangInSendLine in listOf(true, false)) {
            val client = agyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "ext-agy-1")
            var firstTransport: RemoteAcpTransport? = null
            var oldClosedBeforeReopen = false
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                if (attempt == 1) {
                    val harness = MemoryRemoteTransportHarness("agy-bridge-1-$hangInSendLine") { req, h ->
                        when (req.stringField("method")) {
                            "initialize" -> h.replyOk(req, agyInitializeResult())
                            "session/resume" -> if (hangInSendLine) {
                                // Hang inside sendLine; RemoteAcpTransport catches TimeoutCancellationException and ends with LostOwner.
                                awaitCancellation()
                            }
                            // else: return from sendLine without replying so reply awaits forever.
                        }
                    }
                    firstTransport = harness.transport
                    1L to harness.transport
                } else {
                    val prev = checkNotNull(firstTransport)
                    oldClosedBeforeReopen = prev.closed.isCompleted && prev.closed.getCompleted() == AcpBridgeCloseCause.LostOwner
                    val harness = MemoryRemoteTransportHarness("agy-bridge-2-$hangInSendLine") { req, h ->
                        when (req.stringField("method")) {
                            "initialize" -> h.replyOk(req, agyInitializeResult())
                            "session/resume" -> h.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                            "session/prompt" -> {
                                h.pushUpdate("ext-agy-1", assistantMessageUpdate("recovered"))
                                h.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            }
                        }
                    }
                    1L to harness.transport
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val startTime = testScheduler.currentTime
                val provider = AcpLlmProvider(defaultAgentId, registry)
                val finish = provider.requestLlm(host, ProviderTurn(), defaultPrefixSource)
                val elapsed = testScheduler.currentTime - startTime

                assertEquals(RequestFinish.Finish, finish)
                assertEquals(2, env.openCount.get())
                val closeCause = assertNotNull(checkNotNull(firstTransport).closed.await())
                assertEquals(AcpBridgeCloseCause.LostOwner, closeCause)
                assertTrue(closeCause.urgentClose)
                assertTrue(oldClosedBeforeReopen, "Old bridge must be urgently closed before opening replacement (hangInSendLine=$hangInSendLine)")
                assertTrue(elapsed in 20_100L..45_000L, "Expected recovery in (20.1s..45s), got $elapsed ms")
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun agyTotalActivityStaysWithin45sIncludingSlowBestEffortCacheOptions() = runTest {
        val client = agyClient()
        val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "ext-agy-slow")
        val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
            val transport = FakeAcpTransport("agy-45s-$attempt") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, agyInitializeResult())
                    "session/resume" -> if (attempt == 1) {
                        // Hang until 20s attempt timeout.
                    } else {
                        delay(19_000L)
                        t.replyError(req, "-32002", "Session not found")
                    }
                    "session/new" -> {
                        delay(5_000L)
                        t.replyOk(
                            req,
                            buildJsonObject {
                                put("sessionId", "ext-agy-fresh")
                                put("configOptions", agyConfigOptionsJson())
                            },
                        )
                    }
                    "session/prompt" -> {
                        t.pushUpdate("ext-agy-fresh", assistantMessageUpdate("done within budget"))
                        t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                    }
                }
            }
            1L to transport
        }
        val (registry, _) = createRegistry(
            client = client,
            envProvider = env,
            storage = storage,
            onCacheOptions = { _, _ -> delay(10_000L) },
        )
        try {
            val provider = AcpLlmProvider(defaultAgentId, registry)
            val finish = provider.requestLlm(host, ProviderTurn(), defaultPrefixSource)
            assertEquals(RequestFinish.Finish, finish)
            assertEquals(3, env.openCount.get())
            assertTrue(testScheduler.currentTime <= 45_000L, "Total activity exceeded 45s: ${testScheduler.currentTime} ms")
        } finally {
            registry.close()
        }
    }

    @Test
    fun nonAgyStageTimeoutTerminatesAt30sWithZeroReopens() = runTest {
        for (hangInSendLine in listOf(true, false)) {
            val client = nonAgyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "ext-non-agy")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("non-agy-$hangInSendLine") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, buildJsonObject {})
                        "session/resume" -> if (hangInSendLine) awaitCancellation()
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val start = testScheduler.currentTime
                val provider = AcpLlmProvider(defaultAgentId, registry)
                val failure = assertFailsWith<AcpAttachFailure> {
                    provider.requestLlm(host, ProviderTurn(), defaultPrefixSource)
                }
                assertFalse(failure.retryable)
                assertEquals("session_resume", failure.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(failure))
                assertEquals(1, env.openCount.get())
                assertEquals(30_000L, testScheduler.currentTime - start)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun externalMissingTriggersColdSessionNewForNonAgyAndAgyAndCompactPreservesCheckpoint() = runTest {
        // 2a. Non-AGY ExternalMissing -> cold session/new succeeds.
        run {
            val client = nonAgyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "missing-non-agy")
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                1L to FakeAcpTransport("non-agy-missing-$attempt") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, buildJsonObject {})
                        "session/resume" -> t.replyError(req, "-32002", "unknown session")
                        "session/new" -> t.replyOk(req, buildJsonObject { put("sessionId", "fresh-non-agy") })
                        "session/prompt" -> {
                            t.pushUpdate("fresh-non-agy", assistantMessageUpdate("ok"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                assertEquals(RequestFinish.Finish, finish)
                assertEquals(2, env.openCount.get())
            } finally {
                registry.close()
            }
        }

        // 2b. AGY ExternalMissing without consuming retry retains 1 retry on session/new (upper bound <= 2).
        run {
            val client = agyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "missing-agy")
            val sessionNewAttempts = AtomicInteger(0)
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                1L to FakeAcpTransport("agy-missing-$attempt") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyError(req, "-32002", "Session not found")
                        "session/new" -> if (sessionNewAttempts.incrementAndGet() == 1) {
                            t.replyError(req, "-32603", "Failed to start Antigravity conversation")
                        } else {
                            t.replyOk(
                                req,
                                buildJsonObject {
                                    put("sessionId", "fresh-agy-2")
                                    put("configOptions", agyConfigOptionsJson())
                                },
                            )
                        }
                        "session/prompt" -> {
                            t.pushUpdate("fresh-agy-2", assistantMessageUpdate("created on retry"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                assertEquals(RequestFinish.Finish, finish)
                assertEquals(2, sessionNewAttempts.get())
            } finally {
                registry.close()
            }
        }

        // 2c. AGY session/new repeated -32603 exhausts at upper bound == 2.
        run {
            val client = agyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "missing-agy-exhaust")
            val sessionNewAttempts = AtomicInteger(0)
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                1L to FakeAcpTransport("agy-exhaust-new-$attempt") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyError(req, "-32002", "Session not found")
                        "session/new" -> {
                            sessionNewAttempts.incrementAndGet()
                            t.replyError(req, "-32603", "Failed to start Antigravity conversation")
                        }
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val ex = assertFailsWith<AcpAttachFailure> {
                    AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                }
                assertFalse(ex.retryable)
                assertEquals(2, sessionNewAttempts.get())
            } finally {
                registry.close()
            }
        }

        // 2d. compact() preserves ExternalMissing summary checkpoint semantics without opening session/new.
        run {
            val client = agyClient()
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "compact-missing")
            val sessionNewCalls = AtomicInteger(0)
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                1L to FakeAcpTransport("compact-missing-$attempt") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyError(req, "-32002", "Session not found")
                        "session/new" -> {
                            sessionNewCalls.incrementAndGet()
                            t.replyOk(req, buildJsonObject { put("sessionId", "unexpected") })
                        }
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                provider.compact(
                    host = host,
                    prefix = defaultPrefixSource,
                    trigger = CompactionTrigger.Manual,
                    reason = CompactionReason.UserRequested,
                    phase = CompactionPhase.StandaloneTurn,
                )
                assertEquals(0, sessionNewCalls.get())
                val frontier = storage.currentMainTrackFrontier()
                val continuations = storage.getLastCommitsIn(
                    1L..frontier.mainTrackIndex,
                    setOf(CommitType.Continuation),
                    limit = 1,
                    expectedRevertClock = frontier.revertClock,
                )
                val invalid = assertIs<Continuation.Invalid>(continuations.last().commit)
                assertEquals("external_session_missing", invalid.reason)
            } finally {
                registry.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: Evidence stability
    // -------------------------------------------------------------------------

    @Test
    fun confirmedRpcRejectionsWithImmediateEofAndOpenTransportIllegalArgStayNonRetryableWhileSilentDisconnectRecovers() = runTest {
        // 3a. initialize, session/new, resumeSession RPC rejections + missing sessionId followed immediately by EOF.
        data class RejectionCase(
            val label: String,
            val expectedSessionId: String?,
            val expectedStage: String,
            val respond: (JsonObject, FakeAcpTransport) -> Unit,
        )
        val cases = listOf(
            RejectionCase("init-eof", "ext-1", "initialize") { req, t ->
                if (req.stringField("method") == "initialize") {
                    t.replyError(req, "-32001", "Unauthorized")
                    t.closeEof()
                }
            },
            RejectionCase("new-eof", null, "session_new") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {})
                    "session/new" -> {
                        t.replyError(req, InvalidParams, "bad workspace")
                        t.closeEof()
                    }
                }
            },
            RejectionCase("new-missing-sid-eof", null, "session_new") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {})
                    "session/new" -> {
                        t.replyOk(req, buildJsonObject {})
                        t.closeEof()
                    }
                }
            },
            RejectionCase("resume-eof", "ext-1", "session_resume") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, buildJsonObject {})
                    "session/resume" -> {
                        t.replyError(req, "-32001", "Forbidden")
                        t.closeEof()
                    }
                }
            },
        )
        for (c in cases) {
            val client = nonAgyClient(id = "client-${c.label}")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("eof-${c.label}", c.respond)
            }
            val store = FakeConfigStore(listOf(client))
            val configService = AcpClientConfigService(backgroundScope, store, env)
            val handle = AcpBridgeHandle(
                scope = backgroundScope,
                agentId = defaultAgentId,
                configService = configService,
                envProvider = env,
                expectedGeneration = 1L,
                timeSource = testScheduler.timeSource,
            )
            try {
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(
                        clientConfig = client,
                        cwd = defaultCwd.path,
                        expectedExternalSessionId = c.expectedSessionId,
                        configOverrides = emptyMap(),
                    )
                }
                assertFalse(ex.retryable, "Case ${c.label} should not be retryable")
                assertEquals(c.expectedStage, ex.stage, "Case ${c.label} stage mismatch")
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
            } finally {
                handle.close()
            }
        }

        // 3b. Silent disconnect without RPC reply yields RecoverableTurnInterruptionException.
        run {
            val client = nonAgyClient("silent-eof")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("silent-eof") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, buildJsonObject {})
                        "session/resume" -> t.closeEof()
                    }
                }
            }
            val configService = AcpClientConfigService(backgroundScope, FakeConfigStore(listOf(client)), env)
            val handle = AcpBridgeHandle(
                scope = backgroundScope,
                agentId = defaultAgentId,
                configService = configService,
                envProvider = env,
                expectedGeneration = 1L,
                timeSource = testScheduler.timeSource,
            )
            try {
                assertFailsWith<RecoverableTurnInterruptionException> {
                    handle.ensureAttached(client, defaultCwd.path, "ext-1", emptyMap())
                }
            } finally {
                handle.close()
            }
        }

        // 3c. openTransport IllegalArgumentException does NOT get rewritten to offline.
        run {
            val client = nonAgyClient("bad-open-arg")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                throw IllegalArgumentException("ACP bridge command must not be blank.")
            }
            val configService = AcpClientConfigService(backgroundScope, FakeConfigStore(listOf(client)), env)
            val handle = AcpBridgeHandle(
                scope = backgroundScope,
                agentId = defaultAgentId,
                configService = configService,
                envProvider = env,
                expectedGeneration = 1L,
                timeSource = testScheduler.timeSource,
            )
            try {
                val ex = assertFailsWith<AcpAttachFailure> {
                    handle.ensureAttached(client, defaultCwd.path, null, emptyMap())
                }
                assertFalse(ex.retryable)
                assertEquals("open_transport", ex.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
            } finally {
                handle.close()
            }
        }

        // 3d. AGY activity exhaustion throws AcpAttachFailure(retryable = false) and isDisconnectError == false.
        run {
            val client = agyClient("agy-exhaust")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "ext-hang")
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                1L to FakeAcpTransport("agy-exhaust-$attempt") { req, t ->
                    if (req.stringField("method") == "initialize") t.replyOk(req, agyInitializeResult())
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val ex = assertFailsWith<AcpAttachFailure> {
                    AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                }
                assertFalse(ex.retryable)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
                assertEquals(2, env.openCount.get())
            } finally {
                registry.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: Preemption, unknown-outcome isolation, and Reused empty catalog
    // -------------------------------------------------------------------------

    @Test
    fun preSendPreemptionSkipsPromptAndCleansUpCreatedAttachment() = runTest {
        // Case A: Preemption detected immediately after Created delivery (post-attach guard).
        run {
            val client = agyClient("agy-preempt-post-attach")
            val settings = KodexAgentSettings(
                cwd = defaultCwd,
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(client.id)),
            )
            val storage = InMemoryKodexAgentStorage(settings, defaultAgentId)
            val preemptAfterCreate = AtomicBoolean(false)
            val host = FakeProviderHost(storage, checkPreempt = { preemptAfterCreate.get() })
            val frontier = host.acquire()
            host.commit(frontier, listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))))

            var createdTransport: FakeAcpTransport? = null
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("created-preempt-a") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/new" -> t.replyOk(
                            req,
                            buildJsonObject {
                                put("sessionId", "created-s1")
                                put("configOptions", agyConfigOptionsJson())
                            },
                        )
                    }
                }
                createdTransport = transport
                1L to transport
            }
            val (registry, _) = createRegistry(
                client = client,
                envProvider = env,
                storage = storage,
                onCacheOptions = { _, _ -> preemptAfterCreate.set(true) },
            )
            try {
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                assertEquals(RequestFinish.Deferred, finish)
                val transport = checkNotNull(createdTransport)
                assertFalse("session/prompt" in transport.sentMethods)
                assertFalse(transport.isOpen)
                assertTrue(transport.closedCount >= 1)
            } finally {
                registry.close()
            }
        }

        // Case B: Preemption detected inside requestLlm right before prompt send (single try/finally guard).
        run {
            val client = agyClient("agy-preempt-before-send")
            val settings = KodexAgentSettings(
                cwd = defaultCwd,
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(client.id)),
            )
            val storage = InMemoryKodexAgentStorage(settings, defaultAgentId)
            val checks = AtomicInteger(0)
            val attachedDelivered = AtomicBoolean(false)
            val host = FakeProviderHost(
                storage = storage,
                checkPreempt = {
                    // Return false during attachWithRecovery post-delivery check, then true on requestLlm pre-send check.
                    attachedDelivered.get() && checks.incrementAndGet() >= 2
                },
            )
            val frontier = host.acquire()
            host.commit(frontier, listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))))

            var createdTransport: FakeAcpTransport? = null
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("created-preempt-b") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/new" -> t.replyOk(
                            req,
                            buildJsonObject {
                                put("sessionId", "created-s2")
                                put("configOptions", agyConfigOptionsJson())
                            },
                        )
                    }
                }
                createdTransport = transport
                1L to transport
            }
            val (registry, _) = createRegistry(
                client = client,
                envProvider = env,
                storage = storage,
                onCacheOptions = { _, _ -> attachedDelivered.set(true) },
            )
            try {
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                assertEquals(RequestFinish.Deferred, finish)
                val transport = checkNotNull(createdTransport)
                assertFalse("session/prompt" in transport.sentMethods)
                assertFalse(transport.isOpen)
                assertTrue(transport.closedCount >= 1)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun promptAndCompactWriteTimeoutAfterOnSendEnteredNeverLeaksCancellationOrRetriesAttach() = runTest {
        // 4a. Prompt write timeout after onSendEntered.
        run {
            val client = agyClient("agy-prompt-timeout")
            val (storage, host) = createStorageWithUserTurn(client.id)
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("prompt-timeout") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/new" -> t.replyOk(
                            req,
                            buildJsonObject {
                                put("sessionId", "p-s1")
                                put("configOptions", agyConfigOptionsJson())
                            },
                        )
                        "session/prompt" -> awaitCancellation()
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val start = testScheduler.currentTime
                val thrown = assertFailsWith<Exception> {
                    AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), defaultPrefixSource)
                }
                assertFalse(thrown is CancellationException, "Prompt write timeout must not leak CancellationException")
                assertIs<RecoverableTurnInterruptionException>(thrown)
                assertEquals(1, env.openCount.get(), "Prompt write timeout must not loop back into attach retry")
                assertEquals(30_000L, testScheduler.currentTime - start)
            } finally {
                registry.close()
            }
        }

        // 4b. Native /compact write timeout after onSendEntered.
        run {
            val client = agyClient("agy-compact-timeout")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "c-s1")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("compact-timeout") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> {
                            t.pushUpdate("c-s1", availableCommandsUpdate("compact"))
                            t.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                        }
                        "session/prompt" -> awaitCancellation()
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            try {
                val start = testScheduler.currentTime
                val thrown = assertFailsWith<Exception> {
                    AcpLlmProvider(defaultAgentId, registry).compact(
                        host = host,
                        prefix = defaultPrefixSource,
                        trigger = CompactionTrigger.Manual,
                        reason = CompactionReason.UserRequested,
                        phase = CompactionPhase.StandaloneTurn,
                    )
                }
                assertFalse(thrown is CancellationException, "Compact write timeout must not leak CancellationException")
                assertEquals(1, env.openCount.get())
                assertEquals(30_000L, testScheduler.currentTime - start)
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun reusedEmptyCatalogReplacesBridgeUrgentlyInPlaceWithoutConsumingRetry() = runTest {
        val client = agyClient("agy-reused-empty")
        val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "reused-s1")
        var firstHarness: MemoryRemoteTransportHarness? = null
        var firstClosedUrgentlyBeforeSecond = false
        val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
            when (attempt) {
                1 -> {
                    val h = MemoryRemoteTransportHarness("reused-1") { req, harness ->
                        when (req.stringField("method")) {
                            "initialize" -> harness.replyOk(req, agyInitializeResult())
                            "session/resume" -> harness.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                            "session/prompt" -> {
                                harness.pushUpdate("reused-s1", assistantMessageUpdate("turn 1"))
                                harness.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            }
                        }
                    }
                    firstHarness = h
                    1L to h.transport
                }
                2 -> {
                    val prev = checkNotNull(firstHarness).transport
                    firstClosedUrgentlyBeforeSecond = prev.closed.isCompleted && prev.closed.getCompleted() == AcpBridgeCloseCause.LostOwner
                    // Second bridge hangs on resume -> times out at 20s and proves retriesRemaining was NOT consumed by Reused empty catalog!
                    1L to FakeAcpTransport("reused-2-hang") { req, t ->
                        if (req.stringField("method") == "initialize") t.replyOk(req, agyInitializeResult())
                    }
                }
                else -> {
                    1L to FakeAcpTransport("reused-3-ok") { req, t ->
                        when (req.stringField("method")) {
                            "initialize" -> t.replyOk(req, agyInitializeResult())
                            "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                            "session/prompt" -> {
                                t.pushUpdate("reused-s1", assistantMessageUpdate("turn 2 recovered"))
                                t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            }
                        }
                    }
                }
            }
        }
        val (registry, _) = createRegistry(client, env, storage)
        try {
            val provider = AcpLlmProvider(defaultAgentId, registry)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), defaultPrefixSource))
            assertEquals(1, env.openCount.get())

            // Corrupt live bridge catalog with empty config options, then add a new user message.
            checkNotNull(firstHarness).pushUpdate("reused-s1", configOptionUpdate(buildJsonArray {}))
            runCurrent()
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            registry.withBridgeChecked(key) { handle, _, _ ->
                assertTrue(handle.sessionConfig.value?.options.isNullOrEmpty())
            }
            host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("next turn")))))

            val finish2 = provider.requestLlm(host, ProviderTurn(), defaultPrefixSource)
            assertEquals(RequestFinish.Finish, finish2)
            assertTrue(firstClosedUrgentlyBeforeSecond, "Reused empty catalog must close old bridge urgently before cold attach")
            val closeCause = assertNotNull(checkNotNull(firstHarness).transport.closed.await())
            assertEquals(AcpBridgeCloseCause.LostOwner, closeCause)
            assertTrue(closeCause.urgentClose)
            // Attempt 1 (in-place cold attach on bridge #2) timed out, then retry opened bridge #3 and succeeded.
            assertEquals(3, env.openCount.get())
        } finally {
            registry.close()
        }
    }

    // -------------------------------------------------------------------------
    // Group 5: Live bridge config deadlines, parent cancellation, empty echo, ordinary rejection
    // -------------------------------------------------------------------------

    @Test
    fun liveConfigWriteTimeoutExitsAt30sAsTerminalFailureAndParentCancelCleansUpFirst() = runTest {
        // 5a. Live bridge NonCancellable config write hangs (both sendLine self-close and reply hang) -> 30s AcpAttachFailure.
        for (hangInSendLine in listOf(true, false)) {
            val client = agyClient("live-timeout-$hangInSendLine")
            val (storage, _) = createStorageWithUserTurn(client.id, existingExternalSessionId = "live-s1")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("live-timeout-t-$hangInSendLine") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                        "session/set_config_option" -> if (hangInSendLine) awaitCancellation()
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                registry.withBridgeChecked(key) { handle, resolved, _ ->
                    handle.ensureAttached(resolved, defaultCwd.path, "live-s1", emptyMap())
                    assertTrue(handle.isAttached)
                }
                val start = testScheduler.currentTime
                val ex = assertFailsWith<AcpAttachFailure> {
                    registry.reconcileLiveConfigOptions(key, "live-s1", mapOf("thought_level" to "high"))
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:thought_level", ex.stage)
                assertFalse(AcpBridgeHandle.isDisconnectError(ex))
                assertEquals(30_000L, testScheduler.currentTime - start)
                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertFalse(handle.isAttached)
                }
            } finally {
                registry.close()
            }
        }

        // 5b. Parent coroutine cancelled during NonCancellable live write -> retires & urgently closes FIRST, then propagates CancellationException.
        run {
            val client = agyClient("live-parent-cancel")
            val (storage, _) = createStorageWithUserTurn(client.id, existingExternalSessionId = "live-cancel-s1")
            val writeEntered = CompletableDeferred<Unit>()
            var remoteTransport: RemoteAcpTransport? = null
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val h = MemoryRemoteTransportHarness("live-cancel-remote") { req, harness ->
                    when (req.stringField("method")) {
                        "initialize" -> harness.replyOk(req, agyInitializeResult())
                        "session/resume" -> harness.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                        "session/set_config_option" -> writeEntered.complete(Unit)
                    }
                }
                remoteTransport = h.transport
                1L to h.transport
            }
            val (registry, _) = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                registry.withBridgeChecked(key) { handle, resolved, _ ->
                    handle.ensureAttached(resolved, defaultCwd.path, "live-cancel-s1", emptyMap())
                    assertTrue(handle.isAttached)
                }
                var caught: Throwable? = null
                var closedUrgentlyAtCatch = false
                val start = testScheduler.currentTime
                val job = launch {
                    try {
                        registry.reconcileLiveConfigOptions(key, "live-cancel-s1", mapOf("thought_level" to "high"))
                    } catch (t: Throwable) {
                        caught = t
                        val rt = checkNotNull(remoteTransport)
                        closedUrgentlyAtCatch = rt.closed.isCompleted && rt.closed.getCompleted() == AcpBridgeCloseCause.LostOwner
                        throw t
                    }
                }
                writeEntered.await()
                advanceTimeBy(5_000L)
                runCurrent()
                job.cancel()
                job.join()

                assertIs<CancellationException>(caught)
                assertTrue(closedUrgentlyAtCatch, "Timed-out attachment must be urgently closed BEFORE parent CancellationException propagates")
                assertEquals(30_000L, testScheduler.currentTime - start)
                val closeCause = assertNotNull(checkNotNull(remoteTransport).closed.await())
                assertEquals(AcpBridgeCloseCause.LostOwner, closeCause)
                assertTrue(closeCause.urgentClose)
                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertFalse(handle.isAttached)
                }
            } finally {
                registry.close()
            }
        }

        // 5c. Empty success response {} does not forge confirmed config value.
        run {
            val client = agyClient("live-empty-echo")
            val (storage, _) = createStorageWithUserTurn(client.id, existingExternalSessionId = "live-echo-s1")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("live-echo") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson(activeModel = "gemini-4-neon")) })
                        "session/set_config_option" -> t.replyOk(req, buildJsonObject {})
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                registry.withBridgeChecked(key) { handle, resolved, _ ->
                    handle.ensureAttached(resolved, defaultCwd.path, "live-echo-s1", emptyMap())
                    val ex = assertFailsWith<AcpAttachFailure> {
                        handle.ensureAttached(resolved, defaultCwd.path, "live-echo-s1", mapOf("model" to "gemini-4-pro"))
                    }
                    assertFalse(ex.retryable)
                    assertEquals("config_option:model", ex.stage)
                    val modelOption = handle.sessionConfig.value?.options?.firstOrNull { it.id == "model" }
                    assertNotNull(modelOption)
                    assertEquals("", modelOption.currentValue)
                }
            } finally {
                registry.close()
            }
        }

        // 5d. Ordinary config option rejection preserves the healthy live bridge.
        run {
            val client = agyClient("live-ordinary-reject")
            val (storage, _) = createStorageWithUserTurn(client.id, existingExternalSessionId = "live-reject-s1")
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("live-reject") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(req, buildJsonObject { put("configOptions", agyConfigOptionsJson()) })
                        "session/set_config_option" -> t.replyError(req, InvalidParams, "unsupported thought_level")
                    }
                }
            }
            val (registry, _) = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                registry.withBridgeChecked(key) { handle, resolved, _ ->
                    handle.ensureAttached(resolved, defaultCwd.path, "live-reject-s1", emptyMap())
                    assertTrue(handle.isAttached)
                }
                val ex = assertFailsWith<AcpAttachFailure> {
                    registry.reconcileLiveConfigOptions(key, "live-reject-s1", mapOf("thought_level" to "high"))
                }
                assertFalse(ex.retryable)
                assertEquals("config_option:thought_level", ex.stage)
                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertTrue(handle.isAttached, "Ordinary config rejection must preserve the healthy live bridge")
                }
            } finally {
                registry.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 6: Probe boundary
    // -------------------------------------------------------------------------

    @Test
    fun probeClientConfigOptionsReturnsCatalogWhenCloseSessionTimesOutAfterNewSession() = runTest {
        val client = agyClient("probe-client")
        var closeRequested = false
        val env = FakeEnvProvider { _, _, _, _, _, _ ->
            1L to FakeAcpTransport("probe-t") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, agyInitializeResult())
                    "session/new" -> t.replyOk(
                        req,
                        buildJsonObject {
                            put("sessionId", "probe-s1")
                            put("configOptions", agyConfigOptionsJson())
                        },
                    )
                    "session/close" -> {
                        closeRequested = true
                        // Hang forever so the 2s closeSession bound triggers.
                    }
                }
            }
        }
        val store = FakeConfigStore(listOf(client))
        val service = AcpClientConfigService(backgroundScope, store, env)

        val start = testScheduler.currentTime
        val probed = service.probeClientConfigOptions(client.id, "/repo")
        assertTrue(closeRequested)
        assertEquals(2_000L, testScheduler.currentTime - start)
        val modelOpt = probed.cachedConfigOptions.firstOrNull { it.id == "model" }
        assertNotNull(modelOpt)
        assertEquals(listOf("gemini-4-neon", "gemini-4-pro"), modelOpt.validChoiceValues())
        assertNull(probed.cachedConfigOptions.firstOrNull { it.id == "mode" })
    }
}
