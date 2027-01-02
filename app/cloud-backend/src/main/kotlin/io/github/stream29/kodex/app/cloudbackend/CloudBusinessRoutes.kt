package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.app.backend.persistence.BusinessCommandAdmission
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.backend.http.BusinessCacheControl
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.contract.http.BusinessFrontendErrorMaxTextBytes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRejectionDetail
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.SubjectHeader
import io.github.stream29.kodex.rpc.contract.http.acceptsRequestBytes
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.contract.http.isWriteWait
import io.github.stream29.kodex.rpc.contract.http.requestBytesFor
import io.github.stream29.kodex.rpc.contract.http.requiresCommandNonce
import io.github.stream29.kodex.rpc.contract.http.requiresExpectedSubject
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.terminal.TerminalCallerVerifier
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.route
import io.ktor.util.cio.ChannelWriteException
import io.ktor.util.toMap
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class BusinessResponseInterrupted(cause: Throwable) : Exception(cause)
private class BusinessRequestReadInterrupted(cause: Throwable) : Exception(cause)

internal fun interface BusinessAuthenticator {
    suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity
}

internal class CloudBusinessCall(
    private val observation: BusinessObservation,
    val identity: CloudBusinessIdentity,
    val requestCall: RoutingCall,
    private val spec: BusinessHttpRoute<*, *, *>,
) {
    val user: UserContext get() = identity.user
    private var selfRevokedPasswordChangeBrowser: BusinessCredentialKey.Browser? = null

    /** A directory adapter may time the real daemon operation (not the HTTP caller's path). */
    suspend fun <T> daemon(block: suspend () -> T): T = observation.measure(BusinessStage.Daemon, block)

    internal fun recordSelfRevokedPasswordChange(browser: BusinessCredentialKey.Browser) {
        check(spec === G.changeAccessPassword) {
            "Self-revoked password-change proof is only valid for G06."
        }
        check(identity.caller == BusinessCaller.OperatorCookie) {
            "Self-revoked password-change proof requires an OperatorCookie caller."
        }
        check(identity.credential?.key == browser) {
            "Self-revoked password-change proof does not match the request credential."
        }
        selfRevokedPasswordChangeBrowser = browser
    }

    internal fun consumeSelfRevokedPasswordChange(result: Any?): Boolean {
        val proved = selfRevokedPasswordChangeBrowser ?: return false
        selfRevokedPasswordChangeBrowser = null
        return spec === G.changeAccessPassword &&
            result == AccessPasswordChangeResult.Changed &&
            identity.caller == BusinessCaller.OperatorCookie &&
            identity.credential?.key == proved
    }
}

internal class CloudBusinessRoutes(
    private val root: Route,
    private val authentication: BusinessAuthenticator,
    private val subscriptions: CloudBusinessSubscriptions,
    private val commandAdmission: BusinessCommandAdmission,
    private val database: PostgresDatabase,
    private val backendInstanceId: String,
    private val timing: BusinessIoTiming = BusinessIoTiming(),
    private val observe: (BusinessObservationEvent) -> Unit = ::logBusinessObservation,
) {
    private val registered = mutableSetOf<String>()
    private val completeRegistration by lazy {
        // Registration finishes before Ktor serves requests. Binary file routes are not RPCs.
        val missing = businessAccessBindings.keys - registered
        check(missing.isEmpty()) { "Missing business routes: $missing" }
    }

    internal suspend fun CloudBusinessCall.verifyCredential(afterOwnershipTransfer: Boolean = false) {
        if (!translateAuthRejection { identity.credential?.verify(afterOwnershipTransfer) == true }) {
            rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
    }

    private fun CloudBusinessCall.callerContext(): CoroutineContext {
        val principal = userContextElement(user)
        val verify: suspend () -> Unit = { withContext(principal) { verifyCredential() } }
        return principal + originalAgentCallerElement(user) + AgentCallerVerifier(verify) + TerminalCallerVerifier(verify)
    }

    /**
     * Cancel the HTTP wait, never launch or detach the work here. Use the original owner/admission
     * boundary for accepted commands. `A57`/`A61`/`A62`/`A74` and all `NeverReplay` routes (including
     * `POST + Snapshot + NeverReplay` write-waits) enforce one-attempt pre-evaluation command-nonce
     * admission; `A59` and `A60` remain on command-ID deduplication only.
     */
    fun <P, B, R> unary(
        spec: BusinessHttpRoute<P, B, R>,
        operatorOnly: Boolean = false,
        handle: suspend CloudBusinessCall.(P, B) -> R,
    ) {
        require(spec.response.event == null || spec.isWriteWait)
        endpoint(spec) { observation ->
            if (spec.isWriteWait) serveWriteWait(spec, observation, operatorOnly, handle)
            else serveUnary(spec, observation, operatorOnly, handle)
        }
    }

    fun binary(
        id: String,
        path: String,
        method: HttpMethod,
        serve: suspend RoutingCall.(BusinessObservation, UserContext) -> Unit,
    ) {
        require(method == HttpMethod.Get || method == HttpMethod.Put)
        check(id !in businessAccessBindings) { "Binary route shadows business operation: $id" }
        val upload = method == HttpMethod.Put
        endpoint(id, path.removePrefix(BusinessHttpPrefix), method, sse = false, requiresCommandNonce = upload,
            preserveBinaryPreflightRejection = upload,
            requestClass = HttpRequestClass.FileTransfer,
        ) { observation ->
            observation.beginUnary(businessHttpProtocol())
            val identity = prepareIdentity(observation)
            withContext(userContextElement(identity.user) + originalAgentCallerElement(identity.user)) {
                if (upload) admitCommand(observation)
                identity.recheckProcessCredential()
                // The HTTP/1 disconnect probe reads a byte. Only the uploader may read the PUT body.
                if (upload) serve(observation, identity.user)
                else withClientDisconnectCancellation { serve(observation, identity.user) }
            }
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
        operatorOnly: Boolean,
        handle: suspend CloudBusinessCall.(P, B) -> R,
    ) {
        val call = this
        observation.beginUnary(call.businessHttpProtocol())
        val finished = withTimeoutOrNull(spec.wait) {
            val (context, parameters, body) = prepare(spec, observation, operatorOnly)
            val value = withContext(context.callerContext()) {
                if (spec.requiresCommandNonce) admitCommand(observation)
                context.identity.recheckProcessCredential()
                observation.measure(BusinessStage.Handler) {
                    withClientDisconnectCancellation {
                        database.reviewBusinessAccess(spec, parameters, body)
                        val result = context.handle(parameters, body)
                        // G06 with OperatorCookie already verified and deleted this session inside the committed transaction.
                        if (!context.consumeSelfRevokedPasswordChange(result)) {
                            try {
                                context.verifyCredential(afterOwnershipTransfer = spec === G.transferTenantOwnership)
                            } catch (failure: BusinessRejected) {
                                // Loss of the credential after a command cannot prove it wasn't applied.
                                if (spec.recovery == BusinessRecovery.RetrySameQuery) throw failure
                                throw BusinessRejected(failure.code, BusinessEffect.Unknown, message = failure.message)
                            }
                        }
                        result
                    }
                }
            }
            val status = HttpStatusCode.fromValue(spec.successStatus)
            if (status == HttpStatusCode.NoContent) {
                observation.respond(call, 0, successfulStatus = status.value) { respond(status) }
            } else {
                val json = spec.encodeValue(value)
                val responseBytes = spec.budget.responseBytes
                if (BusinessUtf8.byteCount(json) > responseBytes.toUInt()) {
                    throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT, message = "Response exceeds $responseBytes bytes.")
                }
                val payload = json.encodeToByteArray()
                observation.respond(call, payload.size.toLong(), successfulStatus = status.value) {
                    respond(BusinessJsonContent(payload, status, { abortBusinessTransport(it) }, observation::writeCompleted))
                }
            }
            true
        }
        if (finished == null) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, message = "Request exceeded its ${spec.wait} deadline.")
    }

    private suspend fun <P, B, R> RoutingCall.serveWriteWait(
        spec: BusinessHttpRoute<P, B, R>,
        observation: BusinessObservation,
        operatorOnly: Boolean,
        handle: suspend CloudBusinessCall.(P, B) -> R,
    ) {
        val prepared = withTimeoutOrNull(observation.remaining(spec.wait)) {
            prepare(spec, observation, operatorOnly)
        } ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
        val (context, parameters, body) = prepared
        withContext(context.callerContext()) {
            val authorized = withTimeoutOrNull(observation.remaining(spec.wait)) {
                context.identity.recheckProcessCredential()
                database.reviewBusinessAccess(spec, parameters, body)
                true
            }
            if (authorized == null) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            subscriptions.registered(
                context.user,
                checkNotNull(context.identity.credential),
                observation.remaining(spec.wait),
                writeWait = true,
            ) { lease ->
                writeBusinessWriteWait(
                    spec = spec,
                    observation = observation,
                    subscriptions = subscriptions,
                    lease = lease,
                    timing = timing,
                    admit = { admitCommand(observation) },
                    execute = {
                        val result = observation.measure(BusinessStage.Handler) {
                            context.handle(parameters, body)
                        }
                        try {
                            context.verifyCredential()
                        } catch (failure: BusinessRejected) {
                            // Loss of the credential after an admitted command cannot prove it wasn't applied.
                            throw BusinessRejected(
                                failure.code,
                                BusinessEffect.Unknown,
                                message = failure.message,
                                cause = failure.cause,
                            )
                        }
                        result
                    },
                )
            }
        }
    }

    /**
     * Prepare the exact resource (including text cursor validation) before returning its Flow.
     * Use the owner's existing cold/bounded view. This layer adds no conflation or event bus.
     */
    fun <P, B, R> stream(spec: BusinessHttpRoute<P, B, R>, open: suspend CloudBusinessCall.(P, B) -> Flow<R>) {
        require(spec.response.event != null && !spec.isWriteWait) {
            "Write-wait route ${spec.id} must be registered with unary()."
        }
        endpoint(spec) { observation ->
            val prepared = withTimeoutOrNull(observation.remaining(spec.wait)) { prepare(spec, observation) }
                ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            val (context, parameters, body) = prepared
            withContext(context.callerContext()) {
                subscriptions.registered(context.user, checkNotNull(context.identity.credential), observation.remaining(spec.wait)) { lease ->
                    writeBusinessStream(
                        spec = spec,
                        observation = observation,
                        subscriptions = subscriptions,
                        lease = lease,
                        timing = timing,
                        parameters = parameters,
                        body = body,
                    ) {
                        if (spec === G.listUserNotificationHooks) context.identity.recheckProcessCredential()
                        observation.measure(BusinessStage.Handler) {
                            database.reviewBusinessAccess(spec, parameters, body)
                            val flow = context.open(parameters, body)
                            if (spec === G.listUserNotificationHooks) context.verifyCredential()
                            flow
                        }
                    }
                }
            }
        }
    }

    /**
     * Registers a typed SSE route served directly by a domain-specific protected writer (such as
     * G168's [writeWorkspaceObservationStream]) while enforcing the full [endpoint],
     * `completeRegistration`, `prepare`, `callerContext`, and `reviewBusinessAccess` pipeline.
     */
    fun <P, B, R> protectedStream(
        spec: BusinessHttpRoute<P, B, R>,
        serve: suspend CloudBusinessCall.(
            parameters: P,
            body: B,
            observation: BusinessObservation,
            subscriptions: CloudBusinessSubscriptions,
            timing: BusinessIoTiming,
        ) -> Unit,
    ) {
        require(spec.response.event != null && !spec.isWriteWait) {
            "Write-wait route ${spec.id} must be registered with unary()."
        }
        endpoint(spec) { observation ->
            val prepared = withTimeoutOrNull(observation.remaining(spec.wait)) { prepare(spec, observation) }
                ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            val (context, parameters, body) = prepared
            withContext(context.callerContext()) {
                val accessVerified = withTimeoutOrNull(observation.remaining(spec.wait)) {
                    observation.measure(BusinessStage.Handler) {
                        withClientDisconnectCancellation {
                            database.reviewBusinessAccess(spec, parameters, body)
                        }
                    }
                    true
                }
                if (accessVerified == null) {
                    throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
                }
                context.serve(parameters, body, observation, subscriptions, timing)
            }
        }
    }

    private fun endpoint(spec: BusinessHttpRoute<*, *, *>, serve: suspend RoutingCall.(BusinessObservation) -> Unit) {
        check(spec in BusinessRoutes.all) { "Unknown business route: ${spec.id}" }
        endpoint(
            id = spec.id,
            path = spec.relativePath,
            method = HttpMethod.parse(spec.method.name),
            sse = spec.response.event != null,
            requiresCommandNonce = spec.requiresCommandNonce,
            writeWait = spec.isWriteWait,
            commandRoute = spec.requiresCommandNonce || spec.recovery == BusinessRecovery.TurnControl,
            serve = serve,
        )
    }

    private fun endpoint(
        id: String,
        path: String,
        method: HttpMethod,
        sse: Boolean,
        requiresCommandNonce: Boolean,
        preserveBinaryPreflightRejection: Boolean = false,
        requestClass: HttpRequestClass = HttpRequestClass.Business,
        writeWait: Boolean = false,
        commandRoute: Boolean = requiresCommandNonce,
        serve: suspend RoutingCall.(BusinessObservation) -> Unit,
    ) {
        check(registered.add(id)) { "Duplicate business route: $id" }
        root.route(path, method) {
            markHttpRequestClass(requestClass)
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            handle {
                val requestId = call.callId ?: UUID.randomUUID().toString().also { call.response.header(HttpHeaders.XRequestId, it) }
                call.response.header(HttpHeaders.CacheControl, BusinessCacheControl)
                val observation = BusinessObservation(
                    id, BusinessHttpPrefix + path, requestId, call.request.httpMethod.value, sse, requiresCommandNonce, observe,
                    preserveBinaryPreflightRejection, writeWait, commandRoute,
                )
                call.trackBusinessDisconnect()
                try {
                    completeRegistration
                    observation.inContext { call.serve(observation) }
                } catch (failure: CancellationException) {
                    if (observation.isWriteInterrupted(call, failure)) observation.finishInterrupted(call)
                    else observation.finish(BusinessOutcome.Cancelled, call.response.status()?.value)
                    throw failure
                } catch (interrupted: BusinessRequestReadInterrupted) {
                    val cause = interrupted.cause ?: interrupted
                    observation.recordReadInterruption(cause)
                    runCatching { call.abortBusinessTransport(cause) }.onFailure {
                        businessFailureLogger.debug(it.forDiagnosticLog()) {
                            "$id could not abort the request transport (requestId=$requestId)"
                        }
                    }
                    observation.finish(BusinessOutcome.Cancelled, status = null)
                    throw CancellationException("Client disconnected", cause)
                } catch (failure: Exception) {
                    if (observation.isWriteInterrupted(call, failure)) {
                        observation.finishInterrupted(call)
                        return@handle
                    }
                    val error = observation.classifyBusinessFailure(failure)
                    try {
                        if (!call.response.isCommitted && !call.peerClosed()) {
                            val payload = BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray()
                            observation.respond(call, payload.size.toLong()) {
                                call.respondBytes(
                                    payload, ContentType.Application.Json, HttpStatusCode.fromValue(error.code.status),
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        observation.isWriteInterrupted(call, cancelled)
                        throw cancelled
                    } catch (writeFailure: Exception) {
                        if (!observation.isWriteInterrupted(call, writeFailure)) {
                            businessFailureLogger.error(writeFailure.forDiagnosticLog()) {
                                "$id could not write business error response (requestId=$requestId)"
                            }
                            runCatching { call.abortBusinessTransport(writeFailure) }.onFailure {
                                businessFailureLogger.debug(it.forDiagnosticLog()) {
                                    "$id could not abort the response transport (requestId=$requestId)"
                                }
                            }
                        }
                    } finally {
                        observation.finishFailure(failure, error, call.response.status()?.value ?: error.code.status)
                    }
                } finally {
                    if (observation.isWriteInterrupted(call)) observation.finishInterrupted(call)
                    else observation.finish(observation.responseOutcome(), call.response.status()?.value)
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
        operatorOnly: Boolean = false,
    ): Triple<CloudBusinessCall, P, B> {
        val identity = prepareIdentity(observation)
        if (operatorOnly && identity.caller != BusinessCaller.OperatorBearer && identity.caller != BusinessCaller.OperatorCookie) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if (spec.requiresExpectedSubject) {
            val expected = request.headers.getAll(SubjectHeader)?.singleOrNull()
            if (expected != encodeExpectedSubject(backendInstanceId, identity.user.userId, identity.user.tenantId)) {
                rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            }
        }
        val parameters = decodeRequest {
            spec.url.decode(pathParameters.toMap(), request.queryParameters.toMap())
        }
        val body = readBody(spec)
        if (body is BusinessRequests.FrontendError &&
            body.message?.let { BusinessUtf8.byteCount(it) > BusinessFrontendErrorMaxTextBytes.toUInt() } == true
        ) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Frontend error message exceeds $BusinessFrontendErrorMaxTextBytes bytes.")
        return Triple(CloudBusinessCall(observation, identity, this, spec), parameters, body)
    }
}

private inline fun <T> decodeRequest(block: () -> T): T = try {
    block()
} catch (failure: IllegalArgumentException) {
    rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Request validation failed.", failure)
}

private inline fun <T> RoutingCall.readRequestTransport(block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    if (failure.isClosedBusinessTransport() || isDisconnectedRead(failure)) {
        throw BusinessRequestReadInterrupted(failure)
    }
    throw failure
}

internal suspend fun <B> RoutingCall.readBody(spec: BusinessHttpRoute<*, B, *>): B {
    val serializer = spec.requestSerializer
    val requestBytes = spec.requestBytes
    val length = request.headers.getAll(HttpHeaders.ContentLength)?.let {
        it.singleOrNull()?.toLongOrNull()?.takeIf { value -> value >= 0 }
            ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected one non-negative Content-Length header.")
    }
    if (serializer == null) {
        if ((length ?: 0) > 0) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "This operation does not accept a request body.")
        }
        val probeChannel = readRequestTransport { receiveChannel() }
        val probed = readRequestTransport { probeChannel.readAvailable(ByteArray(1), 0, 1) }
        if (probed != -1) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "This operation does not accept a request body.")
        }
        probeChannel.closedCause?.let { cause ->
            if (cause is CancellationException) throw cause
            if (cause.isClosedBusinessTransport() || isDisconnectedRead(cause)) {
                throw BusinessRequestReadInterrupted(cause)
            }
            throw cause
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

    val channel = readRequestTransport { receiveChannel() }
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = readRequestTransport {
            channel.readAvailable(buffer, 0, minOf(buffer.size, requestBytes - output.size() + 1))
        }
        if (read == -1) {
            channel.closedCause?.let { cause ->
                if (cause is CancellationException) throw cause
                if (cause.isClosedBusinessTransport() || isDisconnectedRead(cause)) {
                    throw BusinessRequestReadInterrupted(cause)
                }
                throw cause
            }
            if (length != null && output.size().toLong() < length) {
                throw BusinessRequestReadInterrupted(
                    ClosedByteChannelException(
                        EOFException("Truncated request body: expected $length bytes, got ${output.size()}"),
                    ),
                )
            }
            break
        }
        if (read > requestBytes - output.size()) rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "Request body exceeds $requestBytes bytes.")
        output.write(buffer, 0, read)
    }
    val rawBytes = output.size()
    val decoded = decodeRequest { BusinessJson.decode(serializer, output.toByteArray()) }
    if (!spec.acceptsRequestBytes(decoded, rawBytes.toUInt())) {
        val actualLimit = spec.requestBytesFor(decoded)
        val message = if (rawBytes > actualLimit) {
            "Request body exceeds $actualLimit bytes."
        } else {
            "Hook content exceeds the size limit."
        }
        rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, message)
    }
    return decoded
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
        try {
            channel.writeBusinessBytes(payload)
        } catch (failure: Exception) {
            onWriteComplete(writeStart.elapsedNow().inWholeMilliseconds, failure)
            channel.cancel(failure)
            runCatching { abort(failure) }.onFailure { if (it !== failure) failure.addSuppressed(it) }
            throw failure
        }
        onWriteComplete(writeStart.elapsedNow().inWholeMilliseconds, null)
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

internal enum class BusinessStage { Auth, RequestRead, Admission, Handler, Daemon, FirstSse, SseTerminalWrite, ResponseWrite, End }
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
    val effect: BusinessEffect? = null,
    val readFailure: String? = null,
    val subscriptionEnd: BusinessSubscriptionEnd? = null,
)

internal fun isStaleStreamingCursor(operation: String, code: BusinessErrorCode?): Boolean =
    operation == StatelessAgentRoutes.streamingContent.id && code == BusinessErrorCode.STREAM_NOT_CURRENT

internal fun BusinessObservationEvent.isExpectedStaleCursor(): Boolean =
    sse && stage == BusinessStage.End && outcome == BusinessOutcome.Error &&
        (status == 409 || status == 200) && isStaleStreamingCursor(operation, code)

private val businessLogger = KotlinLogging.logger {}

private fun formatBusinessObservation(event: BusinessObservationEvent, slow: Boolean): String =
    "business operation=${event.operation} route=${event.route} requestId=${event.requestId} " +
        "stage=${event.stage} outcome=${event.outcome} elapsedMs=${event.elapsedMs} status=${event.status} code=${event.code}" +
        (event.sseLimit?.let { " sseLimit=$it" } ?: "") +
        (event.effect?.let { " effect=${it.wireName()}" } ?: "") +
        (event.subscriptionEnd?.takeIf { event.stage == BusinessStage.End }?.let { " subscriptionEnd=${it.name}" } ?: "") +
        when {
            event.stage == BusinessStage.RequestRead -> " readFailure=${event.readFailure}"
            event.stage == BusinessStage.ResponseWrite -> " writeFailure=${event.writeFailure}"
            event.stage == BusinessStage.End && event.proto != null &&
                (event.outcome != BusinessOutcome.Ok || slow) ->
                " proto=${event.proto} enc=${event.enc ?: "identity"} " +
                    "responseBytes=${event.responseBytes ?: 0} writeToMs=${event.writeToMs ?: 0} " +
                    "respondMs=${event.respondMs ?: 0} writeFailure=${event.writeFailure ?: "none"}"
            else -> ""
        }

private fun BusinessEffect.wireName(): String =
    if (this == BusinessEffect.NotApplied) "not_applied" else name.lowercase()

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
        BusinessStage.RequestRead,
        BusinessStage.ResponseWrite -> businessLogger.info { formatBusinessObservation(event, slow) }
        BusinessStage.End -> when {
            event.outcome != BusinessOutcome.Ok &&
                event.outcome != BusinessOutcome.Eof &&
                event.outcome != BusinessOutcome.Cancelled &&
                !event.isExpectedStaleCursor() ->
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
    private val writeWait: Boolean = false,
    private val commandRoute: Boolean = requiresCommandNonce,
) {
    val start: TimeMark = TimeSource.Monotonic.markNow()
    private var terminal = false
    private var admitted = false
    private var firstFrameObserved = false
    private var proto: String? = null
    private var encoding = "identity"
    private var responseByteCount: Long? = null
    private var writeDurationMs: Long? = null
    private var responseDurationMs: Long? = null
    private val writerFailure = AtomicReference<Throwable?>(null)
    private val readInterrupted = AtomicReference<Throwable?>(null)
    private val writeInterrupted = AtomicReference<Throwable?>(null)
    private var successfulResponseStatus: Int? = null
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
        if (failure.isClosedBusinessTransport()) {
            recordWriteInterruption(failure)
        } else if (writerFailure.compareAndSet(null, failure)) {
            businessFailureLogger.debug(failure.forDiagnosticLog()) { "$operation response write failed (requestId=$requestId)" }
        }
    }

    fun recordReadInterruption(failure: Throwable) {
        if (readInterrupted.compareAndSet(null, failure)) {
            record(BusinessStage.RequestRead, BusinessOutcome.Cancelled, start, readFailure = failure)
        }
    }

    private fun recordWriteInterruption(failure: Throwable) {
        if (writeInterrupted.compareAndSet(null, failure)) {
            record(BusinessStage.ResponseWrite, BusinessOutcome.Cancelled, start, writeFailure = failure)
        }
    }

    fun observeTransport(call: RoutingCall, streamJob: Job? = null) {
        if (!observingJettyWrite) {
            call.observeJettyWriteFailure { failure ->
                observeWriteFailure(failure)
                // Jetty delivers a reset during a pending write to its callback instead of the
                // request failure listener. The SSE producer may already be waiting for an update.
                streamJob?.cancelForClientDisconnect()
            }
            observingJettyWrite = true
        }
    }

    suspend fun respond(
        call: RoutingCall,
        bytes: Long?,
        successfulStatus: Int? = null,
        writeOnly: Boolean = true,
        send: suspend () -> Unit,
    ) {
        observeTransport(call)
        successfulResponseStatus = successfulStatus
        responseByteCount = bytes
        val begin = TimeSource.Monotonic.markNow()
        try {
            send()
        } catch (failure: Exception) {
            if (writeOnly && (failure.isClosedBusinessTransport() || call.isDisconnectedWrite(failure))) {
                recordWriteInterruption(failure)
                if (failure !is CancellationException) throw BusinessResponseInterrupted(failure)
            } else if (writeOnly && failure !is CancellationException) {
                observeWriteFailure(failure)
            }
            throw failure
        } finally {
            responseDurationMs = begin.elapsedNow().inWholeMilliseconds
            encoding = call.businessResponseEncoding()
        }
    }

    fun isWriteInterrupted(call: RoutingCall, failure: Exception? = null): Boolean {
        if (!observingJettyWrite) return false
        if (failure == null) return writeInterrupted.get() != null
        val interruption = writeInterrupted.get()
        if (failure.businessFailureCauses().any { it is BusinessResponseInterrupted || it === interruption }) return true
        if (!call.peerClosed()) return false
        // A concurrent business exception must not be replaced by a generic peer-close signal.
        if (failure !is CancellationException &&
            failure.businessFailureCauses().none { it is ChannelWriteException }) return false
        recordWriteInterruption(failure)
        return true
    }

    fun finishInterrupted(call: RoutingCall) {
        finish(
            if (successfulResponseStatus != null) BusinessOutcome.Ok else BusinessOutcome.Cancelled,
            call.response.status()?.value,
        )
    }

    fun responseOutcome(): BusinessOutcome =
        if (writerFailure.get() != null) BusinessOutcome.Error else BusinessOutcome.Ok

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

    fun finish(
        outcome: BusinessOutcome,
        status: Int?,
        code: BusinessErrorCode? = null,
        sseLimit: BusinessSseLimitReason? = null,
        effect: BusinessEffect? = null,
        subscriptionEnd: BusinessSubscriptionEnd? = null,
    ) {
        if (!terminal) {
            terminal = true
            record(BusinessStage.End, outcome, start, status, code, sseLimit, effect, subscriptionEnd = subscriptionEnd)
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
            error.effect,
            (failure as? BusinessSubscriptionStopped)?.reason,
        )
    }

    fun finishStaleCursor(call: RoutingCall, failure: Exception, staleError: BusinessError, writeFailure: Exception?) {
        // Jetty can report a write fault and cancel the producer even if writeFrame returned normally.
        val writer = writerFailure.get()
        fun Throwable.isWriteFault(): Boolean =
            this !is CancellationException && !isClosedBusinessTransport() &&
                !(this is Exception && isWriteInterrupted(call, this))

        val fault = writeFailure?.takeIf { it.isWriteFault() } ?: writer?.takeIf { it.isWriteFault() }
        when {
            fault is BusinessSlowWriter ->
                finish(BusinessOutcome.SlowWriter, 200, BusinessErrorCode.DEADLINE_EXCEEDED, BusinessSseLimitReason.SlowWriter)
            fault != null -> error(fault as? Exception ?: Exception(fault), 200)
            writeFailure != null || writer != null || isWriteInterrupted(call) || call.peerClosed() ->
                finish(BusinessOutcome.Cancelled, 200)
            else -> finishFailure(failure, staleError, 200)
        }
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

    fun classifyBusinessFailure(original: Exception): BusinessError {
        val failure = original.normalizeRejection()
        val provedPreflightRejection = preserveBinaryPreflightRejection &&
            failure is BusinessRejected && failure.effect == BusinessEffect.NotApplied &&
            failure.code in setOf(
                BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED,
                BusinessErrorCode.FORBIDDEN, BusinessErrorCode.UPGRADE_REQUIRED,
            )
        return classifyBusinessException(
            failure = failure,
            requestId = requestId,
            unconfirmedCommand = requiresCommandNonce && !admitted && !provedPreflightRejection,
            writeWait = writeWait,
            commandRoute = commandRoute,
        )
    }

    private fun record(
        stage: BusinessStage, outcome: BusinessOutcome, since: TimeMark,
        status: Int? = null, code: BusinessErrorCode? = null, sseLimit: BusinessSseLimitReason? = null,
        effect: BusinessEffect? = null,
        readFailure: Throwable? = null,
        writeFailure: Throwable? = null,
        subscriptionEnd: BusinessSubscriptionEnd? = null,
    ) {
        if (serverSpan?.isRecording == true) {
            val attributes = io.opentelemetry.api.common.Attributes.builder()
                .put("kodex.stage", stage.name.lowercase())
                .put("kodex.outcome", outcome.name.lowercase())
            status?.let { attributes.put("http.response.status_code", it.toLong()) }
            code?.let { attributes.put("error.code", it.name.lowercase()) }
            effect?.let { attributes.put("kodex.effect", it.wireName()) }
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
                writeFailure = (writeFailure ?: if (stage == BusinessStage.End) {
                    writeInterrupted.get() ?: writerFailure.get()
                } else null)?.businessDiagnostic()?.singleLineDiagnostic(),
                effect = effect,
                readFailure = readFailure?.businessDiagnostic()?.singleLineDiagnostic(),
                subscriptionEnd = if (stage == BusinessStage.End) subscriptionEnd else null,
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

private val ReservedBusinessErrorDetailKeys = setOf("message", "cause", "limit", "phase", "type", "reason", "field")

/**
 * Carries structured safe rejection metadata through existing [BusinessRejected] boundaries
 * (including `agentUnary`) without expanding `:rpc-protocol` or leaking raw input values.
 */
internal class BusinessStructuredDetailsCause(
    val rejectionDetail: BusinessRejectionDetail? = null,
    val phase: String? = null,
    val knownIds: Map<String, String> = emptyMap(),
    cause: Throwable? = null,
) : Exception(null, cause) {
    init {
        require(phase == null || phase.isNotBlank()) { "Structured rejection phase must not be blank." }
        require(rejectionDetail == null || (phase == null && knownIds.isEmpty())) {
            "Structured rejection detail cannot mix top-level phase/knownIds with BusinessRejectionDetail."
        }
        knownIds.forEach { (key, value) ->
            require(key.isNotBlank() && key !in ReservedBusinessErrorDetailKeys) {
                "Invalid structured rejection detail key: $key"
            }
            require(value.isNotBlank()) { "Structured rejection detail value for '$key' must not be blank." }
        }
    }
}

internal fun rejectBusinessDetail(detail: BusinessRejectionDetail, cause: Throwable? = null): Nothing =
    throw BusinessRejected(
        code = detail.errorCode,
        effect = BusinessEffect.NotApplied,
        cause = BusinessStructuredDetailsCause(rejectionDetail = detail, cause = cause),
    )

internal fun rejectBusinessInput(
    reason: BusinessInputRejectionReason,
    field: String? = null,
    phase: String? = null,
    cause: Throwable? = null,
): Nothing = rejectBusinessDetail(BusinessRejectionDetail.Input(reason, field, phase), cause)

internal fun rejectBusinessTarget(
    reason: BusinessTargetRejectionReason,
    phase: String? = null,
    cause: Throwable? = null,
): Nothing = rejectBusinessDetail(BusinessRejectionDetail.Target(reason, phase), cause)

internal fun rejectBusinessOutcome(
    code: BusinessErrorCode,
    effect: BusinessEffect,
    phase: String? = null,
    knownIds: Map<String, String> = emptyMap(),
    message: String? = null,
    cause: Throwable? = null,
): Nothing {
    require(code != BusinessErrorCode.INPUT_REJECTED && code != BusinessErrorCode.TARGET_REJECTED) {
        "Use rejectBusinessDetail/rejectBusinessInput/rejectBusinessTarget for $code."
    }
    throw BusinessRejected(
        code = code,
        effect = effect,
        message = message,
        cause = BusinessStructuredDetailsCause(phase = phase, knownIds = knownIds, cause = cause),
    )
}

internal fun classifyBusinessException(
    failure: Exception,
    requestId: String,
    unconfirmedCommand: Boolean = false,
    writeWait: Boolean = false,
    commandRoute: Boolean = unconfirmedCommand || writeWait,
): BusinessError {
    if (failure is StorageHandoff) {
        val effect = if (unconfirmedCommand || commandRoute || writeWait) BusinessEffect.Unknown else null
        return BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect)
    }
    val rejection = if (failure is IllegalArgumentException) failure.cause as? GlobalOperationRejected else null
    val (code, domainEffect) = when (failure) {
        is BackendStopping -> BusinessErrorCode.UNAVAILABLE to
            if (failure.operationNotStarted) BusinessEffect.NotApplied else BusinessEffect.Unknown
        is BusinessRejected -> failure.code to failure.effect
        is BusinessSubscriptionStopped -> failure.reason.code to
            if (failure.reason == BusinessSubscriptionEnd.UpgradeRequired && (commandRoute || writeWait)) {
                BusinessEffect.Unknown
            } else if (writeWait) {
                BusinessEffect.Unknown
            } else {
                null
            }
        is PostgresFailure -> BusinessErrorCode.UNAVAILABLE to if (writeWait) BusinessEffect.Unknown else null
        is AskUserUnavailable -> BusinessErrorCode.ASK_UNAVAILABLE to
            if (writeWait) BusinessEffect.Unknown else BusinessEffect.NotApplied
        is AskUserAlreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        is DynamicEventException -> if (failure.code == DynamicEventErrorCode.GenerationExhausted) {
            BusinessErrorCode.GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        } else {
            BusinessErrorCode.INTERNAL to if (writeWait) BusinessEffect.Unknown else null
        }
        else -> (rejection?.code ?: BusinessErrorCode.INTERNAL) to
            (rejection?.effect ?: if (writeWait) BusinessEffect.Unknown else null)
    }
    val deterministicRejection = code == BusinessErrorCode.INPUT_REJECTED || code == BusinessErrorCode.TARGET_REJECTED
    val effect = when {
        unconfirmedCommand -> BusinessEffect.Unknown
        deterministicRejection && commandRoute && domainEffect != BusinessEffect.NotApplied -> BusinessEffect.Unknown
        else -> domainEffect
    }
    val rejected = failure as? BusinessRejected
    val structured = rejected?.cause as? BusinessStructuredDetailsCause
    val structuredDetail = structured?.rejectionDetail?.takeIf { it.errorCode == code }
    if (structuredDetail != null) {
        val encodedDetail = BusinessJson.decode(
            JsonObject.serializer(),
            BusinessJson.encode(BusinessRejectionDetail.serializer(), structuredDetail),
        )
        return BusinessError(code, requestId, effect, encodedDetail)
    }
    val wireFailure = (rejected?.cause ?: failure) as? BusinessWireException
    val message = (rejected?.details ?: failure.message ?: code.name.lowercase().replace('_', ' '))
        .protectDiagnosticCredentials().boundDiagnostic(512)
    return BusinessError(code, requestId, effect, buildJsonObject {
        wireFailure?.details?.forEach { (key, value) -> put(key, value) }
        // Never use the original message of an exception that may quote input.
        if (wireFailure == null) {
            structured?.phase?.let { put("phase", it.protectDiagnosticCredentials().boundDiagnostic(128)) }
            structured?.knownIds?.forEach { (key, value) ->
                put(key, value.protectDiagnosticCredentials().boundDiagnostic(128))
            }
            put("message", if (rejected == null) failure.businessDiagnostic() else message)
            val diagnosticCause = if (structured != null) structured.cause else failure.cause
            if (rejected != null && diagnosticCause != null) put("cause", diagnosticCause.businessDiagnostic())
        }
        rejected?.sseLimit?.let { put("limit", it.name) }
    })
}
