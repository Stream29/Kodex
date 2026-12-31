@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/**
 * Stable cross-version private CLI child-mode flags for Windows same-exe foreground waiting (§3 L46).
 *
 * Never published in the user-facing command table; recognized only by the same product's `kodex.exe`
 * when entering managed foreground `daemon run` or pre-redemption `daemon enroll` child execution.
 */
internal const val WindowsDaemonChildModeFlag: String = "--windows-daemon-child-v1"
internal const val WindowsEnrollChildModeFlag: String = "--windows-enroll-child-v1"

/** Hard upper bound on nested Windows foreground waiting layers (§3 L46): max 2 (`enroll -> enroll/run-parent -> run`). */
internal const val MaxWindowsForegroundWaitDepth: Int = 2

internal const val WindowsHandoffProtocolVersionValue: String = "1"
internal const val WindowsHandoffProtocolVersionEnvVar: String = "KODEX_WIN_HANDOFF_PROTOCOL_VERSION"
internal const val WindowsHandoffRoleEnvVar: String = "KODEX_WIN_HANDOFF_ROLE"
internal const val WindowsHandoffDepthEnvVar: String = "KODEX_WIN_HANDOFF_DEPTH"
internal const val WindowsHandoffParentHandleEnvVar: String = "KODEX_WIN_HANDOFF_PARENT_HANDLE"
internal const val WindowsHandoffShutdownEventEnvVar: String = "KODEX_WIN_HANDOFF_SHUTDOWN_EVENT"
internal const val WindowsHandoffRunPayloadEnvVar: String = "KODEX_WIN_HANDOFF_RUN_PAYLOAD"
internal const val WindowsHandoffEnrollPayloadEnvVar: String = "KODEX_WIN_HANDOFF_ENROLL_PAYLOAD"

private const val WindowsHandoffRoleRunChildValue: String = "run-child"
private const val WindowsHandoffRoleEnrollChildValue: String = "enroll-child"

private const val PrivateInstallOnlyFlag: String = "--install-only-v1"
private const val DefaultWindowsWaitPollIntervalMs: Int = 200

private val AllWindowsOneShotHandoffEnvVars: List<String> = listOf(
    WindowsHandoffProtocolVersionEnvVar,
    WindowsHandoffRoleEnvVar,
    WindowsHandoffDepthEnvVar,
    WindowsHandoffParentHandleEnvVar,
    WindowsHandoffShutdownEventEnvVar,
    WindowsHandoffRunPayloadEnvVar,
    WindowsHandoffEnrollPayloadEnvVar,
)

/** Legacy launcher variables that must never pollute or re-dispatch a managed single-binary child. */
private val LegacyLauncherEnvVarsToStrip: List<String> = listOf(
    "KODEX_LAUNCHER_BIN",
    "KODEX_LAUNCHER_CORE_SHA256",
    "KODEX_LAUNCHER_ORIGIN_HASH",
    "KODEX_LAUNCHER_FORCE_UPDATE",
    "KODEX_LAUNCHER_RETRIED",
    "KODEX_LAUNCHER_RETRY_BACKEND_URL",
    "KODEX_LAUNCHER_DAEMON_AUTO_UPDATE_HANDOFF",
    "KODEX_LAUNCHER_DAEMON_TARGET",
    "KODEX_LAUNCHER_DAEMON_RETURN",
    "KODEX_LAUNCHER_FAILED_CORE_SHA256",
)

@OptIn(ExperimentalSerializationApi::class)
private val WindowsHandoffJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
    isLenient = false
    exceptionsWithDebugInfo = false
}

/** Role assigned to a Windows same-exe child started by a foreground waiting parent. */
internal enum class WindowsDaemonChildRole(val wireValue: String) {
    RunChild(WindowsHandoffRoleRunChildValue),
    EnrollChild(WindowsHandoffRoleEnrollChildValue),
}

/** Reason why a Windows foreground child must immediately begin clean daemon drain. */
internal enum class WindowsParentShutdownReason {
    ParentProcessExited,
    ParentShutdownEventSignaled,
    ParentWatchHandleFailed,
}

/** Non-secret one-shot payload carried across a single pre-redemption Windows foreground enroll upgrade. */
@Serializable
internal data class WindowsEnrollHandoffPayload(
    @SerialName("install_dir") val installDir: String? = null,
    @SerialName("enroll_target") val enrollTarget: DaemonLaunchTarget.Enroll,
    @SerialName("expected_version") val expectedVersion: String,
    @SerialName("expected_sha256") val expectedSha256: String,
    @SerialName("release_origin") val releaseOrigin: String,
    @SerialName("allow_insecure_loopback") val allowInsecureLoopback: Boolean = false,
) {
    fun toExpectation(): KodexInstallationHandoffExpectation = KodexInstallationHandoffExpectation(
        expectedVersion = expectedVersion,
        expectedSha256 = expectedSha256,
        releaseOrigin = releaseOrigin,
        allowInsecureLoopback = allowInsecureLoopback,
    )
}

/** Result of consuming one-shot Windows child-mode environment & inherited synchronization handles at process entry. */
internal sealed interface WindowsDaemonChildIntakeResult {
    /** Current process was not launched in Windows waiting-parent child mode. */
    data object NotChildMode : WindowsDaemonChildIntakeResult

    /** Validated child context; caller owns and must close [context] before process exit. */
    data class Adopted(val context: WindowsDaemonChildContext) : WindowsDaemonChildIntakeResult

    /** Child mode flag or one-shot variables were malformed, missing required handles, or exceeded wait depth. */
    data class Rejected(val detail: String) : WindowsDaemonChildIntakeResult
}

/**
 * Adopted Windows foreground child synchronization context.
 *
 * Inherited [parentSyncHandle] and [shutdownEventHandle] have already had `HANDLE_FLAG_INHERIT`
 * cleared so grandchildren spawned by the daemon (terminals, hooks, MCP/ACP) cannot inherit them.
 */
internal class WindowsDaemonChildContext internal constructor(
    val role: WindowsDaemonChildRole,
    val depth: Int,
    val runPayload: ClientAgentRunHandoffPayload?,
    val enrollPayload: WindowsEnrollHandoffPayload?,
    internal val parentSyncHandle: Long,
    internal val shutdownEventHandle: Long,
    private val bridge: WindowsDaemonProcessBridge,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val latchedReason = AtomicReference<WindowsParentShutdownReason?>(null)

    /** Converts a [WindowsDaemonChildRole.RunChild] payload directly into [ClientAgentManagedLaunchContext]. */
    fun toManagedRunLaunchContext(
        allowClaimOfficialUnbound: Boolean = false,
    ): ClientAgentManagedLaunchContext {
        require(role == WindowsDaemonChildRole.RunChild) {
            "Expected RunChild context, got $role."
        }
        val payload = requireNotNull(runPayload) {
            "Windows RunChild context is missing its validated run handoff payload."
        }
        return payload.toManagedLaunchContext(allowClaimOfficialUnbound = allowClaimOfficialUnbound)
    }

    /** Non-blocking instant check whether the waiting parent died or signaled the shutdown event. */
    fun pollParentShutdownOrExit(): WindowsParentShutdownReason? {
        latchedReason.load()?.let { return it }
        if (closed.load()) return latchedReason.load()
        val reason = when (bridge.waitParentOrShutdown(parentSyncHandle, shutdownEventHandle, timeoutMs = 0)) {
            WindowsParentWatchStepResult.Timeout -> null
            WindowsParentWatchStepResult.ParentExited -> WindowsParentShutdownReason.ParentProcessExited
            WindowsParentWatchStepResult.ShutdownEventSignaled -> WindowsParentShutdownReason.ParentShutdownEventSignaled
            is WindowsParentWatchStepResult.Failed -> WindowsParentShutdownReason.ParentWatchHandleFailed
        }
        if (reason != null) {
            latchedReason.compareAndSet(null, reason)
            latchProcessWideParentShutdownObserved()
        }
        return latchedReason.load()
    }

    fun isParentShutdownOrExited(): Boolean = pollParentShutdownOrExit() != null

    /**
     * Suspends on `Dispatchers.IO` using `WaitForMultipleObjects` until either the waiting parent
     * exits or the shutdown event is signaled. Wakes immediately on kernel signal and cancels cleanly
     * without leaking background threads or handles.
     */
    suspend fun awaitParentShutdownOrExit(
        pollIntervalMs: Int = DefaultWindowsWaitPollIntervalMs,
    ): WindowsParentShutdownReason {
        require(pollIntervalMs > 0) { "pollIntervalMs must be positive: $pollIntervalMs" }
        latchedReason.load()?.let { return it }
        return withContext(Dispatchers.IO) {
            awaitParentShutdownLoop(pollIntervalMs)
        }
    }

    private suspend fun awaitParentShutdownLoop(pollIntervalMs: Int): WindowsParentShutdownReason {
        val ctx = currentCoroutineContext()
        while (true) {
            ctx.ensureActive()
            latchedReason.load()?.let { return it }
            if (closed.load()) {
                return latchedReason.load() ?: WindowsParentShutdownReason.ParentWatchHandleFailed
            }
            when (bridge.waitParentOrShutdown(parentSyncHandle, shutdownEventHandle, pollIntervalMs)) {
                WindowsParentWatchStepResult.Timeout -> Unit
                WindowsParentWatchStepResult.ParentExited -> {
                    val reason = WindowsParentShutdownReason.ParentProcessExited
                    latchedReason.compareAndSet(null, reason)
                    latchProcessWideParentShutdownObserved()
                    return latchedReason.load() ?: reason
                }
                WindowsParentWatchStepResult.ShutdownEventSignaled -> {
                    val reason = WindowsParentShutdownReason.ParentShutdownEventSignaled
                    latchedReason.compareAndSet(null, reason)
                    latchProcessWideParentShutdownObserved()
                    return latchedReason.load() ?: reason
                }
                is WindowsParentWatchStepResult.Failed -> {
                    val reason = WindowsParentShutdownReason.ParentWatchHandleFailed
                    latchedReason.compareAndSet(null, reason)
                    latchProcessWideParentShutdownObserved()
                    return latchedReason.load() ?: reason
                }
            }
        }
    }

    /** Launches a structured coroutine that triggers [onShutdown] immediately upon parent death or shutdown event. */
    fun launchParentShutdownMonitor(
        scope: CoroutineScope,
        pollIntervalMs: Int = DefaultWindowsWaitPollIntervalMs,
        onShutdown: (WindowsParentShutdownReason) -> Unit,
    ): Job = scope.launch {
        val reason = awaitParentShutdownOrExit(pollIntervalMs = pollIntervalMs)
        onShutdown(reason)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Final non-blocking poll before releasing handles so a signal racing teardown is never lost.
        runCatching {
            when (bridge.waitParentOrShutdown(parentSyncHandle, shutdownEventHandle, timeoutMs = 0)) {
                WindowsParentWatchStepResult.ParentExited -> {
                    latchedReason.compareAndSet(null, WindowsParentShutdownReason.ParentProcessExited)
                    latchProcessWideParentShutdownObserved()
                }
                WindowsParentWatchStepResult.ShutdownEventSignaled -> {
                    latchedReason.compareAndSet(null, WindowsParentShutdownReason.ParentShutdownEventSignaled)
                    latchProcessWideParentShutdownObserved()
                }
                else -> Unit
            }
        }
        activeWindowsDaemonChildContext.compareAndSet(this, null)
        bridge.closeHandle(parentSyncHandle)
        bridge.closeHandle(shutdownEventHandle)
    }
}

private val activeWindowsDaemonChildContext: AtomicReference<WindowsDaemonChildContext?> = AtomicReference(null)
private val processWideParentShutdownLatched: AtomicInt = AtomicInt(0)

private fun latchProcessWideParentShutdownObserved() {
    processWideParentShutdownLatched.store(1)
}

/**
 * Process-wide non-blocking query for `ClientAgentPlatform.mingw.kt::isDaemonShutdownSignalRequested()`.
 *
 * Returns `true` as soon as the active adopted Windows child observes parent process exit or parent
 * shutdown event, latching the observation across finalization so exit `85` is suppressed cleanly.
 */
internal fun isWindowsDaemonParentShutdownOrExitObserved(): Boolean {
    if (processWideParentShutdownLatched.load() != 0) return true
    val active = activeWindowsDaemonChildContext.load() ?: return false
    return active.isParentShutdownOrExited()
}

/** Configuration for the Windows foreground `daemon run` waiting parent (§3 L46). */
internal data class WindowsForegroundRunSupervisorRequest(
    /** Explicit installation directory override, or `null` to resolve host layout via [distributionService]. */
    val explicitInstallDir: Path? = null,
    /** Compiled strict `X.Y.Z` version of the currently executing `kodex.exe` waiting parent. */
    val parentCompiledVersion: String,
    /** Original `daemon run ...` CLI arguments (without child-mode flag; never enroll/install-only args). */
    val runArguments: List<String>,
    /** Optional working directory override; `null` inherits the user's current terminal working directory. */
    val workingDirectory: String? = null,
    /** Permits claiming an unbound official default single binary before launching generation 1. */
    val allowClaimOfficialUnbound: Boolean = false,
    /** Outer adopted child context ONLY when a depth-1 foreground `enroll` child transitions into `run` waiting parent. */
    val outerChildContext: WindowsDaemonChildContext? = null,
    /** Optional environment reader used for layout resolution. */
    val env: ((String) -> String?)? = null,
    /** Recomputes the canonical DA30 [DaemonLaunchTarget.Run] from real config/options before every generation. */
    val resolveRunTarget: suspend () -> DaemonLaunchTarget.Run,
    val distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    val installationService: KodexInstallationService? = null,
    val output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    val pollIntervalMs: Int = DefaultWindowsWaitPollIntervalMs,
)

/** Configuration for the post-save foreground `enroll -> run` waiting parent transition (§3 L46). */
internal data class WindowsEnrolledForegroundSupervisorRequest(
    val explicitInstallDir: Path? = null,
    val parentCompiledVersion: String,
    /** Canonical absolute path of the saved `auth.yml` written by `daemon enroll`. */
    val savedConfigPath: Path,
    /** Saved non-secret DA30 run target persisted during enrollment. */
    val savedRunTarget: DaemonLaunchTarget.Run,
    val allowInsecureLoopback: Boolean = false,
    val workingDirectory: String? = null,
    /** Optional outer depth-1 `enroll-child` context so wait layers cascade and stay capped at depth <= 2. */
    val outerChildContext: WindowsDaemonChildContext? = null,
    val env: ((String) -> String?)? = null,
    /** Re-reads the saved config to verify [savedRunTarget] did not drift before any post-85 restart. */
    val resolveSavedRunTarget: suspend () -> DaemonLaunchTarget.Run,
    val distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    val installationService: KodexInstallationService? = null,
    val output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    val pollIntervalMs: Int = DefaultWindowsWaitPollIntervalMs,
)

/** Configuration for the single pre-redemption Windows foreground `enroll` upgrade waiting parent (§3 L46). */
internal data class WindowsForegroundEnrollUpgradeRequest(
    val explicitInstallDir: Path? = null,
    val parentCompiledVersion: String,
    /** Original `daemon enroll ...` arguments preserved only across this single pre-redemption handoff. */
    val enrollArguments: List<String>,
    /** Original DA30 [DaemonLaunchTarget.Enroll] validated before token redemption. */
    val enrollTarget: DaemonLaunchTarget.Enroll,
    val allowInsecureLoopback: Boolean = false,
    val workingDirectory: String? = null,
    /** Must be `null` (depth 0); passing a non-null context is rejected to enforce max 1 pre-redeem re-entry. */
    val outerChildContext: WindowsDaemonChildContext? = null,
    val env: ((String) -> String?)? = null,
    /** Re-computes the enroll target right before spawning the upgraded `enroll` child. */
    val resolveEnrollTarget: suspend () -> DaemonLaunchTarget.Enroll = { enrollTarget },
    val distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    val output: (message: String, error: Boolean) -> Unit = { _, _ -> },
    val pollIntervalMs: Int = DefaultWindowsWaitPollIntervalMs,
)

/** Outcome returned by Windows foreground waiting-parent supervisors. */
internal sealed interface WindowsDaemonSupervisorOutcome {
    val exitCode: Int

    /** Child exited normally (or parent observed shutdown and suppressed restart). */
    data class Exited(
        override val exitCode: Int,
        val generationsRun: Int,
        val shutdownObserved: Boolean = false,
    ) : WindowsDaemonSupervisorOutcome

    /** Pre-launch or post-85 re-verification rejected spawning (binding/target/receipt/depth/eligibility). */
    data class HandoffRejected(
        val detail: String,
        val generationsRun: Int = 0,
    ) : WindowsDaemonSupervisorOutcome {
        override val exitCode: Int = 1
    }

    /** `CreateProcessW` confirmed the child did not start; caller must NOT replay automatically. */
    data class SpawnFailed(
        val win32Error: Int,
        val detail: String,
        val generationsRun: Int = 0,
    ) : WindowsDaemonSupervisorOutcome {
        override val exitCode: Int = 1
    }

    /** Child was started (or launch status was uncertain), then waiting or exit-code retrieval failed; NEVER respawn. */
    data class WaitStatusUnknown(
        val win32Error: Int,
        val detail: String,
        val generationsRun: Int = 0,
    ) : WindowsDaemonSupervisorOutcome {
        override val exitCode: Int = 1
    }
}

/** Result of pre-redemption startup verification inside a depth-1 Windows `enroll-child`. */
internal sealed interface WindowsEnrollChildStartupResult {
    data class Verified(
        val canonicalLayout: KodexInstallationLayout,
        val active: KodexInstalledArtifact,
        val receipt: KodexInstallationReceipt,
    ) : WindowsEnrollChildStartupResult

    data class Rejected(val detail: String) : WindowsEnrollChildStartupResult
}

internal fun isWindowsDaemonRunChildArguments(arguments: List<String>): Boolean =
    arguments.size >= 3 &&
        arguments[0] == "daemon" &&
        arguments[1] == "run" &&
        arguments.contains(WindowsDaemonChildModeFlag)

internal fun isWindowsDaemonEnrollChildArguments(arguments: List<String>): Boolean =
    arguments.size >= 3 &&
        arguments[0] == "daemon" &&
        arguments[1] == "enroll" &&
        arguments.contains(WindowsEnrollChildModeFlag)

internal fun stripWindowsChildModeFlags(arguments: List<String>): List<String> =
    arguments.filter { it != WindowsDaemonChildModeFlag && it != WindowsEnrollChildModeFlag }

internal fun buildWindowsRunChildArguments(originalRunArguments: List<String>): List<String> {
    require(originalRunArguments.size >= 2 && originalRunArguments[0] == "daemon" && originalRunArguments[1] == "run") {
        "Windows daemon run child requires 'daemon run ...' arguments."
    }
    validateSafeWindowsArguments(originalRunArguments, forbidInstallOnly = true)
    require(WindowsEnrollChildModeFlag !in originalRunArguments) {
        "Windows daemon run child arguments must not carry $WindowsEnrollChildModeFlag."
    }
    val cleanedTail = originalRunArguments.drop(2).filter { it != WindowsDaemonChildModeFlag }
    return buildList(3 + cleanedTail.size) {
        add("daemon")
        add("run")
        add(WindowsDaemonChildModeFlag)
        addAll(cleanedTail)
    }
}

/**
 * Constructs clean `daemon run` child arguments exclusively from the saved absolute config path
 * after foreground `daemon enroll` persists `auth.yml`. Never carries enroll argv or enrollment token.
 */
internal fun buildWindowsEnrolledRunArguments(
    savedConfigPath: Path,
    allowInsecureLoopback: Boolean = false,
): List<String> {
    require(savedConfigPath.isAbsolute) {
        "Enrolled daemon configuration path must be absolute: $savedConfigPath"
    }
    val pathText = savedConfigPath.toString()
    require(pathText.isNotBlank() && pathText.none { it == '\u0000' || it == '\r' || it == '\n' }) {
        "Enrolled daemon configuration path contains invalid control characters."
    }
    return buildList(6) {
        add("daemon")
        add("run")
        add(WindowsDaemonChildModeFlag)
        add("--config")
        add(pathText)
        if (allowInsecureLoopback) {
            add("--allow-insecure-local")
        }
    }
}

internal fun buildWindowsEnrollUpgradeChildArguments(originalEnrollArguments: List<String>): List<String> {
    require(
        originalEnrollArguments.size >= 2 &&
            originalEnrollArguments[0] == "daemon" &&
            originalEnrollArguments[1] == "enroll",
    ) {
        "Windows enroll upgrade child requires 'daemon enroll ...' arguments."
    }
    validateSafeWindowsArguments(originalEnrollArguments, forbidInstallOnly = true)
    require(WindowsDaemonChildModeFlag !in originalEnrollArguments) {
        "Windows enroll child arguments must not carry $WindowsDaemonChildModeFlag."
    }
    val cleanedTail = originalEnrollArguments.drop(2).filter { it != WindowsEnrollChildModeFlag }
    return buildList(3 + cleanedTail.size) {
        add("daemon")
        add("enroll")
        add(WindowsEnrollChildModeFlag)
        addAll(cleanedTail)
    }
}

/**
 * Immediately consumes and clears ALL one-shot Windows handoff environment variables and legacy
 * launcher variables at child process entry, validates the expected child mode flag and depth
 * (`1..2`), adopts both inherited handles, and strips `HANDLE_FLAG_INHERIT` from them immediately.
 */
internal fun consumeWindowsDaemonChildContext(
    arguments: List<String>,
    bridge: WindowsDaemonProcessBridge = Win32DaemonProcessBridge,
): WindowsDaemonChildIntakeResult {
    val isRunFlag = isWindowsDaemonRunChildArguments(arguments)
    val isEnrollFlag = isWindowsDaemonEnrollChildArguments(arguments)
    if (isRunFlag && isEnrollFlag) {
        clearAllOneShotEnvVars(bridge)
        clearLegacyLauncherEnvVars(bridge)
        return WindowsDaemonChildIntakeResult.Rejected(
            "Conflicting Windows child-mode flags in argv.",
        )
    }

    val rawProtocol = takeSafeEnvVar(bridge, WindowsHandoffProtocolVersionEnvVar)
    val rawRole = takeSafeEnvVar(bridge, WindowsHandoffRoleEnvVar)
    val rawDepth = takeSafeEnvVar(bridge, WindowsHandoffDepthEnvVar)
    val rawParentHandle = takeSafeEnvVar(bridge, WindowsHandoffParentHandleEnvVar)
    val rawShutdownHandle = takeSafeEnvVar(bridge, WindowsHandoffShutdownEventEnvVar)
    val rawRunPayload = takeSafeEnvVar(bridge, WindowsHandoffRunPayloadEnvVar)
    val rawEnrollPayload = takeSafeEnvVar(bridge, WindowsHandoffEnrollPayloadEnvVar)

    // Always strip any remaining one-shot handoff env vars immediately at entry.
    clearAllOneShotEnvVars(bridge)

    val anyHandoffEnvPresent = rawProtocol != null ||
        rawRole != null ||
        rawDepth != null ||
        rawParentHandle != null ||
        rawShutdownHandle != null ||
        rawRunPayload != null ||
        rawEnrollPayload != null

    if (!isRunFlag && !isEnrollFlag) {
        return if (!anyHandoffEnvPresent) {
            WindowsDaemonChildIntakeResult.NotChildMode
        } else {
            WindowsDaemonChildIntakeResult.Rejected(
                "One-shot Windows handoff environment variables were present without a valid child-mode flag.",
            )
        }
    }

    // Managed Windows children must never inherit legacy launcher variables.
    clearLegacyLauncherEnvVars(bridge)

    if (rawProtocol != WindowsHandoffProtocolVersionValue) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Unsupported or missing Windows handoff protocol version '${rawProtocol ?: "<missing>"}'.",
        )
    }

    val expectedRole = if (isRunFlag) WindowsDaemonChildRole.RunChild else WindowsDaemonChildRole.EnrollChild
    if (rawRole != expectedRole.wireValue) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Windows child-mode role mismatch: flag expects '${expectedRole.wireValue}', env supplied '${rawRole ?: "<missing>"}'.",
        )
    }

    val depth = rawDepth?.toIntOrNull()
    if (depth == null || depth < 1 || depth > MaxWindowsForegroundWaitDepth) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Invalid Windows foreground wait depth '${rawDepth ?: "<missing>"}' (allowed 1..$MaxWindowsForegroundWaitDepth).",
        )
    }
    if (expectedRole == WindowsDaemonChildRole.EnrollChild && depth != 1) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Pre-redemption Windows enroll child is only permitted at wait depth 1 (got $depth).",
        )
    }

    val parentHandle = parsePositiveWin32Handle(rawParentHandle)
        ?: return WindowsDaemonChildIntakeResult.Rejected("Missing or invalid inherited parent sync handle.")
    val shutdownHandle = parsePositiveWin32Handle(rawShutdownHandle)
        ?: return WindowsDaemonChildIntakeResult.Rejected("Missing or invalid inherited shutdown event handle.")
    if (parentHandle == shutdownHandle) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Inherited parent sync handle and shutdown event handle must be distinct.",
        )
    }

    val runPayload: ClientAgentRunHandoffPayload?
    val enrollPayload: WindowsEnrollHandoffPayload?
    when (expectedRole) {
        WindowsDaemonChildRole.RunChild -> {
            if (rawEnrollPayload != null) {
                return WindowsDaemonChildIntakeResult.Rejected(
                    "Unexpected enroll handoff payload supplied to a Windows daemon run child.",
                )
            }
            val decoded = rawRunPayload?.let(::decodeClientAgentRunHandoffPayload)
                ?: return WindowsDaemonChildIntakeResult.Rejected(
                    "Missing or malformed ClientAgentRunHandoffPayload for Windows daemon run child.",
                )
            runPayload = decoded
            enrollPayload = null
        }
        WindowsDaemonChildRole.EnrollChild -> {
            if (rawRunPayload != null) {
                return WindowsDaemonChildIntakeResult.Rejected(
                    "Unexpected run handoff payload supplied to a Windows enroll child.",
                )
            }
            val decoded = rawEnrollPayload?.let(::decodeWindowsEnrollHandoffPayload)
                ?: return WindowsDaemonChildIntakeResult.Rejected(
                    "Missing or malformed WindowsEnrollHandoffPayload for Windows enroll child.",
                )
            runPayload = null
            enrollPayload = decoded
        }
    }

    // Adopt handles and strip HANDLE_FLAG_INHERIT immediately so grandchildren never inherit them.
    if (!bridge.adoptInheritedHandle(parentHandle)) {
        return WindowsDaemonChildIntakeResult.Rejected(
            "Failed to adopt inherited parent synchronization handle (invalid or not inheritable).",
        )
    }
    if (!bridge.adoptInheritedHandle(shutdownHandle)) {
        bridge.closeHandle(parentHandle)
        return WindowsDaemonChildIntakeResult.Rejected(
            "Failed to adopt inherited shutdown event handle (invalid or not inheritable).",
        )
    }

    val context = WindowsDaemonChildContext(
        role = expectedRole,
        depth = depth,
        runPayload = runPayload,
        enrollPayload = enrollPayload,
        parentSyncHandle = parentHandle,
        shutdownEventHandle = shutdownHandle,
        bridge = bridge,
    )
    activeWindowsDaemonChildContext.store(context)
    // Poll once immediately in case parent died or signaled shutdown during child startup.
    context.pollParentShutdownOrExit()
    return WindowsDaemonChildIntakeResult.Adopted(context)
}

/**
 * Verifies post-handoff identity inside a depth-1 Windows `enroll-child` BEFORE redeeming any
 * enrollment token (§2–§3). Rejects immediately if parent died/signaled shutdown, target drifted,
 * or startup image verification fails.
 */
internal suspend fun verifyWindowsEnrollChildStartup(
    childContext: WindowsDaemonChildContext,
    compiledVersion: String,
    actualEnrollTarget: DaemonLaunchTarget.Enroll,
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    env: ((String) -> String?)? = null,
): WindowsEnrollChildStartupResult {
    if (childContext.role != WindowsDaemonChildRole.EnrollChild || childContext.depth != 1) {
        return WindowsEnrollChildStartupResult.Rejected(
            "Windows enroll startup verification requires a depth-1 EnrollChild context.",
        )
    }
    childContext.pollParentShutdownOrExit()?.let { reason ->
        return WindowsEnrollChildStartupResult.Rejected(
            "Waiting parent already exited or requested shutdown before enrollment ($reason).",
        )
    }
    val payload = childContext.enrollPayload
        ?: return WindowsEnrollChildStartupResult.Rejected("Missing Windows enroll handoff payload.")
    if (payload.enrollTarget != actualEnrollTarget) {
        return WindowsEnrollChildStartupResult.Rejected(
            "Enrollment target changed across Windows handoff: expected ${payload.enrollTarget.httpBaseUrl}, got ${actualEnrollTarget.httpBaseUrl}.",
        )
    }
    val explicitDir = payload.installDir?.takeIf(String::isNotBlank)?.let(::Path)
    val layout = distributionService.resolveLayout(
        explicitInstallDir = explicitDir,
        targetPlatform = null,
        env = env,
    ) ?: return WindowsEnrollChildStartupResult.Rejected(
        "Unable to resolve managed Kodex installation layout for Windows enroll child.",
    )
    val expectation = payload.toExpectation()
    return when (val verification = distributionService.verifyHandoffLaunch(layout, expectation, compiledVersion)) {
        is KodexHandoffVerification.ExactMatch -> {
            val binding = verification.receipt.binding()
            if (!binding.matchesReleaseOrigin(actualEnrollTarget.httpBaseUrl)) {
                WindowsEnrollChildStartupResult.Rejected(
                    "Enrollment target ${actualEnrollTarget.httpBaseUrl} does not match bound release origin ${binding.releaseOrigin}.",
                )
            } else {
                val snapshot = distributionService.inspectStatus(layout, compiledVersion)
                if (snapshot.eligibility !is KodexInstallationEligibility.Ready) {
                    WindowsEnrollChildStartupResult.Rejected(
                        "Installation directory is not ready after enroll handoff (${snapshot.eligibility}).",
                    )
                } else {
                    WindowsEnrollChildStartupResult.Verified(
                        canonicalLayout = snapshot.layout,
                        active = verification.active,
                        receipt = verification.receipt,
                    )
                }
            }
        }
        is KodexHandoffVerification.AcceptedNewerVersion -> {
            val binding = verification.receipt.binding()
            if (!binding.matchesReleaseOrigin(actualEnrollTarget.httpBaseUrl)) {
                WindowsEnrollChildStartupResult.Rejected(
                    "Enrollment target ${actualEnrollTarget.httpBaseUrl} does not match bound release origin ${binding.releaseOrigin}.",
                )
            } else {
                val snapshot = distributionService.inspectStatus(layout, compiledVersion)
                if (snapshot.eligibility !is KodexInstallationEligibility.Ready) {
                    WindowsEnrollChildStartupResult.Rejected(
                        "Installation directory is not ready after enroll handoff (${snapshot.eligibility}).",
                    )
                } else {
                    WindowsEnrollChildStartupResult.Verified(
                        canonicalLayout = snapshot.layout,
                        active = verification.active,
                        receipt = verification.receipt,
                    )
                }
            }
        }
        is KodexHandoffVerification.SupersededByNewerInstalled -> {
            // §3: pre-redemption enroll upgrade is allowed at most once; never loop or redeem stale binary.
            WindowsEnrollChildStartupResult.Rejected(
                "Installed entry advanced to ${verification.installed.version} during enroll handoff; refusing duplicate re-entry or stale redemption.",
            )
        }
        is KodexHandoffVerification.Rejected -> {
            WindowsEnrollChildStartupResult.Rejected(
                "Enroll child startup verification failed (${verification.reason}): ${verification.detail}",
            )
        }
    }
}

/**
 * Runs the Windows foreground `daemon run` waiting parent loop (§3 L46).
 *
 * - Initial `run` process acts strictly as the waiting parent (never runs the daemon WebSocket loop).
 * - Spawns the real `run` child in stable cross-version child mode with explicit deduplicated handle
 *   whitelist (`parentSyncHandle`, `shutdownEventHandle`, valid/NUL stdio) and untouched host Job.
 * - Only when the child exits with `85` ([DaemonAutoUpdateRestartExitCode]) and no shutdown/parent-death
 *   was observed does it re-verify the original DA30 [DaemonLaunchTarget.Run] and installation receipt,
 *   comparing strictly against THIS generation child's version (never fixed to the initial parent version).
 * - Spawn failure, unknown wait/exit status, or handoff verification failure NEVER spawns a second child.
 */
internal suspend fun runWindowsForegroundDaemonSupervisor(
    request: WindowsForegroundRunSupervisorRequest,
    bridge: WindowsDaemonProcessBridge = Win32DaemonProcessBridge,
): WindowsDaemonSupervisorOutcome {
    val outerContext = request.outerChildContext
    val parentDepth = outerContext?.depth ?: 0
    val childDepth = parentDepth + 1
    if (childDepth > MaxWindowsForegroundWaitDepth) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Refusing to spawn Windows daemon child at depth $childDepth (maximum waiting layers is $MaxWindowsForegroundWaitDepth).",
        )
    }
    if (outerContext != null && outerContext.role != WindowsDaemonChildRole.EnrollChild) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Nested Windows foreground run supervisor may only descend from a depth-1 EnrollChild (got ${outerContext.role}).",
        )
    }
    if (request.pollIntervalMs <= 0) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "pollIntervalMs must be positive: ${request.pollIntervalMs}",
        )
    }

    val childArguments = try {
        buildWindowsRunChildArguments(request.runArguments)
    } catch (failure: IllegalArgumentException) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = failure.message ?: "Invalid Windows daemon run child arguments.",
        )
    }

    val parentCompiledSemVer = KodexSemVer.parseOrNull(request.parentCompiledVersion)
        ?: return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Waiting parent compiled version must be strict X.Y.Z, got '${request.parentCompiledVersion}'.",
        )

    currentCoroutineContext().ensureActive()
    val originalTarget = try {
        request.resolveRunTarget()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Failed to resolve initial daemon run target: ${failure.message ?: failure::class.simpleName}",
        )
    }

    val initialLayout = request.distributionService.resolveLayout(
        explicitInstallDir = request.explicitInstallDir,
        targetPlatform = null,
        env = request.env,
    ) ?: return WindowsDaemonSupervisorOutcome.HandoffRejected(
        detail = "Unable to resolve a supported Windows single-binary installation layout.",
    )

    val initialSelected = when (
        val selection = selectInitialRunGeneration(
            layout = initialLayout,
            parentCompiledVersion = request.parentCompiledVersion,
            parentCompiledSemVer = parentCompiledSemVer,
            originalTarget = originalTarget,
            allowClaimOfficialUnbound = request.allowClaimOfficialUnbound,
            distributionService = request.distributionService,
            installationService = request.installationService,
        )
    ) {
        is WindowsGenerationSelection.Ready -> selection
        is WindowsGenerationSelection.Rejected -> {
            return WindowsDaemonSupervisorOutcome.HandoffRejected(detail = selection.detail)
        }
    }

    return withParentShutdownSession(bridge) { localShutdownEvent ->
        runWindowsForegroundDaemonLoop(
            request = request,
            bridge = bridge,
            childArguments = childArguments,
            childDepth = childDepth,
            originalTarget = originalTarget,
            initialSelected = initialSelected,
            localShutdownEvent = localShutdownEvent,
        )
    }
}

private suspend fun runWindowsForegroundDaemonLoop(
    request: WindowsForegroundRunSupervisorRequest,
    bridge: WindowsDaemonProcessBridge,
    childArguments: List<String>,
    childDepth: Int,
    originalTarget: DaemonLaunchTarget.Run,
    initialSelected: WindowsGenerationSelection.Ready,
    localShutdownEvent: Long,
): WindowsDaemonSupervisorOutcome {
    val outerContext = request.outerChildContext
    var canonicalLayout = initialSelected.canonicalLayout
    val expectedBinding = initialSelected.binding
    var currentChildVersion = initialSelected.active.version
    var currentChildSemVer = initialSelected.activeSemVer
    var currentExpectation = initialSelected.expectation
    var generationsRun = 0
    var watchOuterParent = outerContext != null
    var watchOuterShutdown = outerContext != null
    var shutdownObserved = false

    while (true) {
        currentCoroutineContext().ensureActive()
        if (shutdownObserved || isParentOrOuterShutdownSignaled(bridge, localShutdownEvent, outerContext)) {
            shutdownObserved = true
            runCatching { bridge.signalEvent(localShutdownEvent) }
            return WindowsDaemonSupervisorOutcome.Exited(
                exitCode = 0,
                generationsRun = generationsRun,
                shutdownObserved = true,
            )
        }

        val wirePayload = ClientAgentRunHandoffPayload(
            installDir = canonicalLayout.installDir.toString(),
            runTarget = originalTarget,
            expectedVersion = currentExpectation.expectedVersion,
            expectedSha256 = currentExpectation.expectedSha256,
            releaseOrigin = currentExpectation.releaseOrigin,
            allowInsecureLoopback = currentExpectation.allowInsecureLoopback,
        )
        val envOverrides = buildRunChildEnvironmentOverrides(
            childDepth = childDepth,
            wirePayload = wirePayload,
        )

        val spawnResult = bridge.spawnForegroundChild(
            executablePath = canonicalLayout.entryPath.toString(),
            arguments = childArguments,
            workingDirectory = request.workingDirectory,
            environmentOverrides = envOverrides,
            parentShutdownEventHandle = localShutdownEvent,
            parentHandleEnvName = WindowsHandoffParentHandleEnvVar,
            shutdownEventEnvName = WindowsHandoffShutdownEventEnvVar,
        )

        val started = when (spawnResult) {
            is WindowsChildSpawnResult.Started -> spawnResult
            is WindowsChildSpawnResult.SpawnFailed -> {
                request.output(
                    "Failed to start Kodex daemon child (${canonicalLayout.entryPath}): ${spawnResult.detail}",
                    true,
                )
                return WindowsDaemonSupervisorOutcome.SpawnFailed(
                    win32Error = spawnResult.win32Error,
                    detail = spawnResult.detail,
                    generationsRun = generationsRun,
                )
            }
            is WindowsChildSpawnResult.OutcomeUnknown -> {
                request.output(
                    "Kodex daemon child launch status is unknown; refusing automatic retry: ${spawnResult.detail}",
                    true,
                )
                return WindowsDaemonSupervisorOutcome.WaitStatusUnknown(
                    win32Error = spawnResult.win32Error,
                    detail = spawnResult.detail,
                    generationsRun = generationsRun,
                )
            }
        }

        generationsRun += 1
        val waitResult = waitForStartedChildCancellable(
            bridge = bridge,
            childProcessHandle = started.processHandle,
            localShutdownEventHandle = localShutdownEvent,
            outerContext = outerContext,
            watchOuterParent = watchOuterParent,
            watchOuterShutdown = watchOuterShutdown,
            pollIntervalMs = request.pollIntervalMs,
        )
        watchOuterParent = waitResult.watchOuterParentRemaining
        watchOuterShutdown = waitResult.watchOuterShutdownRemaining
        if (waitResult.shutdownObserved) {
            shutdownObserved = true
        }

        when (val waitOutcome = waitResult.outcome) {
            is WindowsChildWaitTerminal.WaitFailed -> {
                request.output(
                    "Kodex daemon child was started, but waiting for its exit status failed; refusing restart: ${waitOutcome.detail}",
                    true,
                )
                return WindowsDaemonSupervisorOutcome.WaitStatusUnknown(
                    win32Error = waitOutcome.win32Error,
                    detail = waitOutcome.detail,
                    generationsRun = generationsRun,
                )
            }
            is WindowsChildWaitTerminal.Exited -> {
                val childExitCode = waitOutcome.exitCode
                if (shutdownObserved || isParentOrOuterShutdownSignaled(bridge, localShutdownEvent, outerContext)) {
                    val effectiveExit = if (childExitCode == DaemonAutoUpdateRestartExitCode) 0 else childExitCode
                    return WindowsDaemonSupervisorOutcome.Exited(
                        exitCode = effectiveExit,
                        generationsRun = generationsRun,
                        shutdownObserved = true,
                    )
                }
                if (childExitCode != DaemonAutoUpdateRestartExitCode) {
                    return WindowsDaemonSupervisorOutcome.Exited(
                        exitCode = childExitCode,
                        generationsRun = generationsRun,
                        shutdownObserved = false,
                    )
                }

                // Child exited 85 cleanly after auto-update drain: re-verify DA30 target & receipt
                // strictly against THIS generation child's version (never fixed to initial parent version).
                currentCoroutineContext().ensureActive()
                val recomputedTarget = try {
                    request.resolveRunTarget()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val detail = "Failed to re-verify daemon run target after auto-update exit 85: " +
                        (failure.message ?: failure::class.simpleName)
                    request.output(detail, true)
                    return WindowsDaemonSupervisorOutcome.HandoffRejected(
                        detail = detail,
                        generationsRun = generationsRun,
                    )
                }
                if (recomputedTarget != originalTarget) {
                    val detail = "Daemon target changed before auto-update restart: expected " +
                        "${originalTarget.environmentId} at ${originalTarget.httpBaseUrl}, resolved " +
                        "${recomputedTarget.environmentId} at ${recomputedTarget.httpBaseUrl}; refusing restart."
                    request.output(detail, true)
                    return WindowsDaemonSupervisorOutcome.HandoffRejected(
                        detail = detail,
                        generationsRun = generationsRun,
                    )
                }

                val nextSelection = selectNextRunGenerationAfterExit85(
                    layout = canonicalLayout,
                    parentCompiledVersion = request.parentCompiledVersion,
                    previousChildVersion = currentChildVersion,
                    previousChildSemVer = currentChildSemVer,
                    expectedBinding = expectedBinding,
                    originalTarget = originalTarget,
                    distributionService = request.distributionService,
                )
                when (nextSelection) {
                    is WindowsGenerationSelection.Ready -> {
                        canonicalLayout = nextSelection.canonicalLayout
                        currentChildVersion = nextSelection.active.version
                        currentChildSemVer = nextSelection.activeSemVer
                        currentExpectation = nextSelection.expectation
                        request.output(
                            "kodex daemon [${originalTarget.environmentId}]: restarting on verified " +
                                "$currentChildVersion (${currentExpectation.expectedSha256}).",
                            true,
                        )
                    }
                    is WindowsGenerationSelection.Rejected -> {
                        request.output(nextSelection.detail, true)
                        return WindowsDaemonSupervisorOutcome.HandoffRejected(
                            detail = nextSelection.detail,
                            generationsRun = generationsRun,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Transitions a foreground `daemon enroll` process directly into the Windows `daemon run` waiting
 * parent after enrollment saves `auth.yml` (§3 L46).
 *
 * Uses ONLY the saved absolute config path and saved DA30 [DaemonLaunchTarget.Run], never forwarding
 * enrollment arguments or the single-use enrollment token. Cascades outer parent-death and shutdown
 * events when invoked from a depth-1 pre-redemption `enroll` child (capped at depth 2).
 */
internal suspend fun runWindowsEnrolledForegroundSupervisor(
    request: WindowsEnrolledForegroundSupervisorRequest,
    bridge: WindowsDaemonProcessBridge = Win32DaemonProcessBridge,
): WindowsDaemonSupervisorOutcome {
    val runArguments = try {
        buildWindowsEnrolledRunArguments(
            savedConfigPath = request.savedConfigPath,
            allowInsecureLoopback = request.allowInsecureLoopback,
        )
    } catch (failure: IllegalArgumentException) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = failure.message ?: "Invalid saved configuration path for enrolled Windows daemon.",
        )
    }

    return runWindowsForegroundDaemonSupervisor(
        request = WindowsForegroundRunSupervisorRequest(
            explicitInstallDir = request.explicitInstallDir,
            parentCompiledVersion = request.parentCompiledVersion,
            runArguments = runArguments,
            workingDirectory = request.workingDirectory,
            allowClaimOfficialUnbound = false,
            outerChildContext = request.outerChildContext,
            env = request.env,
            resolveRunTarget = {
                val resolved = request.resolveSavedRunTarget()
                check(resolved == request.savedRunTarget) {
                    "Saved enrollment daemon target changed (expected ${request.savedRunTarget.environmentId} " +
                        "at ${request.savedRunTarget.httpBaseUrl}, got ${resolved.environmentId} at ${resolved.httpBaseUrl})."
                }
                resolved
            },
            distributionService = request.distributionService,
            installationService = request.installationService,
            output = request.output,
            pollIntervalMs = request.pollIntervalMs,
        ),
        bridge = bridge,
    )
}

/**
 * Runs the single outer pre-redemption waiting parent for Windows foreground `daemon enroll` when
 * a verified strictly newer `kodex.exe` is installed before redeeming the enrollment token (§3 L46).
 *
 * - Permitted ONLY at depth 0 (`outerChildContext == null`); spawns depth-1 `enroll-child` ONCE.
 * - Re-verifies target, installation receipt, binding, and strictly newer version before spawning.
 * - Propagates parent death and shutdown event; NEVER retries on spawn failure, unknown wait status,
 *   or non-zero child exit.
 */
internal suspend fun runWindowsForegroundEnrollUpgradeParent(
    request: WindowsForegroundEnrollUpgradeRequest,
    bridge: WindowsDaemonProcessBridge = Win32DaemonProcessBridge,
): WindowsDaemonSupervisorOutcome {
    if (request.outerChildContext != null) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Pre-redemption Windows enroll upgrade re-entry is permitted at most once (already at depth ${request.outerChildContext.depth}).",
        )
    }
    if (request.pollIntervalMs <= 0) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "pollIntervalMs must be positive: ${request.pollIntervalMs}",
        )
    }
    val childArguments = try {
        buildWindowsEnrollUpgradeChildArguments(request.enrollArguments)
    } catch (failure: IllegalArgumentException) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = failure.message ?: "Invalid Windows enroll upgrade child arguments.",
        )
    }
    val parentCompiledSemVer = KodexSemVer.parseOrNull(request.parentCompiledVersion)
        ?: return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Waiting parent compiled version must be strict X.Y.Z, got '${request.parentCompiledVersion}'.",
        )

    currentCoroutineContext().ensureActive()
    val verifiedTarget = try {
        request.resolveEnrollTarget()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Failed to verify enrollment target before Windows pre-redemption handoff: " +
                (failure.message ?: failure::class.simpleName),
        )
    }
    if (verifiedTarget != request.enrollTarget) {
        return WindowsDaemonSupervisorOutcome.HandoffRejected(
            detail = "Enrollment target changed before pre-redemption handoff: expected ${request.enrollTarget.httpBaseUrl}, got ${verifiedTarget.httpBaseUrl}.",
        )
    }

    val layout = request.distributionService.resolveLayout(
        explicitInstallDir = request.explicitInstallDir,
        targetPlatform = null,
        env = request.env,
    ) ?: return WindowsDaemonSupervisorOutcome.HandoffRejected(
        detail = "Unable to resolve managed Windows installation layout before enroll upgrade handoff.",
    )

    val selection = selectNewerEnrollUpgradeArtifact(
        layout = layout,
        parentCompiledVersion = request.parentCompiledVersion,
        parentCompiledSemVer = parentCompiledSemVer,
        enrollTarget = verifiedTarget,
        allowInsecureLoopback = request.allowInsecureLoopback,
        distributionService = request.distributionService,
    )
    val ready = when (selection) {
        is WindowsGenerationSelection.Ready -> selection
        is WindowsGenerationSelection.Rejected -> {
            return WindowsDaemonSupervisorOutcome.HandoffRejected(detail = selection.detail)
        }
    }

    return withParentShutdownSession(bridge) { localShutdownEvent ->
        currentCoroutineContext().ensureActive()
        if (isParentOrOuterShutdownSignaled(bridge, localShutdownEvent, outerContext = null)) {
            return@withParentShutdownSession WindowsDaemonSupervisorOutcome.Exited(
                exitCode = 0,
                generationsRun = 0,
                shutdownObserved = true,
            )
        }

        val payload = WindowsEnrollHandoffPayload(
            installDir = ready.canonicalLayout.installDir.toString(),
            enrollTarget = verifiedTarget,
            expectedVersion = ready.expectation.expectedVersion,
            expectedSha256 = ready.expectation.expectedSha256,
            releaseOrigin = ready.expectation.releaseOrigin,
            allowInsecureLoopback = ready.expectation.allowInsecureLoopback,
        )
        val envOverrides = buildEnrollChildEnvironmentOverrides(payload)

        val spawnResult = bridge.spawnForegroundChild(
            executablePath = ready.canonicalLayout.entryPath.toString(),
            arguments = childArguments,
            workingDirectory = request.workingDirectory,
            environmentOverrides = envOverrides,
            parentShutdownEventHandle = localShutdownEvent,
            parentHandleEnvName = WindowsHandoffParentHandleEnvVar,
            shutdownEventEnvName = WindowsHandoffShutdownEventEnvVar,
        )
        val started = when (spawnResult) {
            is WindowsChildSpawnResult.Started -> spawnResult
            is WindowsChildSpawnResult.SpawnFailed -> {
                request.output(
                    "Failed to launch upgraded Kodex executable for enrollment; token was not redeemed: ${spawnResult.detail}",
                    true,
                )
                return@withParentShutdownSession WindowsDaemonSupervisorOutcome.SpawnFailed(
                    win32Error = spawnResult.win32Error,
                    detail = spawnResult.detail,
                    generationsRun = 0,
                )
            }
            is WindowsChildSpawnResult.OutcomeUnknown -> {
                request.output(
                    "Upgraded Kodex enrollment child launch status is unknown; refusing second launch: ${spawnResult.detail}",
                    true,
                )
                return@withParentShutdownSession WindowsDaemonSupervisorOutcome.WaitStatusUnknown(
                    win32Error = spawnResult.win32Error,
                    detail = spawnResult.detail,
                    generationsRun = 0,
                )
            }
        }

        val waitResult = waitForStartedChildCancellable(
            bridge = bridge,
            childProcessHandle = started.processHandle,
            localShutdownEventHandle = localShutdownEvent,
            outerContext = null,
            watchOuterParent = false,
            watchOuterShutdown = false,
            pollIntervalMs = request.pollIntervalMs,
        )
        when (val terminal = waitResult.outcome) {
            is WindowsChildWaitTerminal.WaitFailed -> {
                request.output(
                    "Upgraded Kodex enrollment child started, but its exit status is unknown; do not retry enrollment automatically: ${terminal.detail}",
                    true,
                )
                WindowsDaemonSupervisorOutcome.WaitStatusUnknown(
                    win32Error = terminal.win32Error,
                    detail = terminal.detail,
                    generationsRun = 1,
                )
            }
            is WindowsChildWaitTerminal.Exited -> WindowsDaemonSupervisorOutcome.Exited(
                exitCode = terminal.exitCode,
                generationsRun = 1,
                shutdownObserved = waitResult.shutdownObserved,
            )
        }
    }
}

private sealed interface WindowsGenerationSelection {
    data class Ready(
        val canonicalLayout: KodexInstallationLayout,
        val binding: KodexInstallationBinding,
        val active: KodexInstalledArtifact,
        val activeSemVer: KodexSemVer,
        val expectation: KodexInstallationHandoffExpectation,
    ) : WindowsGenerationSelection

    data class Rejected(val detail: String) : WindowsGenerationSelection
}

private suspend fun selectInitialRunGeneration(
    layout: KodexInstallationLayout,
    parentCompiledVersion: String,
    parentCompiledSemVer: KodexSemVer,
    originalTarget: DaemonLaunchTarget.Run,
    allowClaimOfficialUnbound: Boolean,
    distributionService: KodexManagedDistributionService,
    installationService: KodexInstallationService?,
): WindowsGenerationSelection {
    val reconciled = when (val initial = distributionService.reconcile(layout)) {
        is KodexReconcileOutcome.UnboundEntry -> {
            if (!allowClaimOfficialUnbound || installationService == null) {
                return WindowsGenerationSelection.Rejected(
                    "Managed Windows daemon entry is unbound without a receipt; trusted reinstallation is required.",
                )
            }
            if (originalTarget.httpBaseUrl != OfficialKodexBackendOrigin) {
                return WindowsGenerationSelection.Rejected(
                    "Unbound single binary can only be claimed against the official origin $OfficialKodexBackendOrigin.",
                )
            }
            val manifestCheck = distributionService.checkManifest(
                binding = KodexInstallationBinding.official(),
                ifNoneMatch = null,
                bypassCache = true,
            )
            val officialManifest = (manifestCheck as? KodexManagedManifestCheckResult.Available)?.manifest
                ?: return WindowsGenerationSelection.Rejected(
                    "Cannot claim unbound official binary before launch: manifest verification failed ($manifestCheck).",
                )
            val officialTarget = officialManifest.targets[layout.targetPlatform]
                ?: return WindowsGenerationSelection.Rejected(
                    "Official manifest is missing target '${layout.targetPlatform}'.",
                )
            when (
                val claim = installationService.claimOfficialUnboundEntry(
                    layout = layout,
                    manifest = officialManifest,
                    target = officialTarget,
                    compiledVersion = parentCompiledVersion,
                )
            ) {
                is KodexClaimOutcome.Claimed,
                is KodexClaimOutcome.AlreadyBound,
                -> distributionService.reconcile(layout)

                is KodexClaimOutcome.Ineligible -> {
                    return WindowsGenerationSelection.Rejected(
                        "Managed Windows installation ineligible (${claim.reason}): ${claim.detail}",
                    )
                }
                is KodexClaimOutcome.ReinstallRequired -> {
                    return WindowsGenerationSelection.Rejected(
                        "Unbound official binary cannot be claimed (${claim.reason}): ${claim.detail}",
                    )
                }
                is KodexClaimOutcome.Failed -> {
                    return WindowsGenerationSelection.Rejected(
                        "Failed to claim unbound official binary (${claim.reason}): ${claim.detail}",
                    )
                }
            }
        }
        else -> initial
    }

    val (receipt, liveEntry) = extractReconciledReceiptAndEntry(reconciled)
        ?: return WindowsGenerationSelection.Rejected(describeRejectedReconcile(reconciled))

    val active = receipt.active
        ?: return WindowsGenerationSelection.Rejected("Committed installation receipt is missing active artifact.")
    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return WindowsGenerationSelection.Rejected("Committed installation receipt has invalid version '${active.version}'.")

    val binding = receipt.binding()
    if (!binding.matchesReleaseOrigin(originalTarget.httpBaseUrl)) {
        return WindowsGenerationSelection.Rejected(
            "Daemon target ${originalTarget.httpBaseUrl} does not match installation release origin ${binding.releaseOrigin}.",
        )
    }
    if (!entryMatchesArtifact(liveEntry, active)) {
        return WindowsGenerationSelection.Rejected(
            "Installed formal entry does not match verified receipt metadata.",
        )
    }

    val snapshot = distributionService.inspectStatus(layout, parentCompiledVersion)
    val snapshotReceipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
    val snapshotEntry = snapshot.entry as? KodexRegularFileInspection.Regular
    if (snapshot.eligibility !is KodexInstallationEligibility.Ready ||
        snapshot.requiresRescue ||
        snapshot.requiresReconciliation ||
        snapshotReceipt == null ||
        snapshotReceipt.phase != KodexTransactionPhase.Committed ||
        snapshotReceipt.active != active ||
        snapshotEntry == null ||
        !entryMatchesArtifact(snapshotEntry, active)
    ) {
        return WindowsGenerationSelection.Rejected(
            "Managed Windows installation is not ready or changed concurrently before child launch (${snapshot.eligibility}).",
        )
    }
    if (activeSemVer < parentCompiledSemVer) {
        return WindowsGenerationSelection.Rejected(
            "Waiting parent version $parentCompiledVersion is ahead of installed receipt version ${active.version}; refusing start.",
        )
    }
    if (activeSemVer == parentCompiledSemVer &&
        !runningMatchesInstalledArtifact(snapshot.running, active, snapshotEntry)
    ) {
        return WindowsGenerationSelection.Rejected(
            "Running waiting-parent image does not match verified installed entry ${snapshot.layout.entryPath}.",
        )
    }

    return WindowsGenerationSelection.Ready(
        canonicalLayout = snapshot.layout,
        binding = binding,
        active = active,
        activeSemVer = activeSemVer,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
    )
}

private suspend fun selectNextRunGenerationAfterExit85(
    layout: KodexInstallationLayout,
    parentCompiledVersion: String,
    previousChildVersion: String,
    previousChildSemVer: KodexSemVer,
    expectedBinding: KodexInstallationBinding,
    originalTarget: DaemonLaunchTarget.Run,
    distributionService: KodexManagedDistributionService,
): WindowsGenerationSelection {
    val reconciled = distributionService.reconcile(layout)
    val (receipt, liveEntry) = extractReconciledReceiptAndEntry(reconciled)
        ?: return WindowsGenerationSelection.Rejected(
            "Post-85 installation reconciliation failed: ${describeRejectedReconcile(reconciled)}",
        )
    val active = receipt.active
        ?: return WindowsGenerationSelection.Rejected("Post-85 committed receipt is missing active artifact.")
    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return WindowsGenerationSelection.Rejected("Post-85 committed receipt has invalid version '${active.version}'.")

    val binding = receipt.binding()
    if (binding != expectedBinding || !binding.matchesReleaseOrigin(originalTarget.httpBaseUrl)) {
        return WindowsGenerationSelection.Rejected(
            "Post-85 installation binding mismatch: expected ${expectedBinding.releaseOrigin}, found ${binding.releaseOrigin}.",
        )
    }
    if (!entryMatchesArtifact(liveEntry, active)) {
        return WindowsGenerationSelection.Rejected(
            "Post-85 formal entry does not match verified receipt metadata; refusing restart.",
        )
    }

    // Critical §3 L46 invariant: compare strictly against THIS generation child's version, not the initial parent.
    if (activeSemVer <= previousChildSemVer) {
        return WindowsGenerationSelection.Rejected(
            "Child exited 85 for auto-update, but verified installed version ${active.version} is not strictly newer " +
                "than exited child version $previousChildVersion; refusing restart.",
        )
    }

    val snapshot = distributionService.inspectStatus(layout, parentCompiledVersion)
    val snapshotReceipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
    val snapshotEntry = snapshot.entry as? KodexRegularFileInspection.Regular
    if (snapshot.eligibility !is KodexInstallationEligibility.Ready ||
        snapshot.requiresRescue ||
        snapshot.requiresReconciliation ||
        snapshotReceipt == null ||
        snapshotReceipt.phase != KodexTransactionPhase.Committed ||
        snapshotReceipt.active != active ||
        snapshotEntry == null ||
        !entryMatchesArtifact(snapshotEntry, active)
    ) {
        return WindowsGenerationSelection.Rejected(
            "Installation directory is not ready or changed concurrently after auto-update exit 85 (${snapshot.eligibility}).",
        )
    }

    return WindowsGenerationSelection.Ready(
        canonicalLayout = snapshot.layout,
        binding = binding,
        active = active,
        activeSemVer = activeSemVer,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
    )
}

private suspend fun selectNewerEnrollUpgradeArtifact(
    layout: KodexInstallationLayout,
    parentCompiledVersion: String,
    parentCompiledSemVer: KodexSemVer,
    enrollTarget: DaemonLaunchTarget.Enroll,
    allowInsecureLoopback: Boolean,
    distributionService: KodexManagedDistributionService,
): WindowsGenerationSelection {
    val reconciled = distributionService.reconcile(layout)
    val (receipt, liveEntry) = extractReconciledReceiptAndEntry(reconciled)
        ?: return WindowsGenerationSelection.Rejected(
            "Installation reconciliation failed before enroll upgrade handoff: ${describeRejectedReconcile(reconciled)}",
        )
    val active = receipt.active
        ?: return WindowsGenerationSelection.Rejected("Committed receipt is missing active artifact for enroll handoff.")
    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return WindowsGenerationSelection.Rejected("Committed receipt has invalid version '${active.version}'.")

    val binding = receipt.binding()
    if (!binding.matchesReleaseOrigin(enrollTarget.httpBaseUrl) ||
        binding.allowInsecureLoopback != allowInsecureLoopback
    ) {
        return WindowsGenerationSelection.Rejected(
            "Enrollment target ${enrollTarget.httpBaseUrl} does not match bound installation release origin ${binding.releaseOrigin}.",
        )
    }
    if (!entryMatchesArtifact(liveEntry, active)) {
        return WindowsGenerationSelection.Rejected(
            "Installed formal entry does not match verified receipt metadata before enroll handoff.",
        )
    }
    if (activeSemVer <= parentCompiledSemVer) {
        return WindowsGenerationSelection.Rejected(
            "Pre-redemption enroll upgrade handoff requires a strictly newer installed version than $parentCompiledVersion (found ${active.version}).",
        )
    }

    val snapshot = distributionService.inspectStatus(layout, parentCompiledVersion)
    val snapshotReceipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
    val snapshotEntry = snapshot.entry as? KodexRegularFileInspection.Regular
    if (snapshot.eligibility !is KodexInstallationEligibility.Ready ||
        snapshot.requiresRescue ||
        snapshot.requiresReconciliation ||
        snapshotReceipt == null ||
        snapshotReceipt.phase != KodexTransactionPhase.Committed ||
        snapshotReceipt.active != active ||
        snapshotEntry == null ||
        !entryMatchesArtifact(snapshotEntry, active)
    ) {
        return WindowsGenerationSelection.Rejected(
            "Installation directory is not ready or changed concurrently for pre-redemption enroll handoff (${snapshot.eligibility}).",
        )
    }

    return WindowsGenerationSelection.Ready(
        canonicalLayout = snapshot.layout,
        binding = binding,
        active = active,
        activeSemVer = activeSemVer,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
    )
}

private fun extractReconciledReceiptAndEntry(
    reconciled: KodexReconcileOutcome,
): Pair<KodexInstallationReceipt, KodexRegularFileInspection.Regular>? = when (reconciled) {
    is KodexReconcileOutcome.Healthy -> reconciled.receipt to reconciled.entry
    is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt to reconciled.entry
    is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
    else -> null
}

private fun describeRejectedReconcile(reconciled: KodexReconcileOutcome): String = when (reconciled) {
    is KodexReconcileOutcome.Ineligible ->
        "Managed Windows installation ineligible (${reconciled.reason}): ${reconciled.detail}"
    is KodexReconcileOutcome.RescueRequired ->
        "Managed Windows installation requires independent rescue (${reconciled.reason}): ${reconciled.detail}"
    KodexReconcileOutcome.Uninstalled,
    is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
    is KodexReconcileOutcome.UnboundEntry,
    -> "Managed Windows installation requires a verified bound installation receipt."
    is KodexReconcileOutcome.Healthy,
    is KodexReconcileOutcome.RecoveredCommitted,
    is KodexReconcileOutcome.RecoveredRolledBack,
    -> "Installation receipt unexpectedly missing active artifact."
}

private sealed interface WindowsChildWaitTerminal {
    data class Exited(val exitCode: Int) : WindowsChildWaitTerminal
    data class WaitFailed(val win32Error: Int, val detail: String) : WindowsChildWaitTerminal
}

private data class WindowsChildWaitCompletion(
    val outcome: WindowsChildWaitTerminal,
    val shutdownObserved: Boolean,
    val watchOuterParentRemaining: Boolean,
    val watchOuterShutdownRemaining: Boolean,
)

private suspend fun waitForStartedChildCancellable(
    bridge: WindowsDaemonProcessBridge,
    childProcessHandle: Long,
    localShutdownEventHandle: Long,
    outerContext: WindowsDaemonChildContext?,
    watchOuterParent: Boolean,
    watchOuterShutdown: Boolean,
    pollIntervalMs: Int,
): WindowsChildWaitCompletion {
    val initialWatchOuterParent = watchOuterParent && outerContext != null
    val initialWatchOuterShutdown = watchOuterShutdown && outerContext != null
    val outerParentHandle = outerContext?.parentSyncHandle ?: WindowsInvalidRawHandle
    val outerShutdownHandle = outerContext?.shutdownEventHandle ?: WindowsInvalidRawHandle

    try {
        return withContext(Dispatchers.IO) {
            waitForStartedChildLoop(
                bridge = bridge,
                childProcessHandle = childProcessHandle,
                localShutdownEventHandle = localShutdownEventHandle,
                outerParentHandle = outerParentHandle,
                outerShutdownHandle = outerShutdownHandle,
                initialWatchOuterParent = initialWatchOuterParent,
                initialWatchOuterShutdown = initialWatchOuterShutdown,
                pollIntervalMs = pollIntervalMs,
            )
        }
    } catch (cancelled: CancellationException) {
        // Signal the child to drain cleanly without killing it or spawning a replacement.
        withContext(NonCancellable) {
            runCatching { bridge.signalEvent(localShutdownEventHandle) }
        }
        throw cancelled
    } finally {
        // Closing hProcess releases our wait handle only; it never terminates the child process.
        bridge.closeHandle(childProcessHandle)
    }
}

private suspend fun waitForStartedChildLoop(
    bridge: WindowsDaemonProcessBridge,
    childProcessHandle: Long,
    localShutdownEventHandle: Long,
    outerParentHandle: Long,
    outerShutdownHandle: Long,
    initialWatchOuterParent: Boolean,
    initialWatchOuterShutdown: Boolean,
    pollIntervalMs: Int,
): WindowsChildWaitCompletion {
    var activeWatchOuterParent = initialWatchOuterParent
    var activeWatchOuterShutdown = initialWatchOuterShutdown
    var shutdownObserved = false
    val ctx = currentCoroutineContext()
    while (true) {
        ctx.ensureActive()
        when (
            val step = bridge.waitChildStep(
                childProcessHandle = childProcessHandle,
                localShutdownEventHandle = localShutdownEventHandle,
                outerParentSyncHandle = outerParentHandle,
                watchOuterParent = activeWatchOuterParent,
                outerShutdownEventHandle = outerShutdownHandle,
                watchOuterShutdown = activeWatchOuterShutdown,
                timeoutMs = pollIntervalMs,
            )
        ) {
            is WindowsChildWaitStepResult.Timeout -> {
                if (step.shutdownObserved) shutdownObserved = true
            }
            WindowsChildWaitStepResult.OuterParentExited -> {
                shutdownObserved = true
                activeWatchOuterParent = false
                // localShutdownEvent was already signaled natively; keep waiting for child drain.
            }
            WindowsChildWaitStepResult.OuterShutdownSignaled -> {
                shutdownObserved = true
                activeWatchOuterShutdown = false
                // localShutdownEvent was already signaled natively; keep waiting for child drain.
            }
            is WindowsChildWaitStepResult.ChildExited -> {
                if (step.shutdownObserved) shutdownObserved = true
                return WindowsChildWaitCompletion(
                    outcome = WindowsChildWaitTerminal.Exited(step.exitCode),
                    shutdownObserved = shutdownObserved,
                    watchOuterParentRemaining = activeWatchOuterParent,
                    watchOuterShutdownRemaining = activeWatchOuterShutdown,
                )
            }
            is WindowsChildWaitStepResult.WaitFailed -> {
                return WindowsChildWaitCompletion(
                    outcome = WindowsChildWaitTerminal.WaitFailed(step.win32Error, step.detail),
                    shutdownObserved = shutdownObserved,
                    watchOuterParentRemaining = activeWatchOuterParent,
                    watchOuterShutdownRemaining = activeWatchOuterShutdown,
                )
            }
        }
    }
}

private suspend fun <T> withParentShutdownSession(
    bridge: WindowsDaemonProcessBridge,
    block: suspend (localShutdownEventHandle: Long) -> T,
): T {
    val localShutdownEvent = bridge.createShutdownEvent()
    var handlerInstalled = false
    return try {
        bridge.installParentCtrlHandler(localShutdownEvent)
        handlerInstalled = true
        block(localShutdownEvent)
    } finally {
        withContext(NonCancellable) {
            if (handlerInstalled) {
                runCatching { bridge.uninstallParentCtrlHandler() }
            }
            bridge.closeHandle(localShutdownEvent)
        }
    }
}

private fun isParentOrOuterShutdownSignaled(
    bridge: WindowsDaemonProcessBridge,
    localShutdownEventHandle: Long,
    outerContext: WindowsDaemonChildContext?,
): Boolean {
    if (bridge.wasParentCtrlSignaled()) return true
    if (runCatching { bridge.isHandleSignaled(localShutdownEventHandle) }.getOrDefault(false)) return true
    if (outerContext != null && outerContext.isParentShutdownOrExited()) return true
    return false
}

private fun buildRunChildEnvironmentOverrides(
    childDepth: Int,
    wirePayload: ClientAgentRunHandoffPayload,
): Map<String, String?> = buildMap {
    for (legacy in LegacyLauncherEnvVarsToStrip) {
        put(legacy, null)
    }
    put(WindowsHandoffEnrollPayloadEnvVar, null)
    put(WindowsHandoffProtocolVersionEnvVar, WindowsHandoffProtocolVersionValue)
    put(WindowsHandoffRoleEnvVar, WindowsDaemonChildRole.RunChild.wireValue)
    put(WindowsHandoffDepthEnvVar, childDepth.toString())
    put(WindowsHandoffRunPayloadEnvVar, encodeClientAgentRunHandoffPayload(wirePayload))
}

private fun buildEnrollChildEnvironmentOverrides(
    payload: WindowsEnrollHandoffPayload,
): Map<String, String?> = buildMap {
    for (legacy in LegacyLauncherEnvVarsToStrip) {
        put(legacy, null)
    }
    put(WindowsHandoffRunPayloadEnvVar, null)
    put(WindowsHandoffProtocolVersionEnvVar, WindowsHandoffProtocolVersionValue)
    put(WindowsHandoffRoleEnvVar, WindowsDaemonChildRole.EnrollChild.wireValue)
    put(WindowsHandoffDepthEnvVar, "1")
    put(WindowsHandoffEnrollPayloadEnvVar, encodeWindowsEnrollHandoffPayload(payload))
}

internal fun encodeWindowsEnrollHandoffPayload(payload: WindowsEnrollHandoffPayload): String {
    validateWindowsEnrollHandoffPayload(payload)
    return WindowsHandoffJson.encodeToString(WindowsEnrollHandoffPayload.serializer(), payload)
}

internal fun decodeWindowsEnrollHandoffPayload(json: String): WindowsEnrollHandoffPayload? = try {
    val decoded = WindowsHandoffJson.decodeFromString(WindowsEnrollHandoffPayload.serializer(), json)
    validateWindowsEnrollHandoffPayload(decoded)
    decoded
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun validateWindowsEnrollHandoffPayload(payload: WindowsEnrollHandoffPayload) {
    KodexSemVer.parse(payload.expectedVersion)
    require(isValidKodexSha256(payload.expectedSha256)) {
        "expectedSha256 must be 64 lowercase hex characters."
    }
    val origin = validateBackendEndpoint(
        rawUrl = payload.releaseOrigin,
        allowInsecureLoopback = payload.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    )
    require(origin.httpBaseUrl == payload.releaseOrigin) {
        "releaseOrigin must be canonical: ${payload.releaseOrigin}"
    }
    val targetEndpoint = validateBackendEndpoint(
        rawUrl = payload.enrollTarget.httpBaseUrl,
        allowInsecureLoopback = payload.allowInsecureLoopback,
        stripAgentConnectSuffix = true,
    )
    require(targetEndpoint.httpBaseUrl == payload.enrollTarget.httpBaseUrl) {
        "enrollTarget.httpBaseUrl must be canonical: ${payload.enrollTarget.httpBaseUrl}"
    }
    payload.installDir?.let { dir ->
        require(dir.isNotBlank() && dir.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "installDir must not be blank or contain CR, LF, or NUL."
        }
    }
}

private fun validateSafeWindowsArguments(
    arguments: List<String>,
    forbidInstallOnly: Boolean,
) {
    for (arg in arguments) {
        require('\u0000' !in arg) {
            "Windows child process argument must not contain NUL."
        }
        if (forbidInstallOnly) {
            require(arg != PrivateInstallOnlyFlag) {
                "Private install-only flag '$PrivateInstallOnlyFlag' must never be forwarded into daemon handoff children."
            }
        }
    }
}

private fun parsePositiveWin32Handle(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (!trimmed.all { it in '0'..'9' }) return null
    val parsed = trimmed.toULongOrNull() ?: return null
    if (parsed == 0uL || parsed == ULong.MAX_VALUE) return null
    return parsed.toLong()
}

private fun takeSafeEnvVar(bridge: WindowsDaemonProcessBridge, name: String): String? =
    try {
        bridge.takeOneShotEnvVar(name)
    } catch (_: Exception) {
        bridge.clearEnvVar(name)
        null
    }

private fun clearAllOneShotEnvVars(bridge: WindowsDaemonProcessBridge) {
    for (name in AllWindowsOneShotHandoffEnvVars) {
        bridge.clearEnvVar(name)
    }
}

private fun clearLegacyLauncherEnvVars(bridge: WindowsDaemonProcessBridge) {
    for (name in LegacyLauncherEnvVarsToStrip) {
        bridge.clearEnvVar(name)
    }
}
