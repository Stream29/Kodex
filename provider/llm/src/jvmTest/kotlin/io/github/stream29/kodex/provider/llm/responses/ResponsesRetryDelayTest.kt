package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketFallbackException
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.provider.llm.OracleClock
import io.github.stream29.kodex.provider.llm.OracleTimestamp
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.SamplingFailure
import io.github.stream29.kodex.provider.llm.TestTurnOwner
import io.github.stream29.kodex.provider.llm.appendTestCommits
import io.github.stream29.kodex.provider.llm.testOpenAiClient
import io.github.stream29.kodex.provider.llm.testProviderAuthority
import io.github.stream29.kodex.provider.llm.testResponsesSettings
import io.github.stream29.kodex.provider.llm.testUserMessage
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val responsesRetryDelayTest by testSuite {
    test("sampleOnce converts transient Retry-After directives into non-negative SamplingFailure delays") {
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
        val storage = InMemoryKodexAgentStorage(settings, AgentId(91))
        storage.appendTestCommits(testUserMessage("hello"))
        val owner = TestTurnOwner(storage, OracleClock)
        owner.acquire()
        val input = owner.modelInput()
        val diag429 = OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 429)

        suspend fun sampleFailing(throwable: Throwable, emitPreviewFirst: Boolean = false): SamplingFailure {
            val client = testOpenAiClient(
                onCreateResponse = { _, beforeSend ->
                    flow {
                        beforeSend?.invoke()
                        if (emitPreviewFirst) {
                            emit(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "preview"))
                        }
                        throw throwable
                    }
                },
            )
            val provider = ResponsesLlmProvider(
                client = client,
                providerResolver = { id -> target.takeIf { it.providerId == id } },
                clock = OracleClock,
                agentId = AgentId(91),
                authority = testProviderAuthority(),
            )
            return try {
                assertFailsWith<SamplingFailure> {
                    provider.sampleOnce(input, ProviderStreamSink {})
                }
            } finally {
                provider.close()
            }
        }

        val cases = listOf(
            OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Delay(45.seconds)) to 45_000L,
            OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Delay((-5).seconds)) to 0L,
            OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Until(OracleTimestamp + 7.seconds)) to 7_000L,
            OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Until(OracleTimestamp - 3.seconds)) to 0L,
            OpenAiRetryableStreamException(diag429, retryAfter = null) to null,
            OpenAiWebSocketFallbackException("http_5xx", httpStatus = 503) to null,
        )
        for ((failure, expectedMs) in cases) {
            val sampling = sampleFailing(failure)
            assertEquals(SamplingFailure.Kind.Transient, sampling.kind)
            assertFalse(sampling.exposed)
            assertTrue(sampling.retryable)
            assertEquals(expectedMs, sampling.retryAfterMs)
        }

        val exposed = sampleFailing(
            OpenAiRetryableStreamException(diag429, retryAfter = OpenAiRetryAfter.Delay(12.seconds)),
            emitPreviewFirst = true,
        )
        assertEquals(SamplingFailure.Kind.Rejected, exposed.kind)
        assertTrue(exposed.exposed)
        assertFalse(exposed.retryable)
        assertNull(exposed.retryAfterMs)
    }
}
