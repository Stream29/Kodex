package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.identity.ResourceScope

/**
 * Process-start snapshot from the Native CLI. A direct launch has a snapshot even without a launcher.
 * [target] is absent with older launchers. These inputs are not proof of the running binary's identity.
 */
public class ClientAgentNativeLaunchInput(
    public val target: DaemonLaunchTarget?,
    public val launcherBin: String?,
    public val coreSha256: String?,
    public val originHash: String?,
    public val windowsHandoffArmed: Boolean,
    /** SHA rejected by the Windows launcher that started this fallback; null for an ordinary launch. */
    public val failedCoreSha256: String? = null,
)

/**
 * CLI option set shared by `kodex daemon register` and `kodex daemon run`.
 */
public data class ClientAgentDaemonOptions(
    public val backendUrl: String? = null,
    public val token: String? = null,
    public val envId: String? = null,
    public val displayName: String? = null,
    public val expectedBackendInstanceId: String? = null,
    public val hostname: String? = null,
    public val configPath: String? = null,
    public val allowInsecureLocal: Boolean = false,
    public val reconnectDelayMillis: Long? = null,
    public val autoUpdateHandoff: Boolean = false,
    /** Supplied only by Native `daemon run`; null for registration and library callers. */
    public val nativeLaunch: ClientAgentNativeLaunchInput? = null,
) {
    override fun toString(): String =
        "ClientAgentDaemonOptions(" +
            "backendUrl=$backendUrl, " +
            "token=${if (token != null) "<redacted>" else "null"}, " +
            "envId=$envId, " +
            "displayName=$displayName, " +
            "expectedBackendInstanceId=$expectedBackendInstanceId, " +
            "hostname=$hostname, " +
            "configPath=$configPath, " +
            "allowInsecureLocal=$allowInsecureLocal, " +
            "reconnectDelayMillis=$reconnectDelayMillis, " +
            "autoUpdateHandoff=$autoUpdateHandoff" +
            ")"
}

/**
 * Validates and persists Client Agent daemon registration into `~/.kodex/auth.yml`,
 * returning the process exit code.
 */
public expect suspend fun executeClientAgentRegister(
    options: ClientAgentDaemonOptions,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int

/**
 * Runs the Client Agent outbound WebSocket daemon (`kodex daemon run`),
 * returning the process exit code.
 *
 * Returns [io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode] only when
 * [ClientAgentDaemonOptions.autoUpdateHandoff] is enabled (or [ClientAgentDaemonOptions.nativeLaunch]
 * carries a [io.github.stream29.kodex.env.protocol.DaemonLaunchTarget.Run] target), the first accepted
 * shutdown reason is `"auto-update"`, no shutdown signal was observed, and drain/resource teardown has completed.
 */
public expect suspend fun executeClientAgentRun(
    options: ClientAgentDaemonOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int

/**
 * Reports local daemon configuration, instance lock, user service and log locations without
 * network access or file creation. A diagnostic snapshot (even unavailable) returns 0;
 * failure to produce or write it returns 1. Cancellation propagates to the CLI boundary.
 */
public expect suspend fun executeClientAgentStatus(
    configPath: String? = null,
    json: Boolean = false,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int

/**
 * CLI options for `kodex daemon enroll`, which exchanges a single-use enrollment token,
 * persists unified `~/.kodex/auth.yml` (`daemon` + 1:1 `client_token`), and launches the daemon
 * as a background service (or foreground).
 */
public data class ClientAgentEnrollOptions(
    public val backendUrl: String,
    public val enrollmentToken: String,
    public val displayName: String? = null,
    public val hostname: String? = null,
    public val configPath: String? = null,
    public val kodexBin: String? = null,
    public val foreground: Boolean = false,
    public val allowInsecureLocal: Boolean = false,
    /** Optional assertion; the single-use token already binds the owner. */
    public val scope: ResourceScope? = null,
    /** Supplied by Native `daemon enroll`; null for library callers. */
    public val nativeLaunch: ClientAgentNativeLaunchInput? = null,
) {
    override fun toString(): String =
        "ClientAgentEnrollOptions(" +
            "backendUrl=$backendUrl, " +
            "enrollmentToken=<redacted>, " +
            "displayName=$displayName, " +
            "hostname=$hostname, " +
            "configPath=$configPath, " +
            "kodexBin=$kodexBin, " +
            "foreground=$foreground, " +
            "allowInsecureLocal=$allowInsecureLocal" +
            ")"
}

/**
 * Exchanges a single-use enrollment token, stores unified `~/.kodex/auth.yml`, and runs the daemon
 * in the foreground or submits it via the platform service manager (with at most one independent
 * background fallback before any service run request is attempted).
 *
 * Returning `0` in background mode only confirms that the service manager or fallback submitter
 * accepted the launch request, not that the daemon is online or which configuration a reused
 * service loaded. Returning `1` after configuration is saved does not prove that no side effect
 * occurred; inspect the saved configuration, service state, and running instance before retrying.
 * Cancellation propagates to the caller.
 *
 * @throws kotlinx.coroutines.CancellationException when the caller is cancelled.
 */
public expect suspend fun executeClientAgentEnroll(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): Int
