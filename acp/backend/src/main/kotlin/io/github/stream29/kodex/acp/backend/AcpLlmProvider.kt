@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.agentstate.contract.ProviderCompaction
import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.impl.observeTurnWork
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

private val AcpProviderLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private const val MaxNormalizedAskCalls = 256
public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; please continue your previous task."

/** ACP execution and live configuration for one resident Agent. */
public class AcpLlmProvider(
    scope: CoroutineScope,
    agentId: AgentId?,
    private val configService: AcpClientConfigService,
    envProvider: AcpEnvironmentBridgeProvider,
    injectKodexSystemPrompt: Boolean = true,
    private val onAutoTitleUpdate: suspend (String) -> Unit = {},
    loadAgentPath: suspend () -> List<Int> = { listOfNotNull(agentId?.value) },
) : AgentLlmProvider {
    private val handle = AcpBridgeHandle(
        scope = scope,
        agentId = agentId,
        configService = configService,
        envProvider = envProvider,
        injectKodexSystemPrompt = injectKodexSystemPrompt,
        loadAgentPath = loadAgentPath,
    )
    private val normalizedAskCalls = linkedSetOf<String>()
    private var normalizedAskSessionId: String? = null

    override val switchCodec: SwitchCodec get() = AcpSwitchCodec

    override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
        host.requireActiveTurn()
        handle.ensureEnvironmentOnline(resolveClient(settings))
    }

    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish {
        val inputs = formatSteerAsPromptParts(turn.inputs)
        if (turn.inputs.isNotEmpty() && inputs.isEmpty()) return RequestFinish.Finish

        return host.withStreamingTurn(allowEmpty = true) {
            val runner = settings.acpRunner
            val client = resolveClient(settings)
            host.requireActiveTurn()
            val original = attach(settings, client)
            val rebuilt = original == AcpAttachResult.ExternalMissing
            val attached = if (rebuilt) {
                AcpProviderLogger.info { "ACP session ${runner.externalSessionId} is missing; rebuilding from history." }
                host.requireActiveTurn()
                handle.ensureAttached(client, settings.cwd.path, null, runner.providerConfig.configOverrides)
            } else {
                original
            }
            val parts = buildList {
                if (attached is AcpAttachResult.Created) {
                    val seedIndex = if (turn.inputs.isEmpty()) snapshotIndex else turn.beforeInputsIndex
                    if (seedIndex >= 0) {
                        addAll(AcpSwitchCodec.seedParts(host.storage.activeMessageWindowAt(seedIndex)))
                    }
                }
                if (turn.inputs.isEmpty() && runner.externalSessionId != null) {
                    add(AcpPromptPart.Text(AcpRecoveryContinuationPrompt))
                }
                addAll(inputs)
            }
            if (parts.isEmpty()) return@withStreamingTurn RequestFinish.Finish
            if (attached is AcpAttachResult.Created || normalizedAskSessionId != attached.externalSessionId) {
                normalizedAskSessionId = attached.externalSessionId
                normalizedAskCalls.clear()
            }

            observeTurnWork {
                executeStreamingPrompt(host, this, client, attached.externalSessionId, parts) {
                    if (runner.externalSessionId != attached.externalSessionId || rebuilt) {
                        updateSettingsInFlight { current ->
                            current.copy(
                                windowNumber = current.windowNumber + if (rebuilt) 1 else 0,
                                runner = current.acpRunner.copy(externalSessionId = attached.externalSessionId),
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeStreamingPrompt(
        host: ProviderHost,
        turnScope: StreamingTurnScope,
        clientConfig: AcpClientConfig,
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        persistAttachment: suspend () -> Unit,
    ): RequestFinish {
        val isAgy = isAgyCommand(clientConfig.command)
        val turnMutex = Mutex()
        val thoughtBuf = StringBuilder()
        val messageBuf = StringBuilder()
        val toolCallJson = linkedMapOf<String, JsonObject>()
        val activePendingTools = linkedMapOf<String, PendingAcpToolCall>()
        var latestUsage: AcpContextUsage? = null
        var activeStreamKind: AgentStreamKind? = null
        var activeStreamFlow: MutableSharedFlow<AgentStreamEvent>? = null
        var acceptingUpdates = true

        fun ensureStream(kind: AgentStreamKind): MutableSharedFlow<AgentStreamEvent> {
            val existing = activeStreamFlow
            if (activeStreamKind == kind && existing != null) return existing
            val next = turnScope.startOutput(kind)
            activeStreamKind = kind
            activeStreamFlow = next
            when (kind) {
                AgentStreamKind.Message -> next.tryEmit(AgentStreamEvent.MessageStarted("assistant"))
                AgentStreamKind.Reasoning -> next.tryEmit(AgentStreamEvent.ReasoningStarted())
                else -> Unit
            }
            return next
        }

        suspend fun flushBuffers(finalMessage: Boolean) {
            val commits = mutableListOf<AgentCommit>()
            if (thoughtBuf.isNotEmpty()) {
                commits += StableReasoning(
                    item = ResponseItem.Reasoning(
                        summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = thoughtBuf.toString())),
                    ),
                )
            }
            if (messageBuf.isNotEmpty()) {
                commits += StableAssistantMessage(
                    phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary,
                    content = listOf(ContentItem.OutputText(text = messageBuf.toString())),
                )
            }
            if (activeStreamFlow != null) {
                activeStreamKind = null
                activeStreamFlow = null
                turnScope.finishOutput()
            }
            if (commits.isNotEmpty()) {
                turnScope.commitInFlight(commits)
                thoughtBuf.clear()
                messageBuf.clear()
            }
        }

        fun pendingCleanup(message: String): List<AgentCommit> =
            if (activePendingTools.isEmpty()) emptyList()
            else activePendingTools.values.map { it.toFailedStableToolCall(message) } + UnstableSnapshot(emptyList())

        suspend fun cleanupFailedPrompt(failure: Throwable, abort: StableTurnAborted?) {
            withContext(NonCancellable) {
                turnMutex.withLock {
                    acceptingUpdates = false
                    runCatching { flushBuffers(finalMessage = false) }.exceptionOrNull()
                        ?.takeUnless { it === failure }?.let(failure::addSuppressed)
                    val cleanup = pendingCleanup("ACP prompt interrupted") + listOfNotNull(abort)
                    if (cleanup.isNotEmpty()) {
                        runCatching { turnScope.commitInFlight(cleanup) }.exceptionOrNull()
                            ?.takeUnless { it === failure }?.let(failure::addSuppressed)
                    }
                }
            }
        }

        handle.setUpdateHandler { update ->
            turnMutex.withLock {
                if (acceptingUpdates) {
                    applyBridgeUpdate(
                        host = host,
                        turnScope = turnScope,
                        clientConfig = clientConfig,
                        isAgy = isAgy,
                        update = update,
                        thoughtBuf = thoughtBuf,
                        messageBuf = messageBuf,
                        toolCallJson = toolCallJson,
                        activePendingTools = activePendingTools,
                        ensureStream = ::ensureStream,
                        flushBuffers = { flushBuffers(finalMessage = false) },
                        onUsage = { latestUsage = it },
                    )
                }
            }
        }

        try {
            var steerCancelArmed = false
            val result = handle.prompt(
                externalSessionId,
                parts,
                steerChanges = host.observeLeadingSteer(),
                beforePrompt = {
                    host.requireActiveTurn()
                    persistAttachment()
                    host.requireActiveTurn()
                },
            ) {
                host.requireActiveTurn()
                host.hasValidLeadingSteer().also { steerCancelArmed = it }
            }
            // The handle drains its cancel observer before returning. Natural completion can
            // win that race; only a cancelled reply from an armed steer is a handoff.
            val stopReason = result.stopReason
            val preempted = steerCancelArmed && stopReason == "cancelled"
            return turnMutex.withLock {
                acceptingUpdates = false
                val healed = pendingCleanup("tool call did not complete before turn ended")
                if (healed.isNotEmpty()) {
                    flushBuffers(finalMessage = false)
                    turnScope.commitInFlight(healed)
                    activePendingTools.clear()
                }

                val hasFinalText = messageBuf.isNotEmpty()
                flushBuffers(finalMessage = stopReason != "cancelled")

                val aborted = when {
                    preempted -> null
                    stopReason == "cancelled" -> StableTurnAborted(
                        reason = TurnAbortReason.Cancelled,
                        message = "ACP turn cancelled.",
                        rawStopReason = stopReason,
                    )
                    !hasFinalText -> StableTurnAborted(
                        reason = TurnAbortReason.NonMessageStop,
                        message = "ACP turn stopped with reason: $stopReason",
                        rawStopReason = stopReason,
                    )
                    else -> null
                }

                val usage = latestUsage ?: result.usage
                val meta = promptMetadata(host, result, usage, isAgy && aborted == null)
                val trailing = listOfNotNull(meta, aborted)
                if (trailing.isNotEmpty()) turnScope.commitInFlight(trailing)
                if (preempted) RequestFinish.Continue else RequestFinish.Finish
            }
        } catch (cancelled: CancellationException) {
            // The runtime owns terminal Stop; shutdown instead releases the lease for recovery.
            cleanupFailedPrompt(cancelled, abort = null)
            throw cancelled
        } catch (failure: Throwable) {
            val disconnected = !handle.isAttached ||
                failure is RecoverableTurnInterruptionException ||
                AcpBridgeHandle.isDisconnectError(failure)
            cleanupFailedPrompt(
                failure,
                abort = if (disconnected) null else StableTurnAborted(
                    reason = TurnAbortReason.Failed,
                    message = failure.message ?: "ACP turn failed.",
                ),
            )
            if (disconnected) {
                withContext(NonCancellable) { handle.closeBridge() }
                if (failure !is RecoverableTurnInterruptionException) {
                    throw RecoverableTurnInterruptionException(failure.message ?: "ACP bridge disconnected.", failure)
                }
            }
            throw failure
        } finally {
            handle.setUpdateHandler(null)
        }
    }

    private suspend fun promptMetadata(
        host: ProviderHost,
        result: AcpV1PromptResult,
        usage: AcpContextUsage?,
        measureAgyResponse: Boolean,
    ): LlmRequestMeta? {
        // agy reports per-prompt outputTokens including thoughtTokens, not context-window usage.
        val output = result.outputTokens
        val elapsed = result.elapsedNanoseconds
        if (measureAgyResponse && result.stopReason == "end_turn" && output != null && elapsed != null) {
            val previous = if (usage == null) host.storage.getLlmRequestMetaAtOrNull(host.storage.latestIndex()) else null
            val context = usage?.used ?: previous?.totalTokens
            if (context != null) {
                return LlmRequestMeta.Response(
                    totalTokens = context,
                    elapsedNanoseconds = elapsed,
                    outputTokens = output,
                    contextWindowTokens = usage?.normalizedContextWindowTokens() ?: previous?.contextWindowTokens,
                    timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
                )
            }
        }
        return usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) }
    }

    private suspend fun applyBridgeUpdate(
        host: ProviderHost,
        turnScope: StreamingTurnScope,
        clientConfig: AcpClientConfig,
        isAgy: Boolean,
        update: AcpV1SessionUpdate,
        thoughtBuf: StringBuilder,
        messageBuf: StringBuilder,
        toolCallJson: LinkedHashMap<String, JsonObject>,
        activePendingTools: LinkedHashMap<String, PendingAcpToolCall>,
        ensureStream: (AgentStreamKind) -> MutableSharedFlow<AgentStreamEvent>,
        flushBuffers: suspend () -> Unit,
        onUsage: (AcpContextUsage) -> Unit,
    ) {
        val obj = update.updateObject
        when (update.updateType) {
            "agent_thought_chunk" -> {
                val text = (obj["content"] as? JsonObject)?.stringField("text")?.takeIf { it.isNotEmpty() } ?: return
                if (messageBuf.isNotEmpty()) flushBuffers()
                thoughtBuf.append(text)
                ensureStream(AgentStreamKind.Reasoning).emit(AgentStreamEvent.ReasoningDelta(delta = text))
            }

            "agent_message_chunk" -> {
                val text = (obj["content"] as? JsonObject)?.stringField("text")?.takeIf { it.isNotEmpty() } ?: return
                if (thoughtBuf.isNotEmpty()) flushBuffers()
                messageBuf.append(text)
                ensureStream(AgentStreamKind.Message).emit(AgentStreamEvent.TextDelta(delta = text))
            }

            "tool_call", "tool_call_update" -> {
                val callId = obj.stringField("toolCallId") ?: return
                if (callId in normalizedAskCalls) return
                flushBuffers()
                val merged = JsonObject(toolCallJson[callId].orEmpty() + obj)
                toolCallJson[callId] = merged
                val name = merged.stringField("name")
                val status = merged.stringField("status") ?: "pending"

                if (name == "ask_question" && status == "pending") {
                    val args = merged.toNativeAskArgs()
                    if (args != null) {
                        host.createAskUser(args, AskUserDeliveryMode.SteerTurn)
                        normalizedAskCalls.add(callId)
                        if (normalizedAskCalls.size > MaxNormalizedAskCalls) {
                            normalizedAskCalls.remove(normalizedAskCalls.first())
                        }
                        toolCallJson.remove(callId)
                        if (activePendingTools.remove(callId) != null) {
                            turnScope.commitInFlight(listOf(UnstableSnapshot(activePendingTools.values.toList())))
                        }
                        return
                    }
                }

                val nativeAskCompletion = name == "ask_question" && status == "completed" && merged.toNativeAskArgs() != null
                if (nativeAskCompletion) {
                    toolCallJson.remove(callId)
                    if (activePendingTools.remove(callId) != null) {
                        turnScope.commitInFlight(listOf(UnstableSnapshot(activePendingTools.values.toList())))
                    }
                    return
                }

                val title = merged.stringField("title") ?: name ?: callId
                val kind = merged.stringField("kind")
                val summary = merged.stringField("inputSummary")
                val rawInput = merged["rawInput"] ?: merged["args"]
                val rawOutput = merged["rawOutput"] ?: merged["result"] ?: merged["content"]

                if (status == "completed" || status == "failed") {
                    toolCallJson.remove(callId)
                    activePendingTools.remove(callId)
                    val stable = StableAcpToolCall(
                        toolCallId = callId,
                        title = title,
                        kind = kind,
                        status = status,
                        summary = summary,
                        rawInput = rawInput,
                        rawOutput = rawOutput,
                    )
                    turnScope.commitInFlight(listOf(stable, UnstableSnapshot(activePendingTools.values.toList())))
                } else if (status in ActiveToolStatuses) {
                    activePendingTools[callId] = PendingAcpToolCall(
                        toolCallId = callId,
                        title = title,
                        kind = kind,
                        status = status,
                        summary = summary,
                        rawInput = rawInput,
                        rawOutput = rawOutput,
                    )
                    turnScope.commitInFlight(listOf(UnstableSnapshot(activePendingTools.values.toList())))
                }
            }

            "plan" -> {
                flushBuffers()
                val planArgs = obj.toUpdatePlanArgs() ?: return
                turnScope.commitInFlight(listOf(StableAcpPlanUpdate(planArgs)))
                turnScope.updateSettingsInFlight { current -> current.copy(plan = planArgs) }
            }

            "usage_update" -> {
                val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                onUsage(AcpContextUsage(used = used, size = size))
            }

            "config_option_update" -> {
                val opts = filterVisibleAcpConfigOptions(
                    AcpV1Bridge.parseConfigOptions(obj["configOptions"] as? JsonArray),
                    isAgy,
                )
                if (opts.isNotEmpty()) {
                    handle.updateLiveConfigOptions(opts)
                    runCatching { configService.cacheClientConfigOptions(clientConfig, opts) }
                    turnScope.updateSettingsInFlight { current ->
                        val runner = current.runner as? AgentRunnerSettings.Acp ?: return@updateSettingsInFlight current
                        val updatedOverrides = runner.providerConfig.configOverrides.toMutableMap()
                        for (opt in opts) {
                            if (opt.currentValue.isNotBlank()) {
                                updatedOverrides[opt.id] = opt.currentValue
                            }
                        }
                        if (updatedOverrides == runner.providerConfig.configOverrides) current
                        else current.copy(runner = runner.copy(providerConfig = runner.providerConfig.copy(configOverrides = updatedOverrides)))
                    }
                }
            }

            "session_info_update" -> {
                val title = obj.stringField("title")?.takeIf { it.isNotBlank() } ?: return
                runCatching { onAutoTitleUpdate(title) }
            }
        }
    }

    override fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean = false

    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        var retainedCursor = false
        try {
            val index = host.withCompactingTurn { snapshotIndex, settings ->
                host.requireActiveTurn()
                val attached = attach(settings, resolveClient(settings))
                val window = host.storage.activeMessageWindowAt(snapshotIndex)
                val checkpoint = AcpSwitchCodec.summaryCheckpoint(
                    window,
                    host.storage.buildCompactionRetainedItems(snapshotIndex),
                )

                // A fresh session has no remote history to compact. Keep the checkpoint as
                // the next prompt's seed instead of recording an empty session as current.
                if ((attached is AcpAttachResult.Reused || attached is AcpAttachResult.Resumed) &&
                    handle.supportsNativeCompact
                ) {
                    host.requireActiveTurn()
                    val result = handle.compactNative(attached.externalSessionId)
                    check(result.stopReason == "end_turn") { "ACP /compact stopped with reason: ${result.stopReason}" }
                    val usage = result.usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) }
                    retainedCursor = true
                    ProviderCompaction(
                        checkpoint = checkpoint,
                        continuation = ProviderContinuation.Acp(attached.externalSessionId),
                        usage = usage ?: LlmRequestMeta.Compaction(),
                    )
                } else {
                    ProviderCompaction(checkpoint)
                }
            }
            if (!retainedCursor) handle.closeBridge()
            return index
        } catch (failure: Throwable) {
            // A cancelled/failed native RPC may still be running remotely. Do not reuse the
            // transport; the durable continuation remains available for the next attachment.
            withContext(NonCancellable) { handle.closeBridge() }
            if (failure !is CancellationException && AcpBridgeHandle.isDisconnectError(failure)) {
                throw RecoverableTurnInterruptionException("ACP disconnected during compaction.", failure)
            }
            throw failure
        }
    }

    override fun observeConfigOptions(): Flow<List<AcpConfigOption>> = handle.liveConfigOptions

    override suspend fun setConfigOption(
        host: ProviderHost,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        host.requireActiveTurn()
        val frontier = host.storage.currentFrontier()
        val settings = host.storage.getSettingsAt(frontier.latestIndex)
        val runner = settings.acpRunner
        val (resolvedExternalId, options) = handle.setConfigOption(
            clientConfig = resolveClient(settings),
            cwd = settings.cwd.path,
            externalSessionId = runner.externalSessionId,
            configOverrides = runner.providerConfig.configOverrides,
            configId = configId,
            value = value,
            beforeWrite = { host.requireActiveTurn() },
            commitEffect = {},
        )
        val confirmedValue = options.firstOrNull { it.id == configId }?.currentValue ?: value
        // Live configuration may create an empty external session. Do not advertise it
        // as a continuation if the next prompt still needs to seed historical context.
        val needsSeed = resolvedExternalId != runner.externalSessionId &&
            host.storage.getLastCommitsIn(0..frontier.latestIndex, AgentCommitType.CleanEventTypes, limit = 1).isNotEmpty()
        val nextSettings = settings.copy(
            runner = runner.copy(
                providerConfig = runner.providerConfig.copy(
                    configOverrides = runner.providerConfig.configOverrides + (configId to confirmedValue),
                ),
                externalSessionId = resolvedExternalId.takeUnless { needsSeed },
            ),
        )
        host.commit(frontier, if (nextSettings == settings) emptyList() else listOf(nextSettings))
        return options
    }

    override suspend fun close() {
        handle.closeBridge()
    }

    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        handle.onEnvironmentDisconnected(environmentId, generation)
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("ACP tools run on the remote client and cannot be completed by the host.")

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val frontier = host.storage.currentFrontier()
        if (frontier.latestIndex < 0) return frontier.latestIndex
        val pending = host.storage.getUnstableAtOrNull(frontier.latestIndex).orEmpty()
        val remoteCalls = pending.filterIsInstance<PendingAcpToolCall>()
        if (remoteCalls.isEmpty()) return frontier.latestIndex
        return host.commit(
            frontier,
            remoteCalls.map { it.toFailedStableToolCall(message) } +
                UnstableSnapshot(pending.filterNot { it is PendingAcpToolCall }),
        ).also(onCommitted)
    }

    private suspend fun attach(settings: KodexAgentSettings, client: AcpClientConfig): AcpAttachResult =
        handle.ensureAttached(
            client,
            settings.cwd.path,
            settings.acpRunner.externalSessionId,
            settings.acpRunner.providerConfig.configOverrides,
        )

    private suspend fun resolveClient(settings: KodexAgentSettings): AcpClientConfig {
        val clientConfigId = settings.acpRunner.providerConfig.clientConfigId
        val client = configService.getClientConfig(clientConfigId) ?: throw AcpClientUnavailableException(clientConfigId)
        require(client.environmentId == settings.cwd.environmentId) {
            "ACP client '$clientConfigId' is not bound to environment '${settings.cwd.environmentId}'."
        }
        return client
    }

    private val KodexAgentSettings.acpRunner: AgentRunnerSettings.Acp
        get() = runner as? AgentRunnerSettings.Acp ?: error("ACP provider requires an ACP runner.")
}

internal fun formatSteerAsPromptParts(events: List<AgentCommit.Steerable>): List<AcpPromptPart> =
    buildList {
        for (event in events) {
            when (event) {
                is StableUserMessage -> {
                    for (item in event.content) {
                        when (item) {
                            is ContentItem.InputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                            is ContentItem.OutputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                            is ContentItem.InputImage -> {
                                parseDataUrl(item.imageUrl)?.let { (mime, b64) -> add(AcpPromptPart.Image(mime, b64)) }
                            }
                        }
                    }
                }
                is StableAskUserEvent -> {
                    val answersText = event.response.answers.entries.joinToString("\n") { (qid, ans) ->
                        "- $qid: ${ans.answers.joinToString(", ")}"
                    }
                    add(AcpPromptPart.Text("[User answered ask #${event.askId.value}]\n$answersText"))
                }
                is StableScheduleEvent -> {
                    add(AcpPromptPart.Text("[Scheduled event #${event.scheduleId}]\n${event.description}"))
                }
                is StableSubagentCompletedEvent -> {
                    add(AcpPromptPart.Text("[${event.notice}]"))
                }
                is StableTerminalExitedEvent -> {
                    add(
                        AcpPromptPart.Text(
                            "[Terminal #${event.sessionId} (${event.name}) exited with code ${event.exitCode}]",
                        ),
                    )
                }
                is StableAgentMessage -> {
                    val text = event.content.filterIsInstance<io.github.stream29.kodex.openai.AgentMessageInputContent.InputText>()
                        .joinToString("\n") { it.text }
                    if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
                }
                is StableAssistantMessage -> {
                    val text = event.content.filterIsInstance<ContentItem.OutputText>().joinToString("\n") { it.text }
                    if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
                }
                is StableDeveloperMessage -> {
                    val text = event.content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
                    if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
                }
            }
        }
    }

private fun parseDataUrl(url: String): Pair<String, String>? {
    if (!url.startsWith("data:")) return null
    val comma = url.indexOf(',')
    if (comma <= 5) return null
    val header = url.substring(5, comma)
    if (!header.endsWith(";base64")) return null
    val mime = header.removeSuffix(";base64").ifBlank { "image/png" }
    val data = url.substring(comma + 1)
    return mime to data
}

private fun JsonObject.stringField(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.booleanField(name: String): Boolean =
    (get(name) as? JsonPrimitive)?.booleanOrNull == true

internal fun JsonObject.toNativeAskArgs(): RequestUserInputArgs? {
    val questions = sequenceOf(get("args"), get("rawInput"))
        .mapNotNull { (it as? JsonObject)?.get("questions") as? JsonArray }
        .firstOrNull { it.isNotEmpty() } ?: return null
    val normalized = questions.mapIndexed { index, item ->
        val obj = item as? JsonObject ?: return null
        val question = obj.stringField("question")?.takeIf { it.isNotBlank() } ?: return null
        val options = (obj["options"] as? JsonArray)?.mapNotNull {
            when (it) {
                is JsonPrimitive -> it.takeIf { it.isString }?.content?.let { label ->
                    RequestUserInputQuestionOption(label, "")
                }
                is JsonObject -> it.stringField("label")?.let { label ->
                    RequestUserInputQuestionOption(label, it.stringField("description").orEmpty())
                }
                else -> null
            }
        }?.takeIf { it.isNotEmpty() }
        RequestUserInputQuestion(
            id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: "question-${index + 1}",
            header = obj.stringField("header").orEmpty(),
            question = question,
            isOther = true,
            isSecret = obj.booleanField("isSecret") || obj.booleanField("is_secret"),
            options = options,
            isMultiSelect = obj.booleanField("isMultiSelect") || obj.booleanField("is_multi_select"),
        )
    }
    return RequestUserInputArgs(normalized)
        .takeIf { it.questions.map { q -> q.id }.distinct().size == normalized.size }
}

internal fun JsonObject.toUpdatePlanArgs(): UpdatePlanArgs? {
    val entries = (get("entries") as? JsonArray) ?: (get("plan") as? JsonArray) ?: return null
    val items = entries.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val step = obj.stringField("content") ?: obj.stringField("step") ?: return@mapNotNull null
        val status = when (obj.stringField("status")?.lowercase()) {
            "in_progress", "inprogress", "running" -> StepStatus.InProgress
            "completed", "done" -> StepStatus.Completed
            else -> StepStatus.Pending
        }
        PlanItemArg(step = step, status = status)
    }
    return UpdatePlanArgs(
        explanation = stringField("explanation"),
        plan = items,
    )
}
