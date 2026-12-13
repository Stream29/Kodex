package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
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
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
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
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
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

private typealias SettingsPatch = (KodexAgentSettings) -> KodexAgentSettings?

public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; continue your previous task in the conversation's language."

private val AgyWireAlertFrame = Regex("""^\r?\n⚠\uFE0F?[ \t]+\S[^\r\n]*\r?\n$""")
private val AgyKnownAlertText = Regex(
    """^\s*⚠\uFE0F?\s*(?:individual quota (?:reached|exceeded)\b|failed to construct executor:|[^\r\n]*?\b(?:usage|quota|rate)[ -]limit\b|[^\r\n]*?\b(?:ai\s+)?credits?\s+balance\b|there was a network issue connecting to the server\b|[A-Z][A-Z0-9_]+\s*\(code\s+\d{3}\):)[^\r\n]*\s*$""",
    RegexOption.IGNORE_CASE,
)

private fun isAgyWireAlertFrame(s: CharSequence): Boolean = AgyWireAlertFrame.matches(s)
private fun isAgyAlertSegment(s: CharSequence): Boolean = isAgyWireAlertFrame(s) || AgyKnownAlertText.matches(s)

/** Resolves the durable ACP cursor for this binding at the supplied main-track frontier. */
public suspend fun KodexAgentStorage.activeAcpContinuation(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): ContinuationCursor.Acp? = activeAcpContinuationWithIndex(settings, frontier)?.cursor

/** ACP Turn execution; bridge residency belongs to the registry. */
public class AcpLlmProvider(
    private val agentId: AgentId,
    private val registry: DefaultAcpBridgeRegistry,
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
        val directInputs = formatSteerAsPromptParts(turn.inputs)

        try {
            var frontier = host.currentFrontier()
            if (frontier.mainTrackIndex < 0) return RequestFinish.Skipped
            val settings = host.storage.acpSettingsAt(frontier)
            val initialActive = host.storage.activeAcpContinuationWithIndex(settings, frontier)
            val active: ContinuationCursor.Acp? = when {
                initialActive == null -> null
                initialActive.cursor.lastDispatchedCommitIndex == null -> {
                    // Legacy v8 continuation carries no delivery watermark proof; invalidate and rebuild
                    // with historyInstruction rather than assuming prior inbound commits were delivered.
                    host.requireActiveTurn()
                    host.append(listOf(StableContinuationInvalid("legacy_watermark_unknown")))
                    frontier = host.currentFrontier()
                    null
                }
                else -> initialActive.cursor
            }
            val previousWatermark = active?.lastDispatchedCommitIndex
            val catchUpEnd = if (turn.inputs.isNotEmpty()) turn.beforeInputsIndex else frontier.mainTrackIndex
            val catchUpCommits = if (previousWatermark != null && catchUpEnd > previousWatermark) {
                host.storage.getCommitsIn(
                    (previousWatermark + 1)..catchUpEnd,
                    AgentCommitType.InboundSteerTypes,
                    frontier.revertClock,
                ).mapNotNull { it.commit as? AgentCommit.Steerable }
            } else {
                emptyList()
            }
            val catchUpInputs = formatSteerAsPromptParts(catchUpCommits)
            // Only skip an unrenderable direct input batch when there is also no catch-up debt.
            if (turn.inputs.isNotEmpty() && directInputs.isEmpty() && catchUpInputs.isEmpty()) {
                return RequestFinish.Skipped
            }

            val historyIndex = if (directInputs.isEmpty()) host.storage.headIndexAt(frontier) else turn.beforeInputsIndex
            suspend fun hasHistory() = historyIndex >= 0 && host.storage.getLastCommitsIn(
                0..historyIndex, AgentCommitType.CleanEventTypes - AgentCommitType.Error,
                limit = 1, expectedRevertClock = frontier.revertClock,
            ).isNotEmpty()
            val initialHistory = active == null && hasHistory()
            if (active == null && directInputs.isEmpty() && !initialHistory) return RequestFinish.Skipped

            val key = settings.bridgeKey()
            val client = registry.resolveClient(key)
            return registry.withBridge(key) { handle ->
                host.requireActiveTurn()
                val restored = active?.let {
                    handle.attach(settings, client, it.externalSessionId).also { result ->
                        if (result is AcpAttachResult.ExternalMissing) {
                            result.logMissing()
                            result.keepCause {
                                host.append(listOf(StableContinuationInvalid(ExternalMissing)))
                                frontier = host.currentFrontier()
                            }
                        }
                    }
                }
                val hasHistory = initialHistory ||
                    (restored is AcpAttachResult.ExternalMissing && hasHistory())
                val historyInstruction = if (hasHistory) renderAcpHistoryReadInstruction(agentId) else null
                val attached = when (restored) {
                    null -> {
                        host.requireActiveTurn()
                        handle.attach(settings, client, null, historyInstruction)
                    }
                    is AcpAttachResult.ExternalMissing -> restored.keepCause {
                        host.requireActiveTurn()
                        handle.attach(settings, client, null, historyInstruction)
                    }
                    else -> restored
                }
                val created = attached is AcpAttachResult.Created
                val effectivePreviousWatermark = if (created) null else previousWatermark
                val nextWatermark = maxOf(effectivePreviousWatermark ?: 0, frontier.mainTrackIndex)
                val cursor = ContinuationCursor.Acp(
                    clientConfigId = client.id,
                    cwd = settings.cwd,
                    externalSessionId = attached.externalSessionId,
                    lastDispatchedCommitIndex = nextWatermark,
                )
                val continuation = StableContinuation(cursor, frontier.revertClock.value)
                val effectiveInputs = if (created) directInputs else catchUpInputs + directInputs
                val parts = buildList {
                    if (created && !attached.systemPromptAppendApplied) {
                        historyInstruction?.let { add(AcpPromptPart.Text(it)) }
                    }
                    val reason = turn.resumeReason ?: ResumeReason.RecoveryAfterDisconnect
                    if (effectiveInputs.isEmpty() ||
                        reason == ResumeReason.ExecutionReconfigured ||
                        reason == ResumeReason.SubagentCompletionRequired
                    ) {
                        add(AcpPromptPart.Text(continuationPrompt(reason)))
                    }
                    addAll(effectiveInputs)
                }
                // Never publish a stream or send a prompt for a turn that lost ownership on attach.
                host.requireActiveTurn()
                val finish = host.withStreamingOutput {
                    PromptOutput(
                        host = host,
                        handle = handle,
                        sink = this,
                        continuation = continuation,
                        isAgy = isAgyCommand(client.command),
                        created = created,
                        previousWatermark = effectivePreviousWatermark,
                        nextWatermark = nextWatermark,
                    ).execute(parts)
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
                (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure))
            ) {
                // Stop cancels the worker. Retirement fails its active RPC; neither may leave
                // the question open. The host checks the original lease and durable clocks.
                failure.suppressCleanup { cancelDisconnectedAsks(host) }
            }
            throw failure
        }
    }

    private suspend fun cancelDisconnectedAsks(host: ProviderHost) = withContext(NonCancellable) {
        (host as? AskUserWaiterCleanup)?.cancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected)
    }

    private class PromptOutput(
        private val host: ProviderHost,
        private val handle: AcpBridgeHandle,
        private val sink: ProviderStreamSink,
        private val continuation: StableContinuation,
        private val isAgy: Boolean,
        private val created: Boolean,
        private val previousWatermark: Int?,
        private val nextWatermark: Int,
    ) {
        private sealed interface PendingAlert {
            // Can still be ordinary text if this message continues.
            data class InCurrentMessage(val raw: String) : PendingAlert
            // Retain the diagnostic across an output boundary, but never replay it into text.
            data class BeforeBoundary(val message: String) : PendingAlert
        }

        private val cursor = continuation.cursor as ContinuationCursor.Acp
        private val toolCalls = linkedMapOf<String, ToolCall>()
        private val settledToolCalls = mutableSetOf<String>()
        private val text = StringBuilder()
        private var part: Part? = null
        private var pendingAlert: PendingAlert? = null
        private var latestUsage: AcpContextUsage? = null
        private var hasNativeAsk = false
        private var hasPromptProgress = false

        suspend fun execute(parts: List<AcpPromptPart>): RequestFinish {
            var controlCancelArmed = false
            var bound = !created
            var attemptedWatermarkWrite = false
            var sendEntered = false
            val shouldWriteContinuation = created || previousWatermark == null || nextWatermark > previousWatermark
            return try {
                val result = coroutineScope {
                    // The resident RPC reader must not perform host writes or inherit their
                    // cancellation. Only the structured consumer can mutate prompt state.
                    val updates = Channel<AcpV1SessionUpdate>(Channel.UNLIMITED)
                    val prompt = async {
                        try {
                            val result = handle.prompt(
                                cursor.externalSessionId,
                                parts,
                                preemptingControlChanges = host.observePreemptingControl(),
                                beforePrompt = {
                                    host.requireActiveTurn()
                                    handle.requireTransportReady(cursor.externalSessionId)
                                    val patchSettings = observedConfigPatch()
                                    if (shouldWriteContinuation) {
                                        attemptedWatermarkWrite = true
                                    }
                                    if (shouldWriteContinuation || patchSettings != null) {
                                        host.append(listOfNotNull(continuation.takeIf { shouldWriteContinuation }), patchSettings)
                                    }
                                    bound = true
                                    host.requireActiveTurn()
                                    handle.setUpdateHandler { updates.trySend(it) }
                                },
                                onSendEntered = { sendEntered = true },
                            ) {
                                host.requireActiveTurn()
                                host.hasValidPreemptingControl().also { controlCancelArmed = it }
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
                finishPrompt(result, controlCancelArmed)
            } catch (failure: Exception) {
                val missing = failure.isExternalSessionMissing()
                val disconnected = !missing && (failure is RecoverableTurnInterruptionException ||
                    (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure)))
                withContext(NonCancellable) {
                    if (!sendEntered && attemptedWatermarkWrite) {
                        // Zero bytes touched the wire: roll back the continuation/watermark against PG's durable frontier.
                        // Mutually exclusive with flush/retirePendingTools so `continuation` cannot overwrite the rollback.
                        failure.suppressCleanup {
                            host.rollbackAcpContinuationIfPresent(
                                externalSessionId = cursor.externalSessionId,
                                created = created,
                                expectedNextWatermark = nextWatermark,
                                previousWatermark = previousWatermark,
                            )
                        }
                    } else if (sendEntered && bound) {
                        // sendLine was entered (PossiblySent): retain nextWatermark conservatively without replaying.
                        if (missing) {
                            failure.suppressCleanup {
                                host.append(listOf(StableContinuationInvalid(ExternalMissing)))
                            }
                        }
                        failure.suppressCleanup {
                            flush(finalMessage = false, retainCursor = !missing, publishEnd = false)
                        }
                        // A failed output write must not block tool cleanup. If Stop has already
                        // fenced out this host, the runtime settles durable pending work after join.
                        retirePendingTools(
                            "ACP prompt interrupted: ${failure.acpDiagnostic()}",
                            retainCursor = !missing,
                            interruptedBy = failure,
                        )
                    }
                    if (missing || disconnected) failure.suppressCleanup { handle.closeBridge() }
                }
                if (disconnected && failure !is RecoverableTurnInterruptionException) {
                    throw RecoverableTurnInterruptionException(failure.acpDiagnostic(), failure)
                }
                throw failure
            }
        }

        private suspend fun finishPrompt(result: AcpV1PromptResult, controlCancelArmed: Boolean): RequestFinish {
            // A normal reply can win the race against the preemption observer.
            val stopReason = result.stopReason.withoutNul()
            val preempted = controlCancelArmed && stopReason == "cancelled"
            // Keep the buffered answer intact: orphan settlements precede the final answer,
            // which must remain the terminal history event for a successful prompt.
            retirePendingTools("Tool call did not complete before ACP turn ended (stopReason=$stopReason).")
            var hasFinalText = part == Part.Message && text.isNotBlank()
            val pending = pendingAlert
            val segmentAlert = when {
                !isAgy -> null
                hasFinalText && isAgyAlertSegment(text) -> text.toString().trim().also {
                    part = null
                    text.clear()
                    hasFinalText = false
                }
                pending is PendingAlert.InCurrentMessage -> pending.raw.trim()
                !hasFinalText && pending is PendingAlert.BeforeBoundary -> pending.message
                else -> null
            }
            pendingAlert = null
            val silentProgressEnd = !preempted && segmentAlert == null && stopReason == "end_turn" &&
                !hasFinalText && !hasNativeAsk && hasPromptProgress
            val error = when {
                preempted -> null
                segmentAlert != null -> segmentAlert
                stopReason == "cancelled" -> "ACP turn cancelled by the remote client."
                stopReason != "end_turn" -> "ACP turn stopped with reason: $stopReason"
                !hasFinalText && !hasNativeAsk && !silentProgressEnd ->
                    "ACP turn stopped with reason: end_turn (no final message)."
                else -> null
            }
            val silentFinal = if (silentProgressEnd) {
                StableAssistantMessage(content = emptyList(), phase = MessagePhase.FinalAnswer)
            } else null
            val usage = latestUsage ?: result.usage
            val meta = promptMetadata(result, usage, measureAgyResponse = isAgy && error == null && hasFinalText)
            flush(
                finalMessage = stopReason == "end_turn" && error == null && hasFinalText,
                discardBlankMessage = part == Part.Message && !hasFinalText,
                trailing = listOfNotNull(silentFinal, meta, continuation),
                patchSettings = observedConfigPatch(),
            )
            if (error != null) throw IllegalStateException(error)
            return if (preempted) RequestFinish.Preempted else RequestFinish.Finish
        }

        private suspend fun addText(next: Part, delta: String) {
            if (delta.isEmpty()) return
            if (isAgy) {
                val pending = pendingAlert as? PendingAlert.InCurrentMessage
                when (next) {
                    Part.Message -> {
                        if (pending != null) {
                            pendingAlert = null
                            appendText(Part.Message, pending.raw)
                        }
                        if (isAgyWireAlertFrame(delta)) {
                            pendingAlert = PendingAlert.InCurrentMessage(delta)
                            return
                        }
                    }
                    Part.Reasoning -> if (pending != null) {
                        if (part == Part.Message && text.isNotEmpty()) {
                            pendingAlert = null
                            appendText(Part.Message, pending.raw)
                        } else if (part == null) {
                            pendingAlert = PendingAlert.BeforeBoundary(pending.raw.trim())
                        }
                    }
                }
            }
            appendText(next, delta)
        }

        private suspend fun appendText(next: Part, delta: String) {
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
            discardBlankMessage: Boolean = false,
            trailing: List<AgentCommit> = emptyList(),
            retainCursor: Boolean = true,
            publishEnd: Boolean = true,
            patchSettings: SettingsPatch? = null,
        ) {
            val endingPart = part
            if (isAgy && !finalMessage) {
                val pending = pendingAlert
                if (part == Part.Message && isAgyAlertSegment(text)) {
                    pendingAlert = PendingAlert.BeforeBoundary(text.toString().trim())
                    part = null
                    text.clear()
                } else if (pending is PendingAlert.InCurrentMessage) {
                    pendingAlert = PendingAlert.BeforeBoundary(pending.raw.trim())
                }
            }
            if (discardBlankMessage && part == Part.Message && text.isBlank()) {
                part = null
                text.clear()
            }
            val output = when (part) {
                Part.Reasoning -> StableReasoning(ResponseItem.Reasoning(
                    summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = text.toString())),
                ))
                Part.Message -> {
                    val body = text.toString()
                    StableAssistantMessage(
                        phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary,
                        content = listOf(ContentItem.OutputText(text = body)),
                    )
                }
                null -> null
            }
            val batch = listOfNotNull(output) + trailing
            if (batch.isNotEmpty() || patchSettings != null) commitOutput(batch, retainCursor, patchSettings)
            if (!finalMessage && output is StableAssistantMessage && output.text.isNotBlank()) hasPromptProgress = true
            part = null
            text.clear()
            if (endingPart != null && publishEnd) sink.emit(AgentStreamEvent.PartEnded)
        }

        private suspend fun commitOutput(
            batch: List<AgentCommit>,
            retainCursor: Boolean = true,
            patchSettings: SettingsPatch? = null,
        ) {
            val refresh = retainCursor && continuation !in batch &&
                batch.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes }
            host.append(if (refresh) batch + continuation else batch, patchSettings)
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
                    val updatePlan = StablePlanUpdate("acp-plan-${Uuid.random()}", arguments = plan)
                    commitOutput(listOf(updatePlan), patchSettings = updatePlan.planPatch())
                    hasPromptProgress = true
                }
                "usage_update" -> {
                    val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                    val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                    latestUsage = AcpContextUsage(used = used, size = size)
                }
                "config_option_update" -> observedConfigPatch()?.let { host.append(emptyList(), patchSettings = it) }
            }
        }

        private suspend fun applyToolUpdate(callId: String, obj: JsonObject) {
            if (handle.hasNormalizedAskCall(cursor.externalSessionId, callId)) {
                hasNativeAsk = true
                return
            }
            if (callId in settledToolCalls) return
            flush(finalMessage = false)
            val call = toolCalls[callId]
            val merged = JsonObject(call?.payload.orEmpty() + obj)
            val status = merged.stringField("status") ?: "pending"
            val previous = call?.pending
            if (merged.stringField("name") == "ask_question") {
                val args = merged.toNativeAskArgs()
                if (status in NativeAskStatuses) {
                    // Some peers announce the tool before supplying the questions.
                    if (args == null) {
                        toolCalls[callId] = ToolCall(merged, previous)
                    } else {
                        host.requireActiveTurn()
                        host.createAskUser(args, AskUserDeliveryMode.SteerTurn)
                        handle.markNormalizedAskCall(cursor.externalSessionId, callId)
                        hasNativeAsk = true
                        finishToolCall(callId, previous, null)
                    }
                    return
                }
                if (status == "completed" && args != null) {
                    finishToolCall(callId, previous, null)
                    return
                }
            }

            val tool = AcpToolProjection(callId.withoutNul(), merged)
            if (status in ActiveToolStatuses) {
                val next = tool.pending(status)
                if (previous == null) host.addPending(next)
                else if (next != previous) host.replacePending(previous, next)
                toolCalls[callId] = ToolCall(merged, next)
            } else if (status == "completed" || status == "failed") {
                finishToolCall(callId, previous, tool.completed(status))
            } else {
                toolCalls[callId] = ToolCall(merged, previous)
            }
        }

        private suspend fun finishToolCall(
            callId: String,
            pending: PendingRecord?,
            completed: AgentCommit?,
        ) {
            if (pending != null) {
                host.settleAcpTool(pending, completed, continuation)
            } else if (completed != null) {
                commitOutput(listOf(completed), patchSettings = completed.planPatch())
            }
            if (completed != null) hasPromptProgress = true
            toolCalls.remove(callId)
            settledToolCalls.add(callId)
        }

        private suspend fun retirePendingTools(
            message: String,
            retainCursor: Boolean = true,
            interruptedBy: Exception? = null,
        ) {
            val retainedCursor = continuation.takeIf { retainCursor }
            val calls = toolCalls.values.iterator()
            while (calls.hasNext()) {
                val pending = calls.next().pending ?: continue
                suspend fun settle() {
                    host.settleAcpTool(pending, pending.failAcpTool(message), retainedCursor)
                    calls.remove()
                }
                if (interruptedBy == null) settle() else interruptedBy.suppressCleanup { settle() }
            }
        }

        private fun observedConfigPatch(): SettingsPatch? {
            val options = handle.currentSessionConfig(cursor.clientConfigId, cursor.cwd)
                ?.takeIf { it.matchesContinuation(cursor) }?.options ?: return null
            return { current -> current.copy(runner = current.acpRunner.copy(lastKnownConfigOptions = options)) }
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
                    host.storage.latestAcpCommit(host.currentFrontier(), AgentCommitType.LlmRequestMetaTypes) as? LlmRequestMeta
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

    private data class ToolCall(val payload: JsonObject, val pending: PendingRecord?)

    private enum class Part { Message, Reasoning }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        try {
            val frontier = host.currentFrontier()
            val settings = host.storage.acpSettingsAt(frontier)
            val active = host.storage.activeAcpContinuation(settings, frontier)
            val headIndex = host.storage.headIndexAt(frontier)
            val checkpoint = AcpSwitchCodec.summaryCheckpoint(
                host.storage.activeMessageWindowAt(headIndex, frontier.revertClock),
                host.storage.buildCompactionRetainedItems(headIndex, frontier.revertClock),
            )
            val nextSettings = settings.copy(
                windowNumber = settings.windowNumber + 1,
                previousWindowId = settings.windowId,
                windowId = Uuid.generateV7().toString(),
            )
            suspend fun commitCheckpoint(
                cursor: ContinuationCursor.Acp?,
                usage: AcpContextUsage? = null,
                invalidationReason: String = "compaction_summary",
            ): Int =
                host.commit(frontier, listOf(
                    checkpoint, nextSettings, LlmRequestMeta.Compaction(usage?.used ?: 0L),
                    cursor?.let { StableContinuation(it, frontier.revertClock.value) }
                        ?: StableContinuationInvalid(invalidationReason),
                ))

            if (active == null) return commitCheckpoint(null)
            val key = settings.bridgeKey()
            val client = registry.resolveClient(key)
            return registry.withBridge(key) { handle ->
                try {
                    host.requireActiveTurn()
                    val attached = handle.attach(settings, client, active.externalSessionId)
                    if (attached is AcpAttachResult.ExternalMissing) {
                        attached.logMissing()
                        return@withBridge attached.keepCause {
                            commitCheckpoint(null, invalidationReason = ExternalMissing)
                        }
                    } else if (handle.supportsNativeCompact) {
                        host.requireActiveTurn()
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
                        failure.suppressCleanup { host.append(listOf(StableContinuationInvalid(ExternalMissing))) }
                    }
                    if (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure)
                    ) throw RecoverableTurnInterruptionException(
                        "ACP disconnected during compaction: ${failure.acpDiagnostic()}", failure,
                    )
                    throw failure
                }
            }
        } catch (failure: Exception) {
            throw failure
        }
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("ACP tools run on the remote client and cannot be completed by the host.")

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = clearPendingMatching(host, message, includeAwaits, onCommitted = onCommitted)

    override suspend fun clearPendingMatching(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        shouldClear: (PendingRecord) -> Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val frontier = host.currentFrontier()
        var index = frontier.mainTrackIndex
        if (index < 0) return index
        val active = host.storage.activeAcpContinuation(host.storage.acpSettingsAt(frontier), frontier)
        val continuation = active?.let { StableContinuation(it, frontier.revertClock.value) }
        val detail = message.withoutNul()
        val pendingSnapshot = host.storage.latestAcpCommit(frontier, AgentCommitType.UnstableTypes) as? UnstableSnapshot
        for (pending in pendingSnapshot?.events.orEmpty()) {
            if ((pending is PendingAwaitRecord && !includeAwaits) || !shouldClear(pending)) continue
            val completed = when (pending) {
                is PendingToolCall -> pending.toFailedToolEvent(detail)
                is PendingServerToolSearch -> null
                else -> pending.failAcpTool(detail)
            }
            index = host.settleAcpTool(pending, completed, continuation)
            onCommitted(index)
        }
        return index
    }

    private fun KodexAgentSettings.bridgeKey() = AcpBridgeKey(agentId, cwd, acpRunner.providerConfig.clientConfigId)

    public companion object {
        public fun continuationPrompt(reason: ResumeReason = ResumeReason.RecoveryAfterDisconnect): String = when (reason) {
            ResumeReason.UserRequested -> "Continue where you left off in the conversation's language and review the latest session state."
            ResumeReason.RecoveryAfterDisconnect -> AcpRecoveryContinuationPrompt
            ResumeReason.SubagentCompletionRequired -> renderSubagentCompletionRequiredPrompt(isAcp = true)
            ResumeReason.ExecutionReconfigured ->
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration in the conversation's language."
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

private suspend fun KodexAgentStorage.latestAcpCommit(frontier: MainTrackFrontier, types: Set<AgentCommitType>): AgentCommit? =
    getLastCommitsIn(0..frontier.mainTrackIndex, types, limit = 1, expectedRevertClock = frontier.revertClock)
        .lastOrNull()?.commit

private suspend fun KodexAgentStorage.acpSettingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(latestAcpCommit(frontier, AgentCommitType.SettingsTypes) as? KodexAgentSettings) {
        "No settings at ACP frontier $frontier."
    }

private suspend fun KodexAgentStorage.headIndexAt(frontier: MainTrackFrontier): Int {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private fun AgentCommit?.planPatch(): SettingsPatch? {
    val plan = (this as? StablePlanUpdate)?.takeIf { it.result == StablePlanUpdateResult.Success }?.arguments ?: return null
    return { current -> current.copy(plan = plan) }
}

private suspend fun ProviderHost.settleAcpTool(
    pending: PendingRecord,
    completed: AgentCommit?,
    continuation: StableContinuation?,
): Int = settlePending(
    pending,
    completed as? AgentCommit.CompletedTool,
    trailingCommits = listOfNotNull(
        completed?.takeUnless { it is AgentCommit.CompletedTool },
        continuation?.takeIf { completed != null && completed.commitType in AgentCommitType.ContinuationInvalidatingTypes },
    ),
    patchSettings = completed.planPatch(),
)

private fun AcpAttachResult.ExternalMissing.logMissing() {
    AcpProviderLogger.info(cause) { "ACP session '$externalSessionId' no longer exists." }
}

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
