package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.*

internal class SwitchTargetUnsupportedException(message: String) : IllegalArgumentException(message)

internal val Recorded<LlmConfig.Responses, FixedLegacyResponses>.providerId: String
    get() = when (this) {
        is Recorded.Current -> value.providerId
        is Recorded.Legacy -> value.providerId
    }

internal val Recorded<LlmConfig.Responses, FixedLegacyResponses>.model: OpenAiModelId
    get() = when (this) {
        is Recorded.Current -> value.model
        is Recorded.Legacy -> value.model
    }

internal data class ResponsesRequestInput(
    val instructions: String,
    val input: List<ResponseItem.HistoryItem>,
    val tools: List<ToolSpec>,
) {
    fun cost(protocol: OpenAiResponsesProtocol): Long = estimateResponsesInputTokens(input, instructions, tools, protocol)
}

/** Provenance-aware Responses binding derived from one live catalog snapshot. */
internal class ResponsesBinding(
    val config: LlmConfig.Responses,
    val recordedConfig: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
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
            actual.recordedConfig != recordedConfig ||
            actual.providerId != providerId ||
            actual.executionTarget.catalogIdentity !== executionTarget.catalogIdentity ||
            actual.rowSource != rowSource ||
            actual.protocol != protocol ||
            actual.target != target ||
            actual.compactionMode != compactionMode ||
            actual.effectiveWindow != effectiveWindow ||
            actual.threshold != threshold ||
            actual.supportsImage != supportsImage
        ) {
            throw ProviderUnavailableException(
                config.providerId,
                "Responses binding changed. Refresh the catalog or select another model.",
            )
        }
    }
}

private fun OpenAiResponsesProtocol.isCodexFamily(): Boolean =
    this == OpenAiResponsesProtocol.ChatGptOAuth || this == OpenAiResponsesProtocol.CodexApi

private fun resolveResponsesConfigOrError(
    recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    protocol: OpenAiResponsesProtocol,
    row: CatalogModelRow,
): Pair<LlmConfig.Responses?, String?> {
    val providerId = recorded.providerId
    val efforts = row.model.availableReasoningEfforts(protocol, row.source)
    return when (recorded) {
        is Recorded.Current -> when (val value = recorded.value) {
            is LlmConfig.Codex -> when {
                !protocol.isCodexFamily() ->
                    null to "Codex configuration does not match protocol '$protocol' for provider '$providerId'."
                value.effort !in efforts ||
                    (value.tier != null && value.tier !in row.model.availableServiceTiers(protocol, row.source)) ->
                    null to "The selected model, reasoning effort, or service tier is unavailable for provider '$providerId'."
                else -> value to null
            }
            is LlmConfig.DeepSeek -> when {
                protocol != OpenAiResponsesProtocol.DeepSeekResponses ->
                    null to "DeepSeek configuration does not match protocol '$protocol' for provider '$providerId'."
                value.effort !in efforts ->
                    null to "The selected model or reasoning effort is unavailable for provider '$providerId'."
                else -> value to null
            }
        }
        is Recorded.Legacy -> {
            val legacy = recorded.value
            val normalized = protocol.normalizeEffort(legacy.effort) as? ReasoningEffort.Known
                ?: return null to "The legacy reasoning effort is unavailable for provider '$providerId'."
            when {
                protocol.isCodexFamily() -> when {
                    normalized !in efforts ||
                        (legacy.tier != null && legacy.tier !in row.model.availableServiceTiers(protocol, row.source)) ->
                        null to "The selected model, reasoning effort, or service tier is unavailable for provider '$providerId'."
                    else -> LlmConfig.Codex(legacy.providerId, legacy.model, normalized, legacy.tier) to null
                }
                protocol == OpenAiResponsesProtocol.DeepSeekResponses -> when {
                    legacy.tier != null ->
                        null to "Legacy service tier is not supported on DeepSeek provider '$providerId'."
                    normalized !in efforts ->
                        null to "The selected model or reasoning effort is unavailable for provider '$providerId'."
                    else -> LlmConfig.DeepSeek(legacy.providerId, legacy.model, normalized) to null
                }
                else -> null to "Unsupported protocol '$protocol' for provider '$providerId'."
            }
        }
    }
}

internal fun tryResolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
): ResponsesBinding? {
    val recorded = (settings.runner as AgentRunnerSettings.Responses).providerConfig
    val target = resolved?.takeIf {
        it.providerId == recorded.providerId &&
            it.catalogIdentity != null &&
            it.protocol != OpenAiResponsesProtocol.Unknown
    } ?: return null
    val protocol = target.protocol
    val row = target.catalogRow(recorded.model) ?: return null
    if (!row.model.isResponsesEligible(protocol, row.source, requireImage = requireImage) ||
        (requireImage && !row.model.supportsImageInput(row.source))
    ) {
        return null
    }
    val (config, _) = resolveResponsesConfigOrError(recorded, protocol, row)
    if (config == null) return null
    return ResponsesBinding(
        config = config,
        recordedConfig = recorded,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
        threshold = row.model.compactionThreshold(),
        supportsImage = row.model.supportsImageInput(row.source),
    )
}

internal fun resolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
): ResponsesBinding {
    val recorded = (settings.runner as AgentRunnerSettings.Responses).providerConfig
    val providerId = recorded.providerId
    val model = recorded.model
    val target = resolved?.takeIf {
        it.providerId == providerId &&
            it.catalogIdentity != null &&
            it.protocol != OpenAiResponsesProtocol.Unknown
    } ?: throw ProviderUnavailableException(providerId)
    val protocol = target.protocol
    val row = target.catalogRow(model) ?: throw ProviderUnavailableException(
        providerId,
        "Model '${model.value}' is unavailable for provider '$providerId'. Refresh the catalog or select another model.",
    )
    if (!row.model.isResponsesEligible(protocol, row.source, requireImage = requireImage) ||
        (requireImage && !row.model.supportsImageInput(row.source))
    ) {
        val detail = when {
            !row.model.isApiSupported(protocol, row.source) ->
                "Model '${model.value}' is not supported in the API for provider '$providerId'."
            !row.model.supportsTextInput(row.source) ->
                "Model '${model.value}' does not support text input for provider '$providerId'."
            requireImage && !row.model.supportsImageInput(row.source) ->
                "Model '${model.value}' does not support image input for provider '$providerId'."
            else ->
                "Model '${model.value}' is not eligible for Responses execution on provider '$providerId'."
        }
        throw ProviderUnavailableException(providerId, detail)
    }
    val (config, error) = resolveResponsesConfigOrError(recorded, protocol, row)
    if (config == null) {
        throw ProviderUnavailableException(providerId, checkNotNull(error))
    }
    return ResponsesBinding(
        config = config,
        recordedConfig = recorded,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
        threshold = row.model.compactionThreshold(),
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
    private val contextBudgetTokens: (LlmConfig.Responses) -> Long? = { null },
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
        val targetConfig = when (val recorded = targetRunner.providerConfig) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> throw SwitchTargetUnsupportedException(
                "Legacy Responses configuration cannot be used as a switch target.",
            )
        }
        val resolver = providerResolver ?: throw ProviderUnavailableException(targetConfig.providerId)
        val resolvedTarget = resolver(targetConfig.providerId)
        // Never veto a pure-text target based on old history images; check candidate content instead.
        val binding = resolveResponsesBinding(target, resolvedTarget, requireImage = false)
        val resolvedProtocol = binding.protocol
        if (!resolvedProtocol.policy.supports(targetRunner, tools)) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val sourceConfig = ((source.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
        val allowSuffixOpaque = resolvedProtocol.policy.nativeCompaction &&
            sourceConfig is LlmConfig.Codex &&
            targetConfig is LlmConfig.Codex &&
            sourceConfig.providerId == targetConfig.providerId &&
            sourceConfig.model == targetConfig.model &&
            source.cwd == target.cwd
        val effectiveInvalidThrough = maxHistoryPosition(source.privateInvalidThrough, target.privateInvalidThrough)
        val revertClock = frozen.frontier.revertClock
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
        val modelWindow = frozen.window
        val evidence = modelWindow.responsesSlots(frozen.settled)
        val sampling = modelWindow.samplingEvidence()

        val (plan, finalRequiresImage) = when {
            !prefixAvailable -> SwitchWindowPlan(
                mode = SwitchWindowMode.ReplaceWindow,
                boundary = boundary,
                checkpoint = null,
                progressEvidence = SwitchProgressEvidence.Unknown("Workspace prefix is temporarily unavailable."),
            ) to false
            evidence.ambiguous -> SwitchWindowPlan(
                mode = SwitchWindowMode.ReplaceWindow,
                boundary = boundary,
                checkpoint = null,
                progressEvidence = SwitchProgressEvidence.Unknown("Previous checkpoint boundary is ambiguous."),
            ) to false
            else -> {
                val replay = ResponsesWindow(
                    settings = target,
                    config = targetConfig,
                    protocol = resolvedProtocol,
                    prefix = renderedPrefix,
                    tools = tools,
                    agent = agent,
                    epoch = revertClock.value,
                    checkpointPosition = modelWindow.checkpoint?.position,
                    privateInvalidThrough = effectiveInvalidThrough,
                    writeNewFormat = false,
                    allowSuffixOpaque = allowSuffixOpaque,
                    privateBindingGeneration = null,
                )
                val fastInput = try {
                    replay.project(evidence)
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                    null
                }
                val fastRequiresImage = fastInput?.containsImageInput() == true || evidence.containsImageInput()
                val fastCost = fastInput?.cost(resolvedProtocol)
                // Switches never re-cut on soft thresholds; replay when full projection fits hard capacity.
                val fastFits = fastInput != null &&
                    (allowImages || !fastRequiresImage) &&
                    (capacity == null || (fastCost != null && fastCost <= capacity))
                when {
                    fastFits -> SwitchWindowPlan(
                        mode = SwitchWindowMode.ReplayWindow,
                        boundary = boundary,
                        checkpoint = null,
                        progressEvidence = SwitchProgressEvidence.Progressable("Full window replay passed strict checks."),
                    ) to fastRequiresImage
                    sampling.blocksCompaction -> SwitchWindowPlan(
                        mode = SwitchWindowMode.ReplaceWindow,
                        boundary = boundary,
                        checkpoint = null,
                        progressEvidence = SwitchProgressEvidence.Blocked(
                            "Unconfirmed dispatch or active retry budget blocks checkpoint replacement.",
                        ),
                    ) to false
                    else -> {
                        val chosen = try {
                            replay.select(
                                evidence = evidence,
                                pointer = pointer,
                                limit = null,
                                cause = HandoffCause.Soft,
                                capacity = capacity,
                                allowImages = allowImages,
                                blocksCompaction = false,
                            )
                        } catch (failure: ReplayProjectionFailure) {
                            if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                            null
                        }
                        if (chosen == null) {
                            SwitchWindowPlan(
                                mode = SwitchWindowMode.ReplaceWindow,
                                boundary = boundary,
                                checkpoint = null,
                                progressEvidence = SwitchProgressEvidence.Blocked(
                                    "No legal checkpoint preserves active work within target constraints.",
                                ),
                            ) to false
                        } else {
                            SwitchWindowPlan(
                                mode = SwitchWindowMode.ReplaceWindow,
                                boundary = boundary,
                                checkpoint = chosen,
                                progressEvidence = SwitchProgressEvidence.Progressable(
                                    "Local checkpoint preserved active work within target constraints.",
                                ),
                            ) to chosen.containsImageInput()
                        }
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
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? =
        if (prepared) checkNotNull(preparedPlan).checkpoint
        else super.replacement(window, through, target, retainedItems)

    override fun preparedPlanOrNull(): SwitchWindowPlan? = if (prepared) checkNotNull(preparedPlan) else null

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean = false

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
        if (prepared) return checkNotNull(preparedPlan).mode == SwitchWindowMode.ReplayWindow
        val runner = target.runner as? AgentRunnerSettings.Responses ?: return false
        val config = (runner.providerConfig as? Recorded.Current)?.value ?: return false
        if (window.hasUnreplayableRecord(allowOpaquePrivateHistory = false)) return false
        val limit = contextBudgetTokens(config)
        return try {
            val items = projectResponsesHistory(window, config.model, protocol, agentId)
            limit == null || ResponsesRequestInput(target.instructions, items, tools).cost(protocol) < limit
        } catch (_: ReplayProjectionFailure) {
            false
        }
    }
}
