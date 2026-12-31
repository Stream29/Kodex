package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import kotlinx.io.files.Path

private const val UnsupportedWindowsSessionMessage: String =
    "Unsupported WindowsDaemonChildSession instance; expected session created by consumeWindowsDaemonChildSession."

private class MingwWindowsDaemonChildSession(
    val context: WindowsDaemonChildContext,
    override val strippedArguments: List<String>,
) : WindowsDaemonChildSession {
    override val mode: WindowsDaemonChildMode = when (context.role) {
        WindowsDaemonChildRole.RunChild -> WindowsDaemonChildMode.RunChild
        WindowsDaemonChildRole.EnrollChild -> WindowsDaemonChildMode.EnrollChild
    }

    override val depth: Int
        get() = context.depth

    override val managedRunLaunch: ClientAgentManagedLaunchContext? =
        if (context.role == WindowsDaemonChildRole.RunChild) {
            context.toManagedRunLaunchContext(allowClaimOfficialUnbound = false)
        } else {
            null
        }

    override val enrollTarget: DaemonLaunchTarget.Enroll? =
        if (context.role == WindowsDaemonChildRole.EnrollChild) {
            context.enrollPayload?.enrollTarget
        } else {
            null
        }

    override val enrollExpectation: KodexInstallationHandoffExpectation? =
        if (context.role == WindowsDaemonChildRole.EnrollChild) {
            context.enrollPayload?.toExpectation()
        } else {
            null
        }

    override fun close() {
        context.close()
    }
}

public actual fun consumeWindowsDaemonChildSession(arguments: List<String>): WindowsDaemonChildIntake =
    when (val intake = consumeWindowsDaemonChildContext(arguments)) {
        WindowsDaemonChildIntakeResult.NotChildMode -> WindowsDaemonChildIntake.NotChild
        is WindowsDaemonChildIntakeResult.Adopted -> WindowsDaemonChildIntake.Adopted(
            session = MingwWindowsDaemonChildSession(
                context = intake.context,
                strippedArguments = stripWindowsChildModeFlags(arguments),
            ),
        )
        is WindowsDaemonChildIntakeResult.Rejected -> WindowsDaemonChildIntake.Rejected(intake.detail)
    }

public actual suspend fun verifyWindowsEnrollChildLaunch(
    session: WindowsDaemonChildSession,
    compiledVersion: String,
    actualEnrollTarget: DaemonLaunchTarget.Enroll,
    distributionService: KodexManagedDistributionService,
    env: ((String) -> String?)?,
): String? {
    val mingwSession = session as? MingwWindowsDaemonChildSession
        ?: return UnsupportedWindowsSessionMessage
    return when (
        val verified = verifyWindowsEnrollChildStartup(
            childContext = mingwSession.context,
            compiledVersion = compiledVersion,
            actualEnrollTarget = actualEnrollTarget,
            distributionService = distributionService,
            env = env,
        )
    ) {
        is WindowsEnrollChildStartupResult.Verified -> null
        is WindowsEnrollChildStartupResult.Rejected -> verified.detail
    }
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
    val outerContext = when (outerSession) {
        null -> null
        is MingwWindowsDaemonChildSession -> outerSession.context
        else -> {
            output(UnsupportedWindowsSessionMessage, true)
            return 1
        }
    }
    val outcome = runWindowsForegroundDaemonSupervisor(
        request = WindowsForegroundRunSupervisorRequest(
            explicitInstallDir = explicitInstallDir,
            parentCompiledVersion = parentCompiledVersion,
            runArguments = runArguments,
            workingDirectory = workingDirectory,
            allowClaimOfficialUnbound = allowClaimOfficialUnbound,
            outerChildContext = outerContext,
            env = env,
            resolveRunTarget = resolveRunTarget,
            distributionService = distributionService,
            installationService = if (allowClaimOfficialUnbound) defaultKodexInstallationService() else null,
            output = output,
        ),
        bridge = Win32DaemonProcessBridge,
    )
    return finalizeSupervisorOutcome(outcome, output)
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
    val outerContext = when (outerSession) {
        null -> null
        is MingwWindowsDaemonChildSession -> outerSession.context
        else -> {
            output(UnsupportedWindowsSessionMessage, true)
            return 1
        }
    }
    val outcome = runWindowsEnrolledForegroundSupervisor(
        request = WindowsEnrolledForegroundSupervisorRequest(
            explicitInstallDir = explicitInstallDir,
            parentCompiledVersion = parentCompiledVersion,
            savedConfigPath = savedConfigPath,
            savedRunTarget = savedRunTarget,
            allowInsecureLoopback = allowInsecureLoopback,
            workingDirectory = workingDirectory,
            outerChildContext = outerContext,
            env = env,
            resolveSavedRunTarget = resolveSavedRunTarget,
            distributionService = distributionService,
            installationService = null,
            output = output,
        ),
        bridge = Win32DaemonProcessBridge,
    )
    return finalizeSupervisorOutcome(outcome, output)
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
    val outerContext = when (outerSession) {
        null -> null
        is MingwWindowsDaemonChildSession -> outerSession.context
        else -> {
            output(UnsupportedWindowsSessionMessage, true)
            return 1
        }
    }
    val outcome = runWindowsForegroundEnrollUpgradeParent(
        request = WindowsForegroundEnrollUpgradeRequest(
            explicitInstallDir = explicitInstallDir,
            parentCompiledVersion = parentCompiledVersion,
            enrollArguments = enrollArguments,
            enrollTarget = enrollTarget,
            allowInsecureLoopback = allowInsecureLoopback,
            workingDirectory = workingDirectory,
            outerChildContext = outerContext,
            env = env,
            resolveEnrollTarget = resolveEnrollTarget,
            distributionService = distributionService,
            output = output,
        ),
        bridge = Win32DaemonProcessBridge,
    )
    return finalizeSupervisorOutcome(outcome, output)
}

private fun finalizeSupervisorOutcome(
    outcome: WindowsDaemonSupervisorOutcome,
    output: (message: String, error: Boolean) -> Unit,
): Int {
    if (outcome is WindowsDaemonSupervisorOutcome.HandoffRejected && outcome.generationsRun == 0) {
        output(outcome.detail, true)
    }
    return outcome.exitCode
}
