package io.github.stream29.kodex.cli.app

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.usePinned
import io.github.stream29.kodex.cli.app.logininterop.kodex_login_is_terminal
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import platform.posix.ferror
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.stderr
import platform.posix.stdin
import platform.posix.stdout

@OptIn(ExperimentalForeignApi::class)
internal fun printCliMessage(message: String, error: Boolean) {
    if (error) fputs("$message\n", stderr) else println(message)
}

@OptIn(ExperimentalForeignApi::class)
internal fun cliStdinIsTerminal(): Boolean = kodex_login_is_terminal() != 0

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

internal fun readCliStdinTextStrict(limit: Int): String =
    readCliStdin(limit).readByteArray().decodeToString(throwOnInvalidSequence = true)

@OptIn(ExperimentalForeignApi::class)
private fun readCliStdin(limit: Int): Buffer = memScoped {
    val chunkSize = 8192
    val buffer = allocArray<ByteVar>(chunkSize)
    val out = Buffer()
    while (true) {
        val requested = minOf(chunkSize.toLong(), limit + 1L - out.size).toInt()
        val readCount = fread(buffer, 1u, requested.convert(), stdin).toInt()
        if (readCount > 0) {
            require(out.size + readCount <= limit) { "Input exceeds $limit bytes." }
            out.write(buffer.readBytes(readCount))
        }
        if (readCount < requested) {
            if (ferror(stdin) != 0) error("Failed to read from standard input.")
            break
        }
    }
    out
}
