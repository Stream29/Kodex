package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentruntime.contract.observeTurnWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val client: GeminiInteractionsClient = GeminiInteractionsClient(),
) : LlmProtocol {
    private val tools = toolSpecs.mapNotNull(::geminiTool)
    private val toolNames = tools.mapNotNull { it.geminiString("name") }.toSet()

    private val recovery = GeminiRecovery(resolveTarget, tools)
    override val replay: SwitchCodec = recovery.replay

    private data class GeminiPendingAttempt(
        val settings: KodexAgentSettings,
        val binding: Binding,
        val context: RequestContext,
        val modelWindow: ModelWindow,
        val scope: GeminiReplayScope,
        val full: List<JsonObject>,
        val previous: String?,
        val input: List<JsonObject>,
    )

    private class GeminiSamplingState(
        var frontier: MainTrackFrontier,
        var replayThrough: Long,
        val recoveryWindow: GeminiRecoveryWindow,
        val clock: Clock,
        var prepared: Binding? = null,
        var evidence: SamplingEvidence? = null,
        var retries: Int = 0,
        var assessedRecovery: Boolean = false,
        var fallback: StableRetry? = null,
        var attempted: Boolean = false,
        var sentAnyRequest: Boolean = false,
        var logicalId: String = UUID.randomUUID().toString(),
        var needsDispatch: Boolean = true,
        var resumeAttempt: GeminiPendingAttempt? = null,
        val attempts: MutableList<ResponsesAttemptDiagnostics> = mutableListOf(),
    ) : SamplingContinuation {
        val startedAt by lazy { clock.now().toString() }
        val mark by lazy { TimeSource.Monotonic.markNow() }
    }

    override suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
    ): SamplingOutcome = requestLlmStep(host, turn, prefix, continuation, budget = null)

    override suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
        budget: AutoMaintenanceBudget?,
    ): SamplingOutcome {
        val prior = continuation as? GeminiSamplingState
        fun preemptedOutcome(): SamplingOutcome = SamplingOutcome.Finished(
            ModelResponse(if (prior?.attempted == true) RequestFinish.Continue else RequestFinish.Deferred, null),
        )
        return withSamplingPreemptionGate(
            host = host,
            label = "Gemini",
            onInitialPreempted = ::preemptedOutcome,
        ) { gate ->
            requestStep(
                host = host,
                prefix = prefix,
                prior = prior,
                budget = budget,
                isPreempted = { gate.isPreempted },
                tryWinCommit = gate::tryWinCommit,
                runPreemptable = gate::runPreemptable,
            )
        }
    }

    override suspend fun maintainContext(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        point: AutoMaintenancePoint,
        budget: AutoMaintenanceBudget,
        incomingEvents: List<AgentCommit.Steerable>,
    ): AutoMaintenanceOutcome = recovery.maintainContext(host, prefix, point, budget, incomingEvents)

    private suspend fun requestStep(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        prior: GeminiSamplingState?,
        budget: AutoMaintenanceBudget?,
        isPreempted: () -> Boolean,
        tryWinCommit: () -> Boolean,
        runPreemptable: suspend (suspend () -> Any?) -> Any?,
    ): SamplingOutcome {
        val storage = host.storage
        val state = if (prior != null) {
            val actualFrontier = host.currentFrontier()
            if (actualFrontier != prior.frontier) {
                return SamplingOutcome.Finished(
                    ModelResponse(if (prior.attempted) RequestFinish.Continue else RequestFinish.Deferred, null),
                )
            }
            prior.recoveryWindow.rebindHost(host)
            prior
        } else {
            val frontier = host.currentFrontier()
            GeminiSamplingState(
                frontier = frontier,
                replayThrough = storage.contentHeadAt(frontier),
                recoveryWindow = GeminiRecoveryWindow(recovery, host, budget),
                clock = clock,
            )
        }
        var expected: MainTrackFrontier? = state.frontier

        fun preemptedFinish(): RequestFinish =
            if (state.attempted) RequestFinish.Continue else RequestFinish.Deferred

        fun preemptedOutcome(): SamplingOutcome =
            SamplingOutcome.Finished(ModelResponse(preemptedFinish(), null))

        fun yieldOutcome(reason: SamplingYieldReason, retryDelayMs: Long? = null): SamplingOutcome =
            SamplingOutcome.Yield(
                reason = reason,
                attempted = state.attempted,
                retryDelayMs = retryDelayMs,
                continuation = state,
            )

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        suspend fun requireSendable() {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            if (isPreempted() || host.hasValidPreemptingControl()) {
                throw SamplingPreemptedCancellation("Gemini sampling preempted.")
            }
        }

        try {
            if (isPreempted() || host.hasValidPreemptingControl()) {
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                return preemptedOutcome()
            }
            host.requireActiveTurn()
            val pendingAttempt = state.resumeAttempt
            val activeAttempt: GeminiPendingAttempt = if (pendingAttempt != null) {
                pendingAttempt
            } else {
                val frontier = host.currentFrontier()
                state.frontier = frontier
                expected = frontier
                val settings = storage.geminiSettings(frontier)
                val historyThrough = storage.contentHeadAt(frontier)
                state.replayThrough = historyThrough
                val modelWindow = storage.modelWindowAt(
                    TimelineHead(frontier.revertClock, historyThrough),
                    GeminiWindowTypes,
                )
                val binding = state.prepared?.also { recovery.revalidate(settings, it) }
                    ?: preemptable { binding(settings) }.also { state.prepared = it }
                val context = preemptable {
                    currentCoroutineContext().ensureActive()
                    if (isPreempted() || host.hasValidPreemptingControl()) {
                        throw SamplingPreemptedCancellation("Gemini sampling preempted.")
                    }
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
                    if (isPreempted() || host.hasValidPreemptingControl()) {
                        throw SamplingPreemptedCancellation("Gemini sampling preempted.")
                    }
                    resolved
                }
                state.recoveryWindow.prepare(frontier, settings, binding, context, historyThrough, modelWindow)
                val rows = modelWindow.geminiWindowRows(storage.agentId, frontier.revertClock)
                val scope = context.scope(storage, frontier, settings, binding, modelWindow)
                val full = safeProjection(rows, scope)
                if (full == null || !state.recoveryWindow.sendable(full)) {
                    check(state.recoveryWindow.forced(frontier, settings)) { GeminiRecoveryBudgetMessage }
                    state.resumeAttempt = null
                    state.frontier = host.currentFrontier()
                    expected = state.frontier
                    return yieldOutcome(SamplingYieldReason.WindowMaintenance)
                }
                if (full.isEmpty()) {
                    return SamplingOutcome.Finished(
                        ModelResponse(if (state.attempted) RequestFinish.Finish else RequestFinish.Skipped, null),
                    )
                }
                // Complete window maintenance before deciding whether sampling or retry is allowed.
                // A checkpoint advances the window boundary without resetting prior sampling attempts.
                if (!state.assessedRecovery) {
                    val sampling = storage.samplingRecoveryForSend(frontier, settings)
                    state.evidence = sampling
                    state.retries = sampling.geminiRetries()
                    state.assessedRecovery = true
                }
                val candidate = if (binding.target.store) modelWindow.geminiCursor(scope, rows)
                    ?.takeIf { it.input.isNotEmpty() && state.recoveryWindow.sendable(it.input) } else null
                val previous = candidate?.cursor?.interactionId
                val input = candidate?.input ?: full
                state.logicalId = UUID.randomUUID().toString()
                state.needsDispatch = true
                GeminiPendingAttempt(
                    settings = settings,
                    binding = binding,
                    context = context,
                    modelWindow = modelWindow,
                    scope = scope,
                    full = full,
                    previous = previous,
                    input = input,
                ).also { state.resumeAttempt = it }
            }

            val frontier = state.frontier
            val replayThrough = state.replayThrough
            val settings = activeAttempt.settings
            val binding = activeAttempt.binding
            val context = activeAttempt.context
            val modelWindow = activeAttempt.modelWindow
            val scope = activeAttempt.scope
            val full = activeAttempt.full
            val previous = activeAttempt.previous
            val input = activeAttempt.input
            val rows = modelWindow.geminiWindowRows(storage.agentId, frontier.revertClock)
            expected = frontier

            fun receipt(outcome: String) = TokenCountDiagnostics(
                turnId = settings.turnId,
                windowId = settings.windowId,
                requestedModel = binding.config.model.value,
                requestedReasoningEffort = binding.config.thinkingLevel?.wireName,
                responses = ResponsesRequestDiagnostics(
                    state.logicalId,
                    binding.target.providerId,
                    state.startedAt,
                    state.mark.elapsedNow().inWholeNanoseconds,
                    "Gemini:$outcome",
                    state.attempts.toList(),
                    reason = if (outcome != "DispatchPending" && outcome != "TransientFailure") null
                        else if (binding.target.store) GEMINI_STORED_DISPATCH else GEMINI_PURE_DISPATCH,
                ),
            )

            requireSendable()
            recovery.revalidate(settings, binding)
            // Resumed attempts, including the no-ID retry, bypass projection above.
            state.recoveryWindow.checkRetry(full)
            if (previous != null) state.recoveryWindow.checkRetry(input)
            requireSendable()
            // Exactly one pending dispatch per logical ID, including after transport failures.
            val dispatchedThisStep = state.needsDispatch
            if (dispatchedThisStep) {
                host.commit(
                    frontier,
                    listOfNotNull(state.fallback, StableResponsesObservation(receipt("DispatchPending"))),
                    replayThrough = replayThrough,
                )
                state.fallback?.let { state.retries = it.attempt }
                state.fallback = null
                state.needsDispatch = false
            }
            val attempt = GeminiStreamAttempt()
            var exposedText = false
            var sentThisAttempt = false
            try {
                val finish = preemptable {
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
                                state.sentAnyRequest = true
                                state.attempted = true
                            },
                        ) { delta ->
                            if (!exposedText) emit(AgentStreamEvent.MessageStarted())
                            exposedText = true
                            emit(AgentStreamEvent.TextDelta(delta = delta))
                        }
                        state.attempts += attempt.diagnostics(state.mark, previous != null)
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
                        val projected = projectGeminiResponse(completedResponse.steps, scope.digest, requiresTools)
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
                        val cursor = completedResponse.id?.takeIf { binding.target.store && scope.bound }?.let {
                            Continuation.Gemini(it, scope.digest, geminiHistoryDigest(rows.map { row -> row.commit } +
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
                            contextWindowTokens, state.retries, successDiagnostics,
                        )
                        val batch = projected.commits + samplingRecords(meta, successDiagnostics) + cursor
                        val hasSealableOutput = drafts.isNotEmpty() ||
                            batch.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
                        try {
                            host.commitModelResponse(frontier, batch, drafts.takeIf { it.isNotEmpty() }, replayThrough = replayThrough)
                        } catch (failure: Exception) {
                            if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) throw failure
                            val observed = try {
                                storage.successAfter(frontier, replayThrough, state.logicalId, "Gemini:Success")
                                    ?: error("No matching durable Gemini response receipt is visible.")
                            } catch (readFailure: Exception) {
                                if (readFailure.isProviderWriteOwnershipLost()) throw readFailure
                                failure.addSuppressed(readFailure)
                                throw RecoverableTurnInterruptionException(
                                    "Gemini request ${state.logicalId} completed remotely but its local commit could not be confirmed.",
                                    failure,
                                )
                            }
                            host.settleRecoveredModelResponse(frontier, observed, hasSealableOutput)
                            host.confirmModelResponse(frontier, observed, drafts)
                        }
                        if (requiresTools) RequestFinish.Continue else RequestFinish.Finish
                    }
                }
                return SamplingOutcome.Finished(ModelResponse(finish, null))
            } catch (failure: ProviderUnavailableException) {
                if (!sentThisAttempt && dispatchedThisStep) {
                    currentCoroutineContext().ensureActive()
                    host.commit(
                        frontier,
                        listOf(StableResponsesObservation(receipt("Rejected"))),
                        replayThrough = replayThrough,
                    )
                }
                throw failure
            } catch (cancelled: SamplingPreemptedCancellation) {
                if (!sentThisAttempt && dispatchedThisStep) {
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
                state.attempts += attempt.diagnostics(state.mark, previous != null, failure)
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
                    val preempted = isPreempted() || host.hasValidPreemptingControl()
                    val retry = if (preempted) null else failure.nextGeminiRetry(state.retries, exposedText)
                    host.commit(frontier, listOfNotNull(observation, retry), replayThrough = replayThrough)
                    if (preempted) {
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        return preemptedOutcome()
                    }
                    if (retry == null) throw failure
                    state.retries = retry.attempt
                    state.resumeAttempt = activeAttempt
                    val delayMs = (1_000L shl (state.retries - 1)).coerceAtMost(30_000L)
                    return yieldOutcome(SamplingYieldReason.RetryBackoff, retryDelayMs = delayMs)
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
                    state.frontier = current
                    expected = current
                    if (state.retries >= SAMPLING_MAX_RECOVERY_RETRIES) throw failure
                    // The fenced write only retired the cursor; the sampled history is unchanged.
                    // Advance to that commit, not to a fresh head that may contain new input.
                    state.replayThrough = invalidated
                    state.recoveryWindow.prepare(current, settings, binding, context, invalidated, modelWindow)
                    state.logicalId = UUID.randomUUID().toString()
                    state.fallback = StableRetry(state.retries + 1, failure.kind.name)
                    state.needsDispatch = true
                    state.resumeAttempt = activeAttempt.copy(previous = null, input = full)
                    return yieldOutcome(SamplingYieldReason.ProtocolRecovery)
                }
                val rejectedIndex = host.commit(
                    frontier,
                    listOf(StableResponsesObservation(receipt("Rejected"))),
                    replayThrough = replayThrough,
                )
                if (failure.kind != GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED) throw failure
                state.recoveryWindow.rejected(full)
                if (isPreempted() || host.hasValidPreemptingControl()) {
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    return preemptedOutcome()
                }
                val rejectedWindow = storage.modelWindowAt(
                    TimelineHead(frontier.revertClock, rejectedIndex), GeminiWindowTypes,
                )
                if (state.recoveryWindow.forced(frontier, settings, rejectedWindow)) {
                    state.resumeAttempt = null
                    state.frontier = host.currentFrontier()
                    expected = state.frontier
                    if (state.retries >= SAMPLING_MAX_RECOVERY_RETRIES) throw failure
                    state.fallback = StableRetry(state.retries + 1, failure.kind.name)
                    return yieldOutcome(SamplingYieldReason.WindowMaintenance)
                }
                throw failure
            }
        } catch (failure: ProviderUnavailableException) {
            currentCoroutineContext().ensureActive()
            val frozen = expected ?: throw failure
            val actual = host.currentFrontier()
            if (actual.revertClock != frozen.revertClock) {
                throw RevertClockMismatchException(frozen.revertClock, actual.revertClock)
            }
            if (actual != frozen) throw MainTrackFrontierMismatchException(frozen.turnClock, frozen.mainTrackIndex, actual)
            val evidence = if (state.evidence == null || state.sentAnyRequest) {
                try {
                    storage.samplingRecoveryForSend(frozen, storage.geminiSettings(frozen))
                } catch (readFailure: Exception) {
                    if (readFailure.isNonSwallowableCompactionControlFailure()) throw readFailure
                    failure.addSuppressed(readFailure)
                    state.evidence
                }
            } else {
                state.evidence
            }
            val pending = evidence?.unconfirmed.orEmpty()
            if (pending.isEmpty()) throw failure
            val action = if (state.sentAnyRequest) "Recovery attempted; no further request sent." else "No retry sent this time."
            throw ProviderUnavailableException(
                failure.providerId,
                "Gemini request(s) ${pending.joinToString()}: remote outcome unknown. $action " +
                    "${failure.message} Verify the remote outcome before explicitly resuming or choosing another model.",
            )
        } catch (_: SamplingPreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            return preemptedOutcome()
        }
    }

    override suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long = recovery.compact(host, prefix, trigger)

    override suspend fun compactManual(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
    ): ManualCompactionStepResult = recovery.compactManual(host, prefix)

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
