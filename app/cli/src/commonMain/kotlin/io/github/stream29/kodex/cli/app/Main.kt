package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_clear_launch_value
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_free
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_launch_value
import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentNativeLaunchInput
import io.github.stream29.kodex.clientagent.ClientAuthClearResult
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchReturn
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.LauncherDaemonAutoUpdateHandoffEnvVar
import io.github.stream29.kodex.env.protocol.LauncherDaemonFailedCoreSha256EnvVar
import io.github.stream29.kodex.env.protocol.LauncherDaemonReturnEnvVar
import io.github.stream29.kodex.env.protocol.LauncherDaemonTargetEnvVar
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.system.exitProcess

private val Sha256HexPattern = Regex("[0-9a-f]{64}")

@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
public actual fun main(args: Array<String>) {
    val launchValues = try {
        captureLaunchEnvironment()
    } catch (_: Exception) {
        writeCliText("Unable to capture and clear the Kodex launcher environment.\n", true)
        exitProcess(1)
    }
    initializeCliLogging()
    var restartInput: ClientAgentNativeLaunchInput? = null
    var outputFailed = false
    fun writeResult(text: String, error: Boolean): Boolean {
        val written = writeCliText(text, error)
        if (!written) outputFailed = true
        return written
    }
    fun writeResultLine(message: String, error: Boolean) {
        writeResult(if (message.endsWith('\n')) message else "$message\n", error)
    }
    val status = isDaemonStatusInvocation(args)
    val context = if (status) {
        CoroutineExceptionHandler { _, _ -> printCliMessage("Unable to query daemon status.", true) }
    } else CliCoroutineExceptionLogger + CliLauncherRecovery(args.asList())
    val result = runBlocking(context) {
        runCliSafely(reportFailure = { if (!status) logCliFailure(it, KodexHome) }, output = { printCliMessage(it, true) }) {
            dispatchCli(
                arguments = args.asList(),
                output = if (status) ::printDaemonStatus else ::writeResultLine,
                remoteOutput = ::writeResult,
                remote = CliRemote(
                    protocolVersion = GeneratedKodexApplicationVersion,
                    env = ::environmentVariable,
                    withInterrupt = ::withCliInterrupt,
                ),
            ) { command ->
                val nativeLaunch = when (command.id) {
                    LocalCliCommandId.DaemonRun, LocalCliCommandId.DaemonEnroll -> launchValues.daemonInput(command.id)
                    else -> null
                }
                val exit = runLocalCommand(command, ::writeResult, nativeLaunch)
                if (exit == DaemonAutoUpdateRestartExitCode && command.daemonAutoUpdateHandoff(nativeLaunch)) {
                    restartInput = nativeLaunch
                }
                exit
            }
        }
    }.let { if (it == 0 && outputFailed) 1 else it }
    val restart = restartInput
    if (restart != null && result == DaemonAutoUpdateRestartExitCode) {
        if (Platform.osFamily == OsFamily.WINDOWS) {
            exitProcess(DaemonAutoUpdateRestartExitCode)
        }
        val launcher = restart.launcherBin?.takeIf {
            it.isNotEmpty() && Path(it).isAbsolute && it.none { ch -> ch == '\u0000' || ch == '\n' || ch == '\r' }
        }
        if (launcher == null) {
            writeCliText(
                "Unable to restart Kodex daemon after auto-update: KODEX_LAUNCHER_BIN is missing or not an absolute path.\n",
                true,
            )
            exitProcess(1)
        }
        val launchReturn = when (val target = restart.target) {
            is DaemonLaunchTarget.Run -> {
                val sha = restart.coreSha256?.takeIf { Sha256HexPattern.matches(it) }
                if (sha == null) {
                    writeCliText(
                        "Unable to restart Kodex daemon after auto-update: KODEX_CORE_SHA256 is missing or invalid.\n",
                        true,
                    )
                    exitProcess(1)
                }
                Json.encodeToString(
                    DaemonLaunchReturn.serializer(),
                    DaemonLaunchReturn(target = target, previousCoreSha256 = sha),
                )
            }
            null -> null
            is DaemonLaunchTarget.Enroll -> {
                writeCliText(
                    "Unable to restart Kodex daemon after auto-update: invalid launch target for daemon run.\n",
                    true,
                )
                exitProcess(1)
            }
        }
        try {
            val status = handoffProcess(
                launcher,
                args.asList(),
                mapOf(
                    "KODEX_LAUNCHER_FORCE_UPDATE" to null,
                    "KODEX_LAUNCHER_RETRIED" to null,
                    "KODEX_LAUNCHER_RETRY_BACKEND_URL" to null,
                    LauncherDaemonTargetEnvVar to null,
                    LauncherDaemonAutoUpdateHandoffEnvVar to null,
                    LauncherDaemonFailedCoreSha256EnvVar to null,
                    LauncherDaemonReturnEnvVar to launchReturn,
                ),
            )
            if (status != 0) exitProcess(status)
            return
        } catch (failure: Exception) {
            writeCliText("Unable to restart Kodex daemon after auto-update: ${failure.cliDiagnostic()}\n", true)
            exitProcess(1)
        }
    }
    if (result != 0) exitProcess(result)
}

/** Capture before any command can spawn children. Only the launcher consumes the return value. */
@OptIn(ExperimentalForeignApi::class)
private fun captureLaunchEnvironment(): Map<String, String?> = memScoped {
    val oneShot = listOf(
        LauncherDaemonTargetEnvVar,
        LauncherDaemonReturnEnvVar,
        "KODEX_CORE_SHA256",
        "KODEX_BACKEND_ORIGIN_HASH",
        LauncherDaemonAutoUpdateHandoffEnvVar,
        LauncherDaemonFailedCoreSha256EnvVar,
    )
    val ok = alloc<IntVar>()
    val snapshot = (oneShot + "KODEX_LAUNCHER_BIN").associateWith { name ->
        val raw = kodex_cli_launch_value(name, ok.ptr)
        check(ok.value != 0)
        try {
            raw?.toKString()
        } finally {
            if (raw != null) kodex_cli_free(raw)
        }
    }
    for (name in oneShot) check(kodex_cli_clear_launch_value(name) != 0)
    snapshot
}

private fun Map<String, String?>.daemonInput(commandId: LocalCliCommandId): ClientAgentNativeLaunchInput =
    ClientAgentNativeLaunchInput(
        target = this[LauncherDaemonTargetEnvVar]?.let {
            try {
                Json.decodeFromString<DaemonLaunchTarget>(it)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid Kodex daemon launch target.")
            }
        },
        launcherBin = this["KODEX_LAUNCHER_BIN"],
        coreSha256 = this["KODEX_CORE_SHA256"],
        originHash = this["KODEX_BACKEND_ORIGIN_HASH"],
        windowsHandoffArmed = this[LauncherDaemonAutoUpdateHandoffEnvVar] == "1",
        failedCoreSha256 = if (commandId == LocalCliCommandId.DaemonRun) {
            this[LauncherDaemonFailedCoreSha256EnvVar]
        } else {
            null
        },
    )

private fun isDaemonStatusInvocation(args: Array<String>): Boolean {
    val path = LocalCliCommandId.DaemonStatus.path
    if (args.size < path.size || args[0] != path[0]) return false
    val subcommandIndex = if (args[1] == "--") 2 else 1
    return args.getOrNull(subcommandIndex) == path[1]
}

internal fun initializeCliLogging() {
    KotlinLoggingConfiguration.logStartupMessage = false
    // macOS defaults to DarwinLoggerFactory, which warns on direct configuration.
    KotlinLoggingConfiguration.loggerFactory = DirectLoggerFactory
    KotlinLoggingConfiguration.direct.logLevel = Level.OFF
}

private suspend fun runLocalCommand(
    command: LocalCliCommand,
    writeResult: (String, Boolean) -> Boolean,
    nativeLaunch: ClientAgentNativeLaunchInput?,
): Int {
    val daemonOutput: (String, Boolean) -> Unit = { message, error ->
        if (error) {
            printCliMessage(message, true)
        } else {
            val written = writeResult("$message\n", false)
            if (command.id == LocalCliCommandId.DaemonEnroll && command.arguments.flag("--foreground") &&
                nativeLaunch != null
            ) {
                check(written) { "Enrollment saved, but the receipt could not be written. No handoff attempted." }
            }
        }
    }
    return when (command.id) {
        LocalCliCommandId.Tui -> runLocalTui(KodexHome)
        LocalCliCommandId.ConfigLogin, LocalCliCommandId.ConfigStatus, LocalCliCommandId.ConfigLogout ->
            executeCliConfigCommand(command, writeStdout = { writeResult("$it\n", false) })
        LocalCliCommandId.DaemonStatus -> executeCliDaemonStatus(command)
        LocalCliCommandId.DaemonRegister -> executeCliDaemonCommand(command, output = daemonOutput)
        LocalCliCommandId.DaemonRun ->
            executeCliDaemonCommand(command, output = ::printCliMessage, nativeLaunch = nativeLaunch)
        LocalCliCommandId.DaemonEnroll ->
            executeCliDaemonEnrollCommand(command, output = daemonOutput, nativeLaunch = nativeLaunch)
        else -> error("Not a local CLI command: ${command.id}")
    }
}

private suspend fun runLocalTui(home: Path): Int {
    val login = CliCloudLogin()
    val preflightProtocol: suspend (String) -> Unit = { url ->
        retryTuiStartup { preflightCloudBackendProtocol(url) }
    }
    val preflight: suspend (String, String) -> Unit = { url, token ->
        retryTuiStartup { preflightCloudBackendSession(url, token) }
    }
    var pendingHandoff = resolveTuiSignInHandoff()
    var relogin: Pair<String, Path>? = null
    var loggingInitialized = false
    while (true) {
        val handoff = pendingHandoff
        pendingHandoff = null
        val previous = relogin
        var signingInAgain = previous != null || handoff?.mode == TuiSignInMode.AfterSignOut
        suspend fun launchTui(): Pair<String, Path>? = withStartupInterrupt { releaseInterrupt ->
            val config = when {
                handoff != null -> {
                    val path = resolveClientConfigPath(defaultHome = { home })
                    val signedIn = try {
                        signInTui(
                            url = handoff.backendUrl,
                            path = path,
                            preflightProtocol = preflightProtocol,
                            preflight = preflight,
                            login = login,
                            mode = handoff.mode,
                        )
                    } catch (cancelled: CliLoginCancelled) {
                        if (handoff.mode == TuiSignInMode.AfterSignOut) return@withStartupInterrupt null
                        throw cancelled
                    }
                    signingInAgain = false
                    if (handoff.mode.onlyIfAbsent && signedIn.credentialSource == CloudCredentialSource.Unsaved) {
                        printCliMessage(
                            "The existing local configuration was preserved. This TUI uses the new login without saving it.",
                            true,
                        )
                    }
                    signedIn
                }
                previous == null -> {
                    resolveTuiCloudBackendConfig(
                        home,
                        preflightProtocol = preflightProtocol,
                        preflight = preflight,
                        login = login,
                    )
                }
                else -> {
                    val renewed = signInAfterTuiSignOut(previous.first, previous.second, preflightProtocol, preflight, login)
                        ?: return@withStartupInterrupt null
                    signingInAgain = false
                    if (renewed.credentialSource == CloudCredentialSource.Unsaved) {
                        printCliMessage("The existing local configuration was preserved. This TUI uses the new login without saving it.", true)
                    }
                    renewed
                }
            }
            if (!loggingInitialized && SystemCoroutineFileSystem.exists(home)) {
                initializeTuiLogging(resolveCliLoggingHome(home)) { it == processId() }
                loggingInitialized = true
            }
            val source = config.credentialSource
            val result = retryTuiStartup { started ->
                withCloudNativeBusinessClient(config.backendUrl, config.token) { http ->
                    withFrontendApplication(
                        httpFrontendServices(http, onlineWakeups = emptyFlow(), refreshProfileRole = true),
                        backendUrl = config.backendUrl,
                    ) { application ->
                        started()
                        releaseInterrupt()
                        runTuiApplication(
                            application,
                            localSignInNotice = when (source) {
                                is CloudCredentialSource.File -> "This TUI uses the saved login shared with the CLI."
                                CloudCredentialSource.Environment ->
                                    "This TUI uses $KodexBackendTokenEnvironmentVariable. Unset it and restart to stop using this login."
                                CloudCredentialSource.Unsaved -> "This login was not saved. Close the TUI to stop using it."
                            },
                            signOut = if (source is CloudCredentialSource.File) {
                                {
                                    when (ClientAgentConfigStore.clearSavedClientAuth(source.path, config.backendUrl, config.token)) {
                                        ClientAuthClearResult.Cleared -> TuiSignOutResult.Cleared
                                        ClientAuthClearResult.AlreadyAbsent -> TuiSignOutResult.AlreadyAbsent
                                        ClientAuthClearResult.Replaced -> TuiSignOutResult.Replaced
                                    }
                                }
                            } else null,
                        )
                    }
                }
            }
            if (result == null || source !is CloudCredentialSource.File) return@withStartupInterrupt null
            printCliMessage(
                when (result) {
                    TuiSignOutResult.Cleared -> "Signed out. The saved local login was cleared."
                    TuiSignOutResult.AlreadyAbsent -> "Signed out. The saved local login was already cleared."
                    TuiSignOutResult.Replaced -> "Signed out of this workspace. The replacement local login was preserved."
                },
                true,
            )
            config.backendUrl to source.path
        }
        val signedOut = try {
            launchTui()
        } catch (interrupted: CliStartupInterrupted) {
            if (!signingInAgain) throw interrupted
            return 0
        }
        relogin = signedOut ?: return 0
    }
}

private suspend fun signInAfterTuiSignOut(
    url: String,
    path: Path,
    preflightProtocol: suspend (String) -> Unit,
    preflight: suspend (String, String) -> Unit,
    login: CliCloudLogin,
): CloudBackendConfig? = try {
    val backendUrl = login.promptForBackendUrl(defaultUrl = url)
    signInTui(
        url = backendUrl,
        path = path,
        preflightProtocol = preflightProtocol,
        preflight = preflight,
        login = login,
        mode = TuiSignInMode.AfterSignOut,
    )
} catch (_: CliLoginCancelled) {
    null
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
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val causes = generateSequence<Throwable>(failure) { it.cause?.takeUnless { cause -> cause === it } }
            val business = causes.filterIsInstance<BusinessCallException>().firstOrNull()
            when (business?.reportedError?.code) {
                BusinessErrorCode.UPGRADE_REQUIRED ->
                    throw IllegalStateException("Upgrade Kodex, then restart `kodex tui`.", failure)
                BusinessErrorCode.UNAUTHENTICATED ->
                    throw IllegalStateException("Authentication expired. Run `kodex config login`, then restart `kodex tui`.", failure)
                else -> Unit
            }
            if (started) throw failure
            val temporary = business?.isRetryableFrontendReadFailure()
                ?: causes.any { it is TemporaryCloudPreflightFailure || it.isRetryableFrontendReadFailure() }
            if (!temporary) throw failure
            output("${failure.cliDiagnostic()}\nRetrying in ${seconds}s (Ctrl-C to cancel).")
            delay(seconds * 1_000)
            seconds = (seconds * 2).coerceAtMost(15)
        }
    }
}
