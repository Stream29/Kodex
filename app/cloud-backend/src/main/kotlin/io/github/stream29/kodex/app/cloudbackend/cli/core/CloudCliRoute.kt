package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.cloudbackend.BusinessSlowWriter
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.RpcProtocolVersionPlugin
import io.github.stream29.kodex.app.cloudbackend.businessDiagnostic
import io.github.stream29.kodex.app.cloudbackend.cancelForClientDisconnect
import io.github.stream29.kodex.app.cloudbackend.forDiagnosticLog
import io.github.stream29.kodex.app.cloudbackend.isClosedBusinessTransport
import io.github.stream29.kodex.app.cloudbackend.isDisconnectedWrite
import io.github.stream29.kodex.app.cloudbackend.observeJettyWriteFailure
import io.github.stream29.kodex.app.cloudbackend.peerClosed
import io.github.stream29.kodex.app.cloudbackend.trackBusinessDisconnect
import io.github.stream29.kodex.app.cloudbackend.translateAuthRejection
import io.github.stream29.kodex.app.cloudbackend.withClientDisconnectCancellation
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.terminal.TerminalCallerVerifier
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliOperationProtocol
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.cli.server.core.CliContext
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.cli.server.core.CliResult
import io.github.stream29.kodex.cli.server.core.cliBusinessFailure
import io.github.stream29.kodex.cli.server.core.cliOperationBusinessFailure
import io.github.stream29.kodex.cli.server.core.cliOperationFailure
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

private val cliRouteLogger = KotlinLogging.logger {}
private val CliSseKeepaliveBytes: ByteArray = BusinessSseKeepalive.encodeToByteArray()

private class CliSseProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

private const val CliPostgresConnectionUnavailableMessage =
    "Storage connection failed before a response was sent. " +
        "Read-only queries returned no result; if this command may have side effects, " +
        "its outcome is unconfirmed—inspect the original receipt and current state with read-only commands " +
        "rather than re-sending directly."

private val CliWriteDisconnectObserverKey = AttributeKey<CliWriteDisconnectObserver>("CliWriteDisconnectObserver")

private class CliWriteDisconnectObserver(
    private val call: RoutingCall,
) {
    private val installed = AtomicBoolean(false)
    private val writeDisconnect = AtomicReference<Throwable?>(null)
    private val activeWriter = AtomicReference<Job?>(null)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        call.observeJettyWriteFailure { failure ->
            if (failure.isClosedBusinessTransport() || call.isDisconnectedWrite(failure)) {
                writeDisconnect.compareAndSet(null, failure)
                activeWriter.get()?.cancelForClientDisconnect()
            }
        }
    }

    fun isWriteDisconnect(failure: Throwable): Boolean =
        failure.isClosedBusinessTransport() ||
            call.isDisconnectedWrite(failure) ||
            writeDisconnect.get() != null

    private fun throwIfDisconnected() {
        writeDisconnect.get()?.let { throw CancellationException("Client disconnected", it) }
        if (call.peerClosed()) throw CancellationException("Client disconnected")
    }

    suspend fun <T> withActiveWriter(block: suspend () -> T): T = coroutineScope {
        install()
        throwIfDisconnected()
        val writer = coroutineContext.job
        val previous = activeWriter.getAndSet(writer)
        try {
            throwIfDisconnected()
            block()
        } finally {
            activeWriter.compareAndSet(writer, previous)
        }
    }
}

private fun RoutingCall.cliWriteDisconnectObserver(): CliWriteDisconnectObserver =
    attributes.computeIfAbsent(CliWriteDisconnectObserverKey) { CliWriteDisconnectObserver(this) }

/** Admission covers command execution too: a ticket may already exist before the first frame. */
internal class CliDrain(
    private val drainTimeout: Duration = BusinessSseWriteTimeout,
) {
    private val stop = CompletableDeferred<Unit>()
    val draining: Deferred<Unit> get() = stop
    private val active = mutableSetOf<Job>()

    fun activeCount(): Int = synchronized(active) { active.size }

    suspend fun serve(call: RoutingCall, block: suspend () -> Unit) = coroutineScope {
        val request = coroutineContext.job
        if (!synchronized(active) { !stop.isCompleted && active.add(request) }) {
            return@coroutineScope call.respondCliText(cliBusinessFailure(BusinessErrorCode.UNAVAILABLE))
        }
        try {
            block()
        } finally {
            synchronized(active) { active.remove(request) }
        }
    }

    suspend fun drain() {
        stop.complete(Unit)
        val pending = synchronized(active) { active.toList() }
        if (withTimeoutOrNull(drainTimeout) { pending.joinAll() } == null) {
            cliRouteLogger.warn { "CLI drain timed out; cancelling unfinished requests." }
            pending.forEach { it.cancel() }
            pending.joinAll()
        }
    }
}

internal fun Route.installCloudCliRoute(
    authentication: CloudBusinessAuthentication,
    engine: CliEngine,
    protocolVersion: String,
    drain: CliDrain = CliDrain(),
) = installCloudCliRoute(
    authentication = authentication,
    protocolVersion = protocolVersion,
    drain = drain,
    execute = engine::execute,
)

internal fun Route.installCloudCliRoute(
    authentication: CloudBusinessAuthentication,
    protocolVersion: String,
    drain: CliDrain = CliDrain(),
    sseWriteTimeout: Duration = BusinessSseWriteTimeout,
    sseKeepaliveInterval: Duration = BusinessSseKeepaliveInterval,
    execute: suspend (CliContext) -> CliResult,
) {
    post(CliWireProtocol.Path) {
        if (call.isHandled) return@post
        call.trackBusinessDisconnect()
        call.cliWriteDisconnectObserver().install()
        val result = try {
            val identity = authentication.authenticateCli(call)
            if (!call.request.contentType().withoutParameters().match(ContentType.Application.Json)) {
                CliResult.Text("Expected application/json.\n", exitCode = 1, status = HttpStatusCode.UnsupportedMediaType)
            } else {
                val body = call.readCliRequestBody()
                val request = try {
                    CliWireProtocol.decodeRequest(body)
                } catch (_: IllegalArgumentException) {
                    rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                } catch (_: CharacterCodingException) {
                    rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                }
                val headers = call.request.headers
                if (!translateAuthRejection { identity.credential.verify() }) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                val classifyFailure: (Throwable) -> BusinessRejected? = { failure ->
                    if (failure is PostgresFailure && failure.kind == PostgresErrorKind.ConnectionException) {
                        cliRouteLogger.warn(failure.forDiagnosticLog()) {
                            "Storage connection failure on /api/cli (requestId=${call.callId ?: "none"})."
                        }
                        BusinessRejected(
                            code = BusinessErrorCode.UNAVAILABLE,
                            effect = BusinessEffect.Unknown,
                            message = CliPostgresConnectionUnavailableMessage,
                            cause = failure,
                        )
                    } else {
                        null
                    }
                }
                val context = when (identity) {
                    is CallerIdentity.AgentCli -> CliContext(
                        identity = identity,
                        request = request,
                        describe = Throwable::businessDiagnostic,
                        forLog = Throwable::forDiagnosticLog,
                        classifyFailure = classifyFailure,
                    )
                    is CallerIdentity.OperatorBearer -> CliContext(
                        identity = identity,
                        request = request,
                        agentHeader = headers.getAll(CliWireProtocol.AgentIdHeader)?.singleOrNull(),
                        invocationHeader = headers.getAll(CliWireProtocol.InvocationIdHeader)?.singleOrNull(),
                        describe = Throwable::businessDiagnostic,
                        forLog = Throwable::forDiagnosticLog,
                        classifyFailure = classifyFailure,
                    )
                }
                return@post drain.serve(call) {
                    val verifyCaller = TerminalCallerVerifier {
                        if (!translateAuthRejection { identity.credential.verify() }) {
                            rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                        }
                    }
                    val principal = userContextElement(identity.user)
                    val verifyAgent = AgentCallerVerifier { withContext(principal) { verifyCaller.verify() } }
                    withContext(principal + originalAgentCallerElement(identity.user) + verifyCaller + verifyAgent) {
                        try {
                            call.executeCli(context, execute, drain.draining, sseWriteTimeout, sseKeepaliveInterval)
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            if (call.response.isCommitted) throw failure
                            call.respondCliText(call.translatePreStreamCliFailure(failure))
                        }
                    }
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (call.response.isCommitted) throw failure
            call.translatePreStreamCliFailure(failure)
        }
        call.respondCliText(result)
    }.apply {
        install(RpcProtocolVersionPlugin) {
            this.protocolVersion = protocolVersion
            requireHeader = true
        }
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
    }
}

private suspend fun RoutingCall.readCliRequestBody(): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    try {
        val channel = receiveChannel()
        while (true) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > CliWireProtocol.MaxRequestBytes - bytes.size()) {
                rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
            }
            bytes.write(buffer, 0, count)
        }
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: BusinessRejected) {
        throw failure
    } catch (failure: Exception) {
        if (failure.isClosedBusinessTransport() || peerClosed()) {
            throw CancellationException("Client disconnected", failure)
        }
        throw failure
    }
    return bytes.toByteArray()
}

private fun RoutingCall.translatePreStreamCliFailure(failure: Exception): CliResult.Text = when {
    failure is BusinessRejected -> cliBusinessFailure(failure, describe = Throwable::businessDiagnostic)
    failure is PostgresFailure && failure.kind == PostgresErrorKind.ConnectionException -> {
        cliRouteLogger.warn(failure.forDiagnosticLog()) {
            "Storage connection failure on /api/cli (requestId=${callId ?: "none"})."
        }
        cliBusinessFailure(
            BusinessRejected(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = BusinessEffect.Unknown,
                message = CliPostgresConnectionUnavailableMessage,
                cause = failure,
            ),
            describe = Throwable::businessDiagnostic,
        )
    }
    else -> {
        // Do not echo request bodies, authentication material or upstream exception strings.
        cliRouteLogger.error(failure.forDiagnosticLog()) {
            "Unhandled /api/cli failure (requestId=${callId ?: "none"})."
        }
        cliBusinessFailure(BusinessErrorCode.INTERNAL)
    }
}

private fun CliResumeCursor.expectedResultKind(): CliResultKind = when (this) {
    is CliResumeCursor.OAuthAttempt -> CliResultKind.Operation
    is CliResumeCursor.TerminalFollow -> CliResultKind.Raw
}

private fun String.sanitizeProtocolReason(): String =
    protectDiagnosticCredentials().singleLineDiagnostic().boundDiagnostic(256)

private fun validateOperationHttpResponse(result: CliResult.Text, requestId: String?): Pair<CliResult.Text, ByteArray> {
    val failureReason = try {
        val bytes = result.body.encodeToByteArray(throwOnInvalidSequence = true)
        if ((result.exitCode != 0 || result.status.value !in 200..299) &&
            bytes.size > CliOperationProtocol.MaxFailureBodyBytes
        ) {
            "failure response body exceeds ${CliOperationProtocol.MaxFailureBodyBytes} bytes (${bytes.size})"
        } else {
            CliOperationEnvelope.validateHttpReceipt(result.status.value, result.exitCode, result.body)
            return result to bytes
        }
    } catch (failure: SerializationException) {
        failure.message ?: "invalid operation envelope"
    } catch (failure: IllegalArgumentException) {
        failure.message ?: "invalid operation envelope"
    } catch (_: CharacterCodingException) {
        "invalid UTF-8 sequence in operation response"
    }
    cliRouteLogger.error {
        "Invalid CLI operation HTTP response rejected (requestId=${requestId ?: "none"}, status=${result.status.value}, exitCode=${result.exitCode}): ${failureReason.sanitizeProtocolReason()}"
    }
    val fallback = cliOperationFailure(
        code = "internal",
        message = "Operation produced an invalid response receipt; its outcome is unconfirmed.",
        phase = "encode_response",
        outcome = CliOperationOutcome.Unknown,
        status = HttpStatusCode.InternalServerError,
    )
    return fallback to fallback.body.encodeToByteArray(throwOnInvalidSequence = true)
}

private fun validateResumeTextResult(
    result: CliResult.Text,
    resumeCursor: CliResumeCursor?,
    requestId: String?,
): CliResult.Text = when (resumeCursor) {
    is CliResumeCursor.TerminalFollow -> if (result.resultKind != CliResultKind.Raw) {
        cliRouteLogger.error {
            "CLI resume protocol mismatch (requestId=${requestId ?: "none"}, cursor=terminal_follow, resultKind=${result.resultKind.wireName})."
        }
        cliBusinessFailure(BusinessErrorCode.INTERNAL)
    } else {
        result
    }
    is CliResumeCursor.OAuthAttempt -> if (result.resultKind == CliResultKind.Raw && result.exitCode == 0) {
        cliRouteLogger.error {
            "CLI resume protocol mismatch (requestId=${requestId ?: "none"}, cursor=oauth_attempt, resultKind=raw, exitCode=0)."
        }
        cliOperationFailure(
            code = "internal",
            message = "Resume returned an unexpected non-operation result; its outcome is unconfirmed.",
            phase = "oauth_resume",
            outcome = CliOperationOutcome.Unknown,
            status = HttpStatusCode.InternalServerError,
        )
    } else {
        result
    }
    null -> result
}

private fun validateSseFrame(
    frame: CliStreamFrame,
    resultKind: CliResultKind,
    activeCursor: CliResumeCursor?,
): CliResumeCursor? = when (resultKind) {
    CliResultKind.Operation -> when (frame) {
        is CliStreamFrame.Stdout ->
            throw CliSseProtocolException("stdout frame is forbidden in an operation stream")
        is CliStreamFrame.TerminalOutput ->
            throw CliSseProtocolException("terminal_output frame is forbidden in an operation stream")
        is CliStreamFrame.Exit ->
            throw CliSseProtocolException("exit frame is forbidden in an operation stream")
        is CliStreamFrame.Stderr -> activeCursor
        is CliStreamFrame.Cursor -> {
            if (frame.cursor !is CliResumeCursor.OAuthAttempt) {
                throw CliSseProtocolException("unexpected cursor kind in an operation stream")
            }
            if (activeCursor != null && frame.cursor != activeCursor) {
                throw CliSseProtocolException("conflicting cursor in an operation stream")
            }
            frame.cursor
        }
        is CliStreamFrame.TerminalResult -> {
            if (frame.resultKind != CliResultKind.Operation) {
                throw CliSseProtocolException("unexpected result_kind '${frame.resultKind.wireName}' in an operation stream")
            }
            CliOperationEnvelope.validateOperationTerminalResult(frame.exitCode, frame.stdout, frame.stderr)
            activeCursor
        }
    }
    CliResultKind.Raw -> when (frame) {
        is CliStreamFrame.Cursor -> {
            if (frame.cursor !is CliResumeCursor.TerminalFollow) {
                throw CliSseProtocolException("unexpected cursor kind in a raw stream")
            }
            if (activeCursor != null && frame.cursor != activeCursor) {
                throw CliSseProtocolException("conflicting cursor in a raw stream")
            }
            frame.cursor
        }
        is CliStreamFrame.TerminalResult -> {
            if (frame.resultKind != CliResultKind.Raw) {
                throw CliSseProtocolException("unexpected result_kind '${frame.resultKind.wireName}' in a raw stream")
            }
            activeCursor
        }
        is CliStreamFrame.Stdout,
        is CliStreamFrame.Stderr,
        is CliStreamFrame.TerminalOutput,
        is CliStreamFrame.Exit,
        -> activeCursor
    }
}

private fun encodeValidatedSseFrame(frame: CliStreamFrame): ByteArray {
    val encoded = CliWireProtocol.encodeSseFrame(frame)
    val bytes = try {
        encoded.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (failure: CharacterCodingException) {
        throw CliSseProtocolException("SSE frame contains an invalid UTF-8 sequence", failure)
    }
    if (bytes.size > CliWireProtocol.MaxSseFrameBytes) {
        throw CliSseProtocolException("SSE frame exceeds ${CliWireProtocol.MaxSseFrameBytes} bytes (${bytes.size})")
    }
    return bytes
}

private suspend fun RoutingCall.respondCliText(result: CliResult.Text) {
    val observer = cliWriteDisconnectObserver()
    try {
        observer.withActiveWriter {
            if (result.resultKind == CliResultKind.Operation) {
                val (effective, bodyBytes) = validateOperationHttpResponse(result, callId)
                response.header(HttpHeaders.CacheControl, "no-store")
                response.header(CliOperationProtocol.ResultKindHeader, effective.resultKind.wireName)
                response.header(CliWireProtocol.ExitCodeHeader, effective.exitCode.toString())
                respondBytes(bodyBytes, ContentType.parse(effective.resultKind.httpContentType), effective.status)
            } else {
                response.header(HttpHeaders.CacheControl, "no-store")
                response.header(CliOperationProtocol.ResultKindHeader, result.resultKind.wireName)
                response.header(CliWireProtocol.ExitCodeHeader, result.exitCode.toString())
                respondText(result.body, ContentType.parse(result.resultKind.httpContentType), result.status)
            }
        }
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        if (observer.isWriteDisconnect(failure)) {
            throw CancellationException("Client disconnected", failure)
        }
        throw failure
    }
}

private suspend fun RoutingCall.executeCli(
    context: CliContext,
    execute: suspend (CliContext) -> CliResult,
    draining: Deferred<Unit>,
    sseWriteTimeout: Duration,
    sseKeepaliveInterval: Duration,
) {
    val observer = cliWriteDisconnectObserver()
    val resumeCursor = (context.request as? CliInvocation.Resume)?.cursor
    var pending: CliResult.Stream? = null
    var terminal = false
    try {
        withClientDisconnectCancellation {
            when (val result = execute(context)) {
                is CliResult.Text -> {
                    val effective = if (context.requiresAgentDeliveryCheck) {
                        try {
                            checkNotNull(currentCoroutineContext()[AgentCallerVerifier]).verify()
                            result
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            // The handler may already have committed. Suppress the entire result,
                            // including diagnostics, without promising that replay is safe.
                            val withheld = BusinessRejected(
                                code = (failure as? BusinessRejected)?.code ?: BusinessErrorCode.UNAVAILABLE,
                                effect = BusinessEffect.Unknown,
                                message = "Result withheld. Any write outcome is unconfirmed; check before retrying.",
                            )
                            if (result.resultKind == CliResultKind.Operation) {
                                cliOperationBusinessFailure(
                                    withheld,
                                    phase = "delivery_check",
                                    describe = Throwable::businessDiagnostic,
                                    outcome = CliOperationOutcome.Unknown,
                                )
                            } else {
                                cliBusinessFailure(withheld, describe = Throwable::businessDiagnostic)
                            }
                        }
                    } else {
                        result
                    }
                    respondCliText(validateResumeTextResult(effective, resumeCursor, callId))
                }
                is CliResult.Stream -> {
                    pending = result
                    if (resumeCursor != null && result.resultKind != resumeCursor.expectedResultKind()) {
                        cliRouteLogger.error {
                            "CLI resume stream protocol mismatch (requestId=${callId ?: "none"}, expected=${resumeCursor.expectedResultKind().wireName}, actual=${result.resultKind.wireName})."
                        }
                        respondCliText(
                            if (resumeCursor.expectedResultKind() == CliResultKind.Operation) {
                                cliOperationFailure(
                                    code = "internal",
                                    message = "Resume returned an unexpected stream kind; its outcome is unconfirmed.",
                                    phase = "resume",
                                    outcome = CliOperationOutcome.Unknown,
                                    status = HttpStatusCode.InternalServerError,
                                )
                            } else {
                                cliBusinessFailure(BusinessErrorCode.INTERNAL)
                            },
                        )
                    } else {
                        var streamBodyEntered = false
                        var streamBodyReturnedNormally = false
                        try {
                            observer.withActiveWriter {
                                response.header(HttpHeaders.CacheControl, "no-store")
                                response.header("X-Accel-Buffering", "no")
                                // Jetty closes OutputStreamContent synchronously. A successful frame flush alone
                                // does not establish that the final socket write completed.
                                respondOutputStream(ContentType.parse(CliWireProtocol.SseContentType)) {
                                    streamBodyEntered = true
                                    terminal = writeCliStream(
                                        context = context,
                                        stream = result,
                                        expectedCursor = resumeCursor,
                                        requestId = callId,
                                        draining = draining,
                                        observer = observer,
                                        writeTimeout = sseWriteTimeout,
                                        keepaliveInterval = sseKeepaliveInterval,
                                    )
                                    streamBodyReturnedNormally = true
                                }
                            }
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: BusinessSlowWriter) {
                            throw failure
                        } catch (failure: Exception) {
                            if ((!streamBodyEntered || streamBodyReturnedNormally) && observer.isWriteDisconnect(failure)) {
                                throw CancellationException("Client disconnected", failure)
                            }
                            throw failure
                        }
                    }
                }
            }
        }
        if (terminal) pending = null
    } finally {
        pending?.let { stream -> withContext(NonCancellable) { stream.onDisconnect() } }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun OutputStream.writeCliStream(
    context: CliContext,
    stream: CliResult.Stream,
    expectedCursor: CliResumeCursor?,
    requestId: String?,
    draining: Deferred<Unit>,
    observer: CliWriteDisconnectObserver,
    writeTimeout: Duration,
    keepaliveInterval: Duration,
): Boolean = coroutineScope {
    val frames = produce<CliStreamFrame>(userContextElement(context.identity.user)) {
        context.withVerifiedCaller { stream.frames.collect { send(it) } }
    }
    suspend fun sendFrameBytes(bytes: ByteArray) {
        try {
            withTimeoutOrNull(writeTimeout) {
                try {
                    runInterruptible(Dispatchers.IO) {
                        write(bytes)
                        flush()
                    }
                } catch (failure: InterruptedIOException) {
                    coroutineContext.ensureActive()
                    throw failure
                } catch (failure: ClosedByInterruptException) {
                    coroutineContext.ensureActive()
                    throw failure
                }
                true
            } ?: throw BusinessSlowWriter(writeTimeout)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: BusinessSlowWriter) {
            throw failure
        } catch (failure: Exception) {
            if (observer.isWriteDisconnect(failure)) {
                throw CancellationException("Client disconnected", failure)
            }
            throw failure
        }
    }
    var activeCursor: CliResumeCursor? = expectedCursor
    var resumable = false
    var terminal = false
    try {
        while (!terminal) {
            val more = select {
                // Finish the first cursor even if shutdown raced with opening the command.
                // Each subsequent TerminalOutput already carries the offset of its flushed text.
                if (resumable) draining.onAwait { false }
                frames.onReceiveCatching { next ->
                    next.exceptionOrNull()?.let { throw it }
                    if (next.isClosed) return@onReceiveCatching false
                    val frame = next.getOrThrow()
                    val validated = try {
                        val nextCursor = validateSseFrame(frame, stream.resultKind, activeCursor)
                        val bytes = encodeValidatedSseFrame(frame)
                        nextCursor to bytes
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        val reason = (failure.message ?: failure.javaClass.simpleName).sanitizeProtocolReason()
                        cliRouteLogger.error {
                            "Invalid CLI SSE frame rejected (requestId=${requestId ?: "none"}, resultKind=${stream.resultKind.wireName}): $reason"
                        }
                        if (stream.resultKind == CliResultKind.Operation) {
                            val fallback = cliOperationFailure(
                                code = "internal",
                                message = "Operation produced an invalid stream frame; its outcome is unconfirmed.",
                                phase = "stream_protocol",
                                outcome = CliOperationOutcome.Unknown,
                                status = HttpStatusCode.InternalServerError,
                            )
                            val fallbackFrame = CliStreamFrame.TerminalResult(
                                stdout = fallback.body,
                                stderr = "",
                                exitCode = fallback.exitCode,
                                resultKind = CliResultKind.Operation,
                            )
                            validateSseFrame(fallbackFrame, CliResultKind.Operation, activeCursor)
                            sendFrameBytes(encodeValidatedSseFrame(fallbackFrame))
                            terminal = true
                            return@onReceiveCatching false
                        }
                        throw IllegalStateException("Invalid CLI SSE frame: $reason", failure)
                    }
                    sendFrameBytes(validated.second)
                    if (frame is CliStreamFrame.Cursor) {
                        activeCursor = validated.first
                        resumable = true
                    }
                    terminal = frame is CliStreamFrame.Exit || frame is CliStreamFrame.TerminalResult
                    true
                }
                if (!resumable && stream.cancelOnDrain) draining.onAwait { false }
                onTimeout(keepaliveInterval) {
                    sendFrameBytes(CliSseKeepaliveBytes)
                    true
                }
            }
            if (!more) break
        }
        terminal
    } finally {
        frames.cancel()
    }
}
