package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.environment.host.FileTransferDirection
import io.github.stream29.kodex.environment.host.FileTransferHub
import io.github.stream29.kodex.environment.host.FileTransferLimitExceeded
import io.github.stream29.kodex.environment.host.abortFileTransfer
import io.github.stream29.kodex.environment.host.drainFile
import io.github.stream29.kodex.environment.host.sendFile
import io.github.stream29.kodex.environment.host.watchFileTransfer
import io.github.stream29.kodex.environment.host.BoundedByteStream.Claim
import io.github.stream29.kodex.environment.host.BoundedByteStream
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import java.util.concurrent.atomic.AtomicBoolean

internal fun Route.installCloudAgentFileTransferRoutes(transfers: FileTransferHub) {
    route("$AgentFileTransferPathPrefix/{transferId}") {
        install(NoStoreHeadersPlugin)
        authenticate(AgentBearerAuth) {
            put {
                call.withTransfer(transfers, FileTransferDirection.AgentPush) { endpoint, _ ->
                    val input = call.receiveChannel()
                    val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    endpoint.watchFileTransfer { endpoint.sendFile(input, endpoint.metadata.toLongOrNull(), length) }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            get {
                call.withTransfer(transfers, FileTransferDirection.AgentPull) { endpoint, abort ->
                    call.respondFile(endpoint, abort)
                }
            }
        }
    }
}

private suspend fun RoutingCall.respondFile(endpoint: BoundedByteStream, abort: (Throwable) -> Unit) = supervisorScope {
    val length = endpoint.metadata.toLongOrNull()
    val ready = CompletableDeferred<Unit>()
    val writer = CompletableDeferred<ByteWriteChannel>()
    val body = async {
        endpoint.watchFileTransfer {
            endpoint.drainFile(length) { chunk ->
                ready.complete(Unit)
                val output = writer.await()
                output.writeFully(chunk)
                output.flush()
            }
        }
    }
    try {
        // Do not commit a 200 until we have the first chunk or a verified empty body.
        select<Unit> {
            ready.onAwait { }
            body.onAwait { }
        }
        respondBytesWriter(contentType = ContentType.Application.OctetStream, contentLength = length) {
            writer.complete(this)
            try {
                body.await()
            } catch (cause: Throwable) {
                // Reset before Ktor's writer finally closes; a clean EOF could publish a truncated file.
                abort(cause)
                cancel(cause)
                throw cause
            }
        }
        endpoint.complete(body.await())
    } finally {
        body.cancel()
    }
}

private suspend fun RoutingCall.withTransfer(
    transfers: FileTransferHub,
    direction: FileTransferDirection,
    block: suspend (BoundedByteStream, (Throwable) -> Unit) -> Unit,
) {
    val aborted = AtomicBoolean()
    fun abort(cause: Throwable) {
        if (response.isCommitted && aborted.compareAndSet(false, true)) {
            runCatching { abortBusinessTransport(cause) }.onFailure(cause::addSuppressed)
        }
    }
    when (val result = transfers.claim(
        parameters["transferId"].orEmpty(),
        principal<AgentPrincipal>()?.tokenContext?.boundEnvironmentId,
        direction,
    )) {
        Claim.Forbidden -> respond(HttpStatusCode.Forbidden)
        Claim.Gone -> respond(HttpStatusCode.Gone)
        Claim.WrongDirection -> respond(HttpStatusCode.MethodNotAllowed)
        is Claim.Accepted -> try {
            block(result.endpoint, ::abort)
        } catch (cause: Throwable) {
            abort(cause)
            result.endpoint.abortFileTransfer(cause)
            if (cause is CancellationException || response.isCommitted) throw cause
            respond(when {
                cause is FileTransferLimitExceeded -> HttpStatusCode.PayloadTooLarge
                direction == FileTransferDirection.AgentPush -> HttpStatusCode.BadRequest
                else -> HttpStatusCode.BadGateway
            })
        }
    }
}
