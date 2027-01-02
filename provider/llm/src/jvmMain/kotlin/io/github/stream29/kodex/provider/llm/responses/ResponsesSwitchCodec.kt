package io.github.stream29.kodex.provider.llm.responses

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.app.settings.contract.ResponsesRowFailure
import io.github.stream29.kodex.app.settings.contract.ResponsesRowResult
import io.github.stream29.kodex.app.settings.contract.admitResponsesRow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.storeSeq
import io.github.stream29.kodex.provider.llm.*

internal class SwitchTargetUnsupportedException(message: String) : IllegalArgumentException(message)

internal val Recorded<LlmConfig.Responses, FixedLegacyResponses>.providerId: String
    get() = when (this) { is Recorded.Current -> value.providerId; is Recorded.Legacy -> value.providerId }

internal val Recorded<LlmConfig.Responses, FixedLegacyResponses>.model: OpenAiModelId
    get() = when (this) { is Recorded.Current -> value.model; is Recorded.Legacy -> value.model }

internal data class ResponsesRequestInput(val instructions: String, val input: List<ResponseItem.HistoryItem>, val tools: List<ToolSpec>) {
    fun cost(protocol: OpenAiResponsesProtocol): Long = estimateResponsesInputTokens(input, instructions, tools, protocol)
}

/** Comparable pricing/rejection domain for one live Responses binding. */
internal data class ResponsesCostDomain(val protocol: String, val providerId: String, val generation: String?, val model: String)

/** Provenance-aware Responses binding derived from one live catalog snapshot. */
internal class ResponsesBinding(
    val config: LlmConfig.Responses,
    val recordedConfig: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    val executionTarget: ProviderExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
    val supportsImage: Boolean = true,
    val contextWindow: Long? = effectiveWindow,
    val maxOutputTokens: Long? = null,
) {
    val providerId: String get() = executionTarget.providerId
    val target: ProviderTarget get() = executionTarget.target
    val protocol: OpenAiResponsesProtocol get() = executionTarget.protocol
    val compactionMode: ResponsesCompactionMode get() = executionTarget.compactionMode
    val costDomain = ResponsesCostDomain(executionTarget.protocol.name, config.providerId, executionTarget.privateBindingGeneration, config.model.value)
    val reservedOutputTokens: Long
        get() {
            val total = contextWindow?.takeIf { it > 0L } ?: return 0L
            val usable = effectiveWindow?.takeIf { it in 1L..total } ?: return 0L
            return total - usable
        }

    fun price(inputTokens: Long): WindowPrice {
        val total = contextWindow?.takeIf { it > 0L } ?: effectiveWindow?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val usable = effectiveWindow?.takeIf { it in 1L..total } ?: total
        return WindowPrice(inputTokens.coerceAtLeast(0L), (total - usable).coerceAtLeast(0L), total)
    }

    /** Strict ceiling for handoff candidates (must be strictly below both effectiveWindow and rejectedCost). */
    fun handoffCapacity(rejectedCost: Long? = null): Long? = listOfNotNull(effectiveWindow, rejectedCost).minOrNull()

    fun requireSame(actual: ResponsesBinding) {
        if (actual.config != config || actual.recordedConfig != recordedConfig || actual.providerId != providerId ||
            actual.executionTarget.catalogIdentity !== executionTarget.catalogIdentity ||
            actual.executionTarget.privateBindingGeneration != executionTarget.privateBindingGeneration ||
            actual.rowSource != rowSource || actual.protocol != protocol || actual.target != target ||
            actual.compactionMode != compactionMode || actual.contextWindow != contextWindow ||
            actual.effectiveWindow != effectiveWindow || actual.threshold != threshold ||
            actual.maxOutputTokens != maxOutputTokens || actual.supportsImage != supportsImage
        ) {
            throw ProviderUnavailableException(config.providerId, "Responses binding changed. Refresh the catalog or select another model.")
        }
    }
}

private fun CatalogModelRow.effectiveProjection(protocol: OpenAiResponsesProtocol): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, protocol, emptyList())

private fun responsesRowErrorDetail(
    recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>, protocol: OpenAiResponsesProtocol,
    reason: ResponsesRowFailure, row: CatalogModelRow, proj: EffectiveModelProjection, requireImage: Boolean,
): String {
    val providerId = recorded.providerId
    val model = recorded.model
    return when (reason) {
        ResponsesRowFailure.RowIneligible -> when {
            row.disabled || proj.disabled -> "Model '${model.value}' is disabled for provider '$providerId'."
            !proj.apiSupported -> "Model '${model.value}' is not supported in the API for provider '$providerId'."
            !proj.supportsTextInput -> "Model '${model.value}' does not support text input for provider '$providerId'."
            requireImage && !proj.supportsImageInput -> "Model '${model.value}' does not support image input for provider '$providerId'."
            else -> "Model '${model.value}' is not eligible for Responses execution on provider '$providerId'."
        }
        ResponsesRowFailure.ProtocolMismatch -> when (recorded) {
            is Recorded.Current -> when (recorded.value) {
                is LlmConfig.Codex -> "Codex configuration does not match protocol '$protocol' for provider '$providerId'."
                is LlmConfig.DeepSeek -> "DeepSeek configuration does not match protocol '$protocol' for provider '$providerId'."
            }
            is Recorded.Legacy -> "Unsupported protocol '$protocol' for provider '$providerId'."
        }
        ResponsesRowFailure.LegacyEffortInvalid -> "The legacy reasoning effort is unavailable for provider '$providerId'."
        ResponsesRowFailure.LegacyTierUnsupported -> "Legacy service tier is not supported on DeepSeek provider '$providerId'."
        ResponsesRowFailure.ParameterUnsupported ->
            if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) "The selected model or reasoning effort is unavailable for provider '$providerId'."
            else "The selected model, reasoning effort, or service tier is unavailable for provider '$providerId'."
    }
}

internal enum class BindingEntry {
    Initial, Compact, SwitchPrepare, SwitchRevalidate, MaintenanceCheck, RequestWindowCheck, SamplingCheck, ManualCheck,
}

private val bindingLogger = KotlinLogging.logger {}

internal fun tryResolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
): ResponsesBinding? = resolveBindingInternal(settings, resolved, requireImage, entry = null, throwOnFailure = false)

internal fun resolveResponsesBinding(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean = false,
    entry: BindingEntry? = null,
): ResponsesBinding = checkNotNull(resolveBindingInternal(settings, resolved, requireImage, entry, throwOnFailure = true))

private fun resolveBindingInternal(
    settings: KodexAgentSettings,
    resolved: ProviderExecutionTarget?,
    requireImage: Boolean,
    entry: BindingEntry?,
    throwOnFailure: Boolean,
): ResponsesBinding? {
    val recorded = (settings.runner as AgentRunnerSettings.Responses).providerConfig
    val providerId = recorded.providerId
    val model = recorded.model
    val target = resolved?.takeIf {
        it.providerId == providerId && it.catalogIdentity != null && it.protocol != OpenAiResponsesProtocol.Unknown
    } ?: if (throwOnFailure) throw ProviderUnavailableException(providerId) else return null
    val protocol = target.protocol
    val row = target.catalogRow(model) ?: run {
        if (!throwOnFailure) return null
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
        is ResponsesRowResult.Rejected -> if (throwOnFailure) {
            throw ProviderUnavailableException(providerId, responsesRowErrorDetail(recorded, protocol, result.reason, row, proj, requireImage))
        } else return null
    }
    return ResponsesBinding(
        config, recorded, target, row.source, proj.effectiveContextWindow, proj.compactionThreshold,
        proj.supportsImageInput, proj.contextWindow, proj.maxOutputTokens,
    )
}

/** Builds the exact full instructions string sent with a Responses request. */
internal fun responsesRequestInstructions(settings: KodexAgentSettings, prefix: String): String =
    listOf(settings.instructions, prefix).filter { it.isNotBlank() }.joinToString("\n\n")

/** Frozen single-window input for Responses switch planning over `W + Δ`. */
internal data class ResponsesSwitchInput(
    val agentId: AgentId?,
    val revertClock: RevertClock,
    val handoffThrough: HistoryPosition?,
    val window: ModelWindow,
    val settled: List<AgentCommit.CompletedTool> = emptyList(),
    val renderedPrefix: String? = null,
    val prefixSource: AgentContextPrefixSource? = null,
    val resolvedPrevious: LlmConfig.Responses? = null,
    val pendingEmptyAtGroup: ((Long) -> Boolean)? = null,
    val storage: KodexAgentStorage? = null,
)

internal sealed interface ResponsesSwitchDecision {
    data object ReplayWindow : ResponsesSwitchDecision
    data class FreshWindow(val checkpoint: CompactionPoint, val tier: ResponsesProjectionTier) : ResponsesSwitchDecision
}

internal data class ResponsesSwitchPlan(
    val decision: ResponsesSwitchDecision,
    val boundary: HistoryPosition?,
    val effectivePrivateInvalidThrough: HistoryPosition?,
    val binding: ResponsesBinding,
    val requiresImage: Boolean,
    val target: KodexAgentSettings,
    val price: WindowPrice,
) {
    val checkpoint: CompactionPoint? get() = (decision as? ResponsesSwitchDecision.FreshWindow)?.checkpoint
}

/** Single-window Responses switch evaluator: prefers direct replay, enforces monotone private fence. */
internal class ResponsesSwitchCodec(
    private val tools: List<ToolSpec>,
    private val providerResolver: suspend (String) -> ProviderExecutionTarget?,
) {
    suspend fun prepare(source: KodexAgentSettings, target: KodexAgentSettings, input: ResponsesSwitchInput): ResponsesSwitchPlan {
        val targetRunner = target.runner as? AgentRunnerSettings.Responses
            ?: throw SwitchTargetUnsupportedException("Target runner is not Responses.")
        val targetConfig = when (val recorded = targetRunner.providerConfig) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> throw SwitchTargetUnsupportedException("Legacy Responses configuration cannot be used as a switch target.")
        }
        val resolvedTarget = providerResolver(targetConfig.providerId)
        // Never veto a pure-text target based on old history images; check candidate content instead.
        val binding = resolveResponsesBinding(target, resolvedTarget, requireImage = false, entry = BindingEntry.SwitchPrepare)
        val resolvedProtocol = binding.protocol
        if (!resolvedProtocol.policy.supports(targetRunner, tools)) {
            throw SwitchTargetUnsupportedException("Unsupported DeepSeek request options or tools.")
        }
        val boundary = input.handoffThrough
        val priorBound = maxHistoryPosition(source.privateInvalidThrough, target.privateInvalidThrough)
        val bindingCompatible = isPrivateBindingCompatible(source, target, input.resolvedPrevious)
        val projectionInvalidThrough = if (bindingCompatible) priorBound else maxHistoryPosition(priorBound, boundary)
        val renderedPrefix = input.renderedPrefix ?: try {
            input.prefixSource?.resolve(target)?.renderBuiltIn().orEmpty()
        } catch (failure: ContextScanRejected) {
            failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            // An unavailable workspace scan is not a catalog rejection; sampling re-checks before send.
            ""
        }
        val pendingEmpty: (Long) -> Boolean = input.pendingEmptyAtGroup ?: input.storage?.let { readStorage ->
            val resolved = readStorage.resolvePendingEmptyByGroup(input.window, input.revertClock)
            val lookup: (Long) -> Boolean = { groupIndex -> resolved[groupIndex] == true }
            lookup
        } ?: { true }
        val evidence = input.window.responsesSlots(
            input.settled, input.agentId?.let { WindowBranch(it, input.revertClock) }, pendingEmpty,
        )
        val replay = ResponsesWindow(
            target, binding.config, resolvedProtocol, renderedPrefix, tools, input.agentId, input.revertClock.value,
            input.window.checkpoint?.position, projectionInvalidThrough, binding.executionTarget.privateBindingGeneration,
        )
        val full = try {
            replay.project(evidence)
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw SwitchTargetUnsupportedException(failure.message.orEmpty())
            null
        }
        val allowImages = binding.supportsImage
        val capacity = binding.effectiveWindow
        val fullCost = full?.cost(resolvedProtocol)
        val requiresImage = full?.containsImageInput() == true || evidence.containsImageInput()
        val (decision, finalRequiresImage, finalCost) = if (full != null && fullCost != null &&
            (allowImages || !requiresImage) && (capacity == null || fullCost < capacity)
        ) {
            Triple(ResponsesSwitchDecision.ReplayWindow, requiresImage, fullCost)
        } else {
            if (boundary == null) throw SwitchMinimumCapacityExceeded("The target cannot fit its fixed request.")
            val pointer = CompactionPoint.Handoff(boundary.commitIndex, boundary.partIndex)
            val selection = replay.selectDetailed(evidence, pointer, limit = null, HandoffCause.Soft, capacity, allowImages)
                ?: throw SwitchMinimumCapacityExceeded("The target cannot fit its fixed request and history pointer.")
            Triple(ResponsesSwitchDecision.FreshWindow(selection.checkpoint, selection.tier), selection.requiresImage, selection.projectedCost)
        }
        val writtenCheckpoint = (decision as? ResponsesSwitchDecision.FreshWindow)?.checkpoint
        if (!bindingCompatible && writtenCheckpoint?.containsCommitPrivateContent() == true) {
            throw SwitchTargetUnsupportedException("Cross-binding switch checkpoint cannot carry private content.")
        }
        if (finalRequiresImage) {
            resolveResponsesBinding(target, resolvedTarget, requireImage = true, entry = BindingEntry.SwitchPrepare)
        }
        val effectiveInvalid = if (bindingCompatible || !input.window.hasUnmaskedPrivateContent(priorBound)) priorBound
            else maxHistoryPosition(priorBound, boundary)
        return ResponsesSwitchPlan(decision, boundary, effectiveInvalid, binding, finalRequiresImage, target, binding.price(finalCost))
    }

    suspend fun revalidate(plan: ResponsesSwitchPlan) {
        plan.binding.requireSame(
            resolveResponsesBinding(plan.target, providerResolver(plan.binding.providerId), plan.requiresImage, BindingEntry.SwitchRevalidate),
        )
    }
}

private fun ModelWindow.hasUnmaskedPrivateContent(invalidThrough: HistoryPosition?): Boolean {
    val cp = checkpoint
    if (cp != null && (invalidThrough == null || cp.position > invalidThrough) && cp.commit.containsCommitPrivateContent()) return true
    return suffix.any { (invalidThrough == null || it.position > invalidThrough) && it.commit.containsCommitPrivateContent() }
}
