package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_end
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_requested
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The forwarded command or TUI startup owns the handler until the next host takes over. */
internal suspend fun withCliInterrupt(block: suspend () -> Int): Int =
    withStartupInterrupt { block() }

internal class CliStartupInterrupted : CancellationException("Interrupted at the terminal.")

@OptIn(ExperimentalForeignApi::class)
internal class CliInterruptActive(private val isActive: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CliInterruptActive>

    val interrupted: Boolean get() = isActive() && kodex_cli_interrupt_requested() != 0
}

@OptIn(ExperimentalForeignApi::class)
internal suspend fun <T> withStartupInterrupt(block: suspend (release: () -> Unit) -> T): T = coroutineScope {
    check(kodex_cli_interrupt_begin() != 0) { "Could not register the CLI interrupt handler." }
    val command = coroutineContext.job
    val watcher = launch {
        // The native signal handler only sets a flag; coroutine cancellation is not signal-safe.
        while (kodex_cli_interrupt_requested() == 0) delay(50)
        command.cancel(CliStartupInterrupted())
    }
    var released = false
    fun release() {
        if (!released) {
            released = true
            watcher.cancel()
            kodex_cli_interrupt_end()
        }
    }
    try {
        withContext(CliInterruptActive { !released }) { block(::release) }
    } finally {
        release()
    }
}
