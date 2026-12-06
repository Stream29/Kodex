package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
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
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.BusinessAgentCliScope
import io.github.stream29.kodex.rpc.contract.http.BusinessAuthorization
import io.github.stream29.kodex.rpc.contract.http.BusinessCaller
import io.github.stream29.kodex.rpc.contract.http.BusinessFrontendErrorMaxTextBytes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.authorizationFor
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.server.RpcAuthorizationDeniedException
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
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.method
import io.ktor.server.routing.route
import io.ktor.util.toMap
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class BusinessRejected(
    val code: BusinessErrorCode,
    val effect: BusinessEffect? = null,
    val sseLimit: BusinessSseLimitReason? = null,
) : Exception()

internal fun rejectBusiness(code: BusinessErrorCode): Nothing = throw BusinessRejected(code, BusinessEffect.NotApplied)

internal data class BusinessLegacyServices(val global: GlobalRpc, val agent: AgentRuntimeRpc)

internal fun interface BusinessAuthenticator {
    suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity
}

internal fun interface BusinessCommandAdmission {
    suspend fun requireFirst(header: List<String>?)
}

internal class CloudBusinessCall(
    private val observation: BusinessObservation,
    val identity: CloudBusinessIdentity,
    legacyServices: () -> BusinessLegacyServices,
) {
    val legacy by lazy(LazyThreadSafetyMode.NONE, legacyServices)

    /** A directory adapter may time the real daemon operation (not the HTTP caller's path). */
    suspend fun <T> daemon(block: suspend () -> T): T = observation.measure(BusinessStage.Daemon, block)
}

/**
 * Composition-root extension point. Each domain registers constants one by one and supplies typed
 * handlers. No dispatch by operation name, request-supplied policy, or default handler.
 */
internal fun Route.installCloudBusinessRoutes(
    authentication: BusinessAuthenticator,
    subscriptions: CloudBusinessSubscriptions,
    commandAdmission: BusinessCommandAdmission,
    legacy: (RoutingCall, CloudBusinessIdentity) -> BusinessLegacyServices,
    timing: BusinessIoTiming = BusinessIoTiming(),
    observe: (BusinessObservationEvent) -> Unit = ::logBusinessObservation,
    register: CloudBusinessRoutes.() -> Unit,
) {
    route(BusinessHttpPrefix) {
        CloudBusinessRoutes(this, authentication, subscriptions, commandAdmission, legacy, timing, observe).register()
    }
}

internal class CloudBusinessRoutes(
    private val root: Route,
    private val authentication: BusinessAuthenticator,
    private val subscriptions: CloudBusinessSubscriptions,
    private val commandAdmission: BusinessCommandAdmission,
    private val legacy: (RoutingCall, CloudBusinessIdentity) -> BusinessLegacyServices,
    private val timing: BusinessIoTiming,
    private val observe: (BusinessObservationEvent) -> Unit,
) {
    private val registered = mutableSetOf<BusinessHttpRoute<*, *, *>>()

    /**
     * Cancel the HTTP wait, never launch or detach the work here. Use the original owner/admission
     * boundary for accepted commands. Directory, SQL and MCP reads can see cancellation directly.
     */
    fun <P, B, R> unary(spec: BusinessHttpRoute<P, B, R>, handle: suspend CloudBusinessCall.(P, B) -> R) {
        require(spec.response.event == null && spec.agentCliScope != BusinessAgentCliScope.StoredScheduleTarget)
        registerUnary(spec, handle = handle)
    }

    fun deleteSchedule(
        get: suspend (Long) -> ScheduleRecord?,
        deleteAuthorized: suspend (Long) -> Boolean,
    ) = registerUnary(GlobalBusinessRoutes.deleteSchedule, authorize = {
        requireOwnedSchedule(it.scheduleId, get)
    }) { _, input ->
        deleteAuthorized(input.scheduleId)
    }

    fun updateSchedule(
        get: suspend (Long) -> ScheduleRecord?,
        updateAuthorized: suspend (Long, ScheduleTriggerSpec?, String?) -> ScheduleRecord,
    ) = registerUnary(GlobalBusinessRoutes.updateSchedule, authorize = {
        requireOwnedSchedule(it.scheduleId, get)
    }) { _, input ->
        updateAuthorized(input.scheduleId, input.trigger, input.description)
    }

    /**
     * Check the stored target before command admission. Schedule IDs are never reused and
     * targets are immutable, so a concurrent deletion cannot change ownership.
     */
    private suspend fun CloudBusinessCall.requireOwnedSchedule(
        scheduleId: Long,
        get: suspend (Long) -> ScheduleRecord?,
    ) {
        val target = when (identity.caller) {
            BusinessCaller.AgentCli -> ScheduleTarget.BuiltInAgent(
                identity.host?.agentId ?: rejectBusiness(BusinessErrorCode.FORBIDDEN),
            )
            BusinessCaller.AcpCli -> ScheduleTarget.AcpSession(
                identity.acpSessionId ?: rejectBusiness(BusinessErrorCode.FORBIDDEN),
            )
            BusinessCaller.OperatorBearer, BusinessCaller.OperatorCookie -> return
            else -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if (get(scheduleId)?.target != target) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
    }

    private fun <P, B, R> registerUnary(
        spec: BusinessHttpRoute<P, B, R>,
        authorize: (suspend CloudBusinessCall.(B) -> Unit)? = null,
        handle: suspend CloudBusinessCall.(P, B) -> R,
    ) {
        endpoint(spec) { observation ->
            val finished = withTimeoutOrNull(spec.wait) {
                val (context, parameters, body) = prepare(spec, observation)
                if (authorize != null) observation.measure(BusinessStage.BoundAuthorization) { context.authorize(body) }
                if (spec.recovery == BusinessRecovery.NeverReplay) {
                    observation.measure(BusinessStage.Admission) {
                        commandAdmission.requireFirst(request.headers.getAll(BusinessCommandNonceHeader))
                        observation.commandAdmitted()
                    }
                }
                val value = observation.measure(BusinessStage.Handler) { context.handle(parameters, body) }
                if (spec.response == BusinessHttpResponse.NoContent) {
                    respond(HttpStatusCode.NoContent)
                } else {
                    val json = spec.encodeValue(value)
                    if (BusinessUtf8.byteCount(json) > spec.budget.responseBytes.toUInt()) {
                        throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT)
                    }
                    respond(BusinessJsonContent(json.encodeToByteArray(), ::abortBusinessTransport))
                }
                true
            }
            if (finished == null) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
        }
    }

    /**
     * Prepare the exact resource (including text cursor validation) before returning its Flow.
     * Use the owner's existing cold/bounded view. This layer adds no conflation or event bus.
     */
    fun <P, B, R> stream(spec: BusinessHttpRoute<P, B, R>, open: suspend CloudBusinessCall.(P, B) -> Flow<R>) {
        require(spec.response.event != null && spec.agentCliScope != BusinessAgentCliScope.StoredScheduleTarget)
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
        check(spec in BusinessRoutes.all && registered.add(spec)) { "Duplicate or unknown business route: ${spec.id}" }
        routeAt(spec) {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            handle {
                val requestId = call.callId ?: UUID.randomUUID().toString().also { call.response.header(HttpHeaders.XRequestId, it) }
                call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                val observation = BusinessObservation(spec, requestId, observe)
                try {
                    call.serve(observation)
                } catch (failure: CancellationException) {
                    observation.finish(BusinessOutcome.Cancelled, call.response.status()?.value)
                    throw failure
                } catch (failure: Exception) {
                    val committed = call.response.isCommitted
                    val error = observation.error(failure, if (committed) call.response.status()?.value else null)
                    if (!committed) {
                        call.respondBytes(
                            BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray(),
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(error.code.status),
                        )
                    }
                } finally {
                    observation.finish(BusinessOutcome.Ok, call.response.status()?.value)
                }
            }
        }
    }

    private fun routeAt(spec: BusinessHttpRoute<*, *, *>, build: Route.() -> Unit) {
        root.route(spec.relativePath) {
            method(if (spec.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post, build)
        }
    }

    private suspend fun <P, B, R> RoutingCall.prepare(
        spec: BusinessHttpRoute<P, B, R>,
        observation: BusinessObservation,
    ): Triple<CloudBusinessCall, P, B> {
        val (identity, permission) = observation.measure(BusinessStage.Auth) {
            val identity = authentication.authenticate(this)
            val permission = spec.authorizationFor(identity.caller)
            when (permission) {
                BusinessAuthorization.Allowed,
                BusinessAuthorization.CheckBoundAgent,
                BusinessAuthorization.CheckBoundAcpSession,
                -> Unit
                BusinessAuthorization.Unauthenticated -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                BusinessAuthorization.Forbidden -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
                BusinessAuthorization.SqlRequiresOperatorBearer -> rejectBusiness(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER)
            }
            identity to permission
        }
        if (request.uri.encodeToByteArray().size > BusinessMaxUrlBytes) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
        val parameters = decodeRequest {
            spec.url.decode(pathParameters.toMap(), request.queryParameters.toMap())
        }
        val body = readBody(spec)
        if (body is BusinessRequests.FrontendError &&
            body.message?.let { BusinessUtf8.byteCount(it) > BusinessFrontendErrorMaxTextBytes.toUInt() } == true
        ) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
        val bound = when {
            // The dedicated G50/G74 registrations authorize the stored target before admission.
            spec.agentCliScope == BusinessAgentCliScope.StoredScheduleTarget -> body
            permission == BusinessAuthorization.CheckBoundAcpSession ->
                observation.measure(BusinessStage.BoundAuthorization) {
                    val target = when (parameters) {
                        is BusinessParameters.AcpSession -> parameters.acpSessionId
                        is BusinessParameters.AcpAsk -> parameters.acpSessionId
                        else -> null
                    }
                    if (spec.agentCliScope != BusinessAgentCliScope.PathAcpSession || target == null ||
                        target != identity.acpSessionId
                    ) rejectBusiness(BusinessErrorCode.FORBIDDEN)
                    body
                }
            permission == BusinessAuthorization.CheckBoundAgent ->
                observation.measure(BusinessStage.BoundAuthorization) {
                    bind(spec, parameters, body, identity.host ?: rejectBusiness(BusinessErrorCode.FORBIDDEN))
                }
            else -> body
        }
        return Triple(CloudBusinessCall(observation, identity) { legacy(this, identity) }, parameters, bound)
    }

    @Suppress("UNCHECKED_CAST") // The special bodies are fixed by the checked, canonical route specifications.
    private fun <P, B, R> bind(spec: BusinessHttpRoute<P, B, R>, p: P, body: B, host: AgentCliHostKey): B {
        fun requireOwn(agentId: AgentId) {
            if (agentId != host.agentId) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        return when (spec.agentCliScope) {
            BusinessAgentCliScope.PathAgent -> {
                requireOwn(when (p) {
                    is BusinessParameters.Agent -> p.agentId
                    is BusinessParameters.Ask -> p.agentId
                    is BusinessParameters.Output -> p.agentId
                    else -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
                })
                body
            }
            BusinessAgentCliScope.PathAgentAndInvocation -> {
                requireOwn((p as BusinessParameters.Agent).agentId)
                val input = body as BusinessRequests.CompleteAgent
                if (input.expectedInvocationId != null && input.expectedInvocationId != host.invocationId) {
                    rejectBusiness(BusinessErrorCode.FORBIDDEN)
                }
                input.copy(expectedInvocationId = host.invocationId) as B
            }
            BusinessAgentCliScope.SpawnSourceAndInvocation -> {
                val input = body as SubagentSpawnRequest
                requireOwn(input.source.agentId)
                if (input.source.invocationId.isNotBlank() && input.source.invocationId != host.invocationId) {
                    rejectBusiness(BusinessErrorCode.FORBIDDEN)
                }
                input.copy(source = input.source.copy(agentId = host.agentId, invocationId = host.invocationId)) as B
            }
            BusinessAgentCliScope.StoredScheduleTarget -> error("Stored schedule authorization requires a dedicated registration")
            BusinessAgentCliScope.PathAcpSession, BusinessAgentCliScope.None -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
    }
}

private inline fun <T> decodeRequest(block: () -> T): T = try {
    block()
} catch (_: IllegalArgumentException) {
    rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
}

private suspend fun <P, B, R> RoutingCall.readBody(spec: BusinessHttpRoute<P, B, R>): B {
    val length = request.headers.getAll(HttpHeaders.ContentLength)?.let {
        it.singleOrNull()?.toLongOrNull()?.takeIf { value -> value >= 0 }
            ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
    }
    val serializer = spec.requestSerializer
    val emptyHttp2 = businessHttp2Head()?.endsRequest == true
    if (serializer == null) {
        if ((length ?: 0) > 0 || (!emptyHttp2 && receiveChannel().readAvailable(ByteArray(1), 0, 1) != -1)) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        }
        @Suppress("UNCHECKED_CAST")
        return Unit as B
    }
    if ((length ?: 0) > spec.requestBytes) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
    val encoding = request.headers.getAll(HttpHeaders.ContentEncoding)
    if (encoding != null && !encoding.singleOrNull().equals("identity", ignoreCase = true)) {
        rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE)
    }
    val contentType = request.headers.getAll(HttpHeaders.ContentType)?.singleOrNull()?.let {
        try { ContentType.parse(it) } catch (_: IllegalArgumentException) { null }
    }
    if (contentType == null || contentType.withoutParameters() != ContentType.Application.Json ||
        contentType.parameters.any { it.name.equals("charset", true) && !it.value.equals("utf-8", true) }
    ) rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE)
    if (emptyHttp2) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)

    val channel = receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = channel.readAvailable(buffer, 0, minOf(buffer.size, spec.requestBytes - output.size() + 1))
        if (read == -1) break
        if (read > spec.requestBytes - output.size()) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
        output.write(buffer, 0, read)
    }
    return decodeRequest { BusinessJson.decode(serializer, output.toByteArray()) }
}

private class BusinessJsonContent(
    private val payload: ByteArray,
    private val abort: () -> Unit,
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType.Application.Json
    override val contentLength: Long = payload.size.toLong()
    override val status: HttpStatusCode = HttpStatusCode.OK
    override suspend fun writeTo(channel: ByteWriteChannel) {
        try {
            channel.writeBusinessBytes(payload)
        } catch (failure: Exception) {
            channel.cancel(failure)
            abort()
            throw failure
        }
    }
}

internal suspend fun ByteWriteChannel.writeBusinessBytes(bytes: ByteArray, beforeChunk: suspend () -> Unit = {}) {
    // Do not enqueue a complete multi-MiB frame in the engine channel in one writeFully:
    // Ktor can move that entire write buffer into its reader before the socket drains.
    var offset = 0
    while (offset < bytes.size) {
        beforeChunk()
        val end = minOf(bytes.size, offset + 8 * 1024)
        writeFully(bytes, offset, end)
        flush()
        offset = end
    }
}

internal data class BusinessIoTiming(
    val keepalive: Duration = io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval,
    val write: Duration = BusinessSseWriteTimeout,
)

internal enum class BusinessStage { Auth, BoundAuthorization, Admission, Handler, Daemon, FirstSse, SseTerminalWrite, End }
internal enum class BusinessOutcome { Ok, Error, Timeout, Revoked, Expired, SlowWriter, Eof, Cancelled }

internal data class BusinessObservationEvent(
    val operation: String,
    val route: String,
    val requestId: String,
    val stage: BusinessStage,
    val outcome: BusinessOutcome,
    val elapsedMs: Long,
    val status: Int?,
    val code: BusinessErrorCode?,
    val sseLimit: BusinessSseLimitReason? = null,
)

private val businessLogger = KotlinLogging.logger {}

internal fun logBusinessObservation(event: BusinessObservationEvent) {
    businessLogger.info {
        "business operation=${event.operation} route=${event.route} requestId=${event.requestId} " +
            "stage=${event.stage} outcome=${event.outcome} elapsedMs=${event.elapsedMs} status=${event.status} code=${event.code}" +
            (event.sseLimit?.let { " sseLimit=$it" } ?: "")
    }
}

internal class BusinessObservation(
    private val spec: BusinessHttpRoute<*, *, *>,
    val requestId: String,
    private val observe: (BusinessObservationEvent) -> Unit,
) {
    val start: TimeMark = TimeSource.Monotonic.markNow()
    private var terminal = false
    private var admitted = false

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

    fun firstFrame() = record(BusinessStage.FirstSse, BusinessOutcome.Ok, start, 200)

    fun finish(outcome: BusinessOutcome, status: Int?, code: BusinessErrorCode? = null, sseLimit: BusinessSseLimitReason? = null) {
        if (!terminal) {
            terminal = true
            record(BusinessStage.End, outcome, start, status, code, sseLimit)
        }
    }

    fun error(failure: Exception, committedStatus: Int? = null): BusinessError {
        val error = classifyBusinessFailure(failure)
        finish(outcome(failure, error.code), committedStatus ?: error.code.status, error.code, (failure as? BusinessRejected)?.sseLimit)
        return error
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

    private fun classifyBusinessFailure(failure: Exception): BusinessError {
        val code = when (failure) {
            is BusinessRejected -> failure.code
            is BusinessSubscriptionStopped -> failure.reason.code
            is RpcAuthorizationDeniedException -> BusinessErrorCode.FORBIDDEN
            is PostgresFailure -> BusinessErrorCode.UNAVAILABLE
            else -> BusinessErrorCode.INTERNAL
        }
        val effect = if (spec.recovery == BusinessRecovery.NeverReplay && !admitted) BusinessEffect.Unknown
            else (failure as? BusinessRejected)?.effect
        return BusinessError(code, requestId, effect)
    }

    private fun record(
        stage: BusinessStage, outcome: BusinessOutcome, since: TimeMark,
        status: Int? = null, code: BusinessErrorCode? = null, sseLimit: BusinessSseLimitReason? = null,
    ) {
        observe(BusinessObservationEvent(spec.id, spec.pathTemplate, requestId, stage, outcome, since.elapsedNow().inWholeMilliseconds, status, code, sseLimit))
    }
}
