package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.io.files.Path
import kotlin.system.exitProcess

public actual fun main(args: Array<String>) {
    initializeCliLogging()
    val result = runBlocking(CliCoroutineExceptionLogger + CliLauncherRecovery(args.asList())) {
        val home = KodexHome
        dispatchCli(
            arguments = args.asList(),
            output = ::printCliMessage,
            forward = { arguments ->
                runCliSafely(reportFailure = { logCliFailure(it, home) }, output = { printCliMessage(it, true) }) {
                    forwardCli(
                        arguments = arguments,
                        env = ::environmentVariable,
                        tty = cliStdinIsTerminal(),
                        readStdin = { readCliStdinTextStrict(CliWireProtocol.MaxStdinBytes).ifEmpty { null } },
                        output = ::writeCliText,
                        withHttp = { block -> withCliInterrupt { withCliHttpClient(block) } },
                    )
                }
            },
        ) { command ->
            runLeafCommand(command, home)
        }
    }
    if (result != 0) exitProcess(result)
}

internal fun initializeCliLogging() {
    KotlinLoggingConfiguration.logStartupMessage = false
    // macOS defaults to DarwinLoggerFactory, which warns on direct configuration.
    KotlinLoggingConfiguration.loggerFactory = DirectLoggerFactory
    KotlinLoggingConfiguration.direct.logLevel = Level.OFF
}

private suspend fun runLeafCommand(
    command: KodexLeafCommand,
    home: Path,
): Int {
    var result = 0
    return runCliSafely(
        reportFailure = { logCliFailure(it, home) },
        output = { printCliMessage(it, true) },
    ) {
        when (command) {
            is TuiCommand -> {
                withStartupInterrupt { releaseInterrupt ->
                    val config = resolveTuiCloudBackendConfig(command.backend.resolve(), home, preflight = { url, token ->
                        retryTuiStartup { preflightCloudBackendSession(url, token) }
                    })
                    if (SystemCoroutineFileSystem.exists(home)) {
                        initializeTuiLogging(resolveCliLoggingHome(home)) { it == processId() }
                    }
                    retryTuiStartup { started ->
                        withCloudNativeBusinessClient(config.backendUrl, config.token, multiplexSubscriptions = true) { http ->
                            withFrontendApplication(httpFrontendServices(http), backendUrl = config.backendUrl) { application ->
                                started()
                                releaseInterrupt()
                                runTuiApplication(application)
                            }
                        }
                    }
                }
            }
            is WebCommand, is AppCommand -> {
                val resolvedEngine = when (command) {
                    is AppCommand -> resolveLocalAppEngine(
                        when (command.engine) {
                            CliAppEngine.Default -> LocalAppEngine.Default
                            CliAppEngine.Chrome -> LocalAppEngine.Chrome
                            CliAppEngine.System -> LocalAppEngine.System
                        },
                    )
                    is WebCommand -> LocalAppEngine.Default
                }
                val target = when (command) {
                    is WebCommand -> command.backend.resolve()
                    is AppCommand -> command.backend.resolve()
                }
                result = runDesktopFrontendWithLogin(target, home, window = command is AppCommand, engine = resolvedEngine)
            }
            is ConfigLeafCommand -> {
                result = executeCliConfigCommand(command, defaultHome = { home })
            }
            is DaemonLeafCommand -> {
                result = executeCliDaemonCommand(command, output = ::printCliMessage)
            }
            is DaemonEnrollCommand -> {
                result = executeCliDaemonEnrollCommand(command, output = ::printCliMessage)
            }
        }
        result
    }
}

/** Retries only before the TUI takes ownership of the terminal, not after it has started. */
internal suspend fun <T> retryTuiStartup(
    output: (String) -> Unit = { printCliMessage(it, true) },
    attempt: suspend (started: () -> Unit) -> T,
): T {
    var seconds = 1L
    var started = false
    while (true) {
        try {
            return attempt { started = true }
        } catch (failure: Exception) {
            if (started || failure is kotlinx.coroutines.CancellationException) throw failure
            val temporary = generateSequence<Throwable>(failure) { it.cause?.takeUnless { cause -> cause === it } }
                .any { it is TemporaryCloudPreflightFailure || it.isRetryableFrontendReadFailure() }
            if (!temporary) throw failure
            output("${failure.cliDiagnostic()}\nRetrying in ${seconds}s (Ctrl-C to cancel).")
            delay(seconds * 1_000)
            seconds = (seconds * 2).coerceAtMost(15)
        }
    }
}
