package io.github.stream29.kodex.cli.app

import kotlinx.coroutines.CancellationException

internal fun String.withFailureDiagnostic(failure: Throwable?): String =
    failure?.message?.takeIf { it.isNotBlank() }?.let { "$this $it" } ?: this

internal inline fun runCliSafely(
    reportFailure: (Throwable) -> Unit,
    output: (String) -> Unit,
    execute: () -> Int,
): Int = try {
    execute()
} catch (_: CancellationException) {
    130
} catch (failure: Throwable) {
    try {
        reportFailure(failure)
    } catch (_: Throwable) {
        // The original terminal diagnostic and status must survive a broken logger.
    }
    output("Unable to run Kodex: " + (failure.message ?: "operation failed"))
    1
}
