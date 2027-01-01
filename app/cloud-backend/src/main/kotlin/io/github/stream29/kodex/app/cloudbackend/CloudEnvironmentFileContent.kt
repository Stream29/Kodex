package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.requireConditionalWrite
import io.github.stream29.kodex.environment.host.requireValue
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.EnvironmentFileConflictReasonWire
import io.github.stream29.kodex.backend.http.EnvironmentFileConflictWire
import io.github.stream29.kodex.backend.http.EnvironmentFileContentPath
import io.github.stream29.kodex.backend.http.EnvironmentFileIfVersionParameter
import io.github.stream29.kodex.backend.http.EnvironmentFileKindWire
import io.github.stream29.kodex.backend.http.EnvironmentFilePathHeader
import io.github.stream29.kodex.backend.http.EnvironmentFilePreviewParameter
import io.github.stream29.kodex.backend.http.EnvironmentFileSizeHeader
import io.github.stream29.kodex.backend.http.EnvironmentFileStatWire
import io.github.stream29.kodex.backend.http.EnvironmentFileVersionHeader
import io.github.stream29.kodex.backend.http.EnvironmentFileWrittenWire
import io.github.stream29.kodex.backend.http.EnvironmentTextMaxBytes
import io.github.stream29.kodex.backend.http.environmentPreviewLimit
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

internal fun CloudBusinessRoutes.registerEnvironmentFileContent(currentHub: () -> EnvironmentConnectionHub?) {
    binary("EnvironmentFileRead", EnvironmentFileContentPath, HttpMethod.Get) { observation, user ->
        val (id, target) = environmentTarget(
            "maxBytes",
            EnvironmentFilePreviewParameter,
            EnvironmentFileIfVersionParameter,
            allowWorkingDirectory = true,
        )
        val rawMaxBytes = request.queryParameters["maxBytes"]
        val rawPreview = request.queryParameters[EnvironmentFilePreviewParameter]
        if (rawMaxBytes != null && rawPreview != null) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Cannot combine maxBytes and preview.")
        }
        val preview = rawPreview != null
        val limit = (rawPreview ?: rawMaxBytes)?.let {
            BusinessDecimal.longOrNull(it)?.takeIf { n -> n > 0 }
                ?: rejectBusiness(
                    BusinessErrorCode.INVALID_REQUEST,
                    "Expected a positive ${if (preview) EnvironmentFilePreviewParameter else "maxBytes"}.",
                )
        }
        val knownVersion = request.queryParameters[EnvironmentFileIfVersionParameter]?.also { version ->
            if (version.isNotEmpty() && (version.length != 64 || version.any { it !in '0'..'9' && it !in 'a'..'f' })) {
                rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected a environment file version.")
            }
        }
        val gateway = currentHub().bindFiles(user, id)
        // E3 only returns the canonical path after the body. Stat reads metadata, never file contents.
        val stat = observation.measure(BusinessStage.Daemon) { gateway.stat(target).requireValue() }
        if (!stat.exists) rejectBusiness(BusinessErrorCode.NOT_FOUND)
        if (stat.kind != FileKind.File) {
            respondNotRegularFile(observation, "Expected a regular file.")
            return@binary
        }
        if (!stat.readable) {
            rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, "Expected a readable file.")
        }
        val size = checkNotNull(stat.sizeBytes)
        if (limit != null && size > limit) tooLarge(stat)
        val previewLimit = if (preview) checkNotNull(limit) else null
        val maxBytes = previewLimit?.let { stat.canonicalPath.environmentPreviewLimit(it) } ?: limit
        val zeroLength = previewLimit != null && size > checkNotNull(maxBytes)
        val version = if (knownVersion != null) stat.metadataVersion() else null
        if (!zeroLength && version != null && version == knownVersion) {
            fileMetadata(stat)
            response.header(EnvironmentFileVersionHeader, version)
            observation.respond(this, 0, successfulStatus = HttpStatusCode.NoContent.value) {
                respond(HttpStatusCode.NoContent)
            }
            return@binary
        }
        streamEnvironmentFile(gateway, target, stat, size, maxBytes, previewLimit, version, observation)
    }
    binary("EnvironmentFileWrite", EnvironmentFileContentPath, HttpMethod.Put) { observation, user ->
        val (id, target) = environmentTarget("expectedSha256", allowWorkingDirectory = false)
        val expected = request.queryParameters["expectedSha256"]
        if (expected == null || expected.length != 64 || expected.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected a lowercase SHA-256 revision.")
        }
        val headers = request.headers
        if (!headers.getAll(HttpHeaders.ContentType)?.singleOrNull().equals("application/octet-stream", true) ||
            headers.getAll(HttpHeaders.ContentEncoding)?.let { !it.singleOrNull().equals("identity", true) } == true
        ) rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, "Expected identity application/octet-stream.")
        val length = headers.getAll(HttpHeaders.ContentLength)?.let {
            it.singleOrNull()?.let(BusinessDecimal::longOrNull)?.takeIf { n -> n >= 0 }
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected one non-negative Content-Length.")
        }
        if (length != null && length > EnvironmentTextMaxBytes) {
            rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "File exceeds the $EnvironmentTextMaxBytes-byte editing limit.")
        }
        val gateway = currentHub().bindFiles(user, id)
        val result = observation.measure(BusinessStage.Daemon) {
            gateway.writeFileStream(
                target.path, FileWriteCondition.IfCanonicalMatch(expected), createParents = false,
                maxBytes = EnvironmentTextMaxBytes, contentLength = length, source = { receiveChannel() },
            ).requireConditionalWrite()
        }
        when (result) {
            is FileWriteOutcome.Conflict -> {
                val reason = when (result.reason) {
                    FileWriteConflictReason.NotFound -> EnvironmentFileConflictReasonWire.NotFound
                    FileWriteConflictReason.RevisionMismatch -> EnvironmentFileConflictReasonWire.RevisionMismatch
                    FileWriteConflictReason.AlreadyExists -> throw BusinessRejected(
                        BusinessErrorCode.UNAVAILABLE, BusinessEffect.Unknown, message = "Unexpected conditional write receipt.",
                    )
                }
                val stat = result.actualStat?.let { actual ->
                    val canonicalPath = actual.canonicalPath.takeIf { path ->
                        actual.exists && (actual.kind == FileKind.File || actual.kind == FileKind.Directory) &&
                            path.isNotBlank() && '\u0000' !in path
                    }
                    EnvironmentFileStatWire(actual.exists, when (actual.kind) {
                        FileKind.File -> EnvironmentFileKindWire.File
                        FileKind.Directory -> EnvironmentFileKindWire.Directory
                        FileKind.Other -> EnvironmentFileKindWire.Other
                    }, actual.sizeBytes, actual.sha256, canonicalPath)
                }
                val details = Json.parseToJsonElement(BusinessJson.encode(
                    EnvironmentFileConflictWire.serializer(), EnvironmentFileConflictWire(reason, stat),
                ))
                respondEnvironmentError(observation, BusinessErrorCode.ENVIRONMENT_FILE_CONFLICT, details)
            }
            is FileWriteOutcome.Written -> {
                respondEnvironmentJson(observation, HttpStatusCode.OK, EnvironmentFileWrittenWire.serializer(),
                    EnvironmentFileWrittenWire(result.stat.canonicalPath, result.bytesWritten, result.sha256))
            }
        }
    }
}

private suspend fun EnvironmentConnectionHub?.bindFiles(user: UserContext, rawId: String): EnvironmentFileSystem {
    val gateway = EnvironmentFileSystem.bind(this?.channel, rawId)
    gateway.hub.inventory.requireEnvironment(user, gateway.environmentId)
    return gateway
}

private fun RoutingCall.environmentTarget(
    vararg options: String,
    allowWorkingDirectory: Boolean,
): Pair<String, EnvironmentOperation.StatFile> {
    val query = request.queryParameters
    val allowed = setOf("environmentId", "path", *options) + if (allowWorkingDirectory) setOf("workingDirectory") else emptySet()
    for ((name, values) in query.entries()) {
        if (name !in allowed || values.size != 1) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Unexpected or repeated environment file parameter.")
        }
    }
    fun required(name: String) = query[name]?.takeIf { it.isNotBlank() && '\u0000' !in it }
        ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected $name.")
    return required("environmentId") to EnvironmentOperation.StatFile(required("path"), query["workingDirectory"])
}

private suspend fun RoutingCall.respondNotRegularFile(
    observation: BusinessObservation,
    message: String,
) = respondEnvironmentError(observation, BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, buildJsonObject {
    put("category", "environment_not_a_file")
    put("message", message)
})

private suspend fun RoutingCall.respondEnvironmentError(
    observation: BusinessObservation,
    code: BusinessErrorCode,
    details: kotlinx.serialization.json.JsonElement,
) {
    val error = BusinessError(code, observation.requestId, BusinessEffect.NotApplied, details)
    try {
        respondEnvironmentJson(observation, HttpStatusCode.fromValue(code.status), BusinessError.serializer(), error)
    } finally {
        observation.finishFailure(BusinessRejected(code, BusinessEffect.NotApplied), error, code.status)
    }
}

private suspend fun <T> RoutingCall.respondEnvironmentJson(
    observation: BusinessObservation, status: HttpStatusCode, serializer: KSerializer<T>, value: T,
) {
    val bytes = BusinessJson.encode(serializer, value).encodeToByteArray()
    observation.respond(this, bytes.size.toLong()) { respondBytes(bytes, ContentType.Application.Json, status) }
}

private fun RoutingCall.fileMetadata(stat: FileStat) {
    response.header(EnvironmentFilePathHeader, stat.canonicalPath.encodeURLParameter())
    response.header(EnvironmentFileSizeHeader, checkNotNull(stat.sizeBytes).toString())
}

private fun FileStat.metadataVersion(): String? {
    // Do not claim an unchanged version if the device cannot supply a modification time.
    val modified = lastModifiedNanos ?: return null
    val fields = listOf(canonicalPath, fileKey, modified.toString(), checkNotNull(sizeBytes).toString())
    val input = fields.joinToString("") { field -> if (field == null) "-" else "${field.length}:$field" }
    return MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray()).toHexString()
}

private fun RoutingCall.tooLarge(stat: FileStat): Nothing {
    fileMetadata(stat)
    rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "File exceeds the requested byte limit.")
}

private suspend fun RoutingCall.streamEnvironmentFile(
    gateway: EnvironmentFileSystem,
    target: EnvironmentOperation.StatFile,
    stat: FileStat,
    size: Long,
    maxBytes: Long?,
    previewLimit: Long?,
    version: String?,
    observation: BusinessObservation,
) = supervisorScope {
    val call = this@streamEnvironmentFile
    val zeroLength = previewLimit != null && size > checkNotNull(maxBytes)
    val ready = CompletableDeferred<Unit>()
    val writer = CompletableDeferred<ByteWriteChannel>()
    fun FileStat.matchesStat(): Boolean =
        canonicalPath == stat.canonicalPath && sizeBytes == size &&
            (version == null || (lastModifiedNanos == stat.lastModifiedNanos && fileKey == stat.fileKey))
    val body = async<RemoteExecutionResult.Failure?> {
        val raw = gateway.readFileStream(
            target.path,
            target.workingDirectory,
            length = if (zeroLength) 0L else null,
            maxBytes = maxBytes,
        ) { chunk, count ->
            check(!zeroLength) { "Unexpected file content for zero-length preview read." }
            ready.complete(Unit)
            val channel = writer.await()
            try {
                channel.writeFully(chunk, 0, count)
                channel.flush()
            } catch (failure: Exception) {
                observation.observeWriteFailure(failure)
                throw failure
            }
        }
        if (!ready.isCompleted && raw is RemoteExecutionResult.Failure) return@async raw
        when (val result = raw.requireValue()) {
            is FileReadOutcome.TooLarge -> {
                if (previewLimit != null) {
                    val actualSize = result.stat.sizeBytes
                    check(actualSize != null && (actualSize > previewLimit || (zeroLength && result.stat.matchesStat()))) {
                        "Environment file changed between stat and read."
                    }
                }
                call.tooLarge(result.stat)
            }
            is FileReadOutcome.RevisionMismatch -> error("Unconditional file read rejected.")
            is FileReadOutcome.Completed -> check(
                !zeroLength && result.stat.matchesStat() && result.bytesTransferred == size &&
                    (result.stat.sha256 == null || result.stat.sha256 == result.sha256),
            ) { "Environment file changed between stat and read." }
        }
        null
    }
    suspend fun ByteWriteChannel.finishBody() {
        // E3 compares the streamed receipt to both the producer and the daemon before returning.
        body.await()
        currentCoroutineContext().ensureActive()
        try {
            flushAndClose()
        } catch (failure: Exception) {
            observation.observeWriteFailure(failure)
            throw failure
        }
    }
    try {
        // Preserve business errors before the first byte, including a rejected or empty read.
        val failure = select<RemoteExecutionResult.Failure?> {
            ready.onAwait { null }
            body.onAwait { it }
        }
        if (failure != null) {
            currentCoroutineContext().ensureActive()
            if (!ready.isCompleted && !call.response.isCommitted) {
                when ((failure.state as? RemoteCallState.FailedToolError)?.code) {
                    FileReadError.NotFound -> rejectBusiness(BusinessErrorCode.NOT_FOUND, failure.agentFacingMessage)
                    FileReadError.NotRegular -> {
                        call.respondNotRegularFile(
                            observation,
                            failure.agentFacingMessage.protectDiagnosticCredentials().boundDiagnostic(512),
                        )
                        return@supervisorScope
                    }
                    else -> Unit
                }
            }
            failure.requireValue()
        }
        call.fileMetadata(stat)
        if (version != null) call.response.header(EnvironmentFileVersionHeader, version)
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(HttpHeaders.ContentDisposition, "attachment")
        observation.observeTransport(call, currentCoroutineContext().job)
        observation.respond(call, size, writeOnly = false) {
            // Content-Length would let a client finish before the daemon's digest arrives.
            call.respondBytesWriter(contentType = ContentType.Application.OctetStream) {
                writer.complete(this)
                try {
                    finishBody()
                } catch (cause: Throwable) {
                    runCatching { call.abortBusinessTransport(cause) }.onFailure { abortFailure ->
                        if (cause !is StorageHandoff) cause.addSuppressed(abortFailure)
                    }
                    cancel(cause)
                    throw cause
                }
            }
            // Some engines return after scheduling the writer. Keep the transfer alive through its receipt.
            body.await()
        }
    } finally {
        body.cancel()
    }
}
