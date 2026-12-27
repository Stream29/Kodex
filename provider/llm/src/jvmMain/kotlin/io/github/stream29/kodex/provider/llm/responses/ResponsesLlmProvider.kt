package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.openai.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.*

import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentruntime.contract.observeTurnWork
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstate.contract.allowsCompactionPhase
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.ResponsesRequestTrace
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.isRetryableHttpFailure
import io.github.stream29.kodex.openai.client.isRetryableProtocolReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import kotlinx.coroutines.CancellationException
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
import kotlin.time.Clock
import kotlin.random.Random
import java.security.MessageDigest

/** Responses protocol operations over a fenced turn. The runtime owns the client and turn lease. */
internal class ResponsesLlmProvider(
    private val client: OpenAiClient,
    private val toolSpecs: List<ToolSpec> = emptyList(),
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val clock: Clock = Clock.System,
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
    private val defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
) : LlmProtocol, AutoCloseable {
    private var openAiSession: ResponsesTurnSession? = null
    private var openAiSessionCatalogIdentity: Any? = null
    private var confirmedUsage: Pair<ResponsesTurnScopeIdentity, ResponsesTurnUsageCommit>? = null

    private fun sessionFor(protocol: OpenAiResponsesProtocol, catalogIdentity: Any?): ResponsesTurnSession? {
        if (protocol.policy !== OpenAiResponses) {
            openAiSession?.reset()
            return null
        }
        if (openAiSession != null && openAiSessionCatalogIdentity !== catalogIdentity) {
            confirmedUsage = null
            openAiSession?.close()
            openAiSession = null
            openAiSessionCatalogIdentity = null
        }
        return openAiSession ?: ResponsesTurnSession(client).also {
            openAiSession = it
            openAiSessionCatalogIdentity = catalogIdentity
        }
    }

    fun resetTurnSession() {
        confirmedUsage = null
        openAiSession?.reset()
    }

    override fun close() {
        confirmedUsage = null
        openAiSessionCatalogIdentity = null
        openAiSession?.close()
        openAiSession = null
    }

    override val replay: SwitchCodec = ResponsesSwitchCodec(
        tools = toolSpecs,
        protocol = defaultProtocol,
        providerResolver = providerResolver,
    )

    private enum class PreemptionWinner {
        Preempted,
        Committing,
    }

    private class PreemptedCancellation : CancellationException("Responses sampling preempted.")

    override suspend fun requestLlm(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish = coroutineScope {
        if (host.hasValidPreemptingControl()) return@coroutineScope RequestFinish.Deferred
        val gateLock = Any()
        var winner: PreemptionWinner? = null
        var cancellableWork: Job? = null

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
        val preemptingObserver = launch {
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
        val storage = host.storage
        var frontier = host.captureFrontier()
        var settingsEntry = storage.responsesSettingsEntry(frontier)
        var settings = settingsEntry.commit as KodexAgentSettings
        var runner = settings.responsesRunner()
        var retries = 0
        var assessedRecovery = false
        var evidence: SamplingEvidence? = null
        var prepared: ResponsesBinding? = null
        var expectedFrontier: MainTrackFrontier? = frontier
        val compactionFallback = LocalCompactionFallback()
        var invalidEncryptedHealed = false
        var recoveredMissingWsContinuation = false
        var everAttempted = false
        var sentAnyAttempt = false
        var logicalIdHasUnknown = false
        val providerId = runner.providerConfig.providerId
        val startedAt = clock.now().toString()
        val trace = ResponsesRequestTrace(providerId)
        val logicalId = java.util.UUID.randomUUID().toString()
        var submitted = false
        var exitFailure: Throwable? = null
        var lastAttemptRejected = false
        var lastAttemptZeroSent = false

        fun observations(outcome: String, reason: String? = null, includeAttempts: Boolean = true): ResponsesRequestDiagnostics =
            ResponsesRequestDiagnostics(
                logicalId, providerId, startedAt, trace.durationNs(), outcome,
                if (includeAttempts) trace.snapshot() else emptyList(), reason,
            )

        fun standalone(summary: ResponsesRequestDiagnostics): StableResponsesObservation =
            StableResponsesObservation(TokenCountDiagnostics(
                turnId = settings.turnId, windowId = settings.windowId,
                requestedModel = runner.providerConfig.model.value, responses = summary,
            ))

        fun preemptedFinish(): RequestFinish =
            if (sentAnyAttempt) RequestFinish.Continue else RequestFinish.Deferred

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        try {
            while (true) {
                if (isPreempted()) return preemptedFinish()
                trace.preparingRequest()
                expectedFrontier = frontier
                val headIndex = storage.contentHeadAt(frontier)
                if (!assessedRecovery) {
                    val facts = storage.samplingEvidenceAt(frontier, headIndex).also { evidence = it }
                    val initialRetries = facts.decide(RemoteEffectMutability.Pure, MAX_RETRIES).requireRetries("Responses")
                    retries = maxOf(retries, initialRetries)
                    assessedRecovery = true
                }
                val checkpoint = if (headIndex > 0L) {
                    storage.getLastCommitsIn(
                        1L..headIndex,
                        setOf(CommitType.CompactionPoint),
                        1,
                        frontier.revertClock,
                    ).lastOrNull()
                } else {
                    null
                }
                val usageStart = checkpoint?.commitIndex ?: 1L
                val tail = if (headIndex >= usageStart) {
                    storage.getFirstCommitsIn(
                        usageStart..headIndex,
                        ResponsesWindowNonCheckpointTypes,
                        expectedRevertClock = frontier.revertClock,
                    )
                } else {
                    emptyList()
                }
                val rows = if (checkpoint == null) {
                    tail
                } else {
                    buildList(tail.size + 1) {
                        add(checkpoint)
                        for (row in tail) {
                            if (row.position > checkpoint.position) add(row)
                        }
                    }
                }
                val windowRequiresImage = rows.containsImageRowInput()
                val binding = prepared?.also { revalidate(settings, it, requireImage = windowRequiresImage) }
                    ?: preemptable { resolveInitialBinding(settings, requireImage = windowRequiresImage) }.also { prepared = it }
                val target = binding.executionTarget
                val protocol = binding.protocol
                val turnSession = sessionFor(protocol, target.catalogIdentity)
                val latestGroup = if (usageStart <= frontier.mainTrackIndex) {
                    storage.getLastCommitsIn(
                        usageStart..frontier.mainTrackIndex,
                        setOf(CommitType.LogProviderRequest),
                        1,
                        frontier.revertClock,
                    )
                } else {
                    emptyList()
                }
                suspend fun bindingMatchesAt(commitIndex: Long): Boolean =
                    commitIndex in settingsEntry.commitIndex..frontier.mainTrackIndex ||
                        storage.hasBindingAt(frontier, commitIndex, runner.providerConfig)
                val limit = binding.threshold
                val capacity = binding.effectiveWindow
                val canAutoCompact = binding.compactionMode != ResponsesCompactionMode.Disabled
                val renderedPrefix = preemptable {
                    currentCoroutineContext().ensureActive()
                    if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
                    val resolved = prefix.resolve(settings).renderBuiltIn()
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    val currentFrontier = host.currentFrontier()
                    if (currentFrontier != frontier) {
                        throw MainTrackFrontierMismatchException(
                            frontier.turnClock, frontier.mainTrackIndex, currentFrontier,
                        )
                    }
                    revalidate(settings, binding, requireImage = windowRequiresImage)
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
                    resolved
                }
                val hasRemoteWorkspace = prefix.hasRemoteWorkspace
                if (compactionFallback.handoffWrites > 0) {
                    val point = rows.firstOrNull()
                    check(point != null && point.commitIndex == settingsEntry.commitIndex &&
                        (point.commit is CompactionPoint.Repaired || point.commit is CompactionPoint.Pruned)) {
                        "Cannot confirm the committed Responses window; refusing to send."
                    }
                }
                val replay = ResponsesWindow(settings, protocol, renderedPrefix, toolSpecs, storage.agentId, frontier.revertClock.value)
                val slots = storage.responsesSlots(rows, frontier.revertClock, HistoryPosition(headIndex, Int.MAX_VALUE),
                    emptyList(), !protocol.policy.nativeCompaction, false)
                val slotsRequireImage = windowRequiresImage || slots.containsImageSlotInput()
                suspend fun refreshAfterCompaction() {
                    resetTurnSession()
                    frontier = host.captureFrontier()
                    expectedFrontier = frontier
                    settingsEntry = storage.responsesSettingsEntry(frontier)
                    settings = settingsEntry.commit as KodexAgentSettings
                    runner = settings.responsesRunner()
                }
                suspend fun localReplacement(cause: HandoffCause, originalRequiresImage: Boolean): Boolean {
                    resetTurnSession()
                    revalidate(settings, binding, requireImage = originalRequiresImage)
                    compactionFallback.historyHandoff {
                        host.replaceResponsesWindow(
                            frontier, settings, protocol, renderedPrefix, toolSpecs, limit.takeIf { canAutoCompact },
                            cause, automatic = true, writes = compactionFallback.handoffWrites, capacity = capacity,
                            beforeCommit = { writeRequiresImage ->
                                revalidate(settings, binding, requireImage = originalRequiresImage || writeRequiresImage)
                            },
                        )
                    } ?: return false
                    refreshAfterCompaction()
                    return true
                }
                suspend fun recoverFromInvalidEncryptedContent(
                    sentNativeCompaction: Boolean,
                    sentEncryptedReasoning: Boolean,
                    requiresImage: Boolean,
                ): Boolean {
                    host.requireActiveTurn()
                    val window = storage.modelWindowAt(headIndex, frontier.revertClock).map { it.commit }
                    if (sentNativeCompaction) {
                        if (!window.containsNativeCompaction()) return false
                    } else if (!sentEncryptedReasoning || !window.containsEncryptedReasoning() || window.containsNativeCompaction()) {
                        return false
                    }
                    return localReplacement(HandoffCause.Cipher, requiresImage || window.containsImageCommitInput())
                }
                suspend fun compactForRequest(cause: HandoffCause, originalRequiresImage: Boolean): Long? {
                    resetTurnSession()
                    return compactAt(
                        host, frontier, settings, binding,
                        { requireImage -> revalidate(settings, binding, requireImage = requireImage) },
                        CompactionTrigger.Auto, CompactionReason.ContextLimit,
                        CompactionPhase.MidTurn, renderedPrefix, cause, compactionFallback,
                        initialRequiresImage = originalRequiresImage,
                        allowEncryptedCompactionSelfHeal = !(turnSession?.hasHealedEncryptedCompaction() ?: false),
                        onHealedEncryptedCompaction = { turnSession?.markHealedEncryptedCompaction() },
                    )
                }
                val local = target.compactionMode is ResponsesCompactionMode.LocalSummary || compactionFallback.usingHistoryHandoff
                suspend fun changeWindow(cause: HandoffCause, originalRequiresImage: Boolean): Boolean {
                    if (compactForRequest(cause, originalRequiresImage) == null) return false
                    refreshAfterCompaction()
                    return true
                }
                val isPureEmptyHandoff = rows.singleOrNull()?.commit.let {
                    it is CompactionPoint.Handoff && it.retainedItems.isEmpty()
                }
                val request = try {
                    replay.project(slots)
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0 || compactionFallback.handoffWrites > 0 || isPureEmptyHandoff) throw failure
                    localReplacement(HandoffCause.Unreadable, slotsRequireImage)
                    continue
                }
                val requestRequiresImage = slotsRequireImage || request.containsImageInput()
                revalidate(settings, binding, requireImage = requestRequiresImage)
                suspend fun recoverFromContextLengthExceeded(): Boolean {
                    if (isPureEmptyHandoff) return false
                    if (local || !canAutoCompact) return localReplacement(HandoffCause.Rejected, requestRequiresImage)
                    if (compactionFallback.tryPreCompaction(
                            host, frontier, { checkNotNull(compactForRequest(HandoffCause.Rejected, requestRequiresImage)) },
                            { failure -> ResponsesCompactionLogger.warn(failure) { "Remote compaction failed; using protected history." } },
                            { refreshAfterCompaction() },
                        )) return true
                    if (compactionFallback.usingHistoryHandoff) return false
                    return localReplacement(HandoffCause.Rejected, requestRequiresImage)
                }
                if (capacity != null && request.cost(protocol) > capacity) {
                    if (isPureEmptyHandoff) {
                        throw ProviderUnavailableException(
                            providerId,
                            "Responses window still exceeds target capacity; refusing to send.",
                        )
                    }
                    check(compactionFallback.handoffWrites == 0 && localReplacement(HandoffCause.Soft, requestRequiresImage)) {
                        "Responses window still exceeds target capacity; refusing to send."
                    }
                    continue
                }
                val scopeIdentity = target.turnScopeIdentity(frontier, settings, runner)
                if (confirmedUsage?.first != scopeIdentity) confirmedUsage = null
                val effectiveUsage = try {
                    if (limit != null && canAutoCompact) {
                        val estimate = storage.estimatedContextTokensAt(
                            frontier = frontier,
                            headIndex = headIndex,
                            protocol = protocol,
                            checkpoint = checkpoint,
                            latestGroup = latestGroup,
                            bindingMatchesAt = ::bindingMatchesAt,
                        )
                        val incremental = estimate?.takeIf {
                            !hasRemoteWorkspace || it.matchesRemoteUsage(
                                confirmed = confirmedUsage?.second,
                                revertClock = frontier.revertClock.value,
                                instructions = responsesRequestInstructions(settings, renderedPrefix),
                            )
                        }?.totalTokens
                        incremental ?: request.cost(protocol)
                    } else null
                } catch (failure: ReplayProjectionFailure) {
                    // A suffix alone need not be replayable. The complete request already passed admission.
                    if (failure.position < 0) throw failure
                    request.cost(protocol)
                }
                val overBudget = effectiveUsage != null && limit != null && effectiveUsage >= limit
                if (local && overBudget && !compactionFallback.usingHistoryHandoff) {
                    if (changeWindow(HandoffCause.Soft, requestRequiresImage)) continue
                } else if (!local && canAutoCompact && overBudget) {
                    if (compactionFallback.tryPreCompaction(
                            host = host,
                            frontier = frontier,
                            primaryCompact = {
                                checkNotNull(compactForRequest(HandoffCause.Soft, requestRequiresImage))
                            },
                            onPrimaryFailure = { failure ->
                                ResponsesCompactionLogger.warn(failure) {
                                    "Best-effort pre-compaction failed (agent=${storage.agentId}, provider=$providerId); continuing with uncompacted context."
                                }
                            },
                            afterCommit = { refreshAfterCompaction() },
                        )
                    ) {
                        continue
                    }
                }
                val finish = try {
                    preemptable { withContext(trace) {
                        host.withStreamingOutput {
                            val result = sample(
                                sink = this,
                                host = host,
                                frontier = frontier,
                                settings = settings,
                                runner = runner,
                                executionTarget = target,
                                scopeIdentity = scopeIdentity,
                                request = request,
                                turnSession = turnSession,
                                beforeCreateResponse = {
                                    currentCoroutineContext().ensureActive()
                                    if (isPreempted() || host.hasValidPreemptingControl()) {
                                        throw PreemptedCancellation()
                                    }
                                    revalidate(settings, binding, requireImage = requestRequiresImage)
                                    // This non-main-track receipt survives a crash without changing the sampled frontier.
                                    host.commit(frontier, listOf(standalone(pendingDispatch(logicalId, providerId, startedAt, trace.durationNs()))),
                                        replayThrough = headIndex)
                                    everAttempted = true
                                    lastAttemptRejected = false
                                    lastAttemptZeroSent = false
                                    host.requireActiveTurn()
                                    if (isPreempted()) throw PreemptedCancellation()
                                },
                                beforeSend = {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    if (isPreempted() || host.hasValidPreemptingControl()) {
                                        throw PreemptedCancellation()
                                    }
                                    revalidate(settings, binding, requireImage = requestRequiresImage)
                                },
                                onSent = {
                                    sentAnyAttempt = true
                                },
                                onZeroSentRejected = {
                                    lastAttemptZeroSent = true
                                },
                            )
                            var tokenSettled = false
                            var usageCommit: ResponsesTurnUsageCommit? = null
                            val hasPendingTools = try {
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    result.requestToken?.let { turnSession?.finishWithoutBaseline(it) }
                                    tokenSettled = true
                                    return@withStreamingOutput preemptedFinish()
                                }
                                // Serialize preemption win vs closed-batch commit win on the single request gate.
                                if (!tryWinCommit()) {
                                    result.requestToken?.let { turnSession?.finishWithoutBaseline(it) }
                                    tokenSettled = true
                                    currentCoroutineContext().ensureActive()
                                    return@withStreamingOutput preemptedFinish()
                                }
                                // Publish the closed call set, model output, cursor and observations in one fenced batch.
                                // A failed attempt therefore cannot hand off a partial call set or duplicate history on replay.
                                val (stableCommits, drafts) = responseCommits(
                                    result.items, protocol, toolSpecs, endsTurn = result.response.endTurn != false,
                                )
                                val summary = observations("Success")
                                val diagnostics = result.diagnostics(settings, runner, summary)
                                val meta = result.requestMeta(retries, diagnostics)
                                val batch = stableCommits + samplingRecords(meta, diagnostics)
                                val pendingDrafts = drafts.takeIf { it.isNotEmpty() }
                                val hasSealableOutput = pendingDrafts != null ||
                                    batch.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
                                submitted = true
                                var recoveredFromLostReceipt = false
                                val committedIndex = try {
                                    host.commitModelResponse(frontier, batch, pendingDrafts, replayThrough = headIndex)
                                } catch (failure: Exception) {
                                    if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) throw failure
                                    val recovered = try {
                                        storage.successAfter(frontier, headIndex, logicalId, "Success")
                                            ?: error("No matching durable response receipt is visible.")
                                    } catch (readFailure: Exception) {
                                        if (readFailure.isProviderWriteOwnershipLost()) throw readFailure
                                        failure.addSuppressed(readFailure)
                                        // Recovery resolves the durable window before deciding whether to resample.
                                        throw RecoverableTurnInterruptionException(
                                            "Responses request $logicalId completed remotely but its local commit could not be confirmed.",
                                            failure,
                                        )
                                    }
                                    recoveredFromLostReceipt = true
                                    host.settleRecoveredModelResponse(frontier, recovered, hasSealableOutput)
                                    host.confirmModelResponse(frontier, recovered, pendingDrafts)
                                    recovered
                                }
                                if (!recoveredFromLostReceipt) {
                                    val committedMain = if (hasSealableOutput) committedIndex else frontier.mainTrackIndex
                                    val actual = host.currentFrontier()
                                    if (actual != frontier.copy(mainTrackIndex = committedMain)) {
                                        throw MainTrackFrontierMismatchException(frontier.turnClock, committedMain, actual)
                                    }
                                }
                                if (hasRemoteWorkspace && meta?.totalTokens != null) {
                                    usageCommit = ResponsesTurnUsageCommit(
                                        commitIndex = committedIndex,
                                        revertClock = frontier.revertClock.value,
                                        instructions = request.instructions,
                                    )
                                }
                                pendingDrafts != null
                            } catch (failure: Throwable) {
                                if (!tokenSettled) {
                                    result.requestToken?.let { turnSession?.finishWithoutBaseline(it) }
                                }
                                throw failure
                            }
                            result.requestToken?.let {
                                turnSession?.confirmRequest(
                                    it, frontier, result.stagedCandidate, result.confirmedTurnState,
                                )
                            }
                            confirmedUsage = usageCommit?.let { scopeIdentity to it }
                            if (result.response.endTurn == false || hasPendingTools) {
                                RequestFinish.Continue
                            } else {
                                RequestFinish.Finish
                            }
                        }
                    } }
                } catch (failure: ResponsesAttemptFailure) {
                    if (!failure.rejected) {
                        logicalIdHasUnknown = true
                    }
                    if (!failure.rejected && !failure.retryable) {
                        val exception = failure.exception
                        val wrapWithDiagnostic = exception == null ||
                            (exception is OpenAiResponseStreamIncompleteException && failure.diagnostic != null) ||
                            (exception is OpenAiFailureDiagnosticCarrier && exception.failureDiagnostic == null && failure.diagnostic != null)
                        throw if (wrapWithDiagnostic) failure else exception
                    }
                    val allowSpecialRecovery = !failure.diagnostic.blocksSpecialRecovery()
                    if (failure.rejected) {
                        if (allowSpecialRecovery &&
                            failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded
                        ) {
                            lastAttemptRejected = true
                            if (recoverFromContextLengthExceeded()) {
                                continue
                            }
                        }
                        lastAttemptRejected = true
                        if (!logicalIdHasUnknown) {
                            host.commit(frontier, listOf(standalone(observations("Rejected", failure.diagnostic?.reason?.name, includeAttempts = false))),
                                replayThrough = headIndex)
                        }
                        if (allowSpecialRecovery &&
                            !invalidEncryptedHealed &&
                            retries < MAX_RETRIES &&
                            failure.diagnostic.isStructuredInvalidEncryptedContent() &&
                            (failure.sentFullNativeCompaction || failure.sentFullEncryptedReasoning)
                        ) {
                            if (recoverFromInvalidEncryptedContent(
                                    sentNativeCompaction = failure.sentFullNativeCompaction,
                                    sentEncryptedReasoning = failure.sentFullEncryptedReasoning,
                                    requiresImage = requestRequiresImage,
                                )
                            ) {
                                invalidEncryptedHealed = true
                                retries += 1
                                continue
                            }
                        }
                    }
                    val missingContinuation = allowSpecialRecovery &&
                        failure.rejected &&
                        failure.diagnostic.isExplicitMissingContinuationRejection()
                    if (missingContinuation &&
                        (failure.usedWebSocketContinuation || failure.usedTurnState) &&
                        !recoveredMissingWsContinuation &&
                        retries < MAX_RETRIES
                    ) {
                        // An explicit rejection permits one replay without the old in-memory ID or routing state.
                        recoveredMissingWsContinuation = true
                        retries += 1
                        // Only a rejected turn state may also be bound to the connection by the handshake.
                        if (failure.diagnostic.isInvalidTurnState()) resetTurnSession()
                        continue
                    }
                    val retry = failure.nextRetry(retries)
                    if (retry != null) {
                        retries = retry.attempt
                        host.commit(frontier, listOf(retry), replayThrough = headIndex)
                        settingsEntry = storage.responsesSettingsEntry(frontier)
                        settings = settingsEntry.commit as KodexAgentSettings
                        runner = settings.responsesRunner()
                        preemptable { retryDelay(failure.delayMillis(retry, clock)) }
                        continue
                    }
                    if (failure.retryable) throw ResponsesRetriesExhausted(retries, failure)
                    throw failure
                }
                return finish
            }
        } catch (failure: ProviderUnavailableException) {
            currentCoroutineContext().ensureActive()
            val frozen = expectedFrontier
            if (frozen != null) {
                val actual = host.currentFrontier()
                if (actual.revertClock != frozen.revertClock) {
                    val mismatch = RevertClockMismatchException(frozen.revertClock, actual.revertClock)
                    exitFailure = mismatch
                    throw mismatch
                }
                if (actual != frozen) {
                    val mismatch = MainTrackFrontierMismatchException(frozen.turnClock, frozen.mainTrackIndex, actual)
                    exitFailure = mismatch
                    throw mismatch
                }
            }
            val unconfirmed = buildList {
                addAll(evidence?.unconfirmed.orEmpty())
                if (logicalIdHasUnknown && logicalId !in this) add(logicalId)
            }
            val toThrow = if (unconfirmed.isEmpty()) {
                failure
            } else {
                val action = if (sentAnyAttempt) "Recovery attempted; no further request sent." else "No retry sent this time."
                ProviderUnavailableException(
                    failure.providerId,
                    "Responses request(s) ${unconfirmed.joinToString()}: remote outcome unknown. $action " +
                        "${failure.message} Verify the remote outcome before explicitly resuming or choosing another model.",
                )
            }
            exitFailure = toThrow
            throw toThrow
        } catch (_: PreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            return preemptedFinish()
        } catch (failure: Throwable) {
            exitFailure = failure
            throw failure
        } finally {
            if (everAttempted && !submitted) {
                val summary = observations(
                    when {
                        logicalIdHasUnknown -> "OutcomeUnconfirmed"
                        lastAttemptRejected || lastAttemptZeroSent -> "Rejected"
                        exitFailure == null -> "DispatchPending"
                        else -> "OutcomeUnconfirmed"
                    },
                    exitFailure?.javaClass?.simpleName ?: "Preempted",
                )
                withContext(NonCancellable) {
                    // A failed diagnostic write (including a lost lease) must not replace the real failure.
                    runCatching { host.recordResponsesObservation(standalone(summary)) }
                }
            }
        }
    }

    private fun ProviderExecutionTarget.turnScopeIdentity(
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
    ): ResponsesTurnScopeIdentity =
        ResponsesTurnScopeIdentity(
            endpoint = target.baseUrl.trim().trimEnd('/'),
            providerId = runner.providerConfig.providerId,
            accountId = target.chatGptAccountId?.takeIf(String::isNotBlank),
            protocol = protocol,
            windowId = settings.windowId,
            cwd = settings.cwd,
            revertClock = frontier.revertClock.value,
            turnClock = frontier.turnClock.value,
            credentialDigest = java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(target.bearerToken.toByteArray()),
            ),
            turnId = settings.turnId,
            model = runner.providerConfig.model.value,
            catalogIdentity = catalogIdentity?.let(::CatalogIdentityKey),
        )

    private suspend fun sample(
        sink: ProviderStreamSink,
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        executionTarget: ProviderExecutionTarget,
        scopeIdentity: ResponsesTurnScopeIdentity,
        request: ResponsesRequestInput,
        turnSession: ResponsesTurnSession?,
        beforeCreateResponse: suspend () -> Unit,
        beforeSend: suspend () -> Unit,
        onSent: () -> Unit,
        onZeroSentRejected: () -> Unit,
    ): CompletedAttempt {
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, host.storage.fallbackThreadId(settings))
        val target = executionTarget.target
        val protocol = executionTarget.protocol
        val requestToken = turnSession?.beginRequest(scopeIdentity)
        val requestTurnState = requestToken?.let { turnSession.turnStateFor(it) }
            .takeIf { protocol == OpenAiResponsesProtocol.ChatGptOAuth }
        val wsSession = turnSession?.openOrBorrowTransportSession(protocol = protocol)
        var lastWireSelection: OpenAiResponsesWireSelection? = null
        var lastDispatch: OpenAiResponsesDispatch? = null
        var headers: OpenAiResponseHeaders? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var observedResponseId: String? = null
        val evidence = ResponsesAttemptEvidence()

        val observeHeaders: suspend (OpenAiResponseHeaders) -> Unit = { headers = it }

        fun usedWebSocketContinuation(): Boolean =
            lastDispatch?.let { it.transport == OpenAiResponsesTransport.WebSocketV2 && it.usedPreviousResponseId } == true

        fun OpenAiFailureDiagnostic.withAttemptMetadata(eventResponseId: String? = null) = copy(
            httpStatus = httpStatus ?: headers?.httpStatus,
            requestId = requestId?.takeIf(String::isNotBlank) ?: headers?.requestId?.takeIf(String::isNotBlank),
            responseId = responseId?.takeIf(String::isNotBlank)
                ?: eventResponseId?.takeIf(String::isNotBlank)
                ?: observedResponseId,
        )

        fun sentFullInputOrNull(): List<ResponseItem>? = if (wsSession == null || requestToken == null) {
            request.input
        } else {
            val dispatch = lastDispatch
            when {
                dispatch == null -> null
                dispatch.requestMode != OpenAiResponsesRequestMode.Full || dispatch.usedPreviousResponseId -> null
                dispatch.transport == OpenAiResponsesTransport.WebSocketV2 ->
                    if (lastWireSelection === OpenAiResponsesWireSelection.Full) dispatch.fullRequest.input else null
                dispatch.transport == OpenAiResponsesTransport.HttpSse -> dispatch.fullRequest.input
                else -> null
            }
        }

        var beforeSendRejected = false
        var passedBeforeSend = false
        val guardedBeforeSend: suspend () -> Unit = {
            beforeSendRejected = false
            try {
                beforeSend()
            } catch (rejected: Throwable) {
                beforeSendRejected = true
                throw rejected
            }
            passedBeforeSend = true
        }

        try {
            beforeCreateResponse()
            val stream = if (wsSession != null && requestToken != null) {
                wsSession.createResponse(
                    model = runner.providerConfig.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning,
                    include = runner.include,
                    serviceTier = runner.providerConfig.serviceTier,
                    promptCacheKey = runner.promptCacheKey ?: routing.threadId,
                    text = runner.text,
                    installationId = runner.installationId,
                    sessionId = runner.sessionId,
                    threadId = routing.threadId,
                    turnId = routing.turnId,
                    windowId = routing.windowId,
                    threadSource = "user",
                    turnTrigger = "user",
                    turnState = requestTurnState,
                    onResponseHeaders = observeHeaders,
                    target = target,
                    protocol = protocol,
                    selectWireRequest = { wsContext ->
                        turnSession.selectWireRequest(requestToken, scopeIdentity, wsContext).also {
                            lastWireSelection = it
                        }
                    },
                    onDispatch = { dispatch ->
                        lastDispatch = dispatch
                    },
                    beforeSend = guardedBeforeSend,
                )
            } else {
                client.createResponse(
                    model = runner.providerConfig.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning,
                    include = runner.include,
                    serviceTier = runner.providerConfig.serviceTier,
                    promptCacheKey = runner.promptCacheKey ?: routing.threadId,
                    text = runner.text,
                    installationId = runner.installationId,
                    sessionId = runner.sessionId,
                    threadId = routing.threadId,
                    turnId = routing.turnId,
                    windowId = routing.windowId,
                    threadSource = "user",
                    turnTrigger = "user",
                    turnState = requestTurnState,
                    onResponseHeaders = observeHeaders,
                    target = target,
                    beforeSend = guardedBeforeSend,
                )
            }
            stream.collectResponseEvents(
                protocol, isWebSocket = { lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2 },
            ) { observed ->
                val event = observed.event
                val eventResponseId = when (event) {
                    is ResponsesStreamEvent.Metadata -> event.responseId
                    is ResponsesStreamEvent.Created -> event.response.id
                    is ResponsesStreamEvent.InProgress -> event.response.id
                    is ResponsesStreamEvent.Completed -> event.response.id
                    is ResponsesStreamEvent.Failed -> event.response.id
                    is ResponsesStreamEvent.Incomplete -> event.response.id
                    is ResponsesStreamEvent.Error -> event.responseId
                    else -> null
                }?.takeIf(String::isNotBlank)
                if (eventResponseId != null) observedResponseId = eventResponseId
                event.explicitModerationReason()?.let { reason ->
                    val details = event.toFailureDiagnostic()?.withAttemptMetadata(eventResponseId)
                    throw OpenAiModerationBlockedException(
                        reason = reason,
                        httpStatus = details?.httpStatus ?: headers?.httpStatus,
                        requestId = details?.requestId?.takeIf(String::isNotBlank) ?: headers?.requestId?.takeIf(String::isNotBlank),
                        responseId = details?.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
                        diagnostic = details,
                    )
                }
                val eventDiagnostic = when (event) {
                    is ResponsesStreamEvent.Completed -> null // Evaluate the retained terminal at settlement.
                    is ResponsesStreamEvent.Error,
                    is ResponsesStreamEvent.Other -> if (evidence.terminal == null) event.toFailureDiagnostic() else null
                    else -> event.toFailureDiagnostic()
                }
                eventDiagnostic?.let { diagnostic = it.withAttemptMetadata() }
                for (mapped in mapper.map(event)) {
                    evidence.observe(mapped)
                    sink.emit(mapped)
                }
                outputEstimate.observe(event)
                if (evidence.observe(observed, lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2)) {
                    resetTurnSession()
                }
            }
            onSent()
        } catch (failure: CancellationException) {
            requestToken?.let { turnSession.finishWithoutBaseline(it) }
            if (beforeSendRejected) onZeroSentRejected() else if (passedBeforeSend) onSent()
            throw failure
        } catch (failure: Exception) {
            if (failure is ProviderUnavailableException ||
                failure is MainTrackFrontierMismatchException ||
                failure is RevertClockMismatchException ||
                failure.isProviderWriteOwnershipLost()
            ) {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
                if (beforeSendRejected) onZeroSentRejected() else if (passedBeforeSend) onSent()
                throw failure
            }
            if (passedBeforeSend && !beforeSendRejected) onSent()
            val details = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: diagnostic.takeIf { evidence.terminal == null }
            val retryAfterFromFailure = (failure as? OpenAiRetryableStreamException)?.retryAfter
                ?: (failure as? OpenAiHttpStreamException)?.retryAfter ?: headers?.retryAfter
            val usedWs = usedWebSocketContinuation()
            if (failure is OpenAiRetryableStreamException && lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) {
                resetTurnSession()
            } else {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
            }
            val sentFullInput = sentFullInputOrNull()
            throw ResponsesAttemptFailure(
                diagnostic = details,
                exception = failure,
                allowUnmappedRetry = failure is OpenAiRetryableStreamException,
                mayResample = evidence.terminal == null && failure is OpenAiRetryableStreamException,
                retryAfter = retryAfterFromFailure,
                usedWebSocketContinuation = usedWs,
                usedTurnState = requestTurnState != null,
                emittedVisibleOutput = evidence.visible,
                sentFullEncryptedReasoning = sentFullInput?.any {
                    it is ResponseItem.Reasoning && !it.encryptedContent.isNullOrBlank()
                } == true,
                sentFullNativeCompaction = sentFullInput?.any { it is ResponseItem.Compaction } == true,
            )
        }
        if (evidence.conflict) {
            requestToken?.let { turnSession.finishWithoutBaseline(it) }
            error("Duplicate or conflicting Responses WebSocket terminal events.")
        }
        val finished = evidence.terminal
        val completionFailure = (finished?.event as? ResponsesStreamEvent.Completed)?.toFailureDiagnostic()
        return when (val event = finished?.event) {
            is ResponsesStreamEvent.Completed if completionFailure == null -> {
                if (mapper.hasOpenItems()) {
                    try {
                        sink.emit(AgentStreamEvent.PartEnded)
                    } catch (failure: CancellationException) {
                        requestToken?.let { turnSession.finishWithoutBaseline(it) }
                        throw failure
                    } catch (failure: Exception) {
                        if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) {
                            requestToken?.let { turnSession.finishWithoutBaseline(it) }
                            throw failure
                        }
                        ResponsesStreamLogger.warn(failure) {
                            "Failed to emit trailing PartEnded after completed Responses attempt."
                        }
                    }
                }
                val history = event.response.output.filterIsInstance<ResponseItem.HistoryItem>()
                val dispatch = lastDispatch
                val connectionGeneration = dispatch?.connectionGeneration
                val stagedCandidate = if (
                    turnSession != null &&
                    requestToken != null &&
                    dispatch != null &&
                    dispatch.transport == OpenAiResponsesTransport.WebSocketV2 &&
                    connectionGeneration != null &&
                    event.response.id.isNotBlank() &&
                    finished.outputAligned && history.size == event.response.output.size &&
                    history.canReplayWebSocketBaseline()
                ) {
                    val candidate = ResponsesTurnCandidate(
                        scopeIdentity = scopeIdentity,
                        connectionGeneration = connectionGeneration,
                        requestToken = requestToken,
                        expectedFrontier = frontier,
                        fullRequest = dispatch.fullRequest,
                        responseId = event.response.id,
                        outputItems = history,
                    )
                    if (turnSession.stageCandidate(candidate)) candidate else null
                } else null
                CompletedAttempt(
                    response = event.response,
                    items = history,
                    observed = finished.completion,
                    estimatedTokens = outputEstimate.estimatedTokens(event.response),
                    headers = headers,
                    requestTurnState = requestTurnState,
                    windowId = routing.windowId,
                    requestToken = requestToken,
                    confirmedTurnState = if (protocol == OpenAiResponsesProtocol.ChatGptOAuth) {
                        headers?.turnState?.takeIf { it.isNotBlank() } ?: requestTurnState
                    } else null,
                    stagedCandidate = stagedCandidate,
                )
            }
            is ResponsesStreamEvent.Incomplete -> {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
                throw ResponsesAttemptFailure(
                    diagnostic = diagnostic,
                    exception = OpenAiResponseStreamIncompleteException(event.response.incompleteDetails),
                    usedWebSocketContinuation = usedWebSocketContinuation(),
                    usedTurnState = requestTurnState != null,
                    emittedVisibleOutput = evidence.visible,
                )
            }
            else -> {
                val failureDiagnostic = completionFailure?.withAttemptMetadata() ?: diagnostic
                val usedWs = usedWebSocketContinuation()
                if (completionFailure?.termination == OpenAiFailureTermination.StreamError &&
                    lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2
                ) {
                    resetTurnSession()
                } else {
                    requestToken?.let { turnSession.finishWithoutBaseline(it) }
                }
                val allowUnmappedRetry = when (event) {
                    is ResponsesStreamEvent.Failed -> true
                    is ResponsesStreamEvent.Error -> diagnostic?.termination != OpenAiFailureTermination.HttpError
                    null -> diagnostic == null ||
                        diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                        diagnostic?.termination == OpenAiFailureTermination.ResponseFailed
                    else -> false
                }
                val sentFullInput = sentFullInputOrNull()
                throw ResponsesAttemptFailure(
                    diagnostic = failureDiagnostic,
                    allowUnmappedRetry = allowUnmappedRetry,
                    mayResample = completionFailure == null || completionFailure.termination == OpenAiFailureTermination.ResponseFailed,
                    retryAfter = headers?.retryAfter,
                    usedWebSocketContinuation = usedWs,
                    usedTurnState = requestTurnState != null,
                    emittedVisibleOutput = evidence.visible,
                    sentFullEncryptedReasoning = sentFullInput?.any {
                        it is ResponseItem.Reasoning && !it.encryptedContent.isNullOrBlank()
                    } == true,
                    sentFullNativeCompaction = sentFullInput?.any { it is ResponseItem.Compaction } == true,
                )
            }
        }
    }

    override suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long {
        resetTurnSession()
        val frontier = host.captureFrontier()
        val storage = host.storage
        val settings = storage.responsesSettings(frontier)
        return observeTurnWork {
            val headIndex = storage.contentHeadAt(frontier)
            val originalWindow = if (headIndex > 0L) {
                storage.modelWindowAt(headIndex, frontier.revertClock).map { it.commit }
            } else {
                emptyList()
            }
            val initialRetained = if (headIndex > 0L) {
                storage.buildCompactionRetainedItems(headIndex, frontier.revertClock)
            } else {
                emptyList()
            }
            val originalRequiresImage = originalWindow.containsImageCommitInput() ||
                initialRetained.containsImageCommitInput()
            val binding = resolveResponsesBinding(
                settings,
                providerResolver?.invoke(settings.responsesRunner().providerConfig.providerId),
                requireImage = originalRequiresImage,
            )
            val turnSession = sessionFor(binding.protocol, binding.executionTarget.catalogIdentity)
            val renderedPrefix = prefix.resolve(settings).renderBuiltIn()
            revalidate(settings, binding, requireImage = originalRequiresImage)
            checkNotNull(compactAt(
                host = host,
                frontier = frontier,
                settings = settings,
                binding = binding,
                revalidate = { requireImage -> revalidate(settings, binding, requireImage = requireImage) },
                trigger = trigger,
                reason = reason,
                phase = phase,
                renderedPrefix = renderedPrefix,
                cause = if (trigger == CompactionTrigger.Manual) HandoffCause.Manual else HandoffCause.Soft,
                fallback = LocalCompactionFallback(),
                initialRequiresImage = originalRequiresImage,
                allowEncryptedCompactionSelfHeal = !(turnSession?.hasHealedEncryptedCompaction() ?: false),
                onHealedEncryptedCompaction = { turnSession?.markHealedEncryptedCompaction() },
            ))
        }
    }

    private suspend fun compactAt(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        binding: ResponsesBinding,
        revalidate: suspend (Boolean) -> Unit,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        renderedPrefix: String,
        cause: HandoffCause,
        fallback: LocalCompactionFallback,
        initialRequiresImage: Boolean = false,
        allowEncryptedCompactionSelfHeal: Boolean = true,
        onHealedEncryptedCompaction: () -> Unit = {},
    ): Long? {
        val storage = host.storage
        val runner = settings.responsesRunner()
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).allowsCompactionPhase) {
            "Cannot compact empty history or history with pending tools."
        }
        val headIndex = storage.contentHeadAt(frontier)
        val fullWindow = if (headIndex > 0L) {
            storage.modelWindowAt(headIndex, frontier.revertClock).map { it.commit }
        } else {
            emptyList()
        }
        val retained = if (headIndex > 0L) {
            storage.buildCompactionRetainedItems(headIndex, frontier.revertClock)
        } else {
            emptyList()
        }
        val originalRequiresImage = initialRequiresImage ||
            fullWindow.containsImageCommitInput() ||
            retained.containsImageCommitInput()
        revalidate(originalRequiresImage)
        suspend fun handoff(reason: HandoffCause, baseRequiresImage: Boolean): Long? {
            revalidate(baseRequiresImage)
            return fallback.historyHandoff {
                host.replaceResponsesWindow(
                    frontier, settings, binding.protocol, renderedPrefix, toolSpecs,
                    binding.threshold,
                    reason, trigger == CompactionTrigger.Auto, fallback.handoffWrites, binding.effectiveWindow,
                    beforeCommit = { writeRequiresImage ->
                        revalidate(baseRequiresImage || writeRequiresImage)
                    },
                )
            }
        }
        if (fallback.usingHistoryHandoff) return handoff(cause, originalRequiresImage)
        return when (binding.compactionMode) {
            ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${runner.providerConfig.providerId}'.")
            is ResponsesCompactionMode.LocalSummary -> handoff(cause, originalRequiresImage)
            ResponsesCompactionMode.RemoteV2 -> {
                check(binding.protocol.policy.nativeCompaction) {
                    "DeepSeek does not support native compaction."
                }
                val window = storage.activeMessageWindowAt(headIndex, frontier.revertClock).withoutStructuredProgress()
                val compactRequiresImage = originalRequiresImage || window.containsImageCommitInput()
                if (compactRequiresImage && !originalRequiresImage) {
                    revalidate(true)
                }
                if (window.hasUnreplayableRecord(allowOpaquePrivateHistory = true)) {
                    return handoff(HandoffCause.Unreadable, compactRequiresImage)
                }
                val projectedInput = project(window.renderHandoffs(storage.agentId, frontier.revertClock.value))
                val remoteRequestRequiresImage = compactRequiresImage || projectedInput.containsImageResponseInput()
                if (remoteRequestRequiresImage && !compactRequiresImage) {
                    revalidate(true)
                }
                val metadata = settings.toResponsesMetadata(
                    requestKind = CodexResponsesRequestKind.Compaction(CompactionTurnMetadata(
                        trigger, reason, CompactionImplementation.ResponsesCompactionV2, phase, CompactionStrategy.Memento,
                    )),
                    fallbackThreadId = storage.fallbackThreadId(settings),
                ).copy(threadSource = "user", turnTrigger = "user")
                val request = settings.toResponsesApiRequest(
                    projectedInput + ResponseItem.CompactionTrigger,
                    metadata.toCodexClientMetadata(), toolSpecs,
                    previousResponseId = null,
                )
                val purpose = when {
                    trigger == CompactionTrigger.Manual -> RemoteCompactionPurpose.Manual
                    cause == HandoffCause.Rejected -> RemoteCompactionPurpose.AutoForced
                    else -> RemoteCompactionPurpose.AutoSoft
                }
                host.commitRemoteResponsesWindow(
                    frontier, settings, headIndex, purpose, window, allowEncryptedCompactionSelfHeal,
                    compact = {
                        val result = client.createRemoteCompactionV2Response(
                            request,
                            binding.target,
                            purpose,
                            beforeSend = { revalidate(remoteRequestRequiresImage) },
                        )
                        CompactionPoint.Native(result.compactionOutput.id, result.compactionOutput.encryptedContent, retained)
                    },
                    recoverCipher = {
                        onHealedEncryptedCompaction()
                        handoff(HandoffCause.Cipher, remoteRequestRequiresImage)
                    },
                    beforeCommit = { writeRequiresImage ->
                        revalidate(remoteRequestRequiresImage || writeRequiresImage)
                    },
                )
            }
        }
    }

    private fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> =
        ModelHistoryProjection().project(commits)

    private suspend fun resolveInitialBinding(
        settings: KodexAgentSettings,
        requireImage: Boolean = false,
    ): ResponsesBinding {
        val config = (settings.runner as AgentRunnerSettings.Responses).providerConfig
        fun unavailable(detail: String): Nothing = throw ProviderUnavailableException(
            config.providerId,
            "Responses $detail. Refresh the catalog and explicitly resume, or choose another model.",
        )
        val current = providerResolver?.invoke(config.providerId)?.takeIf {
            it.providerId == config.providerId &&
                it.catalogIdentity != null &&
                it.protocol != OpenAiResponsesProtocol.Unknown
        } ?: unavailable("provider or catalog unavailable")
        tryResolveResponsesBinding(settings, current, requireImage = requireImage)?.let { return it }
        val await = current.awaitInitial
        val target = if (await != null) {
            await()?.takeIf {
                it.catalogIdentity === current.catalogIdentity &&
                    it.providerId == current.providerId &&
                    it.protocol == current.protocol &&
                    it.target == current.target
            } ?: unavailable("connection changed during initial catalog refresh")
        } else {
            current
        }
        return resolveResponsesBinding(settings, target, requireImage = requireImage)
    }

    private suspend fun revalidate(
        settings: KodexAgentSettings,
        expected: ResponsesBinding,
        requireImage: Boolean = false,
    ) {
        val actual = resolveResponsesBinding(
            settings,
            providerResolver?.invoke(expected.providerId),
            requireImage = requireImage,
        )
        expected.requireSame(actual)
    }
}

private val ResponsesCompactionLogger = KotlinLogging.logger {}
private val ResponsesStreamLogger = KotlinLogging.logger {}

internal const val MAX_RETRIES = SAMPLING_MAX_RECOVERY_RETRIES

private const val MAX_RETRY_DELAY_MS = 30_000L

internal fun pendingDispatch(id: String, provider: String, startedAt: String, durationNs: Long) =
    ResponsesRequestDiagnostics(id, provider, startedAt, durationNs, "DispatchPending", emptyList())

internal fun ResponsesAttemptFailure.nextRetry(previous: Int): StableRetry? =
    if (retryable && previous < MAX_RETRIES) StableRetry(previous + 1, message) else null

internal fun ResponsesAttemptFailure.delayMillis(retry: StableRetry, clock: Clock): Long =
    responsesRetryDelayMillis(retry.attempt, retryAfter, clock)

internal fun responsesRetryDelayMillis(
    retry: Int,
    retryAfter: OpenAiRetryAfter?,
    clock: Clock,
    random: Random = Random.Default,
): Long {
    val base = (1_000L shl (retry - 1)).coerceAtMost(MAX_RETRY_DELAY_MS)
    val serverDelay = when (retryAfter) {
        is OpenAiRetryAfter.Delay -> retryAfter.duration.inWholeMilliseconds
        is OpenAiRetryAfter.Until -> (retryAfter.instant - clock.now()).inWholeMilliseconds
        null -> 0L
    }
    return maxOf(random.nextLong(base * 9 / 10, base + base / 10 + 1), serverDelay)
        .coerceAtMost(MAX_RETRY_DELAY_MS)
}

private suspend fun ModelRequest.captureFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

internal class ResponsesAttemptEvidence {
    var visible = false
        private set
    var terminal: ObservedResponseEvent? = null
        private set
    var conflict = false
        private set

    fun observe(mapped: AgentStreamEvent) {
        if (mapped !is AgentStreamEvent.UnknownItem && mapped !is AgentStreamEvent.ToolStatusChanged) visible = true
    }

    /** Returns whether the current connection must be reset. */
    fun observe(observed: ObservedResponseEvent, webSocket: Boolean): Boolean {
        val replace = when (observed.event) {
            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> true
            is ResponsesStreamEvent.Completed, is ResponsesStreamEvent.Error -> false
            else -> {
                if (observed.event is ResponsesStreamEvent.OutputItemDone) visible = true
                return false
            }
        }
        val duplicate = terminal != null && webSocket
        if (duplicate) conflict = true
        if (terminal == null || replace) terminal = observed
        return duplicate
    }
}

internal class ResponsesAttemptFailure(
    val diagnostic: OpenAiFailureDiagnostic?,
    val exception: Exception? = null,
    allowUnmappedRetry: Boolean = false,
    mayResample: Boolean = false,
    val retryAfter: OpenAiRetryAfter? = null,
    val usedWebSocketContinuation: Boolean = false,
    val usedTurnState: Boolean = false,
    val emittedVisibleOutput: Boolean = false,
    val sentFullEncryptedReasoning: Boolean = false,
    val sentFullNativeCompaction: Boolean = false,
) : IllegalStateException(exception), OpenAiSelfFormattedFailure {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    override val includesCauseSummary: Boolean get() = true
    val rejected = !emittedVisibleOutput && diagnostic != null &&
        exception !is OpenAiWebSocketUnknownOutcomeException &&
        exception !is OpenAiResponseStreamIncompleteException &&
        diagnostic.termination in setOf(
            OpenAiFailureTermination.HttpError, OpenAiFailureTermination.ResponseFailed, OpenAiFailureTermination.StreamError,
        ) && (diagnostic.termination != OpenAiFailureTermination.HttpError ||
            diagnostic.httpStatus?.let { it in 400..499 && it != 408 } == true)

    val retryable = mayResample &&
        !diagnostic.isExplicitMissingContinuationRejection() &&
        when {
            diagnostic?.termination == OpenAiFailureTermination.HttpError ->
                diagnostic.isRetryableHttpFailure()
            else -> when (val reason = diagnostic?.reason) {
                null -> allowUnmappedRetry
                else -> reason.isRetryableProtocolReason()
            }
        }
    override val message: String
        get() = buildString {
            if (diagnostic != null) {
                append("Responses request failed: ")
                append(formatOpenAiFailureDiagnostic(diagnostic))
                when {
                    exception != null &&
                        exception !is OpenAiResponseStreamIncompleteException &&
                        exception !is OpenAiFailureDiagnosticCarrier ->
                        append(' ').append(openAiFailureSummary(exception, includeDiagnostics = false))
                    exception is OpenAiFailureDiagnosticCarrier &&
                        diagnostic.errorMessage.isNullOrBlank() &&
                        exception.cause != null ->
                        append(' ').append(openAiFailureSummary(exception.cause!!, includeDiagnostics = false))
                }
            } else {
                append("Responses request failed.")
                if (exception == null) {
                    append(" Stream ended without a terminal response event.")
                } else {
                    append(' ').append(openAiFailureSummary(exception))
                }
            }
        }
}

private class ResponsesRetriesExhausted(
    override val retries: Int,
    val lastResponseFailure: ResponsesAttemptFailure,
) : IllegalStateException("Responses retries exhausted after $retries retries. ${lastResponseFailure.message}", lastResponseFailure),
    OpenAiSelfFormattedFailure {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = lastResponseFailure.diagnostic
    override val operationId: Long? get() = lastResponseFailure.operationId
    override val includesCauseSummary: Boolean get() = true
}

internal fun OpenAiFailureDiagnostic?.blocksSpecialRecovery(): Boolean = this != null && (
    httpStatus in setOf(401, 403) ||
        reason == OpenAiFailureReason.InsufficientQuota ||
        reason == OpenAiFailureReason.SpendLimitExceeded
    )

private fun OpenAiFailureDiagnostic?.isInvalidTurnState(): Boolean =
    this != null && (errorCode == "invalid_turn_state" || errorType == "invalid_turn_state")

private fun OpenAiFailureDiagnostic?.isExplicitMissingContinuationRejection(): Boolean =
    this != null && isMissingContinuation() && httpStatus != 429 && httpStatus != 408 && httpStatus !in 500..599 &&
        reason != OpenAiFailureReason.InsufficientQuota && reason != OpenAiFailureReason.SpendLimitExceeded

private fun OpenAiFailureDiagnostic.isMissingContinuation(): Boolean =
    isInvalidTurnState() ||
        listOf(errorCode, errorType).any {
            it in setOf("previous_response_not_found", "invalid_previous_response_id", "response_not_found")
        } ||
        (errorParam == "previous_response_id" && httpStatus in setOf(400, 404)) ||
        isObservedCodelessInvalidPreviousResponseId()

private fun OpenAiFailureDiagnostic?.isStructuredInvalidEncryptedContent(): Boolean =
    this != null && (
        reason == OpenAiFailureReason.InvalidEncryptedContent ||
            errorCode == "invalid_encrypted_content" ||
            errorType == "invalid_encrypted_content"
        )

private fun OpenAiFailureDiagnostic?.isInvalidEncryptedContent(): Boolean {
    if (this == null) return false
    if (reason == OpenAiFailureReason.InvalidEncryptedContent) return true
    if (errorCode == "invalid_encrypted_content" || errorType == "invalid_encrypted_content") return true
    val normalized = errorMessage?.lowercase() ?: return false
    return "invalid_encrypted_content" in normalized ||
        ("encrypted" in normalized && (
            "could not be verified" in normalized ||
                "could not be decrypted" in normalized ||
                "unable to decrypt" in normalized ||
                "cannot be decrypted" in normalized ||
                "failed to decrypt" in normalized ||
                "invalid encrypted content" in normalized ||
                "decryption failed" in normalized
            ))
}

internal fun Exception.requireCipherRecovery(allowed: Boolean, window: List<AgentCommit>) {
    if (isNonSwallowableCompactionControlFailure() || !allowed ||
        !isInvalidEncryptedContentFailure() || !window.containsNativeCompaction()
    ) throw this
}

internal fun Throwable.isInvalidEncryptedContentFailure(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        val diagnostic = (current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        if (diagnostic.blocksSpecialRecovery()) return false
        if (diagnostic.isInvalidEncryptedContent()) {
            return true
        }
        current = current.cause?.takeIf { it !== current }
    }
    return false
}

internal fun KodexAgentStorage.fallbackThreadId(settings: KodexAgentSettings): String =
    agentId?.toString() ?: settings.windowId

private fun KodexAgentSettings.responsesRunner(): AgentRunnerSettings.Responses =
    requireNotNull(runner as? AgentRunnerSettings.Responses) { "Responses operations require a Responses runner." }

private suspend fun KodexAgentStorage.responsesSettingsEntry(frontier: MainTrackFrontier): IndexedAgentCommit {
    val entry = checkNotNull(
        getLastCommitsIn(
            1L..frontier.mainTrackIndex,
            setOf(CommitType.SnapshotLlmSettings),
            1,
            frontier.revertClock,
        ).lastOrNull(),
    ) { "Responses operations require initialized settings." }
    check(entry.commit is KodexAgentSettings) { "Responses operations require initialized settings." }
    return entry
}

private suspend fun KodexAgentStorage.responsesSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    responsesSettingsEntry(frontier).commit as KodexAgentSettings

private suspend fun KodexAgentStorage.hasBindingAt(
    frontier: MainTrackFrontier, index: Long, config: AgentProviderConfig.Responses,
): Boolean {
    val binding = responsesSettings(frontier.copy(mainTrackIndex = index)).runner.providerConfig
    return binding is AgentProviderConfig.Responses && binding.providerId == config.providerId && binding.model == config.model
}

private const val BASELINE_META_PAGE_SIZE = 16

private data class ResponsesTurnUsageCommit(
    val commitIndex: Long,
    val revertClock: Long,
    val instructions: String,
)

private data class EstimatedContextUsage(
    val totalTokens: Long,
    val baselineCommitIndex: Long,
)

/** The selected baseline already passed bindingMatchesAt before this anchor check. */
private fun EstimatedContextUsage.matchesRemoteUsage(
    confirmed: ResponsesTurnUsageCommit?,
    revertClock: Long,
    instructions: String,
): Boolean = confirmed != null &&
    confirmed.commitIndex == baselineCommitIndex &&
    confirmed.revertClock == revertClock &&
    confirmed.instructions == instructions

/**
 * Estimates active context tokens for auto-compaction by starting from the last
 * authoritative usage baseline in the current compaction window and adding locally
 * estimated tokens for clean state commits appended strictly after that baseline.
 *
 * Older responses without usage copied the preceding total. Walk past those rows
 * as well as missing totals so post-baseline output and tool results still count.
 * The selected baseline position is returned so remote-workspace callers can require
 * comparability with the latest confirmed request's commit and instructions.
 */
private suspend fun KodexAgentStorage.estimatedContextTokensAt(
    frontier: MainTrackFrontier,
    headIndex: Long,
    protocol: OpenAiResponsesProtocol,
    checkpoint: IndexedAgentCommit?,
    latestGroup: List<IndexedAgentCommit>,
    bindingMatchesAt: suspend (Long) -> Boolean,
): EstimatedContextUsage? {
    if (headIndex == 0L || latestGroup.isEmpty()) return null
    val usageStart = checkpoint?.commitIndex ?: 1L
    var pending: IndexedAgentCommit? = null

    fun consumeReversed(entries: List<IndexedAgentCommit>): IndexedAgentCommit? {
        for (i in entries.lastIndex downTo 0) {
            val entry = entries[i]
            val meta = entry.commit as LlmRequestMeta
            val total = meta.totalTokens
            if (pending != null) {
                val pendingTotal = (pending!!.commit as LlmRequestMeta).totalTokens
                val previousTotal = total ?: 0L
                if (pendingTotal != previousTotal) return pending
                pending = null
            }
            if (total == null) continue
            when (meta) {
                is LlmRequestMeta.Usage -> return entry
                is LlmRequestMeta.Response -> when {
                    meta.usage != null -> return entry
                    total > 0L -> pending = entry
                }
            }
        }
        return null
    }

    val latestMetas = latestGroup.filter {
        it.commit is LlmRequestMeta && (checkpoint == null || it.position > checkpoint.position)
    }
    var baselineEntry = consumeReversed(latestMetas)
    if (baselineEntry == null) {
        var nextUpper = latestGroup.first().commitIndex - 1L
        while (nextUpper >= usageStart) {
            val rawPage = getLastCommitsIn(
                usageStart..nextUpper,
                setOf(CommitType.LogProviderRequest),
                BASELINE_META_PAGE_SIZE,
                frontier.revertClock,
            )
            if (rawPage.isEmpty()) break
            val pageMetas = rawPage.filter { checkpoint == null || it.position > checkpoint.position }
            baselineEntry = consumeReversed(pageMetas)
            if (baselineEntry != null) break
            nextUpper = rawPage.first().commitIndex - 1L
        }
    }
    val resolved = baselineEntry ?: pending ?: return null
    if (!bindingMatchesAt(resolved.commitIndex)) return null
    val base = (resolved.commit as LlmRequestMeta).totalTokens ?: return null
    val deltaStart = resolved.commitIndex + 1L
    val deltaTokens = if (deltaStart <= headIndex) {
        val deltaCommits = getCommitsIn(
            deltaStart..headIndex, (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes), frontier.revertClock,
        ).map { it.commit }
        estimateResponsesSuffixTokens(deltaCommits, protocol, agentId, frontier.revertClock.value)
    } else {
        0L
    }
    val total = if (deltaTokens > Long.MAX_VALUE - base) Long.MAX_VALUE else base + deltaTokens
    return EstimatedContextUsage(total, resolved.commitIndex)
}

private val ResponsesWindowNonCheckpointTypes: Set<CommitType> =
    CommitType.IndexCommitTypes + CommitType.WorkCommitTypes - CommitType.CompactionPoint

internal val ResponsesReceiptTypes = setOf(CommitType.LogOther, CommitType.LogProviderRequest)

internal fun AgentCommit.responsesReceipt(): TokenCountDiagnostics? = when (this) {
    is StableResponsesObservation -> diagnostics
    is LlmRequestMeta.Response -> diagnostics
    else -> null
}

internal data class CompletedAttempt(
    val response: Response,
    val items: List<ResponseItem.HistoryItem>,
    val observed: ObservedResponseCompletion?,
    val estimatedTokens: Long?,
    val headers: OpenAiResponseHeaders?,
    val requestTurnState: String?,
    val windowId: String,
    val requestToken: Long?,
    val confirmedTurnState: String?,
    val stagedCandidate: ResponsesTurnCandidate? = null,
) {
    fun diagnostics(
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        summary: ResponsesRequestDiagnostics,
    ): TokenCountDiagnostics = TokenCountDiagnostics(
        turnId = settings.turnId,
        windowId = windowId,
        requestedModel = runner.providerConfig.model.value,
        requestedReasoningEffort = runner.reasoning.effort.wireName,
        requestedServiceTier = runner.providerConfig.serviceTier.requestValue,
        responseId = response.id.takeIf(String::isNotBlank),
        requestId = headers?.requestId,
        model = response.model,
        serviceTier = response.serviceTier,
        turnStateSent = requestTurnState != null,
        turnStateReceived = headers?.turnState?.isNotBlank() == true,
        turnStateAdopted = confirmedTurnState != null && confirmedTurnState != requestTurnState,
        reasoningRemovals = observed?.reasoningRemovals?.takeIf { it.isNotEmpty() },
        responses = summary,
    )

    /** @return null when neither a TPS sample nor a valid context total is available. */
    fun requestMeta(retries: Int, diagnostics: TokenCountDiagnostics): LlmRequestMeta? {
        val total = (response.usage?.totalTokens ?: observed?.reportedTotalTokens)?.takeIf { it >= 0 }
        val elapsed = observed?.elapsed?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
        // Unlike Gemini, Responses estimates only missing counts; a negative report invalidates the sample.
        val output = (response.usage?.outputTokens ?: observed?.reportedOutputTokens ?: estimatedTokens)?.takeIf { it >= 0 }
        if (elapsed == null || output == null) return total?.let { LlmRequestMeta.Usage(it) }
        return LlmRequestMeta.Response(
            totalTokens = total,
            elapsedNanoseconds = elapsed,
            outputTokens = output,
            usage = response.usage,
            retries = retries,
            diagnostics = diagnostics,
            ttftNanoseconds = observed.ttftNanoseconds,
            totalElapsedNanoseconds = observed.totalElapsedNanoseconds,
        )
    }
}

internal fun responseCommits(
    items: List<ResponseItem.HistoryItem>,
    protocol: OpenAiResponsesProtocol,
    tools: List<ToolSpec>,
    endsTurn: Boolean = true,
): Pair<List<AgentCommit>, List<PendingToolDraft>> {
    val commits = mutableListOf<AgentCommit>()
    val pending = mutableListOf<PendingToolDraft>()
    var search: ResponseItem.ServerToolSearchCall? = null
    val policy = protocol.policy
    for ((index, raw) in items.withIndex()) {
        val item = policy.output(raw, index, tools)
        when (item) {
            is ResponseItem.Message -> commits += when (item.role) {
                MessageRole.User -> StableUserMessage(item.content)
                MessageRole.Developer -> error("Unexpected developer output")
                MessageRole.Assistant -> AssistantMessage.Commentary(item.content, item.id)
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            }
            is ResponseItem.AgentMessage -> error("Unexpected agent message output")
            is ResponseItem.Reasoning -> commits += StableReasoning(item)
            is ResponseItem.WebSearchCall -> commits += StableWebSearchCall(item)
            is ResponseItem.ImageGenerationCall -> commits += StableImageGenerationCall(item)
            is ResponseItem.ToolCall -> {
                require(pending.none { it.callId == item.callId }) { "Duplicate pending tool call id: ${item.callId}" }
                pending += item.toPendingToolDraft()
            }
            is ResponseItem.ServerToolSearchCall -> {
                check(search == null) { "Overlapping server tool-search calls." }
                search = item
            }
            is ResponseItem.ServerToolSearchOutput -> {
                commits += StableServerToolSearch(checkNotNull(search) { "Server tool-search output has no call." }, item)
                search = null
            }
            else -> error("Unexpected Responses output item: ${item::class.simpleName}.")
        }
    }
    check(search == null) { "Server tool-search call completed without an output." }
    val ended = endsTurn && pending.isEmpty()
    val terminal = if (ended) commits.indexOfLast { it.commitType in CommitType.StateHistoryCommitTypes } else -1
    for (index in commits.indices) {
        val message = commits[index] as? AssistantMessage ?: continue
        when {
            index == terminal && message.phase != MessagePhase.FinalAnswer ->
                commits[index] = AssistantMessage.Final(message.content, message.id, MessagePhase.FinalAnswer)
            index != terminal && message.phase != MessagePhase.Commentary ->
                commits[index] = AssistantMessage.Commentary(message.content, message.id)
        }
    }
    if (ended && commits.getOrNull(terminal) !is AssistantMessage) {
        // The provider closed the turn without a final assistant item. Preserve the real
        // output ordering and finish the same batch without fabricating assistant content.
        commits += Completed.Success
    }
    return commits to pending
}
