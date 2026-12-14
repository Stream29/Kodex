package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiResponseResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2ProtocolException
import io.github.stream29.kodex.openai.client.OpenAiAuthenticationUnavailable
import io.github.stream29.kodex.openai.client.modelCatalogTransportFailure
import io.github.stream29.kodex.openai.client.reportModelCatalogDecodeFailure
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2StreamFailureException
import io.github.stream29.kodex.openai.client.OpenAiRemoteCompactionV2StreamIncompleteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlin.time.Duration
import kotlin.time.Instant

/** Parsed HTTP `Retry-After` directive for `/models` rate-limit backoff. */
public sealed interface OpenAiRetryAfter {
    public data class Delay(public val duration: Duration) : OpenAiRetryAfter
    public data class Until(public val instant: Instant) : OpenAiRetryAfter
}

/** Structured `/models` transport outcome that preserves HTTP status and separates decode failures. */
public sealed interface OpenAiModelCatalogFetchResult {
    public data class Success(public val response: ModelsResponse) : OpenAiModelCatalogFetchResult
    public data object AuthUnavailable : OpenAiModelCatalogFetchResult
    public data class HttpFailure(
        public val statusCode: Int,
        public val retryAfter: OpenAiRetryAfter? = null,
        public val diagnostic: OpenAiFailureDiagnostic? = null,
    ) : OpenAiModelCatalogFetchResult
    /**
     * No usable HTTP status was available. The default [OpenAiClient.fetchModelCatalog]
     * adapter can also receive a provider error from `listModels` without its HTTP status.
     */
    public data class TransportFailure(
        public val timedOut: Boolean,
        public val detail: String? = null,
        public val providerError: OpenAiFailureDiagnostic? = null,
    ) : OpenAiModelCatalogFetchResult
    /** Decode details are reported at the client boundary; this marker preserves existing consumers. */
    public data object DecodeFailure : OpenAiModelCatalogFetchResult
}

/**
 * Explicit upstream provider protocol supplied when opening or using a
 * Turn-scoped Responses transport session.
 *
 * Transport code must never guess protocol capabilities from an endpoint URL
 * or account header alone.
 */
public enum class OpenAiResponsesProtocol {
    /** Verified ChatGPT OAuth subscription protocol (`chatgpt_oauth`). */
    ChatGptOAuth,

    /** OpenAI-compatible API-key or relay protocol (`codex_api`), locked to stateless HTTP SSE (L0). */
    CodexApi,

    /** Protocol evidence was not supplied; treated conservatively as stateless HTTP SSE (L0). */
    Unknown,
}

/** Concrete wire transport chosen for one Responses attempt. */
public enum class OpenAiResponsesTransport(public val wireName: String) {
    HttpSse("http_sse"),
    WebSocketV2("ws_v2"),
}

/** Whether a Responses request sent the full projected input or an incremental delta. */
public enum class OpenAiResponsesRequestMode(public val wireName: String) {
    Full("full"),
    Incremental("incremental"),
}

/**
 * Context passed to the caller's incremental selection strategy after the
 * client projects the full [ResponsesApiRequest] snapshot and has a live
 * WebSocket v2 connection ready for the current Turn.
 *
 * Callers inspect [fullRequest] and [connectionGeneration] to decide between
 * full and incremental delivery without constructing a second wire DTO.
 */
public data class OpenAiResponsesWebSocketContext(
    /** Monotonic connection generation within this Turn session (increments on every handshake). */
    public val connectionGeneration: Long,
    /** `true` when sending on an already-open WebSocket connection rather than a fresh handshake. */
    public val connectionReused: Boolean,
    /** Full [ResponsesApiRequest] snapshot projected by the client from the operation arguments. */
    public val fullRequest: ResponsesApiRequest,
)

/** Caller selection between full and incremental WebSocket v2 `response.create` delivery. */
public sealed interface OpenAiResponsesWireSelection {
    /** Send the full projected [ResponsesApiRequest] with `previous_response_id` omitted. */
    public data object Full : OpenAiResponsesWireSelection

    /**
     * Send an incremental delta referencing [previousResponseId] with [deltaInput],
     * reusing all other projected request options from the client's full snapshot.
     */
    public data class Incremental(
        public val previousResponseId: String,
        public val deltaInput: List<ResponseItem>,
    ) : OpenAiResponsesWireSelection {
        init {
            require(previousResponseId.isNotBlank()) { "previousResponseId must not be blank." }
            require(deltaInput.isNotEmpty()) { "Incremental deltaInput must not be empty." }
        }
    }
}

/**
 * Final transport dispatch metadata reported once a Turn-scoped Responses
 * request commits to either WebSocket v2 or HTTP SSE delivery.
 */
public data class OpenAiResponsesDispatch(
    public val transport: OpenAiResponsesTransport,
    public val requestMode: OpenAiResponsesRequestMode,
    /** Active WebSocket connection generation when [transport] is [OpenAiResponsesTransport.WebSocketV2]; `null` for HTTP SSE. */
    public val connectionGeneration: Long?,
    /** Full [ResponsesApiRequest] snapshot projected by the client from the operation arguments. */
    public val fullRequest: ResponsesApiRequest,
    /** `true` when the wire request carried a non-blank `previous_response_id`. */
    public val usedPreviousResponseId: Boolean,
)

/**
 * Turn-scoped streaming Responses transport session capable of reusing a single
 * WebSocket v2 connection across sequential requests within one Turn while
 * degrading cleanly to full HTTP SSE on the same request snapshot when required.
 *
 * Instances are owned by a single Turn and must not be shared across Turns,
 * leases, forks, or concurrent sampling calls.
 */
public interface OpenAiResponsesTurnSession : AutoCloseable {
    /** Active live WebSocket connection generation, or `0L` when no live connection is open. */
    public val currentConnectionGeneration: Long

    /** Whether a live WebSocket connection is currently open for this Turn session. */
    public val isConnectionOpen: Boolean

    /** Whether WebSocket v2 has been disabled for the remainder of this Turn after a fallback. */
    public val isWebSocketDisabledForTurn: Boolean

    /**
     * Closes any active WebSocket connection and invalidates its generation
     * without clearing [isWebSocketDisabledForTurn].
     */
    public fun resetConnection()

    /**
     * Executes one streaming Responses operation within this Turn session using
     * the same flattened operation arguments as [OpenAiClient.createResponse].
     *
     * The returned [Flow] is cold (connection setup happens on collection) and
     * exposes client read observations via [withReadObservations].
     */
    public suspend fun createResponse(
        model: OpenAiModelId,
        input: List<ResponseItem>,
        instructions: String = "",
        store: Boolean = false,
        previousResponseId: String? = null,
        tools: List<ToolSpec> = emptyList(),
        toolChoice: ToolChoice = ToolChoice.Auto,
        parallelToolCalls: Boolean = false,
        reasoning: Reasoning = Reasoning(),
        include: Set<ResponseInclude> = emptySet(),
        serviceTier: ServiceTier = ServiceTier.Default,
        promptCacheKey: String? = null,
        text: TextControls = TextControls(),
        installationId: String? = null,
        sessionId: String? = null,
        threadId: String? = null,
        turnId: String? = null,
        windowId: String? = null,
        threadSource: String? = null,
        turnTrigger: String? = null,
        turnState: String? = null,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit = {},
        target: ProviderTarget? = null,
        protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)? = null,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit = {},
    ): Flow<ResponsesStreamEvent>

    /** Idempotently releases any active or in-flight WebSocket connection owned by this Turn. */
    override fun close()
}

/**
 * Bearer-authenticated OpenAI transport for one currently selected account.
 *
 * Every request observes the authentication store at submission time. JSON
 * operations return a structured [OpenAiResponseResult] for provider error
 * responses; authentication, transport, decoding, and cancellation failures
 * propagate instead of becoming a successful payload. Responses operations
 * expose protocol events as a [Flow], not a synthesized response object.
 *
 * Responses operations preserve the explicitly requested service tier rather
 * than substituting another tier or omitting a non-default selection. For
 * [ServiceTier.Ultrafast] on the Codex backend, ordinary generation and remote
 * compaction send `service_tier="ultrafast"` and
 * `x-codex-routing-hint: model=<request model>;tier=ultrafast`, derived from
 * the same request snapshot. This Ultrafast routing header is request-local:
 * other tiers and unrelated operations do not inherit it. The Codex backend
 * path does not add the API-specific `OpenAI-Service-Tier` header.
 */
public interface OpenAiClient : AutoCloseable {
    /**
     * Lists available model metadata from the selected account or [target].
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun listModels(
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<ModelsResponse>

    /**
     * Fetches `/models` for the currently selected account or [target] with explicit
     * status-first error classification (auth unavailable, HTTP status + optional
     * `Retry-After`, transport/timeout, or decode failure).
     */
    public suspend fun fetchModelCatalog(
        target: ProviderTarget? = null,
    ): OpenAiModelCatalogFetchResult {
        val text = OpenAiDiagnosticText(target?.bearerToken)
        return try {
            when (val result = listModels(target)) {
                is OpenAiResult.Success -> OpenAiModelCatalogFetchResult.Success(result.value)
                is OpenAiResult.Failure -> OpenAiModelCatalogFetchResult.TransportFailure(
                    timedOut = false,
                    detail = "listModels returned a provider error without an HTTP status.",
                    providerError = OpenAiFailureDiagnostic(
                        termination = OpenAiFailureTermination.HttpError,
                        errorCode = (result.error.error?.code ?: result.error.code)?.let(text::clean),
                        errorType = (result.error.error?.type ?: result.error.type)?.let(text::clean),
                        errorMessage = result.error.messageText?.let(text::clean),
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OpenAiAuthenticationUnavailable) {
            OpenAiModelCatalogFetchResult.AuthUnavailable
        } catch (failure: SerializationException) {
            reportModelCatalogDecodeFailure(text.summary(failure))
        } catch (failure: Exception) {
            modelCatalogTransportFailure(failure, text)
        }
    }

    /**
     * Reads rate-limit usage for the selected Codex account or [target].
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun getCodexAccountUsage(
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<CodexAccountUsageResponse>

    /**
     * Lists the selected account's rate-limit reset credits for the active account or [target].
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun listCodexRateLimitResetCredits(
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<CodexRateLimitResetCreditsResponse>

    /**
     * Consumes one reset for [expectedAccount], failing before submission if
     * authentication changed.
     *
     * @throws IllegalStateException if authentication is unavailable or
     * differs from [expectedAccount] before the request starts.
     */
    public suspend fun consumeCodexRateLimitResetCredit(
        request: CodexRateLimitResetConsumeRequest,
        expectedAccount: OpenAiSubscriptionAuthState,
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<CodexRateLimitResetConsumeResponse>

    /**
     * Reads token activity for the selected Codex account or [target].
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun getCodexTokenUsageProfile(
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<CodexTokenUsageProfile>

    /**
     * Sends one OpenAI `/responses` operation and yields its protocol events
     * in wire order.
     *
     * [model] and [input] are the only required operation values. The
     * remaining arguments are semantic controls with provider-compatible
     * defaults; callers do not need to construct or understand
     * [ResponsesApiRequest]. The implementation is responsible for projecting
     * these values into the JSON body and the transport headers.
     *
     * [promptCacheKey] controls provider prompt-cache affinity. When it is
     * `null` for a Codex turn, the implementation may use [threadId] as the
     * cache key. [installationId], [sessionId], [threadId], [turnId], and
     * [windowId] describe optional Codex request identity and are projected
     * into the request's `client_metadata` body and corresponding headers.
     * [threadId] and [windowId] must be supplied together whenever any Codex
     * identity field or [turnState] is supplied.
     *
     * [turnState] is transport state only. It is sent as the Codex turn-state
     * request header and is not part of the OpenAI `/responses` JSON body.
     * [onResponseHeaders] is invoked once, after the response headers have
     * been received and before the first body event is delivered. The
     * callback runs in the collection context and must not be used to mutate
     * the request.
     *
     * A retryable stream failure may end the flow without a terminal event;
     * consumers must not infer success merely from flow completion.
     * A caller that needs transport observations can collect [withReadObservations]
     * instead of collecting the protocol events directly.
     *
     * @param model OpenAI model identifier.
     * @param input Ordered Responses input items.
     * @param instructions Optional model instructions.
     * @param store Whether OpenAI may store the response.
     * @param previousResponseId Optional response id to continue.
     * @param tools Tools exposed to the model.
     * @param toolChoice Tool-selection policy.
     * @param parallelToolCalls Whether parallel tool calls are allowed.
     * @param reasoning Reasoning effort and summary controls.
     * @param include Optional response expansions.
     * @param serviceTier Requested service tier, preserved for this operation
     * without a client-side downgrade. It does not prove model/account access
     * or the tier actually reported in a response.
     * @param promptCacheKey Optional prompt-cache affinity key.
     * @param text Text output controls.
     * @param installationId Optional Codex installation identity.
     * @param sessionId Optional Codex session identity.
     * @param threadId Optional Codex thread identity.
     * @param turnId Optional Codex turn identity.
     * @param windowId Optional Codex context-window identity.
     * @param threadSource Optional Codex request attribution source.
     * @param turnTrigger Optional Codex turn-start attribution.
     * @param turnState Optional server-issued Codex turn state for continuing
     * a turn.
     * @param onResponseHeaders Observer invoked before stream body events; on
     * retryable transport failure it also receives a safe failure projection.
     *
     * @throws IllegalStateException if authentication is unavailable.
     * @throws IllegalArgumentException if only part of the Codex request
     * identity is supplied; `threadId` and `windowId` are required together
     * whenever Codex metadata or `turnState` is used.
     */
    public suspend fun createResponse(
        model: OpenAiModelId,
        input: List<ResponseItem>,
        instructions: String = "",
        store: Boolean = false,
        previousResponseId: String? = null,
        tools: List<ToolSpec> = emptyList(),
        toolChoice: ToolChoice = ToolChoice.Auto,
        parallelToolCalls: Boolean = false,
        reasoning: Reasoning = Reasoning(),
        include: Set<ResponseInclude> = emptySet(),
        serviceTier: ServiceTier = ServiceTier.Default,
        promptCacheKey: String? = null,
        text: TextControls = TextControls(),
        installationId: String? = null,
        sessionId: String? = null,
        threadId: String? = null,
        turnId: String? = null,
        windowId: String? = null,
        threadSource: String? = null,
        turnTrigger: String? = null,
        turnState: String? = null,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit = {},
        target: ProviderTarget? = null,
    ): Flow<ResponsesStreamEvent>

    /**
     * Runs a remote compaction request and returns its completed output.
     * Unlike ordinary Responses, this operation collects the stream within
     * the call and does not return a partial result on protocol failure.
     * Codex identity headers are derived exclusively from
     * [request.clientMetadata]. Ultrafast routing is derived from
     * [request.model] and [request.serviceTier] using the same rule as ordinary
     * generation; neither is reread from live settings. The remote-compaction
     * beta header remains owned by the client implementation.
     *
     * @throws IllegalStateException if authentication is unavailable.
     * @throws OpenAiRemoteCompactionV2ProtocolException if the stream contains
     * an invalid compaction protocol event or output.
     * @throws OpenAiRemoteCompactionV2StreamIncompleteException if the stream
     * ends without compaction output.
     * @throws OpenAiRemoteCompactionV2StreamFailureException if the stream
     * reports a retryable failure.
     */
    public suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget? = null,
    ): RemoteCompactionV2Response

    /**
     * Generates an image and returns its structured provider result.
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun generateImage(
        request: ImageGenerationRequest,
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<ImageResponse>

    /**
     * Edits an image and returns its structured provider result.
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun editImage(
        request: ImageEditRequest,
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<ImageResponse>

    /**
     * Searches using the selected account or [target] and returns its structured result.
     *
     * @throws IllegalStateException if authentication is unavailable.
     */
    public suspend fun search(
        request: SearchRequest,
        target: ProviderTarget? = null,
    ): OpenAiResponseResult<SearchResponse>

    /**
     * Opens an optional Turn-scoped Responses transport session capable of
     * WebSocket v2 reuse and HTTP SSE fallback.
     *
     * Returns `null` by default so test doubles and clients without stateful
     * Turn transport support continue using stateless [createResponse] over SSE.
     */
    public fun openResponsesTurnSession(): OpenAiResponsesTurnSession? = null

    /** Releases transport resources owned by this client, if any. */
    override fun close(): Unit = Unit
}
