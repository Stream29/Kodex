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

/** Provenance-aware Responses binding derived from one live catalog snapshot. */
internal class ResponsesBinding(
    val config: AgentProviderConfig.Responses,
    val executionTarget: ProviderExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
    val supportsImage: Boolean = true,
) {
    val providerId: String get() = executionTarget.providerId
    val target: ProviderTarget get() = executionTarget.target
    val protocol: OpenAiResponsesProtocol get() = executionTarget.protocol
    val compactionMode: ResponsesCompactionMode get() = executionTarget.compactionMode

    fun requireSame(actual: ResponsesBinding) {
        if (actual.config != config ||
            actual.providerId != providerId ||
            actual.executionTarget.catalogIdentity !== executionTarget.catalogIdentity ||
            actual.rowSource != rowSource ||
            actual.protocol != protocol ||
            actual.target != target ||
            actual.compactionMode != compactionMode ||
            actual.effectiveWindow != effectiveWindow ||
            actual.threshold != threshold
        ) {
            throw ProviderUnavailableException(
                config.providerId,
                "Responses binding changed. Refresh the catalog or select another model.",
            )
        }
    }
}

internal fun tryResolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
): ResponsesBinding? {
    val config = (settings.runner as AgentRunnerSettings.Responses).providerConfig
    val target = resolved?.takeIf {
        it.providerId == config.providerId &&
            it.catalogIdentity != null &&
            it.protocol != OpenAiResponsesProtocol.Unknown
    } ?: return null
    val protocol = target.protocol
    val row = target.catalogRow(config.model) ?: return null
    if (!row.model.isResponsesEligible(protocol, row.source, requireImage = requireImage) ||
        (requireImage && !row.model.supportsImageInput(row.source))
    ) {
        return null
    }
    val normalizedEffort = protocol.normalizeEffort(config.reasoningEffort)
    if (normalizedEffort !is ReasoningEffort.Known ||
        normalizedEffort !in row.model.availableReasoningEfforts(protocol, row.source) ||
        config.serviceTier !in row.model.availableServiceTiers(protocol, row.source)
    ) {
        return null
    }
    return ResponsesBinding(
        config = config,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
        threshold = row.model.compactionThreshold(settings.autoCompactionTokenLimit),
        supportsImage = row.model.supportsImageInput(row.source),
    )
}

internal fun resolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
): ResponsesBinding {
    val config = (settings.runner as AgentRunnerSettings.Responses).providerConfig
    val target = resolved?.takeIf {
        it.providerId == config.providerId &&
            it.catalogIdentity != null &&
            it.protocol != OpenAiResponsesProtocol.Unknown
    } ?: throw ProviderUnavailableException(config.providerId)
    val protocol = target.protocol
    val row = target.catalogRow(config.model) ?: throw ProviderUnavailableException(
        config.providerId,
        "Model '${config.model.value}' is unavailable for provider '${config.providerId}'. Refresh the catalog or select another model.",
    )
    if (!row.model.isResponsesEligible(protocol, row.source, requireImage = requireImage) ||
        (requireImage && !row.model.supportsImageInput(row.source))
    ) {
        val detail = when {
            !row.model.isApiSupported(protocol, row.source) ->
                "Model '${config.model.value}' is not supported in the API for provider '${config.providerId}'."
            !row.model.supportsTextInput(row.source) ->
                "Model '${config.model.value}' does not support text input for provider '${config.providerId}'."
            requireImage && !row.model.supportsImageInput(row.source) ->
                "Model '${config.model.value}' does not support image input for provider '${config.providerId}'."
            else ->
                "Model '${config.model.value}' is not eligible for Responses execution on provider '${config.providerId}'."
        }
        throw ProviderUnavailableException(config.providerId, detail)
    }
    val normalizedEffort = protocol.normalizeEffort(config.reasoningEffort)
    if (normalizedEffort !is ReasoningEffort.Known ||
        normalizedEffort !in row.model.availableReasoningEfforts(protocol, row.source) ||
        config.serviceTier !in row.model.availableServiceTiers(protocol, row.source)
    ) {
        throw ProviderUnavailableException(
            config.providerId,
            "The selected model, reasoning effort, or service tier is unavailable for provider '${config.providerId}'.",
        )
    }
    return ResponsesBinding(
        config = config,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
        threshold = row.model.compactionThreshold(settings.autoCompactionTokenLimit),
        supportsImage = row.model.supportsImageInput(row.source),
    )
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
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, _ -> null },
    private val tools: List<ToolSpec>,
    private val protocol: OpenAiResponsesProtocol,
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val agentId: AgentId? = null,
    private val preparedPlan: SwitchWindowPlan? = null,
    private val prepared: Boolean = false,
    private val preparedTarget: KodexAgentSettings? = null,
    private val preparedBinding: ResponsesBinding? = null,
    private val preparedRequireImage: Boolean = false,
) : SwitchCodec {
    override suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec {
        val targetRunner = target.runner as? AgentRunnerSettings.Responses ?: return this
        val targetConfig = targetRunner.providerConfig
        val resolver = providerResolver ?: throw ProviderUnavailableException(targetConfig.providerId)
        val resolvedTarget = resolver(targetConfig.providerId)
        // Never veto a pure-text target based on old history images; check candidate content instead.
        val binding = resolveResponsesBinding(target, resolvedTarget, requireImage = false)
        val resolvedProtocol = binding.protocol
        val resolvedBudget = binding.threshold.takeUnless { binding.compactionMode == ResponsesCompactionMode.Disabled }
        if (!resolvedProtocol.policy.supports(targetRunner, tools)) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val sourceConfig = (source.runner as? AgentRunnerSettings.Responses)?.providerConfig
        val allowOpaque = sourceConfig != null &&
            sourceConfig.providerId == targetConfig.providerId &&
            sourceConfig.model == targetConfig.model &&
            source.cwd == target.cwd &&
            resolvedProtocol.policy === io.github.stream29.kodex.provider.llm.openai.OpenAiResponses
        val epoch = frozen.frontier.revertClock
        val agent = frozen.storage.agentId
        val boundary = frozen.handoffThrough
        val pointer = pureHandoffCheckpoint(boundary)

        var prefixAvailable = true
        val renderedPrefix = try {
            frozen.prefixSource?.resolve(target)?.renderBuiltIn().orEmpty()
        } catch (failure: ContextScanRejected) {
            failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            prefixAvailable = false
            ""
        }

        val allowImages = binding.supportsImage
        val capacity = binding.effectiveWindow
        val deepSeek = !resolvedProtocol.policy.nativeCompaction

        val (plan, finalRequiresImage) = if (!prefixAvailable) {
            SwitchWindowPlan(
                mode = SwitchWindowMode.ReplaceWindow,
                boundary = boundary,
                checkpoint = pointer,
                progressEvidence = SwitchProgressEvidence.Unknown("Workspace prefix is temporarily unavailable."),
            ) to false
        } else {
            val replay = ResponsesWindow(target, resolvedProtocol, renderedPrefix, tools, agent, epoch.value, allowOpaque)
            val originalSlots = try {
                frozen.storage.responsesSlots(frozen.rows, epoch, frozen.through, frozen.settled, deepSeek, selecting = false)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                null
            }
            if (originalSlots == null) {
                SwitchWindowPlan(
                    mode = SwitchWindowMode.ReplaceWindow,
                    boundary = boundary,
                    checkpoint = pointer,
                    progressEvidence = SwitchProgressEvidence.Unknown("Previous window could not be expanded."),
                ) to false
            } else {
                val fastInput = try {
                    replay.project(originalSlots)
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                    null
                }
                val fastRequiresImage = fastInput?.containsImageInput() == true || originalSlots.containsImageSlotInput()
                val fastCost = fastInput?.cost(resolvedProtocol)
                val fastFits = fastInput != null &&
                    (allowImages || !fastRequiresImage) &&
                    (capacity == null || (fastCost != null && fastCost <= capacity)) &&
                    (resolvedBudget == null || (fastCost != null && fastCost < resolvedBudget))
                if (fastFits) {
                    SwitchWindowPlan(
                        mode = SwitchWindowMode.ReplayWindow,
                        boundary = boundary,
                        checkpoint = null,
                        progressEvidence = SwitchProgressEvidence.Progressable("Full window replay passed strict checks."),
                    ) to fastRequiresImage
                } else {
                    val selectingSlots = try {
                        frozen.storage.responsesSlots(frozen.rows, epoch, frozen.through, frozen.settled, deepSeek, selecting = true)
                    } catch (failure: ReplayProjectionFailure) {
                        if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                        null
                    }
                    if (selectingSlots == null) {
                        SwitchWindowPlan(
                            mode = SwitchWindowMode.ReplaceWindow,
                            boundary = boundary,
                            checkpoint = pointer,
                            progressEvidence = SwitchProgressEvidence.Unknown("Previous window could not be expanded."),
                        ) to false
                    } else {
                        val chosen = try {
                            replay.selectForSwitch(
                                slots = selectingSlots,
                                pointer = pointer,
                                limit = resolvedBudget,
                                capacity = capacity,
                                allowImages = allowImages,
                                prefixAvailable = true,
                                resume = frozen.resume,
                            )
                        } catch (failure: ReplayProjectionFailure) {
                            if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                            SwitchWindowPlan(
                                mode = SwitchWindowMode.ReplaceWindow,
                                boundary = boundary,
                                checkpoint = pointer,
                                progressEvidence = SwitchProgressEvidence.Unknown(failure.message ?: "Unreadable window."),
                            )
                        }
                        val chosenRequiresImage = when (chosen.mode) {
                            SwitchWindowMode.ReplayWindow -> fastRequiresImage
                            SwitchWindowMode.ReplaceWindow -> chosen.checkpoint?.containsImageInput() == true
                            SwitchWindowMode.ReuseContinuation -> false
                        }
                        chosen to chosenRequiresImage
                    }
                }
            }
        }
        if (finalRequiresImage) {
            resolveResponsesBinding(target, resolvedTarget, requireImage = true)
        }
        return ResponsesSwitchCodec(
            contextBudgetTokens = contextBudgetTokens,
            tools = tools,
            protocol = resolvedProtocol,
            providerResolver = providerResolver,
            agentId = agent,
            preparedPlan = plan,
            prepared = true,
            preparedTarget = target,
            preparedBinding = binding,
            preparedRequireImage = finalRequiresImage,
        )
    }

    override suspend fun revalidate() {
        val target = preparedTarget ?: return
        val expected = preparedBinding ?: return
        val resolver = providerResolver ?: throw ProviderUnavailableException(expected.providerId)
        expected.requireSame(
            resolveResponsesBinding(
                target,
                resolver(expected.providerId),
                requireImage = preparedRequireImage,
            ),
        )
    }

    override fun replacement(
        window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = if (prepared) checkNotNull(preparedPlan).checkpoint else super.replacement(window, through, target, retainedItems)

    override fun preparedPlanOrNull(): SwitchWindowPlan? = if (prepared) checkNotNull(preparedPlan) else null

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean = false

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
        if (prepared) return checkNotNull(preparedPlan).mode == SwitchWindowMode.ReplayWindow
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
