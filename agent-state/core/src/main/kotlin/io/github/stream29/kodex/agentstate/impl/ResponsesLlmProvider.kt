package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstate.tool.toPendingToolEvent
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
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.client.contract.withReadObservations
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
    @Suppress("UNUSED_PARAMETER") environmentNames: () -> Map<String, String> = { emptyMap() },
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    private val prefixSource: AgentContextPrefixSource? = null,
    private val clock: Clock = Clock.System,
    private val storeResponses: Boolean = false,
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
) : AgentLlmProvider {
    private val deliveredPrefixLock = Any()
    private val deliveredPrefixByResponseId = LinkedHashMap<String, List<ResponseItem.HistoryItem>>()

    override val switchCodec: SwitchCodec = ResponsesSwitchCodec(
        providerResolver = providerResolver,
        contextBudgetTokens = contextBudgetTokens,
        storeResponses = storeResponses,
    ) { settings, replay, resolvedCursor ->
        val resolvedPrefix = prefixSource?.let { projectPrefix(it, settings) }.orEmpty()
        val prevId = resolvedCursor?.cursor?.previousResponseId?.takeIf { it.isNotBlank() }
        val prefixChanged = prevId != null && deliveredPrefixFor(prevId)?.let { it != resolvedPrefix } == true
        val effectiveCursor = if (prefixChanged) null else resolvedCursor
        val items = projectResponsesRequestInput(
            settings = settings,
            window = { replay.window },
            incremental = effectiveCursor,
            usePreviousResponseId = storeResponses && !prefixChanged,
            prefix = { resolvedPrefix },
            project = ::project,
        )
        estimateResponsesInputTokens(items, settings.instructions, toolSpecs)
    }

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
        var frontier = host.captureFrontier()
        var settings = storage.responsesSettings(frontier)
        var runner = settings.responsesRunner()
        var retries = 0
        var compacted = false
        var healedEncryptedCompaction = false
        var everAttempted = false

        fun preemptedFinish(): RequestFinish =
            if (everAttempted) RequestFinish.Continue else RequestFinish.Deferred

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        try {
            while (true) {
                if (isPreempted()) return preemptedFinish()
                val target = resolveTarget(runner.providerConfig.providerId)
                val knownUsage = storage.usageAt(frontier)?.totalTokens
                val limit = contextBudgetTokens(runner.providerConfig, settings.autoCompactionTokenLimit)
                val canAutoCompact = !compacted && target?.compactionMode != ResponsesCompactionMode.Disabled
                val effectiveUsage = if (limit != null && canAutoCompact) {
                    storage.estimatedContextTokensAt(frontier, knownUsage, ::project)
                } else {
                    knownUsage
                }
                val overBudget = effectiveUsage != null && limit != null && effectiveUsage >= limit
                suspend fun autoCompact(phase: CompactionPhase) {
                    val index = compactAt(
                        host, frontier, settings, target,
                        CompactionTrigger.Auto, CompactionReason.ContextLimit, phase,
                        allowEncryptedCompactionSelfHeal = !healedEncryptedCompaction,
                        onHealedEncryptedCompaction = { healedEncryptedCompaction = true },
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

                val renderedPrefix = projectPrefix(prefix, settings)
                val result = try {
                    val headIndex = storage.contentHeadAt(frontier)
                    val rawCursor = storage.replayCursor(frontier, headIndex, settings, usePreviousResponseId = storeResponses)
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
                    val history = projectResponsesRequestInput(
                        settings = settings,
                        window = { storage.activeMessageWindowAt(headIndex, frontier.revertClock) },
                        incremental = cursor,
                        usePreviousResponseId = storeResponses && !prefixChanged,
                        prefix = { renderedPrefix },
                        project = ::project,
                    )
                    // Sampling only: a stored upstream response may retain this input in its response chain.
                    val input = if (turn.resumeReason == ResumeReason.SubagentCompletionRequired && turn.beforeInputsIndex == null) {
                        history + ResponseItem.Message(
                            role = MessageRole.User,
                            content = listOf(
                                ContentItem.InputText(
                                    renderSubagentCompletionRequiredPrompt(
                                        waitingAction = "`await_event`",
                                        allowUserInput = settings.requestUserInputMode == RequestUserInputMode.AskUser,
                                    ),
                                ),
                            ),
                        )
                    } else history
                    preemptable {
                        sample(
                            host = host,
                            settings = settings,
                            runner = runner,
                            target = target?.target,
                            cursor = cursor?.cursor,
                            input = input,
                            beforeCreateResponse = {
                                host.requireActiveTurn()
                                currentCoroutineContext().ensureActive()
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    throw PreemptedCancellation()
                                }
                                everAttempted = true
                            },
                        )
                    }
                } catch (failure: ResponsesAttemptFailure) {
                    val quotaExhausted = failure.diagnostic?.reason == OpenAiFailureReason.InsufficientQuota ||
                        failure.diagnostic?.reason == OpenAiFailureReason.SpendLimitExceeded
                    if (!quotaExhausted && failure.usedContinuation && failure.diagnostic.isMissingContinuation()) {
                        // A stale handle needs a full replay, not a transient retry.
                        host.append(listOf(StableContinuationInvalid("previous_response_not_found")))
                        frontier = host.captureFrontier()
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        continue
                    }
                    if (!quotaExhausted &&
                        !healedEncryptedCompaction &&
                        failure.diagnostic.isInvalidEncryptedContent() &&
                        storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact &&
                        storage.activeWindowHasEncryptedCompaction(frontier)
                    ) {
                        // Self-heal undecryptable native compaction checkpoints by rebuilding a plaintext summary once per turn.
                        healedEncryptedCompaction = true
                        val index = healEncryptedCompactionAt(host, frontier, settings, target) { remoteCall ->
                            preemptable(remoteCall)
                        }
                        frontier = frontier.copy(mainTrackIndex = index)
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        continue
                    }
                    val compactThenRetry = canAutoCompact &&
                        failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded &&
                        storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact
                    val shouldRetry = !quotaExhausted && (compactThenRetry || failure.retryable)
                    if (shouldRetry && retries < MAX_RETRIES) {
                        host.append(listOf(StableRetry(++retries, failure.message)))
                        frontier = host.captureFrontier()
                        settings = storage.responsesSettings(frontier)
                        runner = settings.responsesRunner()
                        if (compactThenRetry) autoCompact(CompactionPhase.MidTurn)
                        else preemptable { retryDelay(responsesRetryDelayMillis(retries, failure.retryAfter, clock)) }
                        continue
                    }
                    throw when {
                        shouldRetry -> ResponsesRetriesExhausted(retries, failure)
                        failure.exception is OpenAiModerationBlockedException ||
                            failure.exception is OpenAiResponseStreamIncompleteException -> failure.exception
                        else -> failure
                    }
                }
                if (isPreempted() || host.hasValidPreemptingControl()) return preemptedFinish()
                // Serialize preemption win vs closed-batch commit win on the single request gate.
                if (!tryWinCommit()) {
                    currentCoroutineContext().ensureActive()
                    return preemptedFinish()
                }
                // Publish the closed call set, model output, cursor and observations in one fenced batch.
                // A failed attempt therefore cannot hand off a partial call set or duplicate history on replay.
                val commits = responseCommits(result.items, clock) + listOfNotNull(
                    result.requestMeta(settings, runner, knownUsage, retries),
                    result.continuation(frontier, settings, runner, storeResponses),
                )
                if (commits.isNotEmpty()) host.append(commits)
                if (storeResponses && result.response.id.isNotBlank()) {
                    recordDeliveredPrefix(result.response.id, renderedPrefix)
                }
                return if (result.response.endTurn == false || commits.any { it is UnstableSnapshot }) {
                    RequestFinish.Continue
                } else {
                    RequestFinish.Finish
                }
            }
        } catch (_: PreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            return preemptedFinish()
        }
    }

    private suspend fun sample(
        host: ProviderHost,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        target: ProviderTarget?,
        cursor: ContinuationCursor.Responses?,
        input: List<ResponseItem.HistoryItem>,
        beforeCreateResponse: suspend () -> Unit,
    ): CompletedAttempt = host.withStreamingOutput {
        val sink = this
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val done = sortedMapOf<Long, ResponseItem>()
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, host.storage.fallbackThreadId(settings))
        val usedPreviousResponseId = storeResponses && !cursor?.previousResponseId.isNullOrBlank()
        var headers: OpenAiResponseHeaders? = null
        var retryableClientFailure: OpenAiFailureDiagnostic? = null
        var retryAfter: OpenAiRetryAfter? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var terminal: ObservedResponseEvent? = null
        try {
            beforeCreateResponse()
            client.createResponse(
                model = runner.providerConfig.model,
                input = input,
                instructions = settings.instructions,
                store = storeResponses,
                previousResponseId = if (usedPreviousResponseId) cursor.previousResponseId else null,
                tools = toolSpecs,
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
            ).withReadObservations().collect { observed ->
                val event = observed.event
                event.explicitModerationReason()?.let { reason ->
                    val details = event.toFailureDiagnostic() ?: event.otherModerationDiagnostic()
                    throw OpenAiModerationBlockedException(
                        reason, headers?.httpStatus, headers?.requestId,
                        responseId = details?.responseId,
                        diagnostic = details,
                    )
                }
                val eventDiagnostic = event.toFailureDiagnostic()
                    ?: if (terminal == null) event.otherErrorDiagnosticOrNull() else null
                eventDiagnostic?.let {
                    diagnostic = it.copy(httpStatus = headers?.httpStatus, requestId = headers?.requestId)
                }
                for (mapped in mapper.map(event)) sink.emit(mapped)
                outputEstimate.observe(event)
                when (event) {
                    is ResponsesStreamEvent.OutputItemDone -> done[event.outputIndex] = event.item
                    is ResponsesStreamEvent.Completed -> if (terminal == null) terminal = observed
                    is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> terminal = observed
                    else -> Unit
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (failure.isProviderWriteOwnershipLost()) throw failure
            val details = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                ?: retryableClientFailure ?: diagnostic
            throw ResponsesAttemptFailure(
                details, usedPreviousResponseId, failure, failure is OpenAiRetryableStreamException, retryAfter,
            )
        }
        // The client uses this callback for retryable failures after its own HTTP retry budget.
        retryableClientFailure?.let {
            throw ResponsesAttemptFailure(it, usedPreviousResponseId, retryable = true, retryAfter = retryAfter)
        }
        val finished = terminal
        when (val event = finished?.event) {
            is ResponsesStreamEvent.Completed -> CompletedAttempt(
                response = event.response,
                items = (if (event.response.output.isEmpty()) done.values else event.response.output)
                    .filterIsInstance<ResponseItem.HistoryItem>(),
                observed = finished.completion,
                estimatedTokens = outputEstimate.estimatedTokens(event.response),
                headers = headers,
                requestTurnState = cursor?.turnState,
                windowId = routing.windowId,
            )
            is ResponsesStreamEvent.Incomplete -> throw ResponsesAttemptFailure(
                diagnostic, usedPreviousResponseId, OpenAiResponseStreamIncompleteException(event.response.incompleteDetails),
            )
            else -> throw ResponsesAttemptFailure(
                diagnostic, usedPreviousResponseId,
                retryable = diagnostic == null || diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                    diagnostic?.termination == OpenAiFailureTermination.TransportError,
                retryAfter = retryAfter,
            )
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val frontier = host.captureFrontier()
        val settings = host.storage.responsesSettings(frontier)
        return observeTurnWork {
            compactAt(
                host, frontier, settings, resolveTarget(settings.responsesRunner().providerConfig.providerId),
                trigger, reason, phase,
            )
        }
    }

    private suspend fun compactAt(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        target: ProviderExecutionTarget?,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        allowEncryptedCompactionSelfHeal: Boolean = true,
        onHealedEncryptedCompaction: () -> Unit = {},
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
            when (val mode = target?.compactionMode ?: ResponsesCompactionMode.RemoteV2) {
                ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${runner.providerConfig.providerId}'.")
                is ResponsesCompactionMode.LocalSummary -> {
                    buildPlaintextSummaryCompaction(
                        host, storage, headIndex, frontier, runner, target, retained,
                        summaryModelOverride = mode.summaryModel,
                    )
                }
                ResponsesCompactionMode.RemoteV2 -> {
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
                        val result = client.createRemoteCompactionV2Response(request, target?.target)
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
        val nextSettings = settings.copy(
            windowNumber = settings.windowNumber + 1,
            previousWindowId = settings.windowId,
            windowId = @OptIn(kotlin.uuid.ExperimentalUuidApi::class) Uuid.generateV7().toString(),
        )
        return host.commit(frontier, listOf(
            checkpoint, nextSettings, LlmRequestMeta.Compaction(0),
            StableContinuationInvalid(if (checkpoint is StableSummaryCompaction) "compaction_summary" else "compaction"),
        ))
    }

    private suspend fun healEncryptedCompactionAt(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        target: ProviderExecutionTarget?,
        runRemote: suspend (suspend () -> StableSummaryCompaction) -> StableSummaryCompaction = { it() },
    ): Int {
        val storage = host.storage
        val runner = settings.responsesRunner()
        val headIndex = storage.contentHeadAt(frontier)
        val retained = storage.buildCompactionRetainedItems(headIndex, frontier.revertClock)
        val checkpoint = runRemote {
            buildPlaintextSummaryCompaction(host, storage, headIndex, frontier, runner, target, retained)
        }
        val nextSettings = settings.copy(
            windowNumber = settings.windowNumber + 1,
            previousWindowId = settings.windowId,
            windowId = @OptIn(kotlin.uuid.ExperimentalUuidApi::class) Uuid.generateV7().toString(),
        )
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
        target: ProviderExecutionTarget?,
        retained: List<CompactionRetainedItem>,
        summaryModelOverride: OpenAiModelId? = (target?.compactionMode as? ResponsesCompactionMode.LocalSummary)?.summaryModel,
    ): StableSummaryCompaction {
        val history = readPlaintextCommitsForHandoff(storage, headIndex, frontier.revertClock)
        host.requireActiveTurn()
        return StableSummaryCompaction(
            requestLocalCompactionSummary(
                client,
                target?.target,
                summaryModelOverride ?: runner.providerConfig.model,
                projectPlaintextHistoryForCompaction(history),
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

    private suspend fun resolveTarget(providerId: String): ProviderExecutionTarget? =
        providerResolver?.let { it(providerId) ?: throw ProviderUnavailableException(providerId) }
}

private const val MAX_RETRIES = 6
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
) : IllegalStateException(exception), OpenAiFailureDiagnosticCarrier {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    val retryable = when (diagnostic?.reason) {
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
        (errorParam == "previous_response_id" && httpStatus in setOf(400, 404))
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

private fun KodexAgentStorage.fallbackThreadId(settings: KodexAgentSettings): String =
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

private suspend fun KodexAgentStorage.usageAt(frontier: MainTrackFrontier): LlmRequestMeta? =
    getLastCommitsIn(
        0..frontier.mainTrackIndex, AgentCommitType.LlmRequestMetaTypes, 1, frontier.revertClock,
    ).lastOrNull()?.commit as? LlmRequestMeta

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
    knownUsage: Long?,
    project: (List<AgentCommit>) -> List<ResponseItem.HistoryItem>,
): Long? {
    val headIndex = contentHeadAt(frontier)
    if (headIndex < 0) return knownUsage
    val compactionIndex = getLastCommitsIn(
        0..headIndex, AgentCommitType.CompactionCheckpointTypes, 1, frontier.revertClock,
    ).lastOrNull()?.index ?: -1
    val searchStart = maxOf(0, compactionIndex)
    val metas = if (searchStart <= frontier.mainTrackIndex) {
        getCommitsIn(
            searchStart..frontier.mainTrackIndex, AgentCommitType.LlmRequestMetaTypes, frontier.revertClock,
        )
    } else {
        emptyList()
    }
    var baselineIndex = compactionIndex
    var baselineTokens = if (compactionIndex >= 0) 0L else knownUsage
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
            is LlmRequestMeta.Usage,
            is LlmRequestMeta.Compaction,
            is LlmRequestMeta.Initialization,
            -> true
        }
        if (isAuthoritative) {
            baselineIndex = entry.index
            baselineTokens = meta.totalTokens
            break
        }
    }
    val deltaStart = baselineIndex + 1
    val deltaTokens = if (deltaStart <= headIndex) {
        val deltaCommits = getCommitsIn(
            deltaStart..headIndex, AgentCommitType.CleanEventTypes, frontier.revertClock,
        ).map { it.commit }
        estimateHistoryItemsTokens(project(deltaCommits))
    } else {
        0L
    }
    val base = baselineTokens ?: if (deltaTokens > 0L) 0L else return null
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
            ),
            ttftNanoseconds = observed.ttftNanoseconds,
        )
    }
}

private fun responseCommits(items: List<ResponseItem.HistoryItem>, clock: Clock): List<AgentCommit> = buildList {
    val pending = mutableListOf<PendingToolCall>()
    var search: ResponseItem.ServerToolSearchCall? = null
    for (item in items) {
        when (item) {
            is ResponseItem.Message -> add(when (item.role) {
                MessageRole.User -> StableUserMessage(item.content)
                MessageRole.Developer -> StableDeveloperMessage(item.content)
                MessageRole.Assistant -> StableAssistantMessage(item.content, item.id, item.phase)
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            })
            is ResponseItem.AgentMessage -> add(StableAgentMessage(item.author, item.recipient, item.content))
            is ResponseItem.Reasoning -> add(StableReasoning(item))
            is ResponseItem.WebSearchCall -> add(StableWebSearchCall(item))
            is ResponseItem.ImageGenerationCall -> add(StableImageGenerationCall(item))
            is ResponseItem.ToolCall -> {
                require(pending.none { it.callId == item.callId }) { "Duplicate pending tool call id: ${item.callId}" }
                pending += item.toPendingToolEvent(clock.now())
            }
            is ResponseItem.ServerToolSearchCall -> {
                check(search == null) { "Overlapping server tool-search calls." }
                search = item
            }
            is ResponseItem.ServerToolSearchOutput -> {
                add(StableServerToolSearch(checkNotNull(search) { "Server tool-search output has no call." }, item))
                search = null
            }
            else -> error("Unexpected Responses output item: ${item::class.simpleName}.")
        }
    }
    check(search == null) { "Server tool-search call completed without an output." }
    if (pending.isNotEmpty()) add(UnstableSnapshot(pending))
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
