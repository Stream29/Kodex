package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.environment.host.BoundedByteStream
import io.github.stream29.kodex.environment.host.BoundedByteStream.Claim
import io.github.stream29.kodex.environment.host.FileTransferDirection
import io.github.stream29.kodex.environment.host.FileTransferHub
import io.github.stream29.kodex.environment.host.FileTransferLimitExceeded
import io.github.stream29.kodex.environment.host.abortFileTransfer
import io.github.stream29.kodex.environment.host.drainFile
import io.github.stream29.kodex.environment.host.sendFile
import io.github.stream29.kodex.environment.host.watchFileTransfer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.util.Callback

private val fileTransferLogger = KotlinLogging.logger {}

/**
 * Dedicated [ChannelIOException] thrown only after confirming a PUT file-transfer request-channel
 * read disconnect before response commit, allowing Ktor's silent [ChannelIOException] exit without
 * forging [PureResponseWriteDisconnectMarker].
 */
internal class FileTransferRequestReadDisconnectException(cause: Throwable) :
    ChannelIOException("File transfer request body read interrupted by client disconnect", cause)

private class FileTransferRequestReadInterrupted(override val cause: Throwable) :
    IOException("File transfer request body read interrupted by client disconnect", cause)

private class FileTransferWriteInterrupted(override val cause: Throwable) :
    IOException("File transfer response write interrupted by client disconnect", cause)

internal fun Route.installCloudAgentFileTransferRoutes(transfers: FileTransferHub) {
    route("$AgentFileTransferPathPrefix/{transferId}") {
        install(NoStoreHeadersPlugin)
        authenticate(AgentBearerAuth) {
            put {
                call.trackBusinessDisconnect()
                val endpoint = call.claimOrReject(transfers, FileTransferDirection.AgentPush) ?: return@put
                call.handleFileUpload(endpoint)
            }
            get {
                call.trackBusinessDisconnect()
                val endpoint = call.claimOrReject(transfers, FileTransferDirection.AgentPull) ?: return@get
                call.handleFileDownload(endpoint)
            }
        }
    }
}

private suspend fun RoutingCall.claimOrReject(
    transfers: FileTransferHub,
    direction: FileTransferDirection,
): BoundedByteStream? = when (
    val result = transfers.claim(
        parameters["transferId"].orEmpty(),
        principal<AgentPrincipal>()?.tokenContext?.boundEnvironmentId,
        direction,
    )
) {
    Claim.Forbidden -> {
        respondFileTransferStatus(direction, "claim_reject", HttpStatusCode.Forbidden)
        null
    }
    Claim.Gone -> {
        respondFileTransferStatus(direction, "claim_reject", HttpStatusCode.Gone)
        null
    }
    Claim.WrongDirection -> {
        respondFileTransferStatus(direction, "claim_reject", HttpStatusCode.MethodNotAllowed)
        null
    }
    is Claim.Accepted -> result.endpoint
}

private suspend fun RoutingCall.handleFileUpload(endpoint: BoundedByteStream) {
    val requestId = callId ?: "none"
    val logged = AtomicBoolean(false)
    val aborted = AtomicBoolean(false)
    val settled = AtomicBoolean(false)

    fun abortStream(cause: Throwable, requireCommitted: Boolean) {
        if ((!requireCommitted || response.isCommitted) && aborted.compareAndSet(false, true)) {
            val target = cause.unwrapCoroutineCopyTarget()
            runCatching { abortBusinessTransport(cause) }.onFailure(target::addSuppressed)
        }
    }

    suspend fun abortEndpoint(cause: Throwable) {
        if (settled.compareAndSet(false, true)) {
            val target = cause.unwrapCoroutineCopyTarget()
            withContext(NonCancellable) { endpoint.abortFileTransfer(target) }
        }
    }

    // Phase 1: Isolate only request-channel acquisition and byte reads; keep data failure handling separate from status writes.
    var input: ByteReadChannel? = null
    var dataFailure: Throwable? = null
    try {
        val channel = receiveFileTransferChannel()
        input = channel
        val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        endpoint.watchFileTransfer {
            endpoint.sendFile(
                input = channel,
                maxBytes = endpoint.metadata.toLongOrNull(),
                contentLength = length,
                mapReadFailure = { failure ->
                    if (isFileTransferRequestReadDisconnect(failure)) {
                        FileTransferRequestReadInterrupted(failure)
                    } else {
                        failure
                    }
                },
            )
        }
    } catch (interrupted: FileTransferRequestReadInterrupted) {
        val cause = interrupted.cause
        input?.let { channel ->
            runCatching { channel.cancel(cause) }.onFailure(cause::addSuppressed)
        }
        abortEndpoint(cause)
        abortStream(cause, requireCommitted = false)
        logFileTransferInterruption(
            logged = logged,
            requestId = requestId,
            direction = FileTransferDirection.AgentPush,
            stage = "request_read",
            expectedStatus = HttpStatusCode.NoContent,
            committed = response.isCommitted,
            failure = cause,
        )
        throw FileTransferRequestReadDisconnectException(cause)
    } catch (cause: Throwable) {
        abortStream(cause, requireCommitted = true)
        abortEndpoint(cause)
        if (cause is CancellationException || response.isCommitted) throw cause
        dataFailure = cause
    }

    // Phase 2a: Write mapped error status outside the data-failure catch so write disconnects never remap or emit 500.
    val failure = dataFailure
    if (failure != null) {
        val status = if (failure is FileTransferLimitExceeded) {
            HttpStatusCode.PayloadTooLarge
        } else {
            HttpStatusCode.BadRequest
        }
        if (failure.hasAnySuppressed()) {
            fileTransferLogger.warn(failure.forDiagnosticLog()) {
                "PUT $AgentFileTransferPathPrefix/{transferId} cleanup suppressed failure before ${status.value} response (requestId=$requestId)"
            }
        }
        respondMappedFailureStatus(FileTransferDirection.AgentPush, status, failure)
        return
    }

    // Phase 2b: Write 204 outside the data-failure catch and clean up the endpoint on any write disconnect.
    val observedWriteFailure = AtomicReference<Throwable?>(null)
    observeJettyWriteFailure { failureCause ->
        if (!settled.get() && (failureCause.isClosedBusinessTransport() || isDisconnectedWrite(failureCause))) {
            observedWriteFailure.compareAndSet(null, failureCause)
        }
    }
    val responded = try {
        respondFileTransferStatus(
            direction = FileTransferDirection.AgentPush,
            stage = "complete_response",
            status = HttpStatusCode.NoContent,
        )
    } catch (writeCause: Throwable) {
        abortStream(writeCause, requireCommitted = writeCause !is ChannelWriteException || !writeCause.isPureResponseWriteDisconnect())
        abortEndpoint(writeCause)
        throw writeCause
    }
    val asyncFailure = observedWriteFailure.get()
    if (!responded || asyncFailure != null) {
        val cleanupCause = asyncFailure
            ?: IOException("PUT 204 response write interrupted by client disconnect")
        abortStream(cleanupCause, requireCommitted = true)
        abortEndpoint(cleanupCause)
        if (cleanupCause.hasAnySuppressed()) {
            fileTransferLogger.warn(cleanupCause.forDiagnosticLog()) {
                "PUT $AgentFileTransferPathPrefix/{transferId} cleanup suppressed failure after 204 write disconnect (requestId=$requestId)"
            }
        }
    } else {
        settled.set(true)
    }
}

private suspend fun RoutingCall.handleFileDownload(endpoint: BoundedByteStream) {
    val requestId = callId ?: "none"
    val logged = AtomicBoolean(false)
    val aborted = AtomicBoolean(false)
    val observer = FileTransferPullDisconnectObserver(this)
    observer.install()

    fun abortStream(cause: Throwable, requireCommitted: Boolean = true) {
        if ((!requireCommitted || response.isCommitted) && aborted.compareAndSet(false, true)) {
            val target = cause.unwrapCoroutineCopyTarget()
            runCatching { abortBusinessTransport(cause) }.onFailure(target::addSuppressed)
        }
    }

    suspend fun abortEndpoint(cause: Throwable) {
        if (observer.tryMarkSettled()) {
            val target = cause.unwrapCoroutineCopyTarget()
            withContext(NonCancellable) { endpoint.abortFileTransfer(target) }
        }
    }

    if (peerClosed()) {
        val cause = IOException("Peer closed before file transfer response")
        abortEndpoint(cause)
        abortStream(cause, requireCommitted = false)
        logFileTransferInterruption(
            logged = logged,
            requestId = requestId,
            direction = FileTransferDirection.AgentPull,
            stage = "before_first_chunk",
            expectedStatus = HttpStatusCode.OK,
            committed = response.isCommitted,
            failure = null,
        )
        if (response.isCommitted) return
        throw pureResponseWriteDisconnect()
    }

    try {
        respondFile(
            endpoint = endpoint,
            observer = observer,
            logged = logged,
            requestId = requestId,
            abortStream = ::abortStream,
            abortEndpoint = ::abortEndpoint,
        )
    } catch (cause: Throwable) {
        if (cause is ChannelWriteException && cause.isPureResponseWriteDisconnect()) {
            throw cause
        }
        observer.markLocalAbort()
        abortStream(cause)
        abortEndpoint(cause)
        if (cause is CancellationException) throw cause
        if (response.isCommitted) {
            if (isDisconnectedWrite(cause)) {
                // Producer failures (for example source EOFException) arriving alongside a peer reset
                // must still be logged as errors rather than silently swallowed by StatusPages.
                fileTransferLogger.error(cause.forDiagnosticLog()) {
                    "Unhandled file transfer producer failure after commit on GET $AgentFileTransferPathPrefix/{transferId} (requestId=$requestId)"
                }
            }
            throw cause
        }
        if (cause.hasAnySuppressed()) {
            fileTransferLogger.warn(cause.forDiagnosticLog()) {
                "GET $AgentFileTransferPathPrefix/{transferId} cleanup suppressed failure before 502 response (requestId=$requestId)"
            }
        }
        respondMappedFailureStatus(FileTransferDirection.AgentPull, HttpStatusCode.BadGateway, cause)
    }
}

private suspend fun RoutingCall.respondFile(
    endpoint: BoundedByteStream,
    observer: FileTransferPullDisconnectObserver,
    logged: AtomicBoolean,
    requestId: String,
    abortStream: (Throwable, Boolean) -> Unit,
    abortEndpoint: suspend (Throwable) -> Unit,
) = supervisorScope {
    val length = endpoint.metadata.toLongOrNull()
    val ready = CompletableDeferred<Unit>()
    val writer = CompletableDeferred<ByteWriteChannel>()
    val producerFailure = AtomicReference<Throwable?>(null)
    var stage = "before_first_chunk"

    fun recordProducerFailure(cause: Throwable) {
        if (cause !is CancellationException && cause !is FileTransferWriteInterrupted) {
            producerFailure.compareAndSet(null, cause)
            observer.markLocalAbort()
        }
    }

    val body = async {
        try {
            endpoint.watchFileTransfer {
                try {
                    endpoint.drainFile(length) { chunk ->
                        ready.complete(Unit)
                        val output = writer.await()
                        try {
                            output.writeFully(chunk)
                            output.flush()
                        } catch (cause: CancellationException) {
                            throw cause
                        } catch (cause: Exception) {
                            if (observer.isConfirmedWriteDisconnect(cause)) {
                                observer.recordWriteDisconnect(cause)
                                throw FileTransferWriteInterrupted(cause)
                            }
                            throw cause
                        }
                    }
                } catch (cause: Throwable) {
                    recordProducerFailure(cause)
                    throw cause
                }
            }
        } catch (cause: Throwable) {
            recordProducerFailure(cause)
            throw cause
        }
    }
    observer.bindBody(body)

    try {
        // Do not commit a 200 until we have the first chunk or a verified empty body.
        select<Unit> {
            ready.onAwait { }
            body.onAwait { }
        }
        stage = "response_write"
        observer.withActiveWriter {
            respondBytesWriter(contentType = ContentType.Application.OctetStream, contentLength = length) {
                writer.complete(this)
                try {
                    body.await()
                    stage = "response_close"
                } catch (cause: Throwable) {
                    // Preserve real producer errors before local abort triggers Jetty write callbacks,
                    // and reset before Ktor's writer finally closes so a clean EOF cannot publish a truncated file.
                    val producer = producerFailure.get()
                    if (producer != null || (cause is CancellationException && !observer.wasCancelledByDisconnect())) {
                        observer.markLocalAbort()
                    }
                    val abortCause = producer ?: observer.disconnectCauseOrNull() ?: cause
                    abortStream(abortCause, true)
                    cancel(abortCause)
                    throw cause
                }
            }
            stage = "response_close"
            // Ktor's Jetty responseBodyJob leaves final END_STREAM to handler completion; flush and await it
            // before settling endpoint.complete so a close-phase reset still aborts the transfer.
            finishJettyResponseLastWrite()
        }
        val receipt = body.await()
        val asyncWriteDisconnect = observer.disconnectCauseOrNull()
        if (asyncWriteDisconnect != null) {
            throw FileTransferWriteInterrupted(asyncWriteDisconnect)
        }
        if (observer.tryMarkSettled()) {
            try {
                endpoint.complete(receipt)
            } catch (cause: Throwable) {
                observer.clearSettled()
                recordProducerFailure(cause)
                throw cause
            }
        }
    } catch (cause: Throwable) {
        val producer = producerFailure.get()
        if (producer != null) {
            if (cause.businessFailureCauses().none { it === producer } &&
                cause !is CancellationException &&
                cause !is FileTransferWriteInterrupted
            ) {
                producer.addSuppressed(cause)
            }
            throw producer
        }
        val isConfirmedDisconnect = cause is FileTransferWriteInterrupted ||
            (cause is CancellationException && observer.wasCancelledByDisconnect()) ||
            (cause !is CancellationException && observer.isConfirmedWriteDisconnect(cause))
        if (!isConfirmedDisconnect) {
            throw cause
        }
        val disconnectCause = (cause as? FileTransferWriteInterrupted)?.cause
            ?: observer.disconnectCauseOrNull()
            ?: cause
        abortStream(disconnectCause, false)
        abortEndpoint(disconnectCause)
        logFileTransferInterruption(
            logged = logged,
            requestId = requestId,
            direction = FileTransferDirection.AgentPull,
            stage = stage,
            expectedStatus = HttpStatusCode.OK,
            committed = response.isCommitted,
            failure = disconnectCause,
        )
        if (response.isCommitted) return@supervisorScope
        throw pureResponseWriteDisconnect(disconnectCause)
    } finally {
        observer.clearBody(body)
        body.cancel()
    }
}

private class FileTransferPullDisconnectObserver(
    private val call: RoutingCall,
) {
    private val installed = AtomicBoolean(false)
    private val localAbort = AtomicBoolean(false)
    private val settled = AtomicBoolean(false)
    private val disconnectCause = AtomicReference<Throwable?>(null)
    private val cancelledByDisconnect = AtomicBoolean(false)
    private val activeBody = AtomicReference<Job?>(null)
    private val activeWriter = AtomicReference<Job?>(null)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        call.jettyRequestOrNull()?.addFailureListener { failure ->
            if (failure.isClosedBusinessTransport()) {
                onTransportDisconnect(failure)
            }
        }
        call.observeJettyWriteFailure { failure ->
            if (failure.isClosedBusinessTransport() || call.isDisconnectedWrite(failure)) {
                onTransportDisconnect(failure)
            }
        }
    }

    fun markLocalAbort() {
        localAbort.set(true)
    }

    fun tryMarkSettled(): Boolean = settled.compareAndSet(false, true)

    fun clearSettled() {
        settled.set(false)
    }

    fun disconnectCauseOrNull(): Throwable? = disconnectCause.get()

    fun wasCancelledByDisconnect(): Boolean = cancelledByDisconnect.get()

    fun isConfirmedWriteDisconnect(failure: Throwable): Boolean {
        if (localAbort.get()) return false
        return disconnectCause.get() != null ||
            call.isDisconnectedWrite(failure) ||
            (call.response.isCommitted && failure.isClosedBusinessTransport())
    }

    fun recordWriteDisconnect(failure: Throwable) {
        if (localAbort.get() || settled.get()) return
        disconnectCause.compareAndSet(null, failure)
    }

    fun bindBody(job: Job) {
        activeBody.set(job)
        disconnectCause.get()?.let(::cancelActive)
    }

    fun clearBody(job: Job) {
        activeBody.compareAndSet(job, null)
    }

    suspend fun <T> withActiveWriter(block: suspend () -> T): T = coroutineScope {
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

    private fun throwIfDisconnected() {
        disconnectCause.get()?.let { throw FileTransferWriteInterrupted(it) }
        if (!localAbort.get() && call.peerClosed()) {
            val fallback = IOException("Peer closed before response write")
            disconnectCause.compareAndSet(null, fallback)
            throw FileTransferWriteInterrupted(fallback)
        }
    }

    private fun onTransportDisconnect(failure: Throwable) {
        if (localAbort.get() || settled.get()) return
        disconnectCause.compareAndSet(null, failure)
        cancelActive(failure)
    }

    private fun cancelActive(cause: Throwable) {
        if (localAbort.get() || settled.get()) return
        val cancellation = CancellationException("File transfer response interrupted by client disconnect", cause)
        cancelledByDisconnect.set(true)
        activeWriter.get()?.cancel(cancellation)
        activeBody.get()?.cancel(cancellation)
    }
}

private suspend fun RoutingCall.finishJettyResponseLastWrite() {
    val jettyResponse = jettyResponseOrNull() ?: return
    if (jettyResponse.hasLastWrite()) return
    suspendCancellableCoroutine<Unit> { cont ->
        jettyResponse.write(
            true,
            ByteBuffer.allocate(0),
            object : Callback {
                override fun succeeded() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun failed(x: Throwable) {
                    if (cont.isActive) cont.resumeWithException(x)
                }
            },
        )
    }
}

private suspend fun RoutingCall.receiveFileTransferChannel(): ByteReadChannel = try {
    receiveChannel()
} catch (cause: CancellationException) {
    throw cause
} catch (cause: Exception) {
    if (isFileTransferRequestReadDisconnect(cause)) {
        throw FileTransferRequestReadInterrupted(cause)
    }
    throw cause
}

private fun RoutingCall.isFileTransferRequestReadDisconnect(failure: Throwable): Boolean =
    isDisconnectedRead(failure) ||
        failure.businessFailureCauses().any { it is EofException }

private suspend fun RoutingCall.respondFileTransferStatus(
    direction: FileTransferDirection,
    stage: String,
    status: HttpStatusCode,
): Boolean = try {
    respondPureWrite(
        routeLabel = fileTransferRouteLabel(direction, stage),
        status = status,
        logger = fileTransferLogger,
    ) {
        respond(status)
    }
} catch (writeDisconnect: ChannelWriteException) {
    if (!response.isCommitted && writeDisconnect.isPureResponseWriteDisconnect()) {
        runCatching { abortBusinessTransport(writeDisconnect) }.onFailure { failure ->
            (writeDisconnect.cause ?: writeDisconnect).addSuppressed(failure)
        }
    }
    throw writeDisconnect
}

private suspend fun RoutingCall.respondMappedFailureStatus(
    direction: FileTransferDirection,
    status: HttpStatusCode,
    originalFailure: Throwable,
) {
    try {
        respondFileTransferStatus(direction, "error_response", status)
    } catch (writeDisconnect: ChannelWriteException) {
        if (writeDisconnect.isPureResponseWriteDisconnect()) {
            (writeDisconnect.cause ?: writeDisconnect).addSuppressed(originalFailure)
        }
        throw writeDisconnect
    }
}

private fun Throwable.unwrapCoroutineCopyTarget(): Throwable {
    var current = this
    var depth = 0
    while (depth < 16) {
        val next = current.cause ?: break
        if (next::class == current::class && next.message == current.message) {
            current = next
            depth++
        } else {
            break
        }
    }
    return current
}

private fun Throwable.hasAnySuppressed(): Boolean =
    businessFailureCauses().any { it.suppressed.isNotEmpty() }

private fun fileTransferRouteLabel(
    direction: FileTransferDirection,
    stage: String,
): String {
    val method = if (direction == FileTransferDirection.AgentPush) "PUT" else "GET"
    return "$method $AgentFileTransferPathPrefix/{transferId} direction=${direction.name} stage=$stage"
}

private fun logFileTransferInterruption(
    logged: AtomicBoolean,
    requestId: String,
    direction: FileTransferDirection,
    stage: String,
    expectedStatus: HttpStatusCode,
    committed: Boolean,
    failure: Throwable?,
) {
    if (!logged.compareAndSet(false, true)) return
    val method = if (direction == FileTransferDirection.AgentPush) "PUT" else "GET"
    val detail = failure?.businessDiagnostic()?.singleLineDiagnostic() ?: "peer closed before write"
    fileTransferLogger.info {
        "$method $AgentFileTransferPathPrefix/{transferId} direction=${direction.name} stage=$stage interrupted " +
            "(requestId=$requestId, status=${expectedStatus.value}, committed=$committed, cause=$detail)"
    }
}
