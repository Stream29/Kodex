package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_free
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_getcwd
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.fwrite
import platform.posix.stderr
import platform.posix.stdout

@OptIn(ExperimentalForeignApi::class)
internal fun printCliMessage(message: String, error: Boolean) {
    if (error) fputs("$message\n", stderr) else println(message)
}

@OptIn(ExperimentalForeignApi::class)
internal fun writeCliText(text: String, error: Boolean) {
    if (text.isEmpty()) return
    val stream = if (error) stderr else stdout
    val bytes = text.encodeToByteArray()
    bytes.usePinned {
        fwrite(it.addressOf(0), 1u, bytes.size.convert(), stream)
    }
    fflush(stream)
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
