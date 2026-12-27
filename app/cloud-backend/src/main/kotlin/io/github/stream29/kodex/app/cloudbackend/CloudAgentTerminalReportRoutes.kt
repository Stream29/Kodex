package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.MaxTerminalMetadataReportBytes
import io.github.stream29.kodex.env.protocol.TerminalMetadataReport
import io.github.stream29.kodex.env.protocol.TerminalMetadataReportSuffix
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.terminal.TerminalHttpReportResult
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val terminalReportLogger = KotlinLogging.logger {}

private const val RetiredReportRouteLabel: String = "POST $AgentTerminalReportPathPrefix/{ref}/report"
private const val MetadataPath = "$AgentTerminalReportPathPrefix/{ref}$TerminalMetadataReportSuffix"
private const val TerminalReportReadBufferBytes: Int = 8 * 1024

internal enum class TerminalMetadataResult { Accepted, Forbidden, Conflict, Gone, Unavailable }

internal fun interface TerminalMetadataSink {
    suspend fun accept(
        ref: EnvironmentTerminalRef,
        callerEnvironmentId: EnvironmentId,
        dispatchTicket: String,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalMetadataResult
}

internal fun Route.installCloudAgentTerminalMetadataRoutes(terminals: TerminalService) {
    installCloudAgentTerminalMetadataRoutes(TerminalMetadataSink { ref, env, dispatchTicket, totalByteCount, exitCode ->
        when (terminals.handleMetadataReport(ref, env, dispatchTicket, totalByteCount, exitCode)) {
            is TerminalHttpReportResult.Accepted -> TerminalMetadataResult.Accepted
            is TerminalHttpReportResult.Conflict -> TerminalMetadataResult.Conflict
            TerminalHttpReportResult.Forbidden -> TerminalMetadataResult.Forbidden
            TerminalHttpReportResult.Gone -> TerminalMetadataResult.Gone
        }
    })
}

internal fun Route.installCloudAgentTerminalMetadataRoutes(sink: TerminalMetadataSink) {
    route(MetadataPath) {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        authenticate(AgentBearerAuth) {
            post {
                call.trackBusinessDisconnect()
                val status = call.acceptTerminalMetadata(sink)
                call.withPureResponseWriteScope("POST $MetadataPath", status, terminalReportLogger) {
                    call.respond(status)
                }
            }.markHttpRequestClass(HttpRequestClass.TerminalReport)
        }
    }
}

/**
 * Retired legacy byte-stream report endpoint.
 * Authenticates via [AgentBearerAuth] and always returns `400 Bad Request` with zero state writes
 * (404 would cause retries and 410 would kill running processes on legacy Daemons).
 */
internal fun Route.installCloudAgentRetiredTerminalReportRoute() {
    route("$AgentTerminalReportPathPrefix/{ref}/report") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        authenticate(AgentBearerAuth) {
            post {
                call.trackBusinessDisconnect()
                call.respondTerminalReport(
                    HttpStatusCode.BadRequest,
                    CloudErrorResponse(
                        "Legacy terminal byte-stream report endpoint is retired; use $TerminalMetadataReportSuffix.",
                    ),
                )
            }.markHttpRequestClass(HttpRequestClass.TerminalReport)
        }
    }
}

private suspend fun RoutingCall.acceptTerminalMetadata(sink: TerminalMetadataSink): HttpStatusCode {
    val environment = principal<AgentPrincipal>()?.record?.boundEnvironmentId ?: return HttpStatusCode.Forbidden
    val rawRef = pathParameters["ref"].orEmpty()
    if (!EnvironmentTerminalRef.isValid(rawRef)) return HttpStatusCode.BadRequest
    val headers = request.headers
    if (!isUtf8JsonContentType(headers.getAll(HttpHeaders.ContentType)) ||
        !isIdentityContentEncoding(headers.getAll(HttpHeaders.ContentEncoding))
    ) return HttpStatusCode.UnsupportedMediaType
    if (headers[TerminalReportOffsetHeader] != null || headers[TerminalReportExitCodeHeader] != null) {
        return HttpStatusCode.BadRequest
    }
    val length = headers.getAll(HttpHeaders.ContentLength)?.let { values ->
        val raw = values.singleOrNull()?.trimHttpOws() ?: return HttpStatusCode.BadRequest
        if (raw.any { it !in '0'..'9' }) return HttpStatusCode.BadRequest
        raw.toLongOrNull() ?: return HttpStatusCode.BadRequest
    }
    if (length != null && length > MaxTerminalMetadataReportBytes) return HttpStatusCode.PayloadTooLarge
    val bytes = when (val body = readBoundedTerminalReportBody(MaxTerminalMetadataReportBytes, length)) {
        BoundedBodyReadResult.PayloadTooLarge -> return HttpStatusCode.PayloadTooLarge
        is BoundedBodyReadResult.Truncated -> return HttpStatusCode.BadRequest
        is BoundedBodyReadResult.Complete -> body.bytes
    }
    if (length != null && length != bytes.size.toLong()) return HttpStatusCode.BadRequest
    val report = TerminalMetadataReport.decode(bytes) ?: return HttpStatusCode.BadRequest
    val result = try {
        sink.accept(
            EnvironmentTerminalRef(rawRef), environment, report.dispatchTicket, report.totalByteCount, report.exitCode,
        )
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw CancellationException("Terminal metadata delivery cancelled")
    } catch (_: Exception) {
        // Downstream diagnostics may contain the dispatch ticket. Never echo or log them.
        currentCoroutineContext().ensureActive()
        return HttpStatusCode.ServiceUnavailable
    }
    return when (result) {
        TerminalMetadataResult.Accepted -> HttpStatusCode.NoContent
        TerminalMetadataResult.Forbidden -> HttpStatusCode.Forbidden
        TerminalMetadataResult.Conflict -> HttpStatusCode.Conflict
        TerminalMetadataResult.Gone -> HttpStatusCode.Gone
        TerminalMetadataResult.Unavailable -> HttpStatusCode.ServiceUnavailable
    }
}

private sealed interface BoundedBodyReadResult {
    class Complete(val bytes: ByteArray) : BoundedBodyReadResult
    data object PayloadTooLarge : BoundedBodyReadResult
    data class Truncated(val actualBytes: Long, val declaredBytes: Long) : BoundedBodyReadResult
}

private suspend inline fun <reified T : Any> ApplicationCall.respondTerminalReport(
    status: HttpStatusCode,
    payload: T,
) {
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    respondWithPureWrite(
        routeLabel = RetiredReportRouteLabel,
        status = status,
        logger = terminalReportLogger,
        payload = payload,
    )
}

private fun isUtf8JsonContentType(rawValues: List<String>?): Boolean {
    if (rawValues == null || rawValues.size != 1) return false
    val raw = rawValues.single().trimHttpOws()
    if (raw.isEmpty() || ',' in raw) return false
    val parsed = try {
        ContentType.parse(raw)
    } catch (_: BadContentTypeFormatException) {
        return false
    }
    if (parsed.contentType.lowercase() != "application" || parsed.contentSubtype.lowercase() != "json") return false
    val charset = parsed.parameter("charset")
    return charset == null || charset.equals("utf-8", ignoreCase = true)
}

private fun isIdentityContentEncoding(rawValues: List<String>?): Boolean {
    if (rawValues == null || rawValues.isEmpty()) return true
    if (rawValues.size != 1) return false
    val raw = rawValues.single().trimHttpOws()
    return raw.isNotEmpty() && ',' !in raw && raw.equals("identity", ignoreCase = true)
}

private suspend fun RoutingCall.readBoundedTerminalReportBody(
    maxBytes: Int,
    declaredLength: Long?,
): BoundedBodyReadResult {
    val logged = AtomicBoolean(false)
    if (peerClosed()) {
        val cause = IOException("Peer closed before terminal metadata request body read")
        abortConfirmedRequestReadDisconnect(
            channel = null,
            logged = logged,
            stage = "before_read",
            cause = cause,
            logDetail = "peer closed before read",
        )
    }

    val channel = try {
        receiveChannel()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (isConfirmedRequestReadDisconnect(failure)) {
            abortConfirmedRequestReadDisconnect(
                channel = null,
                logged = logged,
                stage = "request_read",
                cause = failure,
                logDetail = null,
            )
        }
        throw failure
    }

    val output = ByteArrayOutputStream()
    val buffer = ByteArray(TerminalReportReadBufferBytes)
    while (true) {
        val remaining = maxBytes - output.size()
        val read = try {
            channel.readAvailable(buffer, 0, minOf(buffer.size, remaining + 1))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isConfirmedRequestReadDisconnect(failure)) {
                abortConfirmedRequestReadDisconnect(
                    channel = channel,
                    logged = logged,
                    stage = "request_read",
                    cause = failure,
                    logDetail = null,
                )
            }
            throw failure
        }
        if (read < 0) {
            channel.closedCause?.let { closedCause ->
                if (closedCause is CancellationException) throw closedCause
                if (closedCause is Exception && isConfirmedRequestReadDisconnect(closedCause)) {
                    abortConfirmedRequestReadDisconnect(
                        channel = channel,
                        logged = logged,
                        stage = "request_read",
                        cause = closedCause,
                        logDetail = null,
                    )
                }
                throw closedCause
            }
            if (peerClosed()) {
                val cause = IOException("Peer closed during terminal metadata request body read")
                abortConfirmedRequestReadDisconnect(
                    channel = channel,
                    logged = logged,
                    stage = "request_read",
                    cause = cause,
                    logDetail = "peer closed during read",
                )
            }
            val actualBytes = output.size().toLong()
            if (declaredLength != null && declaredLength >= 0L && actualBytes < declaredLength) {
                return BoundedBodyReadResult.Truncated(actualBytes = actualBytes, declaredBytes = declaredLength)
            }
            return BoundedBodyReadResult.Complete(output.toByteArray())
        }
        if (read > remaining) return BoundedBodyReadResult.PayloadTooLarge
        if (read > 0) output.write(buffer, 0, read)
    }
}

private fun RoutingCall.abortConfirmedRequestReadDisconnect(
    channel: ByteReadChannel?,
    logged: AtomicBoolean,
    stage: String,
    cause: Throwable,
    logDetail: String?,
): Nothing {
    val target = cause.unwrapTerminalReportCopyTarget()
    channel?.let {
        runCatching { it.cancel(cause) }.onFailure { cleanupFailure ->
            if (cleanupFailure !== target) target.addSuppressed(cleanupFailure)
        }
    }
    runCatching { abortBusinessTransport(cause) }.onFailure { cleanupFailure ->
        if (cleanupFailure !== target) target.addSuppressed(cleanupFailure)
    }
    if (logged.compareAndSet(false, true)) {
        val requestId = callId ?: "none"
        val detail = if (logDetail != null && target.suppressed.isEmpty()) {
            logDetail
        } else {
            cause.businessDiagnostic().singleLineDiagnostic()
        }
        terminalReportLogger.info {
            "POST $MetadataPath request body read interrupted " +
                "(requestId=$requestId, stage=$stage, committed=${response.isCommitted}, cause=$detail)"
        }
    }
    throw RequestReadDisconnectException(
        "Terminal metadata request body read interrupted by client disconnect",
        cause,
    )
}

private fun Throwable.unwrapTerminalReportCopyTarget(): Throwable {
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

private fun String.trimHttpOws(): String = trim { it == ' ' || it == '\t' }
