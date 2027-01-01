@file:OptIn(io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.protocol.selectDaemonEnrollTarget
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
private val EnrollPreRedeemHandoffPayloadJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
    isLenient = false
    exceptionsWithDebugInfo = false
}

public actual fun encodeClientAgentEnrollPreRedeemHandoffPayload(
    payload: ClientAgentEnrollPreRedeemHandoffPayload,
): String {
    validateEnrollPreRedeemHandoffPayload(payload)
    validateEnrollLinuxHandoffTuple(payload.linuxHandoffDirTuple)
    return EnrollPreRedeemHandoffPayloadJson.encodeToString(
        ClientAgentEnrollPreRedeemHandoffPayload.serializer(),
        payload,
    )
}

public actual fun decodeClientAgentEnrollPreRedeemHandoffPayload(
    json: String,
): ClientAgentEnrollPreRedeemHandoffPayload? = try {
    val decoded = EnrollPreRedeemHandoffPayloadJson.decodeFromString(
        ClientAgentEnrollPreRedeemHandoffPayload.serializer(),
        json,
    )
    validateEnrollPreRedeemHandoffPayload(decoded)
    validateEnrollLinuxHandoffTuple(decoded.linuxHandoffDirTuple)
    decoded
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun validateEnrollLinuxHandoffTuple(tuple: KodexLinuxHandoffDirTuple?) {
    if (tuple == null) return
    require(tuple.deviceId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
        "linuxHandoffDirTuple.deviceId must not contain CR, LF, or NUL."
    }
    require(tuple.directoryId.none { it == '\u0000' || it == '\r' || it == '\n' }) {
        "linuxHandoffDirTuple.directoryId must not contain CR, LF, or NUL."
    }
}

public actual suspend fun executeClientAgentEnrollWithOutcome(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): ClientAgentEnrollOutcome = executeClientAgentEnrollInternalWithOutcome(
    options = options,
    protocolVersion = protocolVersion,
    output = output,
    env = env,
    runForeground = { daemonOpts, out, e -> executeClientAgentRun(daemonOpts, protocolVersion, out, e) },
)

public actual suspend fun executeClientAgentEnroll(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int = executeClientAgentEnrollInternal(
    options = options,
    protocolVersion = protocolVersion,
    output = output,
    env = env,
    runForeground = { daemonOpts, out, e -> executeClientAgentRun(daemonOpts, protocolVersion, out, e) },
)

internal suspend fun executeClientAgentEnrollInternal(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    httpClient: HttpClient? = null,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    osPlatform: OsPlatform = currentOsPlatform(),
    runForeground: suspend (ClientAgentDaemonOptions, (String, Boolean) -> Unit, ((String) -> String?)?) -> Int =
        { _, _, _ -> error("Foreground daemon runner was not supplied.") },
    distributionService: KodexManagedDistributionService? = null,
    installationService: KodexInstallationService? = null,
    validateExplicitWrapper: (suspend (String, OsPlatform, CoroutineFileSystem) -> Path)? = null,
): Int {
    val effectiveEnv = env ?: ::environmentVariable
    return when (
        val outcome = executeClientAgentEnrollInternalWithOutcome(
            options = options,
            protocolVersion = protocolVersion,
            output = output,
            env = effectiveEnv,
            httpClient = httpClient,
            fileSystem = fileSystem,
            osPlatform = osPlatform,
            runForeground = runForeground,
            distributionService = distributionService,
            installationService = installationService,
            validateExplicitWrapper = validateExplicitWrapper,
        )
    ) {
        is ClientAgentEnrollOutcome.Exited -> outcome.exitCode
        is ClientAgentEnrollOutcome.PreRedeemUpdateHandoff -> outcome.exitCode
        is ClientAgentEnrollOutcome.ForegroundRunHandoff -> runForeground(
            outcome.handoff.toDaemonOptions(),
            output,
            effectiveEnv,
        )
    }
}

internal suspend fun executeClientAgentEnrollInternalWithOutcome(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    httpClient: HttpClient? = null,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    osPlatform: OsPlatform = currentOsPlatform(),
    runForeground: suspend (ClientAgentDaemonOptions, (String, Boolean) -> Unit, ((String) -> String?)?) -> Int =
        { _, _, _ -> error("Foreground daemon runner was not supplied.") },
    distributionService: KodexManagedDistributionService? = null,
    installationService: KodexInstallationService? = null,
    validateExplicitWrapper: (suspend (String, OsPlatform, CoroutineFileSystem) -> Path)? = null,
): ClientAgentEnrollOutcome {
    val effectiveEnv = env ?: ::environmentVariable
    val secrets = mutableListOf<String>()
    var isManaged = false
    return try {
        val cleanToken = options.enrollmentToken.trim()
        require(cleanToken.isNotEmpty() && cleanToken.none { it.isWhitespace() || it.isISOControl() }) {
            "Enrollment token must be non-blank and must not contain whitespace."
        }
        secrets += cleanToken
        val allowInsecureLoopback = allowDaemonLoopback(options.allowInsecureLocal, effectiveEnv)
        val managedContext = resolveEnrollManagedLaunchContext(options)
        isManaged = managedContext != null
        val target = if (managedContext != null) {
            selectDaemonEnrollTarget(options.backendUrl, allowInsecureLoopback)
        } else {
            DaemonLaunchTarget.Enroll(
                validateBackendEndpoint(options.backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true).httpBaseUrl,
            )
        }
        val normalizedName = normalizeOptionalEnvironmentDisplayName(options.displayName)
        val hostname = options.hostname?.trim()?.takeIf { it.isNotEmpty() } ?: defaultHostname()
        require(hostname.isNotBlank()) { "Hostname must not be blank." }

        val configPath = options.configPath?.trim()?.takeIf { it.isNotEmpty() }?.let(::Path)
            ?: defaultKodexAuthFile(effectiveEnv)

        val explicitWrapper: Path? = if (managedContext != null && !options.foreground && options.kodexBin != null) {
            val validator = validateExplicitWrapper ?: ::validateManagedEnrollWrapper
            validator(options.kodexBin, osPlatform, fileSystem)
        } else {
            null
        }

        var resolvedDistributionForEnroll: KodexManagedDistributionService? = null
        val admitted: ManagedEnrollAdmission.Admitted? = if (managedContext != null) {
            val resolvedDistribution = (distributionService ?: createKodexManagedDistributionService()).also {
                resolvedDistributionForEnroll = it
            }
            val resolvedInstallation = installationService ?: defaultKodexInstallationService()
            when (
                val admission = admitAndUpdateBeforeEnrollRedeem(
                    target = target,
                    allowInsecureLoopback = allowInsecureLoopback,
                    protocolVersion = protocolVersion,
                    managedContext = managedContext,
                    env = effectiveEnv,
                    distributionService = resolvedDistribution,
                    installationService = resolvedInstallation,
                )
            ) {
                is ManagedEnrollAdmission.Admitted -> admission
                is ManagedEnrollAdmission.PreRedeemHandoff -> {
                    val handoff = attachLinuxV2TupleToPreRedeemHandoff(
                        handoff = admission.handoff,
                        osPlatform = osPlatform,
                        protocolVersion = protocolVersion,
                        env = effectiveEnv,
                        distributionService = resolvedDistribution,
                    ) ?: run {
                        output(
                            "Error: Failed to verify Linux v2 installation directory evidence before enroll handoff; enrollment token was not redeemed.",
                            true,
                        )
                        return ClientAgentEnrollOutcome.Exited(1)
                    }
                    output(
                        "Kodex binary ${handoff.expectation.expectedVersion} " +
                            "(${handoff.expectation.expectedSha256}) is ready before enrollment redemption; " +
                            "handing off once before redeeming.",
                        true,
                    )
                    return ClientAgentEnrollOutcome.PreRedeemUpdateHandoff(
                        exitCode = DaemonAutoUpdateRestartExitCode,
                        handoff = handoff,
                    )
                }
                is ManagedEnrollAdmission.Rejected -> {
                    output("Error: ${admission.reason.redactClientAgentCredentials(secrets)}", true)
                    return ClientAgentEnrollOutcome.Exited(1)
                }
            }
        } else {
            null
        }

        val redeemed = redeemEnrollmentToken(
            httpClient = httpClient,
            httpBaseUrl = target.httpBaseUrl,
            protocolVersion = protocolVersion,
            request = EnvironmentEnrollmentRedeemRequest(
                enrollmentToken = cleanToken,
                scope = options.scope,
                displayName = normalizedName,
                hostname = hostname,
                osPlatform = osPlatform,
            ),
        )
        secrets += redeemed.agentToken
        secrets += redeemed.clientToken

        val savedConfig = ClientAgentConfig(
            backendUrl = target.httpBaseUrl,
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
            currentCoroutineContext().ensureActive()
            if (admitted != null) {
                val savedPathText = savedConfigPath.toString()
                check(
                    savedConfigPath.isAbsolute &&
                        savedPathText.trim() == savedPathText &&
                        savedPathText.none { it == '\u0000' || it == '\r' || it == '\n' },
                ) {
                    "Enrollment saved, but the configuration path is not an unchanged absolute path. No daemon start attempted."
                }
                val foregroundExpectation = attachLinuxV2TupleToForegroundRun(
                    admitted = admitted,
                    osPlatform = osPlatform,
                    protocolVersion = protocolVersion,
                    distributionService = checkNotNull(resolvedDistributionForEnroll),
                ) ?: run {
                    output(
                        "Error: Enrollment saved, but Linux v2 installation directory evidence could not be verified for foreground handoff. Run 'kodex daemon run --config $safeSavedPath' directly.",
                        true,
                    )
                    return ClientAgentEnrollOutcome.Exited(1)
                }
                return ClientAgentEnrollOutcome.ForegroundRunHandoff(
                    exitCode = 0,
                    handoff = ClientAgentEnrollForegroundRunTarget(
                        entryExecutablePath = admitted.canonicalLayout.entryPath,
                        installDir = admitted.canonicalLayout.installDir,
                        savedConfigPath = savedConfigPath,
                        runTarget = savedConfig.runTarget(),
                        allowInsecureLoopback = allowInsecureLoopback,
                        expectation = foregroundExpectation,
                    ),
                )
            }
            val exitCode = runForeground(
                ClientAgentDaemonOptions(
                    configPath = savedConfigPath.toString(),
                    allowInsecureLocal = allowInsecureLoopback,
                ),
                output,
                effectiveEnv,
            )
            return ClientAgentEnrollOutcome.Exited(exitCode)
        }

        currentCoroutineContext().ensureActive()
        val kodexBin = if (admitted != null) {
            explicitWrapper ?: admitted.canonicalLayout.entryPath
        } else {
            resolveEnrollExecutablePath(resolveKodexBinaryPath(options.kodexBin, osPlatform, effectiveEnv), osPlatform)
        }
        val serviceExit = installAndStartDaemonService(
            osPlatform = osPlatform,
            savedConfigPath = savedConfigPath,
            kodexBin = kodexBin,
            fileSystem = fileSystem,
            env = effectiveEnv,
            secrets = secrets,
            output = output,
        )
        ClientAgentEnrollOutcome.Exited(serviceExit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (upgrade: BackendPreflightProtocolMismatch) {
        if (!isManaged) throw upgrade
        output("Enrollment protocol mismatch. Update Kodex manually; enrollment was not retried.", true)
        ClientAgentEnrollOutcome.Exited(1)
    } catch (failure: IllegalArgumentException) {
        output("Error: ${(failure.message ?: "Invalid enrollment configuration.").redactClientAgentCredentials(secrets)}", true)
        ClientAgentEnrollOutcome.Exited(1)
    } catch (failure: IllegalStateException) {
        output("Error: ${(failure.message ?: "Enrollment failed.").redactClientAgentCredentials(secrets)}", true)
        ClientAgentEnrollOutcome.Exited(1)
    }
}

private suspend fun redeemEnrollmentToken(
    httpClient: HttpClient?,
    httpBaseUrl: String,
    protocolVersion: String,
    request: EnvironmentEnrollmentRedeemRequest,
): EnvironmentEnrollmentRedeemResponse = withCloudAuthHttp(httpClient) { client ->
    val endpoint = "${httpBaseUrl.trimEnd('/')}$EnvironmentEnrollmentRedeemPath"
    val reply = client.postCloudAuthJson(
        endpoint = endpoint,
        operation = "Enrollment",
        protocolVersion = protocolVersion,
        serializer = EnvironmentEnrollmentRedeemRequest.serializer(),
        payload = request,
        secrets = listOf(request.enrollmentToken),
    )
    if (reply.status != 200) {
        reply.reject(
            summary = when (reply.status) {
                422 -> "The enrollment token is invalid, expired or bound to a different scope."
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
        "unset $KodexDaemonSupervisorEnvVar; " +
        "command -v nohup >/dev/null 2>&1 || exit 127; " +
        "[ -f \"\$1\" ] && [ -x \"\$1\" ] || exit 126; " +
        "exec </dev/null >>\"\$log\" 2>&1 || exit 3; " +
        "nohup \"\$@\" </dev/null & " +
        "pid=\$!; [ -n \"\$pid\" ] || exit 4; " +
        "exit 0"

private suspend fun attachLinuxV2TupleToPreRedeemHandoff(
    handoff: ClientAgentEnrollPreRedeemHandoffTarget,
    osPlatform: OsPlatform,
    protocolVersion: String,
    env: (String) -> String?,
    distributionService: KodexManagedDistributionService,
): ClientAgentEnrollPreRedeemHandoffTarget? {
    if (osPlatform != OsPlatform.Linux || handoff.expectation.linuxHandoffDirTuple != null) return handoff
    val layout = distributionService.resolveLayout(
        explicitInstallDir = handoff.installDir,
        targetPlatform = null,
        env = env,
    ) ?: return null
    val admission = try {
        distributionService.admitManagedLaunch(
            layout = layout,
            compiledVersion = protocolVersion,
            expectation = null,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    val ready = admission as? KodexManagedAdmissionOutcome.Ready ?: return null
    val receipt = ready.receipt
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed && it.pending == null }?.active ?: return null
    if (active.version != handoff.expectation.expectedVersion ||
        active.sha256 != handoff.expectation.expectedSha256 ||
        receipt.releaseOrigin != handoff.expectation.releaseOrigin ||
        receipt.allowInsecureLoopback != handoff.expectation.allowInsecureLoopback
    ) {
        return null
    }
    if (receipt.schemaVersion != KodexInstallationReceiptSchemaVersionV2) return handoff
    val tuple = ready.linuxDirTuple ?: return null
    return handoff.copy(
        entryExecutablePath = ready.entryExecutablePath,
        installDir = ready.canonicalInstallDir,
        expectation = handoff.expectation.copy(linuxHandoffDirTuple = tuple),
    )
}

private suspend fun attachLinuxV2TupleToForegroundRun(
    admitted: ManagedEnrollAdmission.Admitted,
    osPlatform: OsPlatform,
    protocolVersion: String,
    distributionService: KodexManagedDistributionService,
): KodexInstallationHandoffExpectation? {
    if (osPlatform != OsPlatform.Linux || admitted.expectation.linuxHandoffDirTuple != null) return admitted.expectation
    val admission = try {
        distributionService.admitManagedLaunch(
            layout = admitted.canonicalLayout,
            compiledVersion = protocolVersion,
            expectation = null,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    val ready = admission as? KodexManagedAdmissionOutcome.Ready ?: return null
    val receipt = ready.receipt
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed && it.pending == null }?.active ?: return null
    if (!ready.runningMatchesInstalled ||
        active.version != admitted.expectation.expectedVersion ||
        active.sha256 != admitted.expectation.expectedSha256 ||
        receipt.releaseOrigin != admitted.expectation.releaseOrigin ||
        receipt.allowInsecureLoopback != admitted.expectation.allowInsecureLoopback
    ) {
        return null
    }
    if (receipt.schemaVersion != KodexInstallationReceiptSchemaVersionV2) return admitted.expectation
    val tuple = ready.linuxDirTuple ?: return null
    return admitted.expectation.copy(linuxHandoffDirTuple = tuple)
}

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
    fileSystem: CoroutineFileSystem,
    env: (String) -> String?,
    secrets: Collection<String>,
    output: (String, Boolean) -> Unit,
): Int {
    require(savedConfigPath.isAbsolute && savedConfigPath.toString().trimEnd() == savedConfigPath.toString()) {
        "Configuration saved, but its absolute path cannot be passed unchanged to daemon run."
    }
    requireServiceText(savedConfigPath.toString())
    requireServiceText(kodexBin.toString())
    val home = homeDirectory(env)
    return when (osPlatform) {
        OsPlatform.Linux -> installLinuxDaemonService(home, savedConfigPath, kodexBin, fileSystem, secrets, output)
        OsPlatform.Macos -> installMacosDaemonService(home, savedConfigPath, kodexBin, fileSystem, env, secrets, output)
        OsPlatform.Windows -> installWindowsDaemonService(savedConfigPath, kodexBin, env, secrets, output)
    }
}

private suspend fun installLinuxDaemonService(
    home: Path,
    savedConfigPath: Path,
    kodexBin: Path,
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
    val execCmd = daemonShellCommand(kodexBin, savedConfigPath)
    val unitContents = """
        [Unit]
        Description=Kodex Client Agent Daemon
        After=network-online.target

        [Service]
        Type=simple
        Environment=$KodexDaemonSupervisorEnvVar=linux
        ExecStart=/bin/sh -lc ${systemdArgument(execCmd)}
        Restart=always
        RestartSec=3
        RestartPreventExitStatus=$DaemonSupervisorPermanentBlockExitCode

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
                    classifyManagerRunResult(
                        result = restart,
                        lastConfirmedStage = "systemd daemon-reload/enable succeeded",
                        action = "restart",
                    )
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
    val execCmd = buildMacosDaemonExecCommand(kodexBin, savedConfigPath)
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
        appendLine("""    <key>EnvironmentVariables</key>""")
        appendLine("""    <dict>""")
        appendLine("""        <key>$KodexDaemonSupervisorEnvVar</key>""")
        appendLine("""        <string>launchd</string>""")
        appendLine("""    </dict>""")
        appendLine("""    <key>RunAtLoad</key>""")
        appendLine("""    <true/>""")
        appendLine("""    <key>KeepAlive</key>""")
        appendLine("""    <dict>""")
        appendLine("""        <key>SuccessfulExit</key>""")
        appendLine("""        <false/>""")
        appendLine("""    </dict>""")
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
        classifyManagerRunResult(
            result = bootstrap,
            lastConfirmedStage = "launchctl bootout completed",
            action = "bootstrap",
        )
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
                    output(
                        "Warning: Windows scheduled task runs hidden without guaranteed persistent stderr capture; check 'kodex daemon status --config <path>', Task Scheduler and 'kodex environment list' after submission.".redactClientAgentCredentials(secrets),
                        true,
                    )
                    val run = runStep(
                        "schtasks /Run",
                        RawProcessCommand(
                            executable = schtasks,
                            argv = listOf("/Run", "/TN", DaemonWindowsTask),
                        ),
                    )
                    classifyManagerRunResult(
                        result = run,
                        lastConfirmedStage = "schtasks /Create succeeded",
                        action = "/Run",
                    )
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

private fun classifyManagerRunResult(
    result: EnrollStepResult,
    lastConfirmedStage: String,
    action: String,
): ManagerInstallDecision = when (result) {
    is EnrollStepResult.Exited ->
        if (result.exitCode == 0) {
            ManagerInstallDecision.Accepted(result.cleanupIssue)
        } else {
            ManagerInstallDecision.RunUnconfirmed(
                "last confirmed stage: $lastConfirmedStage; $action exited with status ${result.exitCode}; outcome cannot be confirmed and was not retried.",
                result.cleanupIssue,
            )
        }
    EnrollStepResult.TimedOut ->
        ManagerInstallDecision.RunUnconfirmed(
            "last confirmed stage: $lastConfirmedStage; $action timed out; outcome cannot be confirmed and was not retried.",
            null,
        )
    is EnrollStepResult.Failed ->
        ManagerInstallDecision.RunUnconfirmed(
            "last confirmed stage: $lastConfirmedStage; $action failed (${result.issue}); outcome cannot be confirmed and was not retried.",
            null,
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
        ),
    )
    val safeLog = logFile.toString().safeEnrollDisplay(secrets)
    return when (val outcome = runEnrollFallbackLauncher(command)) {
        is EnrollFallbackOutcome.Exited ->
            if (outcome.exitCode == 0) {
                output(
                    "Submitted background Kodex daemon launch request without restart supervision or boot autostart (log=$safeLog).",
                    false,
                )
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
        listOf("run", "--config", savedConfigPath.toString()),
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
    output(
        "Warning: Windows hidden background daemon launch has no guaranteed persistent stderr capture; check 'kodex daemon status --config <path>' and 'kodex environment list' after submission.".redactClientAgentCredentials(secrets),
        true,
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

private fun daemonShellCommand(kodexBin: Path, savedConfigPath: Path): String =
    "exec ${posixSingleQuote(kodexBin.toString())} daemon run --config ${posixSingleQuote(savedConfigPath.toString())}"

internal fun buildMacosDaemonExecCommand(kodexBin: Path, savedConfigPath: Path): String {
    val execPart = daemonShellCommand(kodexBin, savedConfigPath)
    val binDir = parentDirectoryOf(kodexBin.toString()) ?: return execPart
    require(':' !in binDir) { "Configuration saved, but the Kodex executable directory cannot be represented in PATH." }
    val quotedDir = posixSingleQuote(binDir)
    return "case \":\$PATH:\" in *:$quotedDir:*) ;; *) export PATH=$quotedDir\"\${PATH:+:\$PATH}\" ;; esac; $execPart"
}

internal fun requireServiceText(
    value: String,
    failureMessage: String = "Configuration saved, but a service path cannot be represented losslessly.",
) {
    require(value.none {
        (it.isISOControl() && it != '\t') || it == '\u2028' || it == '\u2029' || it == '\uFFFE' || it == '\uFFFF'
    } && value.encodeToByteArray().decodeToString() == value) {
        failureMessage
    }
}

private fun posixSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

// systemd parses a single -c argument before the login shell sees the POSIX quotes inside it.
private fun systemdArgument(command: String): String = buildString {
    append('"')
    for (ch in command) when (ch) {
        '\\', '"' -> append('\\').append(ch)
        '%', '$' -> append(ch).append(ch)
        '\t' -> append("\\t")
        else -> append(ch)
    }
    append('"')
}

private fun xmlEscape(value: String): String = value.also(::requireServiceText)
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")
