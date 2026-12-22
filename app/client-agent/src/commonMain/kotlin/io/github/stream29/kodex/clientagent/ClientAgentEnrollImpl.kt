@file:OptIn(io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.windowsCommandLine
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.shellclient.RawProcessCommand
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path

public actual suspend fun executeClientAgentEnroll(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int = executeClientAgentEnrollInternal(
    options = options,
    output = output,
    env = env,
    runForeground = { daemonOpts, out, e -> executeClientAgentRun(daemonOpts, protocolVersion, out, e) },
)

internal suspend fun executeClientAgentEnrollInternal(
    options: ClientAgentEnrollOptions,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    httpClient: HttpClient? = null,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    osPlatform: OsPlatform = currentOsPlatform(),
    runForeground: suspend (ClientAgentDaemonOptions, (String, Boolean) -> Unit, ((String) -> String?)?) -> Int =
        { _, _, _ -> error("Foreground daemon runner was not supplied.") },
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    val secrets = mutableListOf<String>()
    return try {
        val cleanToken = options.enrollmentToken.trim()
        require(cleanToken.isNotEmpty() && cleanToken.none { it.isWhitespace() || it.isISOControl() }) {
            "Enrollment token must be non-blank and must not contain whitespace."
        }
        secrets += cleanToken
        val allowInsecureLoopback = allowDaemonLoopback(options.allowInsecureLocal, effectiveEnv)
        val endpoint = validateBackendEndpoint(options.backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
        val normalizedName = normalizeOptionalEnvironmentDisplayName(options.displayName)
        val hostname = options.hostname?.trim()?.takeIf { it.isNotEmpty() } ?: defaultHostname()
        require(hostname.isNotBlank()) { "Hostname must not be blank." }

        val configPath = options.configPath?.trim()?.takeIf { it.isNotEmpty() }?.let(::Path)
            ?: defaultKodexAuthFile(effectiveEnv)

        val redeemed = redeemEnrollmentToken(
            httpClient = httpClient,
            httpBaseUrl = endpoint.httpBaseUrl,
            request = EnvironmentEnrollmentRedeemRequest(
                enrollmentToken = cleanToken,
                displayName = normalizedName,
                hostname = hostname,
                osPlatform = osPlatform,
            ),
        )
        secrets += redeemed.agentToken
        secrets += redeemed.clientToken

        val savedConfig = ClientAgentConfig(
            backendUrl = endpoint.httpBaseUrl,
            token = redeemed.agentToken,
            environmentId = redeemed.environmentId,
            displayName = redeemed.displayName,
            hostname = hostname,
            osPlatform = osPlatform,
            allowInsecureLoopback = allowInsecureLoopback,
            agentConfigFile = configPath,
        )
        val savedConfigPath = ClientAgentConfigStore.saveEnrolledToFileSystem(
            configPath,
            savedConfig,
            redeemed.clientToken,
            fileSystem,
        )
        val safeName = savedConfig.displayName.safeEnrollDisplay(secrets)
        val safeId = savedConfig.environmentId.value.safeEnrollDisplay(secrets)
        val safeBackend = savedConfig.backendUrl.safeEnrollDisplay(secrets)
        val safeSavedPath = savedConfigPath.toString().safeEnrollDisplay(secrets)
        output(
            "Enrolled environment '$safeName' (id=$safeId, backend=$safeBackend) and saved configuration to $safeSavedPath",
            false,
        )

        if (options.foreground) {
            return runForeground(
                ClientAgentDaemonOptions(
                    configPath = savedConfigPath.toString(),
                    allowInsecureLocal = allowInsecureLoopback,
                ),
                output,
                effectiveEnv,
            )
        }

        val kodexBin = resolveEnrollExecutablePath(
            resolveKodexBinaryPath(options.kodexBin, osPlatform, effectiveEnv),
            osPlatform,
        )
        installAndStartDaemonService(
            osPlatform = osPlatform,
            savedConfigPath = savedConfigPath,
            kodexBin = kodexBin,
            explicitConfigPath = options.configPath?.trim()?.takeIf { it.isNotEmpty() } != null,
            fileSystem = fileSystem,
            env = effectiveEnv,
            secrets = secrets,
            output = output,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        output("Error: ${(failure.message ?: "Invalid enrollment configuration.").redactClientAgentCredentials(secrets)}", true)
        1
    } catch (failure: IllegalStateException) {
        output("Error: ${(failure.message ?: "Enrollment failed.").redactClientAgentCredentials(secrets)}", true)
        1
    }
}

private suspend fun redeemEnrollmentToken(
    httpClient: HttpClient?,
    httpBaseUrl: String,
    request: EnvironmentEnrollmentRedeemRequest,
): EnvironmentEnrollmentRedeemResponse = withCloudAuthHttp(httpClient) { client ->
    val endpoint = "${httpBaseUrl.trimEnd('/')}$EnvironmentEnrollmentRedeemPath"
    val reply = client.postCloudAuthJson(
        endpoint = endpoint,
        operation = "Enrollment",
        serializer = EnvironmentEnrollmentRedeemRequest.serializer(),
        payload = request,
        secrets = listOf(request.enrollmentToken),
    )
    if (reply.status != 200) {
        reply.reject(
            summary = when (reply.status) {
                401 -> "The enrollment token was not accepted."
                403 -> "The backend refused access to the enrollment service."
                429 -> "Too many enrollment attempts. Try again later."
                else -> "The backend rejected the enrollment request."
            },
        )
    }
    reply.decode(EnvironmentEnrollmentRedeemResponse.serializer())
}

private fun resolveKodexBinaryPath(
    explicit: String?,
    osPlatform: OsPlatform,
    env: (String) -> String?,
): Path {
    explicit?.trim()?.takeIf { it.isNotEmpty() }?.let { return Path(it) }
    env("KODEX_LAUNCHER_BIN")?.takeIf { it.isNotBlank() }?.let { return Path(it) }
    currentNativeExecutablePath()?.let { return Path(it) }
    val home = homeDirectory(env)
    return when (osPlatform) {
        OsPlatform.Windows -> {
            val localAppData = env("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
            if (localAppData != null) Path(localAppData, "kodex", "bin", "kodex.exe")
            else Path(home, "AppData", "Local", "kodex", "bin", "kodex.exe")
        }
        OsPlatform.Linux, OsPlatform.Macos -> Path(home, ".local", "bin", "kodex")
    }
}

private fun homeDirectory(env: (String) -> String?): Path =
    daemonUserHome(env) ?: error("User home directory was not found.")

internal const val DaemonSystemdUnit = "kodex-daemon.service"
internal const val DaemonLaunchAgent = "io.github.stream29.kodex.daemon"
internal const val DaemonWindowsTask = "KodexDaemon"
internal fun daemonUnitFile(home: Path) = Path(home, ".config", "systemd", "user", DaemonSystemdUnit)
internal fun daemonPlist(home: Path) = Path(home, "Library", "LaunchAgents", "$DaemonLaunchAgent.plist")
internal fun daemonMacLog(home: Path, stream: String) = Path(home, "Library", "Logs", "kodex-daemon.$stream.log")
internal fun daemonFallbackLog(home: Path) = Path(home, ".kodex", "log", "daemon-service.log")

private const val WindowsEnrollFilePathEnv = "KODEX_ENROLL_FILE_PATH"
private const val WindowsEnrollArgListEnv = "KODEX_ENROLL_ARGUMENT_LIST"
private const val WindowsFallbackPowerShellScript =
    "\$ErrorActionPreference = 'Stop'; " +
        "try { " +
        "\$kodexFile = \$env:$WindowsEnrollFilePathEnv; " +
        "\$kodexArgs = \$env:$WindowsEnrollArgListEnv; " +
        "Remove-Item Env:$WindowsEnrollFilePathEnv -ErrorAction SilentlyContinue; " +
        "Remove-Item Env:$WindowsEnrollArgListEnv -ErrorAction SilentlyContinue; " +
        "if ([string]::IsNullOrEmpty(\$kodexFile) -or [string]::IsNullOrEmpty(\$kodexArgs)) { exit 2 }; " +
        "Start-Process -FilePath \$kodexFile -ArgumentList \$kodexArgs -WindowStyle Hidden -ErrorAction Stop | Out-Null; " +
        "exit 0 " +
        "} catch { exit 1 }"

private const val PosixFallbackShScript =
    "log=\$1; shift; " +
        "[ -n \"\$log\" ] && [ -n \"\$1\" ] || exit 2; " +
        "command -v nohup >/dev/null 2>&1 || exit 127; " +
        "[ -f \"\$1\" ] && [ -x \"\$1\" ] || exit 126; " +
        "exec </dev/null >>\"\$log\" 2>&1 || exit 3; " +
        "nohup \"\$@\" </dev/null & " +
        "pid=\$!; [ -n \"\$pid\" ] || exit 4; " +
        "exit 0"

private sealed interface LinuxProbeDecision {
    data object Available : LinuxProbeDecision
    data object ManagerMissing : LinuxProbeDecision
    data class ProbeFailed(val exitCode: Int) : LinuxProbeDecision
    data class Stop(val message: String) : LinuxProbeDecision
}

private sealed interface ManagerInstallDecision {
    data class Accepted(val stepCleanupIssue: String?) : ManagerInstallDecision
    data class FallbackAllowed(val warning: String) : ManagerInstallDecision
    data class StopBeforeRun(val message: String) : ManagerInstallDecision
    data class RunUnconfirmed(val message: String, val stepCleanupIssue: String?) : ManagerInstallDecision
}

private suspend fun installAndStartDaemonService(
    osPlatform: OsPlatform,
    savedConfigPath: Path,
    kodexBin: Path,
    explicitConfigPath: Boolean,
    fileSystem: CoroutineFileSystem,
    env: (String) -> String?,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    val home = homeDirectory(env)
    val configFlag = if (explicitConfigPath) " --config ${posixSingleQuote(savedConfigPath.toString())}" else ""
    return when (osPlatform) {
        OsPlatform.Linux -> installLinuxDaemonService(home, savedConfigPath, kodexBin, configFlag, fileSystem, secrets, output)
        OsPlatform.Macos -> installMacosDaemonService(home, savedConfigPath, kodexBin, configFlag, fileSystem, env, secrets, output)
        OsPlatform.Windows -> installWindowsDaemonService(savedConfigPath, kodexBin, env, secrets, output)
    }
}

private suspend fun installLinuxDaemonService(
    home: Path,
    savedConfigPath: Path,
    kodexBin: Path,
    configFlag: String,
    fileSystem: CoroutineFileSystem,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    val probe = withEnrollServiceStage("systemd probe") {
        val hasCmd = runStep(
            "command -v systemctl",
            RawProcessCommand("/bin/sh", listOf("-c", "command -v systemctl >/dev/null 2>&1")),
        )
        when (hasCmd) {
            is EnrollStepResult.Exited -> {
                if (hasCmd.cleanupIssue != null) {
                    LinuxProbeDecision.Stop("systemd probe cleanup failed (${hasCmd.cleanupIssue}); no service run requested.")
                } else if (!hasBudget()) {
                    LinuxProbeDecision.Stop("systemd probe budget exhausted before checking user bus; no service run requested.")
                } else if (hasCmd.exitCode != 0) {
                    LinuxProbeDecision.ManagerMissing
                } else {
                    val userBus = runStep(
                        "systemctl --user show-environment",
                        RawProcessCommand("/bin/sh", listOf("-c", "systemctl --user show-environment >/dev/null 2>&1")),
                    )
                    when (userBus) {
                        is EnrollStepResult.Exited -> when {
                            userBus.cleanupIssue != null ->
                                LinuxProbeDecision.Stop("systemd user probe cleanup failed (${userBus.cleanupIssue}); no service run requested.")
                            !hasBudget() ->
                                LinuxProbeDecision.Stop("systemd user probe budget exhausted; no service run requested.")
                            userBus.exitCode == 0 -> LinuxProbeDecision.Available
                            else -> LinuxProbeDecision.ProbeFailed(userBus.exitCode)
                        }
                        EnrollStepResult.TimedOut ->
                            LinuxProbeDecision.Stop("systemd user probe timed out; no service run requested.")
                        is EnrollStepResult.Failed ->
                            LinuxProbeDecision.Stop("systemd user probe failed (${userBus.issue}); no service run requested.")
                    }
                }
            }
            EnrollStepResult.TimedOut ->
                LinuxProbeDecision.Stop("systemd probe timed out; no service run requested.")
            is EnrollStepResult.Failed ->
                LinuxProbeDecision.Stop("systemd probe failed (${hasCmd.issue}); no service run requested.")
        }
    }

    if (probe.cleanupIssue != null) {
        output(
            "Error: configuration is saved, but systemd probe cleanup failed (${probe.cleanupIssue}); " +
                "did not register or launch the background daemon.".redactClientAgentCredentials(secrets),
            true,
        )
        return 1
    }

    when (val decision = probe.value) {
        LinuxProbeDecision.ManagerMissing -> {
            output("Warning: systemctl is unavailable; submitting one background daemon launch request.", true)
            return launchPosixBackgroundDaemon(home, kodexBin, savedConfigPath, fileSystem, secrets, output)
        }
        is LinuxProbeDecision.ProbeFailed -> {
            output(
                "Warning: read-only systemd user probe exited with status ${decision.exitCode} " +
                    "(no run requested); submitting one background daemon launch request.",
                true,
            )
            return launchPosixBackgroundDaemon(home, kodexBin, savedConfigPath, fileSystem, secrets, output)
        }
        is LinuxProbeDecision.Stop -> {
            output("Error: configuration is saved; ${decision.message}".redactClientAgentCredentials(secrets), true)
            return 1
        }
        LinuxProbeDecision.Available -> Unit
    }

    val unitFile = daemonUnitFile(home)
    fileSystem.createDirectories(checkNotNull(unitFile.parent))
    val execCmd = "exec ${posixSingleQuote(kodexBin.toString())} daemon run$configFlag"
    val unitContents = """
        [Unit]
        Description=Kodex Client Agent Daemon
        After=network-online.target

        [Service]
        Type=simple
        ExecStart=/bin/sh -lc ${posixSingleQuote(execCmd)}
        Restart=always
        RestartSec=3

        [Install]
        WantedBy=default.target
    """.trimIndent() + "\n"
    fileSystem.writeString(unitFile, unitContents)

    val install = withEnrollServiceStage("systemd install") {
        val prepare = runStep(
            "systemd daemon-reload/enable",
            RawProcessCommand(
                "/bin/sh",
                listOf("-c", "systemctl --user daemon-reload && systemctl --user enable $DaemonSystemdUnit"),
            ),
        )
        when (prepare) {
            is EnrollStepResult.Exited -> when {
                prepare.cleanupIssue != null ->
                    ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: systemd unit written; preparation cleanup failed (${prepare.cleanupIssue}); restart was not sent.",
                    )
                !hasBudget() ->
                    ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: systemd unit written; budget exhausted before restart; restart was not sent.",
                    )
                prepare.exitCode != 0 ->
                    ManagerInstallDecision.FallbackAllowed(
                        "Warning: systemd unit preparation exited with status ${prepare.exitCode} before restart; submitting one background daemon launch request.",
                    )
                else -> {
                    val restart = runStep(
                        "systemd restart",
                        RawProcessCommand(
                            "/bin/sh",
                            listOf("-c", "systemctl --user restart $DaemonSystemdUnit"),
                        ),
                    )
                    when (restart) {
                        is EnrollStepResult.Exited ->
                            if (restart.exitCode == 0) {
                                ManagerInstallDecision.Accepted(restart.cleanupIssue)
                            } else {
                                ManagerInstallDecision.RunUnconfirmed(
                                    "last confirmed stage: systemd daemon-reload/enable succeeded; restart exited with status ${restart.exitCode}; outcome cannot be confirmed and was not retried.",
                                    restart.cleanupIssue,
                                )
                            }
                        EnrollStepResult.TimedOut ->
                            ManagerInstallDecision.RunUnconfirmed(
                                "last confirmed stage: systemd daemon-reload/enable succeeded; restart timed out; outcome cannot be confirmed and was not retried.",
                                null,
                            )
                        is EnrollStepResult.Failed ->
                            ManagerInstallDecision.RunUnconfirmed(
                                "last confirmed stage: systemd daemon-reload/enable succeeded; restart failed (${restart.issue}); outcome cannot be confirmed and was not retried.",
                                null,
                            )
                    }
                }
            }
            EnrollStepResult.TimedOut ->
                ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: systemd unit written; preparation timed out before restart; restart was not sent.",
                )
            is EnrollStepResult.Failed ->
                ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: systemd unit written; preparation failed (${prepare.issue}) before restart; restart was not sent.",
                )
        }
    }

    val safeUnitFile = unitFile.toString().safeEnrollDisplay(secrets)
    return settleManagerOutcome(
        outcome = install,
        acceptedMessage = "systemd user service $DaemonSystemdUnit restart request was accepted ($safeUnitFile); an existing unit of the same name may have been replaced.",
        fallback = { launchPosixBackgroundDaemon(home, kodexBin, savedConfigPath, fileSystem, secrets, output) },
        secrets = secrets,
        output = output,
        stageLabel = "systemd install",
    )
}

private suspend fun installMacosDaemonService(
    home: Path,
    savedConfigPath: Path,
    kodexBin: Path,
    configFlag: String,
    fileSystem: CoroutineFileSystem,
    env: (String) -> String?,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    when (filePresent(Path("/bin/launchctl"))) {
        false -> {
            output("Warning: /bin/launchctl is absent; submitting one background daemon launch request.", true)
            return launchPosixBackgroundDaemon(home, kodexBin, savedConfigPath, fileSystem, secrets, output)
        }
        null -> {
            output(
                "Error: configuration is saved, but could not verify whether /bin/launchctl exists; did not launch the daemon.".redactClientAgentCredentials(secrets),
                true,
            )
            return 1
        }
        true -> Unit
    }

    val plistFile = daemonPlist(home)
    val stdout = daemonMacLog(home, "stdout")
    val stderr = daemonMacLog(home, "stderr")
    fileSystem.createDirectories(checkNotNull(plistFile.parent))
    fileSystem.createDirectories(checkNotNull(stdout.parent))
    val loginShell = resolveMacosDaemonLoginShell(env)
    val execCmd = buildMacosDaemonExecCommand(kodexBin, configFlag)
    val plist = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
        appendLine("""<plist version="1.0">""")
        appendLine("""<dict>""")
        appendLine("""    <key>Label</key>""")
        appendLine("""    <string>$DaemonLaunchAgent</string>""")
        appendLine("""    <key>ProgramArguments</key>""")
        appendLine("""    <array>""")
        appendLine("""        <string>${xmlEscape(loginShell)}</string>""")
        appendLine("""        <string>-lc</string>""")
        appendLine("""        <string>${xmlEscape(execCmd)}</string>""")
        appendLine("""    </array>""")
        appendLine("""    <key>RunAtLoad</key>""")
        appendLine("""    <true/>""")
        appendLine("""    <key>KeepAlive</key>""")
        appendLine("""    <true/>""")
        appendLine("""    <key>StandardOutPath</key>""")
        appendLine("""    <string>${xmlEscape(stdout.toString())}</string>""")
        appendLine("""    <key>StandardErrorPath</key>""")
        appendLine("""    <string>${xmlEscape(stderr.toString())}</string>""")
        appendLine("""</dict>""")
        appendLine("""</plist>""")
    }
    fileSystem.writeString(plistFile, plist)

    val install = withEnrollServiceStage("launchd install") {
        val uidStep = runStep(
            "id -u",
            RawProcessCommand("/usr/bin/id", listOf("-u")),
            readStdoutLimit = 128u,
        )
        val uid = when (uidStep) {
            is EnrollStepResult.Exited -> when {
                uidStep.cleanupIssue != null ->
                    return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; id -u cleanup failed (${uidStep.cleanupIssue}); launchctl was not called.",
                    )
                !hasBudget() ->
                    return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; budget exhausted after id -u; launchctl was not called.",
                    )
                uidStep.exitCode != 0 ->
                    return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; id -u exited with status ${uidStep.exitCode}; launchctl was not called.",
                    )
                else -> uidStep.output?.trim()?.toUIntOrNull()
                    ?: return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; id -u returned an invalid UID; launchctl was not called.",
                    )
            }
            EnrollStepResult.TimedOut ->
                return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: LaunchAgent plist written; id -u timed out; launchctl was not called.",
                )
            is EnrollStepResult.Failed ->
                return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: LaunchAgent plist written; id -u failed (${uidStep.issue}); launchctl was not called.",
                )
        }

        // First install may have no existing job; a normal non-zero bootout still proceeds to bootstrap.
        val bootout = runStep(
            "launchctl bootout",
            RawProcessCommand("/bin/launchctl", listOf("bootout", "gui/$uid/$DaemonLaunchAgent")),
        )
        when (bootout) {
            is EnrollStepResult.Exited -> {
                if (bootout.cleanupIssue != null) {
                    return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; bootout cleanup failed (${bootout.cleanupIssue}); bootstrap was not sent.",
                    )
                }
                if (!hasBudget()) {
                    return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: LaunchAgent plist written; budget exhausted before bootstrap; bootstrap was not sent.",
                    )
                }
            }
            EnrollStepResult.TimedOut ->
                return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: LaunchAgent plist written; bootout timed out; bootstrap was not sent.",
                )
            is EnrollStepResult.Failed ->
                return@withEnrollServiceStage ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: LaunchAgent plist written; bootout failed (${bootout.issue}); bootstrap was not sent.",
                )
        }

        val bootstrap = runStep(
            "launchctl bootstrap",
            RawProcessCommand("/bin/launchctl", listOf("bootstrap", "gui/$uid", plistFile.toString())),
        )
        when (bootstrap) {
            is EnrollStepResult.Exited ->
                if (bootstrap.exitCode == 0) {
                    ManagerInstallDecision.Accepted(bootstrap.cleanupIssue)
                } else {
                    ManagerInstallDecision.RunUnconfirmed(
                        "last confirmed stage: launchctl bootout completed; bootstrap exited with status ${bootstrap.exitCode}; outcome cannot be confirmed and was not retried.",
                        bootstrap.cleanupIssue,
                    )
                }
            EnrollStepResult.TimedOut ->
                ManagerInstallDecision.RunUnconfirmed(
                    "last confirmed stage: launchctl bootout completed; bootstrap timed out; outcome cannot be confirmed and was not retried.",
                    null,
                )
            is EnrollStepResult.Failed ->
                ManagerInstallDecision.RunUnconfirmed(
                    "last confirmed stage: launchctl bootout completed; bootstrap failed (${bootstrap.issue}); outcome cannot be confirmed and was not retried.",
                    null,
                )
        }
    }

    val safePlistFile = plistFile.toString().safeEnrollDisplay(secrets)
    return settleManagerOutcome(
        outcome = install,
        acceptedMessage = "LaunchAgent $DaemonLaunchAgent bootstrap request was accepted ($safePlistFile); an existing service of the same label may have been replaced.",
        fallback = { launchPosixBackgroundDaemon(home, kodexBin, savedConfigPath, fileSystem, secrets, output) },
        secrets = secrets,
        output = output,
        stageLabel = "launchd install",
    )
}

private suspend fun installWindowsDaemonService(
    savedConfigPath: Path,
    kodexBin: Path,
    env: (String) -> String?,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    val validated = when (val result = validateWindowsTaskAction(kodexBin, savedConfigPath)) {
        is WindowsTaskActionValidation.Valid -> result
        is WindowsTaskActionValidation.Invalid -> {
            output(
                "Error: configuration is saved, but the Windows scheduled task action cannot be represented losslessly (${result.reason}); did not register or launch the daemon.".redactClientAgentCredentials(secrets),
                true,
            )
            return 1
        }
    }

    val schtasks = windowsSchtasksExecutable(env)
    when (filePresent(Path(schtasks))) {
        false -> {
            output("Warning: schtasks.exe is absent; submitting one background daemon launch request.", true)
            return launchWindowsBackgroundDaemon(kodexBin, savedConfigPath, secrets, output)
        }
        null -> {
            output(
                "Error: configuration is saved, but could not verify whether schtasks.exe exists; did not register or launch the daemon.".redactClientAgentCredentials(secrets),
                true,
            )
            return 1
        }
        true -> Unit
    }

    val install = withEnrollServiceStage("schtasks") {
        val create = runStep(
            "schtasks /Create",
            RawProcessCommand(
                executable = schtasks,
                argv = listOf(
                    "/Create",
                    "/F",
                    "/SC",
                    "ONLOGON",
                    "/TN",
                    DaemonWindowsTask,
                    "/TR",
                    validated.encodedTrArgument,
                ),
            ),
        )
        when (create) {
            is EnrollStepResult.Exited -> when {
                create.cleanupIssue != null ->
                    ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: schtasks /Create returned ${create.exitCode} with cleanup failure (${create.cleanupIssue}); /Run was not sent.",
                    )
                !hasBudget() ->
                    ManagerInstallDecision.StopBeforeRun(
                        "last confirmed stage: schtasks /Create returned ${create.exitCode}; budget exhausted before /Run; /Run was not sent.",
                    )
                create.exitCode != 0 ->
                    ManagerInstallDecision.FallbackAllowed(
                        "Warning: schtasks /Create exited with status ${create.exitCode} before /Run; submitting one background daemon launch request.",
                    )
                else -> {
                    val run = runStep(
                        "schtasks /Run",
                        RawProcessCommand(
                            executable = schtasks,
                            argv = listOf("/Run", "/TN", DaemonWindowsTask),
                        ),
                    )
                    when (run) {
                        is EnrollStepResult.Exited ->
                            if (run.exitCode == 0) {
                                ManagerInstallDecision.Accepted(run.cleanupIssue)
                            } else {
                                ManagerInstallDecision.RunUnconfirmed(
                                    "last confirmed stage: schtasks /Create succeeded; /Run exited with status ${run.exitCode}; outcome cannot be confirmed and was not retried.",
                                    run.cleanupIssue,
                                )
                            }
                        EnrollStepResult.TimedOut ->
                            ManagerInstallDecision.RunUnconfirmed(
                                "last confirmed stage: schtasks /Create succeeded; /Run timed out; outcome cannot be confirmed and was not retried.",
                                null,
                            )
                        is EnrollStepResult.Failed ->
                            ManagerInstallDecision.RunUnconfirmed(
                                "last confirmed stage: schtasks /Create succeeded; /Run failed (${run.issue}); outcome cannot be confirmed and was not retried.",
                                null,
                            )
                    }
                }
            }
            EnrollStepResult.TimedOut ->
                ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: configuration saved; schtasks /Create timed out; /Run was not sent.",
                )
            is EnrollStepResult.Failed ->
                ManagerInstallDecision.StopBeforeRun(
                    "last confirmed stage: configuration saved; schtasks /Create failed (${create.issue}); /Run was not sent.",
                )
        }
    }

    return settleManagerOutcome(
        outcome = install,
        acceptedMessage = "Windows scheduled task $DaemonWindowsTask run request was accepted; an existing task of the same name may have been replaced.",
        fallback = { launchWindowsBackgroundDaemon(kodexBin, savedConfigPath, secrets, output) },
        secrets = secrets,
        output = output,
        stageLabel = "schtasks",
    )
}

private suspend fun settleManagerOutcome(
    outcome: EnrollStageOutcome<ManagerInstallDecision>,
    acceptedMessage: String,
    fallback: suspend () -> Int,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
    stageLabel: String,
): Int = when (val decision = outcome.value) {
    is ManagerInstallDecision.Accepted -> {
        output(acceptedMessage.redactClientAgentCredentials(secrets), false)
        val cleanupIssue = decision.stepCleanupIssue ?: outcome.cleanupIssue
        if (cleanupIssue != null) {
            output("Warning: $stageLabel cleanup failed after acceptance ($cleanupIssue).".redactClientAgentCredentials(secrets), true)
        }
        0
    }
    is ManagerInstallDecision.FallbackAllowed -> {
        if (outcome.cleanupIssue != null) {
            output(
                "Error: configuration is saved, but $stageLabel cleanup failed (${outcome.cleanupIssue}); did not launch fallback background daemon.".redactClientAgentCredentials(secrets),
                true,
            )
            1
        } else {
            output(decision.warning.redactClientAgentCredentials(secrets), true)
            fallback()
        }
    }
    is ManagerInstallDecision.StopBeforeRun -> {
        val suffix = outcome.cleanupIssue?.let { " Cleanup issue: $it." }.orEmpty()
        output("Error: configuration is saved; ${decision.message}$suffix".redactClientAgentCredentials(secrets), true)
        1
    }
    is ManagerInstallDecision.RunUnconfirmed -> {
        val cleanupIssue = decision.stepCleanupIssue ?: outcome.cleanupIssue
        val suffix = cleanupIssue?.let { " Cleanup issue: $it." }.orEmpty()
        output("Error: configuration is saved; ${decision.message}$suffix".redactClientAgentCredentials(secrets), true)
        1
    }
}

private suspend fun launchPosixBackgroundDaemon(
    home: Path,
    kodexBin: Path,
    savedConfigPath: Path,
    fileSystem: CoroutineFileSystem,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    val logFile = daemonFallbackLog(home)
    fileSystem.createDirectories(checkNotNull(logFile.parent))
    val command = ProcessCommand(
        executable = "/bin/sh",
        arguments = listOf(
            "-c",
            PosixFallbackShScript,
            "kodex-daemon-fallback",
            logFile.toString(),
            kodexBin.toString(),
            "daemon",
            "run",
            "--config",
            savedConfigPath.toString(),
            DaemonAutoUpdateHandoffFlag,
        ),
    )
    val safeLog = logFile.toString().safeEnrollDisplay(secrets)
    return when (val outcome = runEnrollFallbackLauncher(command)) {
        is EnrollFallbackOutcome.Exited ->
            if (outcome.exitCode == 0) {
                output("Submitted background Kodex daemon launch request (log=$safeLog).", false)
                0
            } else {
                output(
                    "Error: configuration is saved; background daemon submitter exited with status ${outcome.exitCode} (log=$safeLog); outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                    true,
                )
                1
            }
        EnrollFallbackOutcome.TimedOut -> {
            output(
                "Error: configuration is saved; background daemon submission did not report completion within 20s (log=$safeLog); outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                true,
            )
            1
        }
        is EnrollFallbackOutcome.Failed -> {
            output(
                "Error: configuration is saved; background daemon submission failed (${outcome.issue}, log=$safeLog); outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                true,
            )
            1
        }
    }
}

private suspend fun launchWindowsBackgroundDaemon(
    kodexBin: Path,
    savedConfigPath: Path,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    val argumentList = windowsCommandLine(
        "daemon",
        listOf("run", "--config", savedConfigPath.toString(), DaemonAutoUpdateHandoffFlag),
    )
    val command = ProcessCommand(
        executable = "powershell.exe",
        arguments = listOf(
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            WindowsFallbackPowerShellScript,
        ),
        environment = mapOf(
            WindowsEnrollFilePathEnv to kodexBin.toString(),
            WindowsEnrollArgListEnv to argumentList,
        ),
    )
    return when (val outcome = runEnrollFallbackLauncher(command)) {
        is EnrollFallbackOutcome.Exited ->
            if (outcome.exitCode == 0) {
                output("Submitted background Kodex daemon launch request on Windows.", false)
                0
            } else {
                output(
                    "Error: configuration is saved; Windows background daemon submitter exited with status ${outcome.exitCode}; outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                    true,
                )
                1
            }
        EnrollFallbackOutcome.TimedOut -> {
            output(
                "Error: configuration is saved; Windows background daemon submission did not report completion within 20s; outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                true,
            )
            1
        }
        is EnrollFallbackOutcome.Failed -> {
            output(
                "Error: configuration is saved; Windows background daemon submission failed (${outcome.issue}); outcome cannot be confirmed and was not retried.".redactClientAgentCredentials(secrets),
                true,
            )
            1
        }
    }
}

private fun String.safeEnrollDisplay(secrets: Collection<String>): String {
    val redacted = redactClientAgentCredentials(secrets)
    if (redacted != this || any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
        return "<omitted>"
    }
    return this
}

internal fun resolveMacosDaemonLoginShell(env: (String) -> String?): String {
    val raw = env("SHELL")?.trim()?.takeIf(String::isNotEmpty) ?: return "/bin/zsh"
    val name = raw.trimEnd('/').substringAfterLast('/')
    return when (name) {
        "bash" -> "/bin/bash"
        "sh" -> "/bin/sh"
        else -> "/bin/zsh"
    }
}

internal fun buildMacosDaemonExecCommand(kodexBin: Path, configFlag: String): String {
    val execPart = "exec ${posixSingleQuote(kodexBin.toString())} daemon run$configFlag"
    val binDir = parentDirectoryOf(kodexBin.toString()) ?: return execPart
    val quotedDir = posixSingleQuote(binDir)
    return "case \":\$PATH:\" in *:$quotedDir:*) ;; *) export PATH=$quotedDir\"\${PATH:+:\$PATH}\" ;; esac; $execPart"
}

private fun posixSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")
