package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.openai.*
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
    val cursor: Continuation.Responses,
    val suffix: List<AgentCommit>,
)

/**
 * Resolves an eligible stored Responses chain. Legacy turnState is not a stored chain and
 * cannot prove its original route; only the live Turn session can reuse routing state.
 * Shared by [ResponsesLlmProvider] and [ResponsesSwitchCodec].
 */
internal fun resolveResponsesReplayCursor(
    cursor: Continuation,
    suffix: List<AgentCommit>,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ResponsesReplayCursor? {
    val responsesCursor = (cursor as? Continuation.Responses)
        ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) }
        ?: return null
    if (!usePreviousResponseId || responsesCursor.previousResponseId.isNullOrBlank()) return null
    return ResponsesReplayCursor(responsesCursor.copy(turnState = null), suffix)
}

/**
 * Projects the exact input items for the next Responses request: incremental suffix (dropping
 * already-seen tool calls) only when [usePreviousResponseId] is true and `previousResponseId` is
 * present; otherwise the projected active window. Instructions are always sent in full.
 */
internal suspend fun projectResponsesRequestInput(
    settings: KodexAgentSettings,
    window: suspend () -> List<AgentCommit>,
    incremental: ResponsesReplayCursor?,
    usePreviousResponseId: Boolean,
    prefix: String,
    tools: List<ToolSpec>,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): ResponsesRequestInput {
    val instructions = listOf(settings.instructions, prefix).filter { it.isNotBlank() }.joinToString("\n\n")
    val input = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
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
        projectDeepSeekHistory(window().renderHandoffs(agentId, revertClock), runner.providerConfig.model)
    } else {
        val projection = ModelHistoryProjection(agentId, revertClock)
        if (usePreviousResponseId && !incremental?.cursor?.previousResponseId.isNullOrBlank()) {
            projection.project(incremental.suffix).dropSeenToolCalls()
        } else projection.project(window())
    }
    return ResponsesRequestInput(instructions, input, tools)
}

/** The response ID already carries the tool calls; only their newly committed results are input. */
internal fun List<ResponseItem.HistoryItem>.dropSeenToolCalls(): List<ResponseItem.HistoryItem> =
    filterNot { it is ResponseItem.ToolCall }

internal class ResponsesSwitchCodec(
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val tools: List<ToolSpec>,
    private val storeResponses: Boolean,
    private val protocol: OpenAiResponsesProtocol,
) : SwitchCodec {
    override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean =
        storeResponses && protocol.supportsContinuation && continuation is Continuation.Responses &&
            !continuation.previousResponseId.isNullOrBlank() &&
            continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) &&
            continuation.matchesResponsesBinding(target.runner.providerConfig, target.cwd)

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
        val config = target.runner.providerConfig as? AgentProviderConfig.Responses ?: return false
        if (window.any { it is CompactionPoint.Native || it is UnknownWork ||
                it is StableReasoning && !it.item.encryptedContent.isNullOrEmpty() }) return false
        val limit = contextBudgetTokens(config, target.autoCompactionTokenLimit) ?: target.autoCompactionTokenLimit
        return try {
            val replay = window.filterNot { it is CompactionPoint.Handoff }
            val items = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) projectDeepSeekHistory(replay, config.model)
                else ModelHistoryProjection().project(replay)
            limit == null || estimateResponsesInputTokens(items, target.instructions, tools, protocol) < limit
        } catch (_: ReplayProjectionFailure) {
            false
        }
    }
}

internal fun Continuation.Responses.matchesResponsesBinding(
    config: AgentProviderConfig,
    cwd: AgentCwd,
): Boolean = config is AgentProviderConfig.Responses &&
    providerId == config.providerId && model == config.model && this.cwd == cwd
