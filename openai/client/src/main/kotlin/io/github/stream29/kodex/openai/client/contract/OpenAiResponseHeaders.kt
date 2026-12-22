package io.github.stream29.kodex.openai.client.contract

/**
 * Complete response metadata observed so far in one Responses transport attempt.
 *
 * Raw headers are intentionally not exposed to AgentState.
 *
 * @property turnState Latest routing hint from the response headers or `response.metadata`,
 * eligible for in-memory reuse in the same OAuth turn and scope only after local commit.
 * @property requestId Provider request identifier for this attempt, if observed.
 * @property httpStatus Accepted SSE status or 101 for WebSocket, including a reused connection.
 * @property retryAfter Retry directive from the HTTP response or a WebSocket `error` frame, if present.
 */
public data class OpenAiResponseHeaders(
    public val turnState: String?,
    public val requestId: String?,
    public val httpStatus: Int? = null,
    public val retryAfter: OpenAiRetryAfter? = null,
)
