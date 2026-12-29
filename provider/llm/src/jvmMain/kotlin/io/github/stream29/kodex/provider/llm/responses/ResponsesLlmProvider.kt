package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.openai.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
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
    private val writeNewFormat: Boolean = false,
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
                requestedModel = prepared?.config?.model?.value ?: runner.providerConfig.model.value,
                responses = summary,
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
                val modelWindow = storage.modelWindowAt(
                    TimelineHead(frontier.revertClock, headIndex),
                    ResponsesWindowTypes + samplingEvidenceTypes,
                )
                val sampling = modelWindow.samplingEvidence().also { evidence = it }
                if (!assessedRecovery) {
                    val initialRetries = sampling.decide(RemoteEffectMutability.Pure, MAX_RETRIES).requireRetries("Responses")
                    retries = maxOf(retries, initialRetries)
                    assessedRecovery = true
                }
                val windowCommits = buildList {
                    modelWindow.checkpoint?.let { add(it.commit) }
                    for (row in modelWindow.suffix) add(row.commit)
                }
                val windowRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
                    modelWindow.suffix.containsImageRowInput()
                val binding = prepared?.also { revalidate(settings, it, requireImage = windowRequiresImage) }
                    ?: preemptable { resolveInitialBinding(settings, requireImage = windowRequiresImage) }.also { prepared = it }
                val target = binding.executionTarget
                val config = binding.config
                val protocol = binding.protocol
                val turnSession = sessionFor(protocol, target.catalogIdentity)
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
                    val point = modelWindow.checkpoint
                    val validCheckpoint = point != null &&
                        point.commitIndex == settingsEntry.commitIndex &&
                        when (val commit = point.commit) {
                            is CompactionPoint.Handoff -> true
                            is CompactionPoint.Pruned -> !commit.expandWindow().ambiguous
                            is CompactionPoint.Repaired -> !commit.expandWindow().ambiguous
                            else -> false
                        }
                    check(validCheckpoint) {
                        "Cannot confirm the committed Responses window; refusing to send."
                    }
                }
                val allowSuffixOpaque = modelWindow.allowsSuffixOpaque(
                    settingsEntry = settingsEntry,
                    settings = settings,
                    binding = binding,
                    invalidThrough = settings.privateInvalidThrough,
                )
                val replay = ResponsesWindow(
                    settings = settings,
                    config = config,
                    protocol = protocol,
                    prefix = renderedPrefix,
                    tools = toolSpecs,
                    agent = storage.agentId,
                    epoch = frontier.revertClock.value,
                    checkpointPosition = modelWindow.checkpoint?.position,
                    privateInvalidThrough = settings.privateInvalidThrough,
                    writeNewFormat = writeNewFormat,
                    allowSuffixOpaque = allowSuffixOpaque,
                    privateBindingGeneration = null,
                )
                val slots = modelWindow.responsesSlots()
                val slotsRequireImage = windowRequiresImage || slots.containsImageInput()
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
                            frontier = frontier,
                            settings = settings,
                            config = config,
                            protocol = protocol,
                            prefix = renderedPrefix,
                            tools = toolSpecs,
                            limit = limit.takeIf { canAutoCompact },
                            cause = cause,
                            automatic = true,
                            writes = compactionFallback.handoffWrites,
                            capacity = capacity,
                            beforeCommit = { writeRequiresImage ->
                                revalidate(settings, binding, requireImage = originalRequiresImage || writeRequiresImage)
                            },
                            allowImages = binding.supportsImage,
                            allowSuffixOpaque = allowSuffixOpaque,
                            privateBindingGeneration = null,
                            writeNewFormat = writeNewFormat,
                        )
                    } ?: return false
                    refreshAfterCompaction()
                    return true
                }
                suspend fun recoverFromInvalidEncryptedContent(
                    sentNativeCompaction: Boolean,
                    sentEncryptedReasoning: Boolean,
                ): Boolean {
                    if (!writeNewFormat) return false
                    host.requireActiveTurn()
                    if (sentNativeCompaction) {
                        if (!windowCommits.containsNativeCompaction()) return false
                    } else if (!sentEncryptedReasoning ||
                        !windowCommits.containsEncryptedReasoning() ||
                        windowCommits.containsNativeCompaction()
                    ) {
                        return false
                    }
                    val frozenThrough = if (headIndex > 0L) {
                        storage.getLastCommitsIn(
                            headIndex..headIndex,
                            limit = 1,
                            expectedRevertClock = frontier.revertClock,
                        ).lastOrNull()?.position
                    } else {
                        null
                    } ?: return false
                    val (nextFrontier, nextSettingsEntry) = persistPrivateInvalidThrough(
                        host = host,
                        initialFrontier = frontier,
                        initialSettingsEntry = settingsEntry,
                        initialSettings = settings,
                        targetThrough = frozenThrough,
                    )
                    resetTurnSession()
                    frontier = nextFrontier
                    expectedFrontier = nextFrontier
                    settingsEntry = nextSettingsEntry
                    settings = nextSettingsEntry.commit as KodexAgentSettings
                    runner = settings.responsesRunner()
                    return true
                }
                suspend fun compactForRequest(cause: HandoffCause, originalRequiresImage: Boolean): Long? {
                    resetTurnSession()
                    return compactAt(
                        host = host,
                        frontier = frontier,
                        settingsEntry = settingsEntry,
                        settings = settings,
                        binding = binding,
                        revalidate = { currentSettings, requireImage ->
                            revalidate(currentSettings, binding, requireImage = requireImage)
                        },
                        trigger = CompactionTrigger.Auto,
                        reason = CompactionReason.ContextLimit,
                        phase = CompactionPhase.MidTurn,
                        renderedPrefix = renderedPrefix,
                        cause = cause,
                        fallback = compactionFallback,
                        initialRequiresImage = originalRequiresImage,
                        allowEncryptedCompactionSelfHeal = writeNewFormat &&
                            !(turnSession?.hasHealedEncryptedCompaction() ?: false),
                        onHealedEncryptedCompaction = { turnSession?.markHealedEncryptedCompaction() },
                        onSettingsUpdated = { nextFrontier, nextSettingsEntry ->
                            frontier = nextFrontier
                            expectedFrontier = nextFrontier
                            settingsEntry = nextSettingsEntry
                            settings = nextSettingsEntry.commit as KodexAgentSettings
                            runner = settings.responsesRunner()
                        },
                    )
                }
                val local = target.compactionMode is ResponsesCompactionMode.LocalSummary || compactionFallback.usingHistoryHandoff
                suspend fun changeWindow(cause: HandoffCause, originalRequiresImage: Boolean): Boolean {
                    if (compactForRequest(cause, originalRequiresImage) == null) return false
                    refreshAfterCompaction()
                    return true
                }
                val isPureEmptyHandoff = modelWindow.suffix.isEmpty() && modelWindow.checkpoint?.commit.let {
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
                    if (isPureEmptyHandoff || sampling.blocksCompaction) return false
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
                val scopeIdentity = target.turnScopeIdentity(frontier, settings, config)
                if (confirmedUsage?.first != scopeIdentity) confirmedUsage = null
                val effectiveUsage = try {
                    if (limit != null && canAutoCompact) {
                        val estimate = modelWindow.estimatedContextTokens(
                            frontier = frontier,
                            headIndex = headIndex,
                            settingsEntry = settingsEntry,
                            settings = settings,
                            binding = binding,
                            agentId = storage.agentId,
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
                if (!sampling.blocksCompaction && local && overBudget && !compactionFallback.usingHistoryHandoff) {
                    if (changeWindow(HandoffCause.Soft, requestRequiresImage)) continue
                } else if (!sampling.blocksCompaction && !local && canAutoCompact && overBudget) {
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
                                config = config,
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
                                val diagnostics = result.diagnostics(settings, config, summary)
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
                        lastAttemptRejected = true
                        if (!logicalIdHasUnknown) {
                            host.commit(frontier, listOf(standalone(observations("Rejected", failure.diagnostic?.reason?.name, includeAttempts = false))),
                                replayThrough = headIndex)
                        }
                        if (allowSpecialRecovery &&
                            failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded
                        ) {
                            if (recoverFromContextLengthExceeded()) {
                                continue
                            }
                        }
                        if (allowSpecialRecovery &&
                            writeNewFormat &&
                            !invalidEncryptedHealed &&
                            retries < MAX_RETRIES &&
                            failure.diagnostic.isStructuredInvalidEncryptedContent() &&
                            (failure.sentFullNativeCompaction || failure.sentFullEncryptedReasoning)
                        ) {
                            if (recoverFromInvalidEncryptedContent(
                                    sentNativeCompaction = failure.sentFullNativeCompaction,
                                    sentEncryptedReasoning = failure.sentFullEncryptedReasoning,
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
        config: LlmConfig.Responses,
    ): ResponsesTurnScopeIdentity =
        ResponsesTurnScopeIdentity(
            endpoint = target.baseUrl.trim().trimEnd('/'),
            providerId = config.providerId,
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
            model = config.model.value,
            catalogIdentity = catalogIdentity?.let(::CatalogIdentityKey),
        )

    private suspend fun sample(
        sink: ProviderStreamSink,
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        config: LlmConfig.Responses,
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
                    model = config.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning.copy(effort = config.effort),
                    include = runner.include,
                    serviceTier = (config as? LlmConfig.Codex)?.tier,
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
                    model = config.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning.copy(effort = config.effort),
                    include = runner.include,
                    serviceTier = (config as? LlmConfig.Codex)?.tier,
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
        val settingsEntry = storage.responsesSettingsEntry(frontier)
        val settings = settingsEntry.commit as KodexAgentSettings
        return observeTurnWork {
            val headIndex = storage.contentHeadAt(frontier)
            val modelWindow = storage.modelWindowAt(
                TimelineHead(frontier.revertClock, headIndex),
                ResponsesWindowTypes + samplingEvidenceTypes,
            )
            check(!modelWindow.samplingEvidence().blocksCompaction) {
                "Cannot compact while unconfirmed dispatches or active retries exist."
            }
            val originalRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
                modelWindow.suffix.containsImageRowInput()
            val binding = resolveResponsesBinding(
                settings,
                providerResolver?.invoke(settings.responsesRunner().providerConfig.providerId),
                requireImage = originalRequiresImage,
            )
            val turnSession = sessionFor(binding.protocol, binding.executionTarget.catalogIdentity)
            val renderedPrefix = prefix.resolve(settings).renderBuiltIn()
            revalidate(settings, binding, requireImage = originalRequiresImage)
            var refusal: HandoffRefusal? = null
            compactAt(
                host = host,
                frontier = frontier,
                settingsEntry = settingsEntry,
                settings = settings,
                binding = binding,
                revalidate = { currentSettings, requireImage ->
                    revalidate(currentSettings, binding, requireImage = requireImage)
                },
                trigger = trigger,
                reason = reason,
                phase = phase,
                renderedPrefix = renderedPrefix,
                cause = if (trigger == CompactionTrigger.Manual) HandoffCause.Manual else HandoffCause.Soft,
                fallback = LocalCompactionFallback(),
                initialRequiresImage = originalRequiresImage,
                allowEncryptedCompactionSelfHeal = writeNewFormat &&
                    !(turnSession?.hasHealedEncryptedCompaction() ?: false),
                onHealedEncryptedCompaction = { turnSession?.markHealedEncryptedCompaction() },
                frozenHeadIndex = headIndex,
                frozenWindow = modelWindow,
                onRefused = { refusal = it },
            ) ?: throw IllegalStateException(
                refusal?.message ?: "Compaction did not produce a usable window.",
                refusal?.cause,
            )
        }
    }

    private suspend fun persistPrivateInvalidThrough(
        host: ModelRequest,
        initialFrontier: MainTrackFrontier,
        initialSettingsEntry: IndexedAgentCommit,
        initialSettings: KodexAgentSettings,
        targetThrough: HistoryPosition,
    ): Pair<MainTrackFrontier, IndexedAgentCommit> {
        check(writeNewFormat) {
            "Cannot persist privateInvalidThrough while writeNewFormat is disabled."
        }
        val storage = host.storage
        val frontier = initialFrontier
        val settingsEntry = initialSettingsEntry
        val settings = initialSettings
        while (true) {
            host.requireActiveTurn()
            val nextBound = maxHistoryPosition(settings.privateInvalidThrough, targetThrough)
            if (nextBound == settings.privateInvalidThrough) {
                return frontier to settingsEntry
            }
            val headIndex = storage.contentHeadAt(frontier)
            val updated = settings.copy(privateInvalidThrough = nextBound)
            try {
                val committedIndex = host.commit(frontier, listOf(updated), replayThrough = headIndex)
                val committedFrontier = frontier.copy(mainTrackIndex = committedIndex)
                val actual = host.currentFrontier()
                if (actual != committedFrontier) {
                    throw MainTrackFrontierMismatchException(frontier.turnClock, committedIndex, actual)
                }
                val confirmedEntry = storage.responsesSettingsEntry(committedFrontier)
                check(confirmedEntry.commit == updated) {
                    "Cannot confirm persisted privateInvalidThrough snapshot."
                }
                return committedFrontier to confirmedEntry
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: MainTrackFrontierMismatchException) {
                if (failure.progressDrift &&
                    !failure.stopped &&
                    failure.expectedReplayThrough == headIndex &&
                    failure.actual == frontier &&
                    failure.actual.revertClock == frontier.revertClock &&
                    failure.actual.turnClock == frontier.turnClock &&
                    (failure.actualHeadIndex ?: 0L) > headIndex
                ) {
                    // Progress-only drift did not write; re-freeze and retry the single settings snapshot.
                    continue
                }
                throw failure
            } catch (failure: Exception) {
                if (failure.isNonSwallowableCompactionControlFailure()) throw failure
                val actual = host.currentFrontier()
                if (actual.revertClock != frontier.revertClock) {
                    throw RevertClockMismatchException(frontier.revertClock, actual.revertClock)
                }
                if (actual.turnClock != frontier.turnClock) throw failure
                if (actual.mainTrackIndex > frontier.mainTrackIndex) {
                    val group = storage.getCommitsIn(
                        actual.mainTrackIndex..actual.mainTrackIndex,
                        expectedRevertClock = frontier.revertClock,
                    ).map { it.commit }
                    if (group == listOf<AgentCommit>(updated)) {
                        return actual to storage.responsesSettingsEntry(actual)
                    }
                    throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
                }
                throw failure
            }
        }
    }

    private suspend fun compactAt(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settingsEntry: IndexedAgentCommit,
        settings: KodexAgentSettings,
        binding: ResponsesBinding,
        revalidate: suspend (KodexAgentSettings, Boolean) -> Unit,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        renderedPrefix: String,
        cause: HandoffCause,
        fallback: LocalCompactionFallback,
        initialRequiresImage: Boolean = false,
        allowEncryptedCompactionSelfHeal: Boolean = writeNewFormat,
        onHealedEncryptedCompaction: () -> Unit = {},
        frozenHeadIndex: Long? = null,
        frozenWindow: ModelWindow? = null,
        onSettingsUpdated: (MainTrackFrontier, IndexedAgentCommit) -> Unit = { _, _ -> },
        onRefused: ((HandoffRefusal) -> Unit)? = null,
    ): Long? {
        val storage = host.storage
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).allowsCompactionPhase) {
            "Cannot compact empty history or history with pending tools."
        }
        val headIndex = frozenHeadIndex ?: storage.contentHeadAt(frontier)
        val modelWindow = frozenWindow ?: storage.modelWindowAt(
            TimelineHead(frontier.revertClock, headIndex),
            ResponsesWindowTypes + samplingEvidenceTypes,
        )
        val sampling = modelWindow.samplingEvidence()
        if (sampling.blocksCompaction) {
            onRefused?.invoke(HandoffRefusal.BlockedBySampling)
            return null
        }
        val evidence = modelWindow.responsesSlots()
        val originalRequiresImage = initialRequiresImage ||
            modelWindow.checkpoint?.commit?.containsImageInput() == true ||
            modelWindow.suffix.containsImageRowInput() ||
            evidence.containsImageInput()
        revalidate(settings, originalRequiresImage)
        val allowSuffixOpaque = modelWindow.allowsSuffixOpaque(
            settingsEntry = settingsEntry,
            settings = settings,
            binding = binding,
            invalidThrough = settings.privateInvalidThrough,
        )
        suspend fun handoff(
            handoffCause: HandoffCause,
            baseRequiresImage: Boolean,
            handoffFrontier: MainTrackFrontier = frontier,
            handoffSettings: KodexAgentSettings = settings,
        ): Long? {
            revalidate(handoffSettings, baseRequiresImage)
            return fallback.historyHandoff {
                host.replaceResponsesWindow(
                    frontier = handoffFrontier,
                    settings = handoffSettings,
                    config = binding.config,
                    protocol = binding.protocol,
                    prefix = renderedPrefix,
                    tools = toolSpecs,
                    limit = binding.threshold,
                    cause = handoffCause,
                    automatic = trigger == CompactionTrigger.Auto,
                    writes = fallback.handoffWrites,
                    capacity = binding.effectiveWindow,
                    beforeCommit = { writeRequiresImage ->
                        revalidate(handoffSettings, baseRequiresImage || writeRequiresImage)
                    },
                    allowImages = binding.supportsImage,
                    allowSuffixOpaque = allowSuffixOpaque,
                    privateBindingGeneration = null,
                    writeNewFormat = writeNewFormat,
                    onRefused = onRefused,
                )
            }
        }
        if (fallback.usingHistoryHandoff) return handoff(cause, originalRequiresImage)
        return when (binding.compactionMode) {
            ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${binding.providerId}'.")
            is ResponsesCompactionMode.LocalSummary -> handoff(cause, originalRequiresImage)
            ResponsesCompactionMode.RemoteV2 -> {
                check(binding.protocol.policy.nativeCompaction) {
                    "DeepSeek does not support native compaction."
                }
                val split = if (evidence.ambiguous) null else runCatching { evidence.split() }.getOrNull()
                val canUseRemoteV2 = split != null &&
                    evidence.windowState == null &&
                    split.active.isEmpty() &&
                    split.groups.isEmpty() &&
                    evidence.work.none { it.item is UnknownWork }
                if (!canUseRemoteV2) {
                    return handoff(
                        if (evidence.ambiguous) HandoffCause.Unreadable else cause,
                        originalRequiresImage,
                    )
                }
                val rawPrefix = evidence.prefix(split!!)
                val nonLegacy = if (writeNewFormat) emptySet() else {
                    rawPrefix.retainedItems.indices.filterTo(mutableSetOf()) { index ->
                        !rawPrefix.retainedItems[index].isLegacyCompactionLeaf()
                    }
                }
                val retained = rawPrefix.excluding(nonLegacy).retainedItems
                val remoteEvidence = evidence.copy(
                    history = evidence.history.filterNot { it is IndexEvent.NoSteer.ProgressNote },
                    work = evidence.work.filterNot { it.item is IndexEvent.NoSteer.ProgressNote },
                    groups = emptyList(),
                )
                val compactRequiresImage = originalRequiresImage || remoteEvidence.containsImageInput()
                if (compactRequiresImage && !originalRequiresImage) {
                    revalidate(settings, true)
                }
                val replay = ResponsesWindow(
                    settings = settings,
                    config = binding.config,
                    protocol = binding.protocol,
                    prefix = renderedPrefix,
                    tools = toolSpecs,
                    agent = storage.agentId,
                    epoch = frontier.revertClock.value,
                    checkpointPosition = modelWindow.checkpoint?.position,
                    privateInvalidThrough = settings.privateInvalidThrough,
                    writeNewFormat = writeNewFormat,
                    allowSuffixOpaque = allowSuffixOpaque,
                    privateBindingGeneration = null,
                )
                val projectedInput = try {
                    replay.project(remoteEvidence).input
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0) throw failure
                    return handoff(HandoffCause.Unreadable, compactRequiresImage)
                }
                val remoteRequestRequiresImage = compactRequiresImage || projectedInput.containsImageResponseInput()
                if (remoteRequestRequiresImage && !compactRequiresImage) {
                    revalidate(settings, true)
                }
                val remoteWindowCommits = buildList<AgentCommit> {
                    if (projectedInput.any { it is ResponseItem.Compaction }) {
                        add(CompactionPoint.Native(encryptedContent = "sent"))
                    }
                    if (projectedInput.any { it is ResponseItem.Reasoning && !it.encryptedContent.isNullOrBlank() }) {
                        add(StableReasoning(ResponseItem.Reasoning(encryptedContent = "sent")))
                    }
                }
                val frozenThrough = if (headIndex > 0L) {
                    storage.getLastCommitsIn(
                        headIndex..headIndex,
                        limit = 1,
                        expectedRevertClock = frontier.revertClock,
                    ).lastOrNull()?.position
                } else {
                    null
                }
                val metadata = settings.toResponsesMetadata(
                    requestKind = CodexResponsesRequestKind.Compaction(CompactionTurnMetadata(
                        trigger, reason, CompactionImplementation.ResponsesCompactionV2, phase, CompactionStrategy.Memento,
                    )),
                    fallbackThreadId = storage.fallbackThreadId(settings),
                ).copy(threadSource = "user", turnTrigger = "user")
                val request = settings.toResponsesApiRequest(
                    binding.config,
                    projectedInput + ResponseItem.CompactionTrigger,
                    metadata.toCodexClientMetadata(),
                    toolSpecs,
                    previousResponseId = null,
                )
                val purpose = when {
                    trigger == CompactionTrigger.Manual -> RemoteCompactionPurpose.Manual
                    cause == HandoffCause.Rejected -> RemoteCompactionPurpose.AutoForced
                    else -> RemoteCompactionPurpose.AutoSoft
                }
                host.commitRemoteResponsesWindow(
                    frontier = frontier,
                    settings = settings,
                    headIndex = headIndex,
                    purpose = purpose,
                    window = remoteWindowCommits,
                    allowCipherRecovery = writeNewFormat && allowEncryptedCompactionSelfHeal,
                    compact = {
                        val result = client.createRemoteCompactionV2Response(
                            request,
                            binding.target,
                            purpose,
                            beforeSend = { revalidate(settings, remoteRequestRequiresImage) },
                        )
                        CompactionPoint.Native(result.compactionOutput.id, result.compactionOutput.encryptedContent, retained)
                    },
                    recoverCipher = { invalidThrough ->
                        check(writeNewFormat) {
                            "Cannot persist privateInvalidThrough while writeNewFormat is disabled."
                        }
                        onHealedEncryptedCompaction()
                        val (nextFrontier, nextSettingsEntry) = persistPrivateInvalidThrough(
                            host = host,
                            initialFrontier = frontier,
                            initialSettingsEntry = settingsEntry,
                            initialSettings = settings,
                            targetThrough = invalidThrough,
                        )
                        onSettingsUpdated(nextFrontier, nextSettingsEntry)
                        handoff(
                            HandoffCause.Cipher,
                            remoteRequestRequiresImage,
                            handoffFrontier = nextFrontier,
                            handoffSettings = nextSettingsEntry.commit as KodexAgentSettings,
                        )
                    },
                    beforeCommit = { writeRequiresImage ->
                        revalidate(settings, remoteRequestRequiresImage || writeRequiresImage)
                    },
                    blocksCompaction = sampling.blocksCompaction,
                    through = frozenThrough,
                    onRefused = onRefused,
                )
            }
        }
    }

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

private data class ResponsesTurnUsageCommit(
    val commitIndex: Long,
    val revertClock: Long,
    val instructions: String,
)

private data class EstimatedContextUsage(
    val totalTokens: Long,
    val baselineCommitIndex: Long,
)

/** The selected baseline already passed binding verification within the frozen window before this anchor check. */
private fun EstimatedContextUsage.matchesRemoteUsage(
    confirmed: ResponsesTurnUsageCommit?,
    revertClock: Long,
    instructions: String,
): Boolean = confirmed != null &&
    confirmed.commitIndex == baselineCommitIndex &&
    confirmed.revertClock == revertClock &&
    confirmed.instructions == instructions

private fun ModelWindow.allowsSuffixOpaque(
    settingsEntry: IndexedAgentCommit,
    settings: KodexAgentSettings,
    binding: ResponsesBinding,
    invalidThrough: HistoryPosition?,
): Boolean {
    val targetConfig = binding.config
    if (!binding.protocol.policy.nativeCompaction || targetConfig !is LlmConfig.Codex) return false
    val checkpointPos = checkpoint?.position
    var active: KodexAgentSettings? = if (checkpointPos != null && settingsEntry.position <= checkpointPos) {
        settings
    } else {
        null
    }
    fun matchesCurrent(snapshot: KodexAgentSettings?): Boolean {
        if (snapshot == null || snapshot.cwd != settings.cwd) return false
        val runner = snapshot.runner as? AgentRunnerSettings.Responses ?: return false
        return when (val recorded = runner.providerConfig) {
            is Recorded.Current -> {
                val value = recorded.value
                value is LlmConfig.Codex &&
                    value.providerId == targetConfig.providerId &&
                    value.model == targetConfig.model
            }
            is Recorded.Legacy ->
                snapshot == settings &&
                    recorded.value.providerId == targetConfig.providerId &&
                    recorded.value.model == targetConfig.model
        }
    }
    for (row in suffix) {
        val commit = row.commit
        if (commit is KodexAgentSettings) {
            active = commit
            continue
        }
        if (commit is StableReasoning &&
            !commit.item.encryptedContent.isNullOrBlank() &&
            (invalidThrough == null || row.position > invalidThrough) &&
            !matchesCurrent(active)
        ) {
            return false
        }
    }
    return true
}

/**
 * Estimates active context tokens strictly from the already-frozen [ModelWindow] snapshot,
 * starting from the last authoritative usage baseline after the checkpoint and adding
 * locally estimated tokens for state commits appended strictly after that baseline.
 */
private fun ModelWindow.estimatedContextTokens(
    frontier: MainTrackFrontier,
    headIndex: Long,
    settingsEntry: IndexedAgentCommit,
    settings: KodexAgentSettings,
    binding: ResponsesBinding,
    agentId: AgentId?,
): EstimatedContextUsage? {
    if (headIndex == 0L || suffix.isEmpty()) return null
    val metas = suffix.filter { it.commit is LlmRequestMeta }
    if (metas.isEmpty()) return null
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

    val resolved = consumeReversed(metas) ?: pending ?: return null
    val bindingMatches = if (resolved.commitIndex in settingsEntry.commitIndex..headIndex) {
        true
    } else {
        val active = suffix.lastOrNull {
            it.commit is KodexAgentSettings && it.commitIndex <= resolved.commitIndex
        }?.commit as? KodexAgentSettings
        val runner = active?.runner as? AgentRunnerSettings.Responses
        if (active == null || runner == null || active.cwd != settings.cwd) {
            false
        } else {
            when (val recorded = runner.providerConfig) {
                is Recorded.Current -> {
                    val value = recorded.value
                    value::class == binding.config::class &&
                        value.providerId == binding.config.providerId &&
                        value.model == binding.config.model
                }
                is Recorded.Legacy ->
                    active == settings &&
                        recorded.value.providerId == binding.config.providerId &&
                        recorded.value.model == binding.config.model
            }
        }
    }
    if (!bindingMatches) return null
    val base = (resolved.commit as LlmRequestMeta).totalTokens ?: return null
    val deltaCommits = suffix.filter {
        it.commitIndex > resolved.commitIndex &&
            (it.commit.commitType in CommitType.IndexCommitTypes || it.commit.commitType in CommitType.WorkCommitTypes)
    }.map { it.commit }
    val deltaTokens = if (deltaCommits.isEmpty()) {
        0L
    } else {
        estimateResponsesSuffixTokens(deltaCommits, binding.protocol, agentId, frontier.revertClock.value)
    }
    val total = if (deltaTokens > Long.MAX_VALUE - base) Long.MAX_VALUE else base + deltaTokens
    return EstimatedContextUsage(total, resolved.commitIndex)
}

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
        config: LlmConfig.Responses,
        summary: ResponsesRequestDiagnostics,
    ): TokenCountDiagnostics = TokenCountDiagnostics(
        turnId = settings.turnId,
        windowId = windowId,
        requestedModel = config.model.value,
        requestedReasoningEffort = config.effort.wireName,
        requestedServiceTier = (config as? LlmConfig.Codex)?.tier?.requestValue,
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
    var candidate: Pair<Int, Boolean>? = null
    val policy = protocol.policy
    for ((index, raw) in items.withIndex()) {
        val item = policy.output(raw, index, tools)
        when (item) {
            is ResponseItem.Message -> when (item.role) {
                MessageRole.User -> {
                    commits += StableUserMessage(item.content)
                    candidate = null
                }
                MessageRole.Developer -> error("Unexpected developer output")
                MessageRole.Assistant -> {
                    commits += AssistantMessage.Commentary(item.content, item.id)
                    val hasContent = item.content.any { part ->
                        when (part) {
                            is ContentItem.InputText -> part.text.isNotBlank()
                            is ContentItem.OutputText -> part.text.isNotBlank()
                            is ContentItem.InputImage -> part.imageUrl.isNotBlank()
                        }
                    }
                    val explicitFinal = when (item.phase) {
                        null -> false
                        MessagePhase.FinalAnswer -> true
                        MessagePhase.Commentary -> null
                    }
                    candidate = if (hasContent && explicitFinal != null) commits.lastIndex to explicitFinal else null
                }
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            }
            is ResponseItem.AgentMessage -> error("Unexpected agent message output")
            is ResponseItem.Reasoning -> {
                commits += StableReasoning(item)
                val isOpaque = !item.encryptedContent.isNullOrBlank() &&
                    item.summary.isEmpty() &&
                    item.content.isNullOrEmpty()
                if (!isOpaque && candidate?.second != true) {
                    candidate = null
                }
            }
            is ResponseItem.WebSearchCall -> {
                commits += StableWebSearchCall(item)
                candidate = null
            }
            is ResponseItem.ImageGenerationCall -> {
                commits += StableImageGenerationCall(item)
                candidate = null
            }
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
                candidate = null
            }
            else -> error("Unexpected Responses output item: ${item::class.simpleName}.")
        }
    }
    check(search == null) { "Server tool-search call completed without an output." }
    if (endsTurn && pending.isEmpty()) {
        val finalIndex = candidate?.first
        if (finalIndex != null) {
            val message = commits[finalIndex] as AssistantMessage
            commits[finalIndex] = AssistantMessage.Final(message.content, message.id, MessagePhase.FinalAnswer)
        }
        if (commits.lastOrNull() !is AssistantMessage.Final) {
            // The provider closed the turn without a trailing final assistant item. Preserve the real
            // output ordering and finish the same batch without fabricating assistant content.
            commits += Completed.Success
        }
    }
    return commits to pending
}
