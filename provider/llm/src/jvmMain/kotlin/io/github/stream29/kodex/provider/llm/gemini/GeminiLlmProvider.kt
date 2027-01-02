package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.app.settings.contract.GeminiRowFailure
import io.github.stream29.kodex.app.settings.contract.GeminiRowResult
import io.github.stream29.kodex.app.settings.contract.admitGeminiRow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

private const val GeminiContextBudgetMessage =
    "Gemini cannot fit the prompt and recorded actions within the model context window. Choose a larger context or reduce the configured prefix/tools."

private const val GeminiApplyPatchInvalidArgsMessage =
    "Gemini apply_patch: expected exactly {\"patch\":\"<multiline patch text>\"}. This call was not executed. For another environment, use the grammar's environment_id line and absolute paths."

internal fun geminiRequestMeta(
    elapsedNanoseconds: Long?,
    outputTokens: Long?,
    totalTokens: Long?,
    usage: TokenUsage?,
    contextWindowTokens: Long?,
    retries: Int,
    diagnostics: TokenCountDiagnostics,
    totalElapsedNanoseconds: Long? = null,
): LlmRequestMeta? {
    val validTotal = totalTokens?.takeIf { it >= 0L }
    val validWindow = contextWindowTokens?.takeIf { it > 0L }
    val validTtft = diagnostics.responses?.attempts?.lastOrNull()?.firstProgressNs?.takeIf { it in 1L until Long.MAX_VALUE }
    val validTotalElapsed = totalElapsedNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
    return when {
        elapsedNanoseconds != null && elapsedNanoseconds in 1L until Long.MAX_VALUE && outputTokens != null && outputTokens >= 0L ->
            LlmRequestMeta.Response(
                totalTokens = validTotal,
                elapsedNanoseconds = elapsedNanoseconds,
                outputTokens = outputTokens,
                usage = usage,
                diagnostics = diagnostics,
                retries = retries,
                contextWindowTokens = validWindow,
                ttftNanoseconds = validTtft,
                totalElapsedNanoseconds = validTotalElapsed,
            )
        validTotal != null || validWindow != null -> LlmRequestMeta.Usage(validTotal, validWindow)
        else -> null
    }
}

/**
 * Single-step native Gemini Interactions [LlmTurn] driver bound to one agent, its visible tool
 * specifications, and its [ProviderAuthority]. Performs no autonomous retries, lifecycle writes,
 * queue access, or durable storage reads/writes.
 */
internal class GeminiLlmProvider(
    private val agentId: AgentId,
    toolSpecs: List<ToolSpec>,
    private val authority: ProviderAuthority,
    private val resolveTarget: suspend (String) -> GeminiExecutionTarget?,
    private val clock: Clock = Clock.System,
    private val client: GeminiInteractionsClient = GeminiInteractionsClient(),
) : LlmTurn {
    private val tools: List<JsonObject> = toolSpecs.mapNotNull(::geminiTool)
    private val toolNames: Set<String> = tools.mapNotNull { it.geminiString("name") }.toSet()

    override suspend fun price(input: ModelInput): WindowPrice {
        currentCoroutineContext().ensureActive()
        val settings = input.settings
        requireGeminiRunner(settings)
        val revertClock = input.boundary.frontier.revertClock.value
        val binding = resolveBinding(settings, allowAwaitInitial = false)
        val context = resolveRequestContext(settings, input.workspacePrefix, binding)
        val scope = computeGeminiProjectionScope(
            agentId, revertClock, settings, binding.target, context.system, tools, input.window,
        )
        val full = projectGeminiWindow(input.window, agentId, revertClock, scope)
        val fullCost = estimateGeminiInputTokens(context.system, tools, full)
        val deltaCost = if (binding.target.store) {
            resolveGeminiContinuation(input.window, agentId, revertClock, scope)
                ?.let { estimateGeminiInputTokens(context.system, tools, it.input) } ?: 0L
        } else {
            0L
        }
        return WindowPrice(
            inputTokens = maxOf(fullCost, deltaCost),
            reservedOutputTokens = 0L,
            capacity = binding.effectiveWindow?.takeIf { it > 0L } ?: Long.MAX_VALUE,
            autoCompactThreshold = binding.threshold?.takeIf { it > 0L },
        )
    }

    override suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup {
        currentCoroutineContext().ensureActive()
        val settings = input.settings
        requireGeminiRunner(settings)
        val revertClock = input.boundary.frontier.revertClock.value
        val binding = resolveBinding(settings, allowAwaitInitial = true)
        val context = resolveRequestContext(settings, input.workspacePrefix, binding)
        currentCoroutineContext().ensureActive()
        authority.requireSend(input)
        revalidateBinding(settings, binding)

        val scope = computeGeminiProjectionScope(
            agentId, revertClock, settings, binding.target, context.system, tools, input.window,
        )
        val full = projectGeminiWindow(input.window, agentId, revertClock, scope)
        if (full.isEmpty()) {
            throw SamplingFailure(
                SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null,
                cause = IllegalStateException("Gemini projection produced no sendable input."),
            )
        }
        val reuse = if (binding.target.store) resolveGeminiContinuation(input.window, agentId, revertClock, scope) else null
        val previousInteractionId = reuse?.cursor?.interactionId
        val sendInput = reuse?.input ?: full
        val capacity = binding.effectiveWindow?.takeIf { it > 0L }
        if (capacity != null) {
            val fullCost = estimateGeminiInputTokens(context.system, tools, full)
            val sendCost = if (previousInteractionId != null) estimateGeminiInputTokens(context.system, tools, sendInput) else fullCost
            if (fullCost >= capacity || sendCost >= capacity) {
                throw SamplingFailure(
                    SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null,
                    cause = IllegalStateException(GeminiContextBudgetMessage),
                )
            }
        }

        val startedAt = clock.now().toString()
        val requestMark = TimeSource.Monotonic.markNow()
        val attempt = GeminiStreamAttempt()
        var exposedText = false
        val completedResponse = try {
            client.create(
                apiKey = binding.target.apiKey,
                model = binding.config.model.value,
                input = sendInput,
                previousInteractionId = previousInteractionId,
                store = binding.target.store,
                systemInstruction = context.system,
                tools = tools,
                generationConfig = context.generation,
                stream = true,
                attempt = attempt,
                beforeSend = {
                    currentCoroutineContext().ensureActive()
                    revalidateBinding(settings, binding)
                    authority.requireSend(input)
                },
            ) { delta ->
                if (!exposedText) {
                    exposedText = true
                    preview.emit(AgentStreamEvent.MessageStarted())
                }
                preview.emit(AgentStreamEvent.TextDelta(delta = delta))
            }
        } catch (cancelled: CancellationException) {
            discardOrphanInteraction(binding, previousInteractionId, attempt.createdId)
            throw cancelled
        } catch (failure: GeminiInteractionsException) {
            discardOrphanInteraction(binding, previousInteractionId, failure.observedInteractionId ?: attempt.createdId)
            throw failure.toSamplingFailure(
                hasPrevious = previousInteractionId != null,
                exposed = exposedText,
                now = clock.now(),
            )
        }

        if (exposedText) preview.emit(AgentStreamEvent.PartEnded)

        val requiresTools = completedResponse.status == GeminiInteractionsStatus.REQUIRES_ACTION
        val (projected, drafts) = try {
            val response = projectGeminiResponse(completedResponse.steps, scope.digest, requiresTools)
            response to toPendingDrafts(response.calls)
        } catch (failure: RuntimeException) {
            if (failure is CancellationException) throw failure
            discardOrphanInteraction(binding, previousInteractionId, completedResponse.id)
            throw SamplingFailure(SamplingFailure.Kind.Rejected, exposed = exposedText, retryAfterMs = null, cause = failure)
        }

        val cursor = completedResponse.id?.takeIf { binding.target.store && scope.bound }?.let { interactionId ->
            Continuation.Gemini(
                interactionId = interactionId,
                scope = scope.digest,
                historyDigest = computeGeminiWindowDigest(input.window, projected.commits),
            )
        } ?: Continuation.Invalid("gemini_local_replay")

        val metadataCommits = buildMetadataCommits(
            settings, binding, startedAt, requestMark, attempt, previousInteractionId != null, completedResponse, projected,
        )
        return SampleGroup(parts = projected.commits + metadataCommits + cursor, tools = drafts)
    }

    override suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact? {
        currentCoroutineContext().ensureActive()
        requireGeminiRunner(input.settings)
        // Gemini Interactions has no native remote compaction endpoint; CompactionLayer builds local handoffs.
        return null
    }

    override fun close() = Unit

    private suspend fun resolveBinding(settings: KodexAgentSettings, allowAwaitInitial: Boolean): GeminiBinding {
        val config = requireGeminiRunner(settings)
        val current = resolveTarget(config.providerId)?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: throw ProviderUnavailableException(
            config.providerId,
            "Gemini provider or catalog unavailable. Refresh the catalog and explicitly resume, or choose another model.",
        )
        bindOrNull(config, current)?.let { return it }
        val await = if (allowAwaitInitial) current.awaitInitial else null
        val target = if (await != null) {
            await()?.takeIf {
                it.catalogIdentity === current.catalogIdentity && it.providerId == current.providerId &&
                    it.apiKey == current.apiKey && it.store == current.store
            } ?: throw ProviderUnavailableException(
                config.providerId,
                "Gemini connection or storage setting changed during initial catalog refresh. Refresh the catalog and explicitly resume, or choose another model.",
            )
        } else {
            current
        }
        return bindStrict(config, target)
    }

    private suspend fun revalidateBinding(settings: KodexAgentSettings, expected: GeminiBinding) {
        val config = requireGeminiRunner(settings)
        expected.requireSame(bindStrict(config, resolveTarget(config.providerId)))
    }

    private fun bindOrNull(config: LlmConfig.Gemini, resolved: GeminiExecutionTarget?): GeminiBinding? {
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: return null
        val row = target.catalogRow(config.model) ?: return null
        val projection = row.effectiveProjection()
        val admitted = (admitGeminiRow(config, row) as? GeminiRowResult.Admitted)?.config ?: return null
        return GeminiBinding(admitted, target, row.source, projection.effectiveContextWindow, projection.compactionThreshold)
    }

    private fun bindStrict(config: LlmConfig.Gemini, resolved: GeminiExecutionTarget?): GeminiBinding {
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: throw ProviderUnavailableException(config.providerId)
        val row = target.catalogRow(config.model)
            ?: throw ProviderUnavailableException(config.providerId, "Gemini model unavailable. Refresh the catalog or select another model.")
        val projection = row.effectiveProjection()
        val admitted = when (val result = admitGeminiRow(config, row)) {
            is GeminiRowResult.Admitted -> result.config
            is GeminiRowResult.Rejected -> when (result.reason) {
                GeminiRowFailure.ThinkingLevelUnsupported ->
                    throw ProviderUnavailableException(config.providerId, "Unsupported Gemini thinking level for this model.")
            }
        }
        return GeminiBinding(admitted, target, row.source, projection.effectiveContextWindow, projection.compactionThreshold)
    }

    private suspend fun resolveRequestContext(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        binding: GeminiBinding,
    ): GeminiRequestContext {
        val system = listOfNotNull(settings.instructions, prefix.resolve(settings).renderBuiltIn())
            .filter(String::isNotBlank)
            .joinToString("\n\n")
        val generation = buildJsonObject {
            binding.config.thinkingLevel?.let { put("thinking_level", it.wireName) }
        }
        return GeminiRequestContext(system = system, generation = generation)
    }

    private fun toPendingDrafts(calls: List<ResponseItem.ToolCall>): List<PendingToolDraft> = calls.map { call ->
        // Never dispatch an unadvertised local action from a provider response.
        require(when (call) {
            is ResponseItem.FunctionCall -> call.name in toolNames
            is ResponseItem.CustomToolCall -> call.name == ApplyPatchTools.Name && call.name in toolNames
            is ResponseItem.ClientToolSearchCall -> false
        }) { "Gemini returned an unadvertised local tool." }
        val draft = call.toPendingToolDraft()
        if (call is ResponseItem.FunctionCall && call.namespace == null && call.name == ApplyPatchTools.Name) {
            val invalid = (draft as? PendingToolDraft.Ready)?.record as? PendingInvalidToolCall
            if (invalid != null) PendingToolDraft.Ready(invalid.copy(message = GeminiApplyPatchInvalidArgsMessage)) else draft
        } else {
            draft
        }
    }

    private fun buildMetadataCommits(
        settings: KodexAgentSettings,
        binding: GeminiBinding,
        startedAt: String,
        requestMark: ComparableTimeMark,
        attempt: GeminiStreamAttempt,
        delta: Boolean,
        completedResponse: GeminiInteractionsResponse,
        projected: GeminiResponseProjection,
    ): List<AgentCommit> {
        val attemptDiagnostics = attempt.diagnostics(requestMark, delta)
        val diagnostics = TokenCountDiagnostics(
            turnId = settings.turnId,
            windowId = settings.windowId,
            requestedModel = binding.config.model.value,
            requestedReasoningEffort = binding.config.thinkingLevel?.wireName,
            responses = ResponsesRequestDiagnostics(
                logicalRequestId = UUID.randomUUID().toString(),
                providerId = binding.target.providerId,
                startedAt = startedAt,
                durationNs = requestMark.elapsedNow().inWholeNanoseconds,
                outcome = "Gemini:Success",
                attempts = listOf(attemptDiagnostics),
                reason = null,
            ),
        )
        val usage = completedResponse.usage
        val reportedTotalTokens = usage?.totalTokens?.takeIf { it >= 0L }
        val reportedInputTokens = usage?.totalInputTokens?.takeIf { it >= 0L }
        val reportedOutputTokens = usage?.totalOutputTokens?.takeIf { it >= 0L }
        val cachedTokens = usage?.totalCachedTokens?.takeIf { it >= 0L }
        val thoughtTokens = usage?.totalThoughtTokens?.takeIf { it >= 0L }
        val visible = reportedOutputTokens ?: if (usage?.missing("total_output_tokens") != false) {
            estimateGeminiOutputTokens(completedResponse.steps, projected.calls)
        } else null
        val outputTokens = when {
            visible == null -> null
            thoughtTokens == null -> visible.takeIf { usage?.missing("total_thought_tokens") != false }
            visible > Long.MAX_VALUE - thoughtTokens -> null
            else -> visible + thoughtTokens
        }
        val tokenUsage = if (reportedInputTokens != null && reportedOutputTokens != null &&
            thoughtTokens != null && outputTokens != null && reportedTotalTokens != null
        ) {
            TokenUsage(
                inputTokens = reportedInputTokens,
                outputTokens = outputTokens,
                totalTokens = reportedTotalTokens,
                inputTokensDetails = cachedTokens?.let { TokenUsageInputDetails(cachedTokens = it) },
                outputTokensDetails = TokenUsageOutputDetails(reasoningTokens = thoughtTokens),
            )
        } else null
        val meta = geminiRequestMeta(
            elapsedNanoseconds = completedResponse.elapsedNanoseconds,
            outputTokens = outputTokens,
            totalTokens = reportedTotalTokens,
            usage = tokenUsage,
            contextWindowTokens = binding.effectiveWindow?.takeIf { it > 0L },
            retries = 0,
            diagnostics = diagnostics,
            totalElapsedNanoseconds = attemptDiagnostics.durationNs.takeIf { it in 1L until Long.MAX_VALUE },
        )
        return listOfNotNull(meta, if (meta !is LlmRequestMeta.Response) StableResponsesObservation(diagnostics) else null)
    }

    private fun discardOrphanInteraction(binding: GeminiBinding, previousInteractionId: String?, observedId: String?) {
        if (!binding.target.store) return
        val candidate = observedId?.takeUnless { it.isBlank() || it == previousInteractionId } ?: return
        client.discard(binding.target.apiKey, candidate)
    }
}

private data class GeminiRequestContext(val system: String, val generation: JsonObject)

private class GeminiBinding(
    val config: LlmConfig.Gemini,
    val target: GeminiExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
) {
    fun requireSame(actual: GeminiBinding) {
        if (actual.config != config ||
            actual.target.providerId != target.providerId ||
            actual.target.privateBindingGeneration != target.privateBindingGeneration ||
            actual.target.catalogIdentity !== target.catalogIdentity ||
            actual.target.apiKey != target.apiKey ||
            actual.target.store != target.store ||
            actual.rowSource != rowSource ||
            actual.effectiveWindow != effectiveWindow ||
            actual.threshold != threshold
        ) {
            throw ProviderUnavailableException(config.providerId, "Gemini binding changed. Refresh the catalog or select another model.")
        }
    }
}

private fun requireGeminiRunner(settings: KodexAgentSettings): LlmConfig.Gemini =
    (settings.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value
        ?: throw IllegalArgumentException("GeminiLlmProvider requires AgentRunnerSettings.Gemini.")

private fun CatalogModelRow.effectiveProjection(): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, null, emptyList())

private fun GeminiInteractionsException.toSamplingFailure(
    hasPrevious: Boolean,
    exposed: Boolean,
    now: Instant,
): SamplingFailure {
    val failureKind = when (kind) {
        GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED ->
            if (hasPrevious && !exposed) SamplingFailure.Kind.PreviousIdRejected else SamplingFailure.Kind.Rejected
        GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED -> SamplingFailure.Kind.ContextLengthExceeded
        GeminiInteractionsErrorKind.OUTCOME_UNKNOWN ->
            if (transient != null) SamplingFailure.Kind.Transient else SamplingFailure.Kind.Rejected
        GeminiInteractionsErrorKind.REQUEST_REJECTED -> SamplingFailure.Kind.Rejected
    }
    val retryAfterMs = if (failureKind == SamplingFailure.Kind.Transient && !exposed) {
        retryAfter?.toRetryAfterMs(now)
    } else {
        null
    }
    return SamplingFailure(kind = failureKind, exposed = exposed, retryAfterMs = retryAfterMs, cause = this)
}

private fun OpenAiRetryAfter.toRetryAfterMs(now: Instant): Long = when (this) {
    is OpenAiRetryAfter.Delay -> duration.coerceAtLeast(Duration.ZERO).inWholeMilliseconds
    is OpenAiRetryAfter.Until -> (instant - now).coerceAtLeast(Duration.ZERO).inWholeMilliseconds
}

internal fun estimateGeminiInputTokens(systemInstruction: String, tools: List<JsonObject>, input: List<JsonObject>): Long {
    var chars = systemInstruction.length.toLong()
    for (tool in tools) chars = saturatingAdd(chars, tool.toString().length.toLong())
    for (step in input) chars = saturatingAdd(chars, step.toString().length.toLong())
    return if (chars > Long.MAX_VALUE - 2L) Long.MAX_VALUE / 3L else (chars + 2L) / 3L
}

private fun saturatingAdd(left: Long, right: Long): Long =
    if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

private fun geminiTool(tool: ToolSpec): JsonObject? {
    val parameters = when (tool) {
        is ResponsesApiTool -> Json.encodeToJsonElement(ResponsesApiTool.serializer(), tool).jsonObject["parameters"]
            ?: error("Local tool is missing its parameter schema.")
        is FreeformTool -> if (tool.name != ApplyPatchTools.Name) return null else buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("patch") { put("type", "string") } }
            putJsonArray("required") { add("patch") }
        }
        is ResponsesApiNamespace -> return null
    }
    val (name, description) = when (tool) {
        is ResponsesApiTool -> tool.name to tool.description
        is FreeformTool -> tool.name to "Edit files. Only argument: patch (string). ${tool.format.syntax} ${tool.format.type}:\n${tool.format.definition}"
        is ResponsesApiNamespace -> error("Namespaces are not declared in Gemini.")
    }
    return buildJsonObject {
        put("type", "function")
        put("name", name)
        put("description", description)
        put("parameters", parameters)
    }
}

internal fun estimateGeminiOutputTokens(steps: List<JsonObject>, calls: List<ResponseItem.ToolCall>): Long? {
    var chars = 0L
    var measurable = false
    for (step in steps) {
        if (step.geminiString("type") != "model_output") continue
        for (part in step.geminiObjects("content").orEmpty()) {
            if (part.geminiString("type") == "text") {
                val text = part.geminiString("text") ?: continue
                measurable = true
                chars += text.length.toLong()
            }
        }
    }
    for (call in calls) {
        when (call) {
            is ResponseItem.FunctionCall -> {
                measurable = true
                chars += call.arguments.length.toLong()
            }
            is ResponseItem.CustomToolCall -> {
                measurable = true
                chars += call.input.length.toLong()
            }
            is ResponseItem.ClientToolSearchCall -> Unit
        }
    }
    if (!measurable) return null
    return chars / 4L + if (chars % 4L == 0L) 0L else 1L
}
