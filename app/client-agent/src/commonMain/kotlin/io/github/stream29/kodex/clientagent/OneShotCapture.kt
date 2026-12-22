package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray

// Reserve the envelope (including the escaped call ID) and allow six JSON bytes per input byte.
internal const val MaxOneShotOutputBytes = (DefaultEnvironmentMaxFrameBytes - 2_048) / 6

internal suspend fun ProcessSession.captureOneShot(
    timeoutMillis: Long,
    maxOutputBytes: Int,
    warn: (String) -> Unit,
): OneShotCommandOutput {
    var captured = false
    var cleanupFailure: Exception? = null
    val result = CoroutineCloseable {
        try {
            closeAndJoin()
        } catch (failure: Exception) {
            val first = cleanupFailure
            if (first == null) cleanupFailure = failure else if (first !== failure) first.addSuppressed(failure)
        }
        // With no result, use attaches cleanup failure to the original failure or cancellation.
        if (!captured) cleanupFailure?.let { throw it }
    }.use {
        try {
            stdin.close()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Closing one-shot stdin was cancelled", cancelled)
        }
        val capture = OneShotPrefix(maxOutputBytes)
        val out = Buffer()
        val err = Buffer()
        val code = withTimeoutOrNull(timeoutMillis) {
            var drained = false
            try {
                val output = async { capture.drain(stdout, out) }
                val errors = async { capture.drain(stderr, err) }
                val exit = exitCode
                awaitAll(output, errors, exit)
                drained = true
                exit.await()
            } catch (cancelled: CancellationException) {
                ensureActive()
                throw IllegalStateException("One-shot process observation was cancelled", cancelled)
            } finally {
                if (!drained) {
                    // Unblock the pipes before the timeout scope waits for its readers.
                    coroutineContext.cancelChildren()
                    try {
                        close()
                    } catch (failure: Exception) {
                        cleanupFailure = failure
                    }
                }
            }
        }
        if (code == null) {
            // Both readers have stopped. A read may have succeeded just before cancellation at the lock.
            capture.commit(out)
            capture.commit(err)
        }
        capture.result(code).also { captured = true }
    }
    val failure = cleanupFailure
    try {
        currentCoroutineContext().ensureActive()
    } catch (cancelled: CancellationException) {
        if (failure != null && failure !== cancelled) cancelled.addSuppressed(failure)
        throw cancelled
    }
    if (failure != null) {
        runCatching { warn("Warning: one-shot process cleanup failed (${failure::class.simpleName ?: "Exception"})") }
    }
    return result
}

private class OneShotPrefix(private val limit: Int) {
    private val mutex = Mutex()
    private val bytes = Buffer()
    private var truncated = false

    suspend fun drain(source: CoroutineRawSource, pending: Buffer) {
        val context = currentCoroutineContext()
        while (true) {
            context.ensureActive()
            val count = try {
                source.readAtMostTo(pending, 8_192L)
            } catch (failure: Exception) {
                pending.clear()
                context.ensureActive()
                throw failure
            }
            if (count < 0) return
            if (count > 0) mutex.withLock { commit(pending) }
        }
    }

    fun commit(pending: Buffer) {
        val keep = minOf(pending.size, limit - bytes.size)
        if (keep > 0) bytes.write(pending, keep)
        if (pending.size > 0) {
            truncated = true
            pending.clear()
        }
    }

    fun result(code: Int?) = OneShotCommandOutput(
        exitCode = code,
        output = bytes.readByteArray().decodeToString(),
        timedOut = code == null,
        outputTruncated = truncated,
    )
}
