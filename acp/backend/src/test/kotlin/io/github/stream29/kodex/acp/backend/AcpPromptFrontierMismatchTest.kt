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
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpPromptFrontierMismatchTest {
    private class FakeTurnOwnershipLost : CancellationException("Turn no longer owns its lease.")
    private class FakeTurnStopRequested : CancellationException("Turn is cancelling.")

    private val fixedInstant = Instant.parse("2026-12-21T00:00:00Z")
    private val defaultEnvId = "env-1"
    private val defaultCwd = AgentCwd(defaultEnvId, "/repo")
    private val defaultAgentId = AgentId(200)
    private val runtimeProgressCommitTypes: Set<CommitType> =
        CommitType.DisplayStreamInvalidatingTypes - setOf(CommitType.Continuation)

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

    private fun fallbackInitializeResult(): JsonObject = buildJsonObject {
        put(
            "agentCapabilities",
            buildJsonObject {
                put(
                    "sessionCapabilities",
                    buildJsonObject {
                        put("resume", buildJsonObject {})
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

    private fun configOptionUpdate(options: JsonArray): JsonObject = buildJsonObject {
        put("sessionUpdate", "config_option_update")
        put("configOptions", options)
    }

    private fun promptTexts(request: JsonObject): List<String> =
        (request["params"] as? JsonObject)
            ?.get("prompt")
            ?.let { it as? JsonArray }
            .orEmpty()
            .mapNotNull { (it as? JsonObject)?.stringField("text") }

    private inner class FakeAcpTransport(
        override val bridgeId: String,
        private val onSend: suspend (JsonObject, FakeAcpTransport) -> Unit,
    ) : AcpTransport {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        private val open = AtomicBoolean(true)
        val sentMethods: MutableList<String> = mutableListOf()
        val sentRequests: MutableList<JsonObject> = mutableListOf()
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
            sentRequests.add(parsed)
            parsed.stringField("method")?.let(sentMethods::add)
            try {
                onSend(parsed, this)
            } catch (failure: Throwable) {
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
        val sentMethods: MutableList<String> = mutableListOf()
        val sentRequests: MutableList<JsonObject> = mutableListOf()

        val transport: RemoteAcpTransport = RemoteAcpTransport(
            bridgeId = bridgeId,
            send = { bytes ->
                val line = bytes.decodeToString().trimEnd('\r', '\n')
                val parsed = AcpContractJson.parseToJsonElement(line).jsonObject
                sentRequests.add(parsed)
                parsed.stringField("method")?.let(sentMethods::add)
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

    private inner class ScriptableProviderHost(
        override val storage: MutableKodexAgentStorage,
        private val leaseId: String = "lease-1",
    ) : ProviderHost {
        private var owner: MainTrackFrontier? = null
        private var promptSeq = 0L
        val preemptFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val appendCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)

        var checkPreempt: suspend () -> Boolean = { false }
        var onRequireActiveTurn: (suspend () -> Unit)? = null
        var onAdvancePromptSeq: (suspend () -> Long)? = null
        var onBeforeCommit: (suspend (MainTrackFrontier, List<AgentCommit>) -> Unit)? = null

        suspend fun acquire(): MainTrackFrontier = storage.beginTurn().second.also { owner = it }

        override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

        override suspend fun requireActiveTurn() {
            currentCoroutineContext().ensureActive()
            onRequireActiveTurn?.invoke()
            val bound = checkNotNull(owner) { "No active turn bound" }
            val actual = currentFrontier()
            check(actual.revertClock == bound.revertClock && actual.turnClock == bound.turnClock) {
                "Turn ownership changed"
            }
        }

        override fun observePreemptingControl(): Flow<Unit> = preemptFlow

        override suspend fun hasValidPreemptingControl(): Boolean = checkPreempt()

        override suspend fun advancePromptSeq(): Long {
            val custom = onAdvancePromptSeq
            return if (custom != null) custom() else ++promptSeq
        }

        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
            block(ProviderStreamSink {})

        override suspend fun commit(
            expected: MainTrackFrontier,
            commits: List<AgentCommit>,
            replayThrough: Long?,
            expectedPending: List<PendingRecord>?,
        ): Long {
            commitCalls.incrementAndGet()
            requireActiveTurn()
            onBeforeCommit?.invoke(expected, commits)
            return storage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = fixedInstant,
                replayThrough = replayThrough,
                expectedLeaseId = leaseId,
                expectedPending = expectedPending,
            )
        }

        override suspend fun append(
            commits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            pendingDrafts: List<PendingToolDraft>?,
        ): Long {
            appendCalls.incrementAndGet()
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return if (patchSettings == null) {
                storage.commitIfAt(
                    revertClock = bound.revertClock,
                    turnClock = bound.turnClock,
                    mainTrackIndex = null,
                    commits = commits,
                    timestamp = fixedInstant,
                    expectedLeaseId = leaseId,
                    pendingDrafts = pendingDrafts,
                )
            } else {
                storage.patchSettingsIfAt(
                    expectedRevertClock = bound.revertClock,
                    expectedTurnClock = bound.turnClock,
                    trailingCommits = commits,
                    timestamp = fixedInstant,
                    expectedLeaseId = leaseId,
                    transform = patchSettings,
                ) ?: currentFrontier().mainTrackIndex
            }
        }

        override suspend fun addPending(pending: PendingRecord): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return storage.addPendingIfAt(bound.revertClock, bound.turnClock, pending, fixedInstant, expectedLeaseId = leaseId)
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
                expectedLeaseId = leaseId,
                patchSettings = patchSettings,
            )
        }

        override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long {
            requireActiveTurn()
            val bound = checkNotNull(owner)
            return storage.replacePendingIfAt(bound.revertClock, bound.turnClock, oldPending, newPending, fixedInstant, expectedLeaseId = leaseId)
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
            val settings = latestSettings(storage, frontier)
            val active = storage.activeAcpContinuationWithIndex(settings, frontier)
            if (active?.cursor?.externalSessionId != externalSessionId) return false
            commit(frontier, listOf(Continuation.Invalid(reason, historyUpperBound)))
            return true
        }
    }

    private fun prefixSource(shells: List<String> = listOf("bash")): AgentContextPrefixSource =
        AgentContextPrefixSource { settings, _ ->
            AgentContextPrefix(
                cwd = settings.cwd.path,
                agentPath = listOf(defaultAgentId.value),
                availableShells = shells,
            )
        }

    private suspend fun latestSettings(
        storage: MutableKodexAgentStorage,
        frontier: MainTrackFrontier,
    ): KodexAgentSettings = storage.getLastCommitsIn(
        1L..frontier.mainTrackIndex,
        setOf(CommitType.SnapshotLlmSettings),
        limit = 1,
        expectedRevertClock = frontier.revertClock,
    ).last().commit as KodexAgentSettings

    private suspend fun advanceMainTrackWithSettingsDrift(
        storage: MutableKodexAgentStorage,
        frontier: MainTrackFrontier,
        marker: String,
    ) {
        storage.patchSettingsIfAt(
            expectedRevertClock = frontier.revertClock,
            expectedTurnClock = frontier.turnClock,
            timestamp = fixedInstant,
            transform = { current ->
                val acp = current.runner as AgentRunnerSettings.Acp
                current.copy(
                    runner = acp.copy(
                        lastKnownConfigOptions = listOf(
                            AcpConfigOption(id = "drift-$marker", name = "Drift", currentValue = marker),
                        ),
                    ),
                )
            },
        )
    }

    private suspend fun createStorageWithUserTurn(
        clientConfigId: String,
        overrides: Map<String, String> = emptyMap(),
        existingExternalSessionId: String? = null,
    ): Pair<InMemoryKodexAgentStorage, ScriptableProviderHost> {
        val settings = KodexAgentSettings(
            cwd = defaultCwd,
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId, overrides)),
        )
        val storage = InMemoryKodexAgentStorage(settings, defaultAgentId)
        val host = ScriptableProviderHost(storage)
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
    ): DefaultAcpBridgeRegistry {
        val store = FakeConfigStore(listOf(client))
        val configService = AcpClientConfigService(backgroundScope, store, envProvider)
        return DefaultAcpBridgeRegistry(
            scope = backgroundScope,
            configService = configService,
            envProvider = envProvider,
            storageForAgent = { storage },
            injectKodexSystemPrompt = true,
            loadAgentPath = { listOf(defaultAgentId.value) },
            timeSource = testScheduler.timeSource,
        )
    }

    // -------------------------------------------------------------------------
    // Group 1: Pre-send config_option_update race elimination
    // -------------------------------------------------------------------------

    @Test
    fun preSendConfigOptionUpdateUpdatesBridgeCacheWithoutDriftingFrontierAndPersistsAtFinish() = runTest {
        // 1a. End-to-end AcpLlmProvider on a hot Reused bridge.
        run {
            val client = agyClient("agy-pre-send-cfg")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "hot-cfg-s1")
            lateinit var transportRef: FakeAcpTransport
            var promptCount = 0
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("hot-cfg-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson(thoughtLevel = "medium")) },
                        )
                        "session/prompt" -> {
                            promptCount++
                            t.pushUpdate("hot-cfg-s1", assistantMessageUpdate("answer-$promptCount"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                assertEquals(1, env.openCount.get())

                host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("second prompt")))))
                val appendsBeforeSecondTurn = host.appendCalls.get()
                var cacheUpdatedBeforeCommit = false
                var frontierUnchangedBeforeCommit = false

                host.onBeforeCommit = { expected, commits ->
                    if (commits.any { it is Continuation.Acp }) {
                        // Push two consecutive config_option_updates so waiting for the second proves the
                        // reader loop finished both recordConfigOptions and onSessionUpdate before commit.
                        transportRef.pushUpdate(
                            "hot-cfg-s1",
                            configOptionUpdate(agyConfigOptionsJson(thoughtLevel = "low")),
                        )
                        transportRef.pushUpdate(
                            "hot-cfg-s1",
                            configOptionUpdate(agyConfigOptionsJson(thoughtLevel = "high")),
                        )
                        val observed = registry.observeConfigOptions(key).first { options ->
                            options.any { it.id == "thought_level" && it.currentValue == "high" }
                        }
                        runCurrent()
                        cacheUpdatedBeforeCommit = observed
                            .firstOrNull { it.id == "thought_level" }?.currentValue == "high"
                        frontierUnchangedBeforeCommit = storage.currentMainTrackFrontier() == expected &&
                            host.appendCalls.get() == appendsBeforeSecondTurn
                    }
                }

                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                assertTrue(cacheUpdatedBeforeCommit, "Bridge sessionConfig cache must update immediately before commit")
                assertTrue(frontierUnchangedBeforeCommit, "Pre-send config_option_update must not write main-track settings before commit")
                assertEquals(1, env.openCount.get(), "Healthy hot bridge must stay reused")
                assertTrue(transportRef.isOpen)
                assertEquals(0, transportRef.closedCount)

                val persisted = latestSettings(storage, storage.currentMainTrackFrontier())
                val persistedThought = (persisted.runner as AgentRunnerSettings.Acp)
                    .lastKnownConfigOptions
                    .firstOrNull { it.id == "thought_level" }
                    ?.currentValue
                assertEquals("high", persistedThought, "finishPrompt must persist the latest observed config options")
            } finally {
                registry.close()
            }
        }

        // 1b. Direct AcpBridgeHandle.prompt verifies onUpdate is withheld before onSendEntered while bridge cache updates.
        run {
            val client = agyClient("agy-handle-onupdate")
            lateinit var transportRef: FakeAcpTransport
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("handle-onupdate-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson(thoughtLevel = "medium")) },
                        )
                        "session/prompt" -> {
                            t.pushUpdate("s-upd", assistantMessageUpdate("post-send-chunk"))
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
                handle.ensureAttached(client, defaultCwd.path, "s-upd", emptyMap())
                val receivedTypes = mutableListOf<String>()
                var onSendEnteredObserved = false
                val outcome = handle.prompt(
                    externalSessionId = "s-upd",
                    parts = listOf(AcpPromptPart.Text("ping")),
                    preemptingControlChanges = MutableSharedFlow(),
                    beforeWireSend = {
                        transportRef.pushUpdate("s-upd", configOptionUpdate(agyConfigOptionsJson(thoughtLevel = "low")))
                        transportRef.pushUpdate("s-upd", configOptionUpdate(agyConfigOptionsJson(thoughtLevel = "high")))
                        handle.sessionConfig.first { snap ->
                            snap?.options?.any { it.id == "thought_level" && it.currentValue == "high" } == true
                        }
                        runCurrent()
                        assertTrue(receivedTypes.isEmpty(), "Business onUpdate must not run before onSendEntered")
                    },
                    onSendEntered = { onSendEnteredObserved = true },
                    onUpdate = { receivedTypes.add(it.updateType) },
                )
                assertIs<AcpPromptOutcome.Completed>(outcome)
                assertTrue(onSendEnteredObserved)
                assertEquals(listOf("agent_message_chunk"), receivedTypes)
            } finally {
                handle.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: Same-clock !stopped frontier drift -> NotSent -> Deferred
    // -------------------------------------------------------------------------

    @Test
    fun sameClockFrontierDriftDefersPreservesHotBridgeAndPrefixPlanRecyclesCreatedAndContinuesAfterAlert() = runTest {
        // 2a. Hot Reused and Resumed bridges stay open, preserve prefixPlan, and deliver on next safepoint.
        for (preWarmHotBridge in listOf(true, false)) {
            val client = nonAgyClient("drift-hot-$preWarmHotBridge")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "drift-s1")
            lateinit var transportRef: FakeAcpTransport
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("drift-hot-t-$preWarmHotBridge") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, fallbackInitializeResult())
                        "session/resume" -> t.replyOk(req, buildJsonObject {})
                        "session/prompt" -> {
                            t.pushUpdate("drift-s1", assistantMessageUpdate("delivered"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                if (preWarmHotBridge) {
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource(listOf("bash"))))
                    host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("after-warm")))))
                }

                val watermarkBefore = storage.activeAcpContinuationWithIndex(
                    latestSettings(storage, storage.currentMainTrackFrontier()),
                    storage.currentMainTrackFrontier(),
                )?.cursor?.lastDispatchedCommitIndex
                val promptCountBefore = transportRefOrNullCount(if (preWarmHotBridge) transportRef else null)
                var driftedOnce = false
                host.onBeforeCommit = { expected, commits ->
                    if (!driftedOnce && commits.any { it is Continuation.Acp }) {
                        driftedOnce = true
                        advanceMainTrackWithSettingsDrift(storage, expected, "same-clock-$preWarmHotBridge")
                    }
                }

                val changedShellsPrefix = prefixSource(listOf("bash", "python"))
                val deferred = provider.requestLlm(host, ProviderTurn(), changedShellsPrefix)
                assertEquals(RequestFinish.Deferred, deferred)
                assertTrue(transportRef.isOpen, "Healthy Reused/Resumed bridge must stay open after same-clock drift")
                assertEquals(0, transportRef.closedCount)
                assertEquals(promptCountBefore, transportRef.sentMethods.count { it == "session/prompt" })
                assertEquals(0, transportRef.sentMethods.count { it == "session/cancel" })

                val watermarkAfterDrift = storage.activeAcpContinuationWithIndex(
                    latestSettings(storage, storage.currentMainTrackFrontier()),
                    storage.currentMainTrackFrontier(),
                )?.cursor?.lastDispatchedCommitIndex
                assertEquals(watermarkBefore, watermarkAfterDrift, "Watermark must not advance on pre-send drift")

                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertTrue(handle.isAttached)
                    val id = handle.currentAttachmentIdentity("drift-s1")
                    val delta = renderAcpRuntimeStateDelta(
                        changedShellsPrefix.resolve(latestSettings(storage, storage.currentMainTrackFrontier()), false),
                    )
                    val pendingPlan = handle.planPromptPrefix(id, delta)
                    assertTrue(pendingPlan.allTextParts.isNotEmpty(), "prefixPlan must remain unmarked on pre-send drift")
                }

                // Next safepoint re-reads updated frontier and succeeds on the exact same open bridge.
                host.onBeforeCommit = null
                val finish = provider.requestLlm(host, ProviderTurn(), changedShellsPrefix)
                assertEquals(RequestFinish.Finish, finish)
                assertEquals(1, env.openCount.get(), "Next safepoint must reuse the same open bridge")
                assertEquals(promptCountBefore + 1, transportRef.sentMethods.count { it == "session/prompt" })
                val lastPrompt = transportRef.sentRequests.last { it.stringField("method") == "session/prompt" }
                val texts = promptTexts(lastPrompt)
                assertTrue(texts.any { "<shell>python</shell>" in it }, "Undelivered runtimeStateDelta must be sent on retry")
                if (!preWarmHotBridge) {
                    assertTrue(texts.any { "follow up" in it })
                } else {
                    assertTrue(texts.any { "after-warm" in it })
                }
            } finally {
                registry.close()
            }
        }

        // 2b. Created bridge closes cleanly (planned = true) on same-clock pre-send drift.
        run {
            val client = agyClient("drift-created")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = null)
            lateinit var harnessRef: MemoryRemoteTransportHarness
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val h = MemoryRemoteTransportHarness("drift-created-t1") { req, harness ->
                    when (req.stringField("method")) {
                        "initialize" -> harness.replyOk(req, agyInitializeResult())
                        "session/new" -> harness.replyOk(
                            req,
                            buildJsonObject {
                                put("sessionId", "created-drift-s1")
                                put("configOptions", agyConfigOptionsJson())
                            },
                        )
                    }
                }
                harnessRef = h
                1L to h.transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                host.onBeforeCommit = { expected, commits ->
                    if (commits.any { it is Continuation.Acp }) {
                        advanceMainTrackWithSettingsDrift(storage, expected, "created-drift")
                    }
                }
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), prefixSource())
                assertEquals(RequestFinish.Deferred, finish)
                assertFalse("session/prompt" in harnessRef.sentMethods)
                assertFalse("session/cancel" in harnessRef.sentMethods)
                val closeCause = assertNotNull(harnessRef.transport.closed.await())
                assertEquals(AcpBridgeCloseCause.LocalClose, closeCause, "Unused Created bridge must close via planned = true")
                assertFalse(closeCause.urgentClose)
                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertFalse(handle.isAttached)
                }
                assertNull(
                    storage.activeAcpContinuationWithIndex(
                        latestSettings(storage, storage.currentMainTrackFrontier()),
                        storage.currentMainTrackFrontier(),
                    ),
                )
            } finally {
                registry.close()
            }
        }

        // 2c. resumeAfterAlert != null converts NotSent on follow-up prompt drift to RequestFinish.Continue.
        run {
            val client = agyClient("drift-after-alert")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "alert-s1")
            lateinit var transportRef: FakeAcpTransport
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("alert-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            t.pushUpdate(
                                "alert-s1",
                                assistantMessageUpdate("\n\u26A0\uFE0F There was a network issue connecting to the server, please try again.\n"),
                            )
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                var cursorCommits = 0
                host.onBeforeCommit = { expected, commits ->
                    if (commits.any { it is Continuation.Acp }) {
                        cursorCommits++
                        if (cursorCommits == 2) {
                            advanceMainTrackWithSettingsDrift(storage, expected, "after-alert")
                        }
                    }
                }
                val finish = AcpLlmProvider(defaultAgentId, registry).requestLlm(host, ProviderTurn(), prefixSource())
                assertEquals(RequestFinish.Continue, finish, "Drift during resumeAfterAlert must return Continue")
                assertEquals(1, transportRef.sentMethods.count { it == "session/prompt" })
                assertEquals(0, transportRef.sentMethods.count { it == "session/cancel" })
                assertTrue(transportRef.isOpen)
                registry.withBridgeChecked(key) { handle, _, _ ->
                    assertTrue(handle.isAttached)
                }
            } finally {
                registry.close()
            }
        }
    }

    @Test
    fun repeatedNoProgressFrontierDriftIsBoundedByRuntimeNoProgressLimit() = runTest {
        val client = agyClient("drift-no-progress")
        val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "np-s1")
        lateinit var transportRef: FakeAcpTransport
        val env = FakeEnvProvider { _, _, _, _, _, _ ->
            val transport = FakeAcpTransport("np-t1") { req, t ->
                when (req.stringField("method")) {
                    "initialize" -> t.replyOk(req, agyInitializeResult())
                    "session/resume" -> t.replyOk(
                        req,
                        buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                    )
                    "session/prompt" -> {
                        t.pushUpdate("np-s1", assistantMessageUpdate("warmed"))
                        t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                    }
                }
            }
            transportRef = transport
            1L to transport
        }
        val registry = createRegistry(client, env, storage)
        try {
            val provider = AcpLlmProvider(defaultAgentId, registry)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
            host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("stuck input")))))

            // Inject non-progress main-track Continuation commits on every cursor commit attempt.
            host.onBeforeCommit = { expected, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    storage.commitIfAt(
                        revertClock = expected.revertClock,
                        turnClock = expected.turnClock,
                        mainTrackIndex = null,
                        commits = listOf(Continuation.Acp(client.id, defaultCwd, "np-s1", lastDispatchedCommitIndex = 1L)),
                        timestamp = fixedInstant,
                    )
                }
            }

            // Mirror KodexAgentRuntimeComposition.recordNoProgressCheck (< 8 guard) against real AcpLlmProvider.
            var noProgress = 0
            var deferrals = 0
            val boundError = assertFailsWith<IllegalStateException> {
                while (true) {
                    val before = host.currentFrontier()
                    val result = provider.requestLlm(host, ProviderTurn(), prefixSource())
                    assertEquals(RequestFinish.Deferred, result)
                    deferrals++
                    val after = host.currentFrontier()
                    val progress = after.mainTrackIndex > before.mainTrackIndex &&
                        storage.getLastCommitsIn(
                            (before.mainTrackIndex + 1)..after.mainTrackIndex,
                            runtimeProgressCommitTypes,
                            limit = 1,
                            expectedRevertClock = after.revertClock,
                        ).isNotEmpty()
                    assertFalse(progress, "Continuation-only drift must not count as progress")
                    check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
                }
            }
            assertEquals("Provider made no progress after repeated continuations.", boundError.message)
            assertEquals(8, deferrals)
            assertEquals(1, transportRef.sentMethods.count { it == "session/prompt" })
            assertTrue(transportRef.isOpen)
        } finally {
            registry.close()
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: Ownership loss, stop, revert, pre-send cancel, and unknown storage failure
    // -------------------------------------------------------------------------

    @Test
    fun ownershipLossStopRevertAndPreSendCancelNeverDeferWrapOrCloseHealthyHotBridge() = runTest {
        suspend fun withWarmHotBridge(
            tag: String,
            block: suspend (
                storage: InMemoryKodexAgentStorage,
                host: ScriptableProviderHost,
                provider: AcpLlmProvider,
                registry: DefaultAcpBridgeRegistry,
                key: AcpBridgeKey,
                transport: FakeAcpTransport,
            ) -> Unit,
        ) {
            val client = agyClient("own-$tag")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "own-$tag-s1")
            lateinit var transportRef: FakeAcpTransport
            var prompts = 0
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("own-$tag-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            prompts++
                            t.pushUpdate("own-$tag-s1", assistantMessageUpdate("reply-$prompts"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("next-$tag")))))
                block(storage, host, provider, registry, key, transportRef)
            } finally {
                registry.close()
            }
        }

        // 3a. actual.turnClock != expectedTurnClock
        withWarmHotBridge("turn-clock") { storage, host, provider, registry, key, transport ->
            host.onBeforeCommit = { _, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    storage.beginTurn()
                }
            }
            val thrown = assertFailsWith<MainTrackFrontierMismatchException> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertTrue(thrown.actual.turnClock != thrown.expectedTurnClock)
            assertTrue(thrown.isProviderWriteOwnershipLost())
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }

        // 3b. stopped = true on same turnClock
        withWarmHotBridge("stopped") { storage, host, provider, registry, key, transport ->
            host.onBeforeCommit = { expected, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    assertTrue(storage.stopTurn(expected.turnClock))
                }
            }
            val thrown = assertFailsWith<MainTrackFrontierMismatchException> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertTrue(thrown.stopped)
            assertTrue(thrown.isProviderWriteOwnershipLost())
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }

        // 3c. RevertClockMismatchException
        withWarmHotBridge("revert") { storage, host, provider, registry, key, transport ->
            host.onBeforeCommit = { expected, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    storage.revertTo(
                        expectedRevertClock = expected.revertClock,
                        expectedTurnClock = expected.turnClock,
                        commitIndex = 1L,
                        resume = false,
                    )
                }
            }
            val thrown = assertFailsWith<RevertClockMismatchException> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertTrue(thrown.isProviderWriteOwnershipLost())
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }

        // 3d. TurnOwnershipLost on requireActiveTurn() after same-clock !stopped mismatch
        withWarmHotBridge("ownership-lost") { storage, host, provider, registry, key, transport ->
            host.onBeforeCommit = { expected, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    advanceMainTrackWithSettingsDrift(storage, expected, "ownership-lost")
                    host.onRequireActiveTurn = { throw FakeTurnOwnershipLost() }
                }
            }
            val thrown = assertFailsWith<FakeTurnOwnershipLost> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertTrue(thrown.isProviderWriteOwnershipLost())
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }

        // 3e. TurnStopRequested on requireActiveTurn() after same-clock !stopped mismatch
        withWarmHotBridge("stop-requested") { storage, host, provider, registry, key, transport ->
            host.onBeforeCommit = { expected, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    advanceMainTrackWithSettingsDrift(storage, expected, "stop-requested")
                    host.onRequireActiveTurn = { throw FakeTurnStopRequested() }
                }
            }
            val thrown = assertFailsWith<FakeTurnStopRequested> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertTrue(thrown.isProviderWriteOwnershipLost())
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }

        // 3f. Pre-send CancellationException while suspended inside beforeWireSend preserves healthy hot bridge.
        withWarmHotBridge("pre-send-cancel") { _, host, provider, registry, key, transport ->
            val commitEntered = CompletableDeferred<Unit>()
            host.onBeforeCommit = { _, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    commitEntered.complete(Unit)
                    awaitCancellation()
                }
            }
            var caught: Throwable? = null
            val job = launch {
                try {
                    provider.requestLlm(host, ProviderTurn(), prefixSource())
                } catch (t: Throwable) {
                    caught = t
                    throw t
                }
            }
            commitEntered.await()
            job.cancel()
            job.join()

            assertIs<CancellationException>(caught)
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen, "Pre-send CancellationException must not close healthy hot bridge")
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }

            // Subsequent turn still reuses the exact same healthy hot bridge.
            host.onBeforeCommit = null
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
            assertEquals(2, transport.sentMethods.count { it == "session/prompt" })
        }

        // 3g. Unknown non-MainTrackFrontierMismatchException storage error neither defers nor closes healthy hot bridge.
        withWarmHotBridge("unknown-storage") { _, host, provider, registry, key, transport ->
            val storageFailure = IllegalStateException("PG commit outcome unknown: timeout")
            host.onBeforeCommit = { _, commits ->
                if (commits.any { it is Continuation.Acp }) {
                    throw storageFailure
                }
            }
            val thrown = assertFailsWith<IllegalStateException> {
                provider.requestLlm(host, ProviderTurn(), prefixSource())
            }
            assertEquals(storageFailure.message, thrown.message)
            assertFalse(thrown is RecoverableTurnInterruptionException)
            assertEquals(1, transport.sentMethods.count { it == "session/prompt" })
            assertEquals(0, transport.sentMethods.count { it == "session/cancel" })
            assertTrue(transport.isOpen)
            assertEquals(0, transport.closedCount)
            registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: Normal preemption, commit-window preemption fast backoff, advancePromptSeq conflict
    // -------------------------------------------------------------------------

    @Test
    fun preSendPreemptionCommitWindowPreemptionFastBackoffAndAdvancePromptSeqConflict() = runTest {
        // 4a. Normal pre-send preemption in beforeWireSend returns Deferred without closing hot bridge.
        run {
            val client = agyClient("preempt-normal")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "preempt-s1")
            lateinit var transportRef: FakeAcpTransport
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("preempt-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            t.pushUpdate("preempt-s1", assistantMessageUpdate("warmed"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("will preempt")))))

                var seqCalled = false
                host.onAdvancePromptSeq = {
                    seqCalled = true
                    10L
                }
                host.checkPreempt = { seqCalled }

                assertEquals(RequestFinish.Deferred, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                assertEquals(1, transportRef.sentMethods.count { it == "session/prompt" })
                assertEquals(0, transportRef.sentMethods.count { it == "session/cancel" })
                assertTrue(transportRef.isOpen)
            } finally {
                registry.close()
            }
        }

        // 4b. Preemption arriving during a slow (>100ms) host.commit wakes cancelWriterJob immediately
        // after wire send entered and preserves fast-tier backoff (0ms, 100ms).
        run {
            val client = agyClient("preempt-commit-window")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "cw-s1")
            var promptCount = 0
            var promptSentAt = -1L
            var pendingPromptReq: JsonObject? = null
            val cancelTimes = mutableListOf<Long>()
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                1L to FakeAcpTransport("cw-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            promptCount++
                            if (promptCount == 1) {
                                t.pushUpdate("cw-s1", assistantMessageUpdate("warmed"))
                                t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            } else {
                                promptSentAt = testScheduler.currentTime
                                pendingPromptReq = req
                            }
                        }
                        "session/cancel" -> {
                            cancelTimes.add(testScheduler.currentTime)
                            if (cancelTimes.size == 2) {
                                t.replyOk(checkNotNull(pendingPromptReq), buildJsonObject { put("stopReason", "cancelled") })
                            }
                        }
                    }
                }
            }
            val registry = createRegistry(client, env, storage)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("cancel me")))))

                val preemptActive = AtomicBoolean(false)
                host.checkPreempt = { preemptActive.get() }
                var cancelsDuringCommit = -1
                host.onBeforeCommit = { _, commits ->
                    if (commits.any { it is Continuation.Acp }) {
                        delay(250L)
                        preemptActive.set(true)
                        host.preemptFlow.tryEmit(Unit)
                        runCurrent()
                        cancelsDuringCommit = cancelTimes.size
                    }
                }

                val finish = provider.requestLlm(host, ProviderTurn(), prefixSource())
                assertEquals(RequestFinish.Continue, finish)
                assertEquals(0, cancelsDuringCommit, "cancelWriterJob must not fire before wireSendEnteredSignal")
                assertEquals(250L, promptSentAt)
                assertEquals(
                    listOf(250L, 350L),
                    cancelTimes,
                    "Preemption during host.commit must trigger immediate cancel_1 and 100ms fast backoff for cancel_2",
                )
            } finally {
                registry.close()
            }
        }

        // 4c. Pre-send advancePromptSeq() control-version conflict preserves healthy hot bridge,
        // while real pre-send disconnect still closes it.
        run {
            val client = agyClient("advance-seq-conflict")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "seq-s1")
            lateinit var transportRef: FakeAcpTransport
            var prompts = 0
            val env = FakeEnvProvider { _, _, _, _, _, _ ->
                val transport = FakeAcpTransport("seq-t1") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            prompts++
                            t.pushUpdate("seq-s1", assistantMessageUpdate("ok-$prompts"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                transportRef = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("second")))))

                val seqConflict = RecoverableTurnInterruptionException("Controls changed before ACP dispatch.")
                host.onAdvancePromptSeq = { throw seqConflict }

                val thrown = assertFailsWith<RecoverableTurnInterruptionException> {
                    provider.requestLlm(host, ProviderTurn(), prefixSource())
                }
                assertEquals(seqConflict.message, thrown.message)
                assertEquals(1, transportRef.sentMethods.count { it == "session/prompt" })
                assertEquals(0, transportRef.sentMethods.count { it == "session/cancel" })
                assertTrue(transportRef.isOpen, "advancePromptSeq conflict must preserve healthy hot bridge")
                assertEquals(0, transportRef.closedCount)
                registry.withBridgeChecked(key) { handle, _, _ -> assertTrue(handle.isAttached) }

                // Next attempt reuses the exact same open bridge and delivers cleanly.
                host.onAdvancePromptSeq = null
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                assertEquals(1, env.openCount.get())
                assertEquals(2, transportRef.sentMethods.count { it == "session/prompt" })
            } finally {
                registry.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 5: Post-send write failure / write timeout and watermark reconciliation
    // -------------------------------------------------------------------------

    @Test
    fun postSendWriteFailureAndTimeoutCloseBridgeUrgentlyAndReconcileWatermark() = runTest {
        // 5a. Post-onSendEntered sendTransportLine failure closes urgently, keeps committed cursor,
        // and recovery turn does not blindly resend the original prompt text.
        run {
            val client = agyClient("write-fail-reconcile")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "wf-s1")
            var firstHarness: MemoryRemoteTransportHarness? = null
            val secondPrompts = mutableListOf<List<String>>()
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                if (attempt == 1) {
                    val h = MemoryRemoteTransportHarness("wf-t1") { req, harness ->
                        when (req.stringField("method")) {
                            "initialize" -> harness.replyOk(req, agyInitializeResult())
                            "session/resume" -> harness.replyOk(
                                req,
                                buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                            )
                            "session/prompt" -> throw IOException("broken pipe")
                        }
                    }
                    firstHarness = h
                    1L to h.transport
                } else {
                    1L to FakeAcpTransport("wf-t2") { req, t ->
                        when (req.stringField("method")) {
                            "initialize" -> t.replyOk(req, agyInitializeResult())
                            "session/resume" -> t.replyOk(
                                req,
                                buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                            )
                            "session/prompt" -> {
                                secondPrompts.add(promptTexts(req))
                                t.pushUpdate("wf-s1", assistantMessageUpdate("recovered"))
                                t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            }
                        }
                    }
                }
            }
            val registry = createRegistry(client, env, storage)
            val key = AcpBridgeKey(defaultAgentId, defaultCwd, client.id)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                val frontierBefore = storage.currentMainTrackFrontier()
                val thrown = assertFailsWith<RecoverableTurnInterruptionException> {
                    provider.requestLlm(host, ProviderTurn(), prefixSource())
                }
                assertEquals("Could not write ACP prompt.", thrown.message)
                assertTrue(
                    generateSequence<Throwable>(thrown) { it.cause }
                        .any { it is IOException && it.message == "broken pipe" },
                    "Expected IOException('broken pipe') in cause chain, got: $thrown (cause=${thrown.cause})",
                )

                val closeCause = assertNotNull(checkNotNull(firstHarness).transport.closed.await())
                assertEquals(AcpBridgeCloseCause.LostOwner, closeCause)
                assertTrue(closeCause.urgentClose)
                registry.withBridgeChecked(key) { handle, _, _ -> assertFalse(handle.isAttached) }

                // Cursor was committed before sendLine and must NOT be rolled back.
                val afterFailureFrontier = storage.currentMainTrackFrontier()
                val cursorAfterFailure = storage.activeAcpContinuationWithIndex(
                    latestSettings(storage, afterFailureFrontier),
                    afterFailureFrontier,
                )?.cursor
                assertEquals(frontierBefore.mainTrackIndex, cursorAfterFailure?.lastDispatchedCommitIndex)

                // Recovery turn reads (w, h] = empty and sends recovery continuation prompt without resending "follow up".
                val recovered = provider.requestLlm(
                    host,
                    ProviderTurn(resumeReason = ResumeReason.Recovery),
                    prefixSource(),
                )
                assertEquals(RequestFinish.Finish, recovered)
                assertEquals(2, env.openCount.get())
                val recoveredTexts = secondPrompts.single()
                assertTrue(recoveredTexts.any { AcpRecoveryContinuationPrompt in it })
                assertFalse(recoveredTexts.any { "follow up" in it })
            } finally {
                registry.close()
            }
        }

        // 5b. Post-onSendEntered 30s write timeout closes urgently, keeps committed cursor,
        // and recovery turn reconciles without resending original user text.
        run {
            val client = agyClient("write-timeout-reconcile")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "wt-s1")
            var firstHarness: MemoryRemoteTransportHarness? = null
            val secondPrompts = mutableListOf<List<String>>()
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                if (attempt == 1) {
                    val h = MemoryRemoteTransportHarness("wt-t1") { req, harness ->
                        when (req.stringField("method")) {
                            "initialize" -> harness.replyOk(req, agyInitializeResult())
                            "session/resume" -> harness.replyOk(
                                req,
                                buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                            )
                            "session/prompt" -> awaitCancellation()
                        }
                    }
                    firstHarness = h
                    1L to h.transport
                } else {
                    1L to FakeAcpTransport("wt-t2") { req, t ->
                        when (req.stringField("method")) {
                            "initialize" -> t.replyOk(req, agyInitializeResult())
                            "session/resume" -> t.replyOk(
                                req,
                                buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                            )
                            "session/prompt" -> {
                                secondPrompts.add(promptTexts(req))
                                t.pushUpdate("wt-s1", assistantMessageUpdate("timeout-recovered"))
                                t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                            }
                        }
                    }
                }
            }
            val registry = createRegistry(client, env, storage)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)
                val frontierBefore = storage.currentMainTrackFrontier()
                val start = testScheduler.currentTime
                val thrown = assertFailsWith<RecoverableTurnInterruptionException> {
                    provider.requestLlm(host, ProviderTurn(), prefixSource())
                }
                assertEquals(30_000L, testScheduler.currentTime - start)
                assertEquals("Could not write ACP prompt.", thrown.message)
                val closeCause = assertNotNull(checkNotNull(firstHarness).transport.closed.await())
                assertEquals(AcpBridgeCloseCause.LostOwner, closeCause)
                assertTrue(closeCause.urgentClose)

                val afterTimeoutFrontier = storage.currentMainTrackFrontier()
                val cursorAfterTimeout = storage.activeAcpContinuationWithIndex(
                    latestSettings(storage, afterTimeoutFrontier),
                    afterTimeoutFrontier,
                )?.cursor
                assertEquals(frontierBefore.mainTrackIndex, cursorAfterTimeout?.lastDispatchedCommitIndex)

                val recovered = provider.requestLlm(
                    host,
                    ProviderTurn(resumeReason = ResumeReason.Recovery),
                    prefixSource(),
                )
                assertEquals(RequestFinish.Finish, recovered)
                val recoveredTexts = secondPrompts.single()
                assertTrue(recoveredTexts.any { AcpRecoveryContinuationPrompt in it })
                assertFalse(recoveredTexts.any { "follow up" in it })
            } finally {
                registry.close()
            }
        }

        // 5c. When cursor watermark was NOT advanced (pre-send drift + pre-send disconnect),
        // subsequent turn re-reads (w, h] and delivers all queued inputs exactly once.
        run {
            val client = agyClient("unadvanced-watermark")
            val (storage, host) = createStorageWithUserTurn(client.id, existingExternalSessionId = "uw-s1")
            host.append(listOf(StableUserMessage(listOf(ContentItem.InputText("second queued input")))))
            val deliveredPrompts = mutableListOf<List<String>>()
            var firstTransport: FakeAcpTransport? = null
            var secondTransport: FakeAcpTransport? = null
            val env = FakeEnvProvider { attempt, _, _, _, _, _ ->
                val transport = FakeAcpTransport("uw-t-$attempt") { req, t ->
                    when (req.stringField("method")) {
                        "initialize" -> t.replyOk(req, agyInitializeResult())
                        "session/resume" -> t.replyOk(
                            req,
                            buildJsonObject { put("configOptions", agyConfigOptionsJson()) },
                        )
                        "session/prompt" -> {
                            deliveredPrompts.add(promptTexts(req))
                            t.pushUpdate("uw-s1", assistantMessageUpdate("all-delivered"))
                            t.replyOk(req, buildJsonObject { put("stopReason", "end_turn") })
                        }
                    }
                }
                if (attempt == 1) firstTransport = transport
                if (attempt == 2) secondTransport = transport
                1L to transport
            }
            val registry = createRegistry(client, env, storage)
            try {
                val provider = AcpLlmProvider(defaultAgentId, registry)

                // Attempt 1: same-clock frontier drift before commit -> Deferred, watermark remains 1.
                host.onBeforeCommit = { expected, commits ->
                    if (commits.any { it is Continuation.Acp }) {
                        advanceMainTrackWithSettingsDrift(storage, expected, "pre-send-1")
                    }
                }
                assertEquals(RequestFinish.Deferred, provider.requestLlm(host, ProviderTurn(), prefixSource()))
                assertTrue(deliveredPrompts.isEmpty())
                assertEquals(
                    1L,
                    storage.activeAcpContinuationWithIndex(
                        latestSettings(storage, storage.currentMainTrackFrontier()),
                        storage.currentMainTrackFrontier(),
                    )?.cursor?.lastDispatchedCommitIndex,
                )

                // Attempt 2: real pre-send disconnect before commit -> closes bridge, watermark still 1.
                host.onBeforeCommit = null
                checkNotNull(firstTransport).closeEof()
                runCurrent()
                var disconnectOnce = true
                host.onAdvancePromptSeq = {
                    if (disconnectOnce) {
                        disconnectOnce = false
                        throw AcpPromptNotAttemptedException("ACP transport closed before sending prompt")
                    }
                    2L
                }
                assertFailsWith<RecoverableTurnInterruptionException> {
                    provider.requestLlm(host, ProviderTurn(), prefixSource())
                }
                assertFalse(
                    checkNotNull(secondTransport).isOpen,
                    "Real pre-send transport disconnect must still close the attachment",
                )
                assertTrue(deliveredPrompts.isEmpty())
                assertEquals(
                    1L,
                    storage.activeAcpContinuationWithIndex(
                        latestSettings(storage, storage.currentMainTrackFrontier()),
                        storage.currentMainTrackFrontier(),
                    )?.cursor?.lastDispatchedCommitIndex,
                )

                // Attempt 3: clean recovery re-reads (1, h] and delivers both queued inputs exactly once.
                val expectedWatermark = storage.currentMainTrackFrontier().mainTrackIndex
                assertEquals(
                    RequestFinish.Finish,
                    provider.requestLlm(host, ProviderTurn(resumeReason = ResumeReason.Recovery), prefixSource()),
                )
                val delivered = deliveredPrompts.single()
                assertEquals(1, delivered.count { it == "follow up" })
                assertEquals(1, delivered.count { it == "second queued input" })
                assertFalse(delivered.any { AcpRecoveryContinuationPrompt in it })
                assertEquals(
                    expectedWatermark,
                    storage.activeAcpContinuationWithIndex(
                        latestSettings(storage, storage.currentMainTrackFrontier()),
                        storage.currentMainTrackFrontier(),
                    )?.cursor?.lastDispatchedCommitIndex,
                )
            } finally {
                registry.close()
            }
        }
    }

    private fun transportRefOrNullCount(transport: FakeAcpTransport?): Int =
        transport?.sentMethods?.count { it == "session/prompt" } ?: 0
}
