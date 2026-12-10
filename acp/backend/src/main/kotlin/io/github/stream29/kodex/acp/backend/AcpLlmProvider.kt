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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.UUID

private val AcpProviderLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private const val MaxNormalizedAskCalls = 256
public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; please continue your previous task."

private val AgyQuotaNotice = Regex(
    """^(?:⚠\uFE0F?\s*)?(?:(?:usage|quota|rate)[ -]limit|(?:\d+[- ]hour\s+)?(?:third[- ]party\s+)?(?:usage|quota|rate)[ -]limit\s+(?:reached|exceeded))\b""",
    RegexOption.IGNORE_CASE,
)

/** Resolves the durable ACP cursor for these settings at the supplied storage frontier. */
public suspend fun KodexAgentStorage.activeAcpContinuation(
    settings: KodexAgentSettings,
    frontier: StorageFrontier,
): ContinuationCursor.Acp? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val cursor = latestActiveContinuation(frontier.epoch, frontier.latestIndex)?.cursor as? ContinuationCursor.Acp
    return cursor?.takeIf { it.clientConfigId == runner.providerConfig.clientConfigId && it.cwd == settings.cwd }
}

/** ACP execution and live configuration for one resident Agent. */
public class AcpLlmProvider(
    scope: CoroutineScope,
    private val agentId: AgentId?,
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
    ): RequestFinish = requestLlm(host, turn, turn.resumeReason ?: host.resumeReason ?: ResumeReason.RecoveryAfterDisconnect, prefix)

    /** Runtime entry point when the reason for resuming is known. Fresh inputs never add a resume prompt. */
    @Suppress("UNUSED_PARAMETER")
    public suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        resumeReason: ResumeReason,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish {
        val inputs = formatSteerAsPromptParts(turn.inputs)
        if (turn.inputs.isNotEmpty() && inputs.isEmpty()) return RequestFinish.Finish

        return host.withStreamingTurn(allowEmpty = true) {
            val client = resolveClient(settings)
            host.requireActiveTurn()
            val frontier = StorageFrontier(host.storage.cacheNonce(), snapshotIndex)
            val active = host.storage.activeAcpContinuation(settings, frontier)
            val historyIndex = if (turn.inputs.isEmpty()) snapshotIndex else turn.beforeInputsIndex
            val restored = active?.let { attach(settings, client, it.externalSessionId) }
            val attached: AcpAttachResult
            val historyInstruction: String?
            if (restored == null || restored == AcpAttachResult.ExternalMissing) {
                val hasHistory = hasHistory(host, historyIndex)
                if (restored == null && inputs.isEmpty() && !hasHistory) {
                    return@withStreamingTurn RequestFinish.Finish
                }
                if (restored == AcpAttachResult.ExternalMissing) {
                    AcpProviderLogger.info { "ACP session ${active.externalSessionId} is missing; opening a new session." }
                }
                host.requireActiveTurn()
                historyInstruction = agentId?.takeIf { hasHistory }?.let(::renderAcpHistoryReadInstruction)
                attached = attach(settings, client, null, historyInstruction)
            } else {
                historyInstruction = null
                attached = restored
            }
            val includeHistory = attached is AcpAttachResult.Created && !attached.systemPromptAppendApplied
            val parts = listOfNotNull(historyInstruction?.takeIf { includeHistory }?.let(AcpPromptPart::Text)) +
                inputs.ifEmpty { listOf(AcpPromptPart.Text(continuationPrompt(resumeReason))) }
            val continuation = StableContinuation(
                ContinuationCursor.Acp(client.id, settings.cwd, attached.externalSessionId), frontier.epoch,
            )
            if (attached is AcpAttachResult.Created || normalizedAskSessionId != attached.externalSessionId) {
                normalizedAskSessionId = attached.externalSessionId
                normalizedAskCalls.clear()
            }

            observeTurnWork {
                executeStreamingPrompt(host, this, client, continuation, parts, attached is AcpAttachResult.Created)
            }
        }
    }

    private suspend fun executeStreamingPrompt(
        host: ProviderHost,
        turnScope: StreamingTurnScope,
        clientConfig: AcpClientConfig,
        continuation: StableContinuation,
        parts: List<AcpPromptPart>,
        created: Boolean,
    ): RequestFinish {
        val cursor = continuation.cursor as ContinuationCursor.Acp
        val externalSessionId = cursor.externalSessionId
        var hasDurableBinding = !created
        val isAgy = isAgyCommand(clientConfig.command)
        val turnMutex = Mutex()
        val thoughtBuf = StringBuilder()
        val messageBuf = StringBuilder()
        val toolCallJson = linkedMapOf<String, JsonObject>()
        val activePendingTools = linkedMapOf<String, PendingRecord>()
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

        suspend fun flushBuffers(finalMessage: Boolean, trailing: List<AgentCommit> = emptyList()) {
            val commits = mutableListOf<AgentCommit>()
            if (thoughtBuf.isNotEmpty()) {
                commits += StableReasoning(
                    item = ResponseItem.Reasoning(
                        summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = thoughtBuf.toString())),
                    ),
                )
            }
            if (messageBuf.isNotEmpty()) {
                val text = messageBuf.toString()
                commits += StableAssistantMessage(
                    phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary,
                    content = listOf(ContentItem.OutputText(text = text)),
                    alertKind = "quota_limit".takeIf { isAgy && AgyQuotaNotice.containsMatchIn(text.trimStart()) },
                )
            }
            if (activeStreamFlow != null) {
                activeStreamKind = null
                activeStreamFlow = null
                turnScope.finishOutput()
            }
            if (commits.isNotEmpty() || trailing.isNotEmpty()) {
                turnScope.commitInFlight(commits + trailing)
                thoughtBuf.clear()
                messageBuf.clear()
            }
        }

        suspend fun settlePendingTools(message: String) {
            // Storage allows only one commit per family in a batch, including tool settlements.
            while (activePendingTools.isNotEmpty()) {
                val (id, pending) = activePendingTools.entries.first()
                val remaining = activePendingTools.filterKeys { it != id }.values.toList()
                turnScope.commitInFlight(listOfNotNull(pending.failAcpTool(message), UnstableSnapshot(remaining)))
                activePendingTools.remove(id)
            }
        }

        suspend fun cleanupFailedPrompt(failure: Throwable, trailing: List<AgentCommit>) {
            withContext(NonCancellable) {
                turnMutex.withLock {
                    acceptingUpdates = false
                    runCatching {
                        flushBuffers(finalMessage = false)
                        settlePendingTools("ACP prompt interrupted")
                        if (trailing.isNotEmpty()) turnScope.commitInFlight(trailing)
                    }.exceptionOrNull()
                        ?.takeUnless { it === failure }?.let(failure::addSuppressed)
                }
            }
        }

        handle.setUpdateHandler { update ->
            turnMutex.withLock {
                if (acceptingUpdates) {
                    applyBridgeUpdate(
                        host = host,
                        turnScope = turnScope,
                        update = update,
                        cursor = cursor,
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
                    turnScope.updateSettingsInFlight { it.withObservedConfig(cursor) }
                    if (created) {
                        // Record the ID while holding the same attachment fence as the prompt send.
                        turnScope.commitInFlight(listOf(continuation))
                        hasDurableBinding = true
                    }
                    host.requireActiveTurn()
                },
            ) {
                host.requireActiveTurn()
                host.hasValidLeadingSteer().also { steerCancelArmed = it }
            }
            // The handle drains its cancel observer before returning. Natural completion can
            // win that race; only a cancelled reply from an armed steer is a handoff.
            val stopReason = result.stopReason.withoutNul()
            val preempted = steerCancelArmed && stopReason == "cancelled"
            return turnMutex.withLock {
                acceptingUpdates = false
                if (activePendingTools.isNotEmpty()) {
                    flushBuffers(finalMessage = false)
                    settlePendingTools("tool call did not complete before turn ended")
                }

                val hasFinalText = messageBuf.isNotEmpty()
                turnScope.updateSettingsInFlight { it.withObservedConfig(cursor) }

                val aborted = when {
                    preempted -> null
                    stopReason == "cancelled" -> StableTurnAborted(
                        reason = TurnAbortReason.Cancelled,
                        message = "ACP turn cancelled.",
                        rawStopReason = stopReason,
                    )
                    stopReason != "end_turn" || !hasFinalText -> StableTurnAborted(
                        reason = TurnAbortReason.NonMessageStop,
                        message = "ACP turn stopped with reason: $stopReason",
                        rawStopReason = stopReason,
                    )
                    else -> null
                }

                val usage = latestUsage ?: result.usage
                val meta = promptMetadata(host, result, usage, isAgy && aborted == null)
                val trailing = listOfNotNull(meta, aborted, continuation)
                if (aborted != null) {
                    // Commentary and the abort are both Index-family records.
                    flushBuffers(finalMessage = false)
                    turnScope.commitInFlight(trailing)
                } else {
                    flushBuffers(finalMessage = stopReason == "end_turn", trailing = trailing)
                }
                if (preempted) RequestFinish.Continue else RequestFinish.Finish
            }
        } catch (cancelled: CancellationException) {
            // The runtime owns terminal Stop; shutdown instead releases the lease for recovery.
            cleanupFailedPrompt(cancelled, listOfNotNull(continuation.takeIf { hasDurableBinding }))
            throw cancelled
        } catch (failure: Throwable) {
            val disconnected = !handle.isAttached ||
                failure is RecoverableTurnInterruptionException ||
                AcpBridgeHandle.isDisconnectError(failure)
            val trailing = when {
                failure is AcpRpcException && AcpBridgeHandle.isExternalMissingError(failure) ->
                    StableContinuationInvalid(reason = "external_session_missing")
                disconnected -> continuation.takeIf { hasDurableBinding }
                else -> StableTurnAborted(
                    reason = TurnAbortReason.Failed,
                    message = failure.message?.withoutNul() ?: "ACP turn failed.",
                )
            }
            cleanupFailedPrompt(failure, listOfNotNull(trailing))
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
        update: AcpV1SessionUpdate,
        cursor: ContinuationCursor.Acp,
        thoughtBuf: StringBuilder,
        messageBuf: StringBuilder,
        toolCallJson: LinkedHashMap<String, JsonObject>,
        activePendingTools: LinkedHashMap<String, PendingRecord>,
        ensureStream: (AgentStreamKind) -> MutableSharedFlow<AgentStreamEvent>,
        flushBuffers: suspend () -> Unit,
        onUsage: (AcpContextUsage) -> Unit,
    ) {
        // Keep wire identities intact for correlation; sanitize only the payload projected to history.
        val obj = update.updateObject.withoutNul()
        when (update.updateType) {
            "agent_thought_chunk" -> {
                val text = (obj["content"] as? JsonObject)?.stringField("text")?.takeIf { it.isNotEmpty() } ?: return
                if (messageBuf.isNotEmpty()) flushBuffers()
                thoughtBuf.append(text)
                ensureStream(AgentStreamKind.Reasoning).emit(AgentStreamEvent.ReasoningDelta(delta = text))
            }

            "agent_message_chunk", "assistant_message" -> {
                val text = ((obj["content"] as? JsonObject)?.stringField("text") ?: obj.stringField("text"))
                    ?.takeIf { it.isNotEmpty() } ?: return
                if (thoughtBuf.isNotEmpty()) flushBuffers()
                messageBuf.append(text)
                ensureStream(AgentStreamKind.Message).emit(AgentStreamEvent.TextDelta(delta = text))
            }

            "tool_call", "tool_call_update" -> {
                val callId = update.updateObject.stringField("toolCallId") ?: return
                if (callId in normalizedAskCalls) return
                flushBuffers()
                val merged = JsonObject(toolCallJson[callId].orEmpty() + obj)
                toolCallJson[callId] = merged
                val name = merged.stringField("name")
                val status = merged.stringField("status") ?: "pending"

                if (name == "ask_question" && status in setOf("pending", "in_progress")) {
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
                    }
                    // Some peers announce the running call before supplying the questions.
                    // Retain its wire fields for the later update, without rendering a tool row.
                    return
                }

                val nativeAskCompletion = name == "ask_question" && status == "completed" && merged.toNativeAskArgs() != null
                if (nativeAskCompletion) {
                    toolCallJson.remove(callId)
                    if (activePendingTools.remove(callId) != null) {
                        turnScope.commitInFlight(listOf(UnstableSnapshot(activePendingTools.values.toList())))
                    }
                    return
                }

                val tool = AcpToolProjection(callId.withoutNul(), merged)
                if (status == "completed" || status == "failed") {
                    toolCallJson.remove(callId)
                    activePendingTools.remove(callId)
                    val stable = tool.completed(status)
                    turnScope.commitInFlight(listOf(stable, UnstableSnapshot(activePendingTools.values.toList())))
                    if (stable is StablePlanUpdate && stable.result == StablePlanUpdateResult.Success) {
                        turnScope.updateSettingsInFlight { it.copy(plan = stable.arguments) }
                    }
                } else if (status in ActiveToolStatuses) {
                    activePendingTools[callId] = tool.pending(status)
                    turnScope.commitInFlight(listOf(UnstableSnapshot(activePendingTools.values.toList())))
                }
            }

            "plan" -> {
                flushBuffers()
                val planArgs = obj.toUpdatePlanArgs() ?: return
                turnScope.commitInFlight(listOf(StablePlanUpdate("acp-plan-${UUID.randomUUID()}", arguments = planArgs)))
                turnScope.updateSettingsInFlight { current -> current.copy(plan = planArgs) }
            }

            "usage_update" -> {
                val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                onUsage(AcpContextUsage(used = used, size = size))
            }

            "config_option_update" -> turnScope.updateSettingsInFlight { it.withObservedConfig(cursor) }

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
                val frontier = StorageFrontier(host.storage.cacheNonce(), snapshotIndex)
                val active = host.storage.activeAcpContinuation(settings, frontier)
                val attached = active?.let { attach(settings, resolveClient(settings), it.externalSessionId) }
                val window = host.storage.activeMessageWindowAt(snapshotIndex)
                val checkpoint = AcpSwitchCodec.summaryCheckpoint(
                    window,
                    host.storage.buildCompactionRetainedItems(snapshotIndex),
                )

                // No remote history to compact unless we can restore the durable cursor.
                if ((attached is AcpAttachResult.Reused || attached is AcpAttachResult.Resumed) &&
                    handle.supportsNativeCompact
                ) {
                    host.requireActiveTurn()
                    val result = handle.compactNative(attached.externalSessionId)
                    check(result.stopReason == "end_turn") { "ACP /compact stopped with reason: ${result.stopReason}" }
                    retainedCursor = true
                    ProviderCompaction(
                        checkpoint = checkpoint,
                        continuation = active,
                        usage = LlmRequestMeta.Compaction(result.usage?.used ?: 0L),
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

    /** Null means no observed inventory for the current attachment; an empty list is an observed inventory. */
    public val sessionConfig: StateFlow<AcpSessionConfigSnapshot?> get() = handle.sessionConfig

    override fun observeConfigOptions(): Flow<List<AcpConfigOption>> =
        sessionConfig.map { it?.options.orEmpty() }.distinctUntilChanged()

    /** Returns a snapshot only if the live bridge still matches the full execution binding. */
    public fun liveSessionConfig(settings: KodexAgentSettings): AcpSessionConfigSnapshot? {
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        return handle.currentSessionConfig(runner.providerConfig.clientConfigId, settings.cwd)
    }

    /** Out-of-band write against the live binding. Runtime owns persistence and fallback orchestration. */
    public suspend fun setLiveConfigOptions(
        settings: KodexAgentSettings,
        overrides: Map<String, String>,
        expectedExternalSessionId: String? = null,
    ): List<AcpConfigOption> {
        val live = checkNotNull(liveSessionConfig(settings)) { "ACP session is not attached to these settings." }
        check(expectedExternalSessionId == null || live.externalSessionId == expectedExternalSessionId) {
            "ACP session is no longer attached to the expected binding."
        }
        return handle.setLiveConfigOptions(live.clientConfigId, live.cwd, live.externalSessionId, overrides)
    }

    override suspend fun setConfigOption(
        host: ProviderHost,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        host.requireActiveTurn()
        val frontier = host.storage.currentFrontier()
        val settings = host.storage.getSettingsAt(frontier.latestIndex)
        val runner = settings.acpRunner
        val client = resolveClient(settings)
        require(!(isAgyCommand(client.command) && configId == "mode")) { "Mode is fixed to accept-edits for agy sessions." }
        val active = host.storage.activeAcpContinuation(settings, frontier)
        // Only a valid, already-bound session can confirm the change. Before the first prompt
        // (or after the remote session went missing), persist the intent without opening a session.
        val observed = active?.let {
            val attached = attach(settings, client, it.externalSessionId)
            if (attached == AcpAttachResult.ExternalMissing) null
            else handle.setLiveConfigOptions(
                it.clientConfigId, it.cwd.path, it.externalSessionId, mapOf(configId to value),
                beforeWrite = { host.requireActiveTurn() },
            )
        }
        val confirmedValue = observed?.firstOrNull { it.id == configId }?.currentValue ?: value
        val options = observed ?: runner.lastKnownConfigOptions
        val nextSettings = settings.copy(
            runner = runner.copy(
                providerConfig = runner.providerConfig.copy(
                    configOverrides = runner.providerConfig.configOverrides + (configId to confirmedValue),
                ),
                lastKnownConfigOptions = options,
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
        val settlements = pending.map { it.failAcpTool(message.withoutNul()) }
        if (settlements.all { it == null }) return frontier.latestIndex
        return host.commit(
            frontier,
            settlements.filterNotNull() +
                UnstableSnapshot(pending.filterIndexed { index, _ -> settlements[index] == null }),
        ).also(onCommitted)
    }

    private suspend fun attach(
        settings: KodexAgentSettings,
        client: AcpClientConfig,
        expectedExternalSessionId: String?,
        historyPrompt: String? = null,
    ): AcpAttachResult =
        handle.ensureAttached(
            client,
            settings.cwd.path,
            expectedExternalSessionId,
            settings.acpRunner.providerConfig.configOverrides,
            historyPrompt,
        )

    private suspend fun hasHistory(host: ProviderHost, index: Int): Boolean = index >= 0 &&
        host.storage.getLastCommitsIn(0..index, AgentCommitType.CleanEventTypes, limit = 1).isNotEmpty()

    private fun KodexAgentSettings.withObservedConfig(cursor: ContinuationCursor.Acp): KodexAgentSettings {
        val snapshot = liveSessionConfig(this)?.takeIf { it.matchesContinuation(cursor) } ?: return this
        val runner = runner as? AgentRunnerSettings.Acp ?: return this
        if (cwd != cursor.cwd) return this
        return copy(runner = runner.copy(lastKnownConfigOptions = snapshot.options))
    }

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

    public companion object {
        public fun continuationPrompt(reason: ResumeReason = ResumeReason.RecoveryAfterDisconnect): String = when (reason) {
            ResumeReason.RecoveryAfterDisconnect -> AcpRecoveryContinuationPrompt
            ResumeReason.UserRequested -> "Please continue where you left off and review the latest session state."
        }
    }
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
