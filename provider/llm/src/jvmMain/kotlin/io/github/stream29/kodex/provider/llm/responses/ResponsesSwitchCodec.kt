package io.github.stream29.kodex.provider.llm.responses

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.settings.contract.ResponsesRowFailure
import io.github.stream29.kodex.app.settings.contract.ResponsesRowResult
import io.github.stream29.kodex.app.settings.contract.admitResponsesRow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.storeSeq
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

private fun CatalogModelRow.effectiveProjection(protocol: OpenAiResponsesProtocol): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, protocol, emptyList())

private fun responsesRowErrorDetail(
    recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    protocol: OpenAiResponsesProtocol,
    reason: ResponsesRowFailure,
    row: CatalogModelRow,
    proj: EffectiveModelProjection,
    requireImage: Boolean,
): String {
    val providerId = recorded.providerId
    val model = recorded.model
    return when (reason) {
        ResponsesRowFailure.RowIneligible -> when {
            row.disabled || proj.disabled ->
                "Model '${model.value}' is disabled for provider '$providerId'."
            !proj.apiSupported ->
                "Model '${model.value}' is not supported in the API for provider '$providerId'."
            !proj.supportsTextInput ->
                "Model '${model.value}' does not support text input for provider '$providerId'."
            requireImage && !proj.supportsImageInput ->
                "Model '${model.value}' does not support image input for provider '$providerId'."
            else ->
                "Model '${model.value}' is not eligible for Responses execution on provider '$providerId'."
        }
        ResponsesRowFailure.ProtocolMismatch -> when (recorded) {
            is Recorded.Current -> when (recorded.value) {
                is LlmConfig.Codex ->
                    "Codex configuration does not match protocol '$protocol' for provider '$providerId'."
                is LlmConfig.DeepSeek ->
                    "DeepSeek configuration does not match protocol '$protocol' for provider '$providerId'."
            }
            is Recorded.Legacy ->
                "Unsupported protocol '$protocol' for provider '$providerId'."
        }
        ResponsesRowFailure.LegacyEffortInvalid ->
            "The legacy reasoning effort is unavailable for provider '$providerId'."
        ResponsesRowFailure.LegacyTierUnsupported ->
            "Legacy service tier is not supported on DeepSeek provider '$providerId'."
        ResponsesRowFailure.ParameterUnsupported ->
            if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
                "The selected model or reasoning effort is unavailable for provider '$providerId'."
            } else {
                "The selected model, reasoning effort, or service tier is unavailable for provider '$providerId'."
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
    val proj = row.effectiveProjection(protocol)
    val config = when (val result = admitResponsesRow(recorded, protocol, row, requireImage = requireImage)) {
        is ResponsesRowResult.Admitted -> result.config
        is ResponsesRowResult.Rejected -> return null
    }
    return ResponsesBinding(
        config = config,
        recordedConfig = recorded,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = proj.effectiveContextWindow,
        threshold = proj.compactionThreshold,
        supportsImage = proj.supportsImageInput,
    )
}

internal enum class BindingEntry {
    Initial, Compact, SwitchPrepare, SwitchRevalidate, MaintenanceCheck, RequestWindowCheck, SamplingCheck, ManualCheck,
}

private val bindingLogger = KotlinLogging.logger {}

internal fun resolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
    entry: BindingEntry? = null,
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
    val row = target.catalogRow(model) ?: run {
        if (entry != null) bindingLogger.info {
            val remote = target.baseModels
            val extras = target.effectiveExtraModelIds
            val baseSource = when {
                remote?.any { it.slug == model } == true -> "remote"
                remote == null || extras == null -> "unknown"
                model in extras -> "configured"
                else -> "absent"
            }
            val seq = (target.catalogIdentity as? OpenAiModelCatalogStore)?.storeSeq
            "bindingRowMiss entry=${entry.name.replaceFirstChar { it.lowercaseChar() }} storeSeq=${seq ?: "na"} " +
                "baseModelCount=${remote?.size ?: "na"} effectiveExtraCount=${extras?.size ?: "na"} baseSource=$baseSource"
        }
        throw ProviderUnavailableException(
            providerId,
            "Model '${model.value}' is unavailable for provider '$providerId'. Refresh the catalog or select another model.",
        )
    }
    val proj = row.effectiveProjection(protocol)
    val config = when (val result = admitResponsesRow(recorded, protocol, row, requireImage = requireImage)) {
        is ResponsesRowResult.Admitted -> result.config
        is ResponsesRowResult.Rejected -> throw ProviderUnavailableException(
            providerId,
            responsesRowErrorDetail(recorded, protocol, result.reason, row, proj, requireImage),
        )
    }
    return ResponsesBinding(
        config = config,
        recordedConfig = recorded,
        executionTarget = target,
        rowSource = row.source,
        effectiveWindow = proj.effectiveContextWindow,
        threshold = proj.compactionThreshold,
        supportsImage = proj.supportsImageInput,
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
        val binding = resolveResponsesBinding(target, resolvedTarget, requireImage = false, entry = BindingEntry.SwitchPrepare)
        val resolvedProtocol = binding.protocol
        if (!resolvedProtocol.policy.supports(targetRunner, tools)) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val allowSuffixOpaque = resolvedProtocol.policy.nativeCompaction &&
            isPrivateBindingCompatible(source, target)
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
                kind = SwitchWindowKind.ReplayWindow,
                boundary = boundary,
                progressability = SwitchProgressability.Unknown("Workspace prefix is temporarily unavailable."),
            ) to false
            evidence.ambiguous -> SwitchWindowPlan(
                kind = SwitchWindowKind.ReplayWindow,
                boundary = boundary,
                progressability = SwitchProgressability.Unknown("Previous checkpoint boundary is ambiguous."),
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
                    allowSuffixOpaque = allowSuffixOpaque,
                    privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                )
                val fastInput = try {
                    replay.project(evidence)
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
                    null
                }
                val fastRequiresImage = fastInput?.containsImageInput() == true || evidence.containsImageInput()
                val fastCost = fastInput?.cost(resolvedProtocol)
                // Tiers 2 & 3 share the same projection: never rewrite a checkpoint just to mask private content.
                // Switches never re-cut on soft thresholds; replay when full projection fits hard capacity.
                val fastFits = fastInput != null &&
                    (allowImages || !fastRequiresImage) &&
                    (capacity == null || (fastCost != null && fastCost <= capacity))
                when {
                    fastFits -> SwitchWindowPlan(
                        kind = SwitchWindowKind.ReplayWindow,
                        boundary = boundary,
                        progressability = SwitchProgressability.Progressable("Full window replay passed strict checks."),
                    ) to fastRequiresImage
                    sampling.blocksCompaction -> SwitchWindowPlan(
                        kind = SwitchWindowKind.ReplayWindow,
                        boundary = boundary,
                        progressability = SwitchProgressability.Blocked(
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
                                kind = SwitchWindowKind.ReplayWindow,
                                boundary = boundary,
                                progressability = SwitchProgressability.Blocked(
                                    "No legal checkpoint preserves active work within target constraints.",
                                ),
                            ) to false
                        } else {
                            SwitchWindowPlan(
                                kind = SwitchWindowKind.FreshWindow(chosen),
                                boundary = boundary,
                                progressability = SwitchProgressability.Progressable(
                                    "Local checkpoint preserved active work within target constraints.",
                                ),
                            ) to chosen.containsImageInput()
                        }
                    }
                }
            }
        }
        if (finalRequiresImage) {
            resolveResponsesBinding(target, resolvedTarget, requireImage = true, entry = BindingEntry.SwitchPrepare)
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
                entry = BindingEntry.SwitchRevalidate,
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
        if (prepared) return checkNotNull(preparedPlan).kind is SwitchWindowKind.ReplayWindow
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
