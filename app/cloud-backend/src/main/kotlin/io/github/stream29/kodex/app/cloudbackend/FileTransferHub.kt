package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private const val TransferChunkBytes = 8 * 1024
internal const val FileTransferWindowBytes = 256 * 1024
private const val TransferChunkCount = FileTransferWindowBytes / TransferChunkBytes

internal enum class FileTransferDirection { AgentPush, AgentPull }

internal data class FileTransferReceipt(val bytes: Long, val sha256: String)

/** Body is present only for a fully verified [FileReadOutcome.Completed]. */
public class RemoteFileBytes internal constructor(public val outcome: FileReadOutcome, public val bytes: ByteArray?)

internal class FileTransferLimitExceeded(maxBytes: Long) : IOException("File transfer exceeds the $maxBytes-byte limit.")

internal class FileTransferSlot(
    val transferId: String,
    val environmentId: EnvironmentId,
    val callId: ExecutionCallId,
    val direction: FileTransferDirection,
    private val maxBytes: Long?,
    val expiresAt: Instant,
) {
    private val pipe = ByteChannel(autoFlush = true)
    // Credit includes the chunk currently handed to the sink, not just bytes queued in the pipe.
    // Ktor's internal ByteChannel limit is not configurable.
    private val credit = Channel<Unit>(TransferChunkCount).apply {
        repeat(TransferChunkCount) { check(trySend(Unit).isSuccess) }
    }
    private val chunks = Channel<Int>(TransferChunkCount)
    val claimed = CompletableDeferred<Unit>()
    val httpCompleted = CompletableDeferred<FileTransferReceipt>()
    val failure = CompletableDeferred<Throwable>()
    private val httpAbort = CompletableDeferred<Unit>()

    fun abort(cause: Throwable) {
        if (!failure.complete(cause)) return
        pipe.cancel(cause)
        val cancelled = CancellationException("File transfer aborted.", cause)
        chunks.cancel(cancelled)
        credit.cancel(cancelled)
        httpAbort.completeExceptionally(cause)
    }

    suspend fun <T> withHttpTransfer(block: suspend () -> T): T = coroutineScope {
        val job = coroutineContext.job
        val abort = httpAbort.invokeOnCompletion { cause ->
            if (cause != null) job.cancel(CancellationException("File transfer aborted.", cause))
        }
        try {
            block()
        } finally {
            abort.dispose()
        }
    }

    suspend fun copyFrom(input: ByteReadChannel, contentLength: Long? = null): FileTransferReceipt {
        if (contentLength != null && maxBytes != null && contentLength > maxBytes) {
            throw FileTransferLimitExceeded(maxBytes)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(TransferChunkBytes)
        var transferred = 0L
        while (true) {
            credit.receive()
            // Probe at most one byte beyond the cap, without overflowing a Long-sized cap.
            val remaining = (maxBytes ?: Long.MAX_VALUE) - transferred
            val read = input.readAvailable(buffer, 0, minOf(buffer.size.toLong() - 1, remaining).toInt() + 1)
            if (read < 0) {
                credit.send(Unit)
                input.closedCause?.let { throw it }
                break
            }
            if (read == 0) {
                credit.send(Unit)
                continue
            }
            if (read > remaining) throw FileTransferLimitExceeded(checkNotNull(maxBytes))
            digest.update(buffer, 0, read)
            pipe.writeFully(buffer, 0, read)
            chunks.send(read)
            transferred += read
        }
        if (contentLength != null && contentLength != transferred) {
            throw IOException("File transfer length did not match the declared Content-Length.")
        }
        return FileTransferReceipt(transferred, HexFormat.of().formatHex(digest.digest()))
    }

    suspend fun finishBody() {
        pipe.flushAndClose()
        chunks.close()
    }

    /** [sink] may use the buffer only until it returns. */
    suspend fun drainTo(sink: suspend (buffer: ByteArray, size: Int) -> Unit): FileTransferReceipt {
        val buffer = ByteArray(TransferChunkBytes)
        val digest = MessageDigest.getInstance("SHA-256")
        var transferred = 0L
        for (size in chunks) {
            pipe.readFully(buffer, 0, size)
            digest.update(buffer, 0, size)
            sink(buffer, size)
            transferred += size
            credit.send(Unit)
        }
        failure.getCompletedOrNull()?.let { throw it }
        return FileTransferReceipt(transferred, HexFormat.of().formatHex(digest.digest()))
    }

    private suspend fun CompletableDeferred<Throwable>.getCompletedOrNull(): Throwable? =
        if (isCompleted) await() else null
}

internal class FileTransferHub(
    private val clock: Clock,
    private val lifetime: Duration = 5.minutes,
) {
    private val slots = ConcurrentHashMap<String, FileTransferSlot>()

    sealed interface Claim {
        data class Accepted(val slot: FileTransferSlot) : Claim
        data object Forbidden : Claim
        data object Gone : Claim
        data object WrongDirection : Claim
    }

    suspend fun <T> withTransfer(
        environmentId: EnvironmentId,
        direction: FileTransferDirection,
        maxBytes: Long?,
        timeout: () -> T,
        run: suspend (FileTransferSlot) -> T,
    ): T {
        require(maxBytes == null || maxBytes >= 0) { "File transfer byte cap must be nonnegative." }
        val id = UUID.randomUUID().toString()
        val slot = FileTransferSlot(
            id, environmentId, ExecutionCallId("call_${UUID.randomUUID()}"), direction, maxBytes, clock.now() + lifetime,
        )
        check(slots.putIfAbsent(id, slot) == null)
        return try {
            withTimeoutOrNull(lifetime) { run(slot) } ?: timeout()
        } finally {
            slots.remove(id, slot)
        }
    }

    fun claim(transferId: String, environmentId: EnvironmentId?, direction: FileTransferDirection): Claim {
        val slot = slots[transferId] ?: return Claim.Gone
        if (environmentId != slot.environmentId) return Claim.Forbidden
        if (clock.now() >= slot.expiresAt || slot.failure.isCompleted) return Claim.Gone
        if (direction != slot.direction) return Claim.WrongDirection
        return if (slot.claimed.complete(Unit)) Claim.Accepted(slot) else Claim.Gone
    }

    suspend fun openReadStream(
        environmentId: EnvironmentId,
        maxBytes: Long?,
        dispatch: suspend (FileTransferSlot) -> RemoteExecutionResult<FileReadOutcome>,
        sink: suspend (ByteArray, Int) -> Unit,
    ): RemoteExecutionResult<FileReadOutcome> = execute(environmentId, FileTransferDirection.AgentPush, maxBytes, dispatch) { slot, call ->
        // Keep draining during dispatch, so a large HTTP PUT never deadlocks against WS completion.
        val consumed = async {
            try {
                slot.drainTo(sink)
            } catch (cause: Throwable) {
                slot.abort(cause)
                null
            }
        }
        try {
            val result = slot.awaitOrFail(call)
            val outcome = (result as? RemoteExecutionResult.Success)?.value
            if (outcome is FileReadOutcome.Completed) {
                val pushed = slot.awaitOrFail(slot.httpCompleted)
                pushed.requireMatch(outcome.bytesTransferred, outcome.sha256)
                // There is no successful consumer EOF until both channels agree.
                slot.finishBody()
                if (consumed.await() != pushed) {
                    val cause = if (slot.failure.isCompleted) slot.failure.await() else null
                    throw IOException("File consumer did not receive the verified body.", cause)
                }
            } else if (outcome != null && slot.claimed.isCompleted) {
                throw IOException("Daemon transferred a file despite rejecting the read precondition.")
            }
            result
        } finally {
            consumed.cancel()
        }
    }

    suspend fun openWriteStream(
        environmentId: EnvironmentId,
        maxBytes: Long?,
        dispatch: suspend (FileTransferSlot) -> RemoteExecutionResult<FileWriteOutcome>,
        source: suspend () -> ByteReadChannel,
    ): RemoteExecutionResult<FileWriteOutcome> = execute(environmentId, FileTransferDirection.AgentPull, maxBytes, dispatch) { slot, call ->
        val producer = launch {
            slot.claimed.await()
            try {
                val input = source()
                try {
                    slot.copyFrom(input)
                    slot.finishBody()
                } finally {
                    input.cancel(null)
                }
            } catch (cause: Throwable) {
                slot.abort(cause)
            }
        }
        try {
            val result = slot.awaitOrFail(call)
            when (val outcome = (result as? RemoteExecutionResult.Success)?.value) {
                is FileWriteOutcome.Written -> slot.awaitOrFail(slot.httpCompleted).requireMatch(outcome.bytesWritten, outcome.sha256)
                is FileWriteOutcome.Conflict -> if (slot.claimed.isCompleted) slot.awaitOrFail(slot.httpCompleted) else Unit
                null -> Unit
            }
            result
        } finally {
            producer.cancel()
        }
    }

    private suspend fun <T> execute(
        environmentId: EnvironmentId,
        direction: FileTransferDirection,
        maxBytes: Long?,
        dispatch: suspend (FileTransferSlot) -> RemoteExecutionResult<T>,
        run: suspend kotlinx.coroutines.CoroutineScope.(FileTransferSlot, Deferred<RemoteExecutionResult<T>>) -> RemoteExecutionResult<T>,
    ): RemoteExecutionResult<T> = try {
        withTransfer(environmentId, direction, maxBytes, timeout = {
            fileFailure(environmentId, "FILE_TRANSFER_TIMEOUT", "Remote file transfer timed out.")
        }) { slot ->
            coroutineScope {
                val call = async { dispatch(slot) }
                try {
                    run(slot, call)
                } finally {
                    slot.abort(IOException("File transfer is no longer active."))
                    call.cancel() // executeDispatchCall propagates this to the socket-owned call.
                }
            }
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: IOException) {
        fileFailure(environmentId, "FILE_TRANSFER_FAILED", cause.businessDiagnostic())
    }

    suspend fun readBytesBounded(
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

    suspend fun <T> writeBytes(
        bytes: ByteArray,
        maxBytes: Long,
        write: suspend (suspend () -> ByteReadChannel) -> T,
    ): T {
        require(bytes.size <= maxBytes) { "Write body exceeds the $maxBytes-byte limit." }
        return write { ByteReadChannel(bytes) }
    }
}

private suspend fun <T> FileTransferSlot.awaitOrFail(completion: Deferred<T>): T = select {
    failure.onAwait { throw IOException("File data transfer failed.", it) }
    completion.onAwait { it }
}

private fun FileTransferReceipt.requireMatch(expectedBytes: Long, expectedSha256: String) {
    if (bytes != expectedBytes || sha256 != expectedSha256) {
        throw IOException("HTTP file body does not match the daemon's reported byte count and SHA-256.")
    }
}

private fun fileFailure(environmentId: EnvironmentId, code: String, message: String): RemoteExecutionResult.Failure {
    val state = RemoteCallState.FailedToolError(message, code)
    return RemoteExecutionResult.Failure(state, environmentId, formatRemoteCallFailureForAgent(environmentId, state))
}
