package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.terminal.TerminalHttpReportResult
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.auth.AgentPrincipal

import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.MaxTerminalReportDecodedBytes
import io.github.stream29.kodex.env.protocol.MaxTerminalReportWireBodyBytes
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportRequest
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.zlib.BlockCodecErrorKind
import io.github.stream29.kodex.utils.zlib.BlockCodecException
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.decompressBlockSuspending
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receiveChannel
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

private val terminalReportLogger = KotlinLogging.logger {}

private const val TerminalReportRouteLabel: String = "POST $AgentTerminalReportPathPrefix/{ref}/report"
private const val TerminalReportReadBufferBytes: Int = 8 * 1024
private const val LegacyBase64DecodeSegmentChars: Int = 8 * 1024

internal fun interface TerminalReportSink {
    suspend fun acceptHttpReport(
        ref: EnvironmentTerminalRef,
        callerEnvironmentId: EnvironmentId,
        offset: ULong,
        deltaBytes: ByteArray,
        exitCode: Int?,
    ): TerminalHttpReportResult
}

internal enum class ReportWireFormat {
    OctetStream,
    LegacyJson,
}

private enum class ReportContentEncoding {
    Identity,
    Gzip,
}

private class DecodedTerminalReport(
    val offset: ULong,
    val deltaBytes: ByteArray,
    val exitCode: Int?,
)

private sealed interface TerminalReportParseOutcome {
    class Success(val report: DecodedTerminalReport) : TerminalReportParseOutcome
    data class Failure(val status: HttpStatusCode, val message: String) : TerminalReportParseOutcome
}

private sealed interface BoundedBodyReadResult {
    class Complete(val bytes: ByteArray) : BoundedBodyReadResult
    data object PayloadTooLarge : BoundedBodyReadResult
    data class Truncated(val actualBytes: Long, val declaredBytes: Long) : BoundedBodyReadResult
}

internal fun Route.installCloudAgentTerminalReportRoutes(
    terminals: TerminalService,
) {
    installCloudAgentTerminalReportRoutes(TerminalReportSink { ref, env, offset, bytes, exitCode ->
        if (exitCode == null) terminals.handleOutputPush(ref, env, offset, bytes)
        else terminals.handleExitedPush(ref, env, offset, bytes, exitCode)
    })
}

internal fun Route.installCloudAgentTerminalReportRoutes(
    reportSink: TerminalReportSink,
) {
    route("$AgentTerminalReportPathPrefix/{ref}/report") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        authenticate(AgentBearerAuth) {
            post {
                call.trackBusinessDisconnect()
                val rawRef = call.parameters["ref"].orEmpty()
                if (!EnvironmentTerminalRef.isValid(rawRef)) {
                    call.respondTerminalReport(
                        HttpStatusCode.BadRequest,
                        CloudErrorResponse("Invalid terminal reference '$rawRef'."),
                    )
                    return@post
                }
                val ref = EnvironmentTerminalRef(rawRef)
                val agentPrincipal = call.principal<AgentPrincipal>()!!
                val boundEnvId = agentPrincipal.tokenContext.boundEnvironmentId
                if (boundEnvId == null) {
                    call.respondTerminalReport(
                        HttpStatusCode.Forbidden,
                        CloudErrorResponse("EnvironmentAgent token is not bound to an environment."),
                    )
                    return@post
                }

                val format = parseReportContentType(call.request.headers.getAll(HttpHeaders.ContentType))
                if (format == null) {
                    call.respondTerminalReport(
                        HttpStatusCode.UnsupportedMediaType,
                        CloudErrorResponse("Unsupported or missing Content-Type for terminal report."),
                    )
                    return@post
                }

                val encoding = parseReportContentEncoding(
                    rawValues = call.request.headers.getAll(HttpHeaders.ContentEncoding),
                    format = format,
                )
                if (encoding == null) {
                    call.respondTerminalReport(
                        HttpStatusCode.UnsupportedMediaType,
                        CloudErrorResponse("Unsupported or duplicate Content-Encoding for terminal report."),
                    )
                    return@post
                }

                val offsetHeaders = call.request.headers.getAll(TerminalReportOffsetHeader)
                val exitCodeHeaders = call.request.headers.getAll(TerminalReportExitCodeHeader)

                var binaryOffset = 0uL
                var binaryExitCode: Int? = null
                when (format) {
                    ReportWireFormat.OctetStream -> {
                        val parsedOffset = parseSingleRequiredOffsetHeader(offsetHeaders)
                        if (parsedOffset == null) {
                            call.respondTerminalReport(
                                HttpStatusCode.BadRequest,
                                CloudErrorResponse("Missing or invalid $TerminalReportOffsetHeader header."),
                            )
                            return@post
                        }
                        binaryOffset = parsedOffset

                        val parsedExit = parseOptionalExitCodeHeader(exitCodeHeaders)
                        if (!parsedExit.valid) {
                            call.respondTerminalReport(
                                HttpStatusCode.BadRequest,
                                CloudErrorResponse("Invalid $TerminalReportExitCodeHeader header."),
                            )
                            return@post
                        }
                        binaryExitCode = parsedExit.value
                    }

                    ReportWireFormat.LegacyJson -> {
                        if (!offsetHeaders.isNullOrEmpty() || !exitCodeHeaders.isNullOrEmpty()) {
                            call.respondTerminalReport(
                                HttpStatusCode.BadRequest,
                                CloudErrorResponse("Mixed binary metadata headers are not allowed on JSON terminal reports."),
                            )
                            return@post
                        }
                    }
                }

                val maxReadBytes = if (format == ReportWireFormat.OctetStream && encoding == ReportContentEncoding.Identity) {
                    MaxTerminalReportDecodedBytes
                } else {
                    MaxTerminalReportWireBodyBytes
                }

                val contentLengthHeaders = call.request.headers.getAll(HttpHeaders.ContentLength)
                val declaredLength = contentLengthHeaders?.singleOrNull()?.trimHttpOws()?.toLongOrNull()
                if (declaredLength != null && declaredLength > maxReadBytes.toLong()) {
                    call.respondTerminalReport(
                        HttpStatusCode.PayloadTooLarge,
                        CloudErrorResponse("Terminal report body exceeds $maxReadBytes bytes."),
                    )
                    return@post
                }

                val wireBytes = when (
                    val bodyRead = call.readBoundedTerminalReportBody(
                        maxBytes = maxReadBytes,
                        declaredLength = declaredLength,
                    )
                ) {
                    is BoundedBodyReadResult.Complete -> bodyRead.bytes
                    BoundedBodyReadResult.PayloadTooLarge -> {
                        call.respondTerminalReport(
                            HttpStatusCode.PayloadTooLarge,
                            CloudErrorResponse("Terminal report body exceeds $maxReadBytes bytes."),
                        )
                        return@post
                    }
                    is BoundedBodyReadResult.Truncated -> {
                        call.respondTerminalReport(
                            HttpStatusCode.BadRequest,
                            CloudErrorResponse(
                                "Terminal report body truncated: received ${bodyRead.actualBytes} of ${bodyRead.declaredBytes} declared bytes.",
                            ),
                        )
                        return@post
                    }
                }

                val parsed = when (format) {
                    ReportWireFormat.OctetStream -> decodeOctetStreamReport(
                        offset = binaryOffset,
                        exitCode = binaryExitCode,
                        encoding = encoding,
                        wireBytes = wireBytes,
                    )

                    ReportWireFormat.LegacyJson -> decodeLegacyJsonReport(wireBytes)
                }

                val report = when (parsed) {
                    is TerminalReportParseOutcome.Success -> parsed.report
                    is TerminalReportParseOutcome.Failure -> {
                        call.respondTerminalReport(parsed.status, CloudErrorResponse(parsed.message))
                        return@post
                    }
                }

                when (
                    val outcome = reportSink.acceptHttpReport(
                        ref = ref,
                        callerEnvironmentId = boundEnvId,
                        offset = report.offset,
                        deltaBytes = report.deltaBytes,
                        exitCode = report.exitCode,
                    )
                ) {
                    is TerminalHttpReportResult.Accepted -> call.respondTerminalReport(
                        HttpStatusCode.OK,
                        TerminalReportResponse(
                            acceptedOffset = outcome.acceptedOffset,
                            leaseSeconds = outcome.leaseSeconds,
                        ),
                    )
                    is TerminalHttpReportResult.Conflict -> call.respondTerminalReport(
                        HttpStatusCode.Conflict,
                        TerminalReportConflictResponse(
                            error = "Offset ${report.offset} is ahead of current byte count ${outcome.expectedOffset}.",
                            expectedOffset = outcome.expectedOffset,
                        ),
                    )
                    TerminalHttpReportResult.Forbidden -> call.respondTerminalReport(
                        HttpStatusCode.Forbidden,
                        CloudErrorResponse("Terminal '${ref.value}' does not belong to environment '${boundEnvId.value}'."),
                    )
                    TerminalHttpReportResult.Gone -> call.respondTerminalReport(
                        HttpStatusCode.Gone,
                        CloudErrorResponse("Terminal '${ref.value}' is killed, expired, or no longer registered."),
                    )
                }
            }.markHttpRequestClass(HttpRequestClass.TerminalReport)
        }
    }
}

private suspend inline fun <reified T : Any> ApplicationCall.respondTerminalReport(
    status: HttpStatusCode,
    payload: T,
) {
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    respondWithPureWrite(
        routeLabel = TerminalReportRouteLabel,
        status = status,
        logger = terminalReportLogger,
        payload = payload,
    )
}

private data class OptionalIntHeader(
    val valid: Boolean,
    val value: Int?,
)

internal fun parseReportContentType(rawValues: List<String>?): ReportWireFormat? {
    if (rawValues == null || rawValues.size != 1) return null
    val raw = rawValues.single().trimHttpOws()
    if (raw.isEmpty() || ',' in raw) return null
    val parsed = try {
        ContentType.parse(raw)
    } catch (_: BadContentTypeFormatException) {
        return null
    }
    val type = parsed.contentType.lowercase()
    val subtype = parsed.contentSubtype.lowercase()
    return when {
        type == "application" && subtype == "octet-stream" -> ReportWireFormat.OctetStream
        type == "application" && subtype == "json" -> {
            val charset = parsed.parameter("charset")
            if (charset != null && !charset.equals("utf-8", ignoreCase = true)) {
                null
            } else {
                ReportWireFormat.LegacyJson
            }
        }
        else -> null
    }
}

private fun parseReportContentEncoding(
    rawValues: List<String>?,
    format: ReportWireFormat,
): ReportContentEncoding? {
    if (rawValues == null || rawValues.isEmpty()) return ReportContentEncoding.Identity
    if (rawValues.size != 1) return null
    val raw = rawValues.single().trimHttpOws()
    if (raw.isEmpty() || ',' in raw) return null
    return when (raw.lowercase()) {
        "identity" -> ReportContentEncoding.Identity
        "gzip" -> if (format == ReportWireFormat.OctetStream) ReportContentEncoding.Gzip else null
        else -> null
    }
}

private fun parseSingleRequiredOffsetHeader(rawValues: List<String>?): ULong? {
    if (rawValues == null || rawValues.size != 1) return null
    val trimmed = rawValues.single().trimHttpOws()
    if (trimmed.isEmpty()) return null
    for (ch in trimmed) {
        if (ch !in '0'..'9') return null
    }
    return trimmed.toULongOrNull()
}

private fun parseOptionalExitCodeHeader(rawValues: List<String>?): OptionalIntHeader {
    if (rawValues == null || rawValues.isEmpty()) {
        return OptionalIntHeader(valid = true, value = null)
    }
    if (rawValues.size != 1) {
        return OptionalIntHeader(valid = false, value = null)
    }
    val trimmed = rawValues.single().trimHttpOws()
    if (trimmed.isEmpty()) {
        return OptionalIntHeader(valid = false, value = null)
    }
    val start = if (trimmed[0] == '-') 1 else 0
    if (start == trimmed.length) {
        return OptionalIntHeader(valid = false, value = null)
    }
    for (i in start until trimmed.length) {
        if (trimmed[i] !in '0'..'9') {
            return OptionalIntHeader(valid = false, value = null)
        }
    }
    val parsed = trimmed.toIntOrNull() ?: return OptionalIntHeader(valid = false, value = null)
    return OptionalIntHeader(valid = true, value = parsed)
}

private suspend fun RoutingCall.readBoundedTerminalReportBody(
    maxBytes: Int,
    declaredLength: Long?,
): BoundedBodyReadResult {
    val logged = AtomicBoolean(false)
    if (peerClosed()) {
        val cause = IOException("Peer closed before terminal report request body read")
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
                val cause = IOException("Peer closed during terminal report request body read")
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
            "$TerminalReportRouteLabel request body read interrupted " +
                "(requestId=$requestId, stage=$stage, committed=${response.isCommitted}, cause=$detail)"
        }
    }
    throw RequestReadDisconnectException(
        "Terminal report request body read interrupted by client disconnect",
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

private suspend fun decodeOctetStreamReport(
    offset: ULong,
    exitCode: Int?,
    encoding: ReportContentEncoding,
    wireBytes: ByteArray,
): TerminalReportParseOutcome {
    val deltaBytes = when (encoding) {
        ReportContentEncoding.Identity -> {
            if (wireBytes.size > MaxTerminalReportDecodedBytes) {
                return TerminalReportParseOutcome.Failure(
                    HttpStatusCode.PayloadTooLarge,
                    "Decoded terminal report chunk exceeds $MaxTerminalReportDecodedBytes bytes.",
                )
            }
            wireBytes
        }

        ReportContentEncoding.Gzip -> try {
            decompressBlockSuspending(
                input = wireBytes,
                format = ZlibFormat.Gzip,
                maxOutputBytes = MaxTerminalReportDecodedBytes,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BlockCodecException) {
            return if (failure.kind == BlockCodecErrorKind.OutputLimitExceeded) {
                TerminalReportParseOutcome.Failure(
                    HttpStatusCode.PayloadTooLarge,
                    "Decompressed terminal report chunk exceeds $MaxTerminalReportDecodedBytes bytes.",
                )
            } else {
                TerminalReportParseOutcome.Failure(
                    HttpStatusCode.BadRequest,
                    "Invalid gzip terminal report payload (${failure.kind}).",
                )
            }
        }
    }
    return TerminalReportParseOutcome.Success(
        DecodedTerminalReport(
            offset = offset,
            deltaBytes = deltaBytes,
            exitCode = exitCode,
        ),
    )
}

private fun decodeLegacyJsonReport(wireBytes: ByteArray): TerminalReportParseOutcome {
    val jsonText = try {
        wireBytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return TerminalReportParseOutcome.Failure(
            HttpStatusCode.BadRequest,
            "Invalid UTF-8 in terminal report JSON.",
        )
    }
    val request = try {
        WireJson.decodeFromString(TerminalReportRequest.serializer(), jsonText)
    } catch (failure: SerializationException) {
        return TerminalReportParseOutcome.Failure(
            HttpStatusCode.BadRequest,
            "Invalid terminal report JSON: ${failure.serializationDiagnostic()}",
        )
    }
    val decoded = decodeBoundedLegacyBase64(request.dataBase64, MaxTerminalReportDecodedBytes)
    return when (decoded) {
        is LegacyBase64Result.Ok -> TerminalReportParseOutcome.Success(
            DecodedTerminalReport(
                offset = request.offset,
                deltaBytes = decoded.bytes,
                exitCode = request.exitCode,
            ),
        )
        LegacyBase64Result.Invalid -> TerminalReportParseOutcome.Failure(
            HttpStatusCode.BadRequest,
            "Invalid base64 data in terminal report.",
        )
        LegacyBase64Result.TooLarge -> TerminalReportParseOutcome.Failure(
            HttpStatusCode.PayloadTooLarge,
            "Decoded terminal report chunk exceeds $MaxTerminalReportDecodedBytes bytes.",
        )
    }
}

private sealed interface LegacyBase64Result {
    class Ok(val bytes: ByteArray) : LegacyBase64Result
    data object Invalid : LegacyBase64Result
    data object TooLarge : LegacyBase64Result
}

private fun decodeBoundedLegacyBase64(
    encoded: String,
    maxDecodedBytes: Int,
): LegacyBase64Result {
    if (encoded.isEmpty()) return LegacyBase64Result.Ok(ByteArray(0))
    val decoder = Base64.getDecoder()
    val output = ByteArrayOutputStream()
    var pos = 0
    val len = encoded.length
    while (pos < len) {
        val next = minOf(pos + LegacyBase64DecodeSegmentChars, len)
        val segment = encoded.substring(pos, next)
        if (next < len && '=' in segment) {
            return LegacyBase64Result.Invalid
        }
        val chunk = try {
            decoder.decode(segment)
        } catch (_: IllegalArgumentException) {
            return LegacyBase64Result.Invalid
        }
        if (output.size() + chunk.size > maxDecodedBytes) {
            return LegacyBase64Result.TooLarge
        }
        output.write(chunk)
        pos = next
    }
    return LegacyBase64Result.Ok(output.toByteArray())
}

private fun String.trimHttpOws(): String = trim { it == ' ' || it == '\t' }
