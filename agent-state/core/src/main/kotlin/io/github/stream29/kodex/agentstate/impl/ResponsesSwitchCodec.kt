package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.SwitchReplayDecision
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.historyReadInstruction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ResponsesReplayCursor(
    val cursor: ContinuationCursor.Responses,
    val suffix: List<AgentCommit>,
)

/**
 * Resolves whether a Responses continuation cursor and its post-continuation suffix qualify for
 * incremental replay or turnState reuse under [settings] and [usePreviousResponseId].
 * Shared by [ResponsesLlmProvider] and [ResponsesSwitchCodec].
 */
internal fun resolveResponsesReplayCursor(
    cursor: ContinuationCursor,
    continuationTurnId: String?,
    suffix: List<AgentCommit>,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ResponsesReplayCursor? {
    var responsesCursor = (cursor as? ContinuationCursor.Responses)
        ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) }
        ?: return null
    if (suffix.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes || it is StableServerToolSearch }) {
        return null
    }
    if (!usePreviousResponseId) {
        if (responsesCursor.turnState.isNullOrBlank()) return null
        responsesCursor = responsesCursor.copy(previousResponseId = null)
    }
    if (responsesCursor.turnState != null && continuationTurnId != settings.turnId) {
        if (responsesCursor.previousResponseId.isNullOrBlank()) return null
        responsesCursor = responsesCursor.copy(turnState = null)
    }
    if (responsesCursor.previousResponseId.isNullOrBlank() && responsesCursor.turnState.isNullOrBlank()) {
        return null
    }
    return ResponsesReplayCursor(responsesCursor, suffix)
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
    prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    project: (List<AgentCommit>) -> List<ResponseItem.HistoryItem>,
): List<ResponseItem.HistoryItem> = when {
    usePreviousResponseId && !incremental?.cursor?.previousResponseId.isNullOrBlank() ->
        project(incremental.suffix).dropSeenToolCalls()
    else -> prefix(settings) + project(window())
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
    private val prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    private val deliveredPrefix: (String) -> List<ResponseItem.HistoryItem>?,
    private val project: (List<AgentCommit>) -> List<ResponseItem.HistoryItem>,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        return continuation is ContinuationCursor.Responses &&
            continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) &&
            continuation.matchesResponsesBinding(target.providerConfig, target.cwd)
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
        val resolved = providerResolver?.let { it(config.providerId) ?: throw ProviderUnavailableException(config.providerId) }
        return select(replay, targetSettings, nativeCheckpointProviderId, resolved, null)
    }

    internal suspend fun select(
        replay: SwitchReplayInput,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
        resolved: ProviderExecutionTarget?,
        recovery: SwitchRecovery?,
    ): SwitchReplayDecision {
        val config = targetSettings.runner.providerConfig as AgentProviderConfig.Responses
        val budget = contextBudgetTokens(config, targetSettings.autoCompactionTokenLimit)
        val source = replay.source
        val prior = recovery?.handoff
        val through = prior?.through
        val newInput = recovery?.newInput.orEmpty()
        val resume = recovery?.resume.orEmpty()
        val renderedPrefix = recovery?.prefix ?: prefix(targetSettings)
        val reasons = mutableListOf<String>()
        val forced = recovery?.upstream == true
        val retries = (prior?.retriesRemaining ?: MAX_RETRIES) - if (forced) 1 else 0
        var compressionUsed = prior?.compressionUsed == true
        var failure = SwitchReplayFailure.ContextBudgetExceeded
        fun reject(): SwitchReplayRejection = SwitchReplayRejection(failure, reasons.joinToString("; "))
        if (recovery != null) reasons += "${prior?.mode}: ${recovery.reason} (${recovery.rejectedTokens} estimated tokens)"
        if (retries < 0 || prior?.mode == SwitchMode.ReadHistory) return reject()
        fun cost(window: List<AgentCommit>): Long = estimateResponsesInputTokens(
            renderedPrefix + project(window + newInput) + resume, targetSettings.instructions, tools,
        )
        fun fits(tokens: Long): Boolean = budget == null || tokens <= budget
        fun smaller(tokens: Long): Boolean = !forced || tokens < checkNotNull(recovery).rejectedTokens
        fun selected(
            mode: SwitchMode,
            checkpoint: CompactionCheckpoint? = null,
            clipped: List<HistoryPosition> = emptyList(),
        ): SwitchReplaySelection = SwitchReplaySelection(
            continuationReused = mode == SwitchMode.Continue,
            handoff = StableSwitchHandoff(
                mode, retries, through, clipped, compressionUsed,
                rejectedTokens = recovery?.rejectedTokens,
                reason = reasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
            ),
            checkpoint = checkpoint,
            verifyTarget = {
                currentCoroutineContext().ensureActive()
                if (providerResolver?.invoke(config.providerId) != resolved ||
                    contextBudgetTokens(config, targetSettings.autoCompactionTokenLimit) != budget
                ) throw ProviderUnavailableException(config.providerId, "Switch target changed during preparation.")
            },
        )
        val fixed = cost(emptyList())
        if (!fits(fixed)) {
            reasons += "Required prefix, tools and new input need $fixed tokens; budget is $budget"
            return reject()
        }
        val cursor = replay.incremental?.let { inc ->
            resolveResponsesReplayCursor(
                cursor = inc.continuation,
                continuationTurnId = inc.continuationTurnId,
                suffix = inc.suffix,
                settings = targetSettings,
                usePreviousResponseId = storeResponses,
            )
        }?.takeUnless { candidate ->
            candidate.cursor.previousResponseId?.let { deliveredPrefix(it) }?.let { it != renderedPrefix } == true
        }
        val checkpoint = replay.window.filterIsInstance<StableContextCompaction>().firstOrNull()
        val readable = checkpoint == null || (checkpoint.encryptedContent.isNotBlank() &&
            canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved?.target))
        val full = if (readable) cost(replay.window) else null
        if (prior == null && cursor != null &&
            (readable || !cursor.cursor.previousResponseId.isNullOrBlank()) && (full == null || fits(full))
        ) return selected(SwitchMode.Continue)
        if (full == null) {
            failure = SwitchReplayFailure.UnreadableNativeCheckpoint
            reasons += "Provider '${config.providerId}' cannot replay the encrypted native checkpoint"
        } else if (prior == null && fits(full)) {
            return selected(SwitchMode.Replay)
        } else if (prior == null) {
            reasons += "Replay needs $full tokens; budget is $budget"
        }
        val canReadHistory = source?.storage?.agentId != null &&
            (targetSettings.runner as AgentRunnerSettings.Responses).toolChoice != ToolChoice.None &&
            tools.any { it is ResponsesApiTool && it.name == "spawn_terminal" }
        val tryIntermediate = !forced || retries > 0 || !canReadHistory
        if (full != null && tryIntermediate && (prior == null || prior.mode < SwitchMode.Clip)) {
            // Each result is already paired in the durable commit. Preserve the unfinished tail.
            val lastWork = replay.persisted.indexOfLast {
                it.commit is AgentCommit.CompletedTool || it.commit is StableFallbackJsonTool ||
                    it.commit is StableAssistantMessage || it.commit is StableAcpToolCall
            }
            val clipped = mutableListOf<HistoryPosition>()
            val view = replay.window.toMutableList()
            var estimate: Long = full
            for ((i, row) in replay.persisted.withIndex()) {
                if (i >= lastWork) break
                val replacement = row.clippedToolOrNull() ?: continue
                val benefit = estimateHistoryItemsTokens(project(listOf(row.commit))) -
                    estimateHistoryItemsTokens(project(listOf(replacement)))
                if (benefit <= 0) continue
                view[i] = replacement
                clipped += row.position
                estimate -= benefit
                if (fits(estimate) && smaller(estimate)) {
                    val actual = cost(view)
                    if (fits(actual) && smaller(actual)) return selected(SwitchMode.Clip, clipped = clipped)
                    estimate = actual
                }
            }
            reasons += "No sufficient closed-tool reduction"
        }
        if (source == null) return reject()
        val mode = resolved?.compactionMode ?: ResponsesCompactionMode.Disabled
        if (tryIntermediate && !compressionUsed && mode != ResponsesCompactionMode.Disabled &&
            (prior == null || prior.mode < SwitchMode.Compact)
        ) {
            val retained = source.storage.buildCompactionRetainedItems(source.throughIndex, source.revertClock)
            val boundary = SwitchBoundary(through)
            val invoke: (suspend () -> CompactionCheckpoint)? = when (mode) {
                is ResponsesCompactionMode.LocalSummary -> {
                    val history = if (checkpoint != null) {
                        readPlaintextCommitsForHandoff(source.storage, source.throughIndex, source.revertClock) +
                            replay.window.drop(replay.persisted.size)
                    } else replay.window
                    val items = projectPlaintextHistoryForCompaction(history)
                    val model = mode.summaryModel ?: config.model
                    val limit = contextBudgetTokens(config.copy(model = model), null)
                    val estimate = estimateLocalSummaryTokens(items)
                    if (items.isEmpty() || (limit != null && estimate > limit)) {
                        reasons += "Summary input unavailable or too large ($estimate tokens; limit $limit)"
                        null
                    } else suspend {
                        StableSummaryCompaction(
                            requestLocalCompactionSummary(client, resolved?.target, model, items),
                            retained, boundary,
                        )
                    }
                }
                ResponsesCompactionMode.RemoteV2 -> {
                    val input = if (readable) project(replay.window) else emptyList()
                    val limit = contextBudgetTokens(config, null)
                    val estimate = estimateResponsesInputTokens(input, targetSettings.instructions, tools) + 1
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
                        val result = client.createRemoteCompactionV2Response(request, resolved?.target).compactionOutput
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
                    val tokens = cost(listOf(result))
                    if (fits(tokens) && smaller(tokens)) return selected(SwitchMode.Compact, result)
                    reasons += "Compaction with retained items needs $tokens tokens"
                }
            }
        } else if (mode == ResponsesCompactionMode.Disabled) reasons += "Compaction disabled"
        if (canReadHistory) {
            val text = source.storage.historyReadInstruction(
                through ?: HistoryPosition(Int.MAX_VALUE, Int.MAX_VALUE), source.revertClock,
            )
            val read = StableSummaryCompaction(text, handoff = SwitchBoundary(through, readHistory = true))
            val tokens = cost(listOf(read))
            if (fits(tokens)) {
                // The preview is a size bound. Only projection knows the branch, generation and actual batch index.
                return selected(SwitchMode.ReadHistory, read.copy(summary = "Read prior work with kodex agent sql --stdin."))
            }
            reasons += "Host history instruction and required input need $tokens tokens; budget is $budget"
        } else {
            reasons += "Host history unavailable: requires an identifiable agent and spawn_terminal"
        }
        return reject()
    }

    private suspend fun canReadNativeCheckpoint(
        originProviderId: String?,
        targetProviderId: String,
        target: ProviderTarget?,
    ): Boolean {
        if (originProviderId == targetProviderId) return true
        if (originProviderId == null || target == null) return false
        val origin = providerResolver?.invoke(originProviderId)?.target ?: return false
        // A second provider alias may use the same upstream and encryption scope, even
        // though it must not inherit the original binding's continuation cursor.
        return origin.baseUrl.trimEnd('/') == target.baseUrl.trimEnd('/') &&
            if (origin.chatGptAccountId != null) origin.chatGptAccountId == target.chatGptAccountId
            else target.chatGptAccountId == null && origin.bearerToken == target.bearerToken
    }
}

internal fun ContinuationCursor.Responses.matchesResponsesBinding(
    config: AgentProviderConfig,
    cwd: AgentCwd,
): Boolean = config is AgentProviderConfig.Responses &&
    providerId == config.providerId && model == config.model && this.cwd == cwd
