package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_clear_launch_value
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_free
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_launch_value
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentDaemonOptions
import io.github.stream29.kodex.clientagent.ClientAgentEnrollForegroundRunTarget
import io.github.stream29.kodex.clientagent.ClientAgentEnrollPreRedeemHandoffPayload
import io.github.stream29.kodex.clientagent.ClientAgentEnrollPreRedeemHandoffTarget
import io.github.stream29.kodex.clientagent.ClientAgentRunHandoffPayload
import io.github.stream29.kodex.clientagent.ClientAgentRunHandoffTarget
import io.github.stream29.kodex.clientagent.decodeClientAgentEnrollPreRedeemHandoffPayload
import io.github.stream29.kodex.clientagent.decodeClientAgentRunHandoffPayload
import io.github.stream29.kodex.clientagent.defaultKodexAuthFile
import io.github.stream29.kodex.clientagent.encodeClientAgentEnrollPreRedeemHandoffPayload
import io.github.stream29.kodex.clientagent.encodeClientAgentRunHandoffPayload
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffException
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffStatusException
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.io.files.Path
import kotlin.system.exitProcess

/**
 * Single-binary one-shot environment variables for non-secret POSIX `exec` / background pre-redeem
 * daemon handoff. Captured and cleared immediately at `main` entry; never written to disk or printed.
 */
internal const val KodexDaemonRunHandoffEnvVar: String = "KODEX_DAEMON_RUN_HANDOFF_V1"
internal const val KodexDaemonEnrollHandoffEnvVar: String = "KODEX_DAEMON_ENROLL_HANDOFF_V1"

internal sealed interface CliDaemonStartupHandoffState {
    data object None : CliDaemonStartupHandoffState
    data class Run(val payload: ClientAgentRunHandoffPayload) : CliDaemonStartupHandoffState
    data class EnrollPreRedeem(val payload: ClientAgentEnrollPreRedeemHandoffPayload) : CliDaemonStartupHandoffState
    data class Invalid(val reason: String) : CliDaemonStartupHandoffState
}

internal sealed interface CliLocalExecutionOutcome {
    data class Exited(val exitCode: Int) : CliLocalExecutionOutcome

    data class PosixRunExec(
        val handoff: ClientAgentRunHandoffTarget,
        val arguments: List<String>,
    ) : CliLocalExecutionOutcome

    data class EnrollPreRedeemHandoff(
        val handoff: ClientAgentEnrollPreRedeemHandoffTarget,
        val arguments: List<String>,
    ) : CliLocalExecutionOutcome

    data class PosixEnrollForegroundRunExec(
        val handoff: ClientAgentEnrollForegroundRunTarget,
    ) : CliLocalExecutionOutcome
}

@OptIn(ExperimentalForeignApi::class)
internal fun captureAndClearCliDaemonHandoffState(): CliDaemonStartupHandoffState = memScoped {
    val ok = alloc<IntVar>()
    fun readAndClear(name: String): String? {
        val rawPtr = kodex_cli_launch_value(name, ok.ptr)
        check(ok.value != 0) { "Unable to capture $name." }
        val value = try {
            rawPtr?.toKString()
        } finally {
            if (rawPtr != null) kodex_cli_free(rawPtr)
        }
        check(kodex_cli_clear_launch_value(name) != 0) { "Unable to clear $name." }
        return value
    }

    val rawRun = readAndClear(KodexDaemonRunHandoffEnvVar)
    val rawEnroll = readAndClear(KodexDaemonEnrollHandoffEnvVar)
    parseCliDaemonHandoffState(rawRun = rawRun, rawEnroll = rawEnroll)
}

internal fun parseCliDaemonHandoffState(
    rawRun: String?,
    rawEnroll: String?,
): CliDaemonStartupHandoffState {
    if (rawRun != null && rawEnroll != null) {
        return CliDaemonStartupHandoffState.Invalid(
            "Conflicting daemon run and enroll one-shot handoff environments were present.",
        )
    }
    if (rawRun != null) {
        val decoded = decodeClientAgentRunHandoffPayload(rawRun)
            ?: return CliDaemonStartupHandoffState.Invalid("Malformed daemon run handoff payload.")
        return CliDaemonStartupHandoffState.Run(decoded)
    }
    if (rawEnroll != null) {
        val decoded = decodeClientAgentEnrollPreRedeemHandoffPayload(rawEnroll)
            ?: return CliDaemonStartupHandoffState.Invalid("Malformed daemon enroll pre-redeem handoff payload.")
        return CliDaemonStartupHandoffState.EnrollPreRedeem(decoded)
    }
    return CliDaemonStartupHandoffState.None
}

/**
 * Candidate installation directory derived from the OS executable path (never `argv[0]` or `PATH`).
 * Always authoritatively verified by `KodexManagedDistributionService` against startup image & receipt.
 */
internal fun resolveCurrentCliInstallDir(): Path? =
    currentNativeExecutablePath()?.trim()?.takeIf(String::isNotEmpty)?.let { Path(it).parent }

internal suspend fun resolveDaemonRunTargetFromOptions(
    options: ClientAgentDaemonOptions,
    env: (String) -> String?,
): DaemonLaunchTarget.Run {
    val explicitLoopback = options.allowInsecureLocal || allowCliLoopback(env)
    val explicitConfigPath = options.configPath?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
    if (explicitConfigPath != null) {
        require(SystemCoroutineFileSystem.exists(explicitConfigPath)) {
            "Daemon config file does not exist: $explicitConfigPath"
        }
    }
    val defaultConfigPath = explicitConfigPath ?: defaultKodexAuthFile(env)
    val baseConfig = when {
        explicitConfigPath != null -> ClientAgentConfigStore.loadAuth(explicitConfigPath)?.daemon
            ?: throw IllegalStateException(
                "Daemon configuration is missing in $explicitConfigPath. Use the environment's /connect.sh command or `kodex daemon enroll`.",
            )
        SystemCoroutineFileSystem.exists(defaultConfigPath) &&
            (options.backendUrl == null || options.token == null || options.envId == null || options.displayName == null) -> {
            ClientAgentConfigStore.loadAuth(defaultConfigPath)?.daemon
        }
        else -> null
    }

    val effectiveBackendForMatch = options.backendUrl
        ?: baseConfig?.backendUrl
        ?: env("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
    val effectiveEnvIdForMatch = options.envId
        ?: baseConfig?.environmentId?.value
        ?: env("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
    val saved = baseConfig?.takeIf {
        effectiveBackendForMatch != null &&
            effectiveEnvIdForMatch != null &&
            it.matchesTarget(effectiveBackendForMatch, effectiveEnvIdForMatch)
    }

    val resolvedBackendUrl = options.backendUrl
        ?: saved?.backendUrl
        ?: env("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --backend-url (or KODEX_AGENT_BACKEND_URL / --config).")
    val resolvedEnvId = options.envId
        ?: saved?.environmentId?.value
        ?: env("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --env-id (or KODEX_AGENT_ENV_ID / --config).")
    val resolvedExpectedBackendId = options.expectedBackendInstanceId?.let(::BackendInstanceId)
        ?: saved?.expectedBackendInstanceId
    val effectiveLoopback = explicitLoopback || (saved?.allowInsecureLoopback == true)
    val canonicalHttpBaseUrl = validateBackendEndpoint(
        rawUrl = resolvedBackendUrl,
        allowInsecureLoopback = effectiveLoopback,
        stripAgentConnectSuffix = true,
    ).httpBaseUrl
    return DaemonLaunchTarget.Run(
        httpBaseUrl = canonicalHttpBaseUrl,
        environmentId = EnvironmentId(resolvedEnvId),
        expectedBackendInstanceId = resolvedExpectedBackendId,
    )
}

internal suspend fun resolveSavedDaemonRunTarget(
    savedConfigPath: Path,
    allowInsecureLoopback: Boolean,
): DaemonLaunchTarget.Run {
    val saved = ClientAgentConfigStore.loadAuth(savedConfigPath)?.daemon
        ?: throw IllegalStateException("Saved daemon configuration is missing in $savedConfigPath.")
    val canonicalHttpBaseUrl = validateBackendEndpoint(
        rawUrl = saved.backendUrl,
        allowInsecureLoopback = allowInsecureLoopback || saved.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    ).httpBaseUrl
    return DaemonLaunchTarget.Run(
        httpBaseUrl = canonicalHttpBaseUrl,
        environmentId = saved.environmentId,
        expectedBackendInstanceId = saved.expectedBackendInstanceId,
    )
}

internal fun performPosixDaemonRunExec(
    handoff: ClientAgentRunHandoffTarget,
    arguments: List<String>,
    writeStderr: (String) -> Unit = { writeCliText(it, error = true) },
    terminate: (Int) -> Nothing = ::exitProcess,
): Nothing {
    val executable = validatedAbsoluteHandoffPath(handoff.entryExecutablePath)
    if (executable == null || !handoff.installDir.isAbsolute) {
        writeStderr("Unable to hand off Kodex daemon after auto-update: invalid installation path.\n")
        terminate(1)
    }
    val encoded = try {
        encodeClientAgentRunHandoffPayload(handoff.toWirePayload())
    } catch (failure: Exception) {
        writeStderr("Unable to encode Kodex daemon run handoff payload: ${failure.cliDiagnostic()}\n")
        terminate(1)
    }
    executeSingleProcessHandoff(
        executable = executable,
        arguments = arguments,
        environment = mapOf(
            KodexDaemonRunHandoffEnvVar to encoded,
            KodexDaemonEnrollHandoffEnvVar to null,
            KodexCliReentryHandoffEnvVar to null,
        ),
        startFailureMessage = "Unable to restart Kodex daemon after auto-update",
        unknownStatusMessage = "Kodex daemon restart status is unknown; refusing automatic retry",
        writeStderr = writeStderr,
        terminate = terminate,
    )
}

internal fun performDaemonEnrollPreRedeemHandoff(
    handoff: ClientAgentEnrollPreRedeemHandoffTarget,
    arguments: List<String>,
    writeStderr: (String) -> Unit = { writeCliText(it, error = true) },
    terminate: (Int) -> Nothing = ::exitProcess,
): Nothing {
    val executable = validatedAbsoluteHandoffPath(handoff.entryExecutablePath)
    if (executable == null || !handoff.installDir.isAbsolute) {
        writeStderr("Unable to re-enter Kodex enroll after update: invalid installation path; enrollment token was not redeemed.\n")
        terminate(1)
    }
    val encoded = try {
        encodeClientAgentEnrollPreRedeemHandoffPayload(handoff.toWirePayload())
    } catch (failure: Exception) {
        writeStderr("Unable to encode Kodex enroll handoff payload: ${failure.cliDiagnostic()}\n")
        terminate(1)
    }
    executeSingleProcessHandoff(
        executable = executable,
        arguments = arguments,
        environment = mapOf(
            KodexDaemonEnrollHandoffEnvVar to encoded,
            KodexDaemonRunHandoffEnvVar to null,
            KodexCliReentryHandoffEnvVar to null,
        ),
        startFailureMessage = "Unable to start upgraded Kodex binary for enroll; enrollment token was not redeemed",
        unknownStatusMessage = "Upgraded Kodex enroll launch status is unknown; refusing second launch",
        writeStderr = writeStderr,
        terminate = terminate,
    )
}

internal fun performPosixEnrollForegroundRunExec(
    handoff: ClientAgentEnrollForegroundRunTarget,
    writeStderr: (String) -> Unit = { writeCliText(it, error = true) },
    terminate: (Int) -> Nothing = ::exitProcess,
): Nothing {
    val executable = validatedAbsoluteHandoffPath(handoff.entryExecutablePath)
    if (executable == null || !handoff.installDir.isAbsolute || !handoff.savedConfigPath.isAbsolute) {
        writeStderr("Enrollment saved, but the verified daemon entry or config path is invalid. Use 'kodex daemon run' with the saved configuration.\n")
        terminate(1)
    }
    val encoded = try {
        encodeClientAgentRunHandoffPayload(handoff.toRunHandoffTarget().toWirePayload())
    } catch (failure: Exception) {
        writeStderr("Enrollment saved, but failed to encode daemon run handoff: ${failure.cliDiagnostic()}\n")
        terminate(1)
    }
    executeSingleProcessHandoff(
        executable = executable,
        arguments = handoff.runArguments(),
        environment = mapOf(
            KodexDaemonRunHandoffEnvVar to encoded,
            KodexDaemonEnrollHandoffEnvVar to null,
            KodexCliReentryHandoffEnvVar to null,
        ),
        startFailureMessage = "Enrollment saved, but Kodex daemon could not start. Use 'kodex daemon run' with the saved configuration",
        unknownStatusMessage = "Enrollment saved and Kodex daemon started, but its status is unknown. Check 'kodex daemon status'; do not re-enroll",
        writeStderr = writeStderr,
        terminate = terminate,
    )
}

private fun validatedAbsoluteHandoffPath(path: Path): String? {
    val text = path.toString()
    if (!path.isAbsolute || text.isBlank() || text.any { it == '\u0000' || it == '\r' || it == '\n' }) {
        return null
    }
    return text
}

private fun executeSingleProcessHandoff(
    executable: String,
    arguments: List<String>,
    environment: Map<String, String?>,
    startFailureMessage: String,
    unknownStatusMessage: String,
    writeStderr: (String) -> Unit,
    terminate: (Int) -> Nothing,
): Nothing {
    val status = try {
        handoffProcess(executable, arguments, environment)
    } catch (failure: ProcessHandoffException) {
        writeStderr("$startFailureMessage: ${failure.cliDiagnostic()}\n")
        terminate(1)
    } catch (failure: ProcessHandoffStatusException) {
        writeStderr("$unknownStatusMessage: ${failure.cliDiagnostic()}\n")
        terminate(1)
    } catch (failure: Exception) {
        writeStderr("$startFailureMessage: ${failure.cliDiagnostic()}\n")
        terminate(1)
    }
    terminate(status)
}
