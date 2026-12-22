package io.github.stream29.kodex.utils.processclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal actual fun writeHandoffStderrDiagnostic(line: String) {
    runCatching {
        System.err.print(line)
        System.err.flush()
    }
}

public actual suspend fun runHandoffLauncher(command: ProcessCommand): Int {
    currentCoroutineContext().ensureActive()
    return withContext(processIo) {
        currentCoroutineContext().ensureActive()
        command.runJvmHandoffLauncher()
    }
}

private suspend fun ProcessCommand.runJvmHandoffLauncher(): Int {
    val builder = toProcessBuilder()
    builder.redirectInput(ProcessBuilder.Redirect.from(jvmNullDevice()))
    builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
    builder.redirectError(ProcessBuilder.Redirect.DISCARD)

    var process: Process? = null
    var observedExit: Int? = null
    var primaryFailure: Throwable? = null
    val tracker = HandoffCleanupTracker()

    try {
        currentCoroutineContext().ensureActive()
        process = try {
            builder.start()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (failure: Throwable) {
            throw ProcessException("Failed to start handoff launcher (${failure::class.simpleName ?: "Throwable"}).")
        }
        observedExit = awaitProcessExit(process)
    } catch (failure: Throwable) {
        primaryFailure = failure
    } finally {
        val started = process
        if (started != null) {
            withContext(NonCancellable) {
                if (observedExit == null) {
                    val aliveAtStart = started.isAlive
                    val terminated = if (aliveAtStart) {
                        tracker.attempt("terminate-root") { started.destroyForcibly() }
                    } else {
                        true
                    }
                    if (!terminated) tracker.markUnconfirmed("terminate-root")
                    val exited = if (terminated || !started.isAlive) {
                        tracker.attempt("await-exit") { awaitProcessExit(started) }
                    } else {
                        false
                    }
                    if (!exited) tracker.markUnconfirmed("await-exit")
                }
                tracker.attempt("close-stdin") { started.outputStream.close() }
                tracker.attempt("close-stdout") { started.inputStream.close() }
                tracker.attempt("close-stderr") { started.errorStream.close() }
            }
        }
    }

    val unconfirmedMessage = "JVM handoff launcher termination or exit wait could not be confirmed."
    val primary = primaryFailure
    if (primary != null) {
        throw tracker.finalizeFailure(primary, unconfirmedMessage)
    }
    return tracker.finalizeSuccess(checkNotNull(observedExit), unconfirmedMessage)
}

private fun jvmNullDevice(): File =
    if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
        File("NUL")
    } else {
        File("/dev/null")
    }
