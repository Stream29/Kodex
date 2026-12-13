package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/** Borrowed by domain adapters. Each collection/call owns its own wait; there is no connection state. */
public interface BusinessHttpClient {
    /**
     * Throws BusinessCallException on wire failure. Cancellation stops waiting, not accepted work.
     * Use the caller's object lifetime for this coroutine. [mayRetry] additionally gates the single
     * retry allowed by the descriptor; A29 also requires the original registration nonce.
     */
    public suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean = { true },
    ): R

    /**
     * Cold, per-object, bounded re-subscription. Each connection starts with a current value, even
     * when equal to the previous value. On exhaustion/terminal rejection the flow throws; an
     * explicit recollection by the still-current owner resumes. A [FiniteStream][io.github.stream29.kodex.rpc.contract.http.BusinessRecovery.FiniteStream]
     * instead makes a single attempt and completes at clean EOF. A transient interruption of
     * that attempt is reported to the caller without replaying the request.
     */
    public fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R>

    /** Reads the same ref before re-subscribing after interruption. Stops on an actual terminal value. */
    public fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState>

    /**
     * Follow exactly [start]'s field. [apply] synchronously appends at the given byte position;
     * the reader advances only after it returns. Check [isCurrent] and apply on the same serialized
     * owner as preview replacement. Also cancel this coroutine on detach/close (including history
     * handoff), to interrupt any in-flight wait. Returns only if the owner no longer wants this
     * reader; EOF is not completion. Rejection/lost retention is not a cursor reset.
     */
    public suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    )
}

/** Transport attempts for the built-in Session coordinator, which owns the retry budget. */
internal interface SessionHttpAttempts : BusinessHttpClient {
    suspend fun <P, B, R> unaryOnce(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): R
    fun <P, B, R> observeOnce(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, healthy: () -> Unit): Flow<R>
}

/** A malformed or unexpected response, not evidence of a disconnected transport. */
public class InvalidSessionHttpReply internal constructor(
    public val routeId: String,
    public val requestId: String,
    detail: String?,
    cause: Throwable?,
) : Exception("Invalid backend response ($routeId, request $requestId)" + (detail?.let { ": $it" } ?: ""), cause)

/** Engine integration only. Must not redirect, perform auth challenges, or retry an ambiguous send. */
public interface BusinessHttpTransport {
    /** Opens headers only; canceling this wait must abort the request. [owner] outlives the body read. */
    public suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply
}

public class BusinessHttpRequest internal constructor(
    public val method: BusinessHttpMethod,
    /** Encoded absolute path + optional query, same configured endpoint. */
    public val target: String,
    public val body: String?,
    public val accept: String,
    public val protocol: String,
    public val requestId: String,
    /** Never log. A transport-level resend must carry this exact value, not generate another. */
    public val commandNonce: String?,
) {
    /** Do not reuse an engine connection for a non-replayable write where the engine permits this. */
    public val nonReplayable: Boolean get() = commandNonce != null
    override fun toString(): String = "BusinessHttpRequest(redacted)"
}

public interface BusinessHttpReply : AutoCloseable {
    public val status: Int
    public val contentType: String?
    public val requestId: String?
    /** Positive byte count, or -1 at EOF. No unbounded buffering. */
    public suspend fun read(destination: ByteArray, offset: Int, length: Int): Int
    /** Aborts the response/read only; must not affect other requests. */
    override fun close()
}

/** Sent status is unknown; diagnostics may include engine and wire data. */
public class BusinessTransportUnavailable(
    message: String = "HTTP transport error",
    cause: Throwable? = null,
) : Exception(message, cause)

public expect fun businessHttpClient(protocolVersion: String, transport: BusinessHttpTransport): BusinessHttpClient

/** Observes validated call failures before a domain adapter can translate them. Never retries or changes the outcome. */
public expect fun BusinessHttpClient.withFailureObserver(onFailure: (BusinessCallException) -> Unit): BusinessHttpClient

/**
 * Multiplexes snapshot, OAuth, and active-text subscriptions onto a single shared SSE stream
 * scoped to [block] via canonical routes G82 and G83.
 */
public expect suspend fun <R> withMultiplexedBusinessHttpClient(
    protocolVersion: String,
    transport: BusinessHttpTransport,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R
