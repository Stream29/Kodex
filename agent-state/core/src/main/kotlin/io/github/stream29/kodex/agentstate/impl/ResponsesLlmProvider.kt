package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySource
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.switchHandoffAt
import io.github.stream29.kodex.agentstorage.contract.ext.unclippedWindowAt
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstate.tool.toPendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.ResponsesRequestTrace
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.random.Random
import kotlin.uuid.Uuid

/** Responses protocol operations over a fenced turn. The runtime owns the client and turn lease. */
public class ResponsesLlmProvider(
    private val client: OpenAiClient,
    private val toolSpecs: List<ToolSpec> = emptyList(),
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    private val prefixSource: AgentContextPrefixSource? = null,
    private val clock: Clock = Clock.System,
    private val storeResponses: Boolean = false,
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
    private val defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
) : AgentLlmProvider {
    private val deliveredPrefixLock = Any()
    private val deliveredPrefixByResponseId = LinkedHashMap<String, List<ResponseItem.HistoryItem>>()

    override fun openTurnSession(): AgentLlmTurnSession = ResponsesTurnSession(client)

    private val switchSelector = ResponsesSwitchCodec(
        providerResolver = providerResolver,
        contextBudgetTokens = contextBudgetTokens,
        client = client,
        tools = toolSpecs,
        storeResponses = storeResponses,
        defaultProtocol = defaultProtocol,
        prefix = { settings -> prefixSource?.let { projectPrefix(it, settings) }.orEmpty() },
        deliveredPrefix = ::deliveredPrefixFor,
    )
    override val switchCodec: SwitchCodec get() = switchSelector

    private fun deliveredPrefixFor(responseId: String): List<ResponseItem.HistoryItem>? =
        synchronized(deliveredPrefixLock) { deliveredPrefixByResponseId[responseId] }

    private fun recordDeliveredPrefix(responseId: String, renderedPrefix: List<ResponseItem.HistoryItem>) {
        synchronized(deliveredPrefixLock) {
            deliveredPrefixByResponseId.remove(responseId)
            deliveredPrefixByResponseId[responseId] = renderedPrefix
            if (deliveredPrefixByResponseId.size > MAX_TRACKED_RESPONSE_PREFIXES) {
                val oldest = deliveredPrefixByResponseId.keys.firstOrNull()
                if (oldest != null) deliveredPrefixByResponseId.remove(oldest)
            }
        }
    }

    private suspend fun projectPrefix(
        source: AgentContextPrefixSource,
        settings: KodexAgentSettings,
    ): List<ResponseItem.HistoryItem> = source.resolve(settings, includeWorkspaceDocs = true).render()

    private enum class PreemptionWinner {
        Preempted,
        Committing,
    }

    private class PreemptedCancellation : CancellationException("Responses sampling preempted.")

    override suspend fun requestLlm(
        host: ProviderHost,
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
                    turn = turn,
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
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        isPreempted: () -> Boolean,
        tryWinCommit: () -> Boolean,
        runPreemptable: suspend (suspend () -> Any?) -> Any?,
    ): RequestFinish {
        val storage = host.storage
        val turnSession = (host.turnSession { openTurnSession() } as? ResponsesTurnSession)
            ?.takeIf { it.isOwnedBy(client) }
        var frontier = host.captureFrontier()
        var settings = storage.responsesSettings(frontier)
        var runner = settings.responsesRunner()
        var retries = 0
        var compacted = false
        var localHealedEncryptedCompaction = false
        var recoveredMissingWsContinuation = false
        var everAttempted = false
        val providerId = runner.providerConfig.providerId
        val startedAt = clock.now().toString()
        val trace = ResponsesRequestTrace(providerId)
        val logicalId = java.util.UUID.randomUUID().toString()
        var submitted = false
        var exitFailure: Throwable? = null

        fun observations(outcome: String, reason: String? = null): ResponsesRequestDiagnostics? =
            runCatching {
                val attempts = trace.snapshot()
                if (attempts.isEmpty()) return@runCatching null
                ResponsesRequestDiagnostics(
                    logicalId, providerId, startedAt, trace.durationNs(), outcome, attempts, reason,
                )
            }.getOrNull()

        fun standalone(summary: ResponsesRequestDiagnostics): StableResponsesObservation =
            StableResponsesObservation(TokenCountDiagnostics(
                turnId = settings.turnId, windowId = settings.windowId,
                requestedModel = runner.providerConfig.model.value, responses = summary,
            ))

        fun hasHealedEncryptedCompaction(): Boolean =
            turnSession?.hasHealedEncryptedCompaction() ?: localHealedEncryptedCompaction

        fun markHealedEncryptedCompaction() {
            localHealedEncryptedCompaction = true
            turnSession?.markHealedEncryptedCompaction()
        }

        fun preemptedFinish(): RequestFinish =
            if (everAttempted) RequestFinish.Continue else RequestFinish.Deferred

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        try {
            while (true) {
                if (isPreempted()) return preemptedFinish()
                trace.preparingRequest()
                val target = resolveTarget(runner.providerConfig.providerId)
                val protocol = target.protocol
                val canContinue = protocol.supportsContinuation
                val store = storeResponses && canContinue
                val view = storage.switchHandoffAt(frontier.mainTrackIndex, frontier.revertClock)
                val handoff = view?.takeUnless { it.accepted }
                if (handoff != null) retries = maxOf(retries, MAX_RETRIES - handoff.retriesRemaining)
                val usageStart = view?.through?.index?.plus(1) ?: 0
                val knownUsage = if (handoff == null) storage.usageAt(frontier, runner.providerConfig, usageStart) else null
                val limit = target.executionBudget(runner.providerConfig, settings.autoCompactionTokenLimit, contextBudgetTokens)
                val canAutoCompact = handoff == null && !compacted && target.compactionMode != ResponsesCompactionMode.Disabled
                val renderedPrefix = projectPrefix(prefix, settings)
                val headIndex = storage.contentHeadAt(frontier)
                // Sampling only: a stored upstream response may retain this input in its response chain.
                val resume = if (turn.resumeReason == ResumeReason.SubagentCompletionRequired && turn.beforeInputsIndex == null) {
                    listOf(ResponseItem.Message(
                        role = MessageRole.User,
                        content = listOf(ContentItem.InputText(renderSubagentCompletionRequiredPrompt(
                            waitingAction = "`await_event`",
                            allowUserInput = settings.requestUserInputMode == RequestUserInputMode.AskUser,
                        ))),
                    ))
                } else emptyList()
                fun ResponsesRequestInput.forSampling(): ResponsesRequestInput =
                    if (resume.isEmpty()) this else copy(input = input + resume)
                var full: ResponsesRequestInput? = null
                suspend fun fullRequest(): ResponsesRequestInput = full ?: projectResponsesRequestInput(
                    settings, { storage.activeMessageWindowAt(headIndex, frontier.revertClock) }, null,
                    false, renderedPrefix, toolSpecs, protocol,
                ).forSampling().also { full = it }
                val effectiveUsage = if (limit != null && canAutoCompact) {
                    storage.estimatedContextTokensAt(frontier, headIndex, runner.providerConfig, protocol, usageStart)
                        ?: fullRequest().cost(protocol)
                } else {
                    knownUsage
                }
                val overBudget = effectiveUsage != null && limit != null && effectiveUsage >= limit
                suspend fun autoCompact(phase: CompactionPhase, rejectedCost: Long? = null) {
                    host.resetTurnSession()
                    val index = compactAt(
                        host, frontier, settings, target,
                        CompactionTrigger.Auto, CompactionReason.ContextLimit, phase,
                        allowEncryptedCompactionSelfHeal = !hasHealedEncryptedCompaction(),
                        onHealedEncryptedCompaction = ::markHealedEncryptedCompaction,
                        validateCheckpoint = { checkpoint ->
                            if (rejectedCost != null) {
                                val after = projectResponsesRequestInput(
                                    settings, { listOf(checkpoint) }, null, false, renderedPrefix, toolSpecs, protocol,
                                ).forSampling().cost(protocol)
                                check(after < rejectedCost) {
                                    "Compaction did not reduce the projected context ($rejectedCost -> $after tokens)."
                                }
                            }
                        },
                        runRemote = { remoteCall -> preemptable(remoteCall) },
                    )
                    frontier = frontier.copy(mainTrackIndex = index)
                    settings = storage.responsesSettings(frontier)
                    runner = settings.responsesRunner()
                    compacted = true
                }
                if (overBudget && canAutoCompact && storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
                    autoCompact(if (turn.beforeInputsIndex != null) CompactionPhase.PreTurn else CompactionPhase.MidTurn)
                    continue
                }

                // Compare logical context, not just the suffix sent with a stored response ID.
                val switchCost = handoff?.let {
                    if (it.selecting) checkNotNull(it.rejectedTokens) else fullRequest().cost(protocol)
                }
                suspend fun recover(failure: ResponsesAttemptFailure?) {
                    val progress = checkNotNull(handoff)
                    val cutoff = checkNotNull(progress.through)
                    val expected = frontier
                    var replayThrough = headIndex
                    val clock = expected.revertClock
                    val settingsAtSwitch = storage.responsesSettings(expected.copy(mainTrackIndex = cutoff.index))
                    check(settingsAtSwitch.runner.providerConfig == settings.runner.providerConfig &&
                        settingsAtSwitch.cwd == settings.cwd) { "Switch recovery target changed." }
                    val original = storage.unclippedWindowAt(cutoff.index, clock)
                    val added = storage.getCommitsIn(cutoff.index..headIndex, AgentCommitType.CleanEventTypes, clock)
                        .filter { it.position > cutoff && it.commit !is CompactionCheckpoint }.map { it.commit }
                    val source = SwitchReplaySource(storage, cutoff.index, clock) {
                        val actual = host.captureFrontier()
                        if (actual != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
                        if (isPreempted() || host.hasValidPreemptingControl()) throw PreemptedCancellation()
                    }
                    val reason = failure?.let { openAiFailureSummary(it) } ?: progress.reason.takeIf { progress.selecting }
                        ?: "Local context budget $limit exceeded"
                    val frozen = progress.copy(retriesRemaining = MAX_RETRIES - retries)
                    val rejected = failure != null || progress.upstreamRejected
                    val rejectedCost = checkNotNull(switchCost)
                    var selecting = frozen.copy(
                        rejectedTokens = rejectedCost, reason = reason, selecting = true, upstreamRejected = rejected,
                    )
                    suspend fun persistProgress() {
                        val index = host.commit(frontier, listOf(selecting), replayThrough = replayThrough)
                        frontier = frontier.copy(mainTrackIndex = index)
                        replayThrough = index
                    }
                    // A restart during selection must not resend the explicitly rejected view.
                    if (failure != null) persistProgress()
                    val recovery = SwitchRecovery(
                        frozen, added, resume, renderedPrefix, rejectedCost, rejected, reason,
                    ) {
                        // A crash after dispatch must not issue another summary for this handoff.
                        selecting = selecting.copy(compressionUsed = true)
                        persistProgress()
                    }
                    val choice = preemptable {
                        switchSelector.select(
                            SwitchReplayInput(original.map { it.commit }, persisted = original, source = source),
                            settings, runner.providerConfig.providerId, target, recovery,
                        )
                    }
                    val plan = when (choice) {
                        is SwitchReplaySelection -> choice
                        is SwitchReplayRejection -> throw IllegalStateException(choice.detail, failure)
                    }
                    source.requireCurrent()
                    plan.verifyTarget()
                    val marker = checkNotNull(plan.handoff)
                    val updates = buildList<AgentCommit> {
                        if (rejected) add(StableRetry(retries + 1, reason))
                        plan.checkpoint?.let {
                            add(it)
                            add(settings.nextContextWindow())
                            add(LlmRequestMeta.Compaction(0))
                        }
                        if (progress.mode == SwitchMode.Continue) add(StableContinuationInvalid("switch_llm"))
                        add(marker)
                    }
                    host.resetTurnSession()
                    val index = host.commit(frontier, updates, replayThrough = replayThrough)
                    frontier = frontier.copy(mainTrackIndex = index)
                    settings = storage.responsesSettings(frontier)
                    runner = settings.responsesRunner()
                    retries = MAX_RETRIES - marker.retriesRemaining
                }
                if (handoff?.selecting == true || (switchCost != null && limit != null && switchCost > limit)) {
                    recover(null)
                    continue
                }
                val result = try {
                    val rawCursor = if (canContinue) storage.replayCursor(frontier, headIndex, settings, store) else null
                    val previousResponseId = rawCursor?.cursor?.previousResponseId?.takeIf { it.isNotBlank() }
                    val prefixChanged = previousResponseId != null &&
                        deliveredPrefixFor(previousResponseId)?.let { it != renderedPrefix } == true
                    val cursor = if (prefixChanged) {
                        rawCursor.cursor.turnState?.takeIf { it.isNotBlank() }?.let {
                            rawCursor.copy(cursor = rawCursor.cursor.copy(previousResponseId = null))
                        }
                    } else {
                        rawCursor
                    }
                    val request = if (store && !cursor?.cursor?.previousResponseId.isNullOrBlank()) {
                        projectResponsesRequestInput(
                            settings, { storage.activeMessageWindowAt(headIndex, frontier.revertClock) },
                            cursor, true, renderedPrefix, toolSpecs, protocol,
                        ).forSampling()
                    } else fullRequest()
                    preemptable { withContext(trace) {
                        sample(
                            host = host,
                            frontier = frontier,
                            settings = settings,
                            runner = runner,
                            executionTarget = target,
                            cursor = cursor?.cursor,
                            request = request,
                            turnSession = turnSession.takeIf { canContinue },
                            beforeCreateResponse = {
                                host.requireActiveTurn()
                                currentCoroutineContext().ensureActive()
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    throw PreemptedCancellation()
                                }
                                everAttempted = true
                            },
                        )
                    } }
                } catch (failure: ResponsesAttemptFailure) {
                    if (handoff != null) {
                        if (failure.emittedVisibleOutput || failure.diagnostic == null ||
                            failure.exception is OpenAiWebSocketUnknownOutcomeException ||
                            failure.exception is OpenAiResponseStreamIncompleteException ||
                            failure.diagnostic.termination == OpenAiFailureTermination.TransportError ||
                            failure.diagnostic.termination == OpenAiFailureTermination.MissingTerminal
                        ) throw failure.exception ?: failure
                        if (failure.diagnostic.reason == OpenAiFailureReason.ContextLengthExceeded) {
                            recover(failure)
                            continue
                        }
                    }
                    val quotaExhausted = failure.diagnostic?.reason == OpenAiFailureReason.InsufficientQuota ||
                        failure.diagnostic?.reason == OpenAiFailureReason.SpendLimitExceeded
                    if (!quotaExhausted &&
                        failure.usedWebSocketContinuation &&
                        !failure.emittedVisibleOutput &&
                        !recoveredMissingWsContinuation &&
                        retries < MAX_RETRIES &&
                        failure.diagnostic.isMissingContinuation()
                    ) {
                        // Missing in-memory WS continuation: clear baseline and replay full once while keeping healthy socket.
                        recoveredMissingWsContinuation = true
                        retries += 1
                        turnSession?.clearBaseline()
                        continue
                    }
                    if (!quotaExhausted &&
                        !failure.usedWebSocketContinuation &&
                        failure.usedContinuation &&
                        failure.diagnostic.isMissingContinuation()
                    ) {
                        // A stale handle needs a full replay, not a transient retry.
                        host.append(listOf(StableContinuationInvalid("previous_response_not_found")))
                        frontier = host.captureFrontier()
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        continue
                    }
                    if (handoff == null && !quotaExhausted &&
                        !hasHealedEncryptedCompaction() &&
                        failure.diagnostic.isInvalidEncryptedContent() &&
                        storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact &&
                        storage.activeWindowHasEncryptedCompaction(frontier)
                    ) {
                        // Self-heal undecryptable native compaction checkpoints by rebuilding a plaintext summary once per turn.
                        markHealedEncryptedCompaction()
                        host.resetTurnSession()
                        val index = healEncryptedCompactionAt(host, frontier, settings, target) { remoteCall ->
                            preemptable(remoteCall)
                        }
                        frontier = frontier.copy(mainTrackIndex = index)
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        continue
                    }
                    val compactThenRetry = canAutoCompact && !failure.emittedVisibleOutput &&
                        failure.exception !is OpenAiWebSocketUnknownOutcomeException &&
                        failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded &&
                        storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact
                    val shouldRetry = !quotaExhausted && (compactThenRetry || failure.retryable)
                    if (shouldRetry && retries < MAX_RETRIES) {
                        host.append(listOfNotNull(
                            StableRetry(++retries, failure.message),
                            handoff?.copy(retriesRemaining = MAX_RETRIES - retries),
                        ))
                        frontier = host.captureFrontier()
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        if (compactThenRetry) {
                            try {
                                autoCompact(CompactionPhase.MidTurn, fullRequest().cost(protocol))
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (compaction: Exception) {
                                if (compaction.isProviderWriteOwnershipLost()) throw compaction
                                throw ResponsesAttemptFailure(
                                    diagnostic = failure.diagnostic, usedContinuation = failure.usedContinuation,
                                    exception = compaction, retryCount = retries,
                                ).also { it.addSuppressed(failure) }
                            }
                        }
                        else preemptable { retryDelay(responsesRetryDelayMillis(retries, failure.retryAfter, clock)) }
                        continue
                    }
                    throw when {
                        shouldRetry -> ResponsesRetriesExhausted(retries, failure)
                        failure.exception is OpenAiModerationBlockedException ||
                            failure.exception is OpenAiResponseStreamIncompleteException ||
                            failure.exception is OpenAiWebSocketUnknownOutcomeException -> failure.exception
                        else -> failure
                    }
                }
                if (isPreempted() || host.hasValidPreemptingControl()) {
                    result.stagedCandidate?.let { turnSession?.finishWithoutBaseline(it.requestToken) }
                    return preemptedFinish()
                }
                // Serialize preemption win vs closed-batch commit win on the single request gate.
                if (!tryWinCommit()) {
                    result.stagedCandidate?.let { turnSession?.finishWithoutBaseline(it.requestToken) }
                    currentCoroutineContext().ensureActive()
                    return preemptedFinish()
                }
                // Publish the closed call set, model output, cursor and observations in one fenced batch.
                // A failed attempt therefore cannot hand off a partial call set or duplicate history on replay.
                val (hasPendingTools, commits, committedIndex) = try {
                    val (stableCommits, drafts) = responseCommits(result.items, protocol, toolSpecs)
                    val summary = observations("Success")
                    val meta = result.requestMeta(settings, runner, knownUsage, retries, summary)
                    val batch = stableCommits + listOfNotNull(
                        meta,
                        if (meta !is LlmRequestMeta.Response) summary?.let(::standalone) else null,
                        if (canContinue) result.continuation(frontier, settings, runner, store) else null,
                        handoff?.copy(accepted = true),
                    )
                    val pendingDrafts = drafts.takeIf { it.isNotEmpty() }
                    // An interrupted append may already be durable. Never write a second outcome for it.
                    submitted = true
                    val index = if (batch.isNotEmpty() || pendingDrafts != null) {
                        host.append(batch, pendingDrafts = pendingDrafts)
                    } else {
                        host.currentFrontier().mainTrackIndex
                    }
                    Triple(pendingDrafts != null, batch, index)
                } catch (failure: Throwable) {
                    result.stagedCandidate?.let { turnSession?.finishWithoutBaseline(it.requestToken) }
                    throw failure
                }
                result.stagedCandidate?.let { candidate ->
                    val committedAnything = commits.isNotEmpty() || hasPendingTools
                    val commitConfirmed = (!committedAnything && committedIndex >= candidate.expectedFrontier.mainTrackIndex) ||
                        (committedAnything && committedIndex > candidate.expectedFrontier.mainTrackIndex)
                    if (commitConfirmed) {
                        turnSession?.confirmCandidate(candidate.requestToken, candidate)
                    } else {
                        turnSession?.finishWithoutBaseline(candidate.requestToken)
                    }
                }
                if (store && result.response.id.isNotBlank()) {
                    recordDeliveredPrefix(result.response.id, renderedPrefix)
                }
                return if (result.response.endTurn == false || hasPendingTools) {
                    RequestFinish.Continue
                } else {
                    RequestFinish.Finish
                }
            }
        } catch (_: PreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            return preemptedFinish()
        } catch (failure: Throwable) {
            exitFailure = failure
            throw failure
        } finally {
            if (everAttempted && !submitted) {
                val cancelled = exitFailure == null || exitFailure is CancellationException
                val summary = observations(
                    if (cancelled) "Cancelled" else "Failure",
                    exitFailure?.javaClass?.simpleName ?: "Preempted",
                )
                if (summary != null) withContext(NonCancellable) {
                    // A failed diagnostic write (including a lost lease) must not replace the real failure.
                    runCatching { host.recordResponsesObservation(standalone(summary)) }
                }
            }
        }
    }

    private suspend fun sample(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        executionTarget: ProviderExecutionTarget,
        cursor: ContinuationCursor.Responses?,
        request: ResponsesRequestInput,
        turnSession: ResponsesTurnSession?,
        beforeCreateResponse: suspend () -> Unit,
    ): CompletedAttempt = host.withStreamingOutput {
        val sink = this
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, host.storage.fallbackThreadId(settings))
        val target = executionTarget.target
        val protocol = executionTarget.protocol
        val scopeIdentity = ResponsesTurnScopeIdentity(
            endpoint = target.baseUrl.trim().trimEnd('/'),
            providerId = runner.providerConfig.providerId,
            accountId = target.chatGptAccountId?.takeIf(String::isNotBlank),
            protocol = protocol,
            windowId = settings.windowId,
            cwd = settings.cwd,
            revertClock = frontier.revertClock.value,
            turnClock = frontier.turnClock.value,
        )
        val requestToken = turnSession?.beginRequest(scopeIdentity)
        val wsSession = if (!storeResponses) {
            turnSession?.openOrBorrowTransportSession(protocol = protocol, storeResponses = storeResponses)
        } else {
            null
        }
        val storedPreviousResponseId = storeResponses && !cursor?.previousResponseId.isNullOrBlank()
        var lastDispatch: OpenAiResponsesDispatch? = null
        var headers: OpenAiResponseHeaders? = null
        var retryableClientFailure: OpenAiFailureDiagnostic? = null
        var retryAfter: OpenAiRetryAfter? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var terminal: ObservedResponseEvent? = null
        var duplicateTerminal = false
        var emittedVisibleOutput = false

        fun usedPreviousResponseId(): Boolean =
            lastDispatch?.usedPreviousResponseId ?: storedPreviousResponseId

        fun usedWebSocketContinuation(): Boolean =
            lastDispatch?.let { it.transport == OpenAiResponsesTransport.WebSocketV2 && it.usedPreviousResponseId } == true

        try {
            beforeCreateResponse()
            val stream = if (wsSession != null && turnSession != null && requestToken != null) {
                wsSession.createResponse(
                    model = runner.providerConfig.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = storeResponses,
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
                    turnState = cursor?.turnState,
                    onResponseHeaders = {
                        if (it.retryAfter != null) retryAfter = it.retryAfter
                        if (it.failure != null) retryableClientFailure = it.failure else headers = it
                    },
                    target = target,
                    protocol = protocol,
                    selectWireRequest = { wsContext ->
                        turnSession.selectWireRequest(requestToken, scopeIdentity, wsContext)
                    },
                    onDispatch = { dispatch ->
                        lastDispatch = dispatch
                    },
                )
            } else {
                client.createResponse(
                    model = runner.providerConfig.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = storeResponses && protocol.supportsContinuation,
                    previousResponseId = if (storedPreviousResponseId) cursor.previousResponseId else null,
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
                    turnState = cursor?.turnState,
                    onResponseHeaders = {
                        if (it.retryAfter != null) retryAfter = it.retryAfter
                        if (it.failure != null) retryableClientFailure = it.failure else headers = it
                    },
                    target = target,
                )
            }
            stream.collectResponseEvents(
                protocol, isWebSocket = { lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2 },
            ) { observed ->
                val event = observed.event
                event.explicitModerationReason()?.let { reason ->
                    val details = event.toFailureDiagnostic() ?: event.otherModerationDiagnostic()
                    throw OpenAiModerationBlockedException(
                        reason, headers?.httpStatus, headers?.requestId,
                        responseId = details?.responseId,
                        diagnostic = details,
                    )
                }
                val eventDiagnostic = when (event) {
                    is ResponsesStreamEvent.Error -> if (terminal == null) event.toFailureDiagnostic() else null
                    else -> event.toFailureDiagnostic()
                        ?: if (terminal == null) event.otherErrorDiagnosticOrNull() else null
                }
                eventDiagnostic?.let {
                    diagnostic = it.copy(
                        httpStatus = it.httpStatus ?: headers?.httpStatus,
                        requestId = it.requestId ?: headers?.requestId,
                    )
                }
                val mappedEvents = mapper.map(event)
                if (mappedEvents.isNotEmpty()) {
                    emittedVisibleOutput = true
                    for (mapped in mappedEvents) sink.emit(mapped)
                }
                outputEstimate.observe(event)
                when (event) {
                    is ResponsesStreamEvent.OutputItemDone -> {
                        emittedVisibleOutput = true
                    }
                    is ResponsesStreamEvent.Completed -> {
                        if (terminal == null) {
                            terminal = observed
                        } else if (lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) {
                            duplicateTerminal = true
                            turnSession?.reset()
                        }
                    }
                    is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> {
                        if (terminal != null && lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) {
                            duplicateTerminal = true
                            turnSession?.reset()
                        }
                        terminal = observed
                    }
                    is ResponsesStreamEvent.Error -> {
                        if (terminal == null) {
                            terminal = observed
                        } else if (lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) {
                            duplicateTerminal = true
                            turnSession?.reset()
                        }
                    }
                    else -> Unit
                }
            }
        } catch (failure: CancellationException) {
            requestToken?.let { turnSession.finishWithoutBaseline(it) }
            throw failure
        } catch (failure: Exception) {
            if (failure.isProviderWriteOwnershipLost()) {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
                throw failure
            }
            val details = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                ?: retryableClientFailure ?: diagnostic
            val usedWs = usedWebSocketContinuation()
            if (failure is OpenAiWebSocketUnknownOutcomeException ||
                !usedWs ||
                !details.isMissingContinuation()
            ) {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
            }
            throw ResponsesAttemptFailure(
                diagnostic = details,
                usedContinuation = usedPreviousResponseId(),
                exception = failure,
                retryable = failure is OpenAiRetryableStreamException,
                retryAfter = retryAfter,
                usedWebSocketContinuation = usedWs,
                emittedVisibleOutput = emittedVisibleOutput,
            )
        }
        // The client uses this callback for retryable failures after its own HTTP retry budget.
        retryableClientFailure?.let {
            requestToken?.let { token -> turnSession.finishWithoutBaseline(token) }
            throw ResponsesAttemptFailure(
                diagnostic = it,
                usedContinuation = usedPreviousResponseId(),
                retryable = true,
                retryAfter = retryAfter,
                usedWebSocketContinuation = usedWebSocketContinuation(),
                emittedVisibleOutput = emittedVisibleOutput,
            )
        }
        if (duplicateTerminal) {
            requestToken?.let { turnSession.finishWithoutBaseline(it) }
            error("Duplicate or conflicting Responses WebSocket terminal events.")
        }
        val finished = terminal
        when (val event = finished?.event) {
            is ResponsesStreamEvent.Completed -> {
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
                } else {
                    requestToken?.let { turnSession.finishWithoutBaseline(it) }
                    null
                }
                CompletedAttempt(
                    response = event.response,
                    items = history,
                    observed = finished.completion,
                    estimatedTokens = outputEstimate.estimatedTokens(event.response),
                    headers = headers,
                    requestTurnState = cursor?.turnState,
                    windowId = routing.windowId,
                    stagedCandidate = stagedCandidate,
                )
            }
            is ResponsesStreamEvent.Incomplete -> {
                requestToken?.let { turnSession.finishWithoutBaseline(it) }
                throw ResponsesAttemptFailure(
                    diagnostic = diagnostic,
                    usedContinuation = usedPreviousResponseId(),
                    exception = OpenAiResponseStreamIncompleteException(event.response.incompleteDetails),
                    usedWebSocketContinuation = usedWebSocketContinuation(),
                    emittedVisibleOutput = emittedVisibleOutput,
                )
            }
            else -> {
                val usedWs = usedWebSocketContinuation()
                if (!usedWs || !diagnostic.isMissingContinuation()) {
                    requestToken?.let { turnSession.finishWithoutBaseline(it) }
                }
                throw ResponsesAttemptFailure(
                    diagnostic = diagnostic,
                    usedContinuation = usedPreviousResponseId(),
                    retryable = diagnostic == null || diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                        diagnostic?.termination == OpenAiFailureTermination.TransportError,
                    retryAfter = retryAfter,
                    usedWebSocketContinuation = usedWs,
                    emittedVisibleOutput = emittedVisibleOutput,
                )
            }
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val turnSession = (host.turnSession { openTurnSession() } as? ResponsesTurnSession)
            ?.takeIf { it.isOwnedBy(client) }
        host.resetTurnSession()
        val frontier = host.captureFrontier()
        val settings = host.storage.responsesSettings(frontier)
        return observeTurnWork {
            compactAt(
                host = host,
                frontier = frontier,
                settings = settings,
                target = resolveTarget(settings.responsesRunner().providerConfig.providerId),
                trigger = trigger,
                reason = reason,
                phase = phase,
                allowEncryptedCompactionSelfHeal = !(turnSession?.hasHealedEncryptedCompaction() ?: false),
                onHealedEncryptedCompaction = { turnSession?.markHealedEncryptedCompaction() },
            )
        }
    }

    private suspend fun compactAt(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        target: ProviderExecutionTarget,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        allowEncryptedCompactionSelfHeal: Boolean = true,
        onHealedEncryptedCompaction: () -> Unit = {},
        validateCheckpoint: suspend (CompactionCheckpoint) -> Unit = {},
        runRemote: suspend (suspend () -> CompactionCheckpoint) -> CompactionCheckpoint = { it() },
    ): Int {
        val storage = host.storage
        val runner = settings.responsesRunner()
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
            "Cannot compact empty history or history with pending tools."
        }
        val headIndex = storage.contentHeadAt(frontier)
        val retained = storage.buildCompactionRetainedItems(headIndex, frontier.revertClock)
        val checkpoint = runRemote {
            when (val mode = target.compactionMode) {
                ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${runner.providerConfig.providerId}'.")
                is ResponsesCompactionMode.LocalSummary -> {
                    buildPlaintextSummaryCompaction(
                        host, storage, headIndex, frontier, runner, target, retained,
                        summaryModelOverride = mode.summaryModel,
                    )
                }
                ResponsesCompactionMode.RemoteV2 -> {
                    check(target.protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
                        "DeepSeek does not support native compaction."
                    }
                    val window = storage.activeMessageWindowAt(headIndex, frontier.revertClock)
                    val metadata = settings.toResponsesMetadata(
                        requestKind = CodexResponsesRequestKind.Compaction(CompactionTurnMetadata(
                            trigger, reason, CompactionImplementation.ResponsesCompactionV2, phase, CompactionStrategy.Memento,
                        )),
                        fallbackThreadId = storage.fallbackThreadId(settings),
                    ).copy(threadSource = "user", turnTrigger = "user")
                    val request = settings.toResponsesApiRequest(
                        project(window) + ResponseItem.CompactionTrigger, metadata.toCodexClientMetadata(), toolSpecs,
                        previousResponseId = null,
                    )
                    host.requireActiveTurn()
                    try {
                        val result = client.createRemoteCompactionV2Response(request, target.target)
                        StableContextCompaction(result.compactionOutput.id, result.compactionOutput.encryptedContent, retained)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure.isProviderWriteOwnershipLost() ||
                            !allowEncryptedCompactionSelfHeal ||
                            !failure.isInvalidEncryptedContentFailure() ||
                            window.none { it is StableContextCompaction }
                        ) {
                            throw failure
                        }
                        onHealedEncryptedCompaction()
                        buildPlaintextSummaryCompaction(host, storage, headIndex, frontier, runner, target, retained)
                    }
                }
            }
        }
        val resume = phase != CompactionPhase.StandaloneTurn ||
            host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canRequestLlm
        val statefulCheckpoint = when (checkpoint) {
            is StableContextCompaction -> checkpoint.copy(resume = resume)
            is StableSummaryCompaction -> checkpoint.copy(resume = resume)
        }
        validateCheckpoint(statefulCheckpoint)
        val nextSettings = settings.nextContextWindow()
        return host.commit(frontier, listOf(
            statefulCheckpoint, nextSettings, LlmRequestMeta.Compaction(0),
            StableContinuationInvalid(if (checkpoint is StableSummaryCompaction) "compaction_summary" else "compaction"),
        ), replayThrough = headIndex)
    }

    private suspend fun healEncryptedCompactionAt(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        target: ProviderExecutionTarget,
        runRemote: suspend (suspend () -> StableSummaryCompaction) -> StableSummaryCompaction = { it() },
    ): Int {
        val storage = host.storage
        val runner = settings.responsesRunner()
        val headIndex = storage.contentHeadAt(frontier)
        val retained = storage.buildCompactionRetainedItems(headIndex, frontier.revertClock)
        val checkpoint = runRemote {
            buildPlaintextSummaryCompaction(host, storage, headIndex, frontier, runner, target, retained)
        }
        val nextSettings = settings.nextContextWindow()
        return host.commit(frontier, listOf(
            checkpoint, nextSettings, LlmRequestMeta.Compaction(0),
            StableContinuationInvalid("compaction_summary"),
        ))
    }

    private suspend fun buildPlaintextSummaryCompaction(
        host: ProviderHost,
        storage: KodexAgentStorage,
        headIndex: Int,
        frontier: MainTrackFrontier,
        runner: AgentRunnerSettings.Responses,
        target: ProviderExecutionTarget,
        retained: List<CompactionRetainedItem>,
        summaryModelOverride: OpenAiModelId? = (target.compactionMode as? ResponsesCompactionMode.LocalSummary)?.summaryModel,
    ): StableSummaryCompaction {
        val history = readPlaintextCommitsForHandoff(storage, headIndex, frontier.revertClock)
        val model = summaryModelOverride ?: runner.providerConfig.model
        val deepSeek = target.protocol == OpenAiResponsesProtocol.DeepSeekResponses
        val effort = if (deepSeek) {
            val resolved = target
            val row = exactModelOrNull(
                resolved.baseModels ?: resolved.protocol.builtInCatalog, model, resolved.modelOverrides,
            ) ?: throw ProviderUnavailableException(resolved.providerId, "Summary model '$model' is unavailable.")
            row.defaultReasoningLevel?.takeIf { it in row.availableReasoningEfforts(resolved.protocol) }
                ?: throw ProviderUnavailableException(resolved.providerId, "Summary model '$model' has no usable default effort.")
        } else ReasoningEffort.Low
        val input = if (deepSeek) projectDeepSeekHistory(history, model, summary = true)
            else projectPlaintextHistoryForCompaction(history)
        host.requireActiveTurn()
        return StableSummaryCompaction(
            requestLocalCompactionSummary(
                client,
                target.target,
                model, input, effort,
            ),
            retained,
        )
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int {
        val frontier = host.captureFrontier()
        val callId = requireNotNull(completed.callId) { "Completed local tools must carry a call id." }
        val pending = host.storage.pendingAt(frontier).filterIsInstance<PendingToolCall>().singleOrNull { it.callId == callId }
        require(pending != null && pending.matches(completed)) {
            "Completed tool ${completed::class.simpleName} does not match pending call $callId."
        }
        return host.settlePending(pending, completed)
    }

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val frontier = host.captureFrontier()
        var index = frontier.mainTrackIndex
        for (pending in host.storage.pendingAt(frontier)) {
            if (!includeAwaits && pending is PendingAwaitRecord) continue
            index = when (pending) {
                is PendingToolCall -> host.settlePending(pending, pending.toFailedToolEvent(message))
                is PendingServerToolSearch -> host.settlePending(pending, null)
                is PendingAcpToolCall -> host.settlePending(
                    pending, null, trailingCommits = listOf(pending.toFailedStableToolCall(message)),
                )
            }
            onCommitted(index)
        }
        return index
    }

    private fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> =
        ModelHistoryProjection().project(commits)

    private suspend fun resolveTarget(providerId: String): ProviderExecutionTarget =
        providerResolver?.invoke(providerId) ?: throw ProviderUnavailableException(providerId)
}

internal const val MAX_RETRIES = 6

internal fun KodexAgentSettings.nextContextWindow(): KodexAgentSettings = copy(
    windowNumber = windowNumber + 1,
    previousWindowId = windowId,
    windowId = @OptIn(kotlin.uuid.ExperimentalUuidApi::class) Uuid.generateV7().toString(),
)
private const val MAX_RETRY_DELAY_MS = 30_000L
private const val MAX_TRACKED_RESPONSE_PREFIXES = 64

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

private suspend fun ProviderHost.captureFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

private suspend fun KodexAgentStorage.contentHeadAt(frontier: MainTrackFrontier): Int {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private class ResponsesAttemptFailure(
    val diagnostic: OpenAiFailureDiagnostic?,
    val usedContinuation: Boolean,
    val exception: Exception? = null,
    retryable: Boolean = false,
    val retryAfter: OpenAiRetryAfter? = null,
    val usedWebSocketContinuation: Boolean = false,
    val emittedVisibleOutput: Boolean = false,
    private val retryCount: Int? = null,
) : IllegalStateException(exception), OpenAiFailureDiagnosticCarrier {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = retryCount ?: (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    val retryable = if (exception is OpenAiWebSocketUnknownOutcomeException) {
        false
    } else {
        when (diagnostic?.reason) {
            OpenAiFailureReason.ServerError,
            OpenAiFailureReason.ServerOverloaded,
            OpenAiFailureReason.PolicyCapacityUnavailable,
            OpenAiFailureReason.RateLimitExceeded -> true
            null -> diagnostic?.termination == OpenAiFailureTermination.TransportError ||
                diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                retryable ||
                (diagnostic?.httpStatus?.let { it == 408 || it == 429 || it >= 500 } == true)
            else -> false
        }
    }
    override val message: String
        get() = buildString {
            append("Responses request failed")
            (diagnostic?.reason ?: diagnostic?.termination)?.let { append(": $it") }
            diagnostic?.httpStatus?.let { append(" (HTTP $it)") }
            append(".")
            if (diagnostic != null) {
                listOf(
                    "code" to diagnostic.errorCode, "type" to diagnostic.errorType,
                    "message" to diagnostic.errorMessage, "param" to diagnostic.errorParam,
                    "incomplete reason" to diagnostic.incompleteReason, "request ID" to diagnostic.requestId,
                    "response ID" to diagnostic.responseId, "OpenAI request ID" to diagnostic.oaiRequestId,
                    "Cloudflare ray" to diagnostic.cfRay,
                ).forEach { (name, value) ->
                    if (!value.isNullOrBlank()) append(" $name=${escapeOpenAiDiagnosticText(value)};")
                }
            } else if (exception == null) {
                append(" Stream ended without a terminal response event.")
            }
            exception?.let { append(" ${openAiFailureSummary(it)}") }
        }
}

private class ResponsesRetriesExhausted(
    override val retries: Int,
    val lastResponseFailure: ResponsesAttemptFailure,
) : IllegalStateException("Responses retries exhausted after $retries retries. ${lastResponseFailure.message}", lastResponseFailure),
    OpenAiFailureDiagnosticCarrier {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = lastResponseFailure.diagnostic
    override val operationId: Long? get() = lastResponseFailure.operationId
}

private fun ResponsesStreamEvent.otherModerationDiagnostic(): OpenAiFailureDiagnostic? {
    val payload = (this as? ResponsesStreamEvent.Other)?.payload as? JsonObject ?: return null
    val error = payload["error"] as? JsonObject
    fun field(name: String): String? = ((error?.get(name) ?: payload[name]) as? JsonPrimitive)?.contentOrNull
    // Use the client's existing structured diagnostic projection (including credential filtering).
    return ResponsesStreamEvent.Failed(FailedResponse(ResponseError(
        message = field("message"), code = field("code"), type = field("type"),
    ), id = field("response_id"))).toFailureDiagnostic()
}

private fun ResponsesStreamEvent.otherErrorDiagnosticOrNull(): OpenAiFailureDiagnostic? {
    val payload = (this as? ResponsesStreamEvent.Other)?.payload as? JsonObject ?: return null
    if ((payload["type"] as? JsonPrimitive)?.contentOrNull != "error") return null
    return otherModerationDiagnostic()
}

private fun OpenAiFailureDiagnostic?.isMissingContinuation(): Boolean = this != null && (
    listOf(errorCode, errorType).any {
        it in setOf("previous_response_not_found", "invalid_previous_response_id", "response_not_found", "invalid_turn_state")
    } ||
        (errorParam == "previous_response_id" && httpStatus in setOf(400, 404)) ||
        isObservedCodelessInvalidPreviousResponseId()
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

private fun Throwable.isInvalidEncryptedContentFailure(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if ((current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic.isInvalidEncryptedContent()) {
            return true
        }
        current = current.cause?.takeIf { it !== current }
    }
    return false
}

private suspend fun KodexAgentStorage.activeWindowHasEncryptedCompaction(
    frontier: MainTrackFrontier,
): Boolean {
    val headIndex = contentHeadAt(frontier)
    return activeMessageWindowAt(headIndex, frontier.revertClock).any { it is StableContextCompaction }
}

internal fun KodexAgentStorage.fallbackThreadId(settings: KodexAgentSettings): String =
    agentId?.toString() ?: settings.windowId

private fun KodexAgentSettings.responsesRunner(): AgentRunnerSettings.Responses =
    requireNotNull(runner as? AgentRunnerSettings.Responses) { "Responses operations require a Responses runner." }

private suspend fun KodexAgentStorage.responsesSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(getLastCommitsIn(
        0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, 1, frontier.revertClock,
    ).lastOrNull()?.commit as? KodexAgentSettings) { "Responses operations require initialized settings." }

private suspend fun KodexAgentStorage.pendingAt(frontier: MainTrackFrontier): List<PendingRecord> =
    (getLastCommitsIn(
        0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, 1, frontier.revertClock,
    ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()

private suspend fun KodexAgentStorage.hasBindingAt(
    frontier: MainTrackFrontier, index: Int, config: AgentProviderConfig.Responses,
): Boolean {
    val binding = responsesSettings(frontier.copy(mainTrackIndex = index)).runner.providerConfig
    return binding is AgentProviderConfig.Responses && binding.providerId == config.providerId && binding.model == config.model
}

private suspend fun KodexAgentStorage.usageAt(
    frontier: MainTrackFrontier, config: AgentProviderConfig.Responses, from: Int,
): Long? {
    if (from > frontier.mainTrackIndex) return null
    val entry = getLastCommitsIn(
        from..frontier.mainTrackIndex, AgentCommitType.LlmRequestMetaTypes, 1, frontier.revertClock,
    ).lastOrNull() ?: return null
    return if (hasBindingAt(frontier, entry.index, config)) (entry.commit as LlmRequestMeta).totalTokens else null
}

/**
 * Estimates active context tokens for auto-compaction by starting from the last
 * authoritative usage baseline in the current compaction window and adding locally
 * estimated tokens for clean state commits appended strictly after that baseline.
 *
 * Responses completed without provider usage copy `previousTotal`, so walking past
 * non-authoritative response metadata prevents accumulated post-baseline output or
 * tool results from being ignored without mutating persisted `LlmRequestMeta` values.
 */
private suspend fun KodexAgentStorage.estimatedContextTokensAt(
    frontier: MainTrackFrontier,
    headIndex: Int,
    config: AgentProviderConfig.Responses,
    protocol: OpenAiResponsesProtocol,
    usageStart: Int,
): Long? {
    if (headIndex < 0) return null
    val compactionIndex = getLastCommitsIn(
        0..headIndex, AgentCommitType.CompactionCheckpointTypes, 1, frontier.revertClock,
    ).lastOrNull()?.index ?: -1
    val searchStart = maxOf(usageStart, compactionIndex)
    val metas = if (searchStart <= frontier.mainTrackIndex) {
        getCommitsIn(
            searchStart..frontier.mainTrackIndex, AgentCommitType.LlmRequestMetaTypes, frontier.revertClock,
        )
    } else {
        emptyList()
    }
    var baselineIndex = compactionIndex
    var baselineTokens: Long? = null
    for (i in metas.lastIndex downTo 0) {
        val entry = metas[i]
        val meta = entry.commit as LlmRequestMeta
        val isAuthoritative = when (meta) {
            is LlmRequestMeta.Response -> if (meta.usage != null) {
                true
            } else {
                val previousTotal = metas.getOrNull(i - 1)?.let { (it.commit as LlmRequestMeta).totalTokens } ?: 0L
                meta.totalTokens > 0L && meta.totalTokens != previousTotal
            }
            is LlmRequestMeta.Usage -> true
            is LlmRequestMeta.Compaction,
            is LlmRequestMeta.Initialization,
            -> false
        }
        if (isAuthoritative) {
            if (!hasBindingAt(frontier, entry.index, config)) return null
            baselineIndex = entry.index
            baselineTokens = meta.totalTokens
            break
        }
    }
    val base = baselineTokens ?: return null
    val deltaStart = baselineIndex + 1
    val deltaTokens = if (deltaStart <= headIndex) {
        val deltaCommits = getCommitsIn(
            deltaStart..headIndex, AgentCommitType.CleanEventTypes, frontier.revertClock,
        ).map { it.commit }
        estimateResponsesSuffixTokens(deltaCommits, protocol)
    } else {
        0L
    }
    return if (deltaTokens > Long.MAX_VALUE - base) Long.MAX_VALUE else base + deltaTokens
}

private suspend fun KodexAgentStorage.replayCursor(
    frontier: MainTrackFrontier,
    headIndex: Int,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ResponsesReplayCursor? {
    val active = latestActiveContinuation(frontier.revertClock.value, headIndex) ?: return null
    if (active.cursor !is ContinuationCursor.Responses) return null
    val position = getLastCommitsIn(
        0..headIndex, AgentCommitType.ContinuationTypes, 1, frontier.revertClock,
    ).lastOrNull() ?: return null
    val suffix = getCommitsIn(
        position.index..headIndex, AgentCommitType.CleanEventTypes, frontier.revertClock,
    ).filter { it.index > position.index || it.ordinal > position.ordinal }.map { it.commit }
    val continuationTurnId = responsesSettings(frontier.copy(mainTrackIndex = position.index)).turnId
    return resolveResponsesReplayCursor(
        cursor = active.cursor,
        continuationTurnId = continuationTurnId,
        suffix = suffix,
        settings = settings,
        usePreviousResponseId = usePreviousResponseId,
    )
}

private data class CompletedAttempt(
    val response: Response,
    val items: List<ResponseItem.HistoryItem>,
    val observed: ObservedResponseCompletion?,
    val estimatedTokens: Long?,
    val headers: OpenAiResponseHeaders?,
    val requestTurnState: String?,
    val windowId: String,
    val stagedCandidate: ResponsesTurnCandidate? = null,
) {
    fun continuation(
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        storeResponses: Boolean,
    ): AgentCommit? {
        val turnState = (requestTurnState ?: headers?.turnState)?.takeIf { it.isNotBlank() }
        val previousResponseId = response.id.takeIf { storeResponses && it.isNotBlank() }
        if (storeResponses && previousResponseId == null) return StableContinuationInvalid("missing_response_id")
        if (previousResponseId == null && turnState == null) return null
        return StableContinuation(
            ContinuationCursor.Responses(
                providerId = runner.providerConfig.providerId,
                model = runner.providerConfig.model,
                cwd = settings.cwd,
                turnState = turnState,
                previousResponseId = previousResponseId,
            ),
            frontier.revertClock.value,
        )
    }

    fun requestMeta(
        settings: KodexAgentSettings, runner: AgentRunnerSettings.Responses, previousTotal: Long?, retries: Int,
        summary: ResponsesRequestDiagnostics?,
    ): LlmRequestMeta? {
        val total = response.usage?.totalTokens ?: observed?.reportedTotalTokens
        val elapsed = observed?.elapsed?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
        val output = (response.usage?.outputTokens ?: observed?.reportedOutputTokens ?: estimatedTokens)?.takeIf { it >= 0 }
        if (elapsed == null || output == null) return total?.let { LlmRequestMeta.Usage(it) }
        return LlmRequestMeta.Response(
            totalTokens = total ?: previousTotal ?: 0,
            elapsedNanoseconds = elapsed,
            outputTokens = output,
            usage = response.usage,
            retries = retries,
            diagnostics = TokenCountDiagnostics(
                turnId = settings.turnId,
                windowId = windowId,
                requestedModel = runner.providerConfig.model.value,
                requestedReasoningEffort = runner.reasoning.effort.wireName,
                requestedServiceTier = runner.providerConfig.serviceTier.requestValue,
                responseId = response.id,
                requestId = headers?.requestId,
                model = response.model,
                serviceTier = response.serviceTier,
                turnStateSent = requestTurnState != null,
                turnStateReceived = headers?.turnState != null,
                turnStateAdopted = requestTurnState == null && headers?.turnState != null,
                reasoningRemovals = observed.reasoningRemovals?.takeIf { it.isNotEmpty() },
                responses = summary,
            ),
            ttftNanoseconds = observed.ttftNanoseconds,
        )
    }
}

internal fun responseCommits(
    items: List<ResponseItem.HistoryItem>,
    protocol: OpenAiResponsesProtocol,
    tools: List<ToolSpec>,
): Pair<List<AgentCommit>, List<PendingToolDraft>> {
    val commits = mutableListOf<AgentCommit>()
    val pending = mutableListOf<PendingToolDraft>()
    var search: ResponseItem.ServerToolSearchCall? = null
    val deepSeek = protocol == OpenAiResponsesProtocol.DeepSeekResponses
    for ((index, item) in items.withIndex()) {
        if (deepSeek) when (item) {
            is ResponseItem.ToolCall -> {
                item.checkDeepSeekCall(index)
                if (item is ResponseItem.CustomToolCall) {
                    require(tools.any { it is FreeformTool && it.name == item.name }) { "Unadvertised custom tool." }
                }
            }
            is ResponseItem.Reasoning -> Unit
            is ResponseItem.Message -> require(item.role == MessageRole.Assistant) { "Unexpected DeepSeek output role." }
            else -> error("Unsupported DeepSeek output at index $index.")
        }
        when (item) {
            is ResponseItem.Message -> commits += when (item.role) {
                MessageRole.User -> StableUserMessage(item.content)
                MessageRole.Developer -> StableDeveloperMessage(item.content)
                MessageRole.Assistant -> StableAssistantMessage(item.content, item.id, item.phase)
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            }
            is ResponseItem.AgentMessage -> commits += StableAgentMessage(item.author, item.recipient, item.content)
            is ResponseItem.Reasoning -> commits += StableReasoning(item.copy(
                encryptedContent = item.encryptedContent?.takeIf { !deepSeek && it.isNotBlank() },
            ))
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
    return commits to pending
}

private fun PendingToolCall.matches(completed: AgentCommit.CompletedTool): Boolean = when (this) {
    is PendingPlanUpdate -> completed is StablePlanUpdate
    is PendingSpawnTerminal -> completed is StableSpawnTerminal
    is PendingPatch -> completed is StablePatch
    is PendingReadMedia -> completed is StableReadMedia
    is PendingAwait -> completed is StableAwait
    is PendingSpawnTerminalAwait -> completed is StableSpawnTerminal
    is PendingInvalidToolCall -> completed is StableInvalidToolCall
}
