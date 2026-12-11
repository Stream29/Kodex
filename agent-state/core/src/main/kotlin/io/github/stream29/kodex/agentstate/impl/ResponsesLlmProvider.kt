package io.github.stream29.kodex.agentstate.impl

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
import io.github.stream29.kodex.agentstate.tool.toPendingToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.client.contract.withReadObservations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Responses protocol operations over a fenced turn. The runtime owns the client and turn lease. */
public class ResponsesLlmProvider(
    private val client: OpenAiClient,
    private val toolSpecs: List<ToolSpec> = emptyList(),
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    @Suppress("UNUSED_PARAMETER") environmentNames: () -> Map<String, String> = { emptyMap() },
    private val contextBudgetTokens: (AgentProviderConfig.Responses) -> Long? = { null },
    replayPrefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem> = { emptyList() },
    private val clock: Clock = Clock.System,
    private val storeResponses: Boolean = false,
) : AgentLlmProvider {
    override val switchCodec: SwitchCodec = ResponsesSwitchCodec(
        providerResolver,
        contextBudgetTokens,
    ) { settings, window ->
        estimateResponsesInputTokens(replayPrefix(settings) + project(window), settings.instructions, toolSpecs)
    }

    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = coroutineScope {
        if (host.hasValidPreemptingControl()) return@coroutineScope RequestFinish.Continue
        val inFlight = async { observeTurnWork { request(host, turn, prefix) } }
        val preemptingControl = async {
            host.observePreemptingControl().firstOrNull() ?: awaitCancellation()
        }
        select {
            inFlight.onAwait { result ->
                preemptingControl.cancel()
                result
            }
            preemptingControl.onAwait {
                inFlight.cancel()
                inFlight.join()
                RequestFinish.Continue
            }
        }
    }

    private suspend fun request(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish {
        val storage = host.storage
        var frontier = host.captureFrontier()
        var settings = storage.responsesSettings(frontier)
        var runner = settings.responsesRunner()
        var retries = 0
        var compacted = false
        while (true) {
            val target = host.observingErrors(frontier) { resolveTarget(runner.providerConfig.providerId) }
            val knownUsage = storage.usageAt(frontier)?.totalTokens
            val limit = listOfNotNull(settings.autoCompactionTokenLimit, contextBudgetTokens(runner.providerConfig)).minOrNull()
            val overBudget = knownUsage != null && limit != null && knownUsage >= limit
            val canAutoCompact = !compacted && target?.compactionMode != ResponsesCompactionMode.Disabled
            suspend fun autoCompact(phase: CompactionPhase) {
                val index = host.observingErrors(frontier) {
                    compactAt(host, frontier, settings, target, CompactionTrigger.Auto, CompactionReason.ContextLimit, phase)
                }
                frontier = frontier.copy(mainTrackIndex = index)
                settings = storage.responsesSettings(frontier)
                runner = settings.responsesRunner()
                compacted = true
            }
            if (overBudget && canAutoCompact && storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
                autoCompact(if (turn.inputs.isEmpty()) CompactionPhase.MidTurn else CompactionPhase.PreTurn)
                continue
            }

            val result = try {
                val cursor = storage.replayCursor(frontier, settings, usePreviousResponseId = storeResponses)
                val input = when {
                    storeResponses && cursor?.cursor?.previousResponseId != null -> project(cursor.suffix).dropSeenToolCalls()
                    else -> prefix(settings) + project(storage.activeMessageWindowAt(frontier.mainTrackIndex, frontier.revertClock))
                }
                host.requireActiveTurn()
                sample(host, frontier, settings, runner, target?.target, cursor?.cursor, input)
            } catch (failure: ResponsesAttemptFailure) {
                if (failure.usedContinuation && failure.diagnostic.isMissingContinuation()) {
                    // A stale handle needs a full replay, not a transient retry.
                    frontier = frontier.copy(mainTrackIndex = host.commit(
                        frontier, listOf(StableContinuationInvalid("previous_response_not_found")),
                    ))
                    continue
                }
                val compactThenRetry = canAutoCompact &&
                    failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded &&
                    storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact
                val shouldRetry = compactThenRetry || failure.retryable
                if (shouldRetry && retries < MAX_RETRIES) {
                    frontier = frontier.copy(mainTrackIndex = host.commit(
                        frontier, listOf(StableRetry(++retries, failure.message)),
                    ))
                    if (compactThenRetry) autoCompact(CompactionPhase.MidTurn)
                    else delay(250L shl (retries - 1))
                    continue
                }
                val terminalFailure = if (shouldRetry) ResponsesRetriesExhausted(retries, failure)
                    else failure.exception ?: failure
                host.recordError(frontier, failure, terminalFailure)
                throw terminalFailure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                host.recordError(frontier, failure)
                throw failure
            }
            if (host.hasValidPreemptingControl()) return RequestFinish.Continue
            // Publish the closed call set, model output, cursor and observations in one fenced batch.
            // A failed attempt therefore cannot hand off a partial call set or duplicate history on replay.
            val commits = host.observingErrors(frontier) {
                responseCommits(result.items, clock) + listOfNotNull(
                    result.requestMeta(settings, runner, knownUsage, retries),
                    result.continuation(frontier, settings, runner, storeResponses),
                )
            }
            if (commits.isNotEmpty()) host.commit(frontier, commits)
            return if (result.response.endTurn == false || commits.any { it is UnstableSnapshot }) {
                RequestFinish.Continue
            } else {
                RequestFinish.Finish
            }
        }
    }

    private suspend fun sample(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        target: ProviderTarget?,
        cursor: ContinuationCursor.Responses?,
        input: List<ResponseItem.HistoryItem>,
    ): CompletedAttempt = host.withStreamingOutput(frontier) {
        val sink = this
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val done = sortedMapOf<Long, ResponseItem>()
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, host.storage.fallbackThreadId(settings))
        val usedPreviousResponseId = storeResponses && !cursor?.previousResponseId.isNullOrBlank()
        var headers: OpenAiResponseHeaders? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var terminal: ObservedResponseEvent? = null
        try {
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
                    if (it.failure != null) diagnostic = it.failure else headers = it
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
                event.toFailureDiagnostic()?.let {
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
            val details = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: diagnostic
            throw ResponsesAttemptFailure(details, usedPreviousResponseId, failure, failure is OpenAiRetryableStreamException)
        }
        val finished = terminal
        if (finished?.event is ResponsesStreamEvent.Completed &&
            diagnostic?.termination in setOf(OpenAiFailureTermination.TransportError, OpenAiFailureTermination.HttpError)
        ) {
            throw ResponsesAttemptFailure(diagnostic, usedPreviousResponseId, retryable = true)
        }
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
            )
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val frontier = host.captureFrontier()
        val settings = host.storage.responsesSettings(frontier)
        return host.observingErrors(frontier) {
            observeTurnWork {
                compactAt(
                    host, frontier, settings, resolveTarget(settings.responsesRunner().providerConfig.providerId),
                    trigger, reason, phase,
                )
            }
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
    ): Int {
        val storage = host.storage
        val runner = settings.responsesRunner()
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
            "Cannot compact empty history or history with pending tools."
        }
        val retained = storage.buildCompactionRetainedItems(frontier.mainTrackIndex, frontier.revertClock)
        val checkpoint = when (val mode = target?.compactionMode ?: ResponsesCompactionMode.RemoteV2) {
            ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${runner.providerConfig.providerId}'.")
            is ResponsesCompactionMode.LocalSummary -> {
                val history = readPlaintextCommitsForHandoff(storage, frontier.mainTrackIndex, frontier.revertClock)
                host.requireActiveTurn()
                StableSummaryCompaction(
                    requestLocalCompactionSummary(
                        client, target?.target, mode.summaryModel ?: runner.providerConfig.model,
                        projectPlaintextHistoryForCompaction(history),
                    ),
                    retained,
                )
            }
            ResponsesCompactionMode.RemoteV2 -> {
                val window = storage.activeMessageWindowAt(frontier.mainTrackIndex, frontier.revertClock)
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
                val result = client.createRemoteCompactionV2Response(request, target?.target)
                StableContextCompaction(result.compactionOutput.id, result.compactionOutput.encryptedContent, retained)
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
        var frontier = host.captureFrontier()
        var index = frontier.mainTrackIndex
        for (pending in host.storage.pendingAt(frontier)) {
            if (!includeAwaits && pending is PendingAwaitRecord) continue
            index = when (pending) {
                is PendingToolCall -> host.settlePending(pending, pending.toFailedToolEvent(message))
                is PendingServerToolSearch -> host.settlePending(pending, null)
                is PendingAcpToolCall -> {
                    val current = host.captureFrontier()
                    val remaining = host.storage.pendingAt(current).filterNot { it == pending }
                    host.commit(current, listOf(UnstableSnapshot(remaining), pending.toFailedStableToolCall(message)))
                }
            }
            frontier = frontier.copy(mainTrackIndex = index)
            onCommitted(index)
        }
        return index
    }

    private fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> =
        ModelHistoryProjection().project(commits)

    private suspend fun resolveTarget(providerId: String): ProviderExecutionTarget? =
        providerResolver?.let { it(providerId) ?: throw ProviderUnavailableException(providerId) }
}

private const val MAX_RETRIES = 3

private suspend fun ProviderHost.captureFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

private suspend inline fun <T> ProviderHost.observingErrors(frontier: MainTrackFrontier, action: () -> T): T =
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        recordError(frontier, failure)
        throw failure
    }

private suspend fun ProviderHost.recordError(
    frontier: MainTrackFrontier, failure: Exception, terminalFailure: Exception = failure,
) {
    if (failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException) return
    val message = when (terminalFailure) {
        is ResponsesRetriesExhausted -> terminalFailure.message ?: openAiFailureSummary(terminalFailure)
        else -> if (failure is ResponsesAttemptFailure) failure.message else openAiFailureSummary(failure)
    }
    val diagnosticId = currentCoroutineContext()[TurnExecutionObservation]?.failureDiagnosticId()
    try {
        commit(frontier, listOf(StableError(diagnosticId?.let { "$message Diagnostic ID: $it" } ?: message)))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (writeFailure: Exception) {
        if (terminalFailure !== writeFailure) terminalFailure.addSuppressed(writeFailure)
    }
}

private class ResponsesAttemptFailure(
    val diagnostic: OpenAiFailureDiagnostic?,
    val usedContinuation: Boolean,
    val exception: Exception? = null,
    retryable: Boolean = false,
) : IllegalStateException(exception), OpenAiFailureDiagnosticCarrier {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    val retryable = retryable || when (diagnostic?.reason) {
        OpenAiFailureReason.ServerError, OpenAiFailureReason.RateLimitExceeded -> true
        null -> diagnostic?.httpStatus?.let { it == 408 || it == 429 || it >= 500 } == true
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

private fun OpenAiFailureDiagnostic?.isMissingContinuation(): Boolean = this != null && (
    listOf(errorCode, errorType).any {
        it in setOf("previous_response_not_found", "invalid_previous_response_id", "response_not_found", "invalid_turn_state")
    } ||
        (errorParam == "previous_response_id" && httpStatus in setOf(400, 404))
    )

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

private data class ReplayCursor(
    val cursor: ContinuationCursor.Responses,
    val suffix: List<AgentCommit>,
)

private suspend fun KodexAgentStorage.replayCursor(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ReplayCursor? {
    val active = latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex) ?: return null
    var cursor = (active.cursor as? ContinuationCursor.Responses)
        ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) } ?: return null
    val position = getLastCommitsIn(
        0..frontier.mainTrackIndex, AgentCommitType.ContinuationTypes, 1, frontier.revertClock,
    ).lastOrNull() ?: return null
    val suffix = getCommitsIn(
        position.index..frontier.mainTrackIndex, AgentCommitType.CleanEventTypes, frontier.revertClock,
    ).filter { it.index > position.index || it.ordinal > position.ordinal }.map { it.commit }
    if (suffix.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes || it is StableServerToolSearch }) return null
    if (!usePreviousResponseId) {
        cursor = cursor.copy(previousResponseId = null)
    }
    if (cursor.turnState != null && responsesSettings(frontier.copy(mainTrackIndex = position.index)).turnId != settings.turnId) {
        if (cursor.previousResponseId.isNullOrBlank()) return null
        cursor = cursor.copy(turnState = null)
    }
    if (cursor.previousResponseId.isNullOrBlank() && cursor.turnState.isNullOrBlank()) return null
    return ReplayCursor(cursor, suffix)
}

/** The response ID already carries the tool calls; only their newly committed results are input. */
private fun List<ResponseItem.HistoryItem>.dropSeenToolCalls(): List<ResponseItem.HistoryItem> =
    filterNot { it is ResponseItem.ToolCall }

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
            ),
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
    is PendingCommandExecution -> completed is StableCommandExecution
    is PendingPatch -> completed is StablePatch
    is PendingReadMedia -> completed is StableReadMedia
    is PendingAwait -> completed is StableAwait
    is PendingSpawnTerminalAwait -> completed is StableCommandExecution &&
        completed.action is StableCommandExecutionAction.SpawnTerminal
    is PendingInvalidToolCall -> completed is StableInvalidToolCall
}
