package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

private fun encodeEventJson(event: ResponsesStreamEvent): String =
    OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)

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

    fun decode(events: List<ResponsesStreamEvent>): List<ObservedResponseEvent> {
        val clock = DeterministicFrameClock()
        val attempt = ResponseAttemptObservation()
        return events.map { event ->
            attempt.observe(decodeObservedResponseEvent(encodeEventJson(event)), clock.markNow())
        }
    }

    val interleavedObserved = decode(interleavedExpected)
    val sequentialObserved = decode(sequentialExpected)
    assertEquals(interleavedExpected, interleavedObserved.map { it.event })
    assertEquals(sequentialExpected, sequentialObserved.map { it.event })

    // Interleaving must not change the state of any item or index.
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

    val completion = assertNotNull(interleavedObserved.last().completion)
    assertEquals(80L, completion.reportedOutputTokens)
    assertEquals(280L, completion.reportedTotalTokens)
    assertNotNull(completion.elapsed)
}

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

val openAiSseReductionPropertyTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    propertySuite(
        seeds = OpenAiPropertySeeds,
        name = "interleaved multi-item and multi-index SSE streams reduce identically to sequential streams",
        edgeCases = mapOf(
            "reasoning + 2 multi-part messages + tool call interleaved" to
                buildMultiItemCase(
                    responseId = "resp_multi_edge",
                    messageSpecCount = 2,
                    includeReasoning = true,
                    includeToolCall = true,
                    random = Random(77L),
                ),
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
        render = { "id=${it.responseId}, queues=${it.perStreamQueues.size}" },
        shrink = { case ->
            if (case.interleaveSeed == 0L) emptySequence() else sequenceOf(case.copy(interleaveSeed = 0L))
        },
        check = ::verifyMultiItemInterleavingCase,
    )

    propertySuite(
        seeds = OpenAiPropertySeeds,
        name = "promptCacheKey request projection covers override, fallback, explicit empty override, and omission",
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
        val request = projectResponsesApiRequest(
            model = OpenAiModelId("gpt-test"),
            input = emptyList(),
            promptCacheKey = case.promptCacheKey,
            threadId = case.threadId,
            turnId = case.turnId,
            windowId = case.threadId?.let { "$it:0" },
        )
        assertPromptCacheKeyWireProjection(OpenAiJsonCodec.encodeToString(ResponsesApiRequest.serializer(), request), case)
    }
}
