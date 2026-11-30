package io.github.stream29.kodex.cli.app

import dev.kauri.framework.openEmbeddedResource
import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.utils.kodexhome.KodexHome
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.system.exitProcess

public actual fun main(args: Array<String>) {
    initializeCliLogging()
    val result = runBlocking(CliCoroutineExceptionLogger) {
        val home = KodexHome
        dispatchCliWithToolRpc(
            arguments = args.asList(),
            output = ::printCliMessage,
        ) { command, invokeTool ->
            runLeafCommand(command, home, invokeTool)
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
    invokeTool: suspend (KodexToolLeafCommand) -> Int,
): Int {
    var result = 0
    val errorToStderr = command.isToolCommand || command is ConfigLeafCommand || command is DaemonLeafCommand
    val outputHandler: (String) -> Unit = if (errorToStderr) {
        { message -> printCliMessage(message, true) }
    } else {
        ::println
    }
    return runCliSafely(
        backendStart = false,
        processId = ::processId,
        reportFailure = { logCliFailure(it, home) },
        output = outputHandler,
    ) {
        when (command) {
            is TuiCommand -> {
                val cwd = SystemCoroutineFileSystem.resolve(Path("."))
                val config = resolveCloudBackendConfig(command.backend.resolve(), defaultHome = { home })
                if (SystemCoroutineFileSystem.exists(home)) {
                    initializeTuiLogging(resolveCliLoggingHome(home)) { it == processId() }
                }
                withCloudRpcClient(config.backendUrl, config.token) { connection ->
                    withFrontendApplication(connection, cwd) { application ->
                        runTuiApplication(application)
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
                val cwd = SystemCoroutineFileSystem.resolve(Path("."))
                val config = resolveCloudBackendConfig(target, defaultHome = { home })
                val backendLabel = cloudBackendDisplayLabel(config.backendUrl)
                installDesktopSignals()
                withCloudRpcClient(config.backendUrl, config.token) { connection ->
                    withCloudDesktopFrontendHost(
                        connection = connection,
                        workingDirectory = cwd.toString(),
                        backendLabel = backendLabel,
                        openResource = ::openEmbeddedResource,
                        newSecret = ::newDesktopSecret,
                    ) { launchUrl ->
                        result = runLocalWebFrontend(
                            url = launchUrl,
                            window = command is AppCommand,
                            stopRequested = ::desktopStopSignalReceived,
                            engine = resolvedEngine,
                        )
                    }
                }
            }
            is ConfigLeafCommand -> {
                result = executeCliConfigCommand(command, defaultHome = { home })
            }
            is DaemonLeafCommand -> {
                result = executeCliDaemonCommand(command, output = ::printCliMessage)
            }
            is KodexToolLeafCommand -> {
                result = invokeTool(command)
            }
        }
        result
    }
}
