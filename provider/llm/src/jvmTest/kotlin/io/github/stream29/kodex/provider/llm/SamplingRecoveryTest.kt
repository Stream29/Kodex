package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.provider.llm.gemini.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import javax.net.ssl.SSLSession
import kotlin.test.*

val samplingRecoveryTest by testSuite {
    test("SamplingFailure retryable predicate is strictly unexposed transient and rejects negative Retry-After") {
        for (kind in SamplingFailure.Kind.entries) {
            for (exposed in listOf(false, true)) {
                val failure = SamplingFailure(kind, exposed, retryAfterMs = 100L, cause = IllegalStateException("x"))
                assertEquals(!exposed && kind == SamplingFailure.Kind.Transient, failure.retryable, "$kind exposed=$exposed")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            SamplingFailure(SamplingFailure.Kind.Transient, exposed = false, retryAfterMs = -1L, cause = IllegalStateException("neg"))
        }
    }

    test("Gemini HTTP and transport failure classification covers 300..599 and exposed output downgrades retryability") {
        val transientStatuses = setOf(408, 429) + (500..599)
        for (status in 300..599) {
            val failure = geminiRejected(null, status, hasPrevious = true)
            assertEquals(status in transientStatuses, failure.transient != null, "HTTP $status")
            if (status in transientStatuses) {
                assertEquals(GeminiInteractionsErrorKind.OUTCOME_UNKNOWN, failure.kind, "HTTP $status")
            } else {
                assertEquals(GeminiInteractionsErrorKind.REQUEST_REJECTED, failure.kind, "HTTP $status")
            }
        }
        val prevErr = buildJsonObject { put("code", "previous_interaction_not_found") }
        assertEquals(GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED, geminiRejected(prevErr, 404, hasPrevious = true).kind)
        assertEquals(GeminiInteractionsErrorKind.REQUEST_REJECTED, geminiRejected(prevErr, 404, hasPrevious = false).kind)
        val ctxErr = buildJsonObject { put("code", "context_length_exceeded") }
        assertEquals(GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED, geminiRejected(ctxErr, 400, hasPrevious = false).kind)

        val settings = testGeminiSettings()
        val modelSlug = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model
        val target = GeminiExecutionTarget(
            "gemini", "test-key", store = false,
            baseModels = listOf(ModelInfo(slug = modelSlug, displayName = "model", contextWindow = 16_384L)),
            catalogIdentity = Any(),
            privateBindingGeneration = "gen-1",
        )
        val storage = InMemoryKodexAgentStorage(settings, AgentId(77))
        storage.appendTestCommits(testUserMessage("ping"))
        val owner = TestTurnOwner(storage, OracleClock).also { it.acquire() }
        val input = owner.modelInput()

        suspend fun sampleWith(handler: (HttpRequest) -> HttpResponse<InputStream>): SamplingFailure {
            val provider = GeminiLlmProvider(
                agentId = AgentId(77),
                toolSpecs = emptyList(),
                authority = testProviderAuthority(),
                resolveTarget = { id -> target.takeIf { it.providerId == id } },
                clock = OracleClock,
                client = GeminiInteractionsClient(send = handler),
            )
            return withContext(Dispatchers.Default) {
                assertFailsWith<SamplingFailure> {
                    provider.sampleOnce(input, ProviderStreamSink {})
                }
            }
        }

        val rateLimited = sampleWith { req ->
            stubHttpResponse(req, 429, "", mapOf("Retry-After" to listOf("9")))
        }
        assertEquals(SamplingFailure.Kind.Transient, rateLimited.kind)
        assertFalse(rateLimited.exposed)
        assertTrue(rateLimited.retryable)
        assertEquals(9_000L, rateLimited.retryAfterMs)

        val badRequest = sampleWith { req ->
            stubHttpResponse(req, 400, """{"error":{"code":"invalid_argument"}}""")
        }
        assertEquals(SamplingFailure.Kind.Rejected, badRequest.kind)
        assertFalse(badRequest.retryable)

        val overflow = sampleWith { req ->
            stubHttpResponse(req, 400, """{"error":{"code":"context_length_exceeded"}}""")
        }
        assertEquals(SamplingFailure.Kind.ContextLengthExceeded, overflow.kind)
        assertFalse(overflow.retryable)

        val transport = sampleWith { throw IOException("reset by peer") }
        assertEquals(SamplingFailure.Kind.Transient, transport.kind)
        assertTrue(transport.retryable)

        val exposedMidStream = sampleWith { req ->
            val body = object : InputStream() {
                private val prefix = (
                    "data: {\"event_type\":\"step.start\",\"index\":0,\"step\":{\"type\":\"model_output\",\"content\":[{\"type\":\"text\",\"text\":\"partial\"}]}}\n\n"
                    ).toByteArray()
                private var pos = 0
                override fun read(): Int {
                    if (pos < prefix.size) return prefix[pos++].toInt() and 0xFF
                    throw IOException("dropped mid-stream")
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (pos < prefix.size) {
                        val count = minOf(len, prefix.size - pos)
                        prefix.copyInto(b, off, pos, pos + count)
                        pos += count
                        return count
                    }
                    throw IOException("dropped mid-stream")
                }
            }
            stubHttpResponse(req, 200, body, mapOf("Content-Type" to listOf("text/event-stream")))
        }
        assertTrue(exposedMidStream.exposed)
        assertFalse(exposedMidStream.retryable)
        assertNull(exposedMidStream.retryAfterMs)
    }

    test("planFailureDowngrade enforces RL33 4-tier ladder across Responses, Gemini, and ACP") {
        val agentId = AgentId(88)
        val modelId = OpenAiModelId("gpt-5")
        val codexSettings = testCodexSettings()
        val codexTarget = ProviderExecutionTarget(
            providerId = "test-provider",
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
            privateBindingGeneration = "gen-1",
        )
        val geminiSettings = testGeminiSettings()
        val geminiSlug = (geminiSettings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model
        val geminiTarget = GeminiExecutionTarget(
            "gemini", "test-key", store = true,
            baseModels = listOf(ModelInfo(slug = geminiSlug, displayName = "Gemini", contextWindow = 16_384L)),
            catalogIdentity = Any(),
            privateBindingGeneration = "gen-1",
        )
        val planner = createWindowPlanner(
            toolSpecs = emptyList(),
            providerResolver = { id -> codexTarget.takeIf { it.providerId == id } },
            geminiProviderResolver = { id -> geminiTarget.takeIf { it.providerId == id } },
        )

        // Responses: exposed or transient/rejected always refuse; PreviousIdRejected revokes once; ContextLengthExceeded shrinks.
        val respStorage = InMemoryKodexAgentStorage(codexSettings, agentId)
        val respOwner = TestTurnOwner(respStorage).also { it.acquire() }
        respStorage.appendTestCommits(testUserMessage("history ".repeat(400)))
        respStorage.appendTestCommits(testAssistantMessage("answer ".repeat(200)), observation("r-1", "Success"))
        respStorage.appendTestCommits(testUserMessage("next"))
        val respInput = respOwner.modelInput()
        for (kind in SamplingFailure.Kind.entries) {
            assertIs<LocalCompactionPlan.Refused>(
                planner.planFailureDowngrade(
                    agentId, respInput,
                    SamplingFailure(kind, exposed = true, retryAfterMs = null, cause = IllegalStateException("exposed")),
                    sentCost = 500L,
                ),
            )
        }
        for (kind in listOf(SamplingFailure.Kind.Transient, SamplingFailure.Kind.Rejected)) {
            assertIs<LocalCompactionPlan.Refused>(
                planner.planFailureDowngrade(
                    agentId, respInput,
                    SamplingFailure(kind, exposed = false, retryAfterMs = null, cause = IllegalStateException("ordinary")),
                    sentCost = 500L,
                ),
            )
        }
        val prevIdFailure = SamplingFailure(SamplingFailure.Kind.PreviousIdRejected, exposed = false, retryAfterMs = null, cause = IllegalStateException("missing"))
        val prevRevoke = assertIs<LocalCompactionPlan.RevokeOnly>(
            planner.planFailureDowngrade(agentId, respInput, prevIdFailure, sentCost = 500L, revokedOnce = false),
        )
        assertTrue(prevRevoke.dropPreviousId)
        assertIs<LocalCompactionPlan.Refused>(
            planner.planFailureDowngrade(agentId, respInput, prevIdFailure, sentCost = 500L, revokedOnce = true),
        )
        val overflowFailure = SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = IllegalStateException("overflow"))
        val shrunk = assertIs<LocalCompactionPlan.Selected>(
            planner.planFailureDowngrade(agentId, respInput, overflowFailure, sentCost = 10_000L),
        )
        assertIs<CompactionPoint.Handoff>(shrunk.checkpoint.artifact)
        assertTrue(shrunk.projectedCost < 10_000L)

        // Gemini: PreviousIdRejected revokes only when a valid stored continuation exists; ACP refuses PreviousIdRejected.
        val gemStorage = InMemoryKodexAgentStorage(geminiSettings, agentId)
        val gemOwner = TestTurnOwner(gemStorage).also { it.acquire() }
        gemStorage.appendTestCommits(testUserMessage("prompt"))
        val gemInputWithoutCursor = gemOwner.modelInput()
        assertIs<LocalCompactionPlan.Refused>(
            planner.planFailureDowngrade(agentId, gemInputWithoutCursor, prevIdFailure, sentCost = 500L),
        )
        val acpSettings = KodexAgentSettings(cwd = AgentCwd("env", "/repo"), runner = AgentRunnerSettings.fresh(LlmConfig.Acp("acp-1", emptyMap())))
        val acpStorage = InMemoryKodexAgentStorage(acpSettings, agentId)
        val acpOwner = TestTurnOwner(acpStorage).also { it.acquire() }
        acpStorage.appendTestCommits(testUserMessage("prompt"))
        assertIs<LocalCompactionPlan.Refused>(
            planner.planFailureDowngrade(agentId, acpOwner.modelInput(), prevIdFailure, sentCost = 500L),
        )
    }

    test("geminiRequestMeta preserves usage fallback when timing is absent and produces Response when measured") {
        val diag = observation("a", "Gemini:Success").diagnostics
        assertEquals(
            LlmRequestMeta.Usage(contextWindowTokens = 128),
            geminiRequestMeta(null, 1, null, null, 128, 0, diag),
        )
        val measured = assertIs<LlmRequestMeta.Response>(
            geminiRequestMeta(1_000_000L, 12L, 100L, null, 128L, 0, diag),
        )
        assertEquals(100L, measured.totalTokens)
        assertEquals(12L, measured.outputTokens)
        assertEquals(128L, measured.contextWindowTokens)
    }

    test("revert drops abandoned history and rejects stale revertClock fences on modelWindowAt") {
        val memory = testStateStorage()
        val keep = memory.appendTestCommits(testUserMessage("keep"))
        memory.appendTestCommits(observation("lost", "OutcomeUnconfirmed"))
        val stale = memory.currentMainTrackFrontier()
        memory.revertTo(stale.revertClock, stale.turnClock, keep, resume = false)
        assertFailsWith<RevertClockMismatchException> {
            memory.modelWindowAt(TimelineHead(stale.revertClock, keep), CommitType.entries.toSet())
        }
        val currentHead = memory.currentHead()
        val window = memory.modelWindowAt(currentHead, CommitType.entries.toSet())
        assertTrue(window.suffix.none { it.commit is StableResponsesObservation })
        assertTrue(window.suffix.any { it.commit == testUserMessage("keep") })
    }
}

private fun stubHttpResponse(
    request: HttpRequest,
    status: Int,
    body: String,
    headers: Map<String, List<String>> = emptyMap(),
): HttpResponse<InputStream> = stubHttpResponse(request, status, body.byteInputStream(), headers)

private fun stubHttpResponse(
    request: HttpRequest,
    status: Int,
    stream: InputStream,
    headers: Map<String, List<String>> = emptyMap(),
): HttpResponse<InputStream> = object : HttpResponse<InputStream> {
    override fun statusCode(): Int = status
    override fun request(): HttpRequest = request
    override fun previousResponse(): Optional<HttpResponse<InputStream>> = Optional.empty()
    override fun headers(): HttpHeaders = HttpHeaders.of(headers) { _, _ -> true }
    override fun body(): InputStream = stream
    override fun sslSession(): Optional<SSLSession> = Optional.empty()
    override fun uri() = request.uri()
    override fun version(): HttpClient.Version = HttpClient.Version.HTTP_2
}

private fun testCodexSettings(privateInvalidThrough: HistoryPosition? = null): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("env", "/repo"),
        runner = AgentRunnerSettings.fresh(
            LlmConfig.Codex("test-provider", OpenAiModelId("gpt-5"), ReasoningEffort.Medium),
        ),
        privateInvalidThrough = privateInvalidThrough,
    )

private fun observation(id: String, outcome: String) = StableResponsesObservation(TokenCountDiagnostics(
    responses = ResponsesRequestDiagnostics(id, "provider", "2026-12-20T00:00:00Z", 1, outcome, emptyList()),
))
