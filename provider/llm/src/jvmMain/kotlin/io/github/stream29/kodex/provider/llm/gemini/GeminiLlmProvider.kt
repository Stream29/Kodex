package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentruntime.contract.observeTurnWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.TimeSource

internal fun geminiRequestMeta(
    elapsedNanoseconds: Long?, outputTokens: Long?, totalTokens: Long?, usage: TokenUsage?,
    contextWindowTokens: Long?, retries: Int, diagnostics: TokenCountDiagnostics,
): LlmRequestMeta? = when {
    elapsedNanoseconds != null && elapsedNanoseconds in 1L until Long.MAX_VALUE && outputTokens != null ->
        LlmRequestMeta.Response(
            totalTokens = totalTokens, elapsedNanoseconds = elapsedNanoseconds, outputTokens = outputTokens,
            usage = usage, diagnostics = diagnostics, retries = retries, contextWindowTokens = contextWindowTokens,
            ttftNanoseconds = diagnostics.responses?.attempts?.lastOrNull()?.firstProgressNs?.takeIf { it > 0 },
        )
    totalTokens != null || contextWindowTokens != null -> LlmRequestMeta.Usage(totalTokens, contextWindowTokens)
    else -> null
}

/** Native Gemini driver. */
internal class GeminiLlmProvider(
    private val resolveTarget: suspend (String) -> GeminiExecutionTarget?,
    toolSpecs: List<ToolSpec>,
    private val clock: Clock = Clock.System,
) : LlmProtocol {
    private val client = GeminiInteractionsClient()
    private val tools = toolSpecs.mapNotNull(::geminiTool)
    private val toolNames = tools.mapNotNull { it.geminiString("name") }.toSet()

    private enum class PreemptionWinner {
        Preempted,
        Committing,
    }

    private class PreemptedCancellation : CancellationException("Gemini sampling preempted.")

    private val recovery = GeminiRecovery(resolveTarget, tools)
    override val replay: SwitchCodec = recovery.replay

    override suspend fun requestLlm(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish = coroutineScope {
        if (host.hasValidPreemptingControl()) return@coroutineScope RequestFinish.Deferred
        val gateLock = Any()
        var winner: PreemptionWinner? = null
        var cancellableWork: Job? = null

        val preemptingObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            host.observePreemptingControl().collect {
                if (synchronized(gateLock) { winner != null }) return@collect
                val valid = try {
                    host.hasValidPreemptingControl()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@collect
                }
                if (!valid) return@collect
                val jobToCancel = synchronized(gateLock) {
                    if (winner != null) return@collect
                    winner = PreemptionWinner.Preempted
                    cancellableWork
                }
                jobToCancel?.cancel(PreemptedCancellation())
                return@collect
            }
        }
        val inFlight = async {
            observeTurnWork {
                request(
                    host = host,
                    prefix = prefix,
                    isPreempted = { synchronized(gateLock) { winner == PreemptionWinner.Preempted } },
                    tryWinCommit = {
                        synchronized(gateLock) {
                            if (winner != null) {
                                false
                            } else {
                                winner = PreemptionWinner.Committing
                                true
                            }
                        }
                    },
                    runPreemptable = { block ->
                        if (synchronized(gateLock) { winner == PreemptionWinner.Preempted }) {
                            throw PreemptedCancellation()
                        }
                        coroutineScope {
                            val child = async { block() }
                            var cancelImmediately = false
                            synchronized(gateLock) {
                                if (winner == PreemptionWinner.Preempted) {
                                    cancelImmediately = true
                                } else {
                                    cancellableWork = child
                                }
                            }
                            if (cancelImmediately) child.cancel(PreemptedCancellation())
                            try {
                                child.await()
                            } finally {
                                synchronized(gateLock) {
                                    if (cancellableWork === child) cancellableWork = null
                                }
                            }
                        }
                    },
                )
            }
        }
        try {
            inFlight.await()
        } finally {
            withContext(NonCancellable) { preemptingObserver.cancelAndJoin() }
        }
    }

    private suspend fun request(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        isPreempted: () -> Boolean,
        tryWinCommit: () -> Boolean,
        runPreemptable: suspend (suspend () -> Any?) -> Any?,
    ): RequestFinish {
        var attempted = false
        var sentAnyRequest = false
        val recoveryWindow = GeminiRecoveryWindow(recovery, host)
        val storage = host.storage
        var prepared: Binding? = null
        var evidence: SamplingEvidence? = null
        var expected: MainTrackFrontier? = null
        var retries = 0
        var assessedRecovery = false
        var fallback: StableRetry? = null
        val attempts = mutableListOf<ResponsesAttemptDiagnostics>()
        val startedAt by lazy { clock.now().toString() }
        val mark by lazy { TimeSource.Monotonic.markNow() }

        fun preemptedFinish(): RequestFinish =
            if (attempted) RequestFinish.Continue else RequestFinish.Deferred

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        suspend fun requireSendable() {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
        }

        try {
            while (true) {
                if (isPreempted() || host.hasValidPreemptingControl()) {
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    return preemptedFinish()
                }
                host.requireActiveTurn()
                var frontier = host.currentFrontier()
                expected = frontier
                val settings = storage.geminiSettings(frontier)
                val historyThrough = storage.contentHeadAt(frontier)
                var replayThrough = historyThrough
                val modelWindow = storage.modelWindowAt(
                    TimelineHead(frontier.revertClock, historyThrough),
                    GeminiWindowTypes,
                )
                val sampling = modelWindow.samplingEvidence()
                evidence = sampling
                // A checkpoint may advance the recovery boundary, but it does not start a new request.
                if (!assessedRecovery) {
                    retries = sampling.geminiRetries()
                    assessedRecovery = true
                }
                val binding = prepared?.also { recovery.revalidate(settings, it) }
                    ?: preemptable { binding(settings) }.also { prepared = it }
                val context = preemptable {
                    currentCoroutineContext().ensureActive()
                    if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
                    val resolved = recovery.requestContext(settings, prefix, binding)
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    val currentFrontier = host.currentFrontier()
                    if (currentFrontier != frontier) {
                        throw MainTrackFrontierMismatchException(
                            frontier.turnClock, frontier.mainTrackIndex, currentFrontier,
                        )
                    }
                    recovery.revalidate(settings, binding)
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
                    resolved
                }
                recoveryWindow.prepare(frontier, settings, binding, context, historyThrough, modelWindow)
                val rows = modelWindow.geminiWindowRows(storage.agentId, frontier.revertClock)
                val scope = context.scope(storage, frontier, settings, binding.target)
                val full = safeProjection(rows, scope)
                if (full == null) {
                    check(!sampling.blocksCompaction) { GeminiCompactionBlockedMessage }
                    check(recoveryWindow.forced(frontier, settings)) { GeminiRecoveryBudgetMessage }
                    continue
                }
                recoveryWindow.checkRetry(full)
                if (!sampling.blocksCompaction && !context.fits(full) && recoveryWindow.preCompact(frontier)) continue
                if (full.isEmpty()) return if (attempted) RequestFinish.Finish else RequestFinish.Skipped
                val candidate = if (binding.target.store) modelWindow.geminiCursor(scope, rows) else null
                var previous = candidate?.second?.interactionId
                var input = candidate?.let { (position, _) -> safeProjection(rows, scope, after = position) }
                    ?.takeIf { it.isNotEmpty() } ?: full.also { previous = null }

                var logicalId = UUID.randomUUID().toString()
                var needsDispatch = true
                fun receipt(outcome: String) = TokenCountDiagnostics(
                    turnId = settings.turnId,
                    windowId = settings.windowId,
                    requestedModel = binding.config.model.value,
                    requestedReasoningEffort = binding.config.thinkingLevel?.wireName,
                    responses = ResponsesRequestDiagnostics(
                        logicalId,
                        binding.target.providerId,
                        startedAt,
                        mark.elapsedNow().inWholeNanoseconds,
                        "Gemini:$outcome",
                        attempts.toList(),
                        reason = if (outcome != "DispatchPending" && outcome != "TransientFailure") null
                            else if (binding.target.store) GEMINI_STORED_DISPATCH else GEMINI_PURE_DISPATCH,
                    ),
                )

                var retryOuterLoop = false
                while (true) {
                    requireSendable()
                    recovery.revalidate(settings, binding)
                    requireSendable()
                    // Exactly one pending dispatch per logical ID, including after transport failures.
                    if (needsDispatch) {
                        host.commit(
                            frontier,
                            listOfNotNull(fallback, StableResponsesObservation(receipt("DispatchPending"))),
                            replayThrough = replayThrough,
                        )
                        fallback?.let { retries = it.attempt }
                        fallback = null
                        needsDispatch = false
                    }
                    val attempt = GeminiStreamAttempt()
                    var exposedText = false
                    var sentThisAttempt = false
                    try {
                        return preemptable {
                            host.withStreamingOutput {
                                host.requireActiveTurn()
                                val completedResponse = client.create(
                                    apiKey = binding.target.apiKey, model = binding.config.model.value,
                                    input = input, previousInteractionId = previous, store = binding.target.store,
                                    systemInstruction = context.system, tools = tools, generationConfig = context.generation,
                                    stream = true,
                                    attempt = attempt,
                                    beforeSend = {
                                        recovery.revalidate(settings, binding)
                                        requireSendable()
                                        sentThisAttempt = true
                                        sentAnyRequest = true
                                        attempted = true
                                    },
                                ) { delta ->
                                    if (!exposedText) emit(AgentStreamEvent.MessageStarted())
                                    exposedText = true
                                    emit(AgentStreamEvent.TextDelta(delta = delta))
                                }
                                attempts += attempt.diagnostics(mark, previous != null)
                                if (exposedText) emit(AgentStreamEvent.PartEnded)
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    return@withStreamingOutput preemptedFinish()
                                }
                                // Serialize preemption win vs closed-batch commit win on the single request gate.
                                if (!tryWinCommit()) {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    return@withStreamingOutput preemptedFinish()
                                }
                                val requiresTools = completedResponse.status == GeminiInteractionsStatus.REQUIRES_ACTION
                                val projected = projectGeminiResponse(completedResponse.steps, scope, requiresTools)
                                val drafts = projected.calls.map { call ->
                                    // Never dispatch an unadvertised local action from a provider response.
                                    require(when (call) {
                                        is ResponseItem.FunctionCall -> call.name in toolNames
                                        is ResponseItem.CustomToolCall -> call.name == ApplyPatchTools.Name && call.name in toolNames
                                        is ResponseItem.ClientToolSearchCall -> false
                                    }) { "Gemini returned an unadvertised local tool." }
                                    val draft = call.toPendingToolDraft()
                                    if (call is ResponseItem.FunctionCall &&
                                        call.namespace == null &&
                                        call.name == ApplyPatchTools.Name
                                    ) {
                                        val invalid = (draft as? PendingToolDraft.Ready)?.record as? PendingInvalidToolCall
                                        if (invalid != null) {
                                            PendingToolDraft.Ready(
                                                invalid.copy(
                                                    message = "Gemini apply_patch: expected exactly {\"patch\":\"<multiline patch text>\"}. This call was not executed. For another environment, use the grammar's environment_id line and absolute paths.",
                                                ),
                                            )
                                        } else {
                                            draft
                                        }
                                    } else {
                                        draft
                                    }
                                }
                                val cursor = completedResponse.id?.takeIf { binding.target.store }?.let {
                                    Continuation.Gemini(it, scope, geminiHistoryDigest(rows.map { row -> row.commit } +
                                        projected.commits.filterNot { item -> item is Completed }))
                                } ?: Continuation.Invalid("gemini_local_replay")
                                val usage = completedResponse.usage
                                val reportedTotalTokens = usage?.totalTokens
                                val reportedInputTokens = usage?.totalInputTokens
                                val reportedOutputTokens = usage?.totalOutputTokens
                                val cachedTokens = usage?.totalCachedTokens
                                val thoughtTokens = usage?.totalThoughtTokens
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
                                } else {
                                    null
                                }
                                val contextWindowTokens = binding.effectiveWindow?.takeIf { it > 0L }
                                val successDiagnostics = receipt("Success")
                                val meta = geminiRequestMeta(
                                    completedResponse.elapsedNanoseconds, outputTokens, reportedTotalTokens, tokenUsage,
                                    contextWindowTokens, retries, successDiagnostics,
                                )
                                val batch = projected.commits + samplingRecords(meta, successDiagnostics) + cursor
                                val hasSealableOutput = drafts.isNotEmpty() ||
                                    batch.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
                                try {
                                    host.commitModelResponse(frontier, batch, drafts.takeIf { it.isNotEmpty() }, replayThrough = replayThrough)
                                } catch (failure: Exception) {
                                    if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) throw failure
                                    val observed = try {
                                        storage.successAfter(frontier, replayThrough, logicalId, "Gemini:Success")
                                            ?: error("No matching durable Gemini response receipt is visible.")
                                    } catch (readFailure: Exception) {
                                        if (readFailure.isProviderWriteOwnershipLost()) throw readFailure
                                        failure.addSuppressed(readFailure)
                                        throw RecoverableTurnInterruptionException(
                                            "Gemini request $logicalId completed remotely but its local commit could not be confirmed.",
                                            failure,
                                        )
                                    }
                                    host.settleRecoveredModelResponse(frontier, observed, hasSealableOutput)
                                    host.confirmModelResponse(frontier, observed, drafts)
                                }
                                if (requiresTools) RequestFinish.Continue else RequestFinish.Finish
                            }
                        }
                    } catch (failure: ProviderUnavailableException) {
                        if (!sentThisAttempt) {
                            currentCoroutineContext().ensureActive()
                            host.commit(
                                frontier,
                                listOf(StableResponsesObservation(receipt("Rejected"))),
                                replayThrough = replayThrough,
                            )
                        }
                        throw failure
                    } catch (cancelled: PreemptedCancellation) {
                        if (!sentThisAttempt) {
                            currentCoroutineContext().ensureActive()
                            host.requireActiveTurn()
                            host.commit(
                                frontier,
                                listOf(StableResponsesObservation(receipt("Rejected"))),
                                replayThrough = replayThrough,
                            )
                        }
                        throw cancelled
                    } catch (failure: GeminiInteractionsException) {
                        if (!sentThisAttempt) throw failure
                        attempts += attempt.diagnostics(mark, previous != null, failure)
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        if (binding.target.store) {
                            failure.observedInteractionId?.takeUnless { it == previous }?.let {
                                client.discard(binding.target.apiKey, it)
                            }
                        }
                        if (failure.kind == GeminiInteractionsErrorKind.OUTCOME_UNKNOWN || exposedText) {
                            val transient = !exposedText && failure.transient != null
                            val observation = StableResponsesObservation(
                                receipt(if (transient) "TransientFailure" else "OutcomeUnconfirmed"),
                            )
                            val retry = failure.nextGeminiRetry(retries, exposedText)
                            if (retry != null) requireSendable()
                            host.commit(frontier, listOfNotNull(observation, retry), replayThrough = replayThrough)
                            if (retry == null) throw failure
                            retries = retry.attempt
                            preemptable {
                                requireSendable()
                                delay((1_000L shl (retries - 1)).coerceAtMost(30_000L))
                            }
                            continue
                        }
                        if (failure.kind == GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED &&
                            previous != null
                        ) {
                            // Close the rejected logical request and retire the cursor atomically before
                            // re-checking preemption and issuing the sole ID-less retry.
                            val invalidated = host.commit(
                                frontier,
                                listOf(
                                    StableResponsesObservation(receipt("Rejected")),
                                    Continuation.Invalid("gemini_id_rejected"),
                                ),
                                replayThrough = replayThrough,
                            )
                            val current = host.currentFrontier()
                            val retired = frontier.copy(mainTrackIndex = invalidated)
                            if (current != retired) {
                                throw MainTrackFrontierMismatchException(retired.turnClock, retired.mainTrackIndex, current)
                            }
                            frontier = current
                            expected = current
                            if (retries >= SAMPLING_MAX_RECOVERY_RETRIES) throw failure
                            // The fenced write only retired the cursor; the sampled history is unchanged.
                            // Advance to that commit, not to a fresh head that may contain new input.
                            replayThrough = invalidated
                            recoveryWindow.prepare(frontier, settings, binding, context, replayThrough, modelWindow)
                            previous = null
                            input = full
                            logicalId = UUID.randomUUID().toString()
                            fallback = StableRetry(retries + 1, failure.kind.name)
                            needsDispatch = true
                            continue
                        }
                        val rejectedIndex = host.commit(
                            frontier,
                            listOf(StableResponsesObservation(receipt("Rejected"))),
                            replayThrough = replayThrough,
                        )
                        if (failure.kind != GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED ||
                            retries >= SAMPLING_MAX_RECOVERY_RETRIES
                        ) throw failure
                        if (isPreempted() || host.hasValidPreemptingControl()) {
                            currentCoroutineContext().ensureActive()
                            host.requireActiveTurn()
                            return preemptedFinish()
                        }
                        val rejectedWindow = storage.modelWindowAt(
                            TimelineHead(frontier.revertClock, rejectedIndex), GeminiWindowTypes,
                        )
                        val afterReject = rejectedWindow.samplingEvidence()
                        evidence = afterReject
                        if (afterReject.blocksCompaction) throw failure
                        recoveryWindow.rejected(full)
                        if (recoveryWindow.forced(frontier, settings, rejectedWindow)) {
                            fallback = StableRetry(retries + 1, failure.kind.name)
                            retryOuterLoop = true
                            break
                        }
                        throw failure
                    }
                }
                if (retryOuterLoop) continue
                error("Unreachable Gemini attempt exit.")
            }
        } catch (failure: ProviderUnavailableException) {
            currentCoroutineContext().ensureActive()
            val frozen = expected ?: throw failure
            val actual = host.currentFrontier()
            if (actual.revertClock != frozen.revertClock) {
                throw RevertClockMismatchException(frozen.revertClock, actual.revertClock)
            }
            if (actual != frozen) throw MainTrackFrontierMismatchException(frozen.turnClock, frozen.mainTrackIndex, actual)
            val pending = evidence?.unconfirmed.orEmpty()
            if (pending.isEmpty()) throw failure
            val action = if (sentAnyRequest) "Recovery attempted; no further request sent." else "No retry sent this time."
            throw ProviderUnavailableException(
                failure.providerId,
                "Gemini request(s) ${pending.joinToString()}: remote outcome unknown. $action " +
                    "${failure.message} Verify the remote outcome before explicitly resuming or choosing another model.",
            )
        } catch (_: PreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            return preemptedFinish()
        }
    }

    override suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long = recovery.compact(host, prefix, trigger)

    private suspend fun binding(settings: KodexAgentSettings): Binding {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
        fun unavailable(detail: String): Nothing = throw ProviderUnavailableException(
            config.providerId, "Gemini $detail. Refresh the catalog and explicitly resume, or choose another model.",
        )
        val current = resolveTarget(config.providerId)?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: unavailable("provider or catalog unavailable")
        // Qualified configured extra IDs are usable immediately without waiting for initial refresh;
        // an unsatisfied binding (e.g. explicit thinking level with a configured null-only model) still joins once.
        recovery.tryBindingOrNull(settings, current)?.let { return it }
        val await = current.awaitInitial
        val target = if (await != null) {
            await()?.takeIf {
                it.catalogIdentity === current.catalogIdentity && it.providerId == current.providerId &&
                    it.apiKey == current.apiKey && it.store == current.store
            } ?: unavailable("connection or storage setting changed during initial catalog refresh")
        } else current
        return recovery.binding(settings, target)
    }
}

private const val GeminiCompactionBlockedMessage =
    "Unconfirmed dispatch or active retry budget blocks Gemini checkpoint replacement."

internal fun GeminiInteractionsException.nextGeminiRetry(retries: Int, exposedText: Boolean): StableRetry? =
    if (kind == GeminiInteractionsErrorKind.OUTCOME_UNKNOWN && transient != null &&
        !exposedText && retries < SAMPLING_MAX_RECOVERY_RETRIES
    ) StableRetry(retries + 1, transient.name) else null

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

internal fun estimateGeminiOutputTokens(
    steps: List<JsonObject>,
    calls: List<ResponseItem.ToolCall>,
): Long? {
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
