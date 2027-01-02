package io.github.stream29.kodex.provider.llm.responses

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.PendingBoundary
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.openai.CodexResponsesRequestKind
import io.github.stream29.kodex.openai.CompactionImplementation
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionStrategy
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.CompactionTurnMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2ProtocolException
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2StreamFailureException
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2StreamIncompleteException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketFallbackException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.ResponsesRequestTrace
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.isRetryableHttpFailure
import io.github.stream29.kodex.openai.client.isRetryableProtocolReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.isObservedCodelessInvalidPreviousResponseId
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.ProviderAuthority
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.provider.llm.SampleGroup
import io.github.stream29.kodex.provider.llm.SamplingFailure
import io.github.stream29.kodex.provider.llm.WindowBranch
import io.github.stream29.kodex.provider.llm.WindowPrice
import io.github.stream29.kodex.provider.llm.openai.CatalogIdentityKey
import io.github.stream29.kodex.provider.llm.openai.OpenAiResponses
import io.github.stream29.kodex.provider.llm.openai.ResponsesTurnCandidate
import io.github.stream29.kodex.provider.llm.openai.ResponsesTurnScopeIdentity
import io.github.stream29.kodex.provider.llm.openai.ResponsesTurnSession
import io.github.stream29.kodex.provider.llm.openai.ResponsesWsBaselineCandidate
import io.github.stream29.kodex.provider.llm.openai.canReplayWebSocketBaseline
import io.github.stream29.kodex.provider.llm.toPendingToolDraft
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

private const val ResponsesContextBudgetMessage: String =
    "Responses request exceeds the target model context window."

private val ResponsesStreamLogger = KotlinLogging.logger {}

/**
 * Single-step Responses [LlmTurn] driver (OpenAI Codex / ChatGPT OAuth / DeepSeek Responses)
 * bound to one Agent, its visible tool specs, and its [ProviderAuthority].
 *
 * Performs no autonomous retries, lifecycle writes, queue access, or durable storage reads/writes.
 * Every send uses `store = false`, projects solely from [ModelInput]'s single [ModelWindow],
 * revalidates authority, catalog generation, credentials, and price immediately before dispatch,
 * and delegates all retries (including WebSocket-to-HTTP fallback) to `RetryLayer`.
 */
internal class ResponsesLlmProvider(
    private val client: OpenAiClient,
    private val toolSpecs: List<ToolSpec> = emptyList(),
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val clock: Clock = Clock.System,
    private val agentId: AgentId,
    private val authority: ProviderAuthority,
    @Suppress("UNUSED_PARAMETER")
    defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
) : LlmTurn {
    private var openAiSession: ResponsesTurnSession? = null
    private var openAiSessionCatalogIdentity: Any? = null

    private fun sessionFor(protocol: OpenAiResponsesProtocol, catalogIdentity: Any?): ResponsesTurnSession? {
        if (protocol.policy !== OpenAiResponses) {
            openAiSession?.reset()
            return null
        }
        if (openAiSession != null && openAiSessionCatalogIdentity !== catalogIdentity) {
            openAiSession?.close()
            openAiSession = null
            openAiSessionCatalogIdentity = null
        }
        return openAiSession ?: ResponsesTurnSession(client).also {
            openAiSession = it
            openAiSessionCatalogIdentity = catalogIdentity
        }
    }

    private fun finishTurnSessionWithoutBaseline(turnSession: ResponsesTurnSession?, requestToken: Long?) {
        if (requestToken != null) turnSession?.finishWithoutBaseline(requestToken)
    }

    private fun resetTurnSession() {
        openAiSession?.reset()
    }

    override fun close() {
        openAiSessionCatalogIdentity = null
        openAiSession?.close()
        openAiSession = null
    }

    override suspend fun price(input: ModelInput): WindowPrice {
        currentCoroutineContext().ensureActive()
        val settings = input.settings
        settings.requireResponsesRunner()
        val binding = resolveBinding(settings, requireImage = false, BindingEntry.MaintenanceCheck, allowAwaitInitial = false)
        val renderedPrefix = input.workspacePrefix.resolve(settings).renderBuiltIn()
        val projected = projectWindow(input, settings, binding, renderedPrefix).request
        val autoCompactThreshold = binding.threshold?.takeIf {
            it > 0L && binding.compactionMode != ResponsesCompactionMode.Disabled
        }
        return binding.price(projected.cost(binding.protocol)).copy(autoCompactThreshold = autoCompactThreshold)
    }

    override suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup {
        currentCoroutineContext().ensureActive()
        val settings = input.settings
        val runner = settings.requireResponsesRunner()
        require(input.boundary.status == TurnStatus.Open && input.boundary.head != null) {
            "Responses sampling requires an open turn with an initialized history head."
        }

        val binding = resolveBinding(settings, requireImage = false, BindingEntry.Initial, allowAwaitInitial = true)
        val renderedPrefix = input.workspacePrefix.resolve(settings).renderBuiltIn()
        currentCoroutineContext().ensureActive()
        authority.requireSend(input)
        revalidateBinding(settings, binding, requireImage = false, BindingEntry.SamplingCheck)

        val projection = try {
            projectWindow(input, settings, binding, renderedPrefix)
        } catch (failure: ReplayProjectionFailure) {
            throw SamplingFailure(SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null, cause = failure)
        }
        val request = projection.request
        if (request.input.isEmpty()) {
            throw SamplingFailure(
                SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null,
                cause = IllegalStateException("Responses projection produced no sendable input."),
            )
        }
        val requestRequiresImage = input.window.containsImageInput() ||
            projection.evidence.containsImageInput() ||
            request.containsImageInput()
        revalidateBinding(settings, binding, requireImage = requestRequiresImage, BindingEntry.SamplingCheck)

        val fullCost = request.cost(binding.protocol)
        if (!binding.price(fullCost).fits) {
            throw SamplingFailure(
                SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null,
                cause = IllegalStateException(ResponsesContextBudgetMessage),
            )
        }

        val config = binding.config
        val protocol = binding.protocol
        val executionTarget = binding.executionTarget
        val scopeIdentity = executionTarget.turnScopeIdentity(input.boundary.frontier, settings, config)
        val turnSession = sessionFor(protocol, executionTarget.catalogIdentity)
        val requestToken = turnSession?.beginRequest(scopeIdentity, input.boundary, input.window)
        val requestTurnState = requestToken?.let { turnSession.turnStateFor(it) }
            .takeIf { protocol == OpenAiResponsesProtocol.ChatGptOAuth }
        val wsSession = turnSession?.openOrBorrowTransportSession(protocol)

        val logicalId = UUID.randomUUID().toString()
        val startedAt = clock.now().toString()
        val trace = ResponsesRequestTrace(binding.providerId).apply { preparingRequest() }
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, fallbackThreadId(agentId, settings))
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val evidence = ResponsesAttemptEvidence()

        var lastWireSelection: OpenAiResponsesWireSelection? = null
        var lastDispatch: OpenAiResponsesDispatch? = null
        var headers: OpenAiResponseHeaders? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var observedResponseId: String? = null
        var passedBeforeSend = false
        var beforeSendRejected = false
        var selectedDeltaCost: Long? = null

        fun OpenAiFailureDiagnostic.withAttemptMetadata(eventResponseId: String? = null) = copy(
            httpStatus = httpStatus ?: headers?.httpStatus,
            requestId = requestId?.takeIf(String::isNotBlank) ?: headers?.requestId?.takeIf(String::isNotBlank),
            responseId = responseId?.takeIf(String::isNotBlank)
                ?: eventResponseId?.takeIf(String::isNotBlank)
                ?: observedResponseId,
        )

        fun usedWebSocketContinuation(): Boolean =
            lastDispatch?.let { it.transport == OpenAiResponsesTransport.WebSocketV2 && it.usedPreviousResponseId } == true

        fun sentPrivate(): Boolean {
            if (!passedBeforeSend || beforeSendRejected || evidence.conflict) return false
            if (wsSession == null || requestToken == null) return request.input.containsPrivateInput()
            return lastDispatch?.sentPrivateInput(lastWireSelection) == true
        }

        fun exitFacts(details: OpenAiFailureDiagnostic?, httpError: Boolean = false): ResponsesExitFacts? =
            runCatching {
                responsesExitFacts(
                    evidence, details, httpError, wsSession != null && requestToken != null,
                    lastDispatch, lastWireSelection, request.input.size,
                )
            }.getOrNull()

        val observeHeaders: suspend (OpenAiResponseHeaders) -> Unit = { headers = it }

        val guardedBeforeSend: suspend () -> Unit = {
            beforeSendRejected = false
            try {
                currentCoroutineContext().ensureActive()
                authority.requireSend(input)
                revalidateBinding(settings, binding, requireImage = requestRequiresImage, BindingEntry.SamplingCheck)
                val effectiveCost = selectedDeltaCost?.let { maxOf(fullCost, it) } ?: fullCost
                if (!binding.price(effectiveCost).fits) {
                    throw SamplingFailure(
                        SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null,
                        cause = IllegalStateException(ResponsesContextBudgetMessage),
                    )
                }
            } catch (rejected: Throwable) {
                beforeSendRejected = true
                throw rejected
            }
            passedBeforeSend = true
        }

        val reasoning = runner.reasoning.copy(effort = config.effort)
        val serviceTier = (config as? LlmConfig.Codex)?.tier
        val cacheKey = runner.promptCacheKey ?: routing.threadId

        try {
            withContext(trace) {
                val stream = if (wsSession != null && requestToken != null) {
                    wsSession.createResponse(
                        model = config.model, input = request.input, instructions = request.instructions,
                        store = false, previousResponseId = null, tools = request.tools,
                        toolChoice = runner.toolChoice, parallelToolCalls = runner.parallelToolCalls,
                        reasoning = reasoning, include = runner.include, serviceTier = serviceTier,
                        promptCacheKey = cacheKey, text = runner.text,
                        installationId = runner.installationId, sessionId = runner.sessionId,
                        threadId = routing.threadId, turnId = routing.turnId, windowId = routing.windowId,
                        threadSource = "user", turnTrigger = "user", turnState = requestTurnState,
                        onResponseHeaders = observeHeaders, target = binding.target, protocol = protocol,
                        selectWireRequest = { wsContext ->
                            val selected = turnSession.selectWireRequest(requestToken, scopeIdentity, wsContext)
                            if (selected is OpenAiResponsesWireSelection.Incremental) {
                                val deltaHistory = selected.deltaInput.filterIsInstance<ResponseItem.HistoryItem>()
                                val deltaCost = estimateResponsesInputTokens(deltaHistory, request.instructions, request.tools, protocol)
                                selectedDeltaCost = deltaCost
                                if (!binding.price(deltaCost).fits) {
                                    turnSession.clearBaseline(requestToken)
                                    throw SamplingFailure(
                                        SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null,
                                        cause = IllegalStateException(ResponsesContextBudgetMessage),
                                    )
                                }
                            } else {
                                selectedDeltaCost = null
                            }
                            selected.also { lastWireSelection = it }
                        },
                        onDispatch = { dispatch -> lastDispatch = dispatch },
                        beforeSend = guardedBeforeSend,
                    )
                } else {
                    client.createResponse(
                        model = config.model, input = request.input, instructions = request.instructions,
                        store = false, previousResponseId = null, tools = request.tools,
                        toolChoice = runner.toolChoice, parallelToolCalls = runner.parallelToolCalls,
                        reasoning = reasoning, include = runner.include, serviceTier = serviceTier,
                        promptCacheKey = cacheKey, text = runner.text,
                        installationId = runner.installationId, sessionId = runner.sessionId,
                        threadId = routing.threadId, turnId = routing.turnId, windowId = routing.windowId,
                        threadSource = "user", turnTrigger = "user", turnState = requestTurnState,
                        onResponseHeaders = observeHeaders, target = binding.target, beforeSend = guardedBeforeSend,
                    )
                }
                stream.collectResponseEvents(
                    protocol = protocol,
                    isWebSocket = { lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2 },
                ) { observed ->
                    val event = observed.event
                    val eventResponseId = event.eventResponseIdOrNull()
                    if (eventResponseId != null) observedResponseId = eventResponseId
                    event.explicitModerationReason()?.let { reason ->
                        val details = event.toFailureDiagnostic()?.withAttemptMetadata(eventResponseId)
                        throw OpenAiModerationBlockedException(
                            reason = reason,
                            httpStatus = details?.httpStatus ?: headers?.httpStatus,
                            requestId = details?.requestId?.takeIf(String::isNotBlank)
                                ?: headers?.requestId?.takeIf(String::isNotBlank),
                            responseId = details?.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
                            diagnostic = details,
                        )
                    }
                    val eventDiagnostic = when (event) {
                        is ResponsesStreamEvent.Completed -> null
                        is ResponsesStreamEvent.Error, is ResponsesStreamEvent.Other ->
                            if (evidence.terminal == null) event.toFailureDiagnostic() else null
                        else -> event.toFailureDiagnostic()
                    }
                    eventDiagnostic?.let { diagnostic = it.withAttemptMetadata() }
                    for (mapped in mapper.map(event)) {
                        evidence.observe(mapped)
                        preview.emit(mapped)
                    }
                    outputEstimate.observe(event)
                    if (evidence.observe(observed, lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2)) {
                        resetTurnSession()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            throw cancelled
        } catch (fallback: OpenAiWebSocketFallbackException) {
            // Preserve the transport session so isWebSocketDisabledForTurn stays true for the next RetryLayer attempt.
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            val details = fallback.failureDiagnostic?.withAttemptMetadata() ?: OpenAiFailureDiagnostic(
                termination = OpenAiFailureTermination.TransportError,
                httpStatus = fallback.httpStatus,
                errorMessage = "WebSocket fallback to HTTP SSE (${fallback.reason}).",
            )
            val retryAfter = (fallback.cause as? OpenAiHttpStreamException)?.retryAfter
            val attemptFailure = ResponsesAttemptFailure(
                diagnostic = details,
                exception = fallback,
                allowUnmappedRetry = true,
                mayResample = true,
                retryAfter = retryAfter,
                emittedVisibleOutput = false,
                exitFacts = exitFacts(details, httpError = fallback.cause is OpenAiHttpStreamException),
            ).attachExitSummary(binding, fullCost, trace, projection.evidence, request)
            throw SamplingFailure(
                SamplingFailure.Kind.Transient,
                exposed = false,
                retryAfterMs = retryAfter?.toRetryAfterMs(clock.now()),
                cause = attemptFailure,
            )
        } catch (failure: SamplingFailure) {
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            throw failure
        } catch (failure: Exception) {
            if (failure.isNonSamplingEscape()) {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
                throw failure
            }
            val details = ((failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                ?: diagnostic.takeIf { evidence.terminal == null })?.withAttemptMetadata()
            val retryAfterFromFailure = (failure as? OpenAiRetryableStreamException)?.retryAfter
                ?: (failure as? OpenAiHttpStreamException)?.retryAfter
                ?: headers?.retryAfter
            val attemptFailure = ResponsesAttemptFailure(
                diagnostic = details,
                exception = failure,
                allowUnmappedRetry = failure is OpenAiRetryableStreamException,
                mayResample = evidence.terminal == null && failure is OpenAiRetryableStreamException,
                retryAfter = retryAfterFromFailure,
                usedWebSocketContinuation = usedWebSocketContinuation(),
                usedTurnState = requestTurnState != null,
                emittedVisibleOutput = evidence.visible,
                sentPrivate = sentPrivate(),
                exitFacts = exitFacts(details, httpError = failure is OpenAiHttpStreamException),
            ).attachExitSummary(binding, fullCost, trace, projection.evidence, request)
            if ((failure is OpenAiRetryableStreamException && lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) ||
                (attemptFailure.usedTurnState && details.isInvalidTurnState())
            ) {
                resetTurnSession()
            } else {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
            }
            throw attemptFailure.toSamplingFailure(clock.now())
        }

        if (evidence.conflict) {
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            val conflictError = IllegalStateException("Duplicate or conflicting Responses WebSocket terminal events.")
            throw SamplingFailure(
                SamplingFailure.Kind.Rejected, exposed = evidence.visible, retryAfterMs = null,
                cause = ResponsesAttemptFailure(
                    diagnostic = diagnostic, exception = conflictError,
                    emittedVisibleOutput = evidence.visible, exitFacts = exitFacts(diagnostic),
                ).attachExitSummary(binding, fullCost, trace, projection.evidence, request),
            )
        }

        val finished = evidence.terminal
        val completionFailure = (finished?.event as? ResponsesStreamEvent.Completed)?.toFailureDiagnostic()
        return when (val event = finished?.event) {
            is ResponsesStreamEvent.Completed if completionFailure == null -> {
                if (mapper.hasOpenItems()) {
                    try {
                        preview.emit(AgentStreamEvent.PartEnded)
                    } catch (cancelled: CancellationException) {
                        finishTurnSessionWithoutBaseline(turnSession, requestToken)
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure.isNonSamplingEscape()) {
                            finishTurnSessionWithoutBaseline(turnSession, requestToken)
                            throw failure
                        }
                        ResponsesStreamLogger.warn(failure) {
                            "Failed to emit trailing PartEnded after completed Responses attempt."
                        }
                    }
                }
                val history = event.response.output.filterIsInstance<ResponseItem.HistoryItem>()
                val (stableCommits, drafts) = try {
                    responseCommits(history, protocol, toolSpecs, endsTurn = event.response.endTurn != false)
                } catch (failure: RuntimeException) {
                    finishTurnSessionWithoutBaseline(turnSession, requestToken)
                    if (failure is CancellationException) throw failure
                    throw SamplingFailure(SamplingFailure.Kind.Rejected, exposed = evidence.visible, retryAfterMs = null, cause = failure)
                }
                val confirmedTurnState = if (protocol == OpenAiResponsesProtocol.ChatGptOAuth) {
                    headers?.turnState?.takeIf(String::isNotBlank) ?: requestTurnState
                } else null
                val completed = CompletedAttempt(
                    response = event.response, items = history, observed = finished.completion,
                    estimatedTokens = outputEstimate.estimatedTokens(event.response),
                    headers = headers, requestTurnState = requestTurnState,
                    windowId = routing.windowId, confirmedTurnState = confirmedTurnState,
                )
                val summary = ResponsesRequestDiagnostics(
                    logicalId, binding.providerId, startedAt, trace.durationNs(), "Success", trace.snapshot(), reason = null,
                )
                val diagnostics = completed.diagnostics(settings, config, summary)
                val privateBinding = projection.replay.currentPrivateBinding().takeIf {
                    stableCommits.any { commit -> commit.containsCommitPrivateContent() }
                }
                val meta = completed.requestMeta(retries = 0, diagnostics = diagnostics, privateBinding = privateBinding)
                val records = listOfNotNull(meta, if (meta !is LlmRequestMeta.Response) StableResponsesObservation(diagnostics) else null)
                val batch = stableCommits + records

                if (turnSession != null && requestToken != null) {
                    val dispatch = lastDispatch
                    val connectionGeneration = dispatch?.connectionGeneration
                    val wsBaseline = if (
                        dispatch != null && dispatch.transport == OpenAiResponsesTransport.WebSocketV2 &&
                        connectionGeneration != null && event.response.id.isNotBlank() &&
                        finished.outputAligned && history.size == event.response.output.size &&
                        history.canReplayWebSocketBaseline()
                    ) {
                        ResponsesWsBaselineCandidate(connectionGeneration, dispatch.fullRequest, event.response.id, history)
                    } else null
                    turnSession.stageCandidate(
                        ResponsesTurnCandidate(
                            scopeIdentity = scopeIdentity,
                            requestToken = requestToken,
                            expectedFrontier = input.boundary.frontier,
                            expectedHead = input.boundary.head,
                            expectedCheckpoint = input.window.checkpoint?.position,
                            logicalRequestId = logicalId,
                            responseId = event.response.id.takeIf(String::isNotBlank),
                            committedParts = batch,
                            expectedToolCallIds = drafts.map { it.callId },
                            confirmedTurnState = confirmedTurnState,
                            wsBaseline = wsBaseline,
                        ),
                    )
                }
                SampleGroup(parts = batch, tools = drafts)
            }
            is ResponsesStreamEvent.Incomplete -> {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
                val attemptFailure = ResponsesAttemptFailure(
                    diagnostic = diagnostic,
                    exception = OpenAiResponseStreamIncompleteException(event.response.incompleteDetails),
                    usedWebSocketContinuation = usedWebSocketContinuation(),
                    usedTurnState = requestTurnState != null,
                    emittedVisibleOutput = evidence.visible,
                    exitFacts = exitFacts(diagnostic),
                ).attachExitSummary(binding, fullCost, trace, projection.evidence, request)
                throw attemptFailure.toSamplingFailure(clock.now())
            }
            else -> {
                val failureDiagnostic = completionFailure?.withAttemptMetadata() ?: diagnostic
                val usedWs = usedWebSocketContinuation()
                val usedTurnState = requestTurnState != null
                val allowUnmappedRetry = when (event) {
                    is ResponsesStreamEvent.Failed -> true
                    is ResponsesStreamEvent.Error -> diagnostic?.termination != OpenAiFailureTermination.HttpError
                    null -> diagnostic == null ||
                        diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                        diagnostic?.termination == OpenAiFailureTermination.ResponseFailed
                    else -> false
                }
                val attemptFailure = ResponsesAttemptFailure(
                    diagnostic = failureDiagnostic,
                    allowUnmappedRetry = allowUnmappedRetry,
                    mayResample = completionFailure == null || completionFailure.termination == OpenAiFailureTermination.ResponseFailed,
                    retryAfter = headers?.retryAfter,
                    usedWebSocketContinuation = usedWs,
                    usedTurnState = usedTurnState,
                    emittedVisibleOutput = evidence.visible,
                    sentPrivate = sentPrivate(),
                    exitFacts = exitFacts(failureDiagnostic),
                ).attachExitSummary(binding, fullCost, trace, projection.evidence, request)
                when {
                    (completionFailure?.termination == OpenAiFailureTermination.StreamError &&
                        lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) ||
                        (usedTurnState && failureDiagnostic.isInvalidTurnState()) -> resetTurnSession()
                    usedWs && failureDiagnostic.isExplicitPreviousResponseIdRejection() ->
                        turnSession?.clearBaseline(requestToken)
                    else -> finishTurnSessionWithoutBaseline(turnSession, requestToken)
                }
                throw attemptFailure.toSamplingFailure(clock.now())
            }
        }
    }

    override suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact? =
        compactWindowOnce(input, commandId)?.artifact

    override suspend fun compactWindowOnce(input: ModelInput, commandId: String?): CompactionPoint? {
        currentCoroutineContext().ensureActive()
        val settings = input.settings
        settings.requireResponsesRunner()
        resetTurnSession()
        val head = input.boundary.head ?: return null

        val checkEntry = if (commandId != null) BindingEntry.ManualCheck else BindingEntry.Compact
        val binding = resolveBinding(settings, requireImage = false, checkEntry, allowAwaitInitial = false)
        if (binding.compactionMode != ResponsesCompactionMode.RemoteV2 || !binding.protocol.policy.nativeCompaction) {
            return null
        }

        val renderedPrefix = input.workspacePrefix.resolve(settings).renderBuiltIn()
        currentCoroutineContext().ensureActive()
        authority.requireSend(input)
        revalidateBinding(settings, binding, requireImage = false, checkEntry)

        val revertClock = input.boundary.frontier.revertClock
        val evidence = input.window.responsesSlots(
            settled = emptyList(),
            branch = WindowBranch(agentId, revertClock),
            pendingEmptyAtGroup = pendingEmptyResolver(input.window, input.boundary.pending),
        )
        if ((input.window.containsImageInput() || evidence.containsImageInput()) && !binding.supportsImage) return null
        val replay = ResponsesWindow(
            settings = settings, config = binding.config, protocol = binding.protocol, prefix = renderedPrefix,
            tools = toolSpecs, agent = agentId, epoch = revertClock.value,
            checkpointPosition = input.window.checkpoint?.position,
            privateInvalidThrough = settings.privateInvalidThrough,
            privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
        )
        val priceSpec = binding.price(0L)
        val plan = replay.prepareRemoteV2(
            evidence = evidence,
            capacity = priceSpec.capacity.takeUnless { it == Long.MAX_VALUE },
            reservedOutputTokens = priceSpec.reservedOutputTokens,
        ) ?: return null

        val remoteRequiresImage = plan.remoteEvidence.containsImageInput() || plan.remoteInput.containsImageResponseInput()
        if (remoteRequiresImage && !binding.supportsImage) return null
        revalidateBinding(settings, binding, requireImage = remoteRequiresImage, checkEntry)

        val remoteRequestCost = estimateResponsesInputTokens(plan.remoteInput, settings.instructions, toolSpecs, binding.protocol)
        if (!binding.price(remoteRequestCost).fits) return null

        val metadata = settings.toResponsesMetadata(
            requestKind = CodexResponsesRequestKind.Compaction(
                CompactionTurnMetadata(
                    trigger = if (commandId != null) CompactionTrigger.Manual else CompactionTrigger.Auto,
                    reason = if (commandId != null) CompactionReason.UserRequested else CompactionReason.ContextLimit,
                    implementation = CompactionImplementation.ResponsesCompactionV2,
                    phase = CompactionPhase.StandaloneTurn,
                    strategy = CompactionStrategy.Memento,
                ),
            ),
            fallbackThreadId = fallbackThreadId(agentId, settings),
            threadSource = "user",
            turnTrigger = "user",
        )
        val apiRequest = settings.toResponsesApiRequest(
            config = binding.config,
            input = plan.remoteInput + ResponseItem.CompactionTrigger,
            clientMetadata = metadata.toCodexClientMetadata(),
            tools = toolSpecs,
            previousResponseId = null,
        )
        val purpose = if (commandId != null) RemoteCompactionPurpose.Manual else RemoteCompactionPurpose.AutoSoft
        var sentAttempt = false
        val result = try {
            client.createRemoteCompactionV2Response(
                request = apiRequest,
                target = binding.target,
                purpose = purpose,
                beforeSend = {
                    check(!sentAttempt) { "Remote compaction attempted more than once inside compactOnce." }
                    currentCoroutineContext().ensureActive()
                    authority.requireSend(input)
                    revalidateBinding(settings, binding, requireImage = remoteRequiresImage, checkEntry)
                    if (!binding.price(remoteRequestCost).fits) {
                        throw SamplingFailure(
                            SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null,
                            cause = IllegalStateException(ResponsesContextBudgetMessage),
                        )
                    }
                    sentAttempt = true
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SamplingFailure) {
            throw failure
        } catch (failure: Exception) {
            if (failure.isNonSamplingEscape()) throw failure
            throw failure.toRemoteCompactionSamplingFailure(
                sentPrivate = sentAttempt && plan.remoteInput.containsPrivateInput(),
                now = clock.now(),
            )
        }

        val encrypted = result.compactionOutput.encryptedContent
        if (encrypted.isBlank()) {
            throw SamplingFailure(
                SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null,
                cause = IllegalStateException("Remote compaction returned empty encrypted content."),
            )
        }
        val artifact = CompactionPoint.Native(id = result.compactionOutput.id, encryptedContent = encrypted)
        return replay.wrapRemoteV2Artifact(
            plan = plan,
            artifact = artifact,
            through = head,
            capacity = priceSpec.capacity.takeUnless { it == Long.MAX_VALUE },
            reservedOutputTokens = priceSpec.reservedOutputTokens,
        )
    }

    private data class ProjectedWindow(
        val evidence: ResponsesEvidence,
        val replay: ResponsesWindow,
        val request: ResponsesRequestInput,
    )

    private fun projectWindow(
        input: ModelInput,
        settings: KodexAgentSettings,
        binding: ResponsesBinding,
        renderedPrefix: String,
    ): ProjectedWindow {
        val revertClock = input.boundary.frontier.revertClock
        val evidence = input.window.responsesSlots(
            settled = emptyList(),
            branch = WindowBranch(agentId, revertClock),
            pendingEmptyAtGroup = pendingEmptyResolver(input.window, input.boundary.pending),
        )
        val replay = ResponsesWindow(
            settings = settings, config = binding.config, protocol = binding.protocol, prefix = renderedPrefix,
            tools = toolSpecs, agent = agentId, epoch = revertClock.value,
            checkpointPosition = input.window.checkpoint?.position,
            privateInvalidThrough = settings.privateInvalidThrough,
            privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
        )
        return ProjectedWindow(evidence, replay, replay.project(evidence))
    }

    private suspend fun resolveBinding(
        settings: KodexAgentSettings,
        requireImage: Boolean,
        entry: BindingEntry,
        allowAwaitInitial: Boolean,
    ): ResponsesBinding {
        val config = settings.requireResponsesRunner().providerConfig
        fun unavailable(detail: String): Nothing = throw ProviderUnavailableException(
            config.providerId,
            "Responses $detail. Refresh the catalog and explicitly resume, or choose another model.",
        )
        val current = providerResolver?.invoke(config.providerId)?.takeIf {
            it.providerId == config.providerId && it.catalogIdentity != null && it.protocol != OpenAiResponsesProtocol.Unknown
        } ?: unavailable("provider or catalog unavailable")
        tryResolveResponsesBinding(settings, current, requireImage = requireImage)?.let { return it }
        val await = if (allowAwaitInitial) current.awaitInitial else null
        val target = if (await != null) {
            await()?.takeIf {
                it.catalogIdentity === current.catalogIdentity && it.providerId == current.providerId &&
                    it.protocol == current.protocol && it.privateBindingGeneration == current.privateBindingGeneration &&
                    it.target == current.target
            } ?: unavailable("connection changed during initial catalog refresh")
        } else current
        return resolveResponsesBinding(settings, target, requireImage = requireImage, entry = entry)
    }

    private suspend fun revalidateBinding(
        settings: KodexAgentSettings,
        expected: ResponsesBinding,
        requireImage: Boolean,
        entry: BindingEntry,
    ) {
        try {
            expected.requireSame(
                resolveResponsesBinding(settings, providerResolver?.invoke(expected.providerId), requireImage, entry),
            )
        } catch (failure: ProviderUnavailableException) {
            resetTurnSession()
            throw failure
        }
    }
}

internal class ResponsesAttemptEvidence {
    var visible: Boolean = false
        private set
    var terminal: ObservedResponseEvent? = null
        private set
    var conflict: Boolean = false
        private set

    fun observe(mapped: AgentStreamEvent) {
        val exposes = when (mapped) {
            is AgentStreamEvent.MessageStarted, is AgentStreamEvent.AgentMessageStarted,
            is AgentStreamEvent.ReasoningStarted, is AgentStreamEvent.ToolCallStarted,
            -> true
            is AgentStreamEvent.TextDelta -> mapped.delta.isNotEmpty()
            is AgentStreamEvent.TextReplace -> mapped.text.isNotEmpty()
            is AgentStreamEvent.ReasoningDelta -> mapped.delta.isNotEmpty()
            is AgentStreamEvent.ReasoningReplace -> mapped.text.isNotEmpty()
            is AgentStreamEvent.ToolInputDelta -> mapped.delta.isNotEmpty()
            is AgentStreamEvent.UnknownItem, is AgentStreamEvent.ToolStatusChanged,
            is AgentStreamEvent.ItemEnded, AgentStreamEvent.PartEnded,
            -> false
        }
        if (exposes) visible = true
    }

    /** Returns whether the current WebSocket connection must be reset due to duplicate terminals. */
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
    val sentPrivate: Boolean = false,
    val exitFacts: ResponsesExitFacts? = null,
) : IllegalStateException(exception), OpenAiSelfFormattedFailure {
    var exitSummary: String? = null
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    override val includesCauseSummary: Boolean get() = true

    val rejected: Boolean = !emittedVisibleOutput &&
        diagnostic != null &&
        exception !is OpenAiWebSocketFallbackException &&
        exception !is OpenAiWebSocketUnknownOutcomeException &&
        exception !is OpenAiResponseStreamIncompleteException &&
        diagnostic.httpStatus !in setOf(408, 409, 429) &&
        (diagnostic.httpStatus ?: 0) < 500 &&
        diagnostic.termination in setOf(
            OpenAiFailureTermination.HttpError,
            OpenAiFailureTermination.ResponseFailed,
            OpenAiFailureTermination.StreamError,
        ) && (diagnostic.termination != OpenAiFailureTermination.HttpError ||
            diagnostic.httpStatus?.let { it in 400..499 } == true)

    val retryable: Boolean = !emittedVisibleOutput &&
        mayResample &&
        exception !is OpenAiModerationBlockedException &&
        exception !is OpenAiWebSocketUnknownOutcomeException &&
        exception !is OpenAiResponseStreamIncompleteException &&
        (exception is OpenAiWebSocketFallbackException || (
            !diagnostic.blocksSpecialRecovery() &&
                !diagnostic.isExplicitMissingContinuationRejection() &&
                when {
                    diagnostic?.termination == OpenAiFailureTermination.HttpError -> diagnostic.isRetryableHttpFailure()
                    else -> when (val reason = diagnostic?.reason) {
                        null -> allowUnmappedRetry
                        else -> reason.isRetryableProtocolReason()
                    }
                }
            ))

    override val message: String
        get() = buildString {
            if (diagnostic != null) {
                append("Responses request failed: ")
                append(formatOpenAiFailureDiagnostic(diagnostic))
                when {
                    exception != null && exception !is OpenAiResponseStreamIncompleteException &&
                        exception !is OpenAiFailureDiagnosticCarrier ->
                        append(' ').append(openAiFailureSummary(exception, includeDiagnostics = false))
                    exception is OpenAiFailureDiagnosticCarrier &&
                        diagnostic.errorMessage.isNullOrBlank() && exception.cause != null ->
                        append(' ').append(openAiFailureSummary(exception.cause!!, includeDiagnostics = false))
                }
            } else {
                append("Responses request failed.")
                if (exception == null) append(" Stream ended without a terminal response event.")
                else append(' ').append(openAiFailureSummary(exception))
            }
        }
}

private fun ResponsesAttemptFailure.toSamplingFailure(now: Instant): SamplingFailure {
    if (emittedVisibleOutput) {
        return SamplingFailure(SamplingFailure.Kind.Rejected, exposed = true, retryAfterMs = null, cause = this)
    }
    if (exception is OpenAiModerationBlockedException ||
        exception is OpenAiWebSocketUnknownOutcomeException ||
        exception is OpenAiResponseStreamIncompleteException ||
        diagnostic.blocksSpecialRecovery()
    ) {
        return SamplingFailure(SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null, cause = this)
    }
    if (rejected && diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded) {
        return SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = this)
    }
    if (rejected && sentPrivate && isInvalidEncryptedContentFailure()) {
        return SamplingFailure(SamplingFailure.Kind.PrivateDataRejected, exposed = false, retryAfterMs = null, cause = this)
    }
    if (rejected &&
        ((usedTurnState && diagnostic.isInvalidTurnState()) ||
            (usedWebSocketContinuation && diagnostic.isExplicitPreviousResponseIdRejection()))
    ) {
        return SamplingFailure(SamplingFailure.Kind.PreviousIdRejected, exposed = false, retryAfterMs = null, cause = this)
    }
    if (retryable) {
        return SamplingFailure(
            SamplingFailure.Kind.Transient, exposed = false, retryAfterMs = retryAfter?.toRetryAfterMs(now), cause = this,
        )
    }
    return SamplingFailure(SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null, cause = this)
}

private fun Exception.toRemoteCompactionSamplingFailure(sentPrivate: Boolean, now: Instant): SamplingFailure {
    val diagnostic = (this as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
    val status = diagnostic?.httpStatus ?: (this as? OpenAiHttpStreamException)?.status
    val definiteRejected = this !is OpenAiRemoteCompactionV2StreamIncompleteException &&
        this !is OpenAiRemoteCompactionV2ProtocolException &&
        this !is OpenAiModerationBlockedException &&
        diagnostic != null && !diagnostic.blocksSpecialRecovery() &&
        status !in setOf(408, 409, 429) && (status ?: 0) < 500 &&
        diagnostic.termination in setOf(
            OpenAiFailureTermination.HttpError,
            OpenAiFailureTermination.ResponseFailed,
            OpenAiFailureTermination.StreamError,
        ) && (diagnostic.termination != OpenAiFailureTermination.HttpError || (status != null && status in 400..499))
    val kind = when {
        this is OpenAiModerationBlockedException || this is OpenAiRemoteCompactionV2StreamIncompleteException ||
            this is OpenAiRemoteCompactionV2ProtocolException || diagnostic.blocksSpecialRecovery() ->
            SamplingFailure.Kind.Rejected
        definiteRejected && diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded ->
            SamplingFailure.Kind.ContextLengthExceeded
        definiteRejected && sentPrivate && isInvalidEncryptedContentFailure() ->
            SamplingFailure.Kind.PrivateDataRejected
        this is OpenAiRetryableStreamException -> SamplingFailure.Kind.Transient
        diagnostic?.termination == OpenAiFailureTermination.HttpError && diagnostic.isRetryableHttpFailure() ->
            SamplingFailure.Kind.Transient
        this is OpenAiRemoteCompactionV2StreamFailureException &&
            diagnostic?.reason?.isRetryableProtocolReason() == true -> SamplingFailure.Kind.Transient
        else -> SamplingFailure.Kind.Rejected
    }
    val retryAfterMs = if (kind == SamplingFailure.Kind.Transient) {
        ((this as? OpenAiRetryableStreamException)?.retryAfter ?: (this as? OpenAiHttpStreamException)?.retryAfter)
            ?.toRetryAfterMs(now)
    } else null
    return SamplingFailure(kind = kind, exposed = false, retryAfterMs = retryAfterMs, cause = this)
}

internal fun OpenAiFailureDiagnostic?.blocksSpecialRecovery(): Boolean = this != null && (
    httpStatus in setOf(401, 403) ||
        reason == OpenAiFailureReason.InsufficientQuota ||
        reason == OpenAiFailureReason.SpendLimitExceeded
    )

private fun OpenAiFailureDiagnostic?.isInvalidTurnState(): Boolean =
    this != null && (errorCode == "invalid_turn_state" || errorType == "invalid_turn_state") &&
        httpStatus !in setOf(408, 409, 429) && httpStatus !in 500..599 && !blocksSpecialRecovery()

private fun OpenAiFailureDiagnostic?.isExplicitPreviousResponseIdRejection(): Boolean =
    this != null && httpStatus !in setOf(408, 409, 429) && httpStatus !in 500..599 && !blocksSpecialRecovery() && (
        listOf(errorCode, errorType).any {
            it in setOf("previous_response_not_found", "invalid_previous_response_id", "response_not_found")
        } || (errorParam == "previous_response_id" && httpStatus in setOf(400, 404)) ||
            isObservedCodelessInvalidPreviousResponseId()
        )

private fun OpenAiFailureDiagnostic?.isExplicitMissingContinuationRejection(): Boolean =
    isInvalidTurnState() || isExplicitPreviousResponseIdRejection()

internal fun List<ResponseItem>.containsPrivateInput(): Boolean = any {
    it is ResponseItem.Compaction || it is ResponseItem.Reasoning && !it.encryptedContent.isNullOrBlank()
}

internal fun OpenAiResponsesDispatch.sentPrivateInput(selection: OpenAiResponsesWireSelection?): Boolean =
    when {
        requestMode == OpenAiResponsesRequestMode.Incremental && usedPreviousResponseId &&
            transport == OpenAiResponsesTransport.WebSocketV2 ->
            (selection as? OpenAiResponsesWireSelection.Incremental)?.deltaInput?.containsPrivateInput() == true
        requestMode != OpenAiResponsesRequestMode.Full || usedPreviousResponseId -> false
        transport == OpenAiResponsesTransport.HttpSse || selection === OpenAiResponsesWireSelection.Full ->
            fullRequest.input.containsPrivateInput()
        else -> false
    }

internal fun Throwable.isInvalidEncryptedContentFailure(): Boolean {
    var rejected = false
    var current: Throwable? = this
    while (current != null) {
        if (current.isNonSamplingEscape() ||
            current is OpenAiWebSocketFallbackException ||
            current is OpenAiWebSocketUnknownOutcomeException ||
            current is OpenAiResponseStreamIncompleteException ||
            current is OpenAiRemoteCompactionV2StreamIncompleteException ||
            (current is ResponsesAttemptFailure && !current.rejected)
        ) return false
        val diagnostic = (current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        if (diagnostic != null) {
            if (diagnostic.blocksSpecialRecovery() || diagnostic.httpStatus in setOf(408, 409, 429) ||
                (diagnostic.httpStatus ?: 0) >= 500 ||
                diagnostic.termination !in setOf(
                    OpenAiFailureTermination.HttpError, OpenAiFailureTermination.StreamError, OpenAiFailureTermination.ResponseFailed,
                ) || (diagnostic.termination == OpenAiFailureTermination.HttpError && diagnostic.httpStatus !in 400..499) ||
                (diagnostic.reason != null && diagnostic.reason != OpenAiFailureReason.InvalidEncryptedContent)
            ) return false
            if (diagnostic.reason != OpenAiFailureReason.InvalidEncryptedContent &&
                diagnostic.errorCode != "invalid_encrypted_content" && diagnostic.errorType != "invalid_encrypted_content"
            ) return false
            rejected = true
        }
        current = current.cause?.takeIf { it !== current }
    }
    return rejected
}

private fun Throwable.isNonSamplingEscape(): Boolean =
    this is CancellationException || this is ProviderUnavailableException || this is RecoverableTurnInterruptionException ||
        this is MainTrackFrontierMismatchException || this is RevertClockMismatchException || this is PositionChanged ||
        this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException ||
        this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || this is RejectedControl ||
        isProviderWriteOwnershipLost()

private fun OpenAiRetryAfter.toRetryAfterMs(now: Instant): Long = when (this) {
    is OpenAiRetryAfter.Delay -> duration.coerceAtLeast(Duration.ZERO).inWholeMilliseconds
    is OpenAiRetryAfter.Until -> (instant - now).coerceAtLeast(Duration.ZERO).inWholeMilliseconds
}

private fun ResponsesStreamEvent.eventResponseIdOrNull(): String? = when (this) {
    is ResponsesStreamEvent.Metadata -> responseId
    is ResponsesStreamEvent.Created -> response.id
    is ResponsesStreamEvent.InProgress -> response.id
    is ResponsesStreamEvent.Completed -> response.id
    is ResponsesStreamEvent.Failed -> response.id
    is ResponsesStreamEvent.Incomplete -> response.id
    is ResponsesStreamEvent.Error -> responseId
    else -> null
}?.takeIf(String::isNotBlank)

private fun ProviderExecutionTarget.turnScopeIdentity(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    config: LlmConfig.Responses,
): ResponsesTurnScopeIdentity = ResponsesTurnScopeIdentity(
    endpoint = target.baseUrl.trim().trimEnd('/'),
    providerId = config.providerId,
    accountId = target.chatGptAccountId?.takeIf(String::isNotBlank),
    protocol = protocol,
    windowId = settings.windowId,
    cwd = settings.cwd,
    revertClock = frontier.revertClock.value,
    turnClock = frontier.turnClock.value,
    credentialDigest = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(target.bearerToken.toByteArray()),
    ),
    turnId = settings.turnId,
    model = config.model.value,
    catalogIdentity = catalogIdentity?.let(::CatalogIdentityKey),
    privateBindingGeneration = privateBindingGeneration,
)

private fun fallbackThreadId(agentId: AgentId, settings: KodexAgentSettings): String =
    agentId.toString().ifBlank { settings.windowId }

private fun KodexAgentSettings.requireResponsesRunner(): AgentRunnerSettings.Responses =
    requireNotNull(runner as? AgentRunnerSettings.Responses) {
        "ResponsesLlmProvider requires AgentRunnerSettings.Responses."
    }

private fun pendingEmptyResolver(window: ModelWindow, pending: PendingBoundary): (Long) -> Boolean {
    val suffixPending = window.suffix.filter { it.commit is Snapshot.PendingTools }
    return { groupIndex ->
        val inSuffix = suffixPending.lastOrNull { it.commitIndex <= groupIndex }?.commit as? Snapshot.PendingTools
        if (inSuffix != null) inSuffix.items.isEmpty()
        else {
            val pos = pending.position
            if (pos != null && pos.commitIndex <= groupIndex) pending.items.isEmpty() else true
        }
    }
}

internal data class CompletedAttempt(
    val response: Response,
    val items: List<ResponseItem.HistoryItem>,
    val observed: ObservedResponseCompletion?,
    val estimatedTokens: Long?,
    val headers: OpenAiResponseHeaders?,
    val requestTurnState: String?,
    val windowId: String,
    val confirmedTurnState: String?,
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
    fun requestMeta(
        retries: Int,
        diagnostics: TokenCountDiagnostics,
        privateBinding: CompactionPrivateBinding? = null,
    ): LlmRequestMeta? {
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
            privateBinding = privateBinding,
        )
    }
}

private fun List<ContentItem>.hasReadableContent(): Boolean = any { part ->
    when (part) {
        is ContentItem.InputText -> part.text.isNotBlank()
        is ContentItem.OutputText -> part.text.isNotBlank()
        is ContentItem.InputImage -> part.imageUrl.isNotBlank()
    }
}

private fun ResponseItem.Reasoning.hasSemanticContent(): Boolean =
    !encryptedContent.isNullOrBlank() ||
        summary.any { (it as? ReasoningItemReasoningSummary.SummaryText)?.text?.isNotBlank() == true } ||
        content.orEmpty().any {
            when (it) {
                is ReasoningItemContent.ReasoningText -> it.text.isNotBlank()
                is ReasoningItemContent.Text -> it.text.isNotBlank()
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
    var hasSemanticOutput = false
    val policy = protocol.policy
    for ((index, raw) in items.withIndex()) {
        val item = policy.output(raw, index, tools)
        when (item) {
            is ResponseItem.Message -> when (item.role) {
                MessageRole.User -> error("Unexpected user message in Responses output.")
                MessageRole.Developer -> error("Unexpected developer output.")
                MessageRole.Assistant -> {
                    commits += AssistantMessage.Commentary(item.content, item.id)
                    val hasContent = item.content.hasReadableContent()
                    if (hasContent) hasSemanticOutput = true
                    val explicitFinal = when (item.phase) {
                        null -> false
                        MessagePhase.FinalAnswer -> true
                        MessagePhase.Commentary -> null
                    }
                    candidate = if (hasContent && explicitFinal != null) commits.lastIndex to explicitFinal else null
                }
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            }
            is ResponseItem.AgentMessage -> error("Unexpected agent message output.")
            is ResponseItem.Reasoning -> {
                commits += StableReasoning(item)
                if (item.hasSemanticContent()) hasSemanticOutput = true
                val isOpaque = !item.encryptedContent.isNullOrBlank() &&
                    item.summary.isEmpty() && item.content.isNullOrEmpty()
                if (!isOpaque && candidate?.second != true) candidate = null
            }
            is ResponseItem.WebSearchCall -> {
                commits += StableWebSearchCall(item)
                hasSemanticOutput = true
                candidate = null
            }
            is ResponseItem.ImageGenerationCall -> {
                commits += StableImageGenerationCall(item)
                hasSemanticOutput = true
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
                hasSemanticOutput = true
                search = null
                candidate = null
            }
            else -> error("Unexpected Responses output item: ${item::class.simpleName}.")
        }
    }
    check(search == null) { "Server tool-search call completed without an output." }
    check(hasSemanticOutput || pending.isNotEmpty()) { "Responses completed with no semantic output." }
    if (endsTurn && pending.isEmpty()) {
        val finalIndex = candidate?.first
        if (finalIndex != null) {
            val message = commits[finalIndex] as AssistantMessage
            commits[finalIndex] = AssistantMessage.Final(message.content, message.id, MessagePhase.FinalAnswer)
        }
        if (commits.lastOrNull() !is AssistantMessage.Final) {
            // The provider closed the turn with genuine non-final output (e.g. hosted tool/reasoning/commentary).
            // Preserve the real output ordering and finish without fabricating AssistantMessage.Final.
            commits += Completed.Success
        }
    }
    return commits to pending
}
