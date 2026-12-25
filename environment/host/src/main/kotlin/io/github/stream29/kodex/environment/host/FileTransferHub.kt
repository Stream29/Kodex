package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.identity.currentUser
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

public enum class FileTransferDirection { AgentPush, AgentPull }

internal class FileTransferRequest(
    val transferId: String = UUID.randomUUID().toString(),
    val callId: ExecutionCallId = ExecutionCallId("call_${UUID.randomUUID()}"),
)

/** Body is present only for a fully verified [FileReadOutcome.Completed]. */
public class RemoteFileBytes internal constructor(public val outcome: FileReadOutcome, public val bytes: ByteArray?)

public class FileTransferLimitExceeded(maxBytes: Long) : IOException("File transfer exceeds the $maxBytes-byte limit.")

public class FileTransferHub internal constructor(
    private val streams: BoundedByteStreamFactory,
    private val owners: EnvironmentOwnerDirectory,
    private val diagnostics: EnvironmentDiagnostics,
    private val lifetime: Duration = 5.minutes,
) {
    public suspend fun claim(
        transferId: String,
        environmentId: EnvironmentId?,
        direction: FileTransferDirection,
    ): BoundedByteStream.Claim {
        if (environmentId == null) return BoundedByteStream.Claim.Forbidden
        // Check the bound identity first: even an offline foreign environment must get 403.
        val result = streams.claim("file:$transferId", environmentId.value, direction.name)
        if (result !is BoundedByteStream.Claim.Accepted) return result
        val endpoint = result.endpoint
        val current = try {
            owners.current(environmentId)
        } catch (cause: Throwable) {
            endpoint.abortFileTransfer(cause)
            throw cause
        }
        if (current?.generation?.value == endpoint.generation) return result
        endpoint.cancel()
        return BoundedByteStream.Claim.Gone
    }

    internal suspend fun openReadStream(
        environmentId: EnvironmentId,
        maxBytes: Long?,
        dispatch: suspend (FileTransferRequest) -> RemoteExecutionResult<FileReadOutcome>,
        sink: suspend (ByteArray, Int) -> Unit,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteExecutionResult<FileReadOutcome> = execute(
        environmentId, FileTransferDirection.AgentPush, maxBytes, null, expectedGeneration,
    ) { endpoint, request ->
        // Drain while the call is pending: the daemon waits for PUT before returning Completed.
        val body = async { transferBody { endpoint.drainFile(null) { sink(it, it.size) } } }
        try {
            val result = dispatch(request)
            when (val outcome = (result as? RemoteExecutionResult.Success)?.value) {
                is FileReadOutcome.Completed -> {
                    if (body.await() != receipt(outcome.bytesTransferred, outcome.sha256)) {
                        throw IOException("HTTP file body does not match the daemon's reported byte count and SHA-256.")
                    }
                }
                null -> Unit
                else -> if (endpoint.isClaimed()) throw IOException("Daemon sent a body despite rejecting the read.")
            }
            result
        } finally {
            body.cancel()
        }
    }

    internal suspend fun openWriteStream(
        environmentId: EnvironmentId,
        maxBytes: Long?,
        contentLength: Long?,
        dispatch: suspend (FileTransferRequest) -> RemoteExecutionResult<FileWriteOutcome>,
        source: suspend () -> ByteReadChannel,
    ): RemoteExecutionResult<FileWriteOutcome> = execute(
        environmentId, FileTransferDirection.AgentPull, maxBytes, contentLength,
    ) { endpoint, request ->
        val body = async {
            transferBody {
                endpoint.awaitClaimed()
                val input = source()
                try {
                    endpoint.sendFile(input, maxBytes, contentLength)
                } finally {
                    input.cancel(null)
                }
                endpoint.awaitCompletion()
            }
        }
        try {
            val result = dispatch(request)
            when (val outcome = (result as? RemoteExecutionResult.Success)?.value) {
                is FileWriteOutcome.Written -> {
                    if (body.await() != receipt(outcome.bytesWritten, outcome.sha256)) {
                        // CreateNew writes directly; Overwrite/IfMatch publish by atomic move before Written.
                        throw IOException("Byte count or SHA-256 mismatch after Written. Destination contents unknown; verify before retrying.")
                    }
                }
                is FileWriteOutcome.Conflict -> if (endpoint.isClaimed()) body.await() else Unit
                null -> Unit
            }
            result
        } finally {
            body.cancel()
        }
    }

    private suspend fun <T> execute(
        environmentId: EnvironmentId,
        direction: FileTransferDirection,
        maxBytes: Long?,
        contentLength: Long?,
        expectedGeneration: ConnectionGeneration? = null,
        run: suspend CoroutineScope.(BoundedByteStream, FileTransferRequest) -> RemoteExecutionResult<T>,
    ): RemoteExecutionResult<T> {
        require(maxBytes == null || maxBytes >= 0) { "File transfer byte cap must be nonnegative." }
        require(contentLength == null || contentLength in 0..(maxBytes ?: Long.MAX_VALUE)) { "Invalid file length." }
        fun failure(state: RemoteCallState) =
            RemoteExecutionResult.Failure(state, environmentId, formatRemoteCallFailureForAgent(environmentId, state))
        return try {
            val owner = owners.current(environmentId)?.takeIf { it.permits(currentUser()) } ?: return failure(
                expectedGeneration?.let { expectedGenerationNotDispatched(environmentId, it, currentGeneration = null) }
                    ?: RemoteCallState.FailedNotDispatched(
                        NotDispatchedReason.EnvironmentOffline,
                        "No active environment connection.",
                    ),
            )
            if (expectedGeneration != null && owner.generation != expectedGeneration) {
                return failure(expectedGenerationNotDispatched(environmentId, expectedGeneration, owner.generation))
            }
            val request = FileTransferRequest()
            val writes = direction == FileTransferDirection.AgentPull
            val endpoint = streams.create(
                "file:${request.transferId}", environmentId.value, direction.name, owner.generation.value,
                creatorWrites = writes, ttl = lifetime,
                metadata = (if (writes) contentLength else maxBytes)?.toString().orEmpty(),
            )
            try {
                withTimeoutOrNull(lifetime) {
                    endpoint.watchFileTransfer { run(endpoint, request) }
                } ?: failure(RemoteCallState.FailedToolError("Remote file transfer timed out.", "FILE_TRANSFER_TIMEOUT"))
            } catch (cause: Throwable) {
                endpoint.abortFileTransfer(cause)
                throw cause
            }.also { endpoint.cancel() }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: FileTransferLimitExceeded) {
            // The producer never sent a verified EOF, so an IfMatch upload cannot publish its staging file.
            val code = if (direction == FileTransferDirection.AgentPull) "FILE_TRANSFER_LIMIT_EXCEEDED" else "FILE_TRANSFER_FAILED"
            failure(RemoteCallState.FailedToolError(diagnostics.describe(cause), code))
        } catch (cause: IOException) {
            failure(RemoteCallState.FailedToolError(diagnostics.describe(cause), "FILE_TRANSFER_FAILED"))
        }
    }

    internal suspend fun readBytesBounded(
        maxBytes: Long,
        read: suspend (suspend (ByteArray, Int) -> Unit) -> RemoteExecutionResult<FileReadOutcome>,
    ): RemoteExecutionResult<RemoteFileBytes> {
        require(maxBytes in 0..Int.MAX_VALUE.toLong()) { "Byte array reads require a valid JVM array size limit." }
        val body = ByteArrayOutputStream()
        return when (val result = read { bytes, count ->
            if (body.size().toLong() + count > maxBytes) throw FileTransferLimitExceeded(maxBytes)
            body.write(bytes, 0, count)
        }) {
            is RemoteExecutionResult.Success -> RemoteExecutionResult.Success(
                RemoteFileBytes(result.value, if (result.value is FileReadOutcome.Completed) body.toByteArray() else null),
            )
            is RemoteExecutionResult.Failure -> result
        }
    }

    internal suspend fun <T> writeBytes(
        bytes: ByteArray,
        maxBytes: Long,
        write: suspend (suspend () -> ByteReadChannel) -> T,
    ): T {
        require(bytes.size <= maxBytes) { "Write body exceeds the $maxBytes-byte limit." }
        return write { ByteReadChannel(bytes) }
    }
}

// A separately cancelled source/sink must interrupt the pending WS call too.
private suspend fun <T> transferBody(block: suspend () -> T): T = try {
    block()
} catch (cause: CancellationException) {
    currentCoroutineContext().ensureActive()
    throw IOException("File data channel cancelled.", cause)
}

/** Also interrupt a stalled external source/sink, which might never enter another Redis operation. */
public suspend fun <T> BoundedByteStream.watchFileTransfer(block: suspend CoroutineScope.() -> T): T = coroutineScope {
    val watcher = launch { awaitCancellation() }
    try {
        block()
    } finally {
        watcher.cancel()
    }
}

public suspend fun BoundedByteStream.abortFileTransfer(cause: Throwable) {
    runCatching { cancel() }.onFailure(cause::addSuppressed)
}

public suspend fun BoundedByteStream.sendFile(
    input: ByteReadChannel,
    maxBytes: Long?,
    contentLength: Long?,
    mapReadFailure: (Throwable) -> Throwable = { it },
) {
    if (maxBytes != null && contentLength != null && contentLength > maxBytes) throw FileTransferLimitExceeded(maxBytes)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(chunkBytes)
    var transferred = 0L
    while (true) {
        val remaining = (contentLength ?: maxBytes ?: Long.MAX_VALUE) - transferred
        val read = try {
            input.readAvailable(buffer, 0, minOf(buffer.size.toLong() - 1, remaining).toInt() + 1)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            throw mapReadFailure(cause)
        }
        if (read < 0) {
            input.closedCause?.let { cause ->
                if (cause is CancellationException || cause !is Exception) throw cause
                throw mapReadFailure(cause)
            }
            break
        }
        if (read == 0) continue
        if (maxBytes != null && read > maxBytes - transferred) throw FileTransferLimitExceeded(maxBytes)
        if (read > remaining) throw IOException("File exceeds the declared Content-Length.")
        digest.update(buffer, 0, read)
        send(if (read == buffer.size) buffer else buffer.copyOf(read))
        transferred += read
    }
    if (contentLength != null && transferred != contentLength) throw IOException("File ended before the declared Content-Length.")
    finish(receipt(transferred, HexFormat.of().formatHex(digest.digest())))
}

public suspend fun BoundedByteStream.drainFile(contentLength: Long?, sink: suspend (ByteArray) -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    var transferred = 0L
    var last: ByteArray? = null
    val expected = consume { bytes ->
        digest.update(bytes)
        transferred += bytes.size
        if (contentLength != null && transferred > contentLength) throw IOException("File exceeds the declared Content-Length.")
        // An HTTP client can finish at Content-Length without waiting for EOF. Hold just the last chunk.
        if (transferred == contentLength) last = bytes else sink(bytes)
    }
    val actual = receipt(transferred, HexFormat.of().formatHex(digest.digest()))
    if (actual != expected || (contentLength != null && transferred != contentLength)) {
        throw IOException("File transfer byte count or SHA-256 mismatch.")
    }
    last?.let { sink(it) }
    return actual
}

private fun receipt(count: Long, sha256: String): String = "$count:$sha256"
