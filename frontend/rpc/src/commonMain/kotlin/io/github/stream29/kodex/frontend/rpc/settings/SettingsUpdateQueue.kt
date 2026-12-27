package io.github.stream29.kodex.frontend.rpc.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal class SettingsUpdateQueue(
    commandScope: CoroutineScope,
    private val reportUnhandled: (Throwable) -> Unit,
) {
    private class SettingsCommand(
        val block: suspend () -> Unit,
        val receipt: CompletableDeferred<Unit>,
    )

    private val commands = Channel<SettingsCommand>(Channel.UNLIMITED, onUndeliveredElement = {
        it.receipt.cancel(CancellationException("The Settings worker stopped before processing this write."))
    })
    private var closed: Boolean = false
    private var terminalFailure: Throwable? = null

    private val worker = commandScope.launch {
        try {
            for (command in commands) {
                try {
                    command.block()
                    command.receipt.complete(Unit)
                } catch (cancellation: CancellationException) {
                    command.receipt.cancel(cancellation)
                    throw cancellation
                } catch (failure: Throwable) {
                    command.receipt.completeExceptionally(failure)
                }
            }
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

    /** Only a cancelled await transfers ownership. A thrown write failure belongs to the caller,
     * even when its job has already been cancelled by the time it resumes. */
    suspend fun write(block: suspend () -> Unit) {
        check(!closed) { "The Settings update queue is closed." }
        if (!worker.isActive) throw IllegalStateException("The Settings update worker stopped.", terminalFailure)
        val receipt = CompletableDeferred<Unit>()
        val result = commands.trySend(SettingsCommand(block, receipt))
        if (result.isFailure) {
            throw IllegalStateException("The Settings update worker stopped.", terminalFailure ?: result.exceptionOrNull())
        }
        try {
            receipt.await()
        } catch (cancelled: CancellationException) {
            receipt.invokeOnCompletion { failure ->
                if (failure != null && failure !is CancellationException) reportUnhandled(failure)
            }
            throw cancelled
        }
    }

    fun close() {
        if (!closed) {
            closed = true
            commands.close()
        }
    }
}
