package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.IncompleteResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.test.InMemoryOpenAiAuthStore
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.ktorclientext.SseCompatibility
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

private val OpenAiPropertySeeds: List<Long> = listOf(
    0L,
    1L,
    -1L,
    42L,
    101L,
    256L,
    1337L,
    31337L,
    20261211L,
    0x5eedL,
    999_983L,
    -20261211L,
)

private val SeedOverrideFromEnv: Long? = System.getenv("KODEX_TEST_SEED")?.toLongOrNull()

private fun <Input> TestSuiteScope.registerOpenAiPropertySuite(
    name: String,
    edgeCases: Map<String, Input> = emptyMap(),
    seeds: List<Long> = OpenAiPropertySeeds,
    seedOverride: Long? = SeedOverrideFromEnv,
    shrinkLimit: Int = 256,
    generate: (Random) -> Input,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String = { it.toString() },
    check: suspend (Input) -> Unit,
) {
    val selectedSeeds = seedOverride?.let(::listOf) ?: seeds.distinct()
    testSuite(name) {
        if (seedOverride == null) {
            for ((label, input) in edgeCases) {
                test("edge $label") {
                    runOpenAiShrinkingProperty(
                        reproduction = "edge case: $label",
                        original = input,
                        shrinkLimit = shrinkLimit,
                        shrink = shrink,
                        render = render,
                        check = check,
                    )
                }
            }
        }
        for (seed in selectedSeeds) {
            test("seed $seed") {
                runOpenAiShrinkingProperty(
                    reproduction = "KODEX_TEST_SEED=$seed",
                    original = generate(Random(seed)),
                    shrinkLimit = shrinkLimit,
                    shrink = shrink,
                    render = render,
                    check = check,
                )
            }
        }
    }
}

private suspend fun <Input> runOpenAiShrinkingProperty(
    reproduction: String,
    original: Input,
    shrinkLimit: Int,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String,
    check: suspend (Input) -> Unit,
) {
    val originalFailure = captureOpenAiPropertyFailure { check(original) } ?: return
    var current = original
    var failure = originalFailure
    var remaining = shrinkLimit
    var exhausted = false
    search@ while (true) {
        for (candidate in shrink(current)) {
            if (remaining == 0) {
                exhausted = true
                break@search
            }
            remaining -= 1
            if (candidate == current) continue
            val candidateFailure = captureOpenAiPropertyFailure { check(candidate) }
            if (candidateFailure != null && candidateFailure::class == originalFailure::class) {
                current = candidate
                failure = candidateFailure
                continue@search
            }
        }
        break
    }
    throw AssertionError(
        buildString {
            appendLine("Property failed ($reproduction)")
            appendLine("Original input: ${render(original)}")
            val label = if (exhausted) "Best shrunk counterexample (shrink limit reached)" else "Minimal shrunk counterexample"
            appendLine("$label: ${render(current)}")
            append("Failure: $failure")
        },
        originalFailure,
    )
}

private suspend inline fun captureOpenAiPropertyFailure(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: AssertionError) {
        error
    } catch (error: Exception) {
        error
    }

// --- Deterministic test clock, chunked SSE byte feeder, and transport observer ---

private class DeterministicFrameClock(
    private val step: Duration = 100.microseconds,
) : TimeSource.WithComparableMarks {
    private val source = TestTimeSource()
    override fun markNow(): ComparableTimeMark {
        val mark = source.markNow()
        source += step
        return mark
    }
}

private class RecordingTransportObserver : OpenAiTransportObserver {
    var finalOutcome: OpenAiCallOutcome? = null
        private set
    var finalUsage: TokenUsage? = null
        private set
    val attemptResults: MutableList<OpenAiAttemptResult> = mutableListOf()

    override fun start(request: OpenAiRequestShape): OpenAiCallObservation = object : OpenAiCallObservation {
        override fun startAttempt(number: Int): OpenAiAttemptObservation = object : OpenAiAttemptObservation {
            override fun stage(stage: OpenAiAttemptStage) = Unit
            override fun finish(result: OpenAiAttemptResult) {
                attemptResults += result
            }
        }

        override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) {
            finalOutcome = outcome
            finalUsage = usage
        }
    }
}

private data class MidStreamFailure(val afterBytes: Int, val afterEvents: Int, val cause: Throwable)

private fun CoroutineScope.chunkedByteChannel(
    rawBytes: ByteArray,
    chunkSizes: List<Int>,
    failure: MidStreamFailure?,
    prefixConsumed: CompletableDeferred<Unit>?,
): ByteReadChannel {
    val channel = ByteChannel(autoFlush = true)
    launch {
        try {
            val effectiveSizes = if (chunkSizes.isEmpty()) listOf(rawBytes.size.coerceAtLeast(1)) else chunkSizes
            val limit = failure?.afterBytes ?: rawBytes.size
            var offset = 0
            var chunkIndex = 0
            while (offset < limit) {
                val size = effectiveSizes[chunkIndex % effectiveSizes.size].coerceAtLeast(1)
                val end = minOf(limit, offset + size)
                channel.writeFully(rawBytes.copyOfRange(offset, end))
                channel.flush()
                offset = end
                chunkIndex += 1
                yield()
            }
            if (failure != null) {
                // A close with a cause discards unread bytes, so wait for the client to process the prefix.
                withTimeout(5_000) { checkNotNull(prefixConsumed).await() }
                channel.close(failure.cause)
            } else {
                channel.flushAndClose()
            }
        } catch (cancellation: CancellationException) {
            channel.close(cancellation)
            throw cancellation
        } catch (failure: Throwable) {
            channel.close(failure)
        }
    }
    return channel
}

private val NoRetryConfig = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private val RetryableStreamConfig = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
    retryTransport = true,
    retryRateLimited = true,
    retryServerErrors = true,
)

private fun encodeSsePayload(
    dataFrames: List<String>,
    lineEndings: List<String>,
    includeKeepaliveComments: Boolean = false,
): ByteArray {
    val sb = StringBuilder()
    dataFrames.forEachIndexed { index, payload ->
        val eol = if (lineEndings.isEmpty()) "\n" else lineEndings[index % lineEndings.size]
        if (includeKeepaliveComments && index % 2 == 0) {
            sb.append(": keepalive-").append(index).append(eol)
        }
        sb.append("data: ").append(payload).append(eol).append(eol)
    }
    return sb.toString().encodeToByteArray()
}

private fun encodeEventJson(event: ResponsesStreamEvent): String =
    OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)

private suspend fun collectChunkedObservedEvents(
    rawBytes: ByteArray,
    chunkSizes: List<Int>,
    status: HttpStatusCode = HttpStatusCode.OK,
    contentType: String = ContentType.Text.EventStream.toString(),
    retry: OpenAiClientRetryConfig = NoRetryConfig,
    onHeaders: suspend (OpenAiResponseHeaders) -> Unit = {},
    observer: RecordingTransportObserver? = null,
    midStreamFailure: MidStreamFailure? = null,
): List<ObservedResponseEvent> = coroutineScope {
    val prefixConsumed = midStreamFailure?.let { CompletableDeferred<Unit>() }
    var eventsRemaining = midStreamFailure?.afterEvents ?: 0
    val client = HttpClient(
        SseMockEngine {
            respond(
                content = this@coroutineScope.chunkedByteChannel(rawBytes, chunkSizes, midStreamFailure, prefixConsumed),
                status = status,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf(contentType),
                    "x-oai-request-id" to listOf("req-prop-test"),
                ),
            )
        },
    ) {
        installOpenAiRetry(retry)
        install(SSE)
        install(SseCompatibility)
    }
    client.use {
        it.streamObservedResponseEvents(
            socketTimeoutMillis = 5_000,
            retry = retry,
            onResponseHeaders = onHeaders,
            clock = DeterministicFrameClock(),
            beginObservation = observer?.let { obs ->
                {
                    obs.begin(
                        request = ResponsesApiRequest(model = OpenAiModelId("gpt-test"), input = emptyList()),
                        target = null,
                        operation = OpenAiOperation.Responses,
                        hasTurnState = false,
                    )
                }
            },
        ) {
            url("https://example.test/responses")
        }.onEach {
            if (prefixConsumed != null && --eventsRemaining == 0) prefixConsumed.complete(Unit)
        }.toList()
    }
}

private val MixedSseTextSnippets: List<String> = listOf(
    "hello",
    " world",
    "\u00e9t\u00e9", // 2-byte UTF-8
    "\u0416\u0438\u0437\u043d\u044c", // 2-byte Cyrillic
    "\u4f60\u597d\u4e16\u754c", // 3-byte CJK
    "\u20ac100", // 3-byte symbol
    "\uD83D\uDE80\uD83E\uDDEA", // 4-byte emoji
    "\uD834\uDD1E", // 4-byte musical symbol
    "line1\nline2",
    "\"quoted\"\\slash",
)

// --- Property 1: Arbitrary byte chunking & CRLF boundary invariance ---

private enum class UsageShape {
    Full,
    PartialNoOutput,
    Zero,
    Missing,
}

private data class ChunkedSseCase(
    val responseId: String,
    val deltas: List<String>,
    val includeOtherFrame: Boolean,
    val includeDoneTrailer: Boolean,
    val includeKeepaliveComments: Boolean,
    val usageShape: UsageShape,
    val lineEndings: List<String>,
    val chunkSizes: List<Int>,
)

private fun buildChunkedWireFrames(case: ChunkedSseCase): Pair<List<String>, List<ResponsesStreamEvent>> {
    val created = ResponsesStreamEvent.Created(Response(id = case.responseId))
    val inProgress = ResponsesStreamEvent.InProgress(Response(id = case.responseId))
    val deltaEvents = case.deltas.mapIndexed { idx, delta ->
        ResponsesStreamEvent.OutputTextDelta(
            itemId = "msg_0",
            outputIndex = 0L,
            contentIndex = (idx % 2).toLong(),
            delta = delta,
        )
    }
    val otherEvent = ResponsesStreamEvent.Other(
        JsonObject(mapOf("type" to JsonPrimitive("response.synthetic_keepalive"), "seq" to JsonPrimitive(1))),
    )
    val completedJson = when (case.usageShape) {
        UsageShape.Full -> encodeEventJson(
            ResponsesStreamEvent.Completed(
                Response(
                    id = case.responseId,
                    usage = TokenUsage(inputTokens = 120L, outputTokens = 34L, totalTokens = 154L),
                ),
            ),
        )
        UsageShape.PartialNoOutput ->
            """{"type":"response.completed","response":{"id":"${case.responseId}","usage":{"input_tokens":120,"total_tokens":154}}}"""
        UsageShape.Zero -> encodeEventJson(
            ResponsesStreamEvent.Completed(
                Response(
                    id = case.responseId,
                    usage = TokenUsage(inputTokens = 120L, outputTokens = 0L, totalTokens = 120L),
                ),
            ),
        )
        UsageShape.Missing -> encodeEventJson(
            ResponsesStreamEvent.Completed(Response(id = case.responseId)),
        )
    }
    val expectedCompletedEvent = decodeObservedResponseEvent(completedJson).event

    val wireFrames = buildList {
        add(encodeEventJson(created))
        add(encodeEventJson(inProgress))
        deltaEvents.forEachIndexed { idx, ev ->
            if (case.includeOtherFrame && idx == deltaEvents.size / 2) {
                add("""{"type":"response.synthetic_keepalive","seq":1}""")
            }
            add(encodeEventJson(ev))
        }
        add(completedJson)
        if (case.includeDoneTrailer) {
            add("[DONE]")
        }
    }
    val expectedEvents = buildList {
        add(created)
        add(inProgress)
        deltaEvents.forEachIndexed { idx, ev ->
            if (case.includeOtherFrame && idx == deltaEvents.size / 2) {
                add(otherEvent)
            }
            add(ev)
        }
        add(expectedCompletedEvent)
    }
    return wireFrames to expectedEvents
}

private fun randomChunkedSseCase(random: Random): ChunkedSseCase {
    val deltaCount = random.nextInt(1, 10)
    val deltas = List(deltaCount) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] }
    val lineEndings = List(random.nextInt(1, 5)) { if (random.nextBoolean()) "\r\n" else "\n" }
    val chunkSizes = List(random.nextInt(1, 16)) {
        when (random.nextInt(4)) {
            0 -> 1
            1 -> random.nextInt(2, 7)
            2 -> random.nextInt(7, 33)
            else -> random.nextInt(33, 256)
        }
    }
    return ChunkedSseCase(
        responseId = "resp_${random.nextInt(1000)}",
        deltas = deltas,
        includeOtherFrame = random.nextBoolean(),
        includeDoneTrailer = random.nextBoolean(),
        includeKeepaliveComments = random.nextBoolean(),
        usageShape = UsageShape.entries[random.nextInt(UsageShape.entries.size)],
        lineEndings = lineEndings,
        chunkSizes = chunkSizes,
    )
}

private fun shrinkChunkedSseCase(case: ChunkedSseCase): Sequence<ChunkedSseCase> = sequence {
    if (case.includeKeepaliveComments) yield(case.copy(includeKeepaliveComments = false))
    if (case.includeOtherFrame) yield(case.copy(includeOtherFrame = false))
    if (case.includeDoneTrailer) yield(case.copy(includeDoneTrailer = false))
    if (case.deltas.size > 1) yield(case.copy(deltas = case.deltas.dropLast(1)))
    if (case.chunkSizes.size > 1) yield(case.copy(chunkSizes = listOf(case.chunkSizes.first())))
    if (case.lineEndings.size > 1) yield(case.copy(lineEndings = listOf("\r\n")))
}

private suspend fun verifyChunkedSseCase(case: ChunkedSseCase) {
    val (wireFrames, expectedEvents) = buildChunkedWireFrames(case)
    val unchunkedLfBytes = encodeSsePayload(wireFrames, lineEndings = listOf("\n"), includeKeepaliveComments = false)
    val chunkedBytes = encodeSsePayload(
        wireFrames,
        lineEndings = case.lineEndings,
        includeKeepaliveComments = case.includeKeepaliveComments,
    )

    val baseline = collectChunkedObservedEvents(unchunkedLfBytes, chunkSizes = listOf(unchunkedLfBytes.size.coerceAtLeast(1)))
    val chunked = collectChunkedObservedEvents(chunkedBytes, chunkSizes = case.chunkSizes)

    assertEquals(expectedEvents, baseline.map { it.event }, "Unchunked baseline must match wire oracle.")
    assertEquals(baseline.map { it.event }, chunked.map { it.event }, "Chunked CRLF/LF stream must decode identically.")
    assertEquals(
        baseline.map { it.completion?.reportedOutputTokens to it.completion?.reportedTotalTokens },
        chunked.map { it.completion?.reportedOutputTokens to it.completion?.reportedTotalTokens },
        "Completion token observations must be chunking-invariant.",
    )
    val completion = assertNotNull(chunked.last().completion, "Completed response must carry observation.")
    assertNotNull(completion.elapsed)
    when (case.usageShape) {
        UsageShape.Full -> {
            assertEquals(34L, completion.reportedOutputTokens)
            assertEquals(154L, completion.reportedTotalTokens)
        }
        UsageShape.PartialNoOutput -> {
            assertNull(completion.reportedOutputTokens)
            assertEquals(154L, completion.reportedTotalTokens)
        }
        UsageShape.Zero -> {
            assertEquals(0L, completion.reportedOutputTokens)
            assertEquals(120L, completion.reportedTotalTokens)
        }
        UsageShape.Missing -> {
            assertNull(completion.reportedOutputTokens)
            assertNull(completion.reportedTotalTokens)
        }
    }
}

// --- Property 2: Interleaved multi-item / index ordinary SSE reduction ---

private data class OutputTextKey(
    val itemId: String,
    val outputIndex: Long,
    val contentIndex: Long,
)

private data class ReasoningSummaryKey(
    val itemId: String,
    val outputIndex: Long,
    val summaryIndex: Long,
)

private data class ReasoningTextKey(
    val itemId: String,
    val outputIndex: Long,
    val contentIndex: Long,
)

private data class ToolCallDeltaKey(
    val itemId: String?,
    val callId: String?,
)

private data class ReducedOrdinarySseState(
    val responseId: String?,
    val outputTextByKey: Map<OutputTextKey, String>,
    val outputTextDoneByKey: Map<OutputTextKey, String>,
    val reasoningSummaryByKey: Map<ReasoningSummaryKey, String>,
    val reasoningTextByKey: Map<ReasoningTextKey, String>,
    val toolCallInputByKey: Map<ToolCallDeltaKey, String>,
    val completedItemsByIndex: Map<Long, ResponseItem>,
    val completedResponse: Response?,
    val terminalFailure: Boolean,
)

/**
 * Independent ordinary-SSE reducer keyed strictly by `(itemId, outputIndex, contentIndex/summaryIndex/callId)`.
 * Once a terminal failure (`Failed` or `Incomplete`) is observed, no completed response can ever be produced.
 */
private fun reduceOrdinarySseEvents(events: List<ResponsesStreamEvent>): ReducedOrdinarySseState {
    var responseId: String? = null
    val outputText = linkedMapOf<OutputTextKey, StringBuilder>()
    val outputTextDone = linkedMapOf<OutputTextKey, String>()
    val reasoningSummary = linkedMapOf<ReasoningSummaryKey, StringBuilder>()
    val reasoningText = linkedMapOf<ReasoningTextKey, StringBuilder>()
    val toolCallInput = linkedMapOf<ToolCallDeltaKey, StringBuilder>()
    val completedItems = linkedMapOf<Long, ResponseItem>()
    var completedResponse: Response? = null
    var terminalFailure = false

    for (event in events) {
        when (event) {
            is ResponsesStreamEvent.Created -> if (responseId == null) responseId = event.response.id
            is ResponsesStreamEvent.Metadata -> if (responseId == null) responseId = event.responseId
            is ResponsesStreamEvent.OutputTextDelta -> {
                val key = OutputTextKey(event.itemId, event.outputIndex, event.contentIndex)
                outputText.getOrPut(key) { StringBuilder() }.append(event.delta)
            }
            is ResponsesStreamEvent.OutputTextDone -> {
                val key = OutputTextKey(event.itemId, event.outputIndex, event.contentIndex)
                outputTextDone[key] = event.text
            }
            is ResponsesStreamEvent.ReasoningSummaryTextDelta -> {
                val key = ReasoningSummaryKey(event.itemId, event.outputIndex, event.summaryIndex)
                reasoningSummary.getOrPut(key) { StringBuilder() }.append(event.delta)
            }
            is ResponsesStreamEvent.ReasoningTextDelta -> {
                val key = ReasoningTextKey(event.itemId, event.outputIndex, event.contentIndex)
                reasoningText.getOrPut(key) { StringBuilder() }.append(event.delta)
            }
            is ResponsesStreamEvent.ToolCallInputDelta -> {
                val key = ToolCallDeltaKey(event.itemId, event.callId)
                toolCallInput.getOrPut(key) { StringBuilder() }.append(event.delta)
            }
            is ResponsesStreamEvent.OutputItemDone -> {
                completedItems[event.outputIndex] = event.item
            }
            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> {
                terminalFailure = true
                completedResponse = null
            }
            is ResponsesStreamEvent.Completed -> {
                if (!terminalFailure) {
                    completedResponse = event.response
                }
            }
            else -> Unit
        }
    }
    return ReducedOrdinarySseState(
        responseId = responseId,
        outputTextByKey = outputText.mapValues { it.value.toString() },
        outputTextDoneByKey = outputTextDone,
        reasoningSummaryByKey = reasoningSummary.mapValues { it.value.toString() },
        reasoningTextByKey = reasoningText.mapValues { it.value.toString() },
        toolCallInputByKey = toolCallInput.mapValues { it.value.toString() },
        completedItemsByIndex = completedItems,
        completedResponse = completedResponse,
        terminalFailure = terminalFailure,
    )
}

private data class MultiItemStreamCase(
    val responseId: String,
    val perStreamQueues: List<List<ResponsesStreamEvent>>,
    val interleaveSeed: Long,
    val lineEndings: List<String>,
    val chunkSizes: List<Int>,
    val expectedOutputText: Map<OutputTextKey, String>,
    val expectedReasoningSummary: Map<ReasoningSummaryKey, String>,
    val expectedReasoningText: Map<ReasoningTextKey, String>,
    val expectedToolCallInput: Map<ToolCallDeltaKey, String>,
    val expectedCompletedItems: Map<Long, ResponseItem>,
)

private fun buildMultiItemCase(
    responseId: String,
    messageSpecCount: Int,
    includeReasoning: Boolean,
    includeToolCall: Boolean,
    random: Random,
): MultiItemStreamCase {
    val queues = mutableListOf<List<ResponsesStreamEvent>>()
    val expectedText = linkedMapOf<OutputTextKey, String>()
    val expectedSummary = linkedMapOf<ReasoningSummaryKey, String>()
    val expectedReasoning = linkedMapOf<ReasoningTextKey, String>()
    val expectedTool = linkedMapOf<ToolCallDeltaKey, String>()
    val expectedItems = linkedMapOf<Long, ResponseItem>()
    var nextOutputIndex = 0L

    if (includeReasoning) {
        val outIdx = nextOutputIndex++
        val itemId = "rs_$outIdx"
        val summary0Parts = List(random.nextInt(2, 5)) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] }
        val summary1Parts = List(random.nextInt(1, 4)) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] }
        val text0Parts = List(random.nextInt(2, 5)) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] }
        val summary0 = summary0Parts.joinToString("")
        val summary1 = summary1Parts.joinToString("")
        val text0 = text0Parts.joinToString("")
        expectedSummary[ReasoningSummaryKey(itemId, outIdx, 0L)] = summary0
        expectedSummary[ReasoningSummaryKey(itemId, outIdx, 1L)] = summary1
        expectedReasoning[ReasoningTextKey(itemId, outIdx, 0L)] = text0
        val finalItem = ResponseItem.Reasoning(
            id = ResponseItemId(itemId),
            summary = listOf(
                ReasoningItemReasoningSummary.SummaryText(summary0),
                ReasoningItemReasoningSummary.SummaryText(summary1),
            ),
            content = listOf(ReasoningItemContent.ReasoningText(text0)),
        )
        expectedItems[outIdx] = finalItem

        queues.add(buildList {
            add(ResponsesStreamEvent.OutputItemAdded(outIdx, ResponseItem.Reasoning(id = ResponseItemId(itemId))))
            add(ResponsesStreamEvent.ReasoningSummaryPartAdded(itemId, outIdx, 0L, ReasoningItemReasoningSummary.SummaryText("")))
            for (d in summary0Parts) add(ResponsesStreamEvent.ReasoningSummaryTextDelta(itemId, outIdx, d, 0L))
            add(ResponsesStreamEvent.ReasoningSummaryTextDone(itemId, outIdx, summary0, 0L))
            add(ResponsesStreamEvent.ReasoningSummaryPartAdded(itemId, outIdx, 1L, ReasoningItemReasoningSummary.SummaryText("")))
            for (d in summary1Parts) add(ResponsesStreamEvent.ReasoningSummaryTextDelta(itemId, outIdx, d, 1L))
            add(ResponsesStreamEvent.ReasoningSummaryTextDone(itemId, outIdx, summary1, 1L))
            for (d in text0Parts) add(ResponsesStreamEvent.ReasoningTextDelta(itemId, outIdx, d, 0L))
            add(ResponsesStreamEvent.ReasoningTextDone(itemId, outIdx, text0, 0L))
            add(ResponsesStreamEvent.OutputItemDone(outIdx, finalItem))
        })
    }

    repeat(messageSpecCount) { msgIdx ->
        val outIdx = nextOutputIndex++
        val itemId = "msg_$msgIdx"
        val partCount = random.nextInt(1, 3)
        val partTexts = mutableListOf<ContentItem>()
        val msgEvents = mutableListOf<ResponsesStreamEvent>()
        msgEvents += ResponsesStreamEvent.OutputItemAdded(
            outIdx,
            ResponseItem.Message(id = ResponseItemId(itemId), role = MessageRole.Assistant, content = emptyList()),
        )
        for (contentIdx in 0L until partCount.toLong()) {
            val deltas = List(random.nextInt(2, 6)) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] }
            val joined = deltas.joinToString("")
            val key = OutputTextKey(itemId, outIdx, contentIdx)
            expectedText[key] = joined
            partTexts += ContentItem.OutputText(joined)
            msgEvents += ResponsesStreamEvent.ContentPartAdded(itemId, outIdx, contentIdx, ContentItem.OutputText(""))
            for (d in deltas) {
                msgEvents += ResponsesStreamEvent.OutputTextDelta(itemId, outIdx, contentIdx, d)
            }
            msgEvents += ResponsesStreamEvent.OutputTextDone(itemId, outIdx, contentIdx, joined)
            msgEvents += ResponsesStreamEvent.ContentPartDone(itemId, outIdx, contentIdx, ContentItem.OutputText(joined))
        }
        val finalItem = ResponseItem.Message(
            id = ResponseItemId(itemId),
            role = MessageRole.Assistant,
            content = partTexts,
        )
        expectedItems[outIdx] = finalItem
        msgEvents += ResponsesStreamEvent.OutputItemDone(outIdx, finalItem)
        queues += msgEvents
    }

    if (includeToolCall) {
        val outIdx = nextOutputIndex++
        val itemId = "fc_$outIdx"
        val callId = "call_$outIdx"
        val argParts = listOf("{\"cmd\":", "\"echo ", "\u4f60\u597d\uD83D\uDE80", "\"}")
        val joinedArgs = argParts.joinToString("")
        expectedTool[ToolCallDeltaKey(itemId, callId)] = joinedArgs
        val finalItem = ResponseItem.FunctionCall(
            id = ResponseItemId(itemId),
            name = "exec_command",
            arguments = joinedArgs,
            callId = callId,
        )
        expectedItems[outIdx] = finalItem
        queues.add(buildList {
            add(ResponsesStreamEvent.WebSearchCallInProgress(itemId = "ws_$outIdx", outputIndex = outIdx + 100L))
            add(ResponsesStreamEvent.WebSearchCallSearching(itemId = "ws_$outIdx", outputIndex = outIdx + 100L))
            for (part in argParts) {
                add(ResponsesStreamEvent.ToolCallInputDelta(itemId = itemId, callId = callId, delta = part))
            }
            add(ResponsesStreamEvent.WebSearchCallCompleted(itemId = "ws_$outIdx", outputIndex = outIdx + 100L))
            add(ResponsesStreamEvent.OutputItemDone(outIdx, finalItem))
        })
    }

    return MultiItemStreamCase(
        responseId = responseId,
        perStreamQueues = queues,
        interleaveSeed = random.nextLong(),
        lineEndings = List(random.nextInt(1, 4)) { if (random.nextBoolean()) "\r\n" else "\n" },
        chunkSizes = List(random.nextInt(2, 10)) { random.nextInt(1, 48) },
        expectedOutputText = expectedText,
        expectedReasoningSummary = expectedSummary,
        expectedReasoningText = expectedReasoning,
        expectedToolCallInput = expectedTool,
        expectedCompletedItems = expectedItems,
    )
}

private fun interleaveQueues(queues: List<List<ResponsesStreamEvent>>, seed: Long): List<ResponsesStreamEvent> {
    val random = Random(seed)
    val cursors = IntArray(queues.size)
    val active = queues.indices.filter { queues[it].isNotEmpty() }.toMutableList()
    val result = mutableListOf<ResponsesStreamEvent>()
    while (active.isNotEmpty()) {
        val pickIdx = random.nextInt(active.size)
        val queueId = active[pickIdx]
        val cursor = cursors[queueId]
        result += queues[queueId][cursor]
        cursors[queueId] = cursor + 1
        if (cursors[queueId] >= queues[queueId].size) {
            active.removeAt(pickIdx)
        }
    }
    return result
}

private suspend fun verifyMultiItemInterleavingCase(case: MultiItemStreamCase) {
    val interleavedMiddle = interleaveQueues(case.perStreamQueues, case.interleaveSeed)
    val sequentialMiddle = case.perStreamQueues.flatten()

    val created = ResponsesStreamEvent.Created(Response(id = case.responseId))
    val metadata = ResponsesStreamEvent.Metadata(responseId = case.responseId)
    val completed = ResponsesStreamEvent.Completed(
        Response(
            id = case.responseId,
            output = case.expectedCompletedItems.entries.sortedBy { it.key }.map { it.value },
            usage = TokenUsage(inputTokens = 200L, outputTokens = 80L, totalTokens = 280L),
        ),
    )

    val interleavedExpected = listOf(created, metadata) + interleavedMiddle + listOf(completed)
    val sequentialExpected = listOf(created, metadata) + sequentialMiddle + listOf(completed)

    val interleavedBytes = encodeSsePayload(
        dataFrames = interleavedExpected.map(::encodeEventJson) + "[DONE]",
        lineEndings = case.lineEndings,
        includeKeepaliveComments = true,
    )
    val sequentialBytes = encodeSsePayload(
        dataFrames = sequentialExpected.map(::encodeEventJson),
        lineEndings = listOf("\n"),
    )

    val observer = RecordingTransportObserver()
    val interleavedObserved = collectChunkedObservedEvents(
        rawBytes = interleavedBytes,
        chunkSizes = case.chunkSizes,
        observer = observer,
    )
    val sequentialObserved = collectChunkedObservedEvents(
        rawBytes = sequentialBytes,
        chunkSizes = listOf(sequentialBytes.size.coerceAtLeast(1)),
    )

    // 1. Exact wire-order transport fidelity under arbitrary interleaving + chunking.
    assertEquals(interleavedExpected, interleavedObserved.map { it.event })
    assertEquals(sequentialExpected, sequentialObserved.map { it.event })

    // 2. Identity-keyed reduction invariance: interleaved vs sequential produce identical per-(item, index) state.
    val reducedInterleaved = reduceOrdinarySseEvents(interleavedObserved.map { it.event })
    val reducedSequential = reduceOrdinarySseEvents(sequentialObserved.map { it.event })

    assertEquals(reducedSequential, reducedInterleaved)
    assertEquals(case.responseId, reducedInterleaved.responseId)
    assertEquals(case.expectedOutputText, reducedInterleaved.outputTextByKey)
    assertEquals(case.expectedOutputText, reducedInterleaved.outputTextDoneByKey)
    assertEquals(case.expectedReasoningSummary, reducedInterleaved.reasoningSummaryByKey)
    assertEquals(case.expectedReasoningText, reducedInterleaved.reasoningTextByKey)
    assertEquals(case.expectedToolCallInput, reducedInterleaved.toolCallInputByKey)
    assertEquals(case.expectedCompletedItems, reducedInterleaved.completedItemsByIndex)
    assertEquals(completed.response, reducedInterleaved.completedResponse)
    assertFalse(reducedInterleaved.terminalFailure)

    // 3. Observation invariance across interleaved frames.
    val completion = assertNotNull(interleavedObserved.last().completion)
    assertEquals(80L, completion.reportedOutputTokens)
    assertEquals(280L, completion.reportedTotalTokens)
    assertNotNull(completion.elapsed)
    assertEquals(OpenAiCallOutcome.Success, observer.finalOutcome)
}

// --- Property 3: Failed / incomplete / truncated / error streams NEVER produce a completed response ---

private enum class FailureStreamMode {
    ResponseFailed,
    ResponseFailedThenSpuriousCompleted,
    ModerationFailedThenSpuriousCompleted,
    ResponseIncomplete,
    ResponseIncompleteThenSpuriousCompleted,
    DoneWithoutCompleted,
    DoneThenSpuriousCompleted,
    TruncatedEof,
    MalformedJsonThenSpuriousCompleted,
    NonRetryableHttpError,
    RetryableHttpError,
    MidStreamSocketTimeout,
    MidStreamIoDisconnect,
}

private data class FailedStreamCase(
    val mode: FailureStreamMode,
    val responseId: String,
    val partialDeltas: List<String>,
    val lineEndings: List<String>,
    val chunkSizes: List<Int>,
    val nonRetryableStatusCode: Int,
    val retryableStatusCode: Int,
)

private fun randomFailedStreamCase(random: Random): FailedStreamCase {
    val nonRetryableStatuses = listOf(400, 401, 403, 404, 422)
    val retryableStatuses = listOf(429, 500, 502, 503)
    return FailedStreamCase(
        mode = FailureStreamMode.entries[random.nextInt(FailureStreamMode.entries.size)],
        responseId = "resp_fail_${random.nextInt(1000)}",
        partialDeltas = List(random.nextInt(0, 5)) { MixedSseTextSnippets[random.nextInt(MixedSseTextSnippets.size)] },
        lineEndings = List(random.nextInt(1, 4)) { if (random.nextBoolean()) "\r\n" else "\n" },
        chunkSizes = List(random.nextInt(1, 8)) { random.nextInt(1, 32) },
        nonRetryableStatusCode = nonRetryableStatuses[random.nextInt(nonRetryableStatuses.size)],
        retryableStatusCode = retryableStatuses[random.nextInt(retryableStatuses.size)],
    )
}

private fun shrinkFailedStreamCase(case: FailedStreamCase): Sequence<FailedStreamCase> = sequence {
    if (case.partialDeltas.isNotEmpty()) yield(case.copy(partialDeltas = case.partialDeltas.dropLast(1)))
    if (case.chunkSizes.size > 1) yield(case.copy(chunkSizes = listOf(case.chunkSizes.first())))
    if (case.lineEndings.size > 1) yield(case.copy(lineEndings = listOf("\n")))
}

private suspend fun verifyFailedStreamCase(case: FailedStreamCase) {
    val createdFrame = encodeEventJson(ResponsesStreamEvent.Created(Response(id = case.responseId)))
    val deltaFrames = case.partialDeltas.mapIndexed { idx, delta ->
        encodeEventJson(
            ResponsesStreamEvent.OutputTextDelta(
                itemId = "msg_partial",
                outputIndex = 0L,
                contentIndex = idx.toLong(),
                delta = delta,
            ),
        )
    }
    val spuriousCompletedFrame = encodeEventJson(
        ResponsesStreamEvent.Completed(
            Response(
                id = case.responseId,
                usage = TokenUsage(inputTokens = 10L, outputTokens = 5L, totalTokens = 15L),
            ),
        ),
    )
    val failedFrame = encodeEventJson(
        ResponsesStreamEvent.Failed(
            FailedResponse(
                id = case.responseId,
                error = ResponseError(message = "upstream failure", code = "server_error", type = "server_error"),
            ),
        ),
    )
    val moderationFailedFrame = encodeEventJson(
        ResponsesStreamEvent.Failed(
            FailedResponse(
                id = case.responseId,
                error = ResponseError(
                    message = "blocked by safety policy",
                    code = "content_policy_violation",
                    type = "invalid_request_error",
                ),
            ),
        ),
    )
    val incompleteFrame = encodeEventJson(
        ResponsesStreamEvent.Incomplete(
            IncompleteResponse(
                id = case.responseId,
                incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
    )

    val observer = RecordingTransportObserver()
    val observedHeaders = mutableListOf<OpenAiResponseHeaders>()

    when (case.mode) {
        FailureStreamMode.ResponseFailed,
        FailureStreamMode.ResponseFailedThenSpuriousCompleted,
        FailureStreamMode.ResponseIncomplete,
        FailureStreamMode.ResponseIncompleteThenSpuriousCompleted,
        FailureStreamMode.DoneWithoutCompleted,
        FailureStreamMode.DoneThenSpuriousCompleted,
        FailureStreamMode.TruncatedEof,
        -> {
            val frames = buildList {
                add(createdFrame)
                addAll(deltaFrames)
                when (case.mode) {
                    FailureStreamMode.ResponseFailed -> add(failedFrame)
                    FailureStreamMode.ResponseFailedThenSpuriousCompleted -> {
                        add(failedFrame)
                        add(spuriousCompletedFrame)
                    }
                    FailureStreamMode.ResponseIncomplete -> add(incompleteFrame)
                    FailureStreamMode.ResponseIncompleteThenSpuriousCompleted -> {
                        add(incompleteFrame)
                        add(spuriousCompletedFrame)
                    }
                    FailureStreamMode.DoneWithoutCompleted -> add("[DONE]")
                    FailureStreamMode.DoneThenSpuriousCompleted -> {
                        add("[DONE]")
                        add(spuriousCompletedFrame)
                    }
                    FailureStreamMode.TruncatedEof -> Unit
                }
            }
            val rawBytes = encodeSsePayload(frames, case.lineEndings)
            val observed = collectChunkedObservedEvents(
                rawBytes = rawBytes,
                chunkSizes = case.chunkSizes,
                onHeaders = { observedHeaders += it },
                observer = observer,
            )
            // Completion observation MUST NEVER be produced on any failed/incomplete/done/truncated stream.
            assertTrue(
                observed.mapNotNull { it.completion }.isEmpty(),
                "Failed/incomplete/truncated stream must never yield ObservedResponseCompletion (mode=${case.mode}).",
            )
            val hasSpuriousCompleted = case.mode in setOf(
                FailureStreamMode.ResponseFailedThenSpuriousCompleted,
                FailureStreamMode.ResponseIncompleteThenSpuriousCompleted,
                FailureStreamMode.DoneThenSpuriousCompleted,
            )
            if (!hasSpuriousCompleted) {
                assertTrue(
                    observed.none { it.event is ResponsesStreamEvent.Completed },
                    "Failed/incomplete/truncated stream must never emit Completed event (mode=${case.mode}).",
                )
                assertTrue(
                    observer.finalOutcome != OpenAiCallOutcome.Success,
                    "Observer must never record Success for failed stream (mode=${case.mode}, got=${observer.finalOutcome}).",
                )
            }
            if (case.mode != FailureStreamMode.DoneThenSpuriousCompleted) {
                val reduced = reduceOrdinarySseEvents(observed.map { it.event })
                assertNull(
                    reduced.completedResponse,
                    "Ordinary SSE reduction must never produce a completed response on ${case.mode}.",
                )
            }
        }

        FailureStreamMode.ModerationFailedThenSpuriousCompleted -> {
            val rawBytes = encodeSsePayload(
                listOf(createdFrame) + deltaFrames + listOf(moderationFailedFrame, spuriousCompletedFrame),
                case.lineEndings,
            )
            val failure = assertFailsWith<OpenAiModerationBlockedException> {
                collectChunkedObservedEvents(
                    rawBytes = rawBytes,
                    chunkSizes = case.chunkSizes,
                    observer = observer,
                )
            }
            assertEquals(case.responseId, failure.failureDiagnostic?.responseId)
            assertTrue(observer.finalOutcome != OpenAiCallOutcome.Success)
        }

        FailureStreamMode.MalformedJsonThenSpuriousCompleted -> {
            val rawBytes = encodeSsePayload(
                listOf(createdFrame) + deltaFrames + listOf("{not-valid-json", spuriousCompletedFrame),
                case.lineEndings,
            )
            val failure = assertFailsWith<OpenAiStreamException> {
                collectChunkedObservedEvents(
                    rawBytes = rawBytes,
                    chunkSizes = case.chunkSizes,
                    observer = observer,
                )
            }
            assertEquals(case.responseId, failure.failureDiagnostic?.responseId)
            assertTrue(observer.finalOutcome != OpenAiCallOutcome.Success)
        }

        FailureStreamMode.NonRetryableHttpError -> {
            val errorJson = """{"error":{"message":"bad request","code":"invalid_request","type":"invalid_request_error"}}"""
            val failure = assertFailsWith<OpenAiHttpStreamException> {
                collectChunkedObservedEvents(
                    rawBytes = errorJson.encodeToByteArray(),
                    chunkSizes = case.chunkSizes,
                    status = HttpStatusCode.fromValue(case.nonRetryableStatusCode),
                    contentType = ContentType.Application.Json.toString(),
                    observer = observer,
                )
            }
            assertEquals(case.nonRetryableStatusCode, failure.status)
            assertEquals(OpenAiCallOutcome.HttpError, observer.finalOutcome)
        }

        FailureStreamMode.RetryableHttpError -> {
            val errorJson = """{"error":{"message":"temporarily unavailable","code":"rate_limit","type":"rate_limit_error"}}"""
            val observed = collectChunkedObservedEvents(
                rawBytes = errorJson.encodeToByteArray(),
                chunkSizes = case.chunkSizes,
                status = HttpStatusCode.fromValue(case.retryableStatusCode),
                contentType = ContentType.Application.Json.toString(),
                retry = RetryableStreamConfig,
                onHeaders = { observedHeaders += it },
                observer = observer,
            )
            assertTrue(observed.isEmpty(), "Retryable HTTP error must emit zero response events.")
            val failureDiag = assertNotNull(observedHeaders.lastOrNull()?.failure)
            assertEquals(case.retryableStatusCode, failureDiag.httpStatus)
            assertTrue(observer.finalOutcome != OpenAiCallOutcome.Success)
        }

        FailureStreamMode.MidStreamSocketTimeout -> {
            val prefixBytes = encodeSsePayload(listOf(createdFrame) + deltaFrames, case.lineEndings)
            val fullBytes = prefixBytes + encodeSsePayload(listOf(spuriousCompletedFrame), case.lineEndings)
            val observed = collectChunkedObservedEvents(
                rawBytes = fullBytes,
                chunkSizes = case.chunkSizes,
                retry = RetryableStreamConfig,
                onHeaders = { observedHeaders += it },
                observer = observer,
                midStreamFailure = MidStreamFailure(
                    prefixBytes.size, 1 + deltaFrames.size, SocketTimeoutException("synthetic mid-stream socket timeout"),
                ),
            )
            assertTrue(observed.none { it.event is ResponsesStreamEvent.Completed })
            assertTrue(observed.mapNotNull { it.completion }.isEmpty())
            val failureDiag = assertNotNull(
                observedHeaders.lastOrNull()?.failure,
                "Mid-stream SocketTimeoutException must surface a TransportError diagnostic via onResponseHeaders.",
            )
            assertEquals(OpenAiFailureTermination.TransportError, failureDiag.termination)
            assertEquals(case.responseId, failureDiag.responseId)
            assertTrue(observer.finalOutcome != OpenAiCallOutcome.Success)
        }

        FailureStreamMode.MidStreamIoDisconnect -> {
            val prefixBytes = encodeSsePayload(listOf(createdFrame) + deltaFrames, case.lineEndings)
            val fullBytes = prefixBytes + encodeSsePayload(listOf(spuriousCompletedFrame), case.lineEndings)
            val observed = collectChunkedObservedEvents(
                rawBytes = fullBytes,
                chunkSizes = case.chunkSizes,
                retry = RetryableStreamConfig,
                onHeaders = { observedHeaders += it },
                observer = observer,
                midStreamFailure = MidStreamFailure(
                    prefixBytes.size, 1 + deltaFrames.size, IOException("synthetic mid-stream disconnect"),
                ),
            )
            assertTrue(observed.none { it.event is ResponsesStreamEvent.Completed })
            assertTrue(observed.mapNotNull { it.completion }.isEmpty())
            assertNull(reduceOrdinarySseEvents(observed.map { it.event }).completedResponse)
            assertTrue(observer.finalOutcome != OpenAiCallOutcome.Success)
        }
    }
}

// --- Property 4: promptCacheKey override / fallback / empty transport projection ---

private data class PromptCacheKeyProjectionCase(
    val promptCacheKey: String?,
    val threadId: String?,
    val turnId: String?,
)

private fun randomPromptCacheKeyCase(random: Random): PromptCacheKeyProjectionCase {
    val keyChoice = random.nextInt(4)
    val threadChoice = random.nextInt(3)
    val promptCacheKey = when (keyChoice) {
        0 -> null
        1 -> ""
        2 -> "cache-key-${random.nextInt(10_000)}"
        else -> "cache:\u4f60\u597d/${random.nextInt(1000)}"
    }
    // threadId is projected into ASCII HTTP headers (x-codex-window-id / x-codex-turn-metadata),
    // while promptCacheKey is JSON-body-only and may contain arbitrary UTF-8.
    val threadId = when (threadChoice) {
        0 -> null
        1 -> "thread-${random.nextInt(10_000)}"
        else -> "thread_ctx_${random.nextInt(1000)}/sub"
    }
    val turnId = if (threadId != null && random.nextBoolean()) "turn-${random.nextInt(1000)}" else null
    return PromptCacheKeyProjectionCase(
        promptCacheKey = promptCacheKey,
        threadId = threadId,
        turnId = turnId,
    )
}

private fun shrinkPromptCacheKeyCase(case: PromptCacheKeyProjectionCase): Sequence<PromptCacheKeyProjectionCase> =
    sequence {
        if (case.turnId != null) yield(case.copy(turnId = null))
        if (case.promptCacheKey != null && case.promptCacheKey.length > 1) {
            yield(case.copy(promptCacheKey = case.promptCacheKey.take(1)))
        }
        if (case.threadId != null && case.threadId.length > 1) {
            yield(case.copy(threadId = case.threadId.take(1)))
        }
    }

private class SharedPromptCacheLoopbackFixture private constructor(
    private val server: EmbeddedServer<*, *>,
    val client: OpenAiClient,
    private val capturedBodiesByTag: ConcurrentHashMap<String, String>,
) {
    suspend fun sendAndCapture(
        tag: String,
        case: PromptCacheKeyProjectionCase,
    ): String {
        withTimeout(15_000) {
            val events = client.createResponse(
                model = OpenAiModelId("gpt-test"),
                input = emptyList(),
                instructions = tag,
                promptCacheKey = case.promptCacheKey,
                threadId = case.threadId,
                turnId = case.turnId,
                windowId = case.threadId?.let { "$it:0" },
            ).toList()
            assertIs<ResponsesStreamEvent.Completed>(events.single())
        }
        return assertNotNull(capturedBodiesByTag.remove(tag), "Server must have captured request body for $tag.")
    }

    suspend fun close() {
        withContext(NonCancellable) {
            client.close()
            server.stopSuspend()
        }
    }

    companion object {
        suspend fun start(): SharedPromptCacheLoopbackFixture {
            val capturedBodiesByTag = ConcurrentHashMap<String, String>()
            val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                routing {
                    post("/responses") {
                        val body = call.receiveText()
                        val json = OpenAiJsonCodec.parseToJsonElement(body).jsonObject
                        val tag = json["instructions"]?.jsonPrimitive?.content
                        if (tag != null) {
                            capturedBodiesByTag[tag] = body
                        }
                        call.respondText(
                            """data: {"type":"response.completed","response":{"id":"resp_cache_probe"}}""" + "\n\n",
                            ContentType.Text.EventStream,
                        )
                    }
                }
            }
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val client = OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(
                    OpenAiSubscriptionAuthState(accessToken = "synthetic-cache-token", accountId = null),
                ),
                config = OpenAiClientConfig(
                    baseUrl = "http://127.0.0.1:$port",
                    retry = NoRetryConfig,
                ),
            )
            return SharedPromptCacheLoopbackFixture(server, client, capturedBodiesByTag)
        }
    }
}

private fun assertPromptCacheKeyWireProjection(
    rawBody: String,
    case: PromptCacheKeyProjectionCase,
) {
    val expectedCacheKey = case.promptCacheKey ?: case.threadId
    val wireJson = OpenAiJsonCodec.parseToJsonElement(rawBody).jsonObject
    val decoded = OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), rawBody)

    if (expectedCacheKey == null) {
        assertFalse(
            "prompt_cache_key" in wireJson,
            "prompt_cache_key must be omitted from wire JSON when both promptCacheKey and threadId are null.",
        )
        assertNull(decoded.promptCacheKey)
    } else {
        assertTrue("prompt_cache_key" in wireJson, "prompt_cache_key must be present on wire JSON.")
        assertEquals(JsonPrimitive(expectedCacheKey), wireJson["prompt_cache_key"])
        assertEquals(expectedCacheKey, decoded.promptCacheKey)
    }

    if (case.threadId == null) {
        assertFalse("client_metadata" in wireJson, "client_metadata must be omitted when no Codex identity is given.")
        assertNull(decoded.clientMetadata)
    } else {
        val metadata = assertNotNull(decoded.clientMetadata)
        assertEquals(case.threadId, metadata.threadId)
        assertEquals("${case.threadId}:0", metadata.windowId)
        assertEquals(case.turnId, metadata.turnId)
    }
}

// --- Registered TestBalloon suites ---

val openAiSseReductionPropertyTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    registerOpenAiPropertySuite(
        name = "ordinary SSE decoding is invariant under arbitrary byte chunking and CRLF boundaries",
        edgeCases = mapOf(
            "1-byte chunks over CRLF with UTF-8 and [DONE]" to ChunkedSseCase(
                responseId = "resp_1b_crlf",
                deltas = listOf("a", "\u00e9", "\u4f60\u597d", "\uD83D\uDE80\uD834\uDD1E"),
                includeOtherFrame = true,
                includeDoneTrailer = true,
                includeKeepaliveComments = true,
                usageShape = UsageShape.Full,
                lineEndings = listOf("\r\n"),
                chunkSizes = listOf(1),
            ),
            "2-byte chunks splitting CRLF and 3-byte/4-byte UTF-8 sequences" to ChunkedSseCase(
                responseId = "resp_2b_split",
                deltas = listOf("\u4f60\u597d\u4e16\u754c", "\uD83D\uDE80\uD83E\uDDEA", "line1\nline2"),
                includeOtherFrame = false,
                includeDoneTrailer = true,
                includeKeepaliveComments = false,
                usageShape = UsageShape.PartialNoOutput,
                lineEndings = listOf("\r\n", "\n"),
                chunkSizes = listOf(2, 3, 1),
            ),
            "zero output tokens preserved under irregular chunking" to ChunkedSseCase(
                responseId = "resp_zero_usage",
                deltas = listOf("ok"),
                includeOtherFrame = false,
                includeDoneTrailer = false,
                includeKeepaliveComments = true,
                usageShape = UsageShape.Zero,
                lineEndings = listOf("\r\n"),
                chunkSizes = listOf(5, 1, 2),
            ),
        ),
        generate = ::randomChunkedSseCase,
        shrink = ::shrinkChunkedSseCase,
        render = {
            "id=${it.responseId}, deltas=${it.deltas.size}, usage=${it.usageShape}, " +
                "eols=${it.lineEndings.map { e -> if (e == "\r\n") "CRLF" else "LF" }}, chunks=${it.chunkSizes}"
        },
        check = ::verifyChunkedSseCase,
    )

    registerOpenAiPropertySuite(
        name = "interleaved multi-item and multi-index SSE streams reduce identically to sequential streams",
        edgeCases = mapOf(
            "reasoning + 2 multi-part messages + tool call interleaved under 3-byte CRLF chunking" to
                buildMultiItemCase(
                    responseId = "resp_multi_edge",
                    messageSpecCount = 2,
                    includeReasoning = true,
                    includeToolCall = true,
                    random = Random(77L),
                ).copy(lineEndings = listOf("\r\n"), chunkSizes = listOf(3, 1, 7)),
        ),
        generate = { random ->
            buildMultiItemCase(
                responseId = "resp_multi_${random.nextInt(1000)}",
                messageSpecCount = random.nextInt(1, 4),
                includeReasoning = random.nextBoolean(),
                includeToolCall = random.nextBoolean(),
                random = random,
            )
        },
        shrink = { case ->
            sequence {
                if (case.chunkSizes.size > 1) yield(case.copy(chunkSizes = listOf(case.chunkSizes.first())))
                if (case.lineEndings.size > 1) yield(case.copy(lineEndings = listOf("\n")))
            }
        },
        render = { "id=${it.responseId}, queues=${it.perStreamQueues.size}, chunks=${it.chunkSizes}" },
        check = ::verifyMultiItemInterleavingCase,
    )

    registerOpenAiPropertySuite(
        name = "failed, incomplete, truncated, and errored SSE streams never produce a completed response",
        edgeCases = FailureStreamMode.entries.associate { mode ->
            mode.name to FailedStreamCase(
                mode = mode,
                responseId = "resp_edge_${mode.name}",
                partialDeltas = listOf("partial-\u4f60\u597d", "-\uD83D\uDE80"),
                lineEndings = listOf("\r\n"),
                chunkSizes = listOf(3, 1, 5),
                nonRetryableStatusCode = 400,
                retryableStatusCode = 503,
            )
        },
        generate = ::randomFailedStreamCase,
        shrink = ::shrinkFailedStreamCase,
        render = {
            "mode=${it.mode}, id=${it.responseId}, partialDeltas=${it.partialDeltas.size}, chunks=${it.chunkSizes}"
        },
        check = ::verifyFailedStreamCase,
    )
}

val openAiPromptCacheKeyProjectionPropertyTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val shared = testFixture { SharedPromptCacheLoopbackFixture.start() } closeWith { close() }

    registerOpenAiPropertySuite(
        name = "promptCacheKey transport projection covers override, fallback, explicit empty override, and omission",
        edgeCases = mapOf(
            "explicit override supersedes threadId" to PromptCacheKeyProjectionCase(
                promptCacheKey = "explicit-override-key",
                threadId = "thread-fallback-id",
                turnId = "turn-1",
            ),
            "explicit empty string overrides threadId without falling back" to PromptCacheKeyProjectionCase(
                promptCacheKey = "",
                threadId = "thread-should-not-win",
                turnId = "turn-2",
            ),
            "explicit key without Codex metadata omits client_metadata" to PromptCacheKeyProjectionCase(
                promptCacheKey = "standalone-cache-key",
                threadId = null,
                turnId = null,
            ),
            "null promptCacheKey falls back to threadId" to PromptCacheKeyProjectionCase(
                promptCacheKey = null,
                threadId = "thread-fallback-only",
                turnId = "turn-3",
            ),
            "both null omits prompt_cache_key and client_metadata" to PromptCacheKeyProjectionCase(
                promptCacheKey = null,
                threadId = null,
                turnId = null,
            ),
        ),
        generate = ::randomPromptCacheKeyCase,
        shrink = ::shrinkPromptCacheKeyCase,
        render = { "promptCacheKey=${it.promptCacheKey}, threadId=${it.threadId}, turnId=${it.turnId}" },
    ) { case ->
        val fixture = shared()
        val tag = "prop-cache-${Random.nextLong().toULong().toString(16)}"
        val body = fixture.sendAndCapture(tag, case)
        assertPromptCacheKeyWireProjection(body, case)
    }

    test("concurrent createResponse calls isolate promptCacheKey projections per request") {
        val fixture = shared()
        val cases = listOf(
            PromptCacheKeyProjectionCase("override-a", "thread-a", "turn-a"),
            PromptCacheKeyProjectionCase(null, "thread-b", "turn-b"),
            PromptCacheKeyProjectionCase(null, null, null),
            PromptCacheKeyProjectionCase("", "thread-empty-override", "turn-e"),
            PromptCacheKeyProjectionCase("standalone-c", null, null),
            PromptCacheKeyProjectionCase(null, "thread-d", null),
            PromptCacheKeyProjectionCase("override-f-\u4f60\u597d", "thread-f", "turn-f"),
            PromptCacheKeyProjectionCase(null, null, null),
        ).let { it + it } // 16 concurrent requests

        coroutineScope {
            cases.mapIndexed { idx, case ->
                async {
                    val tag = "concurrent-cache-$idx-${Random.nextLong().toULong().toString(16)}"
                    val body = fixture.sendAndCapture(tag, case)
                    assertPromptCacheKeyWireProjection(body, case)
                }
            }.awaitAll()
        }
    }
}
