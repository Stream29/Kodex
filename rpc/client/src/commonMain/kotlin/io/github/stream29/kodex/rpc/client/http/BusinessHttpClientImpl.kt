package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.contract.http.*
import io.github.stream29.kodex.rpc.models.AgentForkSelection
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.HookListFrame
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

public actual fun businessHttpClient(protocolVersion: String, transport: BusinessHttpTransport): BusinessHttpClient =
    HttpBusinessClient(protocolVersion, transport)

private class HttpBusinessClient(
    private val protocolVersion: String,
    private val transport: BusinessHttpTransport,
) : BusinessHttpClient {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        require(route.response.event == null || route.isWriteWait)
        val prepared = prepare(protocolVersion, route, parameters, body)
        fun finalFailure(reply: RejectedReply): BusinessCallException {
            val target = operationTarget(prepared.target, body) ?: return reply.publicFailure()
            if (!reply.comparable || reply.suppressedExceptions.isNotEmpty()) return reply.publicFailure()
            return unaryBusinessCallException(
                reply.outcome, route.id, target, reply.cause, reply.diagnostic, reply.error ?: reply.ambiguousCommandError,
                reply.originalCause, reply.rejection, reply.status, reply.mediaType, reply.sample,
            )
        }
        val canRetry = route.recovery == BusinessRecovery.RetrySameQuery && !route.requiresCommandNonce
        return retryReadOnce(route.id, canRetry, mayRetry, ::finalFailure) {
            val request = prepared.request()
            if (route.isWriteWait) sendWriteWait(route, request) else send(route, request)
        }
    }

    private suspend fun <R> retryReadOnce(
        routeId: String,
        canRetry: Boolean,
        mayRetry: () -> Boolean,
        finalFailure: (RejectedReply) -> BusinessCallException,
        attempt: suspend () -> R,
    ): R {
        val failure = try {
            return attempt()
        } catch (failure: BusinessTransportUnavailable) {
            currentCoroutineContext().ensureActive()
            unconfirmedReply(routeId, failure)
        } catch (failure: RejectedReply) {
            currentCoroutineContext().ensureActive()
            failure
        }
        if (!canRetry || !failure.transient || !mayRetry()) throw finalFailure(failure)
        delay(backoff(1))
        if (!mayRetry()) throw finalFailure(failure)
        return try {
            attempt()
        } catch (failure: BusinessTransportUnavailable) {
            currentCoroutineContext().ensureActive()
            throw finalFailure(unconfirmedReply(routeId, failure))
        } catch (failure: RejectedReply) {
            currentCoroutineContext().ensureActive()
            throw finalFailure(failure)
        }
    }

    private suspend fun <P, B, R> send(route: BusinessHttpRoute<P, B, R>, request: BusinessHttpRequest): R =
        withReplyContext(route.id, request) {
          timed(route.wait + BusinessHttpClientDeadlineGrace, "waiting for ${route.id} response") {
            coroutineScope {
                transport.open(this, request).use { reply ->
                    reply.requireSuccess(route, request)
                    if (route.response == BusinessHttpResponse.NoContent) {
                        if (reply.read(ByteArray(1), 0, 1) != -1) {
                            invalidReply("HTTP ${reply.status} contained a body; expected no content")
                        }
                        @Suppress("UNCHECKED_CAST") // canonical 204 routes' response serializer is Unit
                        Unit as R
                    } else {
                        decodeReply("JSON response (HTTP ${reply.status})") {
                            route.decodeValue(reply.readBounded(route.budget.responseBytes))
                        }
                    }
                }
            }
          }
        }

    private suspend fun <P, B, R> sendWriteWait(route: BusinessHttpRoute<P, B, R>, request: BusinessHttpRequest): R {
        var received = false
        var result: R? = null
        stream(
            route = route,
            request = request,
            onEof = {
                if (!received) {
                    throw BusinessTransportUnavailable(
                        "Unexpected EOF before ${route.id} write-wait result (HTTP ${route.successStatus})",
                    )
                }
            },
        ) { value ->
            result = value
            received = true
            false
        }
        if (!received) {
            throw BusinessTransportUnavailable("Write-wait stream ${route.id} ended without a result")
        }
        @Suppress("UNCHECKED_CAST")
        return result as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
        val finite = route.recovery == BusinessRecovery.FiniteStream
        require(route.response == BusinessHttpResponse.Snapshot && (finite || route.recovery == BusinessRecovery.RefreshSnapshot))
        val singleAttempt = if (isWorkspaceStateObservationRoute(route)) Mutex() else null
        return flow {
            if (singleAttempt != null) {
                check(singleAttempt.tryLock()) {
                    "Workspace state stream Flow allows strictly one subscription round; " +
                        "construct a new WorkspaceSubscribeRequest from the reducer's confirmed cursor to reconnect."
                }
            }
            val openingGuard = strictOpeningGuardFor(route, parameters, body)
            val prepared = prepare(protocolVersion, route, parameters, body)
            try {
                stream(route, prepared.request(), openingGuard = openingGuard) { deliver { emit(it) }; true }
            } catch (failure: CallbackFailure) {
                throw failure.original
            } catch (failure: BusinessTransportUnavailable) {
                currentCoroutineContext().ensureActive()
                throw BusinessCallException(BusinessCallFailure.Transient, route.id, cause = failure)
            } catch (failure: RejectedReply) {
                currentCoroutineContext().ensureActive()
                if (failure.transient && failure.error == null) {
                    throw failure.publicFailure(BusinessCallFailure.Transient)
                }
                throw failure.publicFailure()
            }
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = flow {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val p = BusinessParameters.Attempt(ref)
        val prepared = prepare(protocolVersion, route, p, Unit)
        recoverStream(route.id) { healthy ->
            stream(route, prepared.request(), healthy) {
                deliver { emit(it) }
                it !is OAuthAttemptState.Terminal
            }
        }
    }

    override suspend fun listUserNotificationHooks(kind: UserNotificationHookKind): List<UserNotificationHook> {
        val route = GlobalBusinessRoutes.listUserNotificationHooks
        val prepared = prepare(protocolVersion, route, Unit, BusinessRequests.ListHooks(kind))
        return retryReadOnce(
            routeId = route.id,
            canRetry = true,
            mayRetry = { true },
            finalFailure = { it.publicFailure() },
        ) {
            val hooks = mutableListOf<UserNotificationHook>()
            val seenIds = mutableSetOf<String>()
            val partBuffer = StringBuilder()
            var endedCount: Int? = null
            fun addHook(hook: UserNotificationHook) {
                if (hook.kind != kind) invalidReply("Hook list frame contained unexpected hook kind")
                if (!seenIds.add(hook.hookId)) invalidReply("Hook list frame contained duplicate hook ID")
                hooks.add(hook)
            }
            try {
                stream(
                    route = route,
                    request = prepared.request(),
                    onEof = {
                        if (endedCount == null) {
                            throw BusinessTransportUnavailable("Unexpected EOF before end frame")
                        }
                    },
                ) { frame ->
                    if (endedCount != null) invalidReply("Unexpected hook list frame after end")
                    when (frame) {
                        is HookListFrame.Rows -> {
                            if (partBuffer.isNotEmpty()) invalidReply("Hook list rows frame interrupted a part sequence")
                            frame.items.forEach(::addHook)
                        }
                        is HookListFrame.Part -> {
                            partBuffer.append(frame.text)
                            if (frame.last) {
                                val encoded = partBuffer.toString()
                                partBuffer.clear()
                                val hook = decodeReply("hook list part payload") {
                                    BusinessJson.decode(UserNotificationHook.serializer(), encoded)
                                }
                                addHook(hook)
                            }
                        }
                        is HookListFrame.End -> {
                            if (partBuffer.isNotEmpty()) invalidReply("Hook list end frame interrupted a part sequence")
                            if (frame.count != hooks.size) invalidReply("Hook list end frame count did not match received rows")
                            endedCount = frame.count
                        }
                    }
                    true
                }
            } catch (failure: BusinessTransportUnavailable) {
                currentCoroutineContext().ensureActive()
                throw failure
            } catch (failure: RejectedReply) {
                currentCoroutineContext().ensureActive()
                throw failure
            }
            checkNotNull(endedCount)
            hooks
        }
    }

    private suspend fun <P, B, R> stream(
        route: BusinessHttpRoute<P, B, R>,
        request: BusinessHttpRequest,
        healthy: () -> Unit = {},
        onEof: suspend () -> Unit = {},
        openingGuard: StrictOpeningGuard? = null,
        onValue: suspend (R) -> Boolean,
    ) = withReplyContext(route.id, request) { coroutineScope {
        val first = TimeSource.Monotonic.markNow()
        // Server's admission/first payload clock wins; keep a small grace for its structured error.
        val firstBudget = route.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(route.budget.streamIdleTimeout)
        val reply = timed(firstBudget, "opening ${route.id} stream") { transport.open(this, request) }
        reply.use {
            try {
                timed(firstBudget - first.elapsedNow(), "validating ${route.id} stream response") {
                    reply.requireSuccess(route, request)
                }
            } catch (failure: BusinessTransportUnavailable) {
                if (route === GlobalBusinessRoutes.listUserNotificationHooks && reply.status in 400..499) {
                    currentCoroutineContext().ensureActive()
                    throw RejectedReply(
                        error = null,
                        transient = false,
                        routeId = route.id,
                        detail = "${request.method} ${request.target}: HTTP ${reply.status} error response body failed before completion",
                        cause = null,
                        requestId = request.requestId,
                        status = reply.status,
                    )
                }
                throw failure
            }
            val reader = SseReader(reply)
            val finite = route.recovery == BusinessRecovery.FiniteStream
            var ready = (finite || !route.awaitsFirstSnapshot) && openingGuard == null
            var eof = false
            while (true) {
                val readWait = if (ready) idle else idle.coerceAtMost(firstBudget - first.elapsedNow())
                val frame = reader.frame(
                    route.budget.responseBytes, readWait, finite && openingGuard == null,
                ) ?: run {
                    eof = true
                    break
                }
                when (val decoded = decodeReply("SSE frame (HTTP ${reply.status})") {
                    BusinessSse.decodeFrame(frame, checkNotNull(route.response.event), route.responseSerializer)
                }) {
                    null -> {
                        if (!ready && openingGuard != null) {
                            openingGuard.onKeepaliveBeforeFirst(reply.status)
                        }
                        if (ready && first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                    }
                    is BusinessSseFrame.Error -> throw reportedError(route, request, reply, decoded.error, committed = true)
                    is BusinessSseFrame.Value -> {
                        if (!ready && openingGuard != null) {
                            openingGuard.validateFirstBusinessFrame(decoded.value, reply.status)
                        }
                        ready = true
                        if (first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                        if (!onValue(decoded.value)) break
                    }
                }
            }
            if (eof) {
                if (!ready && openingGuard != null) {
                    throw BusinessTransportUnavailable(
                        "Zero-frame EOF before first valid business frame (HTTP ${reply.status})",
                    )
                }
                onEof()
            }
        }
    } }
}

private sealed interface StrictOpeningGuard {
    fun onKeepaliveBeforeFirst(status: Int): Nothing

    fun validateFirstBusinessFrame(value: Any?, status: Int)

    class WorkspaceStateChanges(
        private val request: WorkspaceSubscribeRequest,
    ) : StrictOpeningGuard {
        override fun onKeepaliveBeforeFirst(status: Int): Nothing =
            invalidReply("Workspace state stream (HTTP $status) received keepalive before first valid business frame")

        override fun validateFirstBusinessFrame(value: Any?, status: Int) {
            val frame = value as? WorkspaceFrame
                ?: invalidReply("Workspace state stream (HTTP $status) first frame was not a WorkspaceFrame")
            val requestedCursor = request.cursor
            val legal = when (frame) {
                is WorkspaceFrame.Resync -> true
                is WorkspaceFrame.SnapshotBegin -> requestedCursor == null
                is WorkspaceFrame.Ready ->
                    requestedCursor != null && frame.resumed && frame.cursor == requestedCursor
                is WorkspaceFrame.SnapshotChunk,
                is WorkspaceFrame.SnapshotEnd,
                is WorkspaceFrame.Delta,
                -> false
            }
            if (!legal) {
                invalidReply(
                    "Workspace state stream (HTTP $status) received illegal first business frame " +
                        "${frame::class.simpleName} (resumeRequested=${requestedCursor != null})",
                )
            }
        }
    }

    class AgentStateObservation(
        private val expectedTargetAgentId: AgentId,
    ) : StrictOpeningGuard {
        override fun onKeepaliveBeforeFirst(status: Int): Nothing =
            invalidReply("Agent state stream (HTTP $status) received keepalive before initial target Snapshot")

        override fun validateFirstBusinessFrame(value: Any?, status: Int) {
            val snapshot = value as? AgentStateFrame.Snapshot
                ?: invalidReply(
                    "Agent state stream (HTTP $status) first frame must be AgentStateFrame.Snapshot, " +
                        "got ${value?.let { it::class.simpleName }}",
                )
            if (snapshot.targetAgentId != expectedTargetAgentId || snapshot.target.agentId != expectedTargetAgentId) {
                invalidReply(
                    "Agent state stream (HTTP $status) initial Snapshot target (${snapshot.targetAgentId}) " +
                        "did not match requested target ($expectedTargetAgentId)",
                )
            }
        }
    }
}

private fun strictOpeningGuardFor(
    route: BusinessHttpRoute<*, *, *>,
    parameters: Any?,
    body: Any?,
): StrictOpeningGuard? = when {
    isWorkspaceStateObservationRoute(route) -> {
        val request = body as? WorkspaceSubscribeRequest ?: throw BusinessCallException(
            BusinessCallFailure.NotSent,
            route.id,
            "Workspace state stream requires WorkspaceSubscribeRequest body.",
        )
        val cursor = request.cursor
        if (cursor != null && !isValidWorkspaceCursor(cursor)) {
            throw BusinessCallException(
                BusinessCallFailure.NotSent,
                route.id,
                "Workspace state stream cursor is malformed.",
            )
        }
        StrictOpeningGuard.WorkspaceStateChanges(request)
    }

    isAgentStateObservationRoute(route) -> {
        val target = (parameters as? BusinessParameters.Agent)?.agentId ?: throw BusinessCallException(
            BusinessCallFailure.NotSent,
            route.id,
            "Agent state stream requires BusinessParameters.Agent target.",
        )
        StrictOpeningGuard.AgentStateObservation(target)
    }

    else -> null
}

private fun isWorkspaceStateObservationRoute(route: BusinessHttpRoute<*, *, *>): Boolean =
    route === GlobalBusinessRoutes.workspaceStateChanges || (
        route.family == BusinessFamily.Global &&
            route.method == BusinessHttpMethod.POST &&
            route.relativePath == "/session-catalog/state/changes" &&
            route.businessMethod == GlobalBusiness::workspaceStateChanges.name &&
            route.response == BusinessHttpResponse.Snapshot
        )

private fun isAgentStateObservationRoute(route: BusinessHttpRoute<*, *, *>): Boolean =
    route === StatelessAgentRoutes.agentState || (
        route.family == BusinessFamily.Agent &&
            route.method == BusinessHttpMethod.GET &&
            route.relativePath == "/agents/{agentId}/state/changes" &&
            route.businessMethod == AgentBusiness::observeAgentState.name &&
            route.response == BusinessHttpResponse.Snapshot
        )

private class CallbackFailure(val original: Throwable) : Exception()
private inline fun <T> deliver(block: () -> T): T =
    try { block() } catch (failure: Throwable) { throw CallbackFailure(failure) }
private class RejectedReply(
    val error: BusinessError?,
    val transient: Boolean,
    val ambiguousCommandError: BusinessError? = null,
    val routeId: String? = null,
    val detail: String? = null,
    cause: Throwable? = null,
    val requestId: String? = null,
    val rejection: String? = detail,
    val originalCause: Throwable? = cause,
    val status: Int? = null,
    val mediaType: String? = null,
    val sample: String? = null,
    val comparable: Boolean = true,
) : Exception(detail, cause) {
    val diagnostic: String?
        get() = listOfNotNull(
            detail,
            ambiguousCommandError?.let { formatBusinessCallFailureMessage(BusinessCallFailure.Reported(it)) },
            requestId?.takeUnless { it == error?.requestId || it == ambiguousCommandError?.requestId || detail?.contains("requestId=$it") == true }
                ?.let { "requestId=$it" },
        ).joinToString("; ").ifEmpty { null }

    val outcome: BusinessCallFailure get() = error?.let(BusinessCallFailure::Reported) ?: BusinessCallFailure.Unconfirmed

    fun publicFailure(failure: BusinessCallFailure = outcome) =
        BusinessCallException(failure, routeId, diagnostic, cause, error ?: ambiguousCommandError)
}

private inline fun <T> withReplyContext(routeId: String, request: BusinessHttpRequest, block: () -> T): T =
    try { block() } catch (failure: RejectedReply) {
        val target = "${request.method} ${request.target}"
        val detail = listOfNotNull(
            failure.detail,
            target.takeUnless { failure.detail?.contains(it) == true || failure.cause?.message?.contains(it) == true },
        ).joinToString("; ").ifEmpty { null }
        throw RejectedReply(
            failure.error, failure.transient, failure.ambiguousCommandError,
            routeId, detail, failure.cause, failure.requestId ?: request.requestId,
            failure.rejection, failure.originalCause, failure.status, failure.mediaType, failure.sample,
            comparable = failure.comparable && failure.suppressedExceptions.isEmpty(),
        )
    } catch (failure: BusinessTransportUnavailable) {
        throw BusinessTransportUnavailable("HTTP call $routeId ${request.method} ${request.target}; requestId=${request.requestId}", failure)
    }

private suspend fun recoverStream(
    routeId: String,
    run: suspend (healthy: () -> Unit) -> Unit,
) {
    var failures = 0
    while (true) {
        val last = try {
            // Neither an immediate first snapshot nor a silent connection is evidence of recovery.
            run { failures = 0 }
            return
        } catch (failure: CallbackFailure) {
            throw failure.original
        } catch (failure: BusinessTransportUnavailable) {
            BusinessCallException(BusinessCallFailure.Unconfirmed, routeId, cause = failure)
        } catch (failure: RejectedReply) {
            if (!failure.transient) throw failure.publicFailure()
            failure.publicFailure()
        }
        currentCoroutineContext().ensureActive()
        if (++failures >= BusinessSseMaxConsecutiveFailures) throw last
        delay(backoff(failures))
    }
}

private fun backoff(failures: Int): Duration =
    (BusinessSseInitialBackoff * (1 shl (failures - 1)) * Random.nextDouble(0.8, 1.2)).coerceAtMost(BusinessSseMaxBackoff)

private inline fun <T> decodeReply(label: String, decode: () -> T): T =
    try { decode() } catch (failure: IllegalArgumentException) {
        invalidReply("Could not decode $label", failure)
    }

private fun invalidReply(detail: String, cause: Throwable? = null): Nothing =
    throw RejectedReply(null, transient = false, detail = detail, cause = cause)

private fun unconfirmedReply(routeId: String, cause: BusinessTransportUnavailable): RejectedReply =
    // withReplyContext adds exactly one transport wrapper with the request ID.
    RejectedReply(null, transient = true, routeId = routeId, cause = cause, originalCause = cause.cause,
        comparable = cause.suppressedExceptions.isEmpty())

private suspend fun BusinessHttpReply.requireSuccess(route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest) {
    val media = replyMediaType()
    if (status == route.successStatus) {
        val expected = when (route.response) {
            BusinessHttpResponse.NoContent -> return
            BusinessHttpResponse.Snapshot -> "text/event-stream"
            else -> BusinessJsonContentType
        }
        if (media != expected) throw unexpectedReply(route, request, "expected Content-Type $expected")
        val charset = contentType?.split(';')?.drop(1)?.firstNotNullOfOrNull {
            val pair = it.trim().split('=', limit = 2)
            pair.getOrNull(1)?.trim()?.trim('"')?.takeIf { pair[0].trim().equals("charset", ignoreCase = true) }
        }
        if (charset != null && !charset.equals("utf-8", ignoreCase = true)) {
            throw unexpectedReply(route, request, "non-UTF-8 charset; expected UTF-8")
        }
        return
    }
    if (media == BusinessJsonContentType && requestId == request.requestId && status in 400..599) {
        val bytes = readBounded(MaxErrorBytes)
        val error = try {
            BusinessJson.decode(BusinessError.serializer(), bytes)
        } catch (failure: IllegalArgumentException) {
            throw unexpectedReply(route, request, "invalid JSON error response", failure)
        }
        throw reportedError(route, request, this, error, committed = false)
    }
    val reason = when {
        status !in 400..599 -> "expected HTTP ${route.successStatus}"
        media != BusinessJsonContentType -> "expected HTTP ${route.successStatus} or a JSON business error"
        else -> "error response request ID did not match this request"
    }
    throw unexpectedReply(route, request, reason)
}

private fun BusinessHttpReply.replyMediaType(): String? = contentType?.substringBefore(';')?.trim()?.lowercase()

private suspend fun BusinessHttpReply.unexpectedReply(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, reason: String,
    cause: Throwable? = null,
): RejectedReply {
    val media = replyMediaType()
    val content = when (media) {
        null -> "no Content-Type"
        BusinessJsonContentType, "text/event-stream", "text/html", "text/plain" -> media
        else -> "unrecognized Content-Type"
    }
    var diagnosticCause = cause
    val transient = status in setOf(502, 503, 504) && replyMediaType() != BusinessJsonContentType
    // Proxy diagnostics are bounded and must not include reflected credentials.
    val fileRequest = route === GlobalBusinessRoutes.validateEnvironmentDirectory ||
        route === GlobalBusinessRoutes.listEnvironmentEntries || route === GlobalBusinessRoutes.openEnvironmentFileLocally
    // A proxy may reflect the subject, even without the header name.
    val sample = if (request.expectedSubject == null && (transient || fileRequest) && content in setOf("text/html", "text/plain")) {
        val bytes = ByteArray(512)
        var count = 0
        try {
            timed(Duration.parse("500ms"), "reading HTTP error response sample") {
                while (count < bytes.size) {
                    val read = read(bytes, count, bytes.size - count)
                    if (read <= 0) break
                    count += read
                }
            }
        } catch (failure: BusinessTransportUnavailable) {
            diagnosticCause = failure
        }
        val text = bytes.decodeToString(0, count)
        // A proxy body can still quote a request header or cookie. Omit the sample in that case,
        // including references cut off at the end of the bounded read.
        text.takeUnless { proxyCredentialMarker.containsMatchIn(it) }
    } else ""
    val detail = "${request.method} ${request.target}: Unexpected HTTP $status ($content): $reason" +
        if (sample.isNullOrEmpty()) "" else "\n$sample"
    return RejectedReply(
        null, transient = transient, routeId = route.id,
        detail = detail.takeUnless { transient },
        cause = if (transient) BusinessTransportUnavailable(detail, diagnosticCause) else diagnosticCause,
        requestId = request.requestId,
        rejection = reason, originalCause = diagnosticCause, status = status,
        mediaType = media?.takeIf { it == content }, sample = sample,
    )
}

private val proxyCredentialMarker = Regex(
    """(?i)\b(?:authorization|bearer|cookie|kodex_session|api[_-]?key|password|token|secret|verifier|email(?:[_-]?code)?|x-kodex-command-nonce|x-kodex-expected-subject)\b|sk-[a-z0-9_-]+|eyJ[a-z0-9_-]+|@[a-z0-9.-]+\.[a-z]{2,}""",
)

private fun BusinessErrorCode.isDeterministicRejection(): Boolean =
    this == BusinessErrorCode.INPUT_REJECTED || this == BusinessErrorCode.TARGET_REJECTED

private fun reportedError(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, reply: BusinessHttpReply, error: BusinessError,
    committed: Boolean,
): RejectedReply {
    val invalid = when {
        request.requestId != reply.requestId -> "response header request ID did not match this request"
        error.requestId != request.requestId -> "error request ID did not match this request"
        !committed && error.code.status != reply.status -> "error code ${error.code} requires HTTP ${error.code.status}"
        error.code.isDeterministicRejection() && error.code.status != BusinessRejectionContract.RejectionStatus ->
            "error code ${error.code} requires HTTP ${BusinessRejectionContract.RejectionStatus}"
        error.code !in CommonErrors && error.code !in route.domainErrors &&
            !(request.nonReplayable && error.code == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED) ->
            "error code ${error.code} is not declared for this route"
        else -> null
    }
    if (invalid != null) invalidReply("Inconsistent HTTP ${reply.status} ${if (committed) "SSE error frame" else "error response"}: $invalid")
    val detail = if (committed) "SSE terminal error (HTTP ${reply.status})" else null
    val command = request.nonReplayable || route.recovery == BusinessRecovery.TurnControl
    if (command && (
            error.effect == BusinessEffect.Unknown ||
                error.code in CommandUnconfirmedCodes ||
                (error.code.isDeterministicRejection() && error.effect != BusinessEffect.NotApplied)
            )
    ) {
        // An intermediary/engine might have resent the request after its first admission. Even a
        // validated 401 (e.g. after changing the password) cannot establish that it did not run.
        return RejectedReply(null, transient = false, ambiguousCommandError = error, routeId = route.id, detail = detail)
    }
    return RejectedReply(error, transient = error.code == BusinessErrorCode.UNAVAILABLE, routeId = route.id, detail = detail)
}

private val CommandUnconfirmedCodes = setOf(
    BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, BusinessErrorCode.UNAVAILABLE,
    BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN, BusinessErrorCode.INVALID_REQUEST,
    BusinessErrorCode.REQUEST_TOO_LARGE, BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
)

private val CommonErrors = setOf(
    BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.FORBIDDEN_SCOPE, BusinessErrorCode.RATE_LIMITED,
    BusinessErrorCode.UPGRADE_REQUIRED,
    BusinessErrorCode.REQUEST_TOO_LARGE,
    BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, BusinessErrorCode.BUSY, BusinessErrorCode.INTERNAL,
    BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.RESPONSE_LIMIT, BusinessErrorCode.DEADLINE_EXCEEDED,
)
private const val MaxErrorBytes = 16 * 1024

private suspend fun BusinessHttpReply.readBounded(limit: Int): ByteArray {
    val data = Buffer()
    val chunk = ByteArray(minOf(8192, limit + 1))
    while (true) {
        val count = read(chunk, 0, minOf(chunk.size, limit - data.size.toInt() + 1))
        if (count == -1) return data.readByteArray()
        if (count > limit - data.size) invalidReply("HTTP $status response body exceeds $limit bytes")
        data.write(chunk, endIndex = count)
    }
}

internal class SseReader(
    private val reply: BusinessHttpReply,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val chunk = ByteArray(8192)
    private var pos = 0
    private var end = 0

    suspend fun frame(limit: Int, wait: Duration, allowEof: Boolean): ByteArray? {
        val startTime = timeSource.markNow()
        val maxFrameWait = wait * 3
        var lastProgress = startTime
        val frame = Buffer()
        var newline = false
        // Error frames are checked against their own smaller budget before JSON decoding.
        var budget = limit
        while (true) {
            if (pos == end) {
                val budget = minOf(wait - lastProgress.elapsedNow(), maxFrameWait - startTime.elapsedNow())
                end = timed(budget, "reading SSE frame (HTTP ${reply.status}, ${frame.size} bytes received)") {
                    reply.read(chunk, 0, chunk.size)
                }
                if (end == -1) {
                    if (allowEof && frame.size == 0L) return null
                    val stage = if (frame.size == 0L) "before the next SSE frame" else "in an SSE frame after ${frame.size} bytes"
                    throw BusinessTransportUnavailable("Unexpected EOF $stage (HTTP ${reply.status})")
                }
                if (end > 0) lastProgress = timeSource.markNow()
                pos = 0
            }
            val start = pos
            while (pos < end) {
                val isNewline = chunk[pos++] == 10.toByte()
                if (frame.size + pos - start > budget) invalidReply("SSE frame (HTTP ${reply.status}) exceeds $budget bytes")
                if (newline && isNewline) {
                    frame.write(chunk, start, pos)
                    return frame.readByteArray()
                }
                // The first line determines the error-only budget; it is always ASCII.
                if (isNewline && frame.size + pos - start == 13L &&
                    prefixMatches(frame, chunk, start, pos, "event: error\n")
                ) budget = minOf(limit, MaxErrorBytes)
                newline = isNewline
            }
            frame.write(chunk, start, pos)
        }
    }
}

private fun prefixMatches(buffer: Buffer, bytes: ByteArray, start: Int, end: Int, prefix: String): Boolean {
    val previous = buffer.copy().readByteArray()
    return previous.indices.all { previous[it] == prefix[it].code.toByte() } &&
        (start until end).all { bytes[it] == prefix[previous.size + it - start].code.toByte() }
}

private suspend fun <T> timed(wait: Duration, label: String, block: suspend () -> T): T {
    val result = withTimeoutOrNull(wait) { TimedResult(block()) }
    if (result != null) return result.value
    currentCoroutineContext().ensureActive()
    throw BusinessTransportUnavailable("Timed out after ${wait.coerceAtLeast(Duration.ZERO)} $label")
}

private class TimedResult<T>(val value: T)

private class PreparedRequest(
    val method: BusinessHttpMethod,
    val target: String,
    val body: String?,
    val accept: String,
    val protocol: String,
    val commandNonce: String?,
    val expectedSubject: String?,
) {
    fun request() = BusinessHttpRequest(method, target, body, accept, protocol, Uuid.random().toString(), commandNonce, expectedSubject)
}

private suspend fun <P, B, R> prepare(
    protocolVersion: String,
    route: BusinessHttpRoute<P, B, R>,
    parameters: P,
    body: B,
): PreparedRequest = try {
    val fields = route.url.encode(parameters)
    val path = route.pathTemplate.split('/').joinToString("/") { segment ->
        if (segment.startsWith('{')) escape(fields.path.getValue(segment.substring(1, segment.length - 1))) else segment
    }
    val target = if (fields.query.isEmpty()) path else path + fields.query.entries.joinToString("&", prefix = "?") {
        "${escape(it.key)}=${escape(it.value)}"
    }
    require(BusinessUtf8.byteCount(target) <= BusinessMaxUrlBytes.toUInt()) { "Request URL exceeds $BusinessMaxUrlBytes bytes" }
    val payload = route.requestSerializer?.let { BusinessJson.encode(it, body) }
    if (payload != null) {
        val payloadBytes = BusinessUtf8.byteCount(payload)
        require(route.acceptsRequestBytes(body, payloadBytes)) {
            val requestBytes = route.requestBytesFor(body)
            if (payloadBytes <= requestBytes.toUInt()) {
                "Hook content exceeds the size limit."
            } else {
                "Request body exceeds $requestBytes bytes"
            }
        }
    }
    PreparedRequest(
        route.method, target, payload, if (route.response.event == null) BusinessJsonContentType else "text/event-stream",
        protocolVersion,
        if (route.requiresCommandNonce) "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" else null,
        if (route.requiresExpectedSubject) currentCoroutineContext()[ExpectedSubject]?.encoded else null,
    )
} catch (failure: IllegalArgumentException) {
    if (route.response.event == null || route.isWriteWait) {
        val target = preparationTarget(parameters)?.let { operationTarget(it, body) }
        if (target != null) throw unaryBusinessCallException(BusinessCallFailure.NotSent, route.id, target, failure)
    }
    throw BusinessCallException(BusinessCallFailure.NotSent, route.id, cause = failure)
}

// URL encoding itself can fail. At that point use only the original path/query identifiers.
private fun preparationTarget(parameters: Any?): String? = when (parameters) {
    Unit -> ""
    is BusinessParameters.Root -> parameters.rootAgentId.value.toString()
    is BusinessParameters.Agent -> parameters.agentId.value.toString()
    is BusinessParameters.AgentOrSelf -> parameters.agentId.raw
    is BusinessParameters.Ask -> "${parameters.agentId.value}/${parameters.askId.value}"
    is BusinessParameters.Environment -> parameters.environmentId.value
    is BusinessParameters.Provider -> parameters.providerId
    is BusinessParameters.AcpClient -> parameters.clientId
    is BusinessParameters.Terminal -> parameters.ref.value
    is BusinessParameters.Attempt -> parameters.ref.value
    else -> null
}

// Unprojected payloads may address different objects; never compare them by URL alone.
private fun operationTarget(url: String, body: Any?): List<String?>? = when (body) {
    Unit -> listOf(url)
    is AgentForkSelection.Explicit -> listOf(url, "explicit", body.untilExclusive.toString(), body.expectedRevertClock.toString())
    AgentForkSelection.Whole -> listOf(url, "whole")
    is BusinessRequests.ProbeAcpClientConfig -> listOf(url, body.id, body.cwd, body.scope?.name)
    is BusinessRequests.ProviderId -> listOf(url, body.providerId, body.scope?.name)
    is BusinessRequests.DeleteAcpClientConfig -> listOf(url, body.id, body.scope?.name)
    is BusinessRequests.RevokeEnvironment -> listOf(url, body.environmentId?.value, body.environmentName, body.scope?.name)
    is BusinessRequests.DeleteSchedule -> listOf(url, body.scheduleId.toString())
    is io.github.stream29.kodex.rpc.models.DirectoryQuery -> listOf(url, body.path, body.launchBaseDirectory)
    else -> null
}

private fun escape(token: String): String = buildString {
    for (byte in token.encodeToByteArray(throwOnInvalidSequence = true)) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append("0123456789ABCDEF"[n shr 4]).append("0123456789ABCDEF"[n and 15])
    }
}
