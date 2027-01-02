package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.PendingBoundary
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketFallbackException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.openai.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val responsesLlmProviderRetryTest by testSuite {
    test("incremental rejection concerns only the dispatched delta; HTTP fallback uses the full request") {
        val native = ResponseItem.Compaction(encryptedContent = "native")
        val reasoning = ResponseItem.Reasoning(encryptedContent = "reasoning")
        val text = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("input")))
        val full = ResponsesApiRequest(model = OpenAiModelId("model"), input = listOf(native, reasoning, text))
        val incremental = OpenAiResponsesDispatch(
            OpenAiResponsesTransport.WebSocketV2, OpenAiResponsesRequestMode.Incremental, 1L, full, true,
        )
        val delta = OpenAiResponsesWireSelection.Incremental("id", listOf(text))
        assertFalse(incremental.sentPrivateInput(delta))
        assertFalse(incremental.sentPrivateInput(OpenAiResponsesWireSelection.Full))
        assertTrue(incremental.sentPrivateInput(delta.copy(deltaInput = listOf(reasoning, text))))
        val fallback = OpenAiResponsesDispatch(
            OpenAiResponsesTransport.HttpSse, OpenAiResponsesRequestMode.Full, null, full, false,
        )
        assertTrue(fallback.sentPrivateInput(delta))
    }

    test("a 429 Retry-After produces a transient SamplingFailure carrying the exact server delay") {
        val diag429 = OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 429)
        val attemptFailure = ResponsesAttemptFailure(
            diag429,
            mayResample = true,
            retryAfter = OpenAiRetryAfter.Delay(7.seconds),
        )
        assertFalse(attemptFailure.rejected)
        assertTrue(attemptFailure.retryable)

        val modelId = OpenAiModelId("gpt-5")
        val settings = testResponsesSettings(
            model = modelId,
            runner = AgentRunnerSettings.Responses(
                Recorded.Current(LlmConfig.Codex("codex", modelId, ReasoningEffort.Medium)),
            ),
        )
        val target = ProviderExecutionTarget(
            providerId = "codex",
            target = ProviderTarget("https://gateway.invalid", "fixture", protocol = OpenAiResponsesProtocol.CodexApi),
            compactionMode = ResponsesCompactionMode.LocalSummary(),
            baseModels = listOf(
                ModelInfo(
                    slug = modelId,
                    displayName = "GPT-5",
                    contextWindow = 16_384L,
                    supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
                ),
            ),
            catalogIdentity = Any(),
        )
        val storage = InMemoryKodexAgentStorage(settings, AgentId(92))
        storage.appendTestCommits(testUserMessage("prompt"))
        val owner = TestTurnOwner(storage, OracleClock).also { it.acquire() }
        val provider = ResponsesLlmProvider(
            client = testOpenAiClient(
                onCreateResponse = { _, beforeSend ->
                    flow {
                        beforeSend?.invoke()
                        throw OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Delay(7.seconds))
                    }
                },
            ),
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            clock = OracleClock,
            agentId = AgentId(92),
            authority = testProviderAuthority(),
        )
        try {
            val sampling = assertFailsWith<SamplingFailure> {
                provider.sampleOnce(owner.modelInput(), ProviderStreamSink {})
            }
            assertEquals(SamplingFailure.Kind.Transient, sampling.kind)
            assertFalse(sampling.exposed)
            assertTrue(sampling.retryable)
            assertEquals(7_000L, sampling.retryAfterMs)
        } finally {
            provider.close()
        }
    }

    test("visible output and completed items survive later unknown events") {
        val unknown = ResponsesStreamEvent.OutputItemAdded(1, ResponseItem.Other)
        val visible = ResponsesStreamEvent.OutputTextDelta("preview", 0, 0, "text")
        val done = ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Other)
        val diag400 = OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 400)
        val diag429 = OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 429)
        for ((events, unexposed) in listOf(
            listOf(unknown) to true,
            listOf(visible, unknown) to false,
            listOf(done, unknown) to false,
        )) {
            val mapper = ResponsesStreamEventMapper()
            val evidence = ResponsesAttemptEvidence()
            for (event in events) {
                mapper.map(event).forEach { evidence.observe(it) }
                evidence.observe(ObservedResponseEvent(event), false)
            }
            assertEquals(!unexposed, evidence.visible)
            val failure400 = ResponsesAttemptFailure(diag400, mayResample = true, emittedVisibleOutput = evidence.visible)
            assertEquals(unexposed, failure400.rejected)
            assertFalse(failure400.retryable)
            val failure429 = ResponsesAttemptFailure(diag429, mayResample = true, emittedVisibleOutput = evidence.visible)
            assertFalse(failure429.rejected)
            assertEquals(unexposed, failure429.retryable)
        }
    }

    test("HTTP rejection, resampling permission and special recovery are independent") {
        val http = OpenAiFailureTermination.HttpError
        for ((status, rejected, transient) in listOf(
            Triple(400, true, false),
            Triple(408, false, true),
            Triple(409, false, false),
            Triple(429, false, true),
            Triple(502, false, true),
        )) {
            val diagnostic = OpenAiFailureDiagnostic(http, status)
            for (allowed in listOf(false, true)) {
                val failure = ResponsesAttemptFailure(diagnostic, mayResample = allowed)
                assertEquals(rejected, failure.rejected)
                assertEquals(allowed && transient, failure.retryable)
            }
        }
        val wsFallback = ResponsesAttemptFailure(
            OpenAiFailureDiagnostic(OpenAiFailureTermination.TransportError),
            OpenAiWebSocketFallbackException("http_5xx", httpStatus = 503),
            mayResample = true,
        )
        assertFalse(wsFallback.rejected)
        assertTrue(wsFallback.retryable)
        val upstream = OpenAiFailureDiagnostic(http, 400, OpenAiFailureReason.ServerError, errorCode = "upstream_error")
        assertTrue(ResponsesAttemptFailure(upstream, mayResample = true).retryable)
        val encrypted = OpenAiFailureDiagnostic(http, 400, errorCode = "invalid_encrypted_content")
        assertFalse(encrypted.blocksSpecialRecovery())
        assertTrue(ResponsesAttemptFailure(encrypted).isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted.copy(errorCode = null, errorMessage = "invalid_encrypted_content"))
            .isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted.copy(reason = OpenAiFailureReason.ContextLengthExceeded))
            .isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted, emittedVisibleOutput = true).isInvalidEncryptedContentFailure())
        for (diagnostic in listOf(encrypted.copy(httpStatus = 401), encrypted.copy(httpStatus = 403),
            encrypted.copy(reason = OpenAiFailureReason.InsufficientQuota),
            encrypted.copy(reason = OpenAiFailureReason.SpendLimitExceeded))) {
            assertTrue(diagnostic.blocksSpecialRecovery())
            val failure = ResponsesAttemptFailure(diagnostic, mayResample = true)
            assertFalse(failure.retryable)
            assertFalse(failure.isInvalidEncryptedContentFailure())
        }
        val unknown = ResponsesAttemptFailure(encrypted, OpenAiWebSocketUnknownOutcomeException("frame", encrypted))
        assertFalse(unknown.rejected)
        assertFalse(unknown.retryable)
    }

    test("unsuccessful completions and conflicting WebSocket terminals cannot settle as success") {
        for ((response, termination) in listOf(
            Response("r", status = "failed") to OpenAiFailureTermination.ResponseFailed,
            Response("r", incompleteDetails = IncompleteDetails("server_error")) to OpenAiFailureTermination.ResponseIncomplete,
            Response("r", status = "cancelled") to OpenAiFailureTermination.StreamError,
        )) {
            assertEquals(termination, ResponsesStreamEvent.Completed(response).toFailureDiagnostic()?.termination)
        }
        val completed = ObservedResponseEvent(ResponsesStreamEvent.Completed(Response("r")))
        val failed = ObservedResponseEvent(ResponsesStreamEvent.Failed(FailedResponse(
            ResponseError(code = "server_error", message = "failed"))))
        for (other in listOf(completed, failed)) {
            val evidence = ResponsesAttemptEvidence()
            assertFalse(evidence.observe(completed, true))
            assertTrue(evidence.observe(other, true))
            assertTrue(evidence.conflict)
        }
    }

    test("only the staged candidate on the confirmed frontier and open generation becomes a baseline") {
        val settings = testResponsesSettings()
        val storage = testStateStorage()
        val (_, frontier) = storage.beginTurn()
        val preBoundary = storage.executionBoundary()
        val preHead = assertNotNull(preBoundary.head)
        val scope = ResponsesTurnScopeIdentity(
            "endpoint", "provider", null, OpenAiResponsesProtocol.ChatGptOAuth,
            "window", settings.cwd, frontier.revertClock.value, frontier.turnClock.value,
        )
        val u1 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("hi")))
        val u2 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("next")))
        val firstRequest = ResponsesApiRequest(model = OpenAiModelId("model"), input = listOf(u1), store = false)
        val nextRequest = firstRequest.copy(input = listOf(u1, u2))
        val summary = ResponsesRequestDiagnostics("req-1", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList())
        val receipt = StableResponsesObservation(TokenCountDiagnostics(responseId = "accepted", responses = summary))
        val committedParts = listOf<AgentCommit>(testAssistantMessage("ok"), receipt)
        val commitIndex = preHead.commitIndex + 1L
        val committedBoundary = ExecutionBoundary(
            frontier = frontier.copy(mainTrackIndex = commitIndex),
            head = HistoryPosition(commitIndex, committedParts.lastIndex),
            status = TurnStatus.Open,
            pending = PendingBoundary(null, emptyList()),
        )
        val committedWindow = ModelWindow(
            checkpoint = null,
            suffix = committedParts.mapIndexed { idx, part -> IndexedAgentCommit(commitIndex, part, partIndex = idx) },
        )
        val wsCandidate = ResponsesWsBaselineCandidate(3L, firstRequest, "accepted", emptyList())

        var wsOpen = true
        var wsGeneration = 3L
        val fakeTransport = object : OpenAiResponsesTurnSession {
            override val currentConnectionGeneration: Long get() = wsGeneration
            override val isConnectionOpen: Boolean get() = wsOpen
            override val isWebSocketDisabledForTurn: Boolean = false
            override fun resetConnection() { wsOpen = false }
            override fun close() { wsOpen = false }
            override suspend fun createResponse(
                model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
                previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice,
                parallelToolCalls: Boolean, reasoning: Reasoning, include: Set<ResponseInclude>,
                serviceTier: ServiceTier?, promptCacheKey: String?, text: TextControls,
                installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
                windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
                onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
                protocol: OpenAiResponsesProtocol,
                selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
                onDispatch: suspend (OpenAiResponsesDispatch) -> Unit, beforeSend: (suspend () -> Unit)?,
            ): Flow<ResponsesStreamEvent> = error("Unused")
        }
        val client = testOpenAiClient(onOpenTurnSession = { fakeTransport })

        fun candidateFor(token: Long) = ResponsesTurnCandidate(
            scopeIdentity = scope,
            requestToken = token,
            expectedFrontier = frontier,
            expectedHead = preHead,
            expectedCheckpoint = null,
            logicalRequestId = "req-1",
            responseId = "accepted",
            committedParts = committedParts,
            expectedToolCallIds = emptyList(),
            confirmedTurnState = "ts-1",
            wsBaseline = wsCandidate,
        )

        // Direct durability proof checks exact commit group, receipt, checkpoint, and frontier clocks.
        val directCandidate = candidateFor(1L)
        assertTrue(directCandidate.isDurablyCommittedIn(committedBoundary, committedWindow))
        assertFalse(directCandidate.isDurablyCommittedIn(preBoundary, ModelWindow(null, emptyList())))
        assertFalse(directCandidate.isDurablyCommittedIn(committedBoundary, ModelWindow(IndexedAgentCommit(1L, testCompactionPoint()), committedWindow.suffix)))
        assertFalse(directCandidate.copy(logicalRequestId = "other").isDurablyCommittedIn(committedBoundary, committedWindow))
        assertFalse(directCandidate.copy(expectedToolCallIds = listOf("missing-call")).isDurablyCommittedIn(committedBoundary, committedWindow))

        // Promotion succeeds iff scope, durable commit, and live WS generation all match.
        fun probePromotion(
            nextScope: ResponsesTurnScopeIdentity = scope,
            nextBoundary: ExecutionBoundary = committedBoundary,
            nextWindow: ModelWindow = committedWindow,
            openAfterStage: Boolean = true,
            genAfterStage: Long = 3L,
            stage: Boolean = true,
        ): Pair<String?, OpenAiResponsesWireSelection> {
            wsOpen = true
            wsGeneration = 3L
            val session = ResponsesTurnSession(client)
            return try {
                val t1 = session.beginRequest(scope, preBoundary, ModelWindow(null, emptyList()))
                assertNotNull(session.openOrBorrowTransportSession(OpenAiResponsesProtocol.ChatGptOAuth))
                if (stage) assertTrue(session.stageCandidate(candidateFor(t1)))
                wsOpen = openAfterStage
                wsGeneration = genAfterStage
                val t2 = session.beginRequest(nextScope, nextBoundary, nextWindow)
                val wire = session.selectWireRequest(t2, nextScope, OpenAiResponsesWebSocketContext(genAfterStage, true, nextRequest))
                session.turnStateFor(t2) to wire
            } finally {
                session.close()
            }
        }

        assertEquals(null to OpenAiResponsesWireSelection.Full, probePromotion(nextScope = scope.copy(privateBindingGeneration = "new")))
        assertEquals(null to OpenAiResponsesWireSelection.Full, probePromotion(stage = false))
        assertEquals("ts-1" to OpenAiResponsesWireSelection.Full, probePromotion(openAfterStage = false))
        assertEquals("ts-1" to OpenAiResponsesWireSelection.Full, probePromotion(genAfterStage = 5L))
        assertEquals(null to OpenAiResponsesWireSelection.Full, probePromotion(nextBoundary = preBoundary, nextWindow = ModelWindow(null, emptyList())))
        assertEquals("ts-1" to OpenAiResponsesWireSelection.Incremental("accepted", listOf(u2)), probePromotion())
    }

    test("flipping parallelToolCalls clears WS baseline for Full without disconnecting, blocks unproved commits, and resumes incremental with new id after commit proof") {
        val settings = testResponsesSettings()
        val storage = testStateStorage()
        val (_, frontier) = storage.beginTurn()
        val preBoundary = storage.executionBoundary()
        val preHead = assertNotNull(preBoundary.head)
        val scope = ResponsesTurnScopeIdentity(
            "endpoint", "provider", null, OpenAiResponsesProtocol.ChatGptOAuth,
            "window", settings.cwd, frontier.revertClock.value, frontier.turnClock.value,
        )
        val u1 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u1")))
        val o1 = ResponseItem.Message(
            id = ResponseItemId("m1"), role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("a1")), phase = MessagePhase.Commentary,
        )
        val u2 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u2")))
        val o2 = ResponseItem.Message(
            id = ResponseItemId("m2"), role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("a2")), phase = MessagePhase.Commentary,
        )
        val u3 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u3")))

        val summary1 = ResponsesRequestDiagnostics("req-1", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList())
        val receipt1 = StableResponsesObservation(TokenCountDiagnostics(responseId = "resp_1", responses = summary1))
        val parts1 = listOf<AgentCommit>(AssistantMessage.Commentary(o1.content, o1.id), receipt1)
        val commitIndex1 = preHead.commitIndex + 1L
        val boundary1 = ExecutionBoundary(
            frontier = frontier.copy(mainTrackIndex = commitIndex1),
            head = HistoryPosition(commitIndex1, parts1.lastIndex),
            status = TurnStatus.Open,
            pending = PendingBoundary(null, emptyList()),
        )
        val window1 = ModelWindow(
            checkpoint = null,
            suffix = parts1.mapIndexed { idx, part -> IndexedAgentCommit(commitIndex1, part, partIndex = idx) },
        )

        val summary2 = ResponsesRequestDiagnostics("req-2", "provider", "2026-12-20T00:00:01Z", 1, "Success", emptyList())
        val receipt2 = StableResponsesObservation(TokenCountDiagnostics(responseId = "resp_2", responses = summary2))
        val parts2 = listOf<AgentCommit>(AssistantMessage.Commentary(o2.content, o2.id), receipt2)
        val commitIndex2 = commitIndex1 + 1L
        val boundary2 = ExecutionBoundary(
            frontier = frontier.copy(mainTrackIndex = commitIndex2),
            head = HistoryPosition(commitIndex2, parts2.lastIndex),
            status = TurnStatus.Open,
            pending = PendingBoundary(null, emptyList()),
        )
        val window2 = ModelWindow(
            checkpoint = null,
            suffix = window1.suffix + parts2.mapIndexed { idx, part -> IndexedAgentCommit(commitIndex2, part, partIndex = idx) },
        )

        for (initialParallel in listOf(false, true)) {
            val flippedParallel = !initialParallel
            val req1 = ResponsesApiRequest(
                model = OpenAiModelId("model"), input = listOf(u1), store = false, parallelToolCalls = initialParallel,
            )
            val req2Same = req1.copy(input = listOf(u1, o1, u2))
            val req2Flipped = req2Same.copy(parallelToolCalls = flippedParallel)
            val req3SameFlipped = req2Flipped.copy(input = listOf(u1, o1, u2, o2, u3))
            val req3EmptySuffix = req2Flipped.copy(input = listOf(u1, o1, u2, o2))

            fun runBranch(proveSecondCommit: Boolean, verifyControlOnly: Boolean = false) {
                var wsOpen = true
                val wsGeneration = 3L
                var openCalls = 0
                var resetCalls = 0
                var closeCalls = 0
                val observedTransport = object : OpenAiResponsesTurnSession {
                    override val currentConnectionGeneration: Long get() = wsGeneration
                    override val isConnectionOpen: Boolean get() = wsOpen
                    override val isWebSocketDisabledForTurn: Boolean = false
                    override fun resetConnection() {
                        resetCalls++
                        wsOpen = false
                    }
                    override fun close() {
                        closeCalls++
                        wsOpen = false
                    }
                    override suspend fun createResponse(
                        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
                        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice,
                        parallelToolCalls: Boolean, reasoning: Reasoning, include: Set<ResponseInclude>,
                        serviceTier: ServiceTier?, promptCacheKey: String?, text: TextControls,
                        installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
                        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
                        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
                        protocol: OpenAiResponsesProtocol,
                        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
                        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit, beforeSend: (suspend () -> Unit)?,
                    ): Flow<ResponsesStreamEvent> = error("Unused")
                }
                val client = testOpenAiClient(onOpenTurnSession = { openCalls++; observedTransport })
                val session = ResponsesTurnSession(client)
                try {
                    val t1 = session.beginRequest(scope, preBoundary, ModelWindow(null, emptyList()))
                    assertNotNull(session.openOrBorrowTransportSession(OpenAiResponsesProtocol.ChatGptOAuth))
                    assertTrue(
                        session.stageCandidate(
                            ResponsesTurnCandidate(
                                scopeIdentity = scope, requestToken = t1, expectedFrontier = frontier,
                                expectedHead = preHead, expectedCheckpoint = null, logicalRequestId = "req-1",
                                responseId = "resp_1", committedParts = parts1, expectedToolCallIds = emptyList(),
                                confirmedTurnState = "ts-1",
                                wsBaseline = ResponsesWsBaselineCandidate(wsGeneration, req1, "resp_1", listOf(o1)),
                            ),
                        ),
                    )

                    val t2 = session.beginRequest(scope, boundary1, window1)
                    assertEquals("ts-1", session.turnStateFor(t2))
                    if (verifyControlOnly) {
                        assertEquals(
                            OpenAiResponsesWireSelection.Incremental("resp_1", listOf(u2)),
                            session.selectWireRequest(t2, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req2Same)),
                        )
                    } else {
                        // Flipping only parallelToolCalls selects Full and clears the baseline without disconnecting or retrying.
                        assertEquals(
                            OpenAiResponsesWireSelection.Full,
                            session.selectWireRequest(t2, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req2Flipped)),
                        )
                        assertEquals(
                            OpenAiResponsesWireSelection.Full,
                            session.selectWireRequest(t2, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req2Same)),
                        )
                        assertTrue(wsOpen)
                        assertEquals(1, openCalls)
                        assertEquals(0, resetCalls)
                        assertEquals(0, closeCalls)
                        assertFalse(session.isWebSocketDisabledForTurn)

                        assertTrue(
                            session.stageCandidate(
                                ResponsesTurnCandidate(
                                    scopeIdentity = scope, requestToken = t2, expectedFrontier = boundary1.frontier,
                                    expectedHead = boundary1.head, expectedCheckpoint = null, logicalRequestId = "req-2",
                                    responseId = "resp_2", committedParts = parts2, expectedToolCallIds = emptyList(),
                                    confirmedTurnState = "ts-2",
                                    wsBaseline = ResponsesWsBaselineCandidate(wsGeneration, req2Flipped, "resp_2", listOf(o2)),
                                ),
                            ),
                        )

                        if (!proveSecondCommit) {
                            val t3Unproved = session.beginRequest(scope, boundary1, window1)
                            assertNull(session.turnStateFor(t3Unproved))
                            assertEquals(
                                OpenAiResponsesWireSelection.Full,
                                session.selectWireRequest(t3Unproved, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req3SameFlipped)),
                            )
                        } else {
                            val t3Confirmed = session.beginRequest(scope, boundary2, window2)
                            assertEquals("ts-2", session.turnStateFor(t3Confirmed))
                            assertEquals(
                                OpenAiResponsesWireSelection.Incremental("resp_2", listOf(u3)),
                                session.selectWireRequest(t3Confirmed, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req3SameFlipped)),
                            )
                            assertEquals(
                                OpenAiResponsesWireSelection.Full,
                                session.selectWireRequest(t3Confirmed, scope, OpenAiResponsesWebSocketContext(wsGeneration, true, req3EmptySuffix)),
                            )
                        }
                    }
                    assertTrue(wsOpen)
                    assertEquals(1, openCalls)
                    assertEquals(0, resetCalls)
                    assertEquals(0, closeCalls)
                    assertFalse(session.isWebSocketDisabledForTurn)
                } finally {
                    session.close()
                }
                assertEquals(1, closeCalls)
            }

            runBranch(proveSecondCommit = false, verifyControlOnly = true)
            runBranch(proveSecondCommit = false)
            runBranch(proveSecondCommit = true)
        }
    }

    test("partial counts select one success receipt without gating completion diagnostics on timing") {
        val removals = mapOf("prefix_mismatch" to 2L)
        val timed = ObservedResponseCompletion(1.milliseconds, 100, 500, 42, removals)
        val untimed = timed.copy(elapsed = null)
        val sample = LlmRequestMeta.Response(500, 1_000_000, 100, ttftNanoseconds = 42)
        val text = Response("r", model = "served", serviceTier = "raw", outputText = "text")
        val summary = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList())
        val success = TokenCountDiagnostics(
            turnId = "turn", windowId = "thread:0", requestedModel = "test-model",
            requestedReasoningEffort = "medium", requestedServiceTier = null,
            responseId = "r", requestId = "request", model = "served", serviceTier = "raw",
            turnStateSent = false, turnStateReceived = false, turnStateAdopted = false,
            reasoningRemovals = removals, responses = summary,
        )
        val settings = testResponsesSettings().copy(threadId = "thread", turnId = "turn", windowId = "local")
        fun checkReceipt(observed: ObservedResponseCompletion?, meta: LlmRequestMeta?,
                         response: Response = text, diagnostics: TokenCountDiagnostics = success, retries: Int = 0) {
            val attempt = CompletedAttempt(response, emptyList(), observed, ResponseOutputEstimate().estimatedTokens(response),
                OpenAiResponseHeaders(null, "request"), null, "thread:0", null)
            val actual = attempt.diagnostics(
                settings,
                (settings.responsesRunner.providerConfig as Recorded.Current).value,
                summary,
            )
            val producedMeta = attempt.requestMeta(retries, actual)
            val produced = listOfNotNull(
                producedMeta,
                if (producedMeta !is LlmRequestMeta.Response) StableResponsesObservation(actual) else null,
            )
            val expected = if (meta is LlmRequestMeta.Response) listOf(meta.copy(diagnostics = diagnostics))
                else listOfNotNull(meta, StableResponsesObservation(diagnostics))
            assertEquals(expected, produced)
        }
        checkReceipt(timed, sample)
        checkReceipt(timed, sample.copy(retries = 1), retries = 1)
        checkReceipt(timed.copy(reportedOutputTokens = 0), sample.copy(outputTokens = 0))
        checkReceipt(timed.copy(reportedOutputTokens = null), sample.copy(outputTokens = 1))
        checkReceipt(timed.copy(reportedOutputTokens = -1), LlmRequestMeta.Usage(500))
        checkReceipt(timed.copy(reportedTotalTokens = null), sample.copy(totalTokens = null))
        checkReceipt(timed.copy(reportedTotalTokens = -1), sample.copy(totalTokens = null))
        checkReceipt(untimed, LlmRequestMeta.Usage(500))
        checkReceipt(untimed.copy(reportedTotalTokens = -1), null)
        checkReceipt(untimed.copy(reportedTotalTokens = null, reasoningRemovals = emptyMap()), null,
            text.copy(id = " "), success.copy(responseId = null, reasoningRemovals = null))
        checkReceipt(timed.copy(reportedOutputTokens = null), LlmRequestMeta.Usage(500), text.copy(outputText = null))
        checkReceipt(null, null, diagnostics = success.copy(reasoningRemovals = null))
    }
}
