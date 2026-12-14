package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTurnSession
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWebSocketContext
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Non-secret Turn execution scope identity used to fence WebSocket v2 connection
 * and continuation reuse. Never stores bearer tokens, API keys, turn states, or
 * raw [io.github.stream29.kodex.openai.ProviderTarget] instances.
 */
internal data class ResponsesTurnScopeIdentity(
    val endpoint: String,
    val providerId: String,
    val accountId: String?,
    val protocol: OpenAiResponsesProtocol,
    val windowId: String,
    val cwd: AgentCwd,
    val revertClock: Long,
    val turnClock: Long,
)

/**
 * Confirmed in-memory continuation anchor for the active WebSocket v2 connection
 * within one Turn. [lastRequest] is always the full projected request snapshot,
 * never a trimmed incremental frame.
 */
internal data class ResponsesTurnBaseline(
    val scopeIdentity: ResponsesTurnScopeIdentity,
    val connectionGeneration: Long,
    val lastRequest: ResponsesApiRequest,
    val lastResponseId: String,
    val lastOutputItems: List<ResponseItem>,
)

/**
 * Uncommitted continuation candidate staged when `response.completed` is observed
 * and promoted to [ResponsesTurnBaseline] only after durable storage commit succeeds.
 */
internal data class ResponsesTurnCandidate(
    val scopeIdentity: ResponsesTurnScopeIdentity,
    val connectionGeneration: Long,
    val requestToken: Long,
    val expectedFrontier: MainTrackFrontier,
    val fullRequest: ResponsesApiRequest,
    val responseId: String,
    val outputItems: List<ResponseItem>,
)

/**
 * Turn-scoped stateful Responses transport session owned by the active Turn host
 * and borrowed across per-step [ResponsesLlmProvider] reconstructions.
 *
 * Strictly in-memory and never shared across Turns, leases, forks, or Agents.
 */
internal class ResponsesTurnSession(
    private val client: OpenAiClient,
) : AgentLlmTurnSession {
    private val lock = Any()
    private var closed: Boolean = false
    private var transportSession: OpenAiResponsesTurnSession? = null
    private var lastScopeIdentity: ResponsesTurnScopeIdentity? = null
    private var baseline: ResponsesTurnBaseline? = null
    private var pendingCandidate: ResponsesTurnCandidate? = null
    private var nextRequestToken: Long = 0L
    private var activeRequestToken: Long? = null
    private var healedEncryptedCompactionInTurn: Boolean = false

    fun isOwnedBy(candidateClient: OpenAiClient): Boolean = client === candidateClient

    fun hasHealedEncryptedCompaction(): Boolean = synchronized(lock) { healedEncryptedCompactionInTurn }

    fun markHealedEncryptedCompaction() {
        synchronized(lock) {
            healedEncryptedCompactionInTurn = true
        }
    }

    val currentBaselineForTest: ResponsesTurnBaseline?
        get() = synchronized(lock) { baseline }

    val isWebSocketDisabledForTurn: Boolean
        get() = synchronized(lock) { transportSession?.isWebSocketDisabledForTurn == true }

    /**
     * Begins a single logical sampling attempt within this Turn.
     *
     * If [scopeIdentity] changed (endpoint, providerId, accountId, protocol, windowId,
     * cwd, revertClock, or turnClock), resets and closes any existing connection before
     * returning the new request token.
     */
    fun beginRequest(scopeIdentity: ResponsesTurnScopeIdentity): Long {
        val toReset: OpenAiResponsesTurnSession?
        val token: Long
        synchronized(lock) {
            check(!closed) { "ResponsesTurnSession is closed." }
            val scopeChanged = lastScopeIdentity != null && lastScopeIdentity != scopeIdentity
            if (scopeChanged) {
                baseline = null
                pendingCandidate = null
                toReset = transportSession
            } else {
                toReset = null
            }
            lastScopeIdentity = scopeIdentity
            token = ++nextRequestToken
            activeRequestToken = token
            pendingCandidate = null
        }
        toReset?.resetConnection()
        return token
    }

    /**
     * Lazily opens or borrows the client-level [OpenAiResponsesTurnSession] only when
     * the current request is eligible for ChatGPT OAuth stateless-store WebSocket v2.
     */
    fun openOrBorrowTransportSession(
        protocol: OpenAiResponsesProtocol,
        storeResponses: Boolean,
    ): OpenAiResponsesTurnSession? {
        if (storeResponses || protocol != OpenAiResponsesProtocol.ChatGptOAuth) {
            return null
        }
        synchronized(lock) {
            if (closed) return null
            transportSession?.let { return it }
        }
        val opened = client.openResponsesTurnSession() ?: return null
        var discardDuplicate: OpenAiResponsesTurnSession? = null
        val selected = synchronized(lock) {
            when {
                closed -> {
                    discardDuplicate = opened
                    null
                }
                transportSession == null -> {
                    transportSession = opened
                    opened
                }
                else -> {
                    discardDuplicate = opened
                    transportSession
                }
            }
        }
        discardDuplicate?.close()
        return selected
    }

    /**
     * Selects [OpenAiResponsesWireSelection.Incremental] iff the active WebSocket
     * connection generation, Turn scope identity, all non-input request properties,
     * and strict `I == P ++ O ++ D` (`D` non-empty) prefix equality all hold.
     * Any mismatch clears the stale baseline and returns [OpenAiResponsesWireSelection.Full].
     */
    fun selectWireRequest(
        requestToken: Long,
        scopeIdentity: ResponsesTurnScopeIdentity,
        context: OpenAiResponsesWebSocketContext,
    ): OpenAiResponsesWireSelection = synchronized(lock) {
        if (closed || activeRequestToken != requestToken) {
            baseline = null
            return@synchronized OpenAiResponsesWireSelection.Full
        }
        val current = baseline ?: return@synchronized OpenAiResponsesWireSelection.Full
        if (!context.connectionReused ||
            current.scopeIdentity != scopeIdentity ||
            current.connectionGeneration != context.connectionGeneration ||
            current.lastResponseId.isBlank() ||
            context.fullRequest.store ||
            !context.fullRequest.stream ||
            !responsesRequestNonInputFieldsEqual(current.lastRequest, context.fullRequest)
        ) {
            baseline = null
            return@synchronized OpenAiResponsesWireSelection.Full
        }
        val delta = extractStrictIncrementalDelta(
            previousInput = current.lastRequest.input,
            previousOutput = current.lastOutputItems,
            currentInput = context.fullRequest.input,
        )
        if (delta == null) {
            baseline = null
            return@synchronized OpenAiResponsesWireSelection.Full
        }
        OpenAiResponsesWireSelection.Incremental(
            previousResponseId = current.lastResponseId,
            deltaInput = delta,
        )
    }

    /** Stages a candidate after `response.completed` without publishing it as baseline yet. */
    fun stageCandidate(candidate: ResponsesTurnCandidate): Boolean = synchronized(lock) {
        val transport = transportSession
        if (closed ||
            activeRequestToken != candidate.requestToken ||
            lastScopeIdentity != candidate.scopeIdentity ||
            candidate.responseId.isBlank() ||
            transport == null ||
            !transport.isConnectionOpen ||
            transport.currentConnectionGeneration != candidate.connectionGeneration
        ) {
            pendingCandidate = null
            baseline = null
            return@synchronized false
        }
        pendingCandidate = candidate
        true
    }

    /**
     * Publishes a previously staged [candidate] as the active [ResponsesTurnBaseline]
     * only after durable storage commit succeeds on the same live connection generation.
     */
    fun confirmCandidate(requestToken: Long, candidate: ResponsesTurnCandidate): Boolean = synchronized(lock) {
        val transport = transportSession
        if (closed ||
            activeRequestToken != requestToken ||
            pendingCandidate != candidate ||
            lastScopeIdentity != candidate.scopeIdentity ||
            transport == null ||
            !transport.isConnectionOpen ||
            transport.currentConnectionGeneration != candidate.connectionGeneration
        ) {
            pendingCandidate = null
            baseline = null
            if (activeRequestToken == requestToken) {
                activeRequestToken = null
            }
            return@synchronized false
        }
        pendingCandidate = null
        baseline = ResponsesTurnBaseline(
            scopeIdentity = candidate.scopeIdentity,
            connectionGeneration = candidate.connectionGeneration,
            lastRequest = candidate.fullRequest,
            lastResponseId = candidate.responseId,
            lastOutputItems = candidate.outputItems,
        )
        activeRequestToken = null
        true
    }

    /** Clears any staged candidate and active baseline after a failed, aborted, or non-WS request. */
    fun finishWithoutBaseline(requestToken: Long) {
        synchronized(lock) {
            pendingCandidate = null
            baseline = null
            if (activeRequestToken == requestToken) {
                activeRequestToken = null
            }
        }
    }

    /**
     * Clears the in-memory continuation baseline while keeping a still-healthy
     * WebSocket connection open (used before single full-request recovery after
     * an explicit missing-continuation error).
     */
    fun clearBaseline() {
        synchronized(lock) {
            pendingCandidate = null
            baseline = null
        }
    }

    override fun reset() {
        val transport = synchronized(lock) {
            baseline = null
            pendingCandidate = null
            activeRequestToken = null
            transportSession
        }
        transport?.resetConnection()
    }

    override fun close() {
        val transport = synchronized(lock) {
            closed = true
            baseline = null
            pendingCandidate = null
            activeRequestToken = null
            val current = transportSession
            transportSession = null
            current
        }
        transport?.close()
    }
}

internal data class MergedResponseOutput(
    val historyItems: List<ResponseItem.HistoryItem>,
    /** Non-null only when output indices and items strictly align with persisted projection. */
    val baselineItems: List<ResponseItem>?,
)

/**
 * Merges `response.output_item.done` items with `response.completed.response.output`
 * by output index without duplicating items, and verifies strict alignment with what
 * will be persisted and re-projected into subsequent model inputs.
 */
internal fun mergeCompletedOutputs(
    done: Map<Long, ResponseItem>,
    completedOutput: List<ResponseItem>,
    hadOutputConflict: Boolean,
): MergedResponseOutput {
    val rawOrdered: List<ResponseItem> = if (completedOutput.isEmpty()) {
        done.entries.sortedBy { it.key }.map { it.value }
    } else {
        completedOutput
    }
    val historyItems = rawOrdered.filterIsInstance<ResponseItem.HistoryItem>()
    if (hadOutputConflict) {
        return MergedResponseOutput(historyItems = historyItems, baselineItems = null)
    }
    val indicesAligned = if (completedOutput.isEmpty()) {
        done.size == rawOrdered.size &&
            (0L until done.size.toLong()).all { it in done }
    } else {
        done.all { (index, doneItem) ->
            index in 0L until completedOutput.size.toLong() &&
                responseItemsStrictlyEqual(completedOutput[index.toInt()], doneItem)
        }
    }
    if (!indicesAligned || historyItems.size != rawOrdered.size) {
        return MergedResponseOutput(historyItems = historyItems, baselineItems = null)
    }
    val allRoundTripProjected = historyItems.all { item ->
        when (item) {
            is ResponseItem.Reasoning -> !item.encryptedContent.isNullOrBlank()
            is ResponseItem.Message -> item.role != MessageRole.Tool &&
                (item.role != MessageRole.Assistant || item.content.isNotEmpty())
            else -> true
        }
    }
    return MergedResponseOutput(
        historyItems = historyItems,
        baselineItems = if (allRoundTripProjected) historyItems else null,
    )
}

private val IgnoredIncrementalWireKeys: Set<String> = setOf(
    "input",
    "previous_response_id",
    "include",
    "client_metadata",
)

private val PureTracingMetadataKeys: Set<String> = setOf(
    "trace_id",
    "span_id",
    "request_id",
)

/**
 * Compares all non-input properties of two full [ResponsesApiRequest] snapshots.
 *
 * Uses exhaustive destructuring plus a wire-JSON equality check so newly added
 * request fields default to requiring strict equality. Only transport-derived
 * `previous_response_id` and proven pure tracing keys are excluded.
 */
internal fun responsesRequestNonInputFieldsEqual(
    previous: ResponsesApiRequest,
    current: ResponsesApiRequest,
): Boolean {
    val (
        prevModel,
        _,
        prevInstructions,
        prevStore,
        _,
        prevTools,
        prevToolChoice,
        prevParallelToolCalls,
        prevReasoning,
        prevInclude,
        prevServiceTier,
        prevPromptCacheKey,
        prevText,
        prevClientMetadata,
    ) = previous
    val (
        currModel,
        _,
        currInstructions,
        currStore,
        _,
        currTools,
        currToolChoice,
        currParallelToolCalls,
        currReasoning,
        currInclude,
        currServiceTier,
        currPromptCacheKey,
        currText,
        currClientMetadata,
    ) = current

    if (prevModel != currModel) return false
    if (prevInstructions != currInstructions) return false
    if (prevStore != currStore || currStore) return false
    if (previous.stream != current.stream || !current.stream) return false
    if (prevTools != currTools) return false
    if (prevToolChoice != currToolChoice) return false
    if (prevParallelToolCalls != currParallelToolCalls) return false
    if (prevReasoning != currReasoning) return false
    if (prevInclude != currInclude) return false
    if (prevServiceTier != currServiceTier) return false
    if (prevPromptCacheKey != currPromptCacheKey) return false
    if (prevText != currText) return false
    if (!clientMetadataEqual(prevClientMetadata, currClientMetadata)) return false

    val prevWire = (OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), previous) as JsonObject)
        .filterKeys { it !in IgnoredIncrementalWireKeys }
    val currWire = (OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), current) as JsonObject)
        .filterKeys { it !in IgnoredIncrementalWireKeys }
    return prevWire == currWire
}

private fun clientMetadataEqual(
    previous: CodexResponsesClientMetadata?,
    current: CodexResponsesClientMetadata?,
): Boolean {
    if (previous == null && current == null) return true
    if (previous == null || current == null) return false
    if (previous.installationId != current.installationId) return false
    if (previous.sessionId != current.sessionId) return false
    if (previous.threadId != current.threadId) return false
    if (previous.turnId != current.turnId) return false
    if (previous.windowId != current.windowId) return false
    if (previous.turnMetadata == current.turnMetadata) return true
    val prevJson = parseMetadataJsonOrNull(previous.turnMetadata) ?: return false
    val currJson = parseMetadataJsonOrNull(current.turnMetadata) ?: return false
    return prevJson.withoutTracingKeys() == currJson.withoutTracingKeys()
}

private fun parseMetadataJsonOrNull(raw: String): JsonElement? = try {
    OpenAiJsonCodec.parseToJsonElement(raw)
} catch (_: Exception) {
    null
}

private fun JsonElement.withoutTracingKeys(): JsonElement =
    if (this is JsonObject) JsonObject(filterKeys { it !in PureTracingMetadataKeys }) else this

/**
 * Extracts strict suffix `D` when `currentInput == previousInput ++ previousOutput ++ D`
 * holds item-by-item and `D` is non-empty; otherwise returns `null` to force full replay.
 */
internal fun extractStrictIncrementalDelta(
    previousInput: List<ResponseItem>,
    previousOutput: List<ResponseItem>,
    currentInput: List<ResponseItem>,
): List<ResponseItem>? {
    val prefixSize = previousInput.size + previousOutput.size
    if (currentInput.size <= prefixSize) return null
    for (i in previousInput.indices) {
        if (!responseItemsStrictlyEqual(previousInput[i], currentInput[i])) return null
    }
    for (i in previousOutput.indices) {
        if (!responseItemsStrictlyEqual(previousOutput[i], currentInput[previousInput.size + i])) return null
    }
    return currentInput.subList(prefixSize, currentInput.size).toList()
}

internal fun responseItemsStrictlyEqual(previous: ResponseItem, current: ResponseItem): Boolean {
    if (previous is ResponseItem.Other || current is ResponseItem.Other) return false
    return previous == current
}
