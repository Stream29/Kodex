@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.agentruntime.contract.AcpTurnDriver
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock

private val AcpDriverLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private const val MaxNormalizedAskCalls = 256
private const val AcpCompactionSummaryPrompt =
    "Summarize our work so far into a concise, self-contained handoff brief for continuing in a fresh session. " +
        "Preserve all confirmed requirements, key file paths, design decisions, completed changes, test results, " +
        "and exact remaining next steps. Respond only with the structured handoff summary."
public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; please continue your previous task."

/**
 * Polymorphic [AcpTurnDriver] backed by [AcpBridgeHandle] + [KodexAgentState.withStreamingTurn].
 */
public class AcpBridgeTurnDriver(
    scope: CoroutineScope,
    agentId: AgentId?,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    injectKodexSystemPrompt: Boolean = true,
    private val onAutoTitleUpdate: suspend (String) -> Unit = {},
    private val clock: Clock = Clock.System,
    loadAgentPath: suspend () -> List<Int> = { listOfNotNull(agentId?.value) },
) : AcpTurnDriver {
    private val handle = AcpBridgeHandle(
        scope = scope,
        agentId = agentId,
        configService = configService,
        envProvider = envProvider,
        injectKodexSystemPrompt = injectKodexSystemPrompt,
        loadAgentPath = loadAgentPath,
    )
    private val normalizedAskCalls = linkedSetOf<String>()

    override val liveConfigOptions: StateFlow<List<AcpConfigOption>> = handle.liveConfigOptions

    override suspend fun runTurn(
        state: KodexAgentState,
        leaseControls: StateFlow<List<TurnControlEnvelope>>,
        hadResumeControl: Boolean,
    ) {
        val currentSettings = state.currentSettings()
        val runner = currentSettings.runner as? AgentRunnerSettings.Acp
            ?: error("AcpBridgeTurnDriver invoked for non-ACP runner: ${currentSettings.runner}")
        val clientConfig = configService.getClientConfig(runner.clientConfigId)
            ?: throw AcpClientUnavailableException(runner.clientConfigId)

        // Fail with a recoverable offline error before consuming steer so queued user inputs
        // remain intact in TurnStore until the environment reconnects.
        handle.ensureEnvironmentOnline(clientConfig)

        val steer = state.consumeSteer()
        val indexAfterSteer = state.latestIndex.value
        if (steer.isEmpty()) {
            handleEmptySteerResume(state, currentSettings, runner, clientConfig, leaseControls, hadResumeControl)
            return
        }

        val promptParts = formatSteerAsPromptParts(steer)
        if (promptParts.isEmpty()) return

        val (externalSessionId, seedPrefix) = attachOrRebuildSession(
            state = state,
            settings = currentSettings,
            runner = runner,
            clientConfig = clientConfig,
            seedBeforeIndex = indexAfterSteer - steer.size,
        )

        val finalParts = if (seedPrefix.isNullOrBlank()) {
            promptParts
        } else {
            listOf(AcpPromptPart.Text(seedPrefix)) + promptParts
        }

        val latestUsage = executeStreamingPrompt(
            state = state,
            clientConfig = clientConfig,
            externalSessionId = externalSessionId,
            parts = finalParts,
            leaseControls = leaseControls,
        )

        maybeAutoCompact(state, latestUsage)
    }

    private suspend fun maybeAutoCompact(
        state: KodexAgentState,
        latestUsage: AcpContextUsage?,
    ) {
        // Auto-compaction for ACP ONLY triggers when the user explicitly configured a token threshold.
        val limit = state.currentSettings().autoCompactionTokenLimit
        if (limit != null && latestUsage != null && latestUsage.used >= limit) {
            // A user handoff continues on this external session. Recheck usage after that prompt.
            if (state.currentEpochSteers().any { it.hasUserMessage() }) return
            compact(
                state = state,
                trigger = CompactionTrigger.Auto,
                reason = CompactionReason.ContextLimit,
                phase = CompactionPhase.MidTurn,
            )
        }
    }

    private suspend fun handleEmptySteerResume(
        state: KodexAgentState,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Acp,
        clientConfig: AcpClientConfig,
        leaseControls: StateFlow<List<TurnControlEnvelope>>,
        hadResumeControl: Boolean,
    ) {
        val hasUnansweredPrompt = state.state.value == KodexAgentStateValue.UserMessage
        if (!hadResumeControl && !hasUnansweredPrompt) return

        if (runner.externalSessionId != null) {
            val (externalSessionId, seedPrefix) = attachOrRebuildSession(
                state = state,
                settings = settings,
                runner = runner,
                clientConfig = clientConfig,
                seedBeforeIndex = state.latestIndex.value,
            )
            val continuationParts = if (seedPrefix.isNullOrBlank()) {
                listOf(AcpPromptPart.Text(AcpRecoveryContinuationPrompt))
            } else {
                listOf(
                    AcpPromptPart.Text(seedPrefix),
                    AcpPromptPart.Text(AcpRecoveryContinuationPrompt),
                )
            }
            val latestUsage = executeStreamingPrompt(
                state = state,
                clientConfig = clientConfig,
                externalSessionId = externalSessionId,
                parts = continuationParts,
                leaseControls = leaseControls,
            )
            maybeAutoCompact(state, latestUsage)
            return
        }

        val seedPrompt = buildSeedPromptFromActiveWindow(state, state.latestIndex.value)
        if (seedPrompt.isNullOrBlank()) return
        val attached = handle.ensureAttached(
            clientConfig = clientConfig,
            cwd = settings.cwd,
            expectedExternalSessionId = null,
            configOverrides = runner.configOverrides,
        )
        check(attached is AcpAttachResult.Created) { "Expected fresh ACP session creation." }
        persistExternalSessionId(state, attached.externalSessionId)
        val latestUsage = executeStreamingPrompt(
            state = state,
            clientConfig = clientConfig,
            externalSessionId = attached.externalSessionId,
            parts = listOf(AcpPromptPart.Text(seedPrompt)),
            leaseControls = leaseControls,
        )
        maybeAutoCompact(state, latestUsage)
    }

    private suspend fun attachOrRebuildSession(
        state: KodexAgentState,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Acp,
        clientConfig: AcpClientConfig,
        seedBeforeIndex: Int,
    ): Pair<String, String?> {
        val attached = handle.ensureAttached(
            clientConfig = clientConfig,
            cwd = settings.cwd,
            expectedExternalSessionId = runner.externalSessionId,
            configOverrides = runner.configOverrides,
        )
        return when (attached) {
            is AcpAttachResult.Reused, is AcpAttachResult.Resumed ->
                attached.externalSessionId to null

            is AcpAttachResult.Created -> {
                persistExternalSessionId(state, attached.externalSessionId)
                val seed = if (seedBeforeIndex >= 0) {
                    buildSeedPromptFromActiveWindow(state, seedBeforeIndex)
                } else {
                    null
                }
                attached.externalSessionId to seed
            }

            AcpAttachResult.ExternalMissing -> {
                AcpDriverLogger.info {
                    "ACP external session ${runner.externalSessionId} missing; advancing window and rebuilding."
                }
                advanceWindowAndClearExternalSession(state)
                val rebuilt = handle.ensureAttached(
                    clientConfig = clientConfig,
                    cwd = settings.cwd,
                    expectedExternalSessionId = null,
                    configOverrides = runner.configOverrides,
                )
                check(rebuilt is AcpAttachResult.Created) { "Expected fresh ACP session after ExternalMissing." }
                persistExternalSessionId(state, rebuilt.externalSessionId)
                val seed = if (seedBeforeIndex >= 0) {
                    buildSeedPromptFromActiveWindow(state, seedBeforeIndex)
                } else {
                    null
                }
                rebuilt.externalSessionId to seed
            }
        }
    }

    private suspend fun executeStreamingPrompt(
        state: KodexAgentState,
        clientConfig: AcpClientConfig,
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        leaseControls: StateFlow<List<TurnControlEnvelope>>,
    ): AcpContextUsage? {
        val isAgy = isAgyCommand(clientConfig.command)
        val turnMutex = Mutex()
        val thoughtBuf = StringBuilder()
        val messageBuf = StringBuilder()
        val toolCallJson = linkedMapOf<String, JsonObject>()
        val activePendingTools = linkedMapOf<String, PendingAcpToolCall>()
        var latestUsage: AcpContextUsage? = null
        var emittedFinalAssistant = false
        var activeStreamKind: AgentStreamKind? = null
        var activeStreamFlow: MutableSharedFlow<AgentStreamEvent>? = null

        return state.withStreamingTurn {
            val turnScope: StreamingTurnScope = this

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
                    val text = thoughtBuf.toString()
                    thoughtBuf.clear()
                    commits += StableReasoning(
                        item = ResponseItem.Reasoning(
                            summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = text)),
                        ),
                    )
                }
                if (messageBuf.isNotEmpty()) {
                    val text = messageBuf.toString()
                    messageBuf.clear()
                    val phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary
                    if (finalMessage) emittedFinalAssistant = true
                    commits += StableAssistantMessage(
                        phase = phase,
                        content = listOf(ContentItem.OutputText(text = text)),
                    )
                }
                if (activeStreamFlow != null) {
                    activeStreamKind = null
                    activeStreamFlow = null
                    turnScope.finishOutput()
                }
                if (commits.isNotEmpty()) {
                    turnScope.commitInFlight(commits)
                }
            }

            handle.setUpdateHandler { update ->
                turnMutex.withLock {
                    applyBridgeUpdate(
                        state = state,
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

            try {
                val result = handle.prompt(
                    externalSessionId,
                    parts,
                    leaseControls.map { controls -> controls.filter { it.isUserSteer() } }
                        .distinctUntilChanged().filter { it.isNotEmpty() }.map { },
                ) {
                    // The mirror can still contain inputs just consumed for this prompt.
                    // Verify the current queue/epoch and the durable ask snapshot before writing.
                    val queued = state.currentEpochSteers()
                    queued.any { it.hasUserMessage() } &&
                        queued.none { steer -> steer.events.any { it is StableAskUserEvent } } &&
                        state.storage.getAskUsersAt(state.storage.latestIndex()).none { it.answer == null }
                }
                turnMutex.withLock {
                    val effectiveUsage = latestUsage ?: result.usage
                    latestUsage = effectiveUsage
                    if (activePendingTools.isNotEmpty()) {
                        flushBuffers(finalMessage = false)
                        val healed = activePendingTools.values.map { pending ->
                            pending.toFailedStableToolCall("tool call did not complete before turn ended")
                        }
                        activePendingTools.clear()
                        turnScope.commitInFlight(healed + UnstableSnapshot(emptyList()))
                    }

                    val hasFinalText = messageBuf.isNotEmpty()
                    flushBuffers(finalMessage = true)

                    val stopReason = result.stopReason
                    val aborted = when {
                        stopReason == "cancelled" -> StableTurnAborted(
                            reason = TurnAbortReason.Cancelled,
                            message = "ACP turn cancelled.",
                            rawStopReason = stopReason,
                        )
                        !hasFinalText && !emittedFinalAssistant -> StableTurnAborted(
                            reason = TurnAbortReason.NonMessageStop,
                            message = "ACP turn stopped with reason: $stopReason",
                            rawStopReason = stopReason,
                        )
                        else -> null
                    }

                    val trailing = mutableListOf<AgentCommit>()
                    // agy reports per-prompt outputTokens, including thoughtTokens. Unlike
                    // usage_update, this is a generation count, not context-window usage.
                    val outputTokens = result.outputTokens
                    val elapsedNanoseconds = result.elapsedNanoseconds
                    val measuredResponse = if (isAgy && aborted == null && stopReason == "end_turn" &&
                        outputTokens != null && elapsedNanoseconds != null
                    ) {
                        val previousMeta = if (effectiveUsage == null) {
                            state.storage.getLlmRequestMetaAtOrNull(state.storage.latestIndex())
                        } else {
                            null
                        }
                        val contextTokens = effectiveUsage?.used ?: previousMeta?.totalTokens
                        contextTokens?.let {
                            LlmRequestMeta.Response(
                                totalTokens = it,
                                elapsedNanoseconds = elapsedNanoseconds,
                                outputTokens = outputTokens,
                                contextWindowTokens = effectiveUsage?.normalizedContextWindowTokens()
                                    ?: previousMeta?.contextWindowTokens,
                                timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
                            )
                        }
                    } else {
                        null
                    }
                    if (measuredResponse != null) {
                        trailing += measuredResponse
                    } else if (effectiveUsage != null) {
                        trailing += LlmRequestMeta.Usage(
                            totalTokens = effectiveUsage.used,
                            contextWindowTokens = effectiveUsage.normalizedContextWindowTokens(),
                        )
                    }
                    if (aborted != null) trailing += aborted
                    if (trailing.isNotEmpty()) {
                        turnScope.commitInFlight(trailing)
                    }
                }
                latestUsage
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    turnMutex.withLock {
                        flushBuffers(finalMessage = false)
                        val cleanup = mutableListOf<AgentCommit>()
                        if (activePendingTools.isNotEmpty()) {
                            for (pending in activePendingTools.values) {
                                cleanup += pending.toFailedStableToolCall("cancelled")
                            }
                            activePendingTools.clear()
                            cleanup += UnstableSnapshot(emptyList())
                        }
                        // Do not seal the timeline with TurnAborted here: graceful shutdown hands the
                        // lease back to TurnWatchdog via releaseTurnForRecovery, while explicit user Stop
                        // commits TurnAborted(Cancelled) inside KodexAgentRuntimeComposition.onStopped.
                        if (cleanup.isNotEmpty()) {
                            runCatching { turnScope.commitInFlight(cleanup) }
                        }
                    }
                }
                throw cancelled
            } catch (failure: Throwable) {
                val disconnected = !handle.isAttached ||
                    failure is RecoverableTurnInterruptionException ||
                    AcpBridgeHandle.isDisconnectError(failure)
                withContext(NonCancellable) {
                    turnMutex.withLock {
                        flushBuffers(finalMessage = false)
                        val cleanup = mutableListOf<AgentCommit>()
                        if (activePendingTools.isNotEmpty()) {
                            for (pending in activePendingTools.values) {
                                cleanup += pending.toFailedStableToolCall("interrupted")
                            }
                            activePendingTools.clear()
                            cleanup += UnstableSnapshot(emptyList())
                        }
                        if (!disconnected) {
                            cleanup += StableTurnAborted(
                                reason = TurnAbortReason.Failed,
                                message = failure.message ?: "ACP turn failed.",
                            )
                        }
                        if (cleanup.isNotEmpty()) {
                            runCatching { turnScope.commitInFlight(cleanup) }
                        }
                    }
                    if (disconnected) {
                        runCatching { handle.closeBridge() }
                    }
                }
                if (disconnected) {
                    throw (failure as? RecoverableTurnInterruptionException
                        ?: RecoverableTurnInterruptionException(
                            failure.message ?: "ACP bridge disconnected.",
                            failure,
                        ))
                }
                throw failure
            } finally {
                handle.setUpdateHandler(null)
            }
        }
    }

    private suspend fun applyBridgeUpdate(
        state: KodexAgentState,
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
                        state.createAskUser(args, AskUserDeliveryMode.SteerTurn)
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
                        val updatedOverrides = runner.configOverrides.toMutableMap()
                        for (opt in opts) {
                            if (opt.currentValue.isNotBlank()) {
                                updatedOverrides[opt.id] = opt.currentValue
                            }
                        }
                        if (updatedOverrides == runner.configOverrides) current
                        else current.copy(runner = runner.copy(configOverrides = updatedOverrides))
                    }
                }
            }

            "session_info_update" -> {
                val title = obj.stringField("title")?.takeIf { it.isNotBlank() } ?: return
                runCatching { onAutoTitleUpdate(title) }
            }
        }
    }

    override suspend fun compact(
        state: KodexAgentState,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val committedIndex = state.withCompactingTurn { snapshotIndex, currentSettings ->
            val runner = currentSettings.runner as? AgentRunnerSettings.Acp
                ?: error("AcpBridgeTurnDriver.compact invoked for non-ACP runner: ${currentSettings.runner}")
            val retainedItems = state.storage.buildCompactionRetainedItems(snapshotIndex)
            val summary = buildAcpCompactionSummary(state, currentSettings, runner, snapshotIndex)
            StableSummaryCompaction(
                summary = summary,
                retainedItems = retainedItems,
            )
        }
        handle.closeBridge()
        return committedIndex
    }

    override suspend fun produceHandoffSummary(
        state: KodexAgentState,
        snapshotIndex: Int,
    ): String {
        val currentSettings = state.storage.getSettingsAt(snapshotIndex)
        val runner = currentSettings.runner as? AgentRunnerSettings.Acp
            ?: return buildDeterministicWindowSummary(state, snapshotIndex)
        return buildAcpCompactionSummary(state, currentSettings, runner, snapshotIndex)
    }

    private suspend fun buildAcpCompactionSummary(
        state: KodexAgentState,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Acp,
        latestIndex: Int,
    ): String {
        val clientConfig = configService.getClientConfig(runner.clientConfigId)
        val externalSessionId = runner.externalSessionId
        if (clientConfig != null && externalSessionId != null &&
            envProvider.resolveEnvironmentById(clientConfig.environmentId)?.online == true
        ) {
            val liveSummary = runCatching {
                val attached = handle.ensureAttached(
                    clientConfig = clientConfig,
                    cwd = settings.cwd,
                    expectedExternalSessionId = externalSessionId,
                    configOverrides = runner.configOverrides,
                )
                if (attached is AcpAttachResult.ExternalMissing) return@runCatching null
                val collected = StringBuilder()
                handle.setUpdateHandler { update ->
                    if (update.updateType == "agent_message_chunk") {
                        val text = (update.updateObject["content"] as? JsonObject)?.stringField("text")
                        if (!text.isNullOrEmpty()) collected.append(text)
                    }
                }
                try {
                    handle.prompt(attached.externalSessionId, listOf(AcpPromptPart.Text(AcpCompactionSummaryPrompt)))
                } finally {
                    handle.setUpdateHandler(null)
                }
                collected.toString().trim().takeIf { it.isNotBlank() }
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                AcpDriverLogger.warn(failure) { "Live ACP compaction summary failed; falling back to local transcript summary." }
            }.getOrNull()
            if (liveSummary != null) return liveSummary
        }
        return buildDeterministicWindowSummary(state, latestIndex)
    }

    override suspend fun setConfigOption(
        state: KodexAgentState,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        val settings = state.currentSettings()
        val runner = settings.runner as? AgentRunnerSettings.Acp
            ?: error("Cannot set ACP config option on a non-ACP session.")
        val clientConfig = configService.getClientConfig(runner.clientConfigId)
            ?: throw AcpClientUnavailableException(runner.clientConfigId)
        val (resolvedExternalId, updatedOptions) = handle.setConfigOption(
            clientConfig = clientConfig,
            cwd = settings.cwd,
            externalSessionId = runner.externalSessionId,
            configOverrides = runner.configOverrides,
            configId = configId,
            value = value,
        )
        state.modify { storage ->
            val current = storage.getSettingsAt(storage.latestIndex())
            val currentRunner = current.runner as? AgentRunnerSettings.Acp ?: return@modify
            val nextOverrides = currentRunner.configOverrides + (configId to value)
            val nextSettings = current.copy(
                runner = currentRunner.copy(
                    configOverrides = nextOverrides,
                    externalSessionId = resolvedExternalId,
                ),
            )
            if (nextSettings != current) {
                storage.commit(listOf(nextSettings), clock.now())
            }
        }
        return updatedOptions
    }

    override suspend fun closeBridge() {
        handle.closeBridge()
    }

    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        handle.onEnvironmentDisconnected(environmentId, generation)
    }

    override fun close() {
        handle.close()
    }

    private suspend fun KodexAgentState.currentSettings(): KodexAgentSettings =
        storage.getSettingsAt(latestIndex.value)

    private suspend fun KodexAgentState.currentEpochSteers(): List<TurnControl.Steer> {
        val epoch = storage.currentFrontier().epoch
        return turnStore.listControls(agentId ?: AgentId(0))
            .mapNotNull { it.control as? TurnControl.Steer }
            .filter { it.targetEpoch == epoch }
    }

    private suspend fun persistExternalSessionId(state: KodexAgentState, externalSessionId: String) {
        state.modify { storage ->
            val current = storage.getSettingsAt(storage.latestIndex())
            val runner = current.runner as? AgentRunnerSettings.Acp ?: return@modify
            if (runner.externalSessionId == externalSessionId) return@modify
            storage.commit(
                listOf(current.copy(runner = runner.copy(externalSessionId = externalSessionId))),
                clock.now(),
            )
        }
    }

    private suspend fun advanceWindowAndClearExternalSession(state: KodexAgentState) {
        state.modify { storage ->
            val current = storage.getSettingsAt(storage.latestIndex())
            val runner = current.runner as? AgentRunnerSettings.Acp ?: return@modify
            storage.commit(
                listOf(
                    current.copy(
                        windowNumber = current.windowNumber + 1,
                        runner = runner.copy(externalSessionId = null),
                    ),
                ),
                clock.now(),
            )
        }
    }
}

private fun TurnControlEnvelope.isUserSteer(): Boolean =
    (control as? TurnControl.Steer)?.hasUserMessage() == true

private fun TurnControl.Steer.hasUserMessage(): Boolean = events.any { it is StableUserMessage }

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

private suspend fun buildSeedPromptFromActiveWindow(
    state: KodexAgentState,
    upToIndex: Int,
): String? {
    if (upToIndex < 0) return null
    val window = state.storage.activeMessageWindowAt(upToIndex)
    val lines = buildList {
        for (commit in window) {
            when (commit) {
                is StableSummaryCompaction -> {
                    add("<previous_session_summary>\n${commit.summary}\n</previous_session_summary>")
                }
                is StableUserMessage -> {
                    val text = commit.content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
                    if (text.isNotBlank()) add("User: $text")
                }
                is StableAssistantMessage -> {
                    val text = commit.content.filterIsInstance<ContentItem.OutputText>().joinToString("\n") { it.text }
                    if (text.isNotBlank()) add("Assistant: $text")
                }
                is StableAcpPlanUpdate -> {
                    val planLines = commit.arguments.plan.joinToString("\n") { "- [${it.status}] ${it.step}" }
                    if (planLines.isNotBlank()) add("Current plan:\n$planLines")
                }
                else -> Unit
            }
        }
    }
    if (lines.isEmpty()) return null
    return "<context_handoff>\n${lines.joinToString("\n\n")}\n</context_handoff>"
}

private suspend fun buildDeterministicWindowSummary(
    state: KodexAgentState,
    latestIndex: Int,
): String {
    if (latestIndex < 0) return "Empty session."
    val window = state.storage.activeMessageWindowAt(latestIndex)
    val parts = buildList {
        for (commit in window) {
            when (commit) {
                is StableSummaryCompaction -> add(commit.summary)
                is StableUserMessage -> {
                    val text = commit.content.filterIsInstance<ContentItem.InputText>().joinToString(" ") { it.text }.trim()
                    if (text.isNotEmpty()) add("User: ${text.take(600)}")
                }
                is StableAssistantMessage -> {
                    val text = commit.content.filterIsInstance<ContentItem.OutputText>().joinToString(" ") { it.text }.trim()
                    if (text.isNotEmpty()) add("Assistant: ${text.take(800)}")
                }
                is StableAcpToolCall -> {
                    add("Tool [${commit.status}]: ${commit.title}")
                }
                else -> Unit
            }
        }
    }
    return if (parts.isEmpty()) "No prior conversation content." else parts.takeLast(24).joinToString("\n\n")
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
