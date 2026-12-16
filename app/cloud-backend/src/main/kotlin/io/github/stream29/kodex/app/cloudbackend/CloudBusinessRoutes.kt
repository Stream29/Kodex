package io.github.stream29.kodex.app.cloudbackend

import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.backend.http.BusinessCacheControl
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.rpc.contract.http.BusinessFrontendErrorMaxTextBytes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.server.CloudAccessOperations
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.route
import io.ktor.util.toMap
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class BusinessRejected(
    val code: BusinessErrorCode,
    val effect: BusinessEffect? = null,
    val sseLimit: BusinessSseLimitReason? = null,
    message: String? = null,
    cause: Throwable? = null,
    val details: String? = null,
) : Exception(message, cause)

internal fun rejectBusiness(code: BusinessErrorCode, message: String? = null, cause: Throwable? = null): Nothing =
    throw BusinessRejected(code, BusinessEffect.NotApplied, message = message, cause = cause)

internal fun interface BusinessAuthenticator {
    suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity
}

internal fun interface BusinessCommandAdmission {
    suspend fun requireFirst(header: List<String>?)
}

internal class CloudBusinessCall(
    private val observation: BusinessObservation,
    val identity: CloudBusinessIdentity,
    accessOperations: () -> CloudAccessOperations,
) {
    val access by lazy(LazyThreadSafetyMode.SYNCHRONIZED, accessOperations)

    /** A directory adapter may time the real daemon operation (not the HTTP caller's path). */
    suspend fun <T> daemon(block: suspend () -> T): T = observation.measure(BusinessStage.Daemon, block)
}

/**
 * Composition-root extension point. Each domain registers constants one by one and supplies typed
 * handlers. No dispatch by operation name or default handler.
 */
internal fun Route.installCloudBusinessRoutes(
    authentication: BusinessAuthenticator,
    subscriptions: CloudBusinessSubscriptions,
    commandAdmission: BusinessCommandAdmission,
    access: (RoutingCall) -> CloudAccessOperations,
    timing: BusinessIoTiming = BusinessIoTiming(),
    observe: (BusinessObservationEvent) -> Unit = ::logBusinessObservation,
    register: CloudBusinessRoutes.() -> Unit,
) {
    route(BusinessHttpPrefix) {
        CloudBusinessRoutes(this, authentication, subscriptions, commandAdmission, access, timing, observe).register()
    }
}

internal class CloudBusinessRoutes(
    private val root: Route,
    private val authentication: BusinessAuthenticator,
    private val subscriptions: CloudBusinessSubscriptions,
    private val commandAdmission: BusinessCommandAdmission,
    private val access: (RoutingCall) -> CloudAccessOperations,
    private val timing: BusinessIoTiming,
    private val observe: (BusinessObservationEvent) -> Unit,
) {
    private val registered = mutableSetOf<String>()

    /**
     * Cancel the HTTP wait, never launch or detach the work here. Use the original owner/admission
     * boundary for accepted commands. Turn controls deduplicate by command ID, not transport nonce.
     */
    fun <P, B, R> unary(spec: BusinessHttpRoute<P, B, R>, handle: suspend CloudBusinessCall.(P, B) -> R) {
        require(spec.response.event == null)
        endpoint(spec) { observation ->
            serveUnary(spec, observation, handle)
        }
    }

    fun binary(
        id: String,
        path: String,
        method: HttpMethod,
        serve: suspend RoutingCall.(BusinessObservation) -> Unit,
    ) {
        require(method == HttpMethod.Get || method == HttpMethod.Put)
        val upload = method == HttpMethod.Put
        endpoint(id, path.removePrefix(BusinessHttpPrefix), method, sse = false, requiresCommandNonce = upload,
            preserveBinaryPreflightRejection = upload,
        ) { observation ->
            observation.beginUnary(businessHttpProtocol())
            val identity = prepareIdentity(observation)
            if (upload) admitCommand(observation)
            identity.recheckProcessCredential()
            // The HTTP/1 disconnect probe reads a byte. Only the uploader may read the PUT body.
            if (upload) serve(observation) else withClientDisconnectCancellation { serve(observation) }
        }
    }

    private suspend fun RoutingCall.admitCommand(observation: BusinessObservation) {
        observation.measure(BusinessStage.Admission) {
            commandAdmission.requireFirst(request.headers.getAll(BusinessCommandNonceHeader))
            observation.commandAdmitted()
        }
    }

    private suspend fun <P, B, R> RoutingCall.serveUnary(
        spec: BusinessHttpRoute<P, B, R>,
        observation: BusinessObservation,
        handle: suspend CloudBusinessCall.(P, B) -> R,
    ) {
        val call = this
        observation.beginUnary(call.businessHttpProtocol())
        val finished = withTimeoutOrNull(spec.wait) {
            val (context, parameters, body) = prepare(spec, observation)
            if (spec.recovery == BusinessRecovery.NeverReplay) admitCommand(observation)
            // A process credential can expire or lose its host while decoding or admitting a command.
            context.identity.recheckProcessCredential()
            val value = observation.measure(BusinessStage.Handler) {
                withClientDisconnectCancellation { context.handle(parameters, body) }
            }
            val status = HttpStatusCode.fromValue(spec.successStatus)
            if (status == HttpStatusCode.NoContent) {
                observation.respond(call, 0) { respond(status) }
            } else {
                val json = spec.encodeValue(value)
                val responseBytes = spec.budget.responseBytes
                if (BusinessUtf8.byteCount(json) > responseBytes.toUInt()) {
                    throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT, message = "Response exceeds $responseBytes bytes.")
                }
                val payload = json.encodeToByteArray()
                observation.respond(call, payload.size.toLong()) {
                    respond(BusinessJsonContent(payload, status, { abortBusinessTransport(it) }, observation::writeCompleted))
                }
            }
            true
        }
        if (finished == null) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, message = "Request exceeded its ${spec.wait} deadline.")
    }

    /**
     * Prepare the exact resource (including text cursor validation) before returning its Flow.
     * Use the owner's existing cold/bounded view. This layer adds no conflation or event bus.
     */
    fun <P, B, R> stream(spec: BusinessHttpRoute<P, B, R>, open: suspend CloudBusinessCall.(P, B) -> Flow<R>) {
        require(spec.response.event != null)
        endpoint(spec) { observation ->
            val prepared = withTimeoutOrNull(observation.remaining(spec.wait)) { prepare(spec, observation) }
                ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            val (context, parameters, body) = prepared
            subscriptions.registered(checkNotNull(context.identity.credential), observation.remaining(spec.wait)) { lease ->
                writeBusinessStream(spec, observation, subscriptions, lease, timing) {
                    observation.measure(BusinessStage.Handler) { context.open(parameters, body) }
                }
            }
        }
    }

    private fun endpoint(spec: BusinessHttpRoute<*, *, *>, serve: suspend RoutingCall.(BusinessObservation) -> Unit) {
        check(spec in BusinessRoutes.all) { "Unknown business route: ${spec.id}" }
        endpoint(spec.id, spec.relativePath, HttpMethod.parse(spec.method.name), spec.response.event != null,
            spec.recovery == BusinessRecovery.NeverReplay, serve = serve)
    }

    private fun endpoint(
        id: String,
        path: String,
        method: HttpMethod,
        sse: Boolean,
        requiresCommandNonce: Boolean,
        preserveBinaryPreflightRejection: Boolean = false,
        serve: suspend RoutingCall.(BusinessObservation) -> Unit,
    ) {
        check(registered.add(id)) { "Duplicate business route: $id" }
        root.route(path, method) {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            handle {
                val requestId = call.callId ?: UUID.randomUUID().toString().also { call.response.header(HttpHeaders.XRequestId, it) }
                call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                val observation = BusinessObservation(
                    id, BusinessHttpPrefix + path, requestId, call.request.httpMethod.value, sse, requiresCommandNonce, observe,
                    preserveBinaryPreflightRejection,
                )
                call.trackBusinessDisconnect()
                try {
                    observation.inContext { call.serve(observation) }
                } catch (failure: CancellationException) {
                    observation.finish(BusinessOutcome.Cancelled, call.response.status()?.value)
                    throw failure
                } catch (failure: Exception) {
                    val committed = call.response.isCommitted
                    if (observation.writingResponse && call.isDisconnectedWrite(failure)) {
                        observation.finish(BusinessOutcome.Cancelled, call.response.status()?.value)
                        return@handle
                    }
                    val error = observation.classifyBusinessFailure(failure)
                    if (sse) {
                        observation.finishFailure(failure, error, if (committed) call.response.status()?.value else error.code.status)
                    }
                    try {
                        if (!committed) {
                            val payload = BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray()
                            observation.respond(call, payload.size.toLong()) {
                                call.respondBytes(
                                    payload, ContentType.Application.Json, HttpStatusCode.fromValue(error.code.status),
                                )
                            }
                        }
                    } finally {
                        observation.finishFailure(failure, error, call.response.status()?.value ?: error.code.status)
                    }
                } finally {
                    observation.finish(observation.responseOutcome(call.peerClosed()), call.response.status()?.value)
                }
            }
        }
    }

    private suspend fun RoutingCall.prepareIdentity(observation: BusinessObservation): CloudBusinessIdentity {
        val identity = observation.measure(BusinessStage.Auth) {
            val identity = authentication.authenticate(this)
            when (identity.caller) {
                BusinessCaller.Unauthenticated -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                BusinessCaller.EnvironmentAgent -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
                BusinessCaller.OperatorCookie, BusinessCaller.OperatorBearer, BusinessCaller.AgentCli -> Unit
            }
            identity
        }
        if (request.uri.encodeToByteArray().size > BusinessMaxUrlBytes) {
            rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Request URL exceeds $BusinessMaxUrlBytes bytes.")
        }
        return identity
    }

    private suspend fun <P, B, R> RoutingCall.prepare(
        spec: BusinessHttpRoute<P, B, R>,
        observation: BusinessObservation,
    ): Triple<CloudBusinessCall, P, B> {
        val identity = prepareIdentity(observation)
        val parameters = decodeRequest {
            spec.url.decode(pathParameters.toMap(), request.queryParameters.toMap())
        }
        val body = readBody(spec.requestSerializer, spec.requestBytes)
        if (body is BusinessRequests.FrontendError &&
            body.message?.let { BusinessUtf8.byteCount(it) > BusinessFrontendErrorMaxTextBytes.toUInt() } == true
        ) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Frontend error message exceeds $BusinessFrontendErrorMaxTextBytes bytes.")
        return Triple(CloudBusinessCall(observation, identity) { access(this) }, parameters, body)
    }
}

private inline fun <T> decodeRequest(block: () -> T): T = try {
    block()
} catch (failure: IllegalArgumentException) {
    rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Request validation failed.", failure)
}

private suspend fun <B> RoutingCall.readBody(serializer: KSerializer<B>?, requestBytes: Int): B {
    val length = request.headers.getAll(HttpHeaders.ContentLength)?.let {
        it.singleOrNull()?.toLongOrNull()?.takeIf { value -> value >= 0 }
            ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected one non-negative Content-Length header.")
    }
    if (serializer == null) {
        if ((length ?: 0) > 0 || receiveChannel().readAvailable(ByteArray(1), 0, 1) != -1) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "This operation does not accept a request body.")
        }
        @Suppress("UNCHECKED_CAST")
        return Unit as B
    }
    if ((length ?: 0) > requestBytes) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Request body exceeds $requestBytes bytes.")
    val encoding = request.headers.getAll(HttpHeaders.ContentEncoding)
    if (encoding != null && !encoding.singleOrNull().equals("identity", ignoreCase = true)) {
        rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, "Expected identity Content-Encoding.")
    }
    val contentType = request.headers.getAll(HttpHeaders.ContentType)?.singleOrNull()?.let {
        try { ContentType.parse(it) } catch (_: IllegalArgumentException) { null }
    }
    if (contentType == null || contentType.withoutParameters() != ContentType.Application.Json ||
        contentType.parameters.any { it.name.equals("charset", true) && !it.value.equals("utf-8", true) }
    ) rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, "Expected application/json with UTF-8 encoding.")

    val channel = receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = channel.readAvailable(buffer, 0, minOf(buffer.size, requestBytes - output.size() + 1))
        if (read == -1) break
        if (read > requestBytes - output.size()) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Request body exceeds $requestBytes bytes.")
        output.write(buffer, 0, read)
    }
    return decodeRequest { BusinessJson.decode(serializer, output.toByteArray()) }
}

private class BusinessJsonContent(
    private val payload: ByteArray,
    override val status: HttpStatusCode,
    private val abort: (Throwable) -> Unit,
    private val onWriteComplete: (Long, Throwable?) -> Unit,
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType.Application.Json
    override val contentLength: Long = payload.size.toLong()
    override suspend fun writeTo(channel: ByteWriteChannel) {
        val writeStart = TimeSource.Monotonic.markNow()
        var writeFailure: Throwable? = null
        try {
            channel.writeBusinessBytes(payload)
        } catch (failure: Exception) {
            writeFailure = failure
            channel.cancel(failure)
            abort(failure)
            throw failure
        } finally {
            onWriteComplete(writeStart.elapsedNow().inWholeMilliseconds, writeFailure)
        }
    }
}

private fun RoutingCall.businessResponseEncoding(): String =
    when (response.headers[HttpHeaders.ContentEncoding]?.lowercase()) {
        "gzip" -> "gzip"
        "deflate" -> "deflate"
        else -> "identity"
    }

internal suspend fun ByteWriteChannel.writeBusinessBytes(
    bytes: ByteArray,
    writeChunk: suspend (suspend () -> Unit) -> Unit = { write -> write() },
) {
    // Do not enqueue a complete multi-MiB frame in the engine channel in one writeFully:
    // Ktor can move that entire write buffer into its reader before the socket drains.
    var offset = 0
    while (offset < bytes.size) {
        val end = minOf(bytes.size, offset + 8 * 1024)
        writeChunk {
            writeFully(bytes, offset, end)
            flush()
        }
        offset = end
    }
}

internal data class BusinessIoTiming(
    val keepalive: Duration = io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval,
    val write: Duration = BusinessSseWriteTimeout,
)

internal enum class BusinessStage { Auth, Admission, Handler, Daemon, FirstSse, SseTerminalWrite, End }
internal enum class BusinessOutcome { Ok, Error, Timeout, Revoked, Expired, SlowWriter, Eof, Cancelled }

internal data class BusinessObservationEvent(
    val operation: String,
    val route: String,
    val method: String = "GET",
    val sse: Boolean = false,
    val firstFrameObserved: Boolean = false,
    val requestId: String,
    val stage: BusinessStage,
    val outcome: BusinessOutcome,
    val elapsedMs: Long,
    val status: Int?,
    val code: BusinessErrorCode?,
    val sseLimit: BusinessSseLimitReason? = null,
    val proto: String? = null,
    val enc: String? = null,
    val responseBytes: Long? = null,
    val writeToMs: Long? = null,
    val respondMs: Long? = null,
    val writeFailure: String? = null,
)

private val businessLogger = KotlinLogging.logger {}

private fun formatBusinessObservation(event: BusinessObservationEvent, slow: Boolean): String =
    "business operation=${event.operation} route=${event.route} requestId=${event.requestId} " +
        "stage=${event.stage} outcome=${event.outcome} elapsedMs=${event.elapsedMs} status=${event.status} code=${event.code}" +
        (event.sseLimit?.let { " sseLimit=$it" } ?: "") +
        if (event.stage == BusinessStage.End && event.proto != null &&
            (event.outcome != BusinessOutcome.Ok || slow)
        ) {
            " proto=${event.proto} enc=${event.enc ?: "identity"} " +
                "responseBytes=${event.responseBytes ?: 0} writeToMs=${event.writeToMs ?: 0} " +
                "respondMs=${event.respondMs ?: 0} writeFailure=${event.writeFailure ?: "none"}"
        } else {
            ""
        }

internal fun logBusinessObservation(event: BusinessObservationEvent) {
    val slow = event.elapsedMs >= 1_000L || (event.respondMs ?: 0L) >= 1_000L
    when (event.stage) {
        BusinessStage.SseTerminalWrite -> {
            if (event.sseLimit != null || event.outcome == BusinessOutcome.SlowWriter || event.code == BusinessErrorCode.BUSY) {
                businessLogger.warn { formatBusinessObservation(event, slow) }
            } else {
                businessLogger.debug { formatBusinessObservation(event, slow) }
            }
        }
        BusinessStage.Auth,
        BusinessStage.Admission,
        BusinessStage.Handler,
        BusinessStage.Daemon,
        BusinessStage.FirstSse -> businessLogger.debug { formatBusinessObservation(event, slow) }
        BusinessStage.End -> when {
            event.outcome != BusinessOutcome.Ok &&
                event.outcome != BusinessOutcome.Eof &&
                event.outcome != BusinessOutcome.Cancelled ->
                businessLogger.warn { formatBusinessObservation(event, slow) }
            slow -> businessLogger.info { formatBusinessObservation(event, slow) }
            else -> businessLogger.debug { formatBusinessObservation(event, slow) }
        }
    }
}

internal class BusinessObservation(
    private val operation: String,
    private val pathTemplate: String,
    val requestId: String,
    private val method: String,
    private val sse: Boolean,
    private val requiresCommandNonce: Boolean,
    private val observe: (BusinessObservationEvent) -> Unit,
    private val preserveBinaryPreflightRejection: Boolean = false,
) {
    constructor(
        spec: BusinessHttpRoute<*, *, *>,
        requestId: String,
        method: String = spec.method.name,
        observe: (BusinessObservationEvent) -> Unit,
    ) : this(
        spec.id, spec.pathTemplate, requestId, method, spec.response.event != null,
        spec.recovery == BusinessRecovery.NeverReplay, observe,
    )

    val start: TimeMark = TimeSource.Monotonic.markNow()
    private var terminal = false
    private var admitted = false
    private var firstFrameObserved = false
    private var proto: String? = null
    private var encoding = "identity"
    private var responseByteCount: Long? = null
    private var writeDurationMs: Long? = null
    private var responseDurationMs: Long? = null
    private var writerFailure: String? = null
    private val jettyWriteFailure = AtomicReference<String?>(null)
    private var observingJettyWrite = false
    private val telemetry = CloudTelemetry.active()
    private val serverSpan = telemetry?.tracer?.spanBuilder("HTTP $method $pathTemplate")
        ?.setNoParent()
        ?.setSpanKind(SpanKind.SERVER)
        ?.setAttribute("http.request.method", method)
        ?.setAttribute("http.route", pathTemplate)
        ?.setAttribute("kodex.operation", operation)
        ?.startSpan()
    private val spanContext = serverSpan?.storeInContext(Context.root())
    private var handshake: TimeMark? = null

    suspend fun inContext(block: suspend () -> Unit) {
        val context = spanContext
        if (context == null) block() else kotlinx.coroutines.withContext(context.asContextElement()) { block() }
    }

    fun sseHandshake() { handshake = TimeSource.Monotonic.markNow() }

    fun beginUnary(protocol: String) { proto = protocol }

    fun writeCompleted(durationMs: Long, failure: Throwable?) {
        writeDurationMs = durationMs
        if (failure != null) observeWriteFailure(failure)
    }

    fun observeWriteFailure(failure: Throwable) {
        if (writerFailure == null) {
            writerFailure = failure.businessDiagnostic().singleLineDiagnostic()
            businessFailureLogger.debug(failure.forDiagnosticLog()) { "$operation response write failed (requestId=$requestId)" }
        }
    }

    fun observeTransport(call: RoutingCall, streamJob: Job? = null) {
        if (!observingJettyWrite) {
            call.observeJettyWriteFailure { failure ->
                // Jetty delivers a reset during a pending write to its callback instead of the
                // request failure listener. The SSE producer may already be waiting for an update.
                streamJob?.cancel(CancellationException("Client disconnected", failure))
                if (jettyWriteFailure.compareAndSet(null, failure.businessDiagnostic().singleLineDiagnostic())) {
                    businessFailureLogger.debug(failure.forDiagnosticLog()) { "$operation Jetty write failed (requestId=$requestId)" }
                }
            }
            observingJettyWrite = true
        }
    }

    suspend fun respond(call: RoutingCall, bytes: Long, send: suspend () -> Unit) {
        observeTransport(call)
        if (proto == null) return send()
        responseByteCount = bytes
        val begin = TimeSource.Monotonic.markNow()
        try {
            send()
        } catch (failure: ChannelWriteException) {
            observeWriteFailure(failure)
            throw failure
        } finally {
            responseDurationMs = begin.elapsedNow().inWholeMilliseconds
            encoding = call.businessResponseEncoding()
        }
    }

    val writingResponse: Boolean get() = observingJettyWrite

    fun responseOutcome(peerClosed: Boolean = false): BusinessOutcome = when {
        peerClosed && observingJettyWrite -> BusinessOutcome.Cancelled
        jettyWriteFailure.get() != null || writerFailure != null -> BusinessOutcome.Error
        else -> BusinessOutcome.Ok
    }

    fun commandAdmitted() { admitted = true }

    fun remaining(wait: Duration): Duration = (wait - start.elapsedNow()).coerceAtLeast(Duration.ZERO)

    suspend fun <T> measure(stage: BusinessStage, block: suspend () -> T): T {
        val begin = TimeSource.Monotonic.markNow()
        try {
            return block().also { record(stage, BusinessOutcome.Ok, begin) }
        } catch (failure: CancellationException) {
            record(stage, BusinessOutcome.Cancelled, begin)
            throw failure
        } catch (failure: Exception) {
            val code = classifyBusinessFailure(failure).code
            record(stage, outcome(failure, code), begin, code.status, code)
            throw failure
        }
    }

    fun firstFrame() {
        if (firstFrameObserved) return
        firstFrameObserved = true
        record(BusinessStage.FirstSse, BusinessOutcome.Ok, handshake ?: start, 200)
    }

    fun finish(outcome: BusinessOutcome, status: Int?, code: BusinessErrorCode? = null, sseLimit: BusinessSseLimitReason? = null) {
        if (!terminal) {
            terminal = true
            record(BusinessStage.End, outcome, start, status, code, sseLimit)
            status?.let { serverSpan?.setAttribute("http.response.status_code", it.toLong()) }
            if (status != null && status >= 500) serverSpan?.setStatus(StatusCode.ERROR)
            serverSpan?.setAttribute("kodex.outcome", outcome.name.lowercase())
            code?.let { serverSpan?.setAttribute("error.code", it.name.lowercase()) }
            serverSpan?.end()
        }
    }

    fun error(failure: Exception, committedStatus: Int? = null): BusinessError {
        val error = classifyBusinessFailure(failure)
        finishFailure(failure, error, committedStatus ?: error.code.status)
        return error
    }

    fun finishFailure(failure: Exception, error: BusinessError, status: Int?) {
        val firstTerminal = !terminal
        if (firstTerminal) {
            logInternalBusinessFailure(
                operation = operation,
                route = pathTemplate,
                requestId = requestId,
                status = status,
                error = error,
                failure = failure,
            )
        }
        finish(
            outcome(failure, error.code),
            status,
            error.code,
            (failure as? BusinessRejected)?.sseLimit,
        )
    }

    fun terminalWriteLimited(reason: BusinessSseLimitReason) {
        val slow = reason == BusinessSseLimitReason.SlowWriter
        record(
            BusinessStage.SseTerminalWrite, if (slow) BusinessOutcome.SlowWriter else BusinessOutcome.Error,
            start, 200, if (slow) BusinessErrorCode.DEADLINE_EXCEEDED else BusinessErrorCode.BUSY, reason,
        )
    }

    private fun outcome(failure: Exception, code: BusinessErrorCode): BusinessOutcome = when {
        failure is BusinessSubscriptionStopped && failure.reason == BusinessSubscriptionEnd.Expired -> BusinessOutcome.Expired
        failure is BusinessSubscriptionStopped && failure.reason == BusinessSubscriptionEnd.Revoked -> BusinessOutcome.Revoked
        code == BusinessErrorCode.DEADLINE_EXCEEDED -> BusinessOutcome.Timeout
        else -> BusinessOutcome.Error
    }

    fun classifyBusinessFailure(failure: Exception): BusinessError {
        val provedPreflightRejection = preserveBinaryPreflightRejection &&
            failure is BusinessRejected && failure.effect == BusinessEffect.NotApplied &&
            failure.code in setOf(
                BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED,
                BusinessErrorCode.FORBIDDEN, BusinessErrorCode.UPGRADE_REQUIRED,
            )
        return classifyBusinessException(failure, requestId, requiresCommandNonce && !admitted && !provedPreflightRejection)
    }

    private fun record(
        stage: BusinessStage, outcome: BusinessOutcome, since: TimeMark,
        status: Int? = null, code: BusinessErrorCode? = null, sseLimit: BusinessSseLimitReason? = null,
    ) {
        if (serverSpan?.isRecording == true) {
            val attributes = io.opentelemetry.api.common.Attributes.builder()
                .put("kodex.stage", stage.name.lowercase())
                .put("kodex.outcome", outcome.name.lowercase())
            status?.let { attributes.put("http.response.status_code", it.toLong()) }
            code?.let { attributes.put("error.code", it.name.lowercase()) }
            serverSpan.addEvent("business.observation", attributes.build())
        }
        val event = BusinessObservationEvent(
                operation = operation,
                route = pathTemplate,
                method = method,
                sse = sse,
                firstFrameObserved = firstFrameObserved,
                requestId = requestId,
                stage = stage,
                outcome = outcome,
                elapsedMs = since.elapsedNow().inWholeMilliseconds,
                status = status,
                code = code,
                sseLimit = sseLimit,
                proto = if (stage == BusinessStage.End) proto else null,
                enc = if (stage == BusinessStage.End) encoding else null,
                responseBytes = if (stage == BusinessStage.End) responseByteCount else null,
                writeToMs = if (stage == BusinessStage.End) writeDurationMs else null,
                respondMs = if (stage == BusinessStage.End) responseDurationMs else null,
                writeFailure = if (stage == BusinessStage.End && outcome != BusinessOutcome.Ok) {
                    jettyWriteFailure.get() ?: writerFailure ?: "none"
                } else null,
        )
        if (telemetry != null && spanContext != null) {
            telemetry.observe(event, spanContext, handshake?.elapsedNow()?.inWholeNanoseconds?.div(1e9))
        }
        observe(event)
    }
}

private val businessFailureLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger {}

private fun logInternalBusinessFailure(
    operation: String,
    route: String,
    requestId: String,
    status: Int?,
    error: BusinessError,
    failure: Throwable,
) {
    if (error.code != BusinessErrorCode.INTERNAL) return
    businessFailureLogger.error(failure.forDiagnosticLog()) {
        "business internal failure operation=$operation route=$route requestId=$requestId status=$status code=${error.code}"
    }
}

internal fun classifyBusinessException(
    failure: Exception,
    requestId: String,
    unconfirmedCommand: Boolean = false,
): BusinessError {
    val rejection = if (failure is IllegalArgumentException) failure.cause as? GlobalOperationRejected else null
    val (code, domainEffect) = when (failure) {
        is BusinessRejected -> failure.code to failure.effect
        is BusinessSubscriptionStopped -> failure.reason.code to null
        is PostgresFailure -> BusinessErrorCode.UNAVAILABLE to null
        is AskAnswerRejected -> when {
            failure.alreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED
            failure.alreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED
            else -> BusinessErrorCode.ASK_NOT_FOUND
        } to BusinessEffect.NotApplied
        is AskUserEntryNotFound -> BusinessErrorCode.ASK_NOT_FOUND to BusinessEffect.NotApplied
        is AskUserAlreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        is AskUserAlreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED to BusinessEffect.NotApplied
        is DynamicEventException -> if (failure.code == DynamicEventErrorCode.GenerationExhausted) {
            BusinessErrorCode.GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        } else {
            BusinessErrorCode.INTERNAL to null
        }
        else -> (rejection?.code ?: BusinessErrorCode.INTERNAL) to rejection?.effect
    }
    val effect = if (unconfirmedCommand) BusinessEffect.Unknown else domainEffect
    val rejected = failure as? BusinessRejected
    val wireFailure = (rejected?.cause ?: failure) as? BusinessWireException
    val message = (rejected?.details ?: failure.message ?: code.name.lowercase().replace('_', ' '))
        .protectDiagnosticCredentials().boundDiagnostic(512)
    return BusinessError(code, requestId, effect, buildJsonObject {
        wireFailure?.details?.forEach { (key, value) -> put(key, value) }
        // Never use the original message of an exception that may quote input.
        if (wireFailure == null) {
            put("message", if (rejected == null) failure.businessDiagnostic() else message)
            if (rejected != null && failure.cause != null) put("cause", failure.cause!!.businessDiagnostic())
        }
        rejected?.sseLimit?.let { put("limit", it.name) }
    })
}
