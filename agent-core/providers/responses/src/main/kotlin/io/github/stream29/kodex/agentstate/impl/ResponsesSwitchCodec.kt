package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySource
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.SwitchReplayDecision
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.historyReadInstruction
import io.github.stream29.kodex.agentstorage.contract.ext.handoffProgressAt
import io.github.stream29.kodex.agentstorage.contract.ext.withHandoffProgress
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val OpenAiResponsesProtocol.supportsContinuation: Boolean
    get() = this != OpenAiResponsesProtocol.DeepSeekResponses

internal data class ResponsesRequestInput(
    val instructions: String,
    val input: List<ResponseItem.HistoryItem>,
    val tools: List<ToolSpec>,
) {
    fun cost(protocol: OpenAiResponsesProtocol): Long = estimateResponsesInputTokens(input, instructions, tools, protocol)
}

/** Check the exact row and derive the budget from the same snapshot as the request credentials. */
internal fun ProviderExecutionTarget?.executionBudget(
    config: AgentProviderConfig.Responses,
    sessionLimit: Long?,
    fallback: (AgentProviderConfig.Responses, Long?) -> Long?,
): Long? {
    val catalog = this?.baseModels ?: return fallback(config, sessionLimit)
    val info = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
        val exact = exactModelOrNull(catalog, config.model, modelOverrides)
        if (exact == null || config.reasoningEffort !in exact.availableReasoningEfforts(protocol) ||
            config.serviceTier !in exact.availableServiceTiers(protocol)
        ) {
            throw ProviderUnavailableException(providerId, "The selected model, reasoning effort or service tier is unavailable.")
        }
        exact
    } else resolveModelInfo(catalog, config.model, modelOverrides)
    return info.compactionThreshold(sessionLimit)
}

internal data class ResponsesReplayCursor(
    val cursor: ContinuationCursor.Responses,
    val suffix: List<AgentCommit>,
)

/**
 * Resolves an eligible stored Responses chain. Legacy turnState is not a stored chain and
 * cannot prove its original route; only the live Turn session can reuse routing state.
 * Shared by [ResponsesLlmProvider] and [ResponsesSwitchCodec].
 */
internal fun resolveResponsesReplayCursor(
    cursor: ContinuationCursor,
    suffix: List<AgentCommit>,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ResponsesReplayCursor? {
    val responsesCursor = (cursor as? ContinuationCursor.Responses)
        ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) }
        ?: return null
    if (suffix.any { it.invalidatesContinuation || it is StableServerToolSearch }) {
        return null
    }
    if (!usePreviousResponseId || responsesCursor.previousResponseId.isNullOrBlank()) return null
    return ResponsesReplayCursor(responsesCursor.copy(turnState = null), suffix)
}

/**
 * Projects the exact input items for the next Responses request: incremental suffix (dropping
 * already-seen tool calls) only when [usePreviousResponseId] is true and `previousResponseId` is
 * present; otherwise the full replay prefix plus projected active window.
 */
internal suspend fun projectResponsesRequestInput(
    settings: KodexAgentSettings,
    window: suspend () -> List<AgentCommit>,
    incremental: ResponsesReplayCursor?,
    usePreviousResponseId: Boolean,
    prefix: List<ResponseItem.HistoryItem>,
    tools: List<ToolSpec>,
    protocol: OpenAiResponsesProtocol,
): ResponsesRequestInput {
    if (protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
        val projection = ModelHistoryProjection()
        val input = if (usePreviousResponseId && !incremental?.cursor?.previousResponseId.isNullOrBlank()) {
            projection.project(incremental.suffix).dropSeenToolCalls()
        } else prefix + projection.project(window())
        return ResponsesRequestInput(settings.instructions, input, tools)
    }
    val runner = settings.runner as AgentRunnerSettings.Responses
    if (runner.include.isNotEmpty() || runner.text.verbosity != OpenAiVerbosity.Medium ||
        runner.toolChoice != ToolChoice.Auto && runner.toolChoice != ToolChoice.None ||
        tools.any { tool ->
            when (tool) {
                is ResponsesApiTool -> tool.deferLoading == true
                is FreeformTool -> tool.name != ApplyPatchTools.Name
                else -> true
            }
        }
    ) throw ReplayProjectionFailure(-1, "Unsupported DeepSeek request options or tools.")
    val instructions = mutableListOf(settings.instructions)
    val input = buildList {
        for (item in prefix) {
            if (item is ResponseItem.Message && item.role == MessageRole.Developer) {
                for (part in item.content) {
                    instructions += (part as? ContentItem.InputText)?.text
                        ?: throw ReplayProjectionFailure(-1, "Developer prefix must contain text only.")
                }
            } else add(item)
        }
        addAll(projectDeepSeekHistory(window(), runner.providerConfig.model))
    }
    return ResponsesRequestInput(instructions.filter { it.isNotBlank() }.joinToString("\n\n"), input, tools)
}

/** The response ID already carries the tool calls; only their newly committed results are input. */
internal fun List<ResponseItem.HistoryItem>.dropSeenToolCalls(): List<ResponseItem.HistoryItem> =
    filterNot { it is ResponseItem.ToolCall }

/** Recovery only changes the prefix up to [handoff]'s original switch position. */
internal data class SwitchRecovery(
    val handoff: StableSwitchHandoff,
    val newInput: List<AgentCommit>,
    val resume: List<ResponseItem.HistoryItem>,
    val prefix: List<ResponseItem.HistoryItem>,
    val rejectedTokens: Long,
    val upstream: Boolean,
    val reason: String,
    val reserveCompression: suspend () -> Unit,
)

internal class ResponsesSwitchCodec(
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val client: OpenAiClient,
    private val tools: List<ToolSpec>,
    private val storeResponses: Boolean = false,
    private val defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
    private val prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    private val deliveredPrefix: (String) -> List<ResponseItem.HistoryItem>?,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        if (!storeResponses) return false
        if (continuation !is ContinuationCursor.Responses ||
            continuation.previousResponseId.isNullOrBlank() ||
            !continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) ||
            !continuation.matchesResponsesBinding(target.providerConfig, target.cwd)
        ) return false
        val resolve = providerResolver ?: return defaultProtocol.supportsContinuation
        val binding = resolve(continuation.providerId) ?: throw ProviderUnavailableException(continuation.providerId)
        return binding.protocol.supportsContinuation
    }

    override suspend fun validateReplay(
        replay: SwitchReplayInput,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayDecision {
        val config = targetSettings.runner.providerConfig as? AgentProviderConfig.Responses
            ?: return SwitchReplayRejection(
                SwitchReplayFailure.IncompatibleHistory,
                "A Responses replay requires a Responses target.",
            )
        val resolved = providerResolver?.invoke(config.providerId) ?: throw ProviderUnavailableException(config.providerId)
        return select(replay, targetSettings, nativeCheckpointProviderId, resolved, null)
    }

    internal suspend fun select(
        replay: SwitchReplayInput,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
        resolved: ProviderExecutionTarget,
        recovery: SwitchRecovery?,
    ): SwitchReplayDecision {
        val config = targetSettings.runner.providerConfig as AgentProviderConfig.Responses
        val protocol = resolved.protocol
        val budget = resolved.executionBudget(config, targetSettings.autoCompactionTokenLimit, contextBudgetTokens)
        val source = replay.source
        val prior = recovery?.handoff
        val through = prior?.through
        val newInput = recovery?.newInput.orEmpty()
        val resume = recovery?.resume.orEmpty()
        val renderedPrefix = recovery?.prefix ?: if (replay.validateTurnPrefix) prefix(targetSettings) else emptyList()
        val reasons = mutableListOf<String>()
        val forced = recovery?.upstream == true
        val retries = (prior?.retriesRemaining ?: MAX_RETRIES) - if (forced) 1 else 0
        var compressionUsed = prior?.compressionUsed == true
        var failure = SwitchReplayFailure.ContextBudgetExceeded
        fun reject(): SwitchReplayRejection = SwitchReplayRejection(failure, reasons.joinToString("; "))
        if (recovery != null) reasons += "${prior?.mode}: ${recovery.reason} (${recovery.rejectedTokens} estimated tokens)"
        if (retries < 0) return reject()
        // A previous_response_id changes transport, not the effective context held by the model.
        suspend fun cost(window: List<AgentCommit>): Long {
            val request = projectResponsesRequestInput(
                targetSettings, { window + newInput }, null, false, renderedPrefix, tools, protocol,
            )
            return if (resume.isEmpty()) request.cost(protocol)
            else request.copy(input = request.input + resume).cost(protocol)
        }
        fun fits(tokens: Long): Boolean = budget == null || tokens <= budget
        fun smaller(tokens: Long): Boolean = recovery == null || tokens < recovery.rejectedTokens
        fun projected(window: List<AgentCommit>, progress: List<StableMessageCommit>): List<AgentCommit> {
            if (progress.isEmpty()) return window
            val boundary = through ?: HistoryPosition(checkNotNull(source).throughIndex + 1, Int.MAX_VALUE)
            val marker = StableSwitchHandoff(SwitchMode.Replay, 0, through = boundary, progress = progress)
            return window.mapIndexed { i, item -> IndexedAgentCommit(0, item, ordinal = i) }
                .withHandoffProgress(marker).map { it.commit }
        }
        fun selected(
            mode: SwitchMode,
            checkpoint: CompactionCheckpoint? = null,
            clipped: List<HistoryPosition> = emptyList(),
            progress: List<StableMessageCommit> = emptyList(),
        ): SwitchReplaySelection = SwitchReplaySelection(
            continuationReused = mode == SwitchMode.Continue,
            handoff = StableSwitchHandoff(
                mode, retries, through, clipped, compressionUsed, progress = progress,
                rejectedTokens = recovery?.rejectedTokens,
                reason = reasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
            ),
            checkpoint = checkpoint,
            validateRetention = { batch ->
                val replacement = batch.filterIsInstance<CompactionCheckpoint>().singleOrNull()
                val view = if (replacement != null) {
                    if (replacement is StableSummaryCompaction && replacement.handoff?.readHistory == true) {
                        val history = checkNotNull(source)
                        listOf(replacement.copy(summary = history.storage.historyReadInstruction(
                            through ?: HistoryPosition(Int.MAX_VALUE, Int.MAX_VALUE), history.revertClock,
                        )))
                    } else listOf(replacement)
                } else {
                    val marker = batch.filterIsInstance<StableSwitchHandoff>().single()
                    val changed = replay.window.toMutableList()
                    for ((i, row) in replay.persisted.withIndex()) {
                        if (row.position in marker.clipped) changed[i] = checkNotNull(row.clippedToolOrNull())
                    }
                    projected(changed, marker.progress)
                }
                val tokens = cost(view)
                check(fits(tokens) && smaller(tokens)) { "Updated progress exceeds the selected context window." }
            },
            verifyTarget = {
                currentCoroutineContext().ensureActive()
                if ((providerResolver != null && providerResolver.invoke(config.providerId) != resolved) ||
                    resolved.executionBudget(config, targetSettings.autoCompactionTokenLimit, contextBudgetTokens) != budget
                ) throw ProviderUnavailableException(config.providerId, "Switch target changed during preparation.")
            },
        )
        val fixed = try {
            cost(emptyList())
        } catch (error: ReplayProjectionFailure) {
            return SwitchReplayRejection(error.reason, error.message.orEmpty())
        }
        if (!fits(fixed)) {
            reasons += "Required prefix, tools and new input need $fixed tokens; budget is $budget"
            return reject()
        }
        val cursor = replay.incremental?.takeIf { protocol.supportsContinuation }?.let { inc ->
            resolveResponsesReplayCursor(
                cursor = inc.continuation,
                suffix = inc.suffix,
                settings = targetSettings,
                usePreviousResponseId = storeResponses,
            )
        }?.takeIf { candidate ->
            replay.validateTurnPrefix &&
                candidate.cursor.previousResponseId?.let(deliveredPrefix) == renderedPrefix
        }
        val canReadHistory = source?.storage?.agentId != null &&
            (targetSettings.runner as AgentRunnerSettings.Responses).toolChoice != ToolChoice.None &&
            tools.any { it is ResponsesApiTool && it.name == "spawn_terminal" }
        val needsHistoryTool = replay.window.any { it is CompactionCheckpoint && it.handoff?.readHistory == true }
        val checkpoints = replay.window.filterIsInstance<StableContextCompaction>()
        val unreadable = prior?.unreadableNativeCheckpoint == true
        val readable = checkpoints.isEmpty() || (!unreadable && protocol.supportsContinuation &&
            checkpoints.all { it.encryptedContent.isNotBlank() } &&
            canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved.target))
        val directProgress = prior?.progress ?: if (replay.fromAcp && source != null) {
            source.storage.handoffProgressAt(source.throughIndex, source.revertClock, nativeOnly = true)
        } else emptyList()
        val full = if (needsHistoryTool && !canReadHistory) {
            reasons += "The previous history instruction requires an unavailable tool"
            null
        } else if (!readable) {
            failure = SwitchReplayFailure.UnreadableNativeCheckpoint
            reasons += "Provider '${config.providerId}' cannot replay the active encrypted checkpoint"
            null
        } else try {
            cost(projected(replay.window, directProgress))
        } catch (error: ReplayProjectionFailure) {
            // Never hide invalid settings, new input, or broken pairings behind a history read.
            val old = replay.window.getOrNull(error.position)
            if (old == null || !old.isPrivateReplayItem()) {
                return SwitchReplayRejection(error.reason, error.message.orEmpty())
            }
            failure = error.reason
            reasons += error.message.orEmpty()
            null
        }
        if (prior == null && cursor != null && (!needsHistoryTool || canReadHistory) &&
            (readable || !cursor.cursor.previousResponseId.isNullOrBlank()) && (full == null || fits(full))
        ) return selected(SwitchMode.Continue)
        if (full != null && prior == null) {
            if (fits(full)) return selected(SwitchMode.Replay, progress = directProgress)
            reasons += "Replay needs $full tokens; budget is $budget"
        }
        val tryIntermediate = !forced || retries > 0
        if (full != null && canReadHistory && tryIntermediate && (prior == null || prior.mode <= SwitchMode.Clip)) {
            // Each result is already paired in the durable commit. Preserve the unfinished tail.
            val lastWork = replay.persisted.indexOfLast {
                it.commit is AgentCommit.CompletedTool || it.commit is StableFallbackJsonTool ||
                    it.commit is StableAssistantMessage || it.commit is StableAcpToolCall
            }
            val clipped = prior?.clipped.orEmpty().toMutableSet()
            val view = replay.window.toMutableList()
            val progress = if (prior?.mode == SwitchMode.Clip) prior.progress
            else source.storage.handoffProgressAt(source.throughIndex, source.revertClock, nativeOnly = false)
            var estimate = cost(projected(view, progress))
            for ((i, row) in replay.persisted.withIndex()) {
                if (i >= lastWork) break
                if (row.position in clipped) continue
                val replacement = row.clippedToolOrNull() ?: continue
                val replacementTokens = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
                    try {
                        estimateHistoryItemsTokens(projectDeepSeekHistory(listOf(replacement), config.model))
                    } catch (_: ReplayProjectionFailure) {
                        // A successful patch may be replaced by a developer note the target cannot express.
                        continue
                    }
                } else estimateResponsesSuffixTokens(listOf(replacement), protocol)
                val benefit = estimateResponsesSuffixTokens(listOf(row.commit), protocol) - replacementTokens
                if (benefit <= 0) continue
                view[i] = replacement
                clipped += row.position
                estimate -= benefit
                if (fits(estimate) && smaller(estimate)) {
                    val actual = cost(projected(view, progress))
                    if (fits(actual) && smaller(actual)) return selected(SwitchMode.Clip, clipped = clipped.toList(), progress = progress)
                    estimate = actual
                }
            }
            reasons += "No sufficient closed-tool reduction"
        }
        if (source == null) return reject()
        val lastAnswer = source.storage.getLastCommitsIn(
            0..source.throughIndex, setOf(AgentCommitType.AssistantMessageFinal), 1, source.revertClock,
        ).lastOrNull()
        val work = source.unfinishedWork(lastAnswer?.position) + replay.window.drop(replay.persisted.size)
        val required = work.filterIsInstance<CompactionRetainedItem>().filter {
            it.commitType in AgentCommitType.InboundSteerTypes
        }
        val retained = source.storage.buildCompactionRetainedItems(source.throughIndex, source.revertClock, required)
        val mode = resolved.compactionMode
        if (tryIntermediate && !compressionUsed && (mode != ResponsesCompactionMode.Disabled || unreadable) &&
            (prior == null || prior.mode < SwitchMode.Compact)
        ) {
            val boundary = SwitchBoundary(through)
            // Ordinary self-heal already permits one plaintext reconstruction for an
            // explicitly rejected checkpoint. Never pass the offending opaque item to /compact.
            val recoveryMode = if (unreadable) {
                (mode as? ResponsesCompactionMode.LocalSummary) ?: ResponsesCompactionMode.LocalSummary()
            } else mode
            val invoke: (suspend () -> CompactionCheckpoint)? = when (recoveryMode) {
                is ResponsesCompactionMode.LocalSummary -> {
                    val history = if (checkpoints.isNotEmpty() || needsHistoryTool) {
                        readPlaintextCommitsForHandoff(source.storage, source.throughIndex, source.revertClock) +
                            replay.window.drop(replay.persisted.size)
                    } else replay.window
                    val model = recoveryMode.summaryModel ?: config.model
                    val deepSeek = protocol == OpenAiResponsesProtocol.DeepSeekResponses
                    val row = if (deepSeek) exactModelOrNull(
                        resolved.baseModels ?: protocol.builtInCatalog, model, resolved.modelOverrides,
                    ) else null
                    val effort = if (deepSeek) row?.defaultReasoningLevel?.takeIf {
                        it in row.availableReasoningEfforts(protocol)
                    } else ReasoningEffort.Low
                    val items = try {
                        if (deepSeek) projectDeepSeekHistory(history.withoutStructuredProgress(), model, summary = true)
                        else projectPlaintextHistoryForCompaction(history)
                    } catch (error: ReplayProjectionFailure) {
                        reasons += "Summary projection failed: ${error.message}"
                        emptyList()
                    }
                    val modelLimit = if (deepSeek) row?.compactionThreshold(null)
                    else resolved.executionBudget(config.copy(model = model), null, contextBudgetTokens)
                    val limit = if (recovery?.upstream == true && model == config.model) {
                        minOf(modelLimit ?: Long.MAX_VALUE, recovery.rejectedTokens - 1)
                    } else modelLimit
                    if (effort == null) {
                        reasons += "Summary model '$model' has no usable default effort"
                        null
                    } else if (items.isEmpty()) {
                        reasons += "Summary input unavailable"
                        null
                    } else suspend {
                        StableSummaryCompaction(
                            requestLocalCompactionSummary(client, resolved.target, model, items, effort, budget = limit),
                            retained, boundary,
                        )
                    }
                }
                ResponsesCompactionMode.RemoteV2 -> {
                    val input = if (!needsHistoryTool && readable && protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
                        ModelHistoryProjection().project(replay.window.withoutStructuredProgress())
                    } else emptyList()
                    val limit = resolved.executionBudget(config, null, contextBudgetTokens)
                    val estimate = estimateResponsesInputTokens(input, targetSettings.instructions, tools, protocol) + 1
                    if (input.isEmpty() || (limit != null && estimate > limit)) {
                        reasons += "Remote compaction input unavailable or too large ($estimate tokens; limit $limit)"
                        null
                    } else suspend {
                        val metadata = targetSettings.toResponsesMetadata(
                            CodexResponsesRequestKind.Compaction(CompactionTurnMetadata(
                                CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionImplementation.ResponsesCompactionV2,
                                CompactionPhase.PreTurn, CompactionStrategy.Memento,
                            )), source.storage.fallbackThreadId(targetSettings),
                        ).copy(threadSource = "user", turnTrigger = "user")
                        val request = targetSettings.toResponsesApiRequest(
                            input + ResponseItem.CompactionTrigger, metadata.toCodexClientMetadata(), tools,
                            previousResponseId = null,
                        )
                        val result = client.createRemoteCompactionV2Response(request, resolved.target).compactionOutput
                        require(result.encryptedContent.isNotBlank()) { "Missing encrypted checkpoint." }
                        StableContextCompaction(result.id, result.encryptedContent, retained, boundary)
                    }
                }
                ResponsesCompactionMode.Disabled -> null
            }
            if (invoke != null) {
                source.requireCurrent()
                recovery?.reserveCompression?.invoke()
                compressionUsed = true
                val result = try {
                    invoke()
                } catch (error: Exception) {
                    if (error is CancellationException || error is RevertClockMismatchException ||
                        error is MainTrackFrontierMismatchException || error.isProviderWriteOwnershipLost()
                    ) throw error
                    currentCoroutineContext().ensureActive()
                    reasons += "Compaction failed: ${openAiFailureSummary(error)}"
                    null
                }
                if (result != null) {
                    try {
                        val tokens = cost(listOf(result))
                        if (fits(tokens) && smaller(tokens)) return selected(SwitchMode.Compact, result)
                        reasons += "Compaction with retained items needs $tokens tokens"
                    } catch (error: ReplayProjectionFailure) {
                        reasons += "Compaction projection failed: ${error.message}"
                    }
                }
            }
        } else if (mode == ResponsesCompactionMode.Disabled) reasons += "Compaction disabled"
        if (canReadHistory && !needsHistoryTool && prior?.mode != SwitchMode.ReadHistory) {
            val text = source.storage.historyReadInstruction(
                through ?: HistoryPosition(Int.MAX_VALUE, Int.MAX_VALUE), source.revertClock,
            )
            val read = StableSummaryCompaction(text, required, SwitchBoundary(through, readHistory = true))
            val tokens = cost(listOf(read))
            if (fits(tokens) && smaller(tokens)) {
                // The preview is a size bound. Only projection knows the branch, generation and actual batch index.
                return selected(SwitchMode.ReadHistory, read.copy(summary = "Read prior work with kodex agent sql --query."))
            }
            reasons += "Host history instruction and required input need $tokens tokens; budget is $budget"
        } else if (!canReadHistory) {
            reasons += "Host history unavailable: requires an identifiable agent and spawn_terminal"
        }
        // A local extract is not an upstream summary or an instruction to run an unavailable tool.
        val messages = work.filterIsInstance<StableAgentMessage>().mapNotNull { it.recoveryFact() }
        val facts = work.filterNot { it is StableAgentMessage }.mapNotNull { it.recoveryFact() }
        val lastProgress = work.filterIsInstance<StableAssistantMessage>().lastOrNull()?.text
        val warning = "Partial history. ${facts.size} activity records. Do not repeat actions; verify unknown outcomes."
        val currentTodo = retained.filter {
            it is StableMessageCommit && it.todo != null || it is StableAcpPlanUpdate ||
                it is StablePlanUpdate && it.result == StablePlanUpdateResult.Success
        }
        val minimum = StableSummaryCompaction(
            (listOf(warning) + messages).joinToString("\n"), required + currentTodo, SwitchBoundary(through),
        )
        val tokens = cost(listOf(minimum))
        if (fits(tokens) && smaller(tokens)) {
            val previousRequest = lastAnswer?.let { answer ->
                source.storage.getLastCommitsIn(
                    0..answer.index, setOf(AgentCommitType.UserMessage), 1, source.revertClock,
                ).lastOrNull { it.position < answer.position }?.commit as? StableUserMessage
            }
            val details = listOfNotNull(
                facts.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                lastProgress?.takeIf { it.isNotBlank() }?.let { "Last progress: $it" },
                work.filterIsInstance<StableSpawnTerminal>().lastOrNull()?.let {
                    (it.result as? StableSpawnTerminalResult.Output)?.value?.output?.takeIf(String::isNotBlank)
                        ?.let { text -> "Terminal ${it.callId} output:\n$text" }
                },
                (lastAnswer?.commit as? StableAssistantMessage)?.text?.takeIf(String::isNotBlank)
                    ?.let { "Previous answer: $it" },
            )
            var extract = minimum
            for ((i, detail) in details.withIndex()) {
                val richer = extract.copy(summary = "${extract.summary}\n$detail")
                val richerCost = cost(listOf(richer))
                if (fits(richerCost) && smaller(richerCost)) {
                    extract = richer
                } else if (i == 0 && facts.size > 1) {
                    val latest = extract.copy(summary = "${extract.summary}\nLast activity: ${facts.last()}")
                    val latestCost = cost(listOf(latest))
                    if (fits(latestCost) && smaller(latestCost)) extract = latest
                }
            }
            if (previousRequest != null) {
                val withPrior = extract.copy(retainedItems = listOf(previousRequest) + extract.retainedItems)
                val priorCost = cost(listOf(withPrior))
                if (fits(priorCost) && smaller(priorCost)) extract = withPrior
            }
            reasons += "Using a local extract of unfinished work"
            return selected(SwitchMode.ReadHistory, extract)
        }
        reasons += "Cannot reduce required inputs and action records further ($tokens estimated tokens; " +
            "budget ${budget ?: "unknown"}). Choose a larger context window or reduce the configured prefix/tools."
        return reject()
    }

    internal suspend fun canReadNativeCheckpoint(
        originProviderId: String?,
        targetProviderId: String,
        target: ProviderTarget,
    ): Boolean {
        if (originProviderId == targetProviderId) return true
        if (originProviderId == null) return false
        // The origin is only an alias hint. A deleted origin must not veto target-side history recovery.
        val origin = try {
            providerResolver?.invoke(originProviderId)?.target ?: return false
        } catch (failure: ProviderUnavailableException) {
            if (failure.providerId != originProviderId) throw failure
            return false
        }
        // A second provider alias may use the same upstream and encryption scope, even
        // though it must not inherit the original binding's continuation cursor.
        return origin.baseUrl.trimEnd('/') == target.baseUrl.trimEnd('/') &&
            if (origin.chatGptAccountId != null) origin.chatGptAccountId == target.chatGptAccountId
            else target.chatGptAccountId == null && origin.bearerToken == target.bearerToken
    }
}

/** Look behind opaque checkpoints and prior read instructions without replaying completed turns. */
private suspend fun SwitchReplaySource.unfinishedWork(end: HistoryPosition?): List<AgentCommit> {
    return storage.getCommitsIn(
        (end?.index ?: 0)..throughIndex, AgentCommitType.CleanEventTypes, revertClock,
    ).filter { end == null || it.position > end }.map { it.commit }
}

private fun AgentCommit.recoveryFact(): String? = when (this) {
    is StableAgentMessage -> "Agent $author -> $recipient: " + content.joinToString("\n") {
        (it as? AgentMessageInputContent.InputText)?.text ?: "[encrypted content unavailable]"
    }
    is StableTerminalExitedEvent -> "Terminal $name: $status, exit=$exitCode"
    is StableSubagentAskEvent -> notice
    is StableSubagentCompletedEvent -> notice
    is StableSubagentCreatedEvent -> notice
    is StableAcpToolCall -> "External tool $toolCallId ($title): $status"
    is StableSpawnTerminal -> when (val outcome = result) {
        is StableSpawnTerminalResult.Output -> with(outcome.value) {
            "Terminal $callId: ${status ?: "status unknown"}, exit=$exitCode, ref=$terminalId"
        }
        is StableSpawnTerminalResult.Failure -> "Terminal $callId: failed, effects unknown"
    }
    is StablePatch -> "Patch $callId: " +
        if (result is StablePatchToolExecutionResult.Success) "applied" else "failed, verify effects"
    is StableFallbackJsonTool -> "$name $callId: success=${success ?: "unknown"}"
    is AgentCommit.CompletedTool -> "${commitType.wireName} $callId: recorded, details unavailable"
    else -> null
}

private fun AgentCommit.isPrivateReplayItem(): Boolean = when (this) {
    is StableAgentMessage, is StableContextCompaction -> true
    is StableInvalidToolCall -> callId.isNotBlank() && when (val call = invocation) {
        is InvalidToolInvocation.Function -> call.name.isNotBlank() && call.namespace != null
        is InvalidToolInvocation.Custom -> call.name.isNotBlank() &&
            (call.namespace != null || call.name != ApplyPatchTools.Name)
    }
    is StableFallbackJsonTool -> callId.isNotBlank() && name.isNotBlank() && namespace != null
    is AgentCommit.CompletedTool -> callId == null
    else -> false
}

internal fun ContinuationCursor.Responses.matchesResponsesBinding(
    config: AgentProviderConfig,
    cwd: AgentCwd,
): Boolean = config is AgentProviderConfig.Responses &&
    providerId == config.providerId && model == config.model && this.cwd == cwd
