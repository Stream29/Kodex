package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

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

/** Target-side checks for replaying the current window through the normal Responses request. */
internal class ResponsesSwitchCodec(
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val storeResponses: Boolean = false,
    private val defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
    private val estimateRequestInput: suspend (KodexAgentSettings, SwitchReplayInput, ResponsesReplayCursor?, OpenAiResponsesProtocol) -> Long,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        return continuation is ContinuationCursor.Responses &&
            continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) &&
            continuation.matchesResponsesBinding(target.providerConfig, target.cwd) &&
            (providerResolver?.invoke(continuation.providerId)?.protocol ?: defaultProtocol).supportsContinuation
    }

    override suspend fun validateReplay(
        replay: SwitchReplayInput,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? {
        val config = targetSettings.runner.providerConfig as? AgentProviderConfig.Responses
            ?: return SwitchReplayRejection(
                SwitchReplayFailure.IncompatibleHistory,
                "A Responses replay requires a Responses target.",
            )
        val resolved = providerResolver?.let { it(config.providerId) ?: throw ProviderUnavailableException(config.providerId) }
        val protocol = resolved?.protocol ?: defaultProtocol
        val resolvedCursor = replay.incremental?.takeIf { protocol.supportsContinuation }?.let { inc ->
            resolveResponsesReplayCursor(
                cursor = inc.continuation,
                continuationTurnId = inc.continuationTurnId,
                suffix = inc.suffix,
                settings = targetSettings,
                usePreviousResponseId = storeResponses,
            )
        }
        val usesIncremental = storeResponses && !resolvedCursor?.cursor?.previousResponseId.isNullOrBlank()
        if (!usesIncremental) {
            val checkpoints = replay.window.filterIsInstance<StableContextCompaction>()
            if (checkpoints.isNotEmpty() && (!protocol.supportsContinuation || checkpoints.any { it.encryptedContent.isBlank() } ||
                    !canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved?.target))
            ) {
                return SwitchReplayRejection(
                    SwitchReplayFailure.UnreadableNativeCheckpoint,
                    "Provider '${config.providerId}' cannot replay this window's encrypted native checkpoint.",
                )
            }
        }
        val budget = resolved.executionBudget(config, targetSettings.autoCompactionTokenLimit, contextBudgetTokens)
        val estimated = try {
            estimateRequestInput(targetSettings, replay, resolvedCursor, protocol)
        } catch (failure: ReplayProjectionFailure) {
            return SwitchReplayRejection(failure.reason, failure.message.orEmpty())
        }
        if (budget != null && estimated > budget) {
            return SwitchReplayRejection(
                SwitchReplayFailure.ContextBudgetExceeded,
                "The projected replay input is estimated at $estimated tokens; the target context budget is $budget tokens.",
            )
        }
        return null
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
