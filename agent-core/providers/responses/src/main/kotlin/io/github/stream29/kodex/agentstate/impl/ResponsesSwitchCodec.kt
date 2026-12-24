package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

internal class SwitchTargetUnsupportedException(message: String) : IllegalArgumentException(message)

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

internal fun isSupportedDeepSeekRequest(
    runner: AgentRunnerSettings.Responses,
    tools: List<ToolSpec>,
): Boolean = runner.include.isEmpty() &&
    runner.text.verbosity == OpenAiVerbosity.Medium &&
    (runner.toolChoice == ToolChoice.Auto || runner.toolChoice == ToolChoice.None) &&
    tools.none { tool ->
        when (tool) {
            is ResponsesApiTool -> tool.deferLoading == true
            is FreeformTool -> tool.name != ApplyPatchTools.Name
            else -> true
        }
    }

/** Shared synchronous full-window history projection used by ordinary requests and switch preflight. */
internal fun projectResponsesHistory(
    commits: List<AgentCommit>,
    model: OpenAiModelId,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): List<ResponseItem.HistoryItem> =
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
        projectDeepSeekHistory(commits.renderHandoffs(agentId, revertClock), model)
    } else {
        ModelHistoryProjection(agentId, revertClock).project(commits)
    }

/** Builds the exact full instructions string sent with a Responses request. */
internal fun responsesRequestInstructions(
    settings: KodexAgentSettings,
    prefix: String,
): String = listOf(settings.instructions, prefix).filter { it.isNotBlank() }.joinToString("\n\n")

/** Projects the full logical input items and full instructions for the next Responses request. */
internal suspend fun projectResponsesRequestInput(
    settings: KodexAgentSettings,
    window: suspend () -> List<AgentCommit>,
    prefix: String,
    tools: List<ToolSpec>,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): ResponsesRequestInput {
    val instructions = responsesRequestInstructions(settings, prefix)
    val runner = settings.runner as AgentRunnerSettings.Responses
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses && !isSupportedDeepSeekRequest(runner, tools)) {
        throw ReplayProjectionFailure(-1, "Unsupported DeepSeek request options or tools.")
    }
    val input = projectResponsesHistory(window(), runner.providerConfig.model, protocol, agentId, revertClock)
    return ResponsesRequestInput(instructions, input, tools)
}

internal class ResponsesSwitchCodec(
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val tools: List<ToolSpec>,
    private val protocol: OpenAiResponsesProtocol,
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val agentId: AgentId? = null,
    private val revertClock: Long = 0L,
    private val allowOpaquePrivateHistory: Boolean = false,
    private val hasPreparedBudget: Boolean = false,
    private val preparedBudget: Long? = null,
) : SwitchCodec {
    override suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        agentId: AgentId?,
        revertClock: RevertClock,
    ): SwitchCodec {
        val targetRunner = target.runner as? AgentRunnerSettings.Responses ?: return this
        val targetConfig = targetRunner.providerConfig
        val resolvedTarget = providerResolver?.let { resolve ->
            resolve(targetConfig.providerId) ?: throw ProviderUnavailableException(targetConfig.providerId)
        }
        val resolvedProtocol = resolvedTarget?.protocol ?: protocol
        val resolvedBudget = resolvedTarget.executionBudget(
            targetConfig,
            target.autoCompactionTokenLimit,
            contextBudgetTokens,
        ) ?: target.autoCompactionTokenLimit
        if (resolvedProtocol == OpenAiResponsesProtocol.DeepSeekResponses &&
            !isSupportedDeepSeekRequest(targetRunner, tools)
        ) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val sourceConfig = (source.runner as? AgentRunnerSettings.Responses)?.providerConfig
        val allowOpaque = sourceConfig != null &&
            sourceConfig.providerId == targetConfig.providerId &&
            sourceConfig.model == targetConfig.model &&
            source.cwd == target.cwd &&
            (resolvedProtocol == OpenAiResponsesProtocol.CodexApi ||
                resolvedProtocol == OpenAiResponsesProtocol.ChatGptOAuth)
        return ResponsesSwitchCodec(
            contextBudgetTokens = contextBudgetTokens,
            tools = tools,
            protocol = resolvedProtocol,
            providerResolver = null,
            agentId = agentId,
            revertClock = revertClock.value,
            allowOpaquePrivateHistory = allowOpaque,
            hasPreparedBudget = true,
            preparedBudget = resolvedBudget,
        )
    }

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean = false

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
        val config = target.runner.providerConfig as? AgentProviderConfig.Responses ?: return false
        if (window.hasUnreplayableRecord(allowOpaquePrivateHistory = allowOpaquePrivateHistory)) return false
        val limit = if (hasPreparedBudget) {
            preparedBudget
        } else {
            contextBudgetTokens(config, target.autoCompactionTokenLimit) ?: target.autoCompactionTokenLimit
        }
        return try {
            val items = projectResponsesHistory(window, config.model, protocol, agentId, revertClock)
            limit == null || estimateResponsesInputTokens(items, target.instructions, tools, protocol) < limit
        } catch (_: ReplayProjectionFailure) {
            false
        }
    }
}
