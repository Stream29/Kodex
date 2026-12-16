package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.WorkspaceFileContentPath
import io.github.stream29.kodex.backend.http.WorkspaceFilePathHeader
import io.github.stream29.kodex.backend.http.WorkspaceFileSha256Header
import io.github.stream29.kodex.backend.http.WorkspaceFileSizeHeader
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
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

internal fun CloudBusinessRoutes.registerWorkspaceContent(currentHub: () -> EnvironmentConnectionHub?) {
    val files = CloudWorkspaceFiles(currentHub)
    binary("WorkspaceFileRead", WorkspaceFileContentPath, HttpMethod.Get) { observation ->
        val (id, target) = workspaceTarget("maxBytes")
        val limit = request.queryParameters["maxBytes"]?.let {
            BusinessDecimal.longOrNull(it)?.takeIf { n -> n > 0 }
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected a positive maxBytes.")
        }
        val gateway = files.gateway(id)
        // E3 only returns the canonical path after the body. Stat reads metadata, never file contents.
        val stat = observation.measure(BusinessStage.Daemon) { gateway.statFile(target).requireValue() }
        if (!stat.exists) rejectBusiness(BusinessErrorCode.NOT_FOUND)
        if (!stat.readable || stat.kind != FileKind.File) {
            rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, "Expected a readable file.")
        }
        val size = checkNotNull(stat.sizeBytes)
        if (limit != null && size > limit) tooLarge(stat)
        streamWorkspaceFile(gateway, target, stat, size, limit, observation)
    }
    binary("WorkspaceFileWrite", WorkspaceFileContentPath, HttpMethod.Put) { observation ->
        val (id, target) = workspaceTarget("expectedSha256")
        val expected = request.queryParameters["expectedSha256"]
        if (expected == null || expected.length != 64 || expected.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected a lowercase SHA-256 revision.")
        }
        val headers = request.headers
        if (!headers.getAll(HttpHeaders.ContentType)?.singleOrNull().equals("application/octet-stream", true) ||
            headers.getAll(HttpHeaders.ContentEncoding)?.let { !it.singleOrNull().equals("identity", true) } == true
        ) rejectBusiness(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, "Expected identity application/octet-stream.")
        val length = headers.getAll(HttpHeaders.ContentLength)?.let {
            it.singleOrNull()?.toLongOrNull()?.takeIf { n -> n >= 0 }
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected one non-negative Content-Length.")
        }
        val gateway = files.gateway(id)
        val result = observation.measure(BusinessStage.Daemon) {
            gateway.writeFileStream(
                target.path, FileWriteCondition.IfMatch(expected), target.workingDirectory,
                contentLength = length, source = { receiveChannel() },
            ).requireValue(sideEffecting = true)
        }
        when (result) {
            is FileWriteOutcome.Conflict -> rejectBusiness(BusinessErrorCode.WORKSPACE_FILE_CONFLICT, result.reason.name)
            is FileWriteOutcome.Written -> {
                response.header(WorkspaceFileSha256Header, result.sha256)
                observation.respond(this, 0) { respond(HttpStatusCode.NoContent) }
            }
        }
    }
}

private fun RoutingCall.workspaceTarget(option: String): Pair<String, EnvironmentOperation.StatFile> {
    val query = request.queryParameters
    val allowed = setOf("environmentId", "path", "workingDirectory", option)
    for ((name, values) in query.entries()) {
        if (name !in allowed || values.size != 1) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Unexpected or repeated workspace file parameter.")
        }
    }
    fun required(name: String) = query[name]?.takeUnless(String::isBlank)
        ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected $name.")
    return required("environmentId") to EnvironmentOperation.StatFile(required("path"), query["workingDirectory"])
}

private fun RoutingCall.fileMetadata(stat: FileStat) {
    response.header(WorkspaceFilePathHeader, stat.canonicalPath.encodeURLParameter())
    response.header(WorkspaceFileSizeHeader, checkNotNull(stat.sizeBytes).toString())
}

private fun RoutingCall.tooLarge(stat: FileStat): Nothing {
    fileMetadata(stat)
    rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE, "File exceeds the requested byte limit.")
}

private suspend fun RoutingCall.streamWorkspaceFile(
    gateway: RemoteEnvironmentExecutionGateway,
    target: EnvironmentOperation.StatFile,
    stat: FileStat,
    size: Long,
    limit: Long?,
    observation: BusinessObservation,
) = supervisorScope {
    val call = this@streamWorkspaceFile
    val ready = CompletableDeferred<Unit>()
    val writer = CompletableDeferred<ByteWriteChannel>()
    val body = async {
        val result = gateway.readFileStream(target.path, target.workingDirectory, maxBytes = limit) { chunk, count ->
            ready.complete(Unit)
            val channel = writer.await()
            channel.writeFully(chunk, 0, count)
            channel.flush()
        }.requireValue()
        when (result) {
            is FileReadOutcome.TooLarge -> call.tooLarge(result.stat)
            is FileReadOutcome.RevisionMismatch -> error("Unconditional workspace read rejected.")
            is FileReadOutcome.Completed -> check(
                result.stat.canonicalPath == stat.canonicalPath && result.bytesTransferred == size &&
                    result.stat.sizeBytes == size && (result.stat.sha256 == null || result.stat.sha256 == result.sha256),
            ) { "Workspace file changed between stat and read." }
        }
    }
    suspend fun ByteWriteChannel.finishBody() {
        // E3 compares the streamed receipt to both the producer and the daemon before returning.
        body.await()
        currentCoroutineContext().ensureActive()
        flushAndClose()
    }
    try {
        // Preserve business errors before the first byte, including a rejected or empty read.
        select<Unit> {
            ready.onAwait { }
            body.onAwait { }
        }
        call.fileMetadata(stat)
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(HttpHeaders.ContentDisposition, "attachment")
        observation.observeTransport(call, currentCoroutineContext().job)
        observation.respond(call, size) {
            // Content-Length would let a client finish before the daemon's digest arrives.
            call.respondBytesWriter(contentType = ContentType.Application.OctetStream) {
                writer.complete(this)
                try {
                    finishBody()
                } catch (cause: Throwable) {
                    runCatching { call.abortBusinessTransport(cause) }.onFailure(cause::addSuppressed)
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
