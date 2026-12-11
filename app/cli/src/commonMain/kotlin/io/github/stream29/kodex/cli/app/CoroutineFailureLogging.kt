package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.io.files.Path

/** Logs otherwise-unobserved failures from CLI-owned root coroutine scopes. */
internal val CliCoroutineExceptionLogger: CoroutineExceptionHandler = createCliCoroutineExceptionHandler()

internal fun createCliCoroutineExceptionHandler(
    home: () -> Path = { KodexHome },
    reportFailure: (Throwable, Path) -> Unit = ::logCliFailure,
    stderrOutput: (String) -> Unit = { printCliMessage(it, true) },
): CoroutineExceptionHandler = CoroutineExceptionHandler { context, failure ->
    val directActive = KotlinLoggingConfiguration.direct.logLevel != Level.OFF
    if (directActive) {
        CliLogger.error { "Unhandled CLI coroutine failure in $context\n${failure.cliDiagnostic(stack = true)}" }
    }
    runCatching { reportFailure(failure, home()) }
    if (!directActive) {
        stderrOutput("Unhandled CLI coroutine failure: ${failure.cliDiagnostic()}")
    }
}

private val CliLogger by lazy {
    KotlinLogging.logger {}
}
