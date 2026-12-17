package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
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
    val credentialDigest: String = "",
    val turnId: String = "",
    val model: String = "",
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
    private var confirmedTurnState: String? = null
    private var healedEncryptedCompactionInTurn: Boolean = false

    fun isOwnedBy(candidateClient: OpenAiClient): Boolean = client === candidateClient

    fun hasHealedEncryptedCompaction(): Boolean = synchronized(lock) { healedEncryptedCompactionInTurn }

    fun markHealedEncryptedCompaction() {
        synchronized(lock) { healedEncryptedCompactionInTurn = true }
    }

    val currentBaselineForTest: ResponsesTurnBaseline?
        get() = synchronized(lock) { baseline }

    val isWebSocketDisabledForTurn: Boolean
        get() = synchronized(lock) { transportSession?.isWebSocketDisabledForTurn == true }

    /**
     * Begins a single logical sampling attempt within this Turn.
     *
     * A changed execution route, credential, Turn or window invalidates both the
     * connection baseline and the confirmed routing state before the next request.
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
                confirmedTurnState = null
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

    fun turnStateFor(requestToken: Long): String? = synchronized(lock) {
        confirmedTurnState.takeIf { !closed && activeRequestToken == requestToken }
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
        if (closed || activeRequestToken != candidate.requestToken || lastScopeIdentity != candidate.scopeIdentity) {
            return@synchronized false
        }
        if (candidate.responseId.isBlank() ||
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
    fun confirmRequest(
        requestToken: Long,
        expected: MainTrackFrontier,
        candidate: ResponsesTurnCandidate?,
        turnState: String?,
    ) = synchronized(lock) {
        if (closed || activeRequestToken != requestToken) return@synchronized
        confirmedTurnState = turnState
        val transport = transportSession
        baseline = if (candidate != null && pendingCandidate === candidate &&
            candidate.expectedFrontier == expected && candidate.requestToken == requestToken &&
            lastScopeIdentity == candidate.scopeIdentity && transport?.isConnectionOpen == true &&
            transport.currentConnectionGeneration == candidate.connectionGeneration
        ) ResponsesTurnBaseline(
            candidate.scopeIdentity, candidate.connectionGeneration, candidate.fullRequest,
            candidate.responseId, candidate.outputItems,
        ) else null
        pendingCandidate = null
        activeRequestToken = null
    }

    /** Clears transport state after a failed or aborted request. */
    fun finishWithoutBaseline(requestToken: Long) {
        synchronized(lock) {
            if (activeRequestToken != requestToken) return
            pendingCandidate = null
            baseline = null
            confirmedTurnState = null
            activeRequestToken = null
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
            confirmedTurnState = null
        }
    }

    override fun reset() {
        val transport = synchronized(lock) {
            baseline = null
            pendingCandidate = null
            confirmedTurnState = null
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
            confirmedTurnState = null
            activeRequestToken = null
            val current = transportSession
            transportSession = null
            current
        }
        transport?.close()
    }
}

/** Wire alignment alone does not prove that storage will replay every output item. */
internal fun List<ResponseItem.HistoryItem>.canReplayWebSocketBaseline(): Boolean =
    all { item ->
        when (item) {
            is ResponseItem.Reasoning -> !item.encryptedContent.isNullOrBlank()
            is ResponseItem.Message -> item.role != MessageRole.Tool &&
                (item.role != MessageRole.Assistant || item.content.isNotEmpty())
            else -> true
        }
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
