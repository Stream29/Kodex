@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstate.contract.AcpPreemptDecision
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstate.contract.AskUserWaiterCleanup
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal val testAskQuestion = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Ship", "Ship now?")))

internal fun agyCatalogJson(
    activeModel: String = "gemini-pro",
    models: List<String> = listOf("gemini-pro", "gemini-4-neon"),
    mode: String? = "accept-edits",
    thoughtLevel: String? = null,
    thoughtChoices: List<String> = emptyList(),
): String = buildJsonObject {
    put(
        "configOptions",
        buildJsonArray {
            if (mode != null) {
                add(
                    buildJsonObject {
                        put("id", "mode")
                        put("name", "Mode")
                        put("currentValue", mode)
                        put(
                            "options",
                            buildJsonArray {
                                add(buildJsonObject { put("value", "accept-edits"); put("name", "Accept Edits") })
                            },
                        )
                    },
                )
            }
            add(
                buildJsonObject {
                    put("id", "model")
                    put("name", "Model")
                    put("currentValue", activeModel)
                    put(
                        "options",
                        buildJsonArray {
                            for (model in models) {
                                add(buildJsonObject { put("value", model); put("name", model) })
                            }
                        },
                    )
                },
            )
            if (thoughtLevel != null || thoughtChoices.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("id", "thought_level")
                        put("name", "Thought Level")
                        put("currentValue", thoughtLevel.orEmpty())
                        put(
                            "options",
                            buildJsonArray {
                                for (choice in thoughtChoices) {
                                    add(buildJsonObject { put("value", choice); put("name", choice) })
                                }
                            },
                        )
                    },
                )
            }
        },
    )
}.toString()

internal val HealthyAgyConfigOptionsJson: String = agyCatalogJson()

internal fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)

internal suspend fun seededHost(externalId: String, lastDispatchedCommitIndex: Int? = 0) =
    TestHost(acpSettings()).also { it.seedContinuation(externalId, lastDispatchedCommitIndex) }

internal fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

internal fun assistant(text: String) = StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

internal fun testAcpPrefixSource(
    agentPath: List<Int> = listOf(1),
    availableShells: () -> List<String> = { emptyList() },
    onResolve: (KodexAgentSettings, Boolean) -> Unit = { _, includeWorkspaceDocs ->
        require(!includeWorkspaceDocs) { "ACP must resolve with includeWorkspaceDocs = false" }
    },
): AgentContextPrefixSource = AgentContextPrefixSource { settings, includeWorkspaceDocs ->
    onResolve(settings, includeWorkspaceDocs)
    AgentContextPrefix(
        cwd = settings.cwd.path,
        requestUserInputMode = settings.requestUserInputMode,
        agentPath = agentPath,
        availableShells = availableShells(),
    )
}

internal suspend fun request(
    provider: AcpLlmProvider,
    host: TestHost,
    turn: ProviderTurn,
    prefix: AgentContextPrefixSource = testAcpPrefixSource(),
): RequestFinish = provider.requestLlm(host, turn, prefix)

internal suspend fun compact(
    provider: AcpLlmProvider,
    host: TestHost,
    prefix: AgentContextPrefixSource = testAcpPrefixSource(),
): Int {
    host.accept()
    return provider.compact(host, prefix, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.MidTurn)
}

internal suspend fun TestScope.withProvider(
    host: TestHost,
    transport: () -> ProviderWire,
    online: () -> Boolean = { true },
    command: String = "test-acp",
    args: List<String> = emptyList(),
    generation: () -> Long = { 1L },
    idleTtl: Duration = 60.seconds,
    profileDefaults: Map<String, String> = emptyMap(),
    injectKodexSystemPrompt: Boolean = false,
    loadAgentPath: suspend (AgentId) -> List<Int> = { listOf(it.value) },
    environmentDisplayName: String = "Dev",
    clientName: String = "ACP",
    monotonicTimeMs: () -> Long = { testScheduler.currentTime },
    timeSource: TimeSource.WithComparableMarks = testTimeSource,
    onOpenTransport: (String, List<String>) -> Unit = { _, _ -> },
    beforeOpenTransport: suspend (String, List<String>) -> Unit = { _, _ -> },
    onServiceReady: (AcpClientConfigService) -> Unit = {},
    nextAttachmentGeneration: () -> Long = DefaultAttachmentGenerationSequence,
    block: suspend DefaultAcpBridgeRegistry.(AcpLlmProvider) -> Unit,
) {
    val env = object : AcpEnvironmentBridgeProvider {
        private fun descriptor() = AcpEnvironmentDescriptor("env-1", environmentDisplayName, online(), generation = generation())
        override fun listAcpEnvironments() = listOf(descriptor())
        override fun resolveEnvironmentByName(name: String) = descriptor().takeIf { it.displayName == name }
        override fun resolveEnvironmentById(environmentId: String) = descriptor().takeIf { it.environmentId == environmentId }
        override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?): Pair<Long, AcpTransport> {
            onOpenTransport(command, args)
            beforeOpenTransport(command, args)
            return generation() to transport()
        }
        override suspend fun openTransport(
            environmentId: String,
            command: String,
            args: List<String>,
            agentId: AgentId,
            invocationId: String,
        ): Pair<Long, AcpTransport> {
            onOpenTransport(command, args)
            beforeOpenTransport(command, args)
            return generation() to transport().also { it.invocationId = invocationId }
        }
    }
    val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), env)
    service.upsertClientConfig("acp", clientName, "env-1", command, args, profileDefaults)
    onServiceReady(service)
    val registry = DefaultAcpBridgeRegistry(
        backgroundScope, service, env, storageForAgent = { host.storage },
        injectKodexSystemPrompt = injectKodexSystemPrompt, loadAgentPath = loadAgentPath,
        idleTtl = idleTtl, monotonicTimeMs = monotonicTimeMs,
        nextAttachmentGeneration = nextAttachmentGeneration,
    )
    try {
        registry.block(AcpLlmProvider(AgentId(1), registry, timeSource))
    } finally {
        registry.close()
    }
}

internal class TestHost(initial: KodexAgentSettings) : ProviderHost, AskUserWaiterCleanup {
    val opened = mutableListOf<AcpPromptScope>()
    val seals = mutableListOf<Pair<AwaitId, String>?>()
    var liveWait: Pair<AwaitId, String>? = null
    var winnerRechecks = 0
    var beforePreemption: () -> Unit = {}
    var claims = 0

    override suspend fun openAcpPromptScope(
        invocationId: String, attachmentGeneration: Long, expectedEpoch: RevertClock,
    ): AcpPromptScope = AcpPromptScope(
        TurnLeaseId("test"), currentFrontier().turnClock, opened.size + 1L, invocationId, attachmentGeneration, expectedEpoch,
    ).also { opened.add(it) }

    override suspend fun evaluateAcpPreemption(
        scope: AcpPromptScope, existingWinner: Pair<AwaitId, String>?,
    ): AcpPreemptDecision {
        requireActiveTurn()
        check(scope == opened.last())
        beforePreemption()
        if (existingWinner != null) {
            winnerRechecks++
            return AcpPreemptDecision.AcpAwaitWon(existingWinner.first, existingWinner.second)
        }
        liveWait?.let {
            claims++
            liveWait = null
            return AcpPreemptDecision.AcpAwaitWon(it.first, it.second)
        }
        return super<ProviderHost>.evaluateAcpPreemption(scope, null)
    }

    override suspend fun sealAcpPromptScope(scope: AcpPromptScope, winner: Pair<AwaitId, String>?) {
        check(scope == opened.last() && seals.size + 1 == opened.size)
        seals.add(winner)
    }
    override val storage: MutableKodexAgentStorage = InMemoryKodexAgentStorage(initial, AgentId(1))
    val outputs = mutableListOf<List<AgentStreamEvent>>()
    val publishedAskCleanupHeads = mutableListOf<TimelineHead>()
    var leading: AgentCommit.Steerable? = null
    var leadingReconfigure: TurnControl.ReconfigureExecution? = null
    var leadingRevert: TurnControl.Revert? = null
    var active = true
    var leaseOwned = true
    var failInvalidate: Throwable? = null
    var failRollback: Throwable? = null
    var onInvalidate: suspend (String, String) -> Unit = { _, _ -> }
    var beforeSettlePending: suspend () -> Unit = {}
    var beforeSettingsPatch: suspend () -> Unit = {}
    var afterAppend: suspend (List<AgentCommit>, Int) -> Unit = { _, _ -> }
    private var turnFrontier: MainTrackFrontier? = null
    private val controlObservations = MutableStateFlow(0)

    fun signalSteer() { signalControl() }
    fun signalControl() { controlObservations.value++ }
    override fun observePreemptingControl() = controlObservations.map { Unit }
    override suspend fun hasValidPreemptingControl(): Boolean {
        val epoch = currentFrontier().revertClock
        leadingReconfigure?.let { return it.targetEpoch == null || it.targetEpoch == epoch }
        leadingRevert?.let { return it.targetEpoch == epoch }
        return leading != null
    }
    override suspend fun stillOwnsLease(): Boolean = leaseOwned
    override suspend fun requireActiveTurn() {
        ownedFrontier()
    }

    private suspend fun ownedFrontier(cleanup: Boolean = false): MainTrackFrontier {
        if (!cleanup) {
            currentCoroutineContext().ensureActive()
            if (!active) throw CancellationException("Runtime stopped this turn")
        }
        val expected = checkNotNull(turnFrontier)
        return currentFrontier().also {
            if (it.revertClock != expected.revertClock) throw RevertClockMismatchException(expected.revertClock, it.revertClock)
            if (it.turnClock != expected.turnClock) throw MainTrackFrontierMismatchException(expected.turnClock, null, it)
        }
    }

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        requireActiveTurn()
        val events = mutableListOf<AgentStreamEvent>()
        outputs.add(events)
        return block(ProviderStreamSink {
            requireActiveTurn()
            events.add(it)
        })
    }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>, replayThrough: Int?): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, replayThrough = replayThrough)
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        pendingDrafts: List<PendingToolDraft>?,
    ): Int {
        val expected = ownedFrontier()
        val index = when {
            patchSettings != null -> {
                require(pendingDrafts == null) { "pendingDrafts cannot be combined with patchSettings." }
                beforeSettingsPatch()
                storage.patchSettingsIfAt(
                    expectedRevertClock = expected.revertClock,
                    expectedTurnClock = expected.turnClock,
                    trailingCommits = commits,
                    timestamp = Clock.System.now(),
                    transform = patchSettings,
                )
            }
            commits.isEmpty() && pendingDrafts == null -> null
            else -> storage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = null,
                commits = commits,
                pendingDrafts = pendingDrafts,
            )
        } ?: return expected.mainTrackIndex
        afterAppend(commits, index)
        return index
    }

    override suspend fun addPending(pending: PendingRecord): Int =
        ownedFrontier().let { storage.addPendingIfAt(it.revertClock, it.turnClock, pending, Clock.System.now()) }

    override suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        val expected = ownedFrontier()
        beforeSettlePending()
        return storage.settlePendingIfAt(
            expected.revertClock, expected.turnClock, pending, completed,
            trailingCommits = trailingCommits, patchSettings = patchSettings,
        )
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int =
        ownedFrontier().let { storage.replacePendingIfAt(it.revertClock, it.turnClock, oldPending, newPending, Clock.System.now()) }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource?,
    ): AskUserEntry = if (source == null) {
        storage.createAskUser(questions, deliveryMode = deliveryMode)
    } else {
        storage.createAskUser(questions, Clock.System.now(), deliveryMode, ownedFrontier().revertClock, source).entry
    }

    override suspend fun cancelPendingAskUsers(reason: AskUserCancellationReason) {
        currentCoroutineContext().ensureActive()
        val expected = checkNotNull(turnFrontier)
        val actual = storage.currentMainTrackFrontier()
        if (expected.revertClock != actual.revertClock || expected.turnClock != actual.turnClock) return
        if (storage.cancelPendingAskUsers(reason).isNotEmpty()) publishedAskCleanupHeads += storage.currentHead()
    }

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean {
        failRollback?.let { throw it }
        val frontier = ownedFrontier(cleanup = true)
        if (frontier.mainTrackIndex < 0) return false
        val settings = storage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
        val activeCursor = storage.activeAcpContinuationWithIndex(settings, frontier) ?: return false
        if (activeCursor.cursor.externalSessionId != externalSessionId) return false
        val rollbackCommit: AgentCommit = if (created) {
            StableContinuationInvalid("prompt_not_attempted")
        } else {
            if (activeCursor.cursor.lastDispatchedCommitIndex != expectedNextWatermark) return false
            StableContinuation(
                activeCursor.cursor.copy(lastDispatchedCommitIndex = previousWatermark),
                frontier.revertClock.value,
            )
        }
        storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(rollbackCommit),
        )
        return true
    }

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean {
        require(reason == "cancel_unfenced") { "Unexpected ACP invalidation reason: $reason" }
        onInvalidate(externalSessionId, reason)
        failInvalidate?.let { throw it }
        val frontier = ownedFrontier(cleanup = true)
        if (frontier.mainTrackIndex < 0) return false
        val settings = storage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
        val activeCursor = storage.activeAcpContinuationWithIndex(settings, frontier) ?: return false
        if (activeCursor.cursor.externalSessionId != externalSessionId) return false
        storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(StableContinuationInvalid(reason)),
        )
        return true
    }

    suspend fun accept(vararg inputs: AgentCommit.Steerable): ProviderTurn {
        val (_, frontier) = storage.beginTurn()
        turnFrontier = frontier
        val beforeMainTrack = if (inputs.isNotEmpty()) frontier.mainTrackIndex else null
        if (inputs.isNotEmpty()) storage.commit(inputs.toList())
        return ProviderTurn(beforeInputsIndex = beforeMainTrack)
    }

    suspend fun settings() = storage.getSettingsAt(storage.latestIndex())
    suspend fun seedContinuation(id: String) = seedContinuation(id, storage.latestIndex())
    suspend fun seedContinuation(id: String, lastDispatchedCommitIndex: Int?) {
        val settings = settings()
        val config = assertIs<AgentRunnerSettings.Acp>(settings.runner).providerConfig
        storage.commit(
            listOf(
                StableContinuation(
                    ContinuationCursor.Acp(config.clientConfigId, settings.cwd, id, lastDispatchedCommitIndex),
                    storage.cacheNonce(),
                ),
            ),
        )
    }
    suspend fun bridgeKey() = settings().let {
        AcpBridgeKey(AgentId(1), it.cwd, (it.runner as AgentRunnerSettings.Acp).providerConfig.clientConfigId)
    }
    suspend fun externalId() = storage.activeAcpContinuation(settings(), currentFrontier())?.externalSessionId
    suspend fun history() = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
}

internal suspend fun MutableKodexAgentStorage.commit(commits: List<AgentCommit>): Int =
    currentMainTrackFrontier().let { commitIfAt(it.revertClock, it.turnClock, it.mainTrackIndex, commits) }

internal class ProviderWire(
    private val createdSessionId: String = "ext-created",
    private val advertiseCompact: Boolean = false,
    private val resumeMissing: Boolean = false,
    private val resumeUnsupportedFallbackToLoad: Boolean = false,
    private val resumeErrorMessage: String? = null,
    private val supportsAppend: Boolean = false,
    private val supportsAntigravityAppend: Boolean = false,
    private val openConfigValue: String? = null,
    private val openConfigOptionsJson: String? = null,
    private val closeIncomingOnClose: Boolean = true,
    private val beforeNew: () -> Unit = {},
    private val onClose: () -> Unit = {},
    private val failClose: (() -> Exception)? = null,
    private val onCancel: suspend () -> Unit = {},
    private val failPromptSendLine: (() -> Throwable)? = null,
    private val onInitialize: (suspend ProviderWire.(JsonElement, JsonObject) -> Boolean)? = null,
    private val onOpenSession: (suspend ProviderWire.(String, JsonElement, String, JsonObject) -> Boolean)? = null,
    private val onSetConfigOption: (suspend ProviderWire.(JsonElement, JsonObject) -> Unit)? = null,
    private val onPromptSendLine: (suspend ProviderWire.(JsonObject) -> Unit)? = null,
    private val onPrompt: suspend ProviderWire.(Prompt) -> Unit = {},
) : AcpTransport {
    data class Prompt(val id: JsonElement, val sid: String, val texts: List<String>)
    data class RecordedRpc(val method: String, val id: JsonElement?, val sid: String?, val params: JsonObject)

    private val incoming = Channel<String>(Channel.UNLIMITED)
    val prompts = Channel<Prompt>(Channel.UNLIMITED)
    val methods = mutableListOf<String>()
    val recordedRpcs = mutableListOf<RecordedRpc>()
    val newSessionParams = mutableListOf<JsonObject>()
    val cancellations = mutableListOf<String>()
    var invocationId: String? = null
    var closeCount: Int = 0
        private set
    override val bridgeId = "provider-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val request = parse(jsonRpcLine)
        val method = request.getValue("method").jsonPrimitive.content
        val params = request.getValue("params").jsonObject
        val sid = params["sessionId"]?.jsonPrimitive?.content ?: createdSessionId
        methods += method
        recordedRpcs += RecordedRpc(method = method, id = request["id"], sid = params["sessionId"]?.jsonPrimitive?.content, params = params)
        if (method == "session/cancel") {
            cancellations += sid
            onCancel()
            return
        }
        val id = request.getValue("id")
        when (method) {
            "session/new", "session/resume", "session/load" -> {
                if (method == "session/new") {
                    newSessionParams += params
                    beforeNew()
                }
                if (method == "session/resume" && resumeUnsupportedFallbackToLoad) {
                    return fail(id, "Method not found", code = -32601)
                }
                val customOpen = onOpenSession
                if (customOpen != null && customOpen(method, id, sid, params)) {
                    return
                }
                if (method != "session/new") {
                    if (resumeMissing) {
                        return fail(id, "Session not found")
                    } else if (resumeErrorMessage != null) {
                        return fail(id, resumeErrorMessage)
                    }
                }
                if (advertiseCompact) {
                    update(sid, """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}""")
                }
                reply(id, buildJsonObject {
                    put("sessionId", sid)
                    when {
                        openConfigOptionsJson != null -> put("configOptions", parse(openConfigOptionsJson).getValue("configOptions"))
                        openConfigValue != null -> put("configOptions", parse(
                            """{"configOptions":[{"id":"model","currentValue":"$openConfigValue","options":[]}]}""",
                        ).getValue("configOptions"))
                    }
                })
            }
            "session/prompt" -> {
                onPromptSendLine?.invoke(this, params)
                failPromptSendLine?.invoke()?.let { throw it }
                val texts = params.getValue("prompt").jsonArray.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
                val prompt = Prompt(id, sid, texts)
                prompts.send(prompt)
                onPrompt(prompt)
            }
            "session/set_config_option" -> {
                val custom = onSetConfigOption
                if (custom != null) {
                    custom(id, params)
                } else {
                    reply(id, parse(
                        """{"configOptions":[{"id":"model","type":"select","name":"Model","currentValue":"confirmed","options":[{"value":"confirmed","name":"Confirmed"}]}]}""",
                    ))
                }
            }
            "initialize" -> {
                val customInit = onInitialize
                if (customInit != null && customInit(id, params)) {
                    return
                }
                reply(
                    id,
                    when {
                        supportsAppend -> parse(
                            """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""",
                        )
                        supportsAntigravityAppend -> parse(
                            """{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}""",
                        )
                        else -> buildJsonObject {}
                    },
                )
            }
            else -> reply(id, buildJsonObject {})
        }
    }

    suspend fun answer(prompt: Prompt, text: String) {
        update(prompt.sid, buildJsonObject {
            put("sessionUpdate", "agent_message_chunk")
            put("content", buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }.toString())
        complete(prompt, "end_turn")
    }

    suspend fun complete(prompt: Prompt, stopReason: String) =
        reply(prompt.id, buildJsonObject { put("stopReason", stopReason) })

    suspend fun fail(id: JsonElement, message: String, data: JsonElement? = null, code: Int = -32000) = send(buildJsonObject {
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
            data?.let { put("data", it) }
        })
    })

    suspend fun update(sessionId: String, updateJson: String) = send(buildJsonObject {
        put("method", "session/update")
        put("params", buildJsonObject {
            put("sessionId", sessionId)
            put("update", parse(updateJson))
        })
    })

    internal suspend fun reply(id: JsonElement, result: JsonObject) = send(buildJsonObject {
        put("id", id)
        put("result", result)
    })

    private suspend fun send(message: JsonObject) = incoming.send(buildJsonObject {
        put("jsonrpc", "2.0")
        for ((key, value) in message) put(key, value)
    }.toString())

    private fun parse(text: String) = AcpContractJson.parseToJsonElement(text).jsonObject

    fun exit(failure: Throwable) {
        isOpen = false
        incoming.close(failure)
    }

    fun finishIncoming() {
        incoming.close()
    }

    override fun close() {
        isOpen = false
        closeCount++
        onClose()
        if (closeIncomingOnClose) incoming.close()
        prompts.close()
        failClose?.invoke()?.let { throw it }
    }
}
