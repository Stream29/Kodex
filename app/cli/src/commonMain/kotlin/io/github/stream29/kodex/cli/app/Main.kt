package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentEnrollManagedLaunchContext
import io.github.stream29.kodex.clientagent.ClientAgentEnrollOutcome
import io.github.stream29.kodex.clientagent.ClientAgentManagedLaunchContext
import io.github.stream29.kodex.clientagent.ClientAgentRunOutcome
import io.github.stream29.kodex.clientagent.ClientAuthClearResult
import io.github.stream29.kodex.clientagent.KodexDaemonSupervisorMode
import io.github.stream29.kodex.clientagent.WindowsDaemonChildIntake
import io.github.stream29.kodex.clientagent.WindowsDaemonChildMode
import io.github.stream29.kodex.clientagent.WindowsDaemonChildSession
import io.github.stream29.kodex.clientagent.consumeWindowsDaemonChildSession
import io.github.stream29.kodex.clientagent.runWindowsEnrolledForegroundParent
import io.github.stream29.kodex.clientagent.runWindowsForegroundDaemonParent
import io.github.stream29.kodex.clientagent.runWindowsForegroundEnrollUpgradeParent
import io.github.stream29.kodex.clientagent.verifyWindowsEnrollChildLaunch
import io.github.stream29.kodex.env.protocol.selectDaemonEnrollTarget
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheClearOutcome
import io.github.stream29.kodex.frontend.rpc.cache.WorkspaceCacheSlot
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.system.exitProcess

@OptIn(ExperimentalNativeApi::class)
public actual fun main(args: Array<String>) {
    // Capture and immediately clear KODEX_DAEMON_SUPERVISOR at earliest entry before any dispatch or child spawn.
    val daemonSupervisorMode = try {
        captureAndClearCliDaemonSupervisorMode()
    } catch (failure: Exception) {
        writeCliText("Unable to capture and clear Kodex daemon supervisor environment: ${failure.cliDiagnostic()}\n", true)
        exitProcess(1)
    }

    // Private temporary install-only entry (#11315:513, #11505:2035) runs strictly first.
    runEarlyInstallOnlyIfRequested(args)?.let { installOnlyExit ->
        if (installOnlyExit != 0) exitProcess(installOnlyExit)
        return
    }

    val rawArguments = args.asList()
    val windowsChildIntake = try {
        consumeWindowsDaemonChildSession(rawArguments)
    } catch (failure: Exception) {
        writeCliText("Unable to capture Windows daemon child session: ${failure.cliDiagnostic()}\n", true)
        exitProcess(1)
    }
    val windowsChildSession: WindowsDaemonChildSession? = when (windowsChildIntake) {
        WindowsDaemonChildIntake.NotChild -> null
        is WindowsDaemonChildIntake.Adopted -> windowsChildIntake.session
        is WindowsDaemonChildIntake.Rejected -> {
            writeCliText("Error: ${windowsChildIntake.detail.redactCliDiagnostic()}\n", true)
            exitProcess(1)
        }
    }

    fun terminateProcess(exitCode: Int): Nothing {
        windowsChildSession?.close()
        exitProcess(exitCode)
    }

    try {
        // Capture and immediately clear one-shot re-entry and daemon handoff variables before any spawn.
        val cliReentryState = try {
            captureAndClearCliReentryStartupState()
        } catch (failure: Exception) {
            writeCliText("Unable to capture and clear Kodex CLI re-entry environment: ${failure.cliDiagnostic()}\n", true)
            terminateProcess(1)
        }
        val daemonHandoffState = try {
            captureAndClearCliDaemonHandoffState()
        } catch (failure: Exception) {
            writeCliText("Unable to capture and clear Kodex daemon handoff environment: ${failure.cliDiagnostic()}\n", true)
            terminateProcess(1)
        }

        val effectiveArgs = windowsChildSession?.strippedArguments ?: rawArguments
        if (windowsChildSession != null) {
            if (cliReentryState !is CliReentryStartupState.None ||
                daemonHandoffState !is CliDaemonStartupHandoffState.None
            ) {
                writeCliText("Error: Conflicting Windows child session and one-shot handoff environment.\n", true)
                terminateProcess(1)
            }
            val expectedSubcommand = when (windowsChildSession.mode) {
                WindowsDaemonChildMode.RunChild -> "run"
                WindowsDaemonChildMode.EnrollChild -> "enroll"
            }
            if (effectiveArgs.size < 2 || effectiveArgs[0] != "daemon" || effectiveArgs[1] != expectedSubcommand) {
                writeCliText("Error: Windows daemon child mode does not match command arguments.\n", true)
                terminateProcess(1)
            }
        }

        val status = isDaemonStatusInvocation(effectiveArgs)
        val isDaemonCommand = isDaemonInvocation(effectiveArgs)
        val isLauncherCommand = effectiveArgs.firstOrNull() == InstallOnlyNamespaceToken
        val isConfigLogoutCommand = effectiveArgs.firstOrNull() == "config" && effectiveArgs.getOrNull(1) == "logout"
        when (cliReentryState) {
            CliReentryStartupState.None -> Unit
            is CliReentryStartupState.Invalid -> {
                writeCliText("Error: ${cliReentryState.reason.redactCliDiagnostic()}\n", true)
                terminateProcess(1)
            }
            is CliReentryStartupState.Captured -> {
                if (status || isDaemonCommand || isLauncherCommand || isConfigLogoutCommand) {
                    writeCliText("Error: CLI update re-entry environment is not permitted for daemon, launcher, or logout commands.\n", true)
                    terminateProcess(1)
                }
                if (cliReentryState.payload.authBinding is CliReentryAuthBinding.PreLogin &&
                    effectiveArgs.firstOrNull() != "tui"
                ) {
                    writeCliText("Error: Pre-login CLI update re-entry environment is only permitted for 'kodex tui'.\n", true)
                    terminateProcess(1)
                }
            }
        }
        if (daemonHandoffState !is CliDaemonStartupHandoffState.None && !isDaemonCommand) {
            writeCliText("Error: Daemon handoff environment is only permitted for daemon commands.\n", true)
            terminateProcess(1)
        }

        initializeCliLogging()
        var pendingHandoff: CliLocalExecutionOutcome? = null
        var outputFailed = false
        fun writeResult(text: String, error: Boolean): Boolean {
            val written = writeCliText(text, error)
            if (!written) outputFailed = true
            return written
        }
        fun writeResultLine(message: String, error: Boolean) {
            writeResult(if (message.endsWith('\n')) message else "$message\n", error)
        }

        val isWindows = Platform.osFamily == OsFamily.WINDOWS
        val context = when {
            status -> CoroutineExceptionHandler { _, _ -> printCliMessage("Unable to query daemon status.", true) }
            isDaemonCommand -> CliCoroutineExceptionLogger
            else -> CliCoroutineExceptionLogger + CliLauncherRecovery(
                arguments = effectiveArgs,
                startupState = cliReentryState,
                terminate = ::terminateProcess,
            )
        }

        val result = runBlocking(context) {
            runCliSafely(reportFailure = { if (!status) logCliFailure(it, KodexHome) }, output = { printCliMessage(it, true) }) {
                dispatchCli(
                    arguments = effectiveArgs,
                    output = if (status) ::printDaemonStatus else ::writeResultLine,
                    remoteOutput = ::writeResult,
                    remote = CliRemote(
                        protocolVersion = GeneratedKodexApplicationVersion,
                        env = ::environmentVariable,
                        withInterrupt = ::withCliInterrupt,
                    ),
                ) { command ->
                    when (
                        val outcome = runLocalCommand(
                            command = command,
                            effectiveArgs = effectiveArgs,
                            isWindows = isWindows,
                            cliReentryState = cliReentryState,
                            daemonHandoffState = daemonHandoffState,
                            daemonSupervisorMode = daemonSupervisorMode,
                            windowsChildSession = windowsChildSession,
                            writeResult = ::writeResult,
                        )
                    ) {
                        is CliLocalExecutionOutcome.Exited -> outcome.exitCode
                        is CliLocalExecutionOutcome.PosixRunExec,
                        is CliLocalExecutionOutcome.EnrollPreRedeemHandoff,
                        is CliLocalExecutionOutcome.PosixEnrollForegroundRunExec,
                        -> {
                            pendingHandoff = outcome
                            0
                        }
                    }
                }
            }
        }.let { if (it == 0 && outputFailed) 1 else it }

        when (val handoff = pendingHandoff) {
            is CliLocalExecutionOutcome.PosixRunExec -> {
                performPosixDaemonRunExec(
                    handoff = handoff.handoff,
                    arguments = handoff.arguments,
                    supervisorMode = handoff.supervisorMode,
                    terminate = ::terminateProcess,
                )
            }
            is CliLocalExecutionOutcome.EnrollPreRedeemHandoff -> {
                performDaemonEnrollPreRedeemHandoff(
                    handoff = handoff.handoff,
                    arguments = handoff.arguments,
                    terminate = ::terminateProcess,
                )
            }
            is CliLocalExecutionOutcome.PosixEnrollForegroundRunExec -> {
                if (outputFailed) {
                    writeCliText("Enrollment saved, but the receipt could not be written. No handoff attempted.\n", true)
                    terminateProcess(1)
                }
                performPosixEnrollForegroundRunExec(
                    handoff = handoff.handoff,
                    terminate = ::terminateProcess,
                )
            }
            is CliLocalExecutionOutcome.Exited, null -> {
                if (result != 0) terminateProcess(result)
            }
        }
    } finally {
        windowsChildSession?.close()
    }
}

private fun isDaemonInvocation(args: List<String>): Boolean =
    args.firstOrNull() == "daemon"

private fun isDaemonStatusInvocation(args: List<String>): Boolean {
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
    effectiveArgs: List<String>,
    isWindows: Boolean,
    cliReentryState: CliReentryStartupState,
    daemonHandoffState: CliDaemonStartupHandoffState,
    daemonSupervisorMode: KodexDaemonSupervisorMode,
    windowsChildSession: WindowsDaemonChildSession?,
    writeResult: (String, Boolean) -> Boolean,
): CliLocalExecutionOutcome {
    val daemonOutput: (String, Boolean) -> Unit = { message, error ->
        if (error) {
            printCliMessage(message, true)
        } else {
            val written = writeResult("$message\n", false)
            if (command.id == LocalCliCommandId.DaemonEnroll && command.arguments.flag("--foreground")) {
                check(written) { "Enrollment saved, but the receipt could not be written. No handoff attempted." }
            }
        }
    }
    return when (command.id) {
        LocalCliCommandId.Tui -> CliLocalExecutionOutcome.Exited(runLocalTui(KodexHome, cliReentryState))
        LocalCliCommandId.ConfigLogin ->
            CliLocalExecutionOutcome.Exited(
                withCliInterrupt {
                    executeCliConfigCommand(command, writeStdout = { writeResult("$it\n", false) })
                },
            )
        LocalCliCommandId.ConfigStatus, LocalCliCommandId.ConfigLogout ->
            CliLocalExecutionOutcome.Exited(
                executeCliConfigCommand(command, writeStdout = { writeResult("$it\n", false) }),
            )
        LocalCliCommandId.DaemonStatus -> CliLocalExecutionOutcome.Exited(executeCliDaemonStatus(command))
        LocalCliCommandId.DaemonRegister -> {
            if (daemonHandoffState !is CliDaemonStartupHandoffState.None) {
                printCliMessage("Error: Daemon handoff environment is not permitted for 'daemon register'.", true)
                return CliLocalExecutionOutcome.Exited(1)
            }
            CliLocalExecutionOutcome.Exited(
                withCliInterrupt {
                    executeCliDaemonRegisterCommand(command, output = daemonOutput)
                },
            )
        }
        LocalCliCommandId.DaemonRun -> runLocalDaemonRun(
            command = command,
            effectiveArgs = effectiveArgs,
            isWindows = isWindows,
            daemonHandoffState = daemonHandoffState,
            daemonSupervisorMode = daemonSupervisorMode,
            windowsChildSession = windowsChildSession,
        )
        LocalCliCommandId.DaemonEnroll -> runLocalDaemonEnroll(
            command = command,
            effectiveArgs = effectiveArgs,
            isWindows = isWindows,
            daemonHandoffState = daemonHandoffState,
            windowsChildSession = windowsChildSession,
            daemonOutput = daemonOutput,
        )
        else -> error("Not a local CLI command: ${command.id}")
    }
}

private suspend fun runLocalDaemonRun(
    command: LocalCliCommand,
    effectiveArgs: List<String>,
    isWindows: Boolean,
    daemonHandoffState: CliDaemonStartupHandoffState,
    daemonSupervisorMode: KodexDaemonSupervisorMode,
    windowsChildSession: WindowsDaemonChildSession?,
): CliLocalExecutionOutcome {
    if (isWindows) {
        if (windowsChildSession == null) {
            if (daemonHandoffState !is CliDaemonStartupHandoffState.None) {
                printCliMessage("Error: Unexpected one-shot POSIX handoff payload in Windows daemon parent.", true)
                return CliLocalExecutionOutcome.Exited(1)
            }
            val options = buildCliDaemonOptions(command, managedLaunch = null)
            val exitCode = runWindowsForegroundDaemonParent(
                parentCompiledVersion = GeneratedKodexApplicationVersion,
                runArguments = effectiveArgs,
                explicitInstallDir = resolveCurrentCliInstallDir(),
                workingDirectory = cliCurrentWorkingDirectory(),
                allowClaimOfficialUnbound = true,
                outerSession = null,
                resolveRunTarget = { resolveDaemonRunTargetFromOptions(options, ::environmentVariable) },
                output = ::printCliMessage,
                env = ::environmentVariable,
            )
            return CliLocalExecutionOutcome.Exited(exitCode)
        }
        if (windowsChildSession.mode != WindowsDaemonChildMode.RunChild) {
            printCliMessage("Error: Windows daemon run received unexpected child mode '${windowsChildSession.mode}'.", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        val managedLaunch = windowsChildSession.managedRunLaunch
        if (managedLaunch == null) {
            printCliMessage("Error: Windows daemon run child is missing its verified managed launch context.", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        return when (
            val outcome = executeCliDaemonRunWithOutcome(
                command = command,
                managedLaunch = managedLaunch,
                output = ::printCliMessage,
                env = ::environmentVariable,
            )
        ) {
            is ClientAgentRunOutcome.Exited -> CliLocalExecutionOutcome.Exited(outcome.exitCode)
            // Windows child returns exit 85 to its waiting parent; never execs or spawns directly.
            is ClientAgentRunOutcome.Handoff -> CliLocalExecutionOutcome.Exited(outcome.exitCode)
        }
    }

    val managedLaunch = when (daemonHandoffState) {
        CliDaemonStartupHandoffState.None -> ClientAgentManagedLaunchContext(
            installDir = resolveCurrentCliInstallDir(),
            expectedRunTarget = null,
            handoffExpectation = null,
            allowClaimOfficialUnbound = true,
        )
        is CliDaemonStartupHandoffState.Run ->
            daemonHandoffState.payload.toManagedLaunchContext(allowClaimOfficialUnbound = false)
        is CliDaemonStartupHandoffState.EnrollPreRedeem -> {
            printCliMessage("Error: Enroll pre-redeem handoff payload cannot be used for 'daemon run'.", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        is CliDaemonStartupHandoffState.Invalid -> {
            printCliMessage("Error: ${daemonHandoffState.reason}", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
    }
    return when (
        val outcome = executeCliDaemonRunWithOutcome(
            command = command,
            managedLaunch = managedLaunch,
            output = ::printCliMessage,
            env = ::environmentVariable,
            supervisorMode = daemonSupervisorMode,
        )
    ) {
        is ClientAgentRunOutcome.Exited -> CliLocalExecutionOutcome.Exited(outcome.exitCode)
        is ClientAgentRunOutcome.Handoff -> CliLocalExecutionOutcome.PosixRunExec(
            handoff = outcome.handoff,
            arguments = effectiveArgs,
            supervisorMode = daemonSupervisorMode,
        )
    }
}

private suspend fun runLocalDaemonEnroll(
    command: LocalCliCommand,
    effectiveArgs: List<String>,
    isWindows: Boolean,
    daemonHandoffState: CliDaemonStartupHandoffState,
    windowsChildSession: WindowsDaemonChildSession?,
    daemonOutput: (String, Boolean) -> Unit,
): CliLocalExecutionOutcome {
    val foreground = command.arguments.flag("--foreground")
    val managedLaunch: ClientAgentEnrollManagedLaunchContext = if (windowsChildSession != null) {
        if (windowsChildSession.mode != WindowsDaemonChildMode.EnrollChild) {
            daemonOutput("Error: Windows daemon enroll received unexpected child mode '${windowsChildSession.mode}'.", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        val rawBackendUrl = checkNotNull(command.arguments.option("--backend-url")).trim()
        val allowLoopback = command.arguments.flag("--allow-insecure-local") || allowCliLoopback(::environmentVariable)
        val actualEnrollTarget = try {
            selectDaemonEnrollTarget(rawBackendUrl, allowLoopback)
        } catch (failure: IllegalArgumentException) {
            daemonOutput("Error: ${(failure.message ?: "Invalid backend URL.").redactCliDiagnostic()}", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        val rejectDetail = verifyWindowsEnrollChildLaunch(
            session = windowsChildSession,
            compiledVersion = GeneratedKodexApplicationVersion,
            actualEnrollTarget = actualEnrollTarget,
            env = ::environmentVariable,
        )
        if (rejectDetail != null) {
            daemonOutput("Error: ${rejectDetail.redactCliDiagnostic()}", true)
            return CliLocalExecutionOutcome.Exited(1)
        }
        ClientAgentEnrollManagedLaunchContext(
            installDir = resolveCurrentCliInstallDir(),
            expectedEnrollTarget = windowsChildSession.enrollTarget,
            handoffExpectation = windowsChildSession.enrollExpectation,
            allowClaimOfficialUnbound = false,
            preRedeemUpdateAttempted = true,
            manifestVerifiedBeforeHandoff = false,
        )
    } else {
        when (daemonHandoffState) {
            CliDaemonStartupHandoffState.None -> ClientAgentEnrollManagedLaunchContext(
                installDir = resolveCurrentCliInstallDir(),
                expectedEnrollTarget = null,
                handoffExpectation = null,
                allowClaimOfficialUnbound = true,
                preRedeemUpdateAttempted = false,
                manifestVerifiedBeforeHandoff = false,
            )
            is CliDaemonStartupHandoffState.EnrollPreRedeem ->
                daemonHandoffState.payload.toManagedLaunchContext()
            is CliDaemonStartupHandoffState.Run -> {
                daemonOutput("Error: Daemon run handoff payload cannot be used for 'daemon enroll'.", true)
                return CliLocalExecutionOutcome.Exited(1)
            }
            is CliDaemonStartupHandoffState.Invalid -> {
                daemonOutput("Error: ${daemonHandoffState.reason}", true)
                return CliLocalExecutionOutcome.Exited(1)
            }
        }
    }

    return when (
        val outcome = executeCliDaemonEnrollWithOutcome(
            command = command,
            managedLaunch = managedLaunch,
            output = daemonOutput,
            env = ::environmentVariable,
        )
    ) {
        is ClientAgentEnrollOutcome.Exited -> CliLocalExecutionOutcome.Exited(outcome.exitCode)
        is ClientAgentEnrollOutcome.PreRedeemUpdateHandoff -> {
            if (isWindows && foreground) {
                val exitCode = runWindowsForegroundEnrollUpgradeParent(
                    parentCompiledVersion = GeneratedKodexApplicationVersion,
                    enrollArguments = effectiveArgs,
                    enrollTarget = outcome.handoff.enrollTarget,
                    allowInsecureLoopback = outcome.handoff.expectation.allowInsecureLoopback,
                    explicitInstallDir = outcome.handoff.installDir,
                    workingDirectory = cliCurrentWorkingDirectory(),
                    outerSession = windowsChildSession,
                    resolveEnrollTarget = { outcome.handoff.enrollTarget },
                    output = daemonOutput,
                    env = ::environmentVariable,
                )
                CliLocalExecutionOutcome.Exited(exitCode)
            } else {
                CliLocalExecutionOutcome.EnrollPreRedeemHandoff(
                    handoff = outcome.handoff,
                    arguments = effectiveArgs,
                )
            }
        }
        is ClientAgentEnrollOutcome.ForegroundRunHandoff -> {
            if (isWindows) {
                val exitCode = runWindowsEnrolledForegroundParent(
                    parentCompiledVersion = GeneratedKodexApplicationVersion,
                    savedConfigPath = outcome.handoff.savedConfigPath,
                    savedRunTarget = outcome.handoff.runTarget,
                    allowInsecureLoopback = outcome.handoff.allowInsecureLoopback,
                    explicitInstallDir = outcome.handoff.installDir,
                    workingDirectory = cliCurrentWorkingDirectory(),
                    outerSession = windowsChildSession,
                    resolveSavedRunTarget = {
                        resolveSavedDaemonRunTarget(
                            savedConfigPath = outcome.handoff.savedConfigPath,
                            allowInsecureLoopback = outcome.handoff.allowInsecureLoopback,
                        )
                    },
                    output = daemonOutput,
                    env = ::environmentVariable,
                )
                CliLocalExecutionOutcome.Exited(exitCode)
            } else {
                CliLocalExecutionOutcome.PosixEnrollForegroundRunExec(
                    handoff = outcome.handoff,
                )
            }
        }
    }
}

private suspend fun runLocalTui(home: Path, cliReentryState: CliReentryStartupState): Int {
    val login = CliCloudLogin()
    val preflightProtocol: suspend (String) -> Unit = { url ->
        retryTuiStartup { preflightCloudBackendProtocol(url) }
    }
    val preflight: suspend (String, String) -> Unit = { url, token ->
        retryTuiStartup { preflightCloudBackendSession(url, token) }
    }
    var pendingHandoff = resolveTuiSignInHandoff(cliReentryState)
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
            val cacheLocation = resolveNativeClientCacheLocation(defaultHome = { home })
            var signOutCacheOutcome: ClientCacheClearOutcome? = null
            val result = retryTuiStartup { started ->
                signOutCacheOutcome = null
                val cacheSlot = WorkspaceCacheSlot()
                val workspaceCache = createNativeWorkspaceCache(
                    rawBackendUrl = config.backendUrl,
                    location = cacheLocation,
                    slot = cacheSlot,
                )
                withCloudNativeBusinessClient(config.backendUrl, config.token) { http ->
                    withFrontendApplication(
                        httpFrontendServices(
                            http,
                            onlineWakeups = emptyFlow(),
                            refreshProfileRole = true,
                            cache = workspaceCache,
                        ),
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
                                    val cleared = when (ClientAgentConfigStore.clearSavedClientAuth(source.path, config.backendUrl, config.token)) {
                                        ClientAuthClearResult.Cleared -> TuiSignOutResult.Cleared
                                        ClientAuthClearResult.AlreadyAbsent -> TuiSignOutResult.AlreadyAbsent
                                        ClientAuthClearResult.Replaced -> TuiSignOutResult.Replaced
                                    }
                                    if (workspaceCache != null) {
                                        signOutCacheOutcome = revokeNativeWorkspaceCacheOnSignOut(cacheSlot)
                                    }
                                    cleared
                                }
                            } else null,
                        )
                    }
                }
            }
            if (result == null || source !is CloudCredentialSource.File) return@withStartupInterrupt null
            printCliMessage(
                formatTuiSignOutMessage(result, signOutCacheOutcome),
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
            if (failure is CancellationException) throw failure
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
