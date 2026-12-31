package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import kotlinx.io.files.Path

/**
 * Role assigned to a Windows same-exe foreground daemon child launched by a waiting parent (§3 L46).
 */
public enum class WindowsDaemonChildMode {
    RunChild,
    EnrollChild,
}

/**
 * Adopted Windows foreground child synchronization session owned by the CLI/daemon entry (§3 L46).
 *
 * Inherited parent-synchronization and shutdown-event handles have already had `HANDLE_FLAG_INHERIT`
 * stripped and all one-shot handoff environment variables cleared before this session is returned.
 * Contains zero credentials; callers must close it before process exit.
 */
public interface WindowsDaemonChildSession : AutoCloseable {
    public val mode: WindowsDaemonChildMode
    public val depth: Int

    /** Original CLI arguments with `--windows-daemon-child-v1` / `--windows-enroll-child-v1` stripped. */
    public val strippedArguments: List<String>

    /** Non-null only for [WindowsDaemonChildMode.RunChild]; passed directly into [ClientAgentDaemonOptions.managedLaunch]. */
    public val managedRunLaunch: ClientAgentManagedLaunchContext?

    /** Non-null only for [WindowsDaemonChildMode.EnrollChild]; verified before any enrollment redemption. */
    public val enrollTarget: DaemonLaunchTarget.Enroll?

    /** Non-null only for [WindowsDaemonChildMode.EnrollChild]; verified via [verifyWindowsEnrollChildLaunch]. */
    public val enrollExpectation: KodexInstallationHandoffExpectation?
}

/** Result of consuming Windows one-shot child-mode inputs at process entry. */
public sealed interface WindowsDaemonChildIntake {
    /** Current process is not a Windows foreground waiting-parent child (always returned on non-Windows). */
    public data object NotChild : WindowsDaemonChildIntake

    /** Validated Windows child session with inherited handles adopted and inheritance cleared. */
    public data class Adopted(public val session: WindowsDaemonChildSession) : WindowsDaemonChildIntake

    /** Child-mode flag or one-shot environment/handles were invalid or exceeded maximum wait depth. */
    public data class Rejected(public val detail: String) : WindowsDaemonChildIntake
}

/**
 * Immediately consumes and clears Windows one-shot handoff environment variables at process entry
 * and strips `HANDLE_FLAG_INHERIT` from adopted parent/shutdown handles. Always returns
 * [WindowsDaemonChildIntake.NotChild] on non-Windows platforms.
 */
public expect fun consumeWindowsDaemonChildSession(arguments: List<String>): WindowsDaemonChildIntake

/**
 * Verifies post-handoff startup image identity and target inside a depth-1 Windows `enroll` child
 * before redeeming any enrollment token. Returns `null` when verified, or a rejection detail string.
 * Always rejects as unsupported on non-Windows platforms.
 */
public expect suspend fun verifyWindowsEnrollChildLaunch(
    session: WindowsDaemonChildSession,
    compiledVersion: String,
    actualEnrollTarget: DaemonLaunchTarget.Enroll,
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    env: ((String) -> String?)? = null,
): String?

/**
 * Runs the Windows foreground `daemon run` waiting parent (§3 L46), returning the exit code to
 * propagate. Re-selects only after a clean exit `85` against this generation child's version and
 * the original DA30 target; never replays on launch failure, unknown wait status, or cancellation.
 * Unsupported on non-Windows platforms (writes diagnostic via [output] and returns `1`).
 */
public expect suspend fun runWindowsForegroundDaemonParent(
    parentCompiledVersion: String,
    runArguments: List<String>,
    explicitInstallDir: Path? = null,
    workingDirectory: String? = null,
    allowClaimOfficialUnbound: Boolean = false,
    outerSession: WindowsDaemonChildSession? = null,
    resolveRunTarget: suspend () -> DaemonLaunchTarget.Run,
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    env: ((String) -> String?)? = null,
): Int

/**
 * Transitions a Windows foreground `daemon enroll` process directly into the `daemon run` waiting
 * parent after configuration persistence (§3 L46), passing only [savedConfigPath] and
 * [savedRunTarget] (never enrollment argv or tokens) and enforcing max wait depth `<= 2`.
 * Unsupported on non-Windows platforms (writes diagnostic via [output] and returns `1`).
 */
public expect suspend fun runWindowsEnrolledForegroundParent(
    parentCompiledVersion: String,
    savedConfigPath: Path,
    savedRunTarget: DaemonLaunchTarget.Run,
    allowInsecureLoopback: Boolean = false,
    explicitInstallDir: Path? = null,
    workingDirectory: String? = null,
    outerSession: WindowsDaemonChildSession? = null,
    resolveSavedRunTarget: suspend () -> DaemonLaunchTarget.Run,
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    env: ((String) -> String?)? = null,
): Int

/**
 * Runs the single outer pre-redemption waiting parent for Windows foreground `daemon enroll` when
 * a verified newer binary must be entered once before redeeming the enrollment token (§3 L46).
 * Permitted only at depth `0 -> 1`; never retries on launch failure or unknown exit status.
 * Unsupported on non-Windows platforms (writes diagnostic via [output] and returns `1`).
 */
public expect suspend fun runWindowsForegroundEnrollUpgradeParent(
    parentCompiledVersion: String,
    enrollArguments: List<String>,
    enrollTarget: DaemonLaunchTarget.Enroll,
    allowInsecureLoopback: Boolean = false,
    explicitInstallDir: Path? = null,
    workingDirectory: String? = null,
    outerSession: WindowsDaemonChildSession? = null,
    resolveEnrollTarget: suspend () -> DaemonLaunchTarget.Enroll = { enrollTarget },
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    env: ((String) -> String?)? = null,
): Int
