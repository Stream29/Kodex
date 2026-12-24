package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.openai.*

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
    val info = protocol.policy.model(this, catalog, config)
    return info.compactionThreshold(sessionLimit)
}

internal fun ProviderExecutionTarget?.responsesCapacity(config: AgentProviderConfig.Responses): Long? {
    val catalog = this?.baseModels ?: return null
    return protocol.policy.model(this, catalog, config).effectiveContextWindow()?.takeIf { it > 0L }
}

/** Shared synchronous full-window history projection used by ordinary requests and switch preflight. */
internal fun projectResponsesHistory(
    commits: List<AgentCommit>,
    model: OpenAiModelId,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): List<ResponseItem.HistoryItem> =
    protocol.policy.project(commits, model, agentId, revertClock)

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
    if (!protocol.policy.supports(runner, tools)) {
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
    private val decision: CompactionPoint? = null,
    private val prepared: Boolean = false,
) : SwitchCodec {
    override suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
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
        ).takeUnless { resolvedTarget?.compactionMode == ResponsesCompactionMode.Disabled }
        if (!resolvedProtocol.policy.supports(targetRunner, tools)) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val sourceConfig = (source.runner as? AgentRunnerSettings.Responses)?.providerConfig
        val allowOpaque = sourceConfig != null &&
            sourceConfig.providerId == targetConfig.providerId &&
            sourceConfig.model == targetConfig.model &&
            source.cwd == target.cwd &&
            resolvedProtocol.policy === io.github.stream29.kodex.provider.llm.openai.OpenAiResponses
        val renderedPrefix = try {
            frozen.prefixSource?.resolve(target)?.renderBuiltIn().orEmpty()
        } catch (failure: ContextScanRejected) {
            failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            throw SwitchContextUnavailable(failure.message ?: "Workspace scan failed.")
        }
        val epoch = frozen.frontier.revertClock
        val agent = frozen.storage.agentId
        val replay = ResponsesWindow(target, resolvedProtocol, renderedPrefix, tools, agent, epoch.value, allowOpaque)
        val deepSeek = !resolvedProtocol.policy.nativeCompaction
        suspend fun slots(selecting: Boolean) = frozen.storage.responsesSlots(
            frozen.rows, epoch, frozen.through, frozen.settled, deepSeek, selecting,
        )
        val original = slots(false)
        val input = try {
            replay.project(original)
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
            null
        }
        val capacity = resolvedTarget.responsesCapacity(targetConfig)
        val cost = input?.cost(resolvedProtocol)
        val tooLarge = capacity != null && cost != null && cost > capacity
        val selected = if (!tooLarge && cost != null && (resolvedBudget == null || cost < resolvedBudget)) {
            null
        } else {
            val pointer = pureHandoffCheckpoint(frozen.through)
            val cause = if (input == null) HandoffCause.Unreadable else HandoffCause.Soft
            val candidate = try {
                replay.select(slots(true), pointer, resolvedBudget, cause, capacity)
            } catch (failure: ReplayProjectionFailure) {
                throw SwitchTargetUnsupportedException(
                    "${failure.message} ${agent?.let { pointer.render(it, epoch.value) } ?: frozen.through}",
                )
            }
            if (candidate == null && (input == null || tooLarge)) throw SwitchTargetUnsupportedException(
                "No replayable protected window. " + (agent?.let { pointer.render(it, epoch.value) } ?: frozen.through),
            )
            candidate
        }
        return ResponsesSwitchCodec(contextBudgetTokens, tools, resolvedProtocol, agentId = agent, decision = selected, prepared = true)
    }

    override fun replacement(
        window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = if (prepared) checkNotNull(decision) else super.replacement(window, through, target, retainedItems)

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean = false

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
        if (prepared) return decision == null
        val runner = target.runner as? AgentRunnerSettings.Responses ?: return false
        if (window.hasUnreplayableRecord()) return false
        val limit = contextBudgetTokens(runner.providerConfig, target.autoCompactionTokenLimit) ?: target.autoCompactionTokenLimit
        return try {
            val items = projectResponsesHistory(window, runner.providerConfig.model, protocol, agentId)
            limit == null || ResponsesRequestInput(target.instructions, items, tools).cost(protocol) < limit
        } catch (_: ReplayProjectionFailure) {
            false
        }
    }
}
