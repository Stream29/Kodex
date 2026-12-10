package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_end
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_requested
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Only the forwarded command owns this handler; local hosts retain their own terminal lifecycle. */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun withCliInterrupt(block: suspend () -> Int): Int = coroutineScope {
    check(kodex_cli_interrupt_begin() != 0) { "Could not register the CLI interrupt handler." }
    val command = coroutineContext.job
    val watcher = launch {
        // The native signal handler only sets a flag; coroutine cancellation is not signal-safe.
        while (kodex_cli_interrupt_requested() == 0) delay(50)
        command.cancel()
    }
    try {
        block()
    } finally {
        watcher.cancel()
        kodex_cli_interrupt_end()
    }
}
