package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessSession
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray

// Reserve the envelope (including the escaped call ID) and allow six JSON bytes per input byte.
internal const val MaxOneShotOutputBytes = (DefaultEnvironmentMaxFrameBytes - 2_048) / 6

@OptIn(NativeProcessAdapterApi::class)
internal suspend fun runOneShotCommand(
    timeoutMillis: Long,
    maxOutputBytes: Int,
    start: suspend () -> ProcessSession,
    warn: (String) -> Unit,
): OneShotCommandOutput {
    var process: ProcessSession? = null
    var setupCancellation: CancellationException? = null
    var cleanupFailure: Throwable? = null
    var timedOut = false
    val capture = OneShotPrefix(maxOutputBytes)
    val out = Buffer()
    val err = Buffer()
    val outputResult: OneShotCommandOutput

    fun recordCleanup(next: Throwable) {
        val first = cleanupFailure
        if (first == null) cleanupFailure = next
        else first.addSuppressedOnce(next)
    }

    var thrown: Throwable? = null
    try {
        val code = withTimeoutOrNull(timeoutMillis) {
            val started = try {
                start()
            } catch (cancelled: CancellationException) {
                // Rethrow untouched so only a genuine timeout of this scope maps to timedOut=true
                // while preserving any cleanup errors carried on startup cancellation.
                setupCancellation = cancelled
                throw cancelled
            }
            process = started
            try {
                started.stdin.close()
            } catch (cancelled: CancellationException) {
                setupCancellation = cancelled
                throw cancelled
            }
            var drained = false
            try {
                val output = async { capture.drain(started.stdout, out) }
                val errors = async { capture.drain(started.stderr, err) }
                val exit = started.exitCode
                awaitAll(output, errors, exit)
                drained = true
                val exitCode = exit.await()
                if (started is NativeManagedProcessSession) {
                    val callerJob = currentCoroutineContext()[Job]
                    started.requestNaturalRelease { callerJob?.isActive != false }
                    // Wait for natural sealing/reap before finally calls closeAndJoin() (which claims Terminate).
                    started.awaitRelease().exceptionOrNull()?.let(::recordCleanup)
                    started.checkDeliverable()?.let {
                        throw it.reason ?: IllegalStateException("One-shot process terminated before release.")
                    }
                }
                exitCode
            } catch (cancelled: CancellationException) {
                ensureActive()
                throw IllegalStateException("One-shot process observation was cancelled", cancelled)
            } finally {
                if (!drained) {
                    // Unblock the pipes before the timeout scope waits for its readers.
                    coroutineContext.cancelChildren()
                    try {
                        started.close()
                    } catch (failure: Exception) {
                        recordCleanup(failure)
                    }
                }
            }
        }
        if (code == null) {
            timedOut = true
            // Both readers have stopped (or never started). Commit any read bytes.
            capture.commit(out)
            capture.commit(err)
        }
        outputResult = capture.result(code)
    } catch (failure: Throwable) {
        thrown = failure
        throw failure
    } finally {
        val acquired = process
        if (acquired != null) {
            withContext(NonCancellable) {
                try {
                    acquired.closeAndJoin()
                } catch (failure: Exception) {
                    recordCleanup(failure)
                }
            }
        }
        val activeFailure = thrown
        if (activeFailure != null) {
            cleanupFailure?.let { activeFailure.addSuppressedOnce(it) }
        }
    }

    try {
        currentCoroutineContext().ensureActive()
    } catch (cancelled: CancellationException) {
        cleanupFailure?.let { cancelled.addSuppressedOnce(it) }
        if (timedOut) {
            setupCancellation?.let { attachNonCancellationErrors(cancelled, it) }
        }
        throw cancelled
    }

    val warned = mutableListOf<Throwable>()
    fun warnCleanup(error: Throwable) {
        if (warned.any { it === error }) return
        warned.add(error)
        if (error !is CancellationException) {
            runCatching { warn("Warning: one-shot process cleanup failed (${error::class.simpleName ?: "Exception"})") }
        }
        for (suppressed in error.suppressedExceptions) warnCleanup(suppressed)
    }
    if (timedOut) {
        setupCancellation?.let(::warnCleanup)
    }
    cleanupFailure?.let(::warnCleanup)
    return outputResult
}

private fun attachNonCancellationErrors(
    target: Throwable,
    source: Throwable,
    visited: MutableList<Throwable> = mutableListOf(),
) {
    if (visited.any { it === source }) return
    visited.add(source)
    if (source !is CancellationException) {
        target.addSuppressedOnce(source)
        return
    }
    for (suppressed in source.suppressedExceptions) {
        attachNonCancellationErrors(target, suppressed, visited)
    }
}

private fun Throwable.addSuppressedOnce(next: Throwable) {
    if (next === this || containsSuppressed(next) || next.containsSuppressed(this)) return
    addSuppressed(next)
}

private fun Throwable.containsSuppressed(target: Throwable): Boolean {
    val visited = mutableListOf(this)
    var index = 0
    while (index < visited.size) {
        val current = visited[index++]
        for (child in current.suppressedExceptions) {
            if (child === target) return true
            if (visited.none { it === child }) visited.add(child)
        }
    }
    return false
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
