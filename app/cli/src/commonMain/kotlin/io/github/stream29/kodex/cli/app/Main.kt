package io.github.stream29.kodex.cli.app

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
    val outputHandler: (String) -> Unit = if (command.isToolCommand) {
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
                val config = resolveCloudBackendConfig(command.backend.resolve())
                if (SystemCoroutineFileSystem.exists(home)) {
                    initializeTuiLogging(resolveCliLoggingHome(home)) { it == processId() }
                }
                withCloudRpcClient(config.backendUrl, config.token) { connection ->
                    withFrontendApplication(connection, cwd) { application ->
                        runTuiApplication(application)
                    }
                }
            }
            is KodexToolLeafCommand -> {
                result = invokeTool(command)
            }
        }
        result
    }
}
