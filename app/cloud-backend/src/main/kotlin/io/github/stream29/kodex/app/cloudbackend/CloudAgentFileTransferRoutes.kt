package io.github.stream29.kodex.app.cloudbackend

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
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException

internal fun Route.installCloudAgentFileTransferRoutes(transfers: FileTransferHub) {
    route("$AgentFileTransferPathPrefix/{transferId}") {
        install(NoStoreHeadersPlugin)
        authenticate(AgentBearerAuth) {
            put {
                val slot = call.claimTransfer(transfers, FileTransferDirection.AgentPush) ?: return@put
                try {
                    val receipt = slot.withHttpTransfer {
                        slot.copyFrom(call.receiveChannel(), call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull())
                    }
                    call.respond(HttpStatusCode.NoContent)
                    slot.httpCompleted.complete(receipt)
                } catch (limit: FileTransferLimitExceeded) {
                    slot.abort(limit)
                    call.respond(HttpStatusCode.PayloadTooLarge)
                } catch (cause: Throwable) {
                    slot.abort(cause)
                    if (cause is CancellationException || call.response.isCommitted) throw cause
                    call.respond(HttpStatusCode.BadRequest)
                }
            }
            get {
                val slot = call.claimTransfer(transfers, FileTransferDirection.AgentPull) ?: return@get
                try {
                    call.respondBytesWriter(contentType = ContentType.Application.OctetStream) {
                        try {
                            val sent = slot.withHttpTransfer {
                                slot.drainTo { buffer, size ->
                                    writeFully(buffer, 0, size)
                                    flush()
                                }
                            }
                            slot.httpCompleted.complete(sent)
                        } catch (cause: Throwable) {
                            slot.abort(cause)
                            cancel(cause)
                            throw cause // A failed response body must not be terminated as a successful EOF.
                        }
                    }
                } catch (cause: Throwable) {
                    slot.abort(cause)
                    throw cause
                }
            }
        }
    }
}

private suspend fun RoutingCall.claimTransfer(
    transfers: FileTransferHub,
    direction: FileTransferDirection,
): FileTransferSlot? {
    val result = transfers.claim(
        parameters["transferId"].orEmpty(),
        principal<AgentPrincipal>()?.tokenContext?.boundEnvironmentId,
        direction,
    )
    if (result is FileTransferHub.Claim.Accepted) return result.slot
    respond(
        when (result) {
            FileTransferHub.Claim.Forbidden -> HttpStatusCode.Forbidden
            FileTransferHub.Claim.Gone -> HttpStatusCode.Gone
            FileTransferHub.Claim.WrongDirection -> HttpStatusCode.MethodNotAllowed
        },
    )
    return null
}
