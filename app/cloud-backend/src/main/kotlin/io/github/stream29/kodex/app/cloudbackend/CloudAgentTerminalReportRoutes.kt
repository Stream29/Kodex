package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportRequest
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveChannel
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.util.Base64

// 64 KiB raw chunk -> ~88 KiB base64; allow generous envelope up to 256 KiB JSON / 128 KiB raw.
private const val MaxTerminalReportBodyBytes: Int = 256 * 1024
private const val MaxTerminalReportDecodedBytes: Int = 128 * 1024

internal fun Route.installCloudAgentTerminalReportRoutes(
    terminalStore: EnvironmentTerminalStore,
) {
    route("$AgentTerminalReportPathPrefix/{ref}/report") {
        install(NoStoreHeadersPlugin)
        authenticate(AgentBearerAuth) {
            post {
                val rawRef = call.parameters["ref"].orEmpty()
                if (!EnvironmentTerminalRef.isValid(rawRef)) {
                    call.respondNoStore(
                        HttpStatusCode.BadRequest,
                        CloudErrorResponse("Invalid terminal reference '$rawRef'."),
                    )
                    return@post
                }
                val ref = EnvironmentTerminalRef(rawRef)
                val agentPrincipal = call.principal<AgentPrincipal>()!!
                val boundEnvId = agentPrincipal.tokenContext.boundEnvironmentId
                if (boundEnvId == null) {
                    call.respondNoStore(
                        HttpStatusCode.Forbidden,
                        CloudErrorResponse("EnvironmentAgent token is not bound to an environment."),
                    )
                    return@post
                }

                val channel = call.receiveChannel()
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val remaining = MaxTerminalReportBodyBytes - output.size()
                    val read = channel.readAvailable(buffer, 0, minOf(buffer.size, remaining + 1))
                    if (read == -1) break
                    if (read > remaining) {
                        call.respondNoStore(
                            HttpStatusCode.PayloadTooLarge,
                            CloudErrorResponse("Terminal report body exceeds $MaxTerminalReportBodyBytes bytes."),
                        )
                        return@post
                    }
                    output.write(buffer, 0, read)
                }

                val request = try {
                    WireJson.decodeFromString(TerminalReportRequest.serializer(), output.toByteArray().decodeToString())
                } catch (failure: SerializationException) {
                    call.respondNoStore(
                        HttpStatusCode.BadRequest,
                        CloudErrorResponse("Invalid terminal report JSON: ${failure.serializationDiagnostic()}"),
                    )
                    return@post
                }

                val deltaBytes = if (request.dataBase64.isEmpty()) {
                    ByteArray(0)
                } else {
                    try {
                        Base64.getDecoder().decode(request.dataBase64)
                    } catch (_: IllegalArgumentException) {
                        call.respondNoStore(
                            HttpStatusCode.BadRequest,
                            CloudErrorResponse("Invalid base64 data in terminal report."),
                        )
                        return@post
                    }
                }
                if (deltaBytes.size > MaxTerminalReportDecodedBytes) {
                    call.respondNoStore(
                        HttpStatusCode.PayloadTooLarge,
                        CloudErrorResponse("Decoded terminal report chunk exceeds $MaxTerminalReportDecodedBytes bytes."),
                    )
                    return@post
                }

                when (
                    val outcome = terminalStore.acceptHttpReport(
                        ref = ref,
                        callerEnvironmentId = boundEnvId,
                        offset = request.offset,
                        deltaBytes = deltaBytes,
                        exitCode = request.exitCode,
                    )
                ) {
                    is TerminalHttpReportResult.Accepted -> call.respondNoStore(
                        HttpStatusCode.OK,
                        TerminalReportResponse(
                            acceptedOffset = outcome.acceptedOffset,
                            leaseSeconds = outcome.leaseSeconds,
                        ),
                    )
                    is TerminalHttpReportResult.Conflict -> call.respondNoStore(
                        HttpStatusCode.Conflict,
                        TerminalReportConflictResponse(
                            error = "Offset ${request.offset} is ahead of current byte count ${outcome.expectedOffset}.",
                            expectedOffset = outcome.expectedOffset,
                        ),
                    )
                    TerminalHttpReportResult.Forbidden -> call.respondNoStore(
                        HttpStatusCode.Forbidden,
                        CloudErrorResponse("Terminal '${ref.value}' does not belong to environment '${boundEnvId.value}'."),
                    )
                    TerminalHttpReportResult.Gone -> call.respondNoStore(
                        HttpStatusCode.Gone,
                        CloudErrorResponse("Terminal '${ref.value}' is killed, expired, or no longer registered."),
                    )
                }
            }
        }
    }
}
