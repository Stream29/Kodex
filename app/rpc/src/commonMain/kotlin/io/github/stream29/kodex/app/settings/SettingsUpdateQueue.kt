package io.github.stream29.kodex.app.settings

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal class SettingsUpdateQueue(
    commandScope: CoroutineScope,
    private val defaultReportError: ((Throwable) -> Unit)? = null,
) {
    private class SettingsCommand(
        val block: suspend () -> Unit,
        val reportError: ((Throwable) -> Unit)?,
        val receipt: CompletableDeferred<Unit>? = null,
    )

    private val commands = Channel<SettingsCommand>(Channel.UNLIMITED, onUndeliveredElement = {
        it.receipt?.cancel(CancellationException("The Settings worker stopped before processing this write."))
    })
    private var closed: Boolean = false
    private var terminalFailure: Throwable? = null
    var drained: Boolean = false
        private set

    private val worker = commandScope.launch {
        try {
            for (command in commands) {
                try {
                    command.block()
                    command.receipt?.complete(Unit)
                } catch (cancellation: CancellationException) {
                    command.receipt?.cancel(cancellation)
                    throw cancellation
                } catch (failure: Throwable) {
                    if (command.receipt != null) command.receipt.completeExceptionally(failure)
                    else reportFailure(failure, command.reportError, "Failed to persist a Settings update.")
                }
            }
            drained = true
        } finally {
            // Release pending closures even if the parent survives a command-local cancellation.
            commands.cancel()
        }
    }

    init {
        worker.invokeOnCompletion { failure ->
            terminalFailure = failure
            commands.cancel()
        }
    }

    fun submit(
        reportError: ((Throwable) -> Unit)? = null,
        block: suspend () -> Unit,
    ): Boolean {
        if (closed) return false
        try {
            enqueue(SettingsCommand(block, reportError))
        } catch (failure: IllegalStateException) {
            reportFailure(failure, reportError, "Failed to enqueue a Settings update.")
            return false
        }
        return true
    }

    /** Throw the real admission or persistence failure to the one caller that owns its presentation.
     * Cancelling the caller's wait does not cancel an already accepted write. */
    suspend fun write(block: suspend () -> Unit) {
        val receipt = CompletableDeferred<Unit>()
        enqueue(SettingsCommand(block, null, receipt))
        receipt.await()
    }

    fun enqueue(reportError: (Throwable) -> Unit, block: suspend () -> Unit) {
        enqueue(SettingsCommand(block, reportError))
    }

    private fun enqueue(command: SettingsCommand) {
        check(!closed) { "The Settings update queue is closed." }
        if (!worker.isActive) throw IllegalStateException("The Settings update worker stopped.", terminalFailure)
        val result = commands.trySend(command)
        if (result.isFailure) {
            throw IllegalStateException("The Settings update worker stopped.", terminalFailure ?: result.exceptionOrNull())
        }
    }

    private fun reportFailure(failure: Throwable, reportError: ((Throwable) -> Unit)?, message: String) {
        val reporter = reportError ?: defaultReportError
        if (reporter == null) {
            logger.error(failure) { message }
        } else {
            reporter(failure)
        }
    }

    fun close(onClosed: ((drained: Boolean) -> Unit)? = null) {
        if (!closed) {
            closed = true
            commands.close()
        }
        onClosed?.let { callback ->
            worker.invokeOnCompletion {
                callback(drained)
            }
        }
    }
}

private val logger by lazy {
    KotlinLogging.logger {}
}
