@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_stdin_binary_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_stdin_binary_end
import io.github.stream29.kodex.cli.app.logininterop.kodex_stdin_read
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val CliLocalPasswordStdinLimitBytes: Int = 64 * 1024
internal const val CliSqlStdinLimitBytes: Int = 64 * 1024
internal const val CliDefaultTextStdinLimitBytes: Int = 1024 * 1024

private val CliStdinInput = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.CliStdinInput")
private const val CliStdinChunkBytes: Int = 8192
private const val CliStdinMaxBackoffMillis: Long = 50L

/**
 * Typed usage-level failure (exit code 2) for `--stdin` and text-slot validation/reading.
 * Error messages must never embed stdin payload or secret text.
 */
internal open class CliStdinUsageException(message: String) : IllegalArgumentException(message)

internal class CliStdinLimitExceededException(
    val limitBytes: Int,
) : CliStdinUsageException("Input exceeds $limitBytes bytes.")

internal class CliStdinInvalidUtf8Exception :
    CliStdinUsageException("Input must be valid UTF-8.")

/**
 * Reads standard input (fd 0) once to EOF as strict UTF-8 without trimming trailing newlines.
 * Reads at most `limit + 1` raw bytes. Disables terminal echo when `secret` is true on a TTY
 * and scrubs secret byte buffers before returning or throwing.
 * On Windows, switches non-console inputs to binary mode and restores the previous mode on exit.
 */
internal suspend fun readCliStdinText(limit: Int, secret: Boolean): String {
    require(limit in 0 until Int.MAX_VALUE) { "Input limit must be between 0 and ${Int.MAX_VALUE - 1} bytes." }
    currentCoroutineContext().ensureActive()
    return withContext(CliStdinInput) {
        val tty = cliStdinIsTerminal()
        if (secret && tty) {
            withCliStdinEchoDisabled { readCliStdinStrict(limit = limit, tty = true, secret = true) }
        } else {
            readCliStdinStrict(limit = limit, tty = tty, secret = secret)
        }
    }
}

/**
 * Strips at most one trailing CRLF or LF for local password file/stdin inputs (`config login`,
 * `daemon register`), preserving leading/trailing spaces and any additional line breaks.
 */
internal fun stripSingleTrailingLineBreak(rawText: String): String =
    if (rawText.endsWith("\r\n")) rawText.dropLast(2) else rawText.removeSuffix("\n")

internal suspend fun readCliLocalPasswordStdin(): String =
    stripSingleTrailingLineBreak(readCliStdinText(limit = CliLocalPasswordStdinLimitBytes, secret = true))

/**
 * Normalizes provider API key text matching existing `llm add-*` / `llm update` consumers.
 */
internal fun normalizeCliProviderApiKeyText(rawText: String): String = rawText.trim()

private suspend fun readCliStdinStrict(limit: Int, tty: Boolean, secret: Boolean): String {
    // Windows CRT text mode treats Ctrl+Z as EOF and translates CRLF.
    // Keep text mode only for an actual interactive console; pipes and files use raw bytes.
    val previousMode = if (tty) {
        null
    } else {
        kodex_stdin_binary_begin().also {
            check(it >= 0) { "Could not open standard input in binary mode." }
        }
    }
    var failure: Throwable? = null
    try {
        return readCliStdinBytesStrict(limit = limit, tty = tty, secret = secret)
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        if (previousMode != null && kodex_stdin_binary_end(previousMode) == 0) {
            val restoreFailure = IllegalStateException("Could not restore standard input mode.")
            if (failure != null) failure.addSuppressed(restoreFailure) else throw restoreFailure
        }
    }
}

private suspend fun readCliStdinBytesStrict(limit: Int, tty: Boolean, secret: Boolean): String {
    val maxBytes = limit + 1
    var buffer = ByteArray(minOf(maxBytes, CliStdinChunkBytes))
    var total = 0
    var backoffMillis = 1L
    val interrupt = currentCoroutineContext()[CliInterruptActive]
    try {
        while (true) {
            checkCliStdinActive(interrupt)
            if (total == buffer.size) {
                val nextSize = minOf(maxBytes.toLong(), buffer.size.toLong() * 2L).toInt()
                val grown = buffer.copyOf(nextSize)
                if (secret) buffer.fill(0)
                buffer = grown
            }
            val requested = minOf(CliStdinChunkBytes, buffer.size - total)
            val readCount = buffer.usePinned { pinned ->
                kodex_stdin_read(pinned.addressOf(total), requested, if (tty) 0 else 1)
            }
            when {
                readCount > 0 -> {
                    total += readCount
                    if (total > limit) {
                        throw CliStdinLimitExceededException(limit)
                    }
                    backoffMillis = 1L
                }
                readCount == 0 -> {
                    checkCliStdinActive(interrupt)
                    break
                }
                readCount == -2 || readCount == -3 -> {
                    checkCliStdinActive(interrupt)
                }
                readCount == -4 -> {
                    checkCliStdinActive(interrupt)
                    delay(backoffMillis)
                    backoffMillis = (backoffMillis * 2L).coerceAtMost(CliStdinMaxBackoffMillis)
                }
                else -> {
                    throw IllegalStateException("Failed to read from standard input.")
                }
            }
        }
        return try {
            buffer.decodeToString(startIndex = 0, endIndex = total, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw CliStdinInvalidUtf8Exception()
        }
    } finally {
        if (secret) buffer.fill(0)
    }
}

private suspend fun checkCliStdinActive(interrupt: CliInterruptActive?) {
    currentCoroutineContext().ensureActive()
    if (interrupt?.interrupted == true) throw CliStartupInterrupted()
}
