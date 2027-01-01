package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One-shot supervisor contract env var consumed and stripped at earliest CLI entry (`linux` or `launchd`). */
public const val KodexDaemonSupervisorEnvVar: String = "KODEX_DAEMON_SUPERVISOR"

/** Linux supervised exit code for proven retryable startup failure before side effects (`EX_TEMPFAIL`). */
public const val DaemonSupervisorRetryableExitCode: Int = 75

/** Linux supervised exit code for confirmed permanent installation block (`EX_CONFIG`). */
public const val DaemonSupervisorPermanentBlockExitCode: Int = 78

/** Platform-matched external/system supervisor mode parsed from [KodexDaemonSupervisorEnvVar]. */
public enum class KodexDaemonSupervisorMode {
    None,
    Linux,
    Launchd,
}

/**
 * Single-binary managed launch and post-handoff verification context (§2–§3).
 *
 * Captured once at native CLI startup (after clearing one-shot handoff environment variables).
 * Contains zero credentials. Any managed `daemon run` supplied with this context enforces
 * installation eligibility, receipt binding, and startup image verification before connecting
 * and hard-rejects with exit code `1` on failure without falling back to unmanaged execution.
 */
public data class ClientAgentManagedLaunchContext(
    /** Explicit installation directory override, or `null` to resolve the host's installation layout. */
    public val installDir: Path? = null,
    /** Non-secret `(httpBaseUrl, environmentId, expectedBackendInstanceId)` asserted across handoff. */
    public val expectedRunTarget: DaemonLaunchTarget.Run? = null,
    /** Expected `(version, sha256, releaseOrigin, allowInsecureLoopback)` verified via `verifyHandoffLaunch`. */
    public val handoffExpectation: KodexInstallationHandoffExpectation? = null,
    /** Permits claiming an unbound official default single binary matching current official manifest v2. */
    public val allowClaimOfficialUnbound: Boolean = false,
)

/**
 * Verified non-secret handoff payload returned only after a managed `daemon run` finishes draining
 * with primary reason `"auto-update"`, completes resource teardown and signal unregistration without
 * observing shutdown signals, verifies a committed newer receipt and formal entry on disk, and
 * releases the instance lock.
 *
 * Consumed by POSIX `exec` (same PID, no login shell) and the Windows waiting parent.
 */
public data class ClientAgentRunHandoffTarget(
    /** Canonical absolute path of the verified formal `kodex[.exe]` entry to launch next. */
    public val entryExecutablePath: Path,
    /** Canonical installation directory owning [entryExecutablePath] and its receipt. */
    public val installDir: Path,
    /** Exact non-secret target identity verified before handoff and re-verified by the successor. */
    public val runTarget: DaemonLaunchTarget.Run,
    /** Verified version, SHA-256, release origin, and loopback consent for successor startup verification. */
    public val expectation: KodexInstallationHandoffExpectation,
) {
    /** Converts this handoff target into a canonical non-secret wire payload for one-shot IPC/env transfer. */
    public fun toWirePayload(): ClientAgentRunHandoffPayload = ClientAgentRunHandoffPayload(
        installDir = installDir.toString(),
        runTarget = runTarget,
        expectedVersion = expectation.expectedVersion,
        expectedSha256 = expectation.expectedSha256,
        releaseOrigin = expectation.releaseOrigin,
        allowInsecureLoopback = expectation.allowInsecureLoopback,
        linuxHandoffDirTuple = expectation.linuxHandoffDirTuple,
    )
}

/**
 * Canonical non-secret serialization envelope for one-shot handoff propagation across POSIX `exec`
 * or Windows child-to-parent restart (§2–§3). Never stores tokens or credentials.
 */
@Serializable
public data class ClientAgentRunHandoffPayload(
    @SerialName("install_dir") public val installDir: String? = null,
    @SerialName("run_target") public val runTarget: DaemonLaunchTarget.Run,
    @SerialName("expected_version") public val expectedVersion: String,
    @SerialName("expected_sha256") public val expectedSha256: String,
    @SerialName("release_origin") public val releaseOrigin: String,
    @SerialName("allow_insecure_loopback") public val allowInsecureLoopback: Boolean = false,
    @SerialName("linux_handoff_dir_tuple") public val linuxHandoffDirTuple: KodexLinuxHandoffDirTuple? = null,
) {
    /** Converts this validated wire payload into a [ClientAgentManagedLaunchContext] for successor admission. */
    public fun toManagedLaunchContext(
        allowClaimOfficialUnbound: Boolean = false,
    ): ClientAgentManagedLaunchContext = ClientAgentManagedLaunchContext(
        installDir = installDir?.takeIf(String::isNotBlank)?.let(::Path),
        expectedRunTarget = runTarget,
        handoffExpectation = KodexInstallationHandoffExpectation(
            expectedVersion = expectedVersion,
            expectedSha256 = expectedSha256,
            releaseOrigin = releaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
            linuxHandoffDirTuple = linuxHandoffDirTuple,
        ),
        allowClaimOfficialUnbound = allowClaimOfficialUnbound,
    )
}

/**
 * Structured outcome of one `kodex daemon run` execution cycle.
 *
 * Callers must perform a platform handoff (POSIX `exec` or Windows waiting-parent respawn) ONLY
 * when [Handoff] is returned.
 */
public sealed interface ClientAgentRunOutcome {
    public val exitCode: Int

    public data class Exited(
        override val exitCode: Int,
        public val exitCategory: KodexManagedExitCategory = KodexManagedExitCategory.GeneralFailure,
    ) : ClientAgentRunOutcome

    public data class Handoff(
        override val exitCode: Int = DaemonAutoUpdateRestartExitCode,
        public val handoff: ClientAgentRunHandoffTarget,
    ) : ClientAgentRunOutcome
}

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
    /** Retained solely for CLI syntax compatibility (§3); does not gate or disable managed auto-update. */
    public val autoUpdateHandoff: Boolean = false,
    /** Explicit single-binary managed launch context. */
    public val managedLaunch: ClientAgentManagedLaunchContext? = null,
    /** Platform-matched supervisor mode captured once at earliest CLI entry (never guessed). */
    public val supervisorMode: KodexDaemonSupervisorMode = KodexDaemonSupervisorMode.None,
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

/** Encodes a non-secret [ClientAgentRunHandoffPayload] into canonical JSON for one-shot handoff transfer. */
public expect fun encodeClientAgentRunHandoffPayload(payload: ClientAgentRunHandoffPayload): String

/** Strictly decodes and validates a [ClientAgentRunHandoffPayload], returning `null` if malformed or invalid. */
public expect fun decodeClientAgentRunHandoffPayload(json: String): ClientAgentRunHandoffPayload?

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
 * Runs the Client Agent outbound WebSocket daemon (`kodex daemon run`), returning either a
 * terminal [ClientAgentRunOutcome.Exited] or a verified [ClientAgentRunOutcome.Handoff].
 *
 * Returns [ClientAgentRunOutcome.Handoff] only for a managed run when the first accepted shutdown
 * reason is `"auto-update"`, no shutdown signal or cancellation was observed, drain and resource
 * teardown completed cleanly, the instance lock was released, and a committed newer receipt and
 * formal entry are verified on disk (or when admission discovers an already-installed newer `B > A`).
 */
public expect suspend fun executeClientAgentRunWithOutcome(
    options: ClientAgentDaemonOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): ClientAgentRunOutcome

/**
 * Runs the Client Agent outbound WebSocket daemon (`kodex daemon run`),
 * returning the process exit code (`85` when a verified auto-update handoff is required).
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
 * Single-binary managed launch and single-reentry verification context for `kodex daemon enroll` (§2–§3).
 *
 * Captured once at native CLI startup (after clearing one-shot handoff environment variables).
 * Contains zero credentials. Enforces installation eligibility, receipt binding, startup image
 * verification, and a forced pre-redeem update check before any token redemption occurs.
 */
public data class ClientAgentEnrollManagedLaunchContext(
    /** Explicit installation directory override, or `null` to resolve the host's installation layout. */
    public val installDir: Path? = null,
    /** Non-secret canonical enroll backend URL verified before a pre-redeem update re-entry. */
    public val expectedEnrollTarget: DaemonLaunchTarget.Enroll? = null,
    /** Expected `(version, sha256, releaseOrigin, allowInsecureLoopback)` verified after single pre-redeem handoff. */
    public val handoffExpectation: KodexInstallationHandoffExpectation? = null,
    /** Permits claiming an unbound official default single binary matching current official manifest v2. */
    public val allowClaimOfficialUnbound: Boolean = false,
    /**
     * `true` when this process is the single permitted pre-redeem update re-entry; prohibits any
     * further pre-redeem re-entry so enroll re-enters at most once before redeeming (§3).
     */
    public val preRedeemUpdateAttempted: Boolean = false,
    /**
     * `true` only when the prior enroll process already verified the bound manifest matched
     * [handoffExpectation] during [preRedeemUpdateAttempted]; when `false`, the re-entered process
     * performs one read-only manifest check and refuses to redeem if a newer release exists.
     */
    public val manifestVerifiedBeforeHandoff: Boolean = false,
)

/**
 * Verified non-secret pre-redeem update handoff returned by [executeClientAgentEnrollWithOutcome]
 * BEFORE any enrollment token redemption or configuration write occurs (§3).
 *
 * Callers may re-enter `kodex daemon enroll` at most once using [entryExecutablePath] and
 * [toWirePayload]; if startup fails or outcome is unknown, callers must stop without retrying.
 */
public data class ClientAgentEnrollPreRedeemHandoffTarget(
    /** Canonical absolute path of the verified formal `kodex[.exe]` entry to launch once. */
    public val entryExecutablePath: Path,
    /** Canonical installation directory owning [entryExecutablePath] and its receipt. */
    public val installDir: Path,
    /** Exact canonical non-secret enroll backend URL verified before handoff. */
    public val enrollTarget: DaemonLaunchTarget.Enroll,
    /** Verified newer version, SHA-256, release origin, and loopback consent for startup verification. */
    public val expectation: KodexInstallationHandoffExpectation,
    /** `true` when the bound manifest was already verified to match [expectation]. */
    public val manifestVerified: Boolean,
) {
    /** Converts this pre-redeem handoff into a canonical non-secret wire payload. */
    public fun toWirePayload(): ClientAgentEnrollPreRedeemHandoffPayload =
        ClientAgentEnrollPreRedeemHandoffPayload(
            installDir = installDir.toString(),
            enrollTarget = enrollTarget,
            expectedVersion = expectation.expectedVersion,
            expectedSha256 = expectation.expectedSha256,
            releaseOrigin = expectation.releaseOrigin,
            allowInsecureLoopback = expectation.allowInsecureLoopback,
            manifestVerified = manifestVerified,
            linuxHandoffDirTuple = expectation.linuxHandoffDirTuple,
        )
}

/**
 * Canonical non-secret wire envelope for the single permitted pre-redeem `daemon enroll`
 * handoff across POSIX `exec` or Windows outer waiting parent (§3). Never stores tokens or argv.
 */
@Serializable
public data class ClientAgentEnrollPreRedeemHandoffPayload(
    @SerialName("install_dir") public val installDir: String? = null,
    @SerialName("enroll_target") public val enrollTarget: DaemonLaunchTarget.Enroll,
    @SerialName("expected_version") public val expectedVersion: String,
    @SerialName("expected_sha256") public val expectedSha256: String,
    @SerialName("release_origin") public val releaseOrigin: String,
    @SerialName("allow_insecure_loopback") public val allowInsecureLoopback: Boolean = false,
    @SerialName("manifest_verified") public val manifestVerified: Boolean = false,
    @SerialName("linux_handoff_dir_tuple") public val linuxHandoffDirTuple: KodexLinuxHandoffDirTuple? = null,
) {
    /** Converts this validated wire payload into a single-reentry [ClientAgentEnrollManagedLaunchContext]. */
    public fun toManagedLaunchContext(): ClientAgentEnrollManagedLaunchContext =
        ClientAgentEnrollManagedLaunchContext(
            installDir = installDir?.takeIf(String::isNotBlank)?.let(::Path),
            expectedEnrollTarget = enrollTarget,
            handoffExpectation = KodexInstallationHandoffExpectation(
                expectedVersion = expectedVersion,
                expectedSha256 = expectedSha256,
                releaseOrigin = releaseOrigin,
                allowInsecureLoopback = allowInsecureLoopback,
                linuxHandoffDirTuple = linuxHandoffDirTuple,
            ),
            allowClaimOfficialUnbound = false,
            preRedeemUpdateAttempted = true,
            manifestVerifiedBeforeHandoff = manifestVerified,
        )
}

/**
 * Verified non-secret foreground continuation returned by [executeClientAgentEnrollWithOutcome]
 * ONLY after single-use token redemption and unified configuration persistence both succeeded (§3).
 *
 * Carries ONLY the verified formal entry path from the installation transaction, the actual
 * absolute saved configuration path, the non-secret saved [runTarget], scoped loopback consent,
 * and installation handoff expectation. Never contains enrollment tokens, agent/client tokens,
 * or original `enroll` argv.
 */
public data class ClientAgentEnrollForegroundRunTarget(
    /** Canonical absolute path of the verified formal `kodex[.exe]` entry from the installation transaction. */
    public val entryExecutablePath: Path,
    /** Canonical installation directory owning [entryExecutablePath] and its receipt. */
    public val installDir: Path,
    /** Actual absolute path where the enrolled unified configuration was persisted. */
    public val savedConfigPath: Path,
    /** Exact non-secret `(httpBaseUrl, environmentId, expectedBackendInstanceId)` of the saved daemon. */
    public val runTarget: DaemonLaunchTarget.Run,
    /** Scoped loopback flag persisted for the saved target. */
    public val allowInsecureLoopback: Boolean,
    /** Verified installation identity `(version, sha256, releaseOrigin, allowInsecureLoopback)` for `run`. */
    public val expectation: KodexInstallationHandoffExpectation,
) {
    init {
        require(entryExecutablePath.isAbsolute) { "entryExecutablePath must be absolute." }
        require(installDir.isAbsolute) { "installDir must be absolute." }
        require(savedConfigPath.isAbsolute) { "savedConfigPath must be absolute." }
    }

    /**
     * Minimal non-secret CLI arguments to launch `daemon run` from the saved configuration.
     * Never includes enrollment tokens, daemon tokens, or original `enroll` arguments.
     */
    public fun runArguments(): List<String> = buildList {
        add("daemon")
        add("run")
        add("--config")
        add(savedConfigPath.toString())
        if (allowInsecureLoopback) {
            add("--allow-insecure-local")
        }
    }

    /**
     * Converts this foreground continuation into a [ClientAgentRunHandoffTarget] so POSIX `exec`
     * and the Windows `run` waiting parent reuse the exact same non-secret run handoff type.
     */
    public fun toRunHandoffTarget(): ClientAgentRunHandoffTarget = ClientAgentRunHandoffTarget(
        entryExecutablePath = entryExecutablePath,
        installDir = installDir,
        runTarget = runTarget,
        expectation = expectation,
    )

    /**
     * Converts this foreground continuation into minimal non-secret [ClientAgentDaemonOptions]
     * containing only [savedConfigPath], [allowInsecureLoopback], and managed target/image binding.
     */
    public fun toDaemonOptions(): ClientAgentDaemonOptions = ClientAgentDaemonOptions(
        configPath = savedConfigPath.toString(),
        allowInsecureLocal = allowInsecureLoopback,
        managedLaunch = ClientAgentManagedLaunchContext(
            installDir = installDir,
            expectedRunTarget = runTarget,
            handoffExpectation = expectation,
            allowClaimOfficialUnbound = false,
        ),
    )
}

/**
 * Structured outcome of one `kodex daemon enroll` invocation.
 *
 * - [Exited]: terminal result (either pre-redeem failure with zero redemption, or post-save
 *   background service / unmanaged foreground completion).
 * - [PreRedeemUpdateHandoff]: returned ONLY BEFORE token redemption when a single pre-redeem
 *   update re-entry into a verified newer binary is required (§3). Callers may perform this
 *   re-entry at most once and must never retry on launch failure or unknown status.
 * - [ForegroundRunHandoff]: returned ONLY AFTER single redemption and configuration save succeed
 *   in managed foreground mode (§3). Callers continue into `daemon run` using ONLY [handoff]'s
 *   non-secret entry path, saved config path, and saved run target—never passing enrollment tokens
 *   or `enroll` argv.
 */
public sealed interface ClientAgentEnrollOutcome {
    public val exitCode: Int

    public data class Exited(override val exitCode: Int) : ClientAgentEnrollOutcome

    public data class PreRedeemUpdateHandoff(
        override val exitCode: Int = DaemonAutoUpdateRestartExitCode,
        public val handoff: ClientAgentEnrollPreRedeemHandoffTarget,
    ) : ClientAgentEnrollOutcome

    public data class ForegroundRunHandoff(
        override val exitCode: Int = 0,
        public val handoff: ClientAgentEnrollForegroundRunTarget,
    ) : ClientAgentEnrollOutcome
}

/** Encodes a non-secret [ClientAgentEnrollPreRedeemHandoffPayload] into canonical JSON for one-shot transfer. */
public expect fun encodeClientAgentEnrollPreRedeemHandoffPayload(
    payload: ClientAgentEnrollPreRedeemHandoffPayload,
): String

/** Strictly decodes and validates a [ClientAgentEnrollPreRedeemHandoffPayload], returning `null` if malformed or invalid. */
public expect fun decodeClientAgentEnrollPreRedeemHandoffPayload(
    json: String,
): ClientAgentEnrollPreRedeemHandoffPayload?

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
    /** Explicit single-binary managed launch context. */
    public val managedLaunch: ClientAgentEnrollManagedLaunchContext? = null,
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
 * Exchanges a single-use enrollment token after managed pre-redeem verification, persists unified
 * `~/.kodex/auth.yml`, and returns a structured [ClientAgentEnrollOutcome].
 *
 * - Returns [ClientAgentEnrollOutcome.PreRedeemUpdateHandoff] ONLY before redemption when at most
 *   one pre-redeem update re-entry is required; failure before redemption never consumes the token.
 * - Returns [ClientAgentEnrollOutcome.ForegroundRunHandoff] ONLY after redemption and save succeed
 *   in managed foreground mode, supplying solely non-secret `run` continuation parameters.
 * - In background mode, submits via the platform service manager (with at most one pre-run fallback
 *   and zero retry after any unconfirmed run request) and returns [ClientAgentEnrollOutcome.Exited].
 *
 * @throws kotlinx.coroutines.CancellationException when the caller is cancelled.
 */
public expect suspend fun executeClientAgentEnrollWithOutcome(
    options: ClientAgentEnrollOptions,
    protocolVersion: String,
    output: (message: String, error: Boolean) -> Unit = { message, _ -> println(message) },
    env: ((String) -> String?)? = null,
): ClientAgentEnrollOutcome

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

/** Executes verified Linux same-PID `fexecve` from a dirfd-relative ELF fd; never retries by path. */
public expect fun executeLinuxVerifiedFdHandoff(
    installDir: Path,
    entryFileName: String,
    expectedTuple: KodexLinuxHandoffDirTuple,
    expectedSha256: String,
    arguments: List<String>,
    environment: Map<String, String?>,
): Nothing
