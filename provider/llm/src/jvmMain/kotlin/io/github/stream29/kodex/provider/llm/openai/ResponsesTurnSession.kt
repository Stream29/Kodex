package io.github.stream29.kodex.provider.llm.openai

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTurnSession
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWebSocketContext
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Process-local catalog identity compared strictly by reference without retaining secrets in logs. */
internal class CatalogIdentityKey(private val identity: Any) {
    override fun equals(other: Any?): Boolean = other is CatalogIdentityKey && identity === other.identity
    override fun hashCode(): Int = System.identityHashCode(identity)
    override fun toString(): String = "CatalogIdentityKey@${System.identityHashCode(identity)}"
}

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
    val catalogIdentity: CatalogIdentityKey? = null,
    val privateBindingGeneration: String? = null,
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
 * WebSocket v2 continuation payload attached to a [ResponsesTurnCandidate].
 * Promoted to [ResponsesTurnBaseline] only once the owning candidate is proved
 * durably committed in the next [ModelWindow] on the same live connection generation.
 */
internal data class ResponsesWsBaselineCandidate(
    val connectionGeneration: Long,
    val fullRequest: ResponsesApiRequest,
    val responseId: String,
    val outputItems: List<ResponseItem>,
)

/**
 * Uncommitted attempt candidate staged after a clean `response.completed`.
 * Never used directly as a wire baseline or routing hint until the subsequent
 * [ModelWindow] proves that its exact commit group was durably persisted.
 */
internal data class ResponsesTurnCandidate(
    val scopeIdentity: ResponsesTurnScopeIdentity,
    val requestToken: Long,
    val expectedFrontier: MainTrackFrontier,
    val expectedHead: HistoryPosition?,
    val expectedCheckpoint: HistoryPosition?,
    val logicalRequestId: String,
    val responseId: String?,
    val committedParts: List<AgentCommit>,
    val expectedToolCallIds: List<String>,
    val confirmedTurnState: String?,
    val wsBaseline: ResponsesWsBaselineCandidate? = null,
)

/** Owned by one OpenAI provider for one turn. Only OAuth opens a transport. */
internal class ResponsesTurnSession(
    private val client: OpenAiClient,
) : AutoCloseable {
    private val lock = Any()
    private var closed: Boolean = false
    private var transportSession: OpenAiResponsesTurnSession? = null
    private var lastScopeIdentity: ResponsesTurnScopeIdentity? = null
    private var baseline: ResponsesTurnBaseline? = null
    private var pendingCandidate: ResponsesTurnCandidate? = null
    private var nextRequestToken: Long = 0L
    private var activeRequestToken: Long? = null
    private var confirmedTurnState: String? = null

    val isWebSocketDisabledForTurn: Boolean
        get() = synchronized(lock) { transportSession?.isWebSocketDisabledForTurn == true }

    /**
     * Begins a single logical sampling attempt at the durable [boundary] and [window].
     *
     * Any scope, turn, window, credential, or catalog change invalidates prior state.
     * Within the same scope, a previously staged [pendingCandidate] is promoted to
     * [baseline] / [confirmedTurnState] iff [window] proves its exact commit group
     * was durably persisted (and, for WS continuation, the same live connection
     * generation is still open). An uncommitted candidate never substitutes for
     * durable state and clears prior continuation state.
     */
    fun beginRequest(
        scopeIdentity: ResponsesTurnScopeIdentity,
        boundary: ExecutionBoundary,
        window: ModelWindow,
    ): Long {
        val toReset: OpenAiResponsesTurnSession?
        val toClose: OpenAiResponsesTurnSession?
        val token: Long
        synchronized(lock) {
            check(!closed) { "ResponsesTurnSession is closed." }
            val previous = lastScopeIdentity
            val catalogChanged = previous != null && previous.catalogIdentity != scopeIdentity.catalogIdentity
            val scopeChanged = previous != null && previous != scopeIdentity
            when {
                catalogChanged -> {
                    baseline = null
                    pendingCandidate = null
                    confirmedTurnState = null
                    toClose = transportSession
                    transportSession = null
                    toReset = null
                }
                scopeChanged -> {
                    baseline = null
                    pendingCandidate = null
                    confirmedTurnState = null
                    toClose = null
                    toReset = transportSession
                }
                else -> {
                    toClose = null
                    toReset = null
                    reconcileStagedCandidateLocked(scopeIdentity, boundary, window)
                }
            }
            lastScopeIdentity = scopeIdentity
            token = ++nextRequestToken
            activeRequestToken = token
        }
        toClose?.close()
        toReset?.resetConnection()
        return token
    }

    private fun reconcileStagedCandidateLocked(
        scopeIdentity: ResponsesTurnScopeIdentity,
        boundary: ExecutionBoundary,
        window: ModelWindow,
    ) {
        val transport = transportSession
        val liveGeneration = if (transport?.isConnectionOpen == true) transport.currentConnectionGeneration else null
        val staged = pendingCandidate
        pendingCandidate = null
        if (staged != null) {
            if (staged.scopeIdentity == scopeIdentity && staged.isDurablyCommittedIn(boundary, window)) {
                confirmedTurnState = staged.confirmedTurnState
                val ws = staged.wsBaseline
                baseline = if (ws != null && liveGeneration == ws.connectionGeneration && ws.responseId.isNotBlank()) {
                    ResponsesTurnBaseline(
                        scopeIdentity = scopeIdentity,
                        connectionGeneration = ws.connectionGeneration,
                        lastRequest = ws.fullRequest,
                        lastResponseId = ws.responseId,
                        lastOutputItems = ws.outputItems,
                    )
                } else {
                    null
                }
            } else {
                baseline = null
                confirmedTurnState = null
            }
            return
        }
        val current = baseline ?: return
        if (current.scopeIdentity != scopeIdentity || liveGeneration != current.connectionGeneration) {
            baseline = null
        }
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
    ): OpenAiResponsesTurnSession? {
        if (protocol != OpenAiResponsesProtocol.ChatGptOAuth) {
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
     * Any mismatch or reconnection clears the stale baseline and returns
     * [OpenAiResponsesWireSelection.Full].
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

    /**
     * Stages an uncommitted attempt candidate after a verified `response.completed`.
     * Clears any older [baseline] so only a durably verified commit of this attempt can
     * become the next continuation anchor.
     */
    fun stageCandidate(candidate: ResponsesTurnCandidate): Boolean = synchronized(lock) {
        if (closed || activeRequestToken != candidate.requestToken || lastScopeIdentity != candidate.scopeIdentity) {
            return@synchronized false
        }
        val transport = transportSession
        val validWs = candidate.wsBaseline?.takeIf { ws ->
            ws.responseId.isNotBlank() &&
                transport != null &&
                transport.isConnectionOpen &&
                transport.currentConnectionGeneration == ws.connectionGeneration
        }
        baseline = null
        pendingCandidate = candidate.copy(wsBaseline = validWs)
        activeRequestToken = null
        true
    }

    /** Clears transport continuation state after a failed, intercepted, or aborted attempt. */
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
     * Clears in-memory continuation baseline and turn state while keeping a healthy
     * WebSocket connection open (used after explicit `previous_response_id` rejection).
     */
    fun clearBaseline(requestToken: Long? = null) {
        synchronized(lock) {
            if (requestToken != null && activeRequestToken != null && activeRequestToken != requestToken) return
            pendingCandidate = null
            baseline = null
            confirmedTurnState = null
            if (requestToken != null && activeRequestToken == requestToken) {
                activeRequestToken = null
            }
        }
    }

    fun reset() {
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

/**
 * Verifies solely from the durable [boundary] and [window] that this uncommitted
 * attempt's exact commit group was durably persisted at `expectedHead.commitIndex + 1`.
 */
internal fun ResponsesTurnCandidate.isDurablyCommittedIn(
    boundary: ExecutionBoundary,
    window: ModelWindow,
): Boolean {
    if (boundary.frontier.revertClock != expectedFrontier.revertClock ||
        boundary.frontier.turnClock != expectedFrontier.turnClock
    ) {
        return false
    }
    val head = boundary.head ?: return false
    val prevHead = expectedHead ?: return false
    if (prevHead.commitIndex == Long.MAX_VALUE) return false
    val expectedCommitIndex = prevHead.commitIndex + 1L
    if (head.commitIndex < expectedCommitIndex || boundary.frontier.mainTrackIndex < expectedCommitIndex) {
        return false
    }
    if (window.checkpoint?.position != expectedCheckpoint) return false
    val group = window.suffix.filter { it.commitIndex == expectedCommitIndex }
    val expectedCount = committedParts.size + if (expectedToolCallIds.isNotEmpty()) 1 else 0
    if (group.size != expectedCount) return false
    if (group.any { it.commit is Completed.Failure || it.commit is IndexEvent.Steer.TurnAborted }) return false
    var matchedReceipt = false
    for (i in committedParts.indices) {
        val row = group[i]
        if (row.partIndex != i || row.commit != committedParts[i]) return false
        val diagnostics = row.commit.receiptDiagnosticsOrNull()
        if (diagnostics != null &&
            diagnostics.responseId == responseId &&
            diagnostics.responses?.logicalRequestId == logicalRequestId &&
            diagnostics.responses?.outcome == "Success"
        ) {
            matchedReceipt = true
        }
    }
    if (!matchedReceipt) return false
    if (expectedToolCallIds.isNotEmpty()) {
        val pendingRow = group[committedParts.size]
        if (pendingRow.partIndex != committedParts.size) return false
        val snapshot = pendingRow.commit as? Snapshot.PendingTools ?: return false
        if (snapshot.items.size != expectedToolCallIds.size) return false
        for (i in expectedToolCallIds.indices) {
            val call = snapshot.items[i] as? PendingToolCall ?: return false
            if (call.callId != expectedToolCallIds[i]) return false
        }
    }
    return true
}

private fun AgentCommit.receiptDiagnosticsOrNull(): TokenCountDiagnostics? = when (this) {
    is LlmRequestMeta.Response -> diagnostics
    is StableResponsesObservation -> diagnostics
    else -> null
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

internal val KnownResponsesRequestWireKeys: Set<String> = setOf(
    "model",
    "input",
    "instructions",
    "store",
    "previous_response_id",
    "tools",
    "tool_choice",
    "parallel_tool_calls",
    "reasoning",
    "include",
    "service_tier",
    "prompt_cache_key",
    "text",
    "client_metadata",
    "stream",
)

internal val KnownClientMetadataWireKeys: Set<String> = setOf(
    "x-codex-installation-id",
    "session_id",
    "thread_id",
    "turn_id",
    "x-codex-window-id",
    "x-codex-turn-metadata",
)

internal fun descriptorMatchesKnownKeys(
    descriptor: SerialDescriptor,
    knownKeys: Set<String>,
): Boolean = descriptor.kind == StructureKind.CLASS &&
    descriptor.elementsCount == knownKeys.size &&
    descriptor.elementNames.toSet() == knownKeys

private val SupportedResponsesSchema: Boolean =
    descriptorMatchesKnownKeys(ResponsesApiRequest.serializer().descriptor, KnownResponsesRequestWireKeys) &&
        descriptorMatchesKnownKeys(CodexResponsesClientMetadata.serializer().descriptor, KnownClientMetadataWireKeys)

private val ToolSpecListSerializer = ListSerializer(ToolSpec.serializer())

private val PureTracingMetadataKeys: Set<String> = setOf(
    "trace_id",
    "span_id",
    "request_id",
)

/**
 * Compares all non-input properties of two full [ResponsesApiRequest] snapshots
 * without encoding the full `input` history.
 *
 * Top-level descriptors are verified against known wire key sets so schema drift
 * falls back conservatively to full replay. Nested fields that may carry raw
 * [JsonElement] payloads are compared by compact wire JSON when not identical
 * references to distinguish `JsonLiteral` from `JsonUnquotedLiteral`.
 */
internal fun responsesRequestNonInputFieldsEqual(
    previous: ResponsesApiRequest,
    current: ResponsesApiRequest,
): Boolean {
    if (!SupportedResponsesSchema) return false
    if (previous.store || current.store) return false
    if (!previous.stream || !current.stream) return false
    if (!clientMetadataEqual(previous.clientMetadata, current.clientMetadata)) return false
    val prevStripped = previous.copy(input = emptyList(), previousResponseId = null, clientMetadata = null)
    val currStripped = current.copy(input = emptyList(), previousResponseId = null, clientMetadata = null)
    if (prevStripped != currStripped) return false
    if (previous.text !== current.text &&
        previous.text.format != null &&
        OpenAiJsonCodec.encodeToString(TextControls.serializer(), previous.text) !=
        OpenAiJsonCodec.encodeToString(TextControls.serializer(), current.text)
    ) {
        return false
    }
    if (previous.tools !== current.tools &&
        OpenAiJsonCodec.encodeToString(ToolSpecListSerializer, previous.tools) !=
        OpenAiJsonCodec.encodeToString(ToolSpecListSerializer, current.tools)
    ) {
        return false
    }
    return true
}

private fun clientMetadataEqual(
    previous: CodexResponsesClientMetadata?,
    current: CodexResponsesClientMetadata?,
): Boolean {
    if (previous == null && current == null) return true
    if (previous == null || current == null) return false
    if (previous.copy(turnMetadata = current.turnMetadata) != current) return false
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
