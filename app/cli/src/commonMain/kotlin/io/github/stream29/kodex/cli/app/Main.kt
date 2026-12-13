package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliParseResult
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
        runCliSafely(reportFailure = { logCliFailure(it, home) }, output = { printCliMessage(it, true) }) {
            dispatchCli(
                arguments = args.asList(),
                output = { message, error ->
                    writeCliText(if (message.endsWith('\n')) message else "$message\n", error)
                },
                remoteOutput = ::writeCliText,
                remote = CliRemote(
                    protocolVersion = GeneratedKodexApplicationVersion,
                    env = ::environmentVariable,
                    withInterrupt = ::withCliInterrupt,
                ),
            ) { command, stdin ->
                runLocalCommand(command, stdin, home)
            }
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

private suspend fun runLocalCommand(
    command: CliParseResult.ParsedCommand,
    stdin: String?,
    home: Path,
): Int = when (command.staticId) {
    CliCommandId.Tui -> {
        withStartupInterrupt { releaseInterrupt ->
            val config = resolveTuiCloudBackendConfig(command.backend.asHttpTarget(), home, preflight = { url, token ->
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
        0
    }
    CliCommandId.Web, CliCommandId.App -> {
        val window = command.staticId == CliCommandId.App
        val requestedEngine = when (command.arguments.option("--engine")) {
            "chrome" -> LocalAppEngine.Chrome
            "system" -> LocalAppEngine.System
            else -> LocalAppEngine.Default
        }
        val engine = if (window) resolveLocalAppEngine(requestedEngine) else requestedEngine
        runDesktopFrontendWithLogin(command.backend.asHttpTarget(), home, window, engine)
    }
    CliCommandId.ConfigLogin, CliCommandId.ConfigStatus, CliCommandId.ConfigLogout ->
        executeCliConfigCommand(command, stdin, defaultHome = { home })
    CliCommandId.DaemonRegister, CliCommandId.DaemonRun -> executeCliDaemonCommand(command, stdin)
    CliCommandId.DaemonEnroll -> executeCliDaemonEnrollCommand(command)
    else -> error("Not a local CLI command: ${command.staticId}")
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
