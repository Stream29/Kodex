package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.AskUserWaiterCleanup
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.openai.AgentMessageInputContent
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val AcpProviderLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private val NativeAskStatuses = setOf("pending", "in_progress")
private const val ExternalMissing = "external_session_missing"

public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; please continue your previous task."

private val AgyQuotaNotice = Regex(
    """^(?:⚠\uFE0F?\s*)?(?:(?:usage|quota|rate)[ -]limit|(?:\d+[- ]hour\s+)?(?:third[- ]party\s+)?(?:usage|quota|rate)[ -]limit\s+(?:reached|exceeded))\b""",
    RegexOption.IGNORE_CASE,
)

/** Resolves the durable ACP cursor for this binding at the supplied main-track frontier. */
public suspend fun KodexAgentStorage.activeAcpContinuation(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): ContinuationCursor.Acp? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val cursor = latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex)?.cursor as? ContinuationCursor.Acp
    return cursor?.takeIf { it.clientConfigId == runner.providerConfig.clientConfigId && it.cwd == settings.cwd }
}

/** ACP Turn execution; bridge residency and out-of-band configuration belong to the registry. */
public class AcpLlmProvider(
    private val agentId: AgentId,
    private val registry: DefaultAcpBridgeRegistry,
    private val onAutoTitleUpdate: suspend (String) -> Unit = {},
) : AgentLlmProvider {
    override val switchCodec: SwitchCodec get() = AcpSwitchCodec

    override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
        host.requireActiveTurn()
        registry.ensureEnvironmentOnline(registry.resolveClient(settings.bridgeKey()))
    }

    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish {
        val inputs = formatSteerAsPromptParts(turn.inputs)
        if (turn.inputs.isNotEmpty() && inputs.isEmpty()) return RequestFinish.Finish

        val writes = AcpTurnWrites(host, host.currentFrontier())
        if (writes.index < 0) return RequestFinish.Finish
        try {
            val settings = writes.settings()
            val active = host.storage.activeAcpContinuation(settings, writes.frontier)
            val historyIndex = if (inputs.isEmpty()) writes.index else turn.beforeInputsIndex
            val initialHistory = if (active == null) writes.hasHistory(historyIndex) else false
            if (active == null && inputs.isEmpty() && !initialHistory) return RequestFinish.Finish

            val key = settings.bridgeKey()
            val client = registry.resolveClient(key)
            return registry.withBridge(key) { handle ->
                writes.requireCurrent()
                val restored = active?.let {
                    handle.attach(settings, client, it.externalSessionId).also { result ->
                        if (result is AcpAttachResult.ExternalMissing) {
                            writes.invalidateMissingContinuation(result)
                        }
                    }
                }
                val hasHistory = initialHistory ||
                    (restored is AcpAttachResult.ExternalMissing && writes.hasHistory(historyIndex))
                val historyInstruction = if (hasHistory) renderAcpHistoryReadInstruction(agentId) else null
                val attached = when (restored) {
                    null -> {
                        writes.requireCurrent()
                        handle.attach(settings, client, null, historyInstruction)
                    }
                    is AcpAttachResult.ExternalMissing -> restored.keepCause {
                        writes.requireCurrent()
                        handle.attach(settings, client, null, historyInstruction)
                    }
                    else -> restored
                }
                val cursor = ContinuationCursor.Acp(client.id, settings.cwd, attached.externalSessionId)
                val continuation = StableContinuation(cursor, writes.frontier.revertClock.value)
                val parts = buildList {
                    if (attached is AcpAttachResult.Created && !attached.systemPromptAppendApplied) {
                        historyInstruction?.let { add(AcpPromptPart.Text(it)) }
                    }
                    val reason = turn.resumeReason ?: ResumeReason.RecoveryAfterDisconnect
                    if (inputs.isEmpty() || reason == ResumeReason.ExecutionReconfigured) {
                        add(AcpPromptPart.Text(continuationPrompt(reason)))
                    }
                    addAll(inputs)
                }
                // Never publish a stream or send a prompt for a turn that lost ownership on attach.
                writes.requireCurrent()
                val finish = host.withStreamingOutput(writes.frontier) {
                    PromptOutput(writes, handle, this, continuation, isAgyCommand(client.command))
                        .execute(parts, attached is AcpAttachResult.Created)
                }
                // The prompt reply may win the race with transport retirement.
                if (!handle.isAttachedTo(cursor.clientConfigId, cursor.cwd, cursor.externalSessionId)) {
                    cancelDisconnectedAsks(host)
                }
                finish
            }
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is TurnCancellingException ||
                failure is RecoverableTurnInterruptionException || failure.isExternalSessionMissing() ||
                (!failure.isStaleWrite() && AcpBridgeHandle.isDisconnectError(failure))
            ) {
                // Stop cancels the worker. Retirement fails its active RPC; neither may leave
                // the question open. The host checks the original lease and durable clocks.
                failure.suppressCleanup { cancelDisconnectedAsks(host) }
            }
            writes.recordFailure(failure)
            throw failure
        }
    }

    private suspend fun cancelDisconnectedAsks(host: ProviderHost) = withContext(NonCancellable) {
        (host as? AskUserWaiterCleanup)?.cancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected)
    }

    private inner class PromptOutput(
        private val writes: AcpTurnWrites,
        private val handle: AcpBridgeHandle,
        private val sink: ProviderStreamSink,
        private val continuation: StableContinuation,
        private val isAgy: Boolean,
    ) {
        private val cursor = continuation.cursor as ContinuationCursor.Acp
        private val toolCallJson = linkedMapOf<String, JsonObject>()
        private val activePendingTools = linkedMapOf<String, PendingRecord>()
        private val text = StringBuilder()
        private var part: Part? = null
        private var latestUsage: AcpContextUsage? = null
        private var latestTitle: String? = null
        private var hasNativeAsk = false

        suspend fun execute(parts: List<AcpPromptPart>, created: Boolean): RequestFinish {
            var controlCancelArmed = false
            var bound = !created
            val result = try {
                coroutineScope {
                    // The resident RPC reader must not perform host writes or inherit their
                    // cancellation. Only the structured consumer can mutate prompt state.
                    val updates = Channel<AcpV1SessionUpdate>(Channel.UNLIMITED)
                    val prompt = async {
                        try {
                            val result = handle.prompt(
                                cursor.externalSessionId,
                                parts,
                                preemptingControlChanges = writes.host.observePreemptingControl(),
                                beforePrompt = {
                                    writes.requireCurrent()
                                    val nextSettings = observedSettings()
                                    val beforeSend = listOfNotNull(nextSettings, continuation.takeIf { created })
                                    if (beforeSend.isNotEmpty()) writes.commit(beforeSend)
                                    bound = true
                                    writes.requireCurrent()
                                    handle.setUpdateHandler { updates.trySend(it) }
                                },
                            ) {
                                writes.host.requireActiveTurn()
                                writes.host.hasValidPreemptingControl().also { controlCancelArmed = it }
                            }
                            Result.success(result)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        } finally {
                            handle.setUpdateHandler(null)
                            updates.close()
                        }
                    }
                    try {
                        // The reader dispatches notifications in wire order before the reply.
                        // Process them before interpreting the result, including an RPC error.
                        for (update in updates) applyUpdate(update)
                        prompt.await().getOrThrow()
                    } finally {
                        updates.cancel()
                    }
                }
            } catch (failure: Exception) {
                val missing = failure.isExternalSessionMissing()
                val disconnected = failure !is CancellationException && !failure.isStaleWrite() &&
                    !missing && (failure is RecoverableTurnInterruptionException || AcpBridgeHandle.isDisconnectError(failure))
                withContext(NonCancellable) {
                    failure.suppressCleanup {
                        if (bound) {
                            if (missing) {
                                writes.commit(listOf(StableContinuationInvalid(ExternalMissing)))
                            }
                            flush(finalMessage = false, retainCursor = !missing, publishEnd = false)
                            retirePendingTools("ACP prompt interrupted: ${failure.acpDiagnostic()}", retainCursor = !missing)
                        }
                    }
                    if (missing || disconnected) failure.suppressCleanup { handle.closeBridge() }
                }
                if (disconnected && failure !is RecoverableTurnInterruptionException) {
                    throw RecoverableTurnInterruptionException(failure.acpDiagnostic(), failure)
                }
                throw failure
            }

            // A normal reply can win the race against the preemption observer.
            val stopReason = result.stopReason.withoutNul()
            val preempted = controlCancelArmed && stopReason == "cancelled"
            if (activePendingTools.isNotEmpty()) {
                flush(finalMessage = false)
                retirePendingTools("Tool call did not complete before ACP turn ended (stopReason=$stopReason).")
            }
            val hasFinalText = part == Part.Message
            val error = when {
                preempted -> null
                stopReason == "cancelled" -> StableError("ACP turn cancelled by the remote client.")
                stopReason != "end_turn" -> StableError("ACP turn stopped with reason: $stopReason")
                !hasFinalText && !hasNativeAsk -> StableError("ACP turn stopped with reason: end_turn (no final message).")
                else -> null
            }
            val usage = latestUsage ?: result.usage
            val meta = promptMetadata(result, usage, isAgy && error == null && hasFinalText)
            flush(
                finalMessage = stopReason == "end_turn",
                trailing = listOfNotNull(observedSettings(), meta, error, continuation),
            )
            // The title callback can write its own metadata. Run it after the final fenced
            // provider batch so its position is never adopted as a new provider write fence.
            latestTitle?.let { title ->
                writes.requireCurrent()
                try {
                    onAutoTitleUpdate(title)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AcpProviderLogger.debug(failure) { "Could not persist ACP session title." }
                }
            }
            return if (preempted) RequestFinish.Continue else RequestFinish.Finish
        }

        private suspend fun addText(next: Part, delta: String) {
            if (delta.isEmpty()) return
            if (part != next) {
                flush(finalMessage = false)
                part = next
                text.append(delta)
                sink.emit(when (next) {
                    Part.Message -> AgentStreamEvent.MessageStarted()
                    Part.Reasoning -> AgentStreamEvent.ReasoningStarted()
                })
            } else {
                text.append(delta)
            }
            sink.emit(when (next) {
                Part.Message -> AgentStreamEvent.TextDelta(delta = delta)
                Part.Reasoning -> AgentStreamEvent.ReasoningDelta(delta = delta)
            })
        }

        private suspend fun flush(
            finalMessage: Boolean,
            trailing: List<AgentCommit> = emptyList(),
            retainCursor: Boolean = true,
            publishEnd: Boolean = true,
        ) {
            val output = when (part) {
                Part.Reasoning -> StableReasoning(ResponseItem.Reasoning(
                    summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = text.toString())),
                ))
                Part.Message -> {
                    val body = text.toString()
                    StableAssistantMessage(
                        phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary,
                        content = listOf(ContentItem.OutputText(text = body)),
                        alertKind = "quota_limit".takeIf { isAgy && AgyQuotaNotice.containsMatchIn(body.trimStart()) },
                    )
                }
                null -> null
            }
            val batch = listOfNotNull(output) + trailing
            if (batch.isNotEmpty()) commitOutput(batch, retainCursor)
            part = null
            text.clear()
            if (output != null && publishEnd) sink.emit(AgentStreamEvent.PartEnded)
        }

        private suspend fun commitOutput(batch: List<AgentCommit>, retainCursor: Boolean = true) {
            val refresh = retainCursor && continuation !in batch &&
                batch.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes }
            writes.commit(if (refresh) batch + continuation else batch)
        }

        private suspend fun applyUpdate(update: AcpV1SessionUpdate) {
            // Keep wire identities intact for correlation; sanitize only persisted payloads.
            val obj = update.updateObject.withoutNul()
            when (update.updateType) {
                "agent_thought_chunk" ->
                    addText(Part.Reasoning, (obj["content"] as? JsonObject)?.stringField("text").orEmpty())
                "agent_message_chunk", "assistant_message" ->
                    addText(Part.Message, ((obj["content"] as? JsonObject)?.stringField("text") ?: obj.stringField("text")).orEmpty())
                "tool_call", "tool_call_update" -> {
                    val callId = update.updateObject.stringField("toolCallId") ?: return
                    applyToolUpdate(callId, obj)
                }
                "plan" -> {
                    val plan = obj.toUpdatePlanArgs() ?: return
                    flush(finalMessage = false)
                    commitOutput(listOf(
                        StablePlanUpdate("acp-plan-${Uuid.random()}", arguments = plan),
                        writes.settings().copy(plan = plan),
                    ))
                }
                "usage_update" -> {
                    val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                    val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                    latestUsage = AcpContextUsage(used = used, size = size)
                }
                "config_option_update" -> observedSettings()?.let { writes.commit(listOf(it)) }
                "session_info_update" -> obj.stringField("title")?.takeIf { it.isNotBlank() }?.let { latestTitle = it }
            }
        }

        private suspend fun applyToolUpdate(callId: String, obj: JsonObject) {
            if (handle.hasNormalizedAskCall(cursor.externalSessionId, callId)) {
                hasNativeAsk = true
                return
            }
            flush(finalMessage = false)
            val merged = JsonObject(toolCallJson[callId].orEmpty() + obj)
            toolCallJson[callId] = merged
            val status = merged.stringField("status") ?: "pending"
            val previous = activePendingTools[callId]
            if (merged.stringField("name") == "ask_question") {
                val args = merged.toNativeAskArgs()
                if (status in NativeAskStatuses) {
                    // Some peers announce the tool before supplying the questions.
                    if (args != null) {
                        writes.requireCurrent()
                        writes.host.createAskUser(args, AskUserDeliveryMode.SteerTurn)
                        handle.markNormalizedAskCall(cursor.externalSessionId, callId)
                        hasNativeAsk = true
                        if (previous != null) writes.settle(previous, null)
                        activePendingTools.remove(callId)
                        toolCallJson.remove(callId)
                    }
                    return
                }
                if (status == "completed" && args != null) {
                    if (previous != null) writes.settle(previous, null)
                    activePendingTools.remove(callId)
                    toolCallJson.remove(callId)
                    return
                }
            }

            val tool = AcpToolProjection(callId.withoutNul(), merged)
            if (status in ActiveToolStatuses) {
                val next = tool.pending(status)
                if (next != previous) writes.commit(listOf(writes.replacePending(previous, next)))
                activePendingTools[callId] = next
            } else if (status == "completed" || status == "failed") {
                completePending(previous, tool.completed(status))
                activePendingTools.remove(callId)
                toolCallJson.remove(callId)
            }
        }

        private suspend fun retirePendingTools(message: String, retainCursor: Boolean = true) {
            while (activePendingTools.isNotEmpty()) {
                val (callId, pending) = activePendingTools.entries.first()
                completePending(pending, pending.failAcpTool(message), retainCursor)
                activePendingTools.remove(callId)
            }
        }

        private suspend fun completePending(
            pending: PendingRecord?,
            completed: AgentCommit?,
            retainCursor: Boolean = true,
        ) {
            val planSettings = (completed as? StablePlanUpdate)
                ?.takeIf { it.result == StablePlanUpdateResult.Success }
                ?.let { writes.settings().copy(plan = it.arguments) }
            if (pending != null && (completed == null ||
                    (completed is AgentCommit.CompletedTool && planSettings == null &&
                        (!retainCursor || completed.commitType !in AgentCommitType.ContinuationInvalidatingTypes)))
            ) {
                writes.settle(pending, completed)
            } else {
                // Some ACP observations are not CompletedTool, or need an atomic settings
                // update or cursor refresh. Use an exact snapshot replacement under the CAS.
                val snapshot = pending?.let { writes.replacePending(it, null) }
                commitOutput(listOfNotNull(snapshot, completed, planSettings), retainCursor)
            }
        }

        private suspend fun observedSettings(): KodexAgentSettings? {
            val options = handle.currentSessionConfig(cursor.clientConfigId, cursor.cwd)
                ?.takeIf { it.matchesContinuation(cursor) }?.options ?: return null
            val current = writes.settings()
            val runner = current.acpRunner
            return current.copy(runner = runner.copy(lastKnownConfigOptions = options)).takeIf { it != current }
        }

        private suspend fun promptMetadata(
            result: AcpV1PromptResult,
            usage: AcpContextUsage?,
            measureAgyResponse: Boolean,
        ): LlmRequestMeta? {
            // agy reports per-prompt outputTokens including thoughtTokens, not context usage.
            val output = result.outputTokens
            val elapsed = result.elapsedNanoseconds
            if (measureAgyResponse && result.stopReason == "end_turn" && output != null && elapsed != null) {
                val previous = if (usage == null) {
                    writes.latest(AgentCommitType.LlmRequestMetaTypes) as? LlmRequestMeta
                } else null
                val context = usage?.used ?: previous?.totalTokens
                if (context != null) return LlmRequestMeta.Response(
                    totalTokens = context,
                    elapsedNanoseconds = elapsed,
                    outputTokens = output,
                    contextWindowTokens = usage?.normalizedContextWindowTokens() ?: previous?.contextWindowTokens,
                    timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
                )
            }
            return usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) }
        }
    }

    private enum class Part { Message, Reasoning }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val writes = AcpTurnWrites(host, host.currentFrontier())
        try {
            val settings = writes.settings()
            val active = host.storage.activeAcpContinuation(settings, writes.frontier)
            val checkpoint = AcpSwitchCodec.summaryCheckpoint(
                host.storage.activeMessageWindowAt(writes.index, writes.frontier.revertClock),
                host.storage.buildCompactionRetainedItems(writes.index, writes.frontier.revertClock),
            )
            val nextSettings = settings.copy(
                windowNumber = settings.windowNumber + 1,
                previousWindowId = settings.windowId,
                windowId = Uuid.generateV7().toString(),
            )
            suspend fun commitCheckpoint(cursor: ContinuationCursor.Acp?, usage: AcpContextUsage? = null): Int =
                writes.commit(listOf(
                    checkpoint, nextSettings, LlmRequestMeta.Compaction(usage?.used ?: 0L),
                    cursor?.let { StableContinuation(it, writes.frontier.revertClock.value) }
                        ?: StableContinuationInvalid("compaction_summary"),
                ))

            if (active == null) return commitCheckpoint(null)
            val key = settings.bridgeKey()
            val client = registry.resolveClient(key)
            return registry.withBridge(key) { handle ->
                try {
                    writes.requireCurrent()
                    val attached = handle.attach(settings, client, active.externalSessionId)
                    if (attached is AcpAttachResult.ExternalMissing) {
                        writes.invalidateMissingContinuation(attached)
                        return@withBridge attached.keepCause {
                            commitCheckpoint(null).also { withContext(NonCancellable) { handle.closeBridge() } }
                        }
                    } else if (handle.supportsNativeCompact) {
                        writes.requireCurrent()
                        val result = handle.compactNative(attached.externalSessionId)
                        check(result.stopReason == "end_turn") {
                            "ACP /compact stopped with reason: ${result.stopReason.withoutNul()}"
                        }
                        return@withBridge commitCheckpoint(active, result.usage)
                    }
                    commitCheckpoint(null).also { withContext(NonCancellable) { handle.closeBridge() } }
                } catch (failure: Exception) {
                    withContext(NonCancellable) { failure.suppressCleanup { handle.closeBridge() } }
                    if (failure.isExternalSessionMissing()) {
                        failure.suppressCleanup { writes.commit(listOf(StableContinuationInvalid(ExternalMissing))) }
                    }
                    if (failure !is CancellationException && failure !is RecoverableTurnInterruptionException &&
                        AcpBridgeHandle.isDisconnectError(failure)
                    ) throw RecoverableTurnInterruptionException(
                        "ACP disconnected during compaction: ${failure.acpDiagnostic()}", failure,
                    )
                    throw failure
                }
            }
        } catch (failure: Exception) {
            writes.recordFailure(failure)
            throw failure
        }
    }

    override suspend fun setConfigOption(host: ProviderHost, configId: String, value: String): List<AcpConfigOption> {
        val writes = AcpTurnWrites(host, host.currentFrontier())
        val settings = writes.settings()
        val key = settings.bridgeKey()
        val client = registry.resolveClient(key)
        registry.ensureEnvironmentOnline(client)
        require(!(isAgyCommand(client.command) && configId == "mode")) { "Mode is fixed to accept-edits for agy sessions." }
        val active = host.storage.activeAcpContinuation(settings, writes.frontier)
        return registry.withBridge(key) { handle ->
            val observed = active?.let {
                writes.requireCurrent()
                val attached = handle.attach(settings, client, it.externalSessionId)
                if (attached is AcpAttachResult.ExternalMissing) {
                    writes.invalidateMissingContinuation(attached)
                    null
                } else {
                    try {
                        handle.setLiveConfigOptions(
                            it.clientConfigId, it.cwd.path, it.externalSessionId, mapOf(configId to value),
                            requireConfirmation = true,
                            beforeWrite = { writes.requireCurrent() },
                        )
                    } catch (failure: AcpRpcException) {
                        if (failure.isExternalSessionMissing()) {
                            failure.suppressCleanup { writes.commit(listOf(StableContinuationInvalid(ExternalMissing))) }
                            withContext(NonCancellable) { failure.suppressCleanup { handle.closeBridge() } }
                        }
                        throw failure
                    }
                }
            }
            val runner = settings.acpRunner
            val options = observed ?: runner.lastKnownConfigOptions
            val confirmed = observed?.firstOrNull { it.id == configId }?.currentValue ?: value
            val next = settings.copy(runner = runner.copy(
                providerConfig = runner.providerConfig.copy(configOverrides = runner.providerConfig.configOverrides + (configId to confirmed)),
                lastKnownConfigOptions = options,
            ))
            if (next != settings) writes.commit(listOf(next))
            options
        }
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("ACP tools run on the remote client and cannot be completed by the host.")

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val writes = AcpTurnWrites(host, host.currentFrontier())
        if (writes.index < 0) return writes.index
        val settings = writes.settings()
        val active = host.storage.activeAcpContinuation(settings, writes.frontier)
        val detail = message.withoutNul()
        for (pending in writes.pending()) {
            if (pending is PendingAwaitRecord && !includeAwaits) continue
            val completed = when (pending) {
                is PendingToolCall -> pending.toFailedToolEvent(detail)
                is PendingServerToolSearch -> null
                else -> pending.failAcpTool(detail)
            }
            if (completed == null ||
                (completed is AgentCommit.CompletedTool && completed.commitType !in AgentCommitType.ContinuationInvalidatingTypes)
            ) {
                writes.settle(pending, completed, onCommitted)
            } else {
                val cursor = active?.takeIf { completed.commitType in AgentCommitType.ContinuationInvalidatingTypes }
                writes.commit(listOfNotNull(
                    writes.replacePending(pending, null), completed,
                    cursor?.let { StableContinuation(it, writes.frontier.revertClock.value) },
                )).also(onCommitted)
            }
        }
        return writes.index
    }

    private fun KodexAgentSettings.bridgeKey() = AcpBridgeKey(agentId, cwd, acpRunner.providerConfig.clientConfigId)

    public companion object {
        public fun continuationPrompt(reason: ResumeReason = ResumeReason.RecoveryAfterDisconnect): String = when (reason) {
            ResumeReason.UserRequested -> "Please continue where you left off and review the latest session state."
            ResumeReason.RecoveryAfterDisconnect -> AcpRecoveryContinuationPrompt
            ResumeReason.ExecutionReconfigured ->
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration."
        }
    }
}

private val KodexAgentSettings.acpRunner: AgentRunnerSettings.Acp
    get() = runner as? AgentRunnerSettings.Acp ?: error("ACP provider requires an ACP runner.")

private suspend fun AcpBridgeHandle.attach(
    settings: KodexAgentSettings,
    client: AcpClientConfig,
    expectedExternalSessionId: String?,
    historyPrompt: String? = null,
): AcpAttachResult = ensureAttached(
    client, settings.cwd.path, expectedExternalSessionId, settings.acpRunner.providerConfig.configOverrides, historyPrompt,
)

/** Owns the prompt's write position; only concurrent updates to ACP options commute with it. */
private class AcpTurnWrites(val host: ProviderHost, expected: MainTrackFrontier) {
    var frontier: MainTrackFrontier = expected
        private set
    val index: Int get() = frontier.mainTrackIndex

    suspend fun requireCurrent() {
        host.requireActiveTurn()
        val actual = host.currentFrontier()
        if (actual.revertClock != frontier.revertClock) {
            throw RevertClockMismatchException(frontier.revertClock, actual.revertClock)
        }
        if (actual != frontier) acceptConfigWrites(actual)
    }

    private suspend fun acceptConfigWrites(actual: MainTrackFrontier): KodexAgentSettings {
        if (actual.revertClock != frontier.revertClock ||
            actual.turnClock != frontier.turnClock || actual.mainTrackIndex <= index
        ) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
        val before = settings()
        val runner = before.acpRunner
        val changes = host.storage.getLastCommitsIn(
            (index + 1)..actual.mainTrackIndex,
            AgentCommitType.MainTrackTypes,
            expectedRevertClock = frontier.revertClock,
        )
        var latest = before
        for (entry in changes) {
            val settings = entry.commit as? KodexAgentSettings
            val updatedRunner = settings?.runner as? AgentRunnerSettings.Acp
            if (settings == null || updatedRunner == null ||
                settings.copy(runner = updatedRunner.copy(
                    providerConfig = updatedRunner.providerConfig.copy(configOverrides = runner.providerConfig.configOverrides),
                    lastKnownConfigOptions = runner.lastKnownConfigOptions,
                )) != before
            ) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
            latest = settings
        }
        if (changes.lastOrNull()?.index != actual.mainTrackIndex) {
            throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
        }
        frontier = actual
        return latest
    }

    suspend fun latest(types: Set<AgentCommitType>): AgentCommit? =
        if (index < 0) null else host.storage.getLastCommitsIn(
            0..index, types, limit = 1, expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.commit

    suspend fun hasHistory(throughIndex: Int): Boolean =
        throughIndex >= 0 && host.storage.getLastCommitsIn(
            0..throughIndex, AgentCommitType.CleanEventTypes, limit = 1, expectedRevertClock = frontier.revertClock,
        ).isNotEmpty()

    suspend fun settings(): KodexAgentSettings =
        checkNotNull(latest(AgentCommitType.SettingsTypes) as? KodexAgentSettings) { "No settings at ACP frontier $frontier." }

    suspend fun pending(): List<PendingRecord> =
        (latest(AgentCommitType.UnstableTypes) as? UnstableSnapshot)?.events.orEmpty()

    suspend fun replacePending(previous: PendingRecord?, next: PendingRecord?): UnstableSnapshot {
        val current = pending().toMutableList()
        if (previous == null) {
            if (next != null) current.add(next)
        } else {
            val at = current.indexOf(previous)
            if (at < 0) throw PendingRecordMismatchException()
            if (next == null) current.removeAt(at) else current[at] = next
        }
        return UnstableSnapshot(current)
    }

    suspend fun commit(commits: List<AgentCommit>): Int {
        var batch = commits
        while (true) {
            try {
                return host.commit(frontier, batch).also { frontier = frontier.copy(mainTrackIndex = it) }
            } catch (conflict: MainTrackFrontierMismatchException) {
                val concurrent = acceptConfigWrites(conflict.actual).acpRunner
                batch = batch.map { commit ->
                    if (commit is KodexAgentSettings && commit.runner is AgentRunnerSettings.Acp) {
                        commit.copy(runner = concurrent)
                    } else commit
                }
            }
        }
    }

    suspend fun settle(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        onCommitted: (Int) -> Unit = {},
    ): Int {
        requireCurrent()
        val before = index
        val committed = host.settlePending(pending, completed)
        onCommitted(committed)
        // settlePending deliberately merges at the live pending snapshot. Don't advance this
        // writer past an unrelated main-track append that raced with that settlement.
        if (committed > before + 1 && host.storage.countCommitsIn(
                (before + 1)..<committed, AgentCommitType.MainTrackTypes, frontier.revertClock,
            ) > 0
        ) throw MainTrackFrontierMismatchException(frontier.turnClock, before, host.currentFrontier())
        frontier = frontier.copy(mainTrackIndex = committed)
        return committed
    }

    suspend fun recordFailure(failure: Exception) {
        if (failure is CancellationException || failure is RecoverableTurnInterruptionException || failure.isStaleWrite()) return
        failure.suppressCleanup { commit(listOf(StableError(failure.acpDiagnostic()))) }
    }

    suspend fun invalidateMissingContinuation(missing: AcpAttachResult.ExternalMissing) {
        AcpProviderLogger.info(missing.cause) { "ACP session '${missing.externalSessionId}' no longer exists." }
        missing.keepCause { commit(listOf(StableContinuationInvalid(ExternalMissing))) }
    }
}

private fun Exception.isStaleWrite(): Boolean =
    this is RevertClockMismatchException || this is MainTrackFrontierMismatchException || this is PendingRecordMismatchException

private fun Exception.isExternalSessionMissing(): Boolean =
    this is AcpRpcException && AcpBridgeHandle.isExternalMissingError(this)

private fun Throwable.acpDiagnostic(): String = formatMcpDiagnostic(this).withoutNul()

private inline fun <T> AcpAttachResult.ExternalMissing.keepCause(action: () -> T): T = try {
    action()
} catch (failure: Exception) {
    if (failure !== cause) failure.addSuppressed(cause)
    throw failure
}

private suspend fun Exception.suppressCleanup(action: suspend () -> Unit) {
    try {
        action()
    } catch (cleanup: Exception) {
        if (cleanup !== this) addSuppressed(cleanup)
    }
}

internal fun formatSteerAsPromptParts(events: List<AgentCommit.Steerable>): List<AcpPromptPart> = buildList {
    for (event in events) {
        when (event) {
            is StableUserMessage -> for (item in event.content) {
                when (item) {
                    is ContentItem.InputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                    is ContentItem.OutputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                    is ContentItem.InputImage -> parseDataUrl(item.imageUrl)?.let { (mime, b64) ->
                        add(AcpPromptPart.Image(mime, b64))
                    }
                }
            }
            is StableAskUserEvent -> {
                val answersText = event.response.answers.entries.joinToString("\n") { (qid, ans) ->
                    "- $qid: ${ans.answers.joinToString(", ")}"
                }
                add(AcpPromptPart.Text("[User answered ask #${event.askId.value}]\n$answersText"))
            }
            is StableScheduleEvent ->
                add(AcpPromptPart.Text("[Scheduled event #${event.scheduleId}]\n${event.description}"))
            is StableSubagentCompletedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableTerminalExitedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableAgentMessage -> {
                val text = event.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text }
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
    return mime to url.substring(comma + 1)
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
