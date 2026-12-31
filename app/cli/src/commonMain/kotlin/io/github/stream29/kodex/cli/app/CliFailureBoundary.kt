package io.github.stream29.kodex.cli.app

import kotlinx.coroutines.CancellationException

internal inline fun runCliSafely(
    reportFailure: (Throwable) -> Unit,
    output: (String) -> Unit,
    execute: () -> Int,
): Int = try {
    execute()
} catch (_: CancellationException) {
    130
} catch (usage: CliStdinUsageException) {
    val detail = usage.message?.takeIf(String::isNotBlank)?.redactCliDiagnostic()
        ?: "Invalid standard input usage."
    output("Error: $detail")
    2
} catch (failure: Throwable) {
    try {
        reportFailure(failure)
    } catch (_: Throwable) {
        // The original terminal diagnostic and status must survive a broken logger.
    }
    output("Unable to run Kodex: ${failure.cliDiagnostic()}")
    1
}
