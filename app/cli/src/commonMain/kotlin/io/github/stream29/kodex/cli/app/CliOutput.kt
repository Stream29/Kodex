package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_free
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_getcwd
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_interrupt_requested
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_write_status
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.ferror
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.fwrite
import platform.posix.size_t
import platform.posix.stderr
import platform.posix.stdout

@OptIn(ExperimentalForeignApi::class)
internal fun printCliMessage(message: String, error: Boolean) {
    if (error) fputs("$message\n", stderr) else println(message)
}

@OptIn(ExperimentalForeignApi::class)
internal fun printDaemonStatus(message: String, error: Boolean) {
    // A short manager query can complete before the interrupt watcher's first poll.
    if (kodex_cli_interrupt_requested() != 0) throw CliStartupInterrupted()
    val bytes = (if (message.endsWith('\n')) message else "$message\n").encodeToByteArray()
    bytes.usePinned {
        check(kodex_cli_write_status(it.addressOf(0), bytes.size, if (error) 1 else 0) != 0) {
            "Could not write daemon status."
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun writeCliText(text: String, error: Boolean): Boolean {
    if (text.isEmpty()) return true
    val stream = if (error) stderr else stdout
    val bytes = text.encodeToByteArray()
    val expected: size_t = bytes.size.convert()
    val written: size_t = bytes.usePinned {
        fwrite(it.addressOf(0), 1u, expected, stream)
    }
    val flushed = fflush(stream)
    val failed = ferror(stream)
    return written == expected && flushed == 0 && failed == 0
}

@OptIn(ExperimentalForeignApi::class)
internal fun cliCurrentWorkingDirectory(): String? {
    val raw = kodex_cli_getcwd() ?: return null
    return try {
        raw.toKString().takeIf(String::isNotEmpty)
    } finally {
        kodex_cli_free(raw)
    }
}
