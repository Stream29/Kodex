package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.Path

private const val PosixWindowsDaemonHandoffUnsupportedMessage: String =
    "Windows foreground daemon waiting parent is unsupported on POSIX platforms."

public actual fun consumeWindowsDaemonChildSession(arguments: List<String>): WindowsDaemonChildIntake =
    WindowsDaemonChildIntake.NotChild

public actual suspend fun verifyWindowsEnrollChildLaunch(
    session: WindowsDaemonChildSession,
    compiledVersion: String,
    actualEnrollTarget: DaemonLaunchTarget.Enroll,
    distributionService: KodexManagedDistributionService,
    env: ((String) -> String?)?,
): String? {
    currentCoroutineContext().ensureActive()
    return PosixWindowsDaemonHandoffUnsupportedMessage
}

public actual suspend fun runWindowsForegroundDaemonParent(
    parentCompiledVersion: String,
    runArguments: List<String>,
    explicitInstallDir: Path?,
    workingDirectory: String?,
    allowClaimOfficialUnbound: Boolean,
    outerSession: WindowsDaemonChildSession?,
    resolveRunTarget: suspend () -> DaemonLaunchTarget.Run,
    distributionService: KodexManagedDistributionService,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    currentCoroutineContext().ensureActive()
    output(PosixWindowsDaemonHandoffUnsupportedMessage, true)
    return 1
}

public actual suspend fun runWindowsEnrolledForegroundParent(
    parentCompiledVersion: String,
    savedConfigPath: Path,
    savedRunTarget: DaemonLaunchTarget.Run,
    allowInsecureLoopback: Boolean,
    explicitInstallDir: Path?,
    workingDirectory: String?,
    outerSession: WindowsDaemonChildSession?,
    resolveSavedRunTarget: suspend () -> DaemonLaunchTarget.Run,
    distributionService: KodexManagedDistributionService,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    currentCoroutineContext().ensureActive()
    output(PosixWindowsDaemonHandoffUnsupportedMessage, true)
    return 1
}

public actual suspend fun runWindowsForegroundEnrollUpgradeParent(
    parentCompiledVersion: String,
    enrollArguments: List<String>,
    enrollTarget: DaemonLaunchTarget.Enroll,
    allowInsecureLoopback: Boolean,
    explicitInstallDir: Path?,
    workingDirectory: String?,
    outerSession: WindowsDaemonChildSession?,
    resolveEnrollTarget: suspend () -> DaemonLaunchTarget.Enroll,
    distributionService: KodexManagedDistributionService,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int {
    currentCoroutineContext().ensureActive()
    output(PosixWindowsDaemonHandoffUnsupportedMessage, true)
    return 1
}
