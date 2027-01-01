package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.clientagent.DefaultWindowsSharingRetryBudgetMs
import io.github.stream29.kodex.clientagent.KodexBindVolumeOutcome
import io.github.stream29.kodex.clientagent.KodexClaimRejectionReason
import io.github.stream29.kodex.clientagent.KodexCleanOutcome
import io.github.stream29.kodex.clientagent.KodexEligibilityRejectionReason
import io.github.stream29.kodex.clientagent.KodexInstallationBinding
import io.github.stream29.kodex.clientagent.KodexInstallationEligibility
import io.github.stream29.kodex.clientagent.KodexInstallationFailureReason
import io.github.stream29.kodex.clientagent.KodexInstallationHandoffExpectation
import io.github.stream29.kodex.clientagent.KodexInstallationKind
import io.github.stream29.kodex.clientagent.KodexInstallationLayout
import io.github.stream29.kodex.clientagent.KodexInstallationReceipt
import io.github.stream29.kodex.clientagent.KodexInstallationReceiptSchemaVersionV2
import io.github.stream29.kodex.clientagent.KodexInstallationStatusSnapshot
import io.github.stream29.kodex.clientagent.KodexLinuxVolumeEvidence
import io.github.stream29.kodex.clientagent.KodexManagedAdmissionOutcome
import io.github.stream29.kodex.clientagent.KodexManagedAttemptFailure
import io.github.stream29.kodex.clientagent.KodexManagedDistributionService
import io.github.stream29.kodex.clientagent.KodexManagedManifestCheckResult
import io.github.stream29.kodex.clientagent.KodexManagedUpdateOutcome
import io.github.stream29.kodex.clientagent.KodexManagedUpdateRequest
import io.github.stream29.kodex.clientagent.KodexReceiptStatus
import io.github.stream29.kodex.clientagent.KodexRegularFileInspection
import io.github.stream29.kodex.clientagent.KodexRescueReason
import io.github.stream29.kodex.clientagent.KodexRunningImageEvidence
import io.github.stream29.kodex.clientagent.KodexSemVer
import io.github.stream29.kodex.clientagent.KodexTransactionPhase
import io.github.stream29.kodex.clientagent.createKodexManagedDistributionService
import io.github.stream29.kodex.clientagent.isValidKodexSha256
import io.github.stream29.kodex.clientagent.isValidLinuxExt4VolumeId
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path

internal const val LauncherMaintenanceUsage: String =
    "Usage: kodex launcher status | update [--backend-url <url>] | clean | bind-volume --receipt-sha256 <64-hex>"

/**
 * Explicit opt-out for ordinary CLI/TUI automatic update recovery only.
 * Managed daemons (`daemon run` / `daemon enroll`) and manual `kodex launcher update` always ignore this variable.
 */
internal const val NoAutoUpdateEnvironmentVariable: String = "KODEX_NO_AUTO_UPDATE"

/** Auto-update policy scope distinguishing ordinary CLI/TUI commands from managed daemons (DA30 / BIN17 §3). */
internal enum class CliAutoUpdatePolicy {
    OrdinaryCli,
    ManagedDaemon,
}

internal fun isOrdinaryCliAutoUpdateDisabled(
    env: (String) -> String? = ::environmentVariable,
): Boolean = env(NoAutoUpdateEnvironmentVariable) == "1"

/**
 * Preserves default auto-update for both ordinary CLI/TUI and managed daemons.
 * `KODEX_NO_AUTO_UPDATE=1` disables only [CliAutoUpdatePolicy.OrdinaryCli] and never blocks
 * [CliAutoUpdatePolicy.ManagedDaemon].
 */
internal fun isAutoUpdateAllowed(
    policy: CliAutoUpdatePolicy,
    env: (String) -> String? = ::environmentVariable,
): Boolean = when (policy) {
    CliAutoUpdatePolicy.OrdinaryCli -> !isOrdinaryCliAutoUpdateDisabled(env)
    CliAutoUpdatePolicy.ManagedDaemon -> true
}

internal sealed interface LauncherMaintenanceSubcommand {
    data object Status : LauncherMaintenanceSubcommand
    data object Clean : LauncherMaintenanceSubcommand
    data class Update(val backendUrl: String?) : LauncherMaintenanceSubcommand
    data class BindVolume(val receiptSha256: String) : LauncherMaintenanceSubcommand
    data class Help(val text: String) : LauncherMaintenanceSubcommand
    data class UsageError(val message: String, val exitCode: Int = 2) : LauncherMaintenanceSubcommand
}

/**
 * Outcome of preparing a single-binary automatic update for downstream CLI/TUI recovery (`CliLauncherRecovery`, TUI).
 * Never spawns or execs a child process on its own; callers handle single-step re-entry under their own guards.
 */
internal sealed interface CliAutoUpdatePreparation {
    data class ReadyToReenter(
        val entryExecutablePath: Path,
        val installDir: Path,
        val expectation: KodexInstallationHandoffExpectation,
        val alreadyInstalledNewer: Boolean,
    ) : CliAutoUpdatePreparation

    data class AlreadyUpToDate(
        val version: String,
        val sha256: String,
    ) : CliAutoUpdatePreparation

    data object DisabledByEnvironment : CliAutoUpdatePreparation

    data class OriginMismatch(val detail: String) : CliAutoUpdatePreparation

    data class Ineligible(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : CliAutoUpdatePreparation

    data class Busy(val detail: String) : CliAutoUpdatePreparation

    data class RescueRequired(
        val reason: KodexRescueReason,
        val detail: String,
    ) : CliAutoUpdatePreparation

    data class Failed(val detail: String) : CliAutoUpdatePreparation
}

internal fun parseLauncherMaintenanceSubcommand(arguments: List<String>): LauncherMaintenanceSubcommand? {
    if (arguments.firstOrNull() != InstallOnlyNamespaceToken) return null
    val action = arguments.getOrNull(1)
        ?: return LauncherMaintenanceSubcommand.UsageError("Missing launcher subcommand.\n$LauncherMaintenanceUsage")
    return when (action) {
        "-h", "--help" -> if (arguments.size == 2) {
            LauncherMaintenanceSubcommand.Help(LauncherMaintenanceUsage)
        } else {
            LauncherMaintenanceSubcommand.UsageError("Unexpected arguments after $action.\n$LauncherMaintenanceUsage")
        }
        "status" -> when {
            arguments.size == 2 -> LauncherMaintenanceSubcommand.Status
            arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help") ->
                LauncherMaintenanceSubcommand.Help("Usage: kodex launcher status")
            else -> LauncherMaintenanceSubcommand.UsageError(
                "Unexpected argument '${sanitizeMaintenanceOptionToken(arguments[2])}' for 'kodex launcher status'.\n$LauncherMaintenanceUsage",
            )
        }
        "clean" -> when {
            arguments.size == 2 -> LauncherMaintenanceSubcommand.Clean
            arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help") ->
                LauncherMaintenanceSubcommand.Help("Usage: kodex launcher clean")
            else -> LauncherMaintenanceSubcommand.UsageError(
                "Unexpected argument '${sanitizeMaintenanceOptionToken(arguments[2])}' for 'kodex launcher clean'.\n$LauncherMaintenanceUsage",
            )
        }
        "update" -> {
            if (arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help")) {
                return LauncherMaintenanceSubcommand.Help("Usage: kodex launcher update [--backend-url <url>]")
            }
            var backendUrl: String? = null
            var index = 2
            while (index < arguments.size) {
                val arg = arguments[index++]
                when {
                    arg == "--backend-url" -> {
                        if (backendUrl != null) {
                            return LauncherMaintenanceSubcommand.UsageError(
                                "--backend-url cannot be repeated.\n$LauncherMaintenanceUsage",
                            )
                        }
                        val next = arguments.getOrNull(index++)
                        val value = next?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith('-') }
                            ?: return LauncherMaintenanceSubcommand.UsageError(
                                "Missing value for --backend-url.\n$LauncherMaintenanceUsage",
                            )
                        backendUrl = value
                    }
                    arg.startsWith("--backend-url=") -> {
                        if (backendUrl != null) {
                            return LauncherMaintenanceSubcommand.UsageError(
                                "--backend-url cannot be repeated.\n$LauncherMaintenanceUsage",
                            )
                        }
                        val value = arg.substringAfter('=').trim().takeIf(String::isNotEmpty)
                            ?: return LauncherMaintenanceSubcommand.UsageError(
                                "Missing value for --backend-url.\n$LauncherMaintenanceUsage",
                            )
                        backendUrl = value
                    }
                    else -> return LauncherMaintenanceSubcommand.UsageError(
                        "Unexpected argument '${sanitizeMaintenanceOptionToken(arg)}' for 'kodex launcher update'.\n$LauncherMaintenanceUsage",
                    )
                }
            }
            LauncherMaintenanceSubcommand.Update(backendUrl)
        }
        "bind-volume" -> {
            val bindUsage = "Usage: kodex launcher bind-volume --receipt-sha256 <64-hex>"
            if (arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help")) {
                return LauncherMaintenanceSubcommand.Help(bindUsage)
            }
            var receiptSha256: String? = null
            var index = 2
            while (index < arguments.size) {
                val arg = arguments[index++]
                when {
                    arg == "--receipt-sha256" -> {
                        if (receiptSha256 != null) {
                            return LauncherMaintenanceSubcommand.UsageError(
                                "--receipt-sha256 cannot be repeated.\n$bindUsage",
                            )
                        }
                        val next = arguments.getOrNull(index++)
                        val value = next?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith('-') }
                            ?: return LauncherMaintenanceSubcommand.UsageError(
                                "Missing value for --receipt-sha256.\n$bindUsage",
                            )
                        receiptSha256 = value
                    }
                    arg.startsWith("--receipt-sha256=") -> {
                        if (receiptSha256 != null) {
                            return LauncherMaintenanceSubcommand.UsageError(
                                "--receipt-sha256 cannot be repeated.\n$bindUsage",
                            )
                        }
                        val value = arg.substringAfter('=').trim().takeIf(String::isNotEmpty)
                            ?: return LauncherMaintenanceSubcommand.UsageError(
                                "Missing value for --receipt-sha256.\n$bindUsage",
                            )
                        receiptSha256 = value
                    }
                    else -> return LauncherMaintenanceSubcommand.UsageError(
                        "Unexpected argument '${sanitizeMaintenanceOptionToken(arg)}' for 'kodex launcher bind-volume'.\n$bindUsage",
                    )
                }
            }
            val requiredSha = receiptSha256
                ?: return LauncherMaintenanceSubcommand.UsageError("Missing required --receipt-sha256.\n$bindUsage")
            if (!isValidKodexSha256(requiredSha)) {
                return LauncherMaintenanceSubcommand.UsageError(
                    "Invalid --receipt-sha256: expected 64 lowercase hexadecimal characters.\n$bindUsage",
                )
            }
            LauncherMaintenanceSubcommand.BindVolume(requiredSha)
        }
        else -> LauncherMaintenanceSubcommand.UsageError(
            "Unknown launcher subcommand '${sanitizeMaintenanceOptionToken(action)}'.\n$LauncherMaintenanceUsage",
        )
    }
}

@OptIn(ExperimentalNativeApi::class)
private fun isMaintenanceWindowsHost(): Boolean = Platform.osFamily == OsFamily.WINDOWS

/**
 * Single-installation local maintenance handler for `kodex launcher status|update|clean`,
 * private `kodex launcher --install-only-v1` (`#11315:513`), and downstream ordinary CLI/TUI
 * auto-update preparation (`#11515:1543` / `#11515:1609`).
 *
 * Operates strictly on the current single installation through [KodexManagedDistributionService];
 * never rebinds an installation via `--backend-url`, never deletes legacy user caches, never spawns
 * legacy launchers or child processes, and preserves cancellation and unknown-result fences.
 */
internal class CliInstallationMaintenance(
    private val serviceProvider: () -> KodexManagedDistributionService = ::createKodexManagedDistributionService,
    private val env: (String) -> String? = ::environmentVariable,
    private val compiledVersion: String = GeneratedKodexApplicationVersion,
    private val explicitInstallDir: Path? = null,
    private val ownExecutablePath: () -> String? = ::currentNativeExecutablePath,
    private val isWindows: Boolean = isMaintenanceWindowsHost(),
    private val sharingRetryBudgetMs: Long = DefaultWindowsSharingRetryBudgetMs,
    private val selfExecutableProvider: CliInstallOnlySelfExecutableProvider = defaultCliInstallOnlySelfExecutableProvider(),
    private val withInterrupt: suspend (suspend () -> Int) -> Int = ::withCliInterrupt,
) {
    private val service: KodexManagedDistributionService by lazy(serviceProvider)

    suspend fun dispatch(
        arguments: List<String>,
        output: (message: String, error: Boolean) -> Unit,
        rawStdout: (String) -> Boolean,
    ): Int {
        if (isInstallOnlyInvocationPrefix(arguments)) {
            return executeInstallOnly(
                arguments = arguments,
                writeStdout = rawStdout,
                writeStderr = { message -> output(message.removeSuffix("\n"), true) },
            ) ?: 2
        }
        return when (val subcommand = parseLauncherMaintenanceSubcommand(arguments)) {
            is LauncherMaintenanceSubcommand.Help -> {
                output(subcommand.text, false)
                0
            }
            is LauncherMaintenanceSubcommand.UsageError -> {
                output(subcommand.message, true)
                subcommand.exitCode
            }
            LauncherMaintenanceSubcommand.Status -> executeStatus(output)
            is LauncherMaintenanceSubcommand.Update -> executeUpdate(subcommand.backendUrl, output)
            LauncherMaintenanceSubcommand.Clean -> executeClean(output)
            is LauncherMaintenanceSubcommand.BindVolume -> executeBindVolume(subcommand.receiptSha256, output)
            null -> {
                output("Missing launcher subcommand.\n$LauncherMaintenanceUsage", true)
                2
            }
        }
    }

    /**
     * Private temporary install-only entry (`#11315:513`).
     * Returns `null` if [arguments] is not a `launcher --install-only-v1` invocation.
     * Emits `KODEX-INSTALLED-V1 <bindingSha256>\n` on stdout only after lock-held receipt and entry reread.
     */
    suspend fun executeInstallOnly(
        arguments: List<String>,
        writeStdout: (String) -> Boolean,
        writeStderr: (String) -> Unit,
    ): Int? {
        if (!isInstallOnlyInvocationPrefix(arguments)) return null
        return withInterrupt {
            executeInstallOnlyArguments(
                arguments = arguments,
                writeStdout = writeStdout,
                writeStderr = writeStderr,
                currentBinaryVersion = compiledVersion,
                isWindows = isWindows,
                install = ::commitInstallOnly,
            ) ?: 2
        }
    }

    suspend fun executeStatus(
        output: (message: String, error: Boolean) -> Unit,
    ): Int = withInterrupt {
        try {
            val executablePath = ownExecutablePath()?.trim()?.takeIf(String::isNotEmpty)
            when (val resolved = resolveMaintenanceLayout(executablePath)) {
                is ResolvedMaintenanceLayout.Resolved -> {
                    val snapshot = service.inspectStatus(resolved.layout, compiledVersion)
                    output(
                        renderInstallationStatusSnapshot(
                            snapshot = snapshot,
                            executablePath = executablePath,
                            ordinaryAutoUpdateDisabled = isOrdinaryCliAutoUpdateDisabled(env),
                        ),
                        false,
                    )
                    0
                }
                is ResolvedMaintenanceLayout.Unavailable -> {
                    output(
                        renderUnavailableInstallationStatus(
                            compiledVersion = compiledVersion,
                            targetPlatform = resolved.targetPlatform,
                            executablePath = executablePath,
                            reason = resolved.reason,
                            ordinaryAutoUpdateDisabled = isOrdinaryCliAutoUpdateDisabled(env),
                        ),
                        false,
                    )
                    0
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            output("Unable to inspect Kodex installation status: ${failure.cliDiagnostic()}", true)
            1
        }
    }

    /**
     * Manual `kodex launcher update [--backend-url <url>]` against the current single installation.
     * Always runs regardless of `KODEX_NO_AUTO_UPDATE=1`, never rebinds via `--backend-url`, and
     * prints `<version> <sha256>` on stdout only upon verified update or verified up-to-date match.
     */
    suspend fun executeUpdate(
        explicitBackendUrl: String?,
        output: (message: String, error: Boolean) -> Unit,
    ): Int = withInterrupt {
        try {
            val resolved = when (val layoutResult = resolveMaintenanceLayout()) {
                is ResolvedMaintenanceLayout.Resolved -> layoutResult.layout
                is ResolvedMaintenanceLayout.Unavailable -> {
                    output("Cannot update Kodex installation: ${layoutResult.reason}", true)
                    return@withInterrupt 1
                }
            }
            val expectedBinding = if (explicitBackendUrl != null) {
                val existingReceipt = runCatchingReadOnlyReceipt(resolved)
                when (
                    val parsed = resolveExpectedBindingForBackend(
                        rawBackendUrl = explicitBackendUrl,
                        existingReceipt = existingReceipt,
                        allowEnvLoopback = allowCliLoopback(env),
                        sourceLabel = "--backend-url",
                    )
                ) {
                    is BindingResolution.Resolved -> parsed.binding
                    is BindingResolution.Invalid -> {
                        output(parsed.reason, true)
                        return@withInterrupt 1
                    }
                }
            } else {
                null
            }

            val outcome = service.updateBoundInstallation(
                KodexManagedUpdateRequest(
                    layout = resolved,
                    compiledVersion = compiledVersion,
                    expectedBinding = expectedBinding,
                    allowClaimOfficialUnbound = true,
                    ifNoneMatch = null,
                    bypassCache = true,
                    sharingRetryBudgetMs = sharingRetryBudgetMs,
                ),
            )
            handleManualUpdateOutcome(outcome, output)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            output(
                "Kodex update did not complete with a confirmed result: ${failure.cliDiagnostic()}. " +
                    "Run 'kodex launcher status' to inspect the installation before retrying.",
                true,
            )
            1
        }
    }

    /**
     * Single-installation cleanup (`kodex launcher clean`).
     * Preserves the formal entry, last rescue backup, receipt, lock, and all legacy caches outside the installation.
     */
    suspend fun executeClean(
        output: (message: String, error: Boolean) -> Unit,
    ): Int = withInterrupt {
        try {
            val resolved = when (val layoutResult = resolveMaintenanceLayout()) {
                is ResolvedMaintenanceLayout.Resolved -> layoutResult.layout
                is ResolvedMaintenanceLayout.Unavailable -> {
                    output("Cannot clean Kodex installation: ${layoutResult.reason}", true)
                    return@withInterrupt 1
                }
            }
            when (val outcome = service.clean(resolved)) {
                KodexCleanOutcome.NothingToClean -> {
                    output("Nothing to clean in ${resolved.installDir}.", false)
                    0
                }
                is KodexCleanOutcome.Cleaned -> {
                    output(renderCleanOutcome(resolved.installDir, outcome), false)
                    0
                }
                is KodexCleanOutcome.Ineligible -> {
                    output(
                        "Cannot clean Kodex installation (${outcome.reason}): ${outcome.detail.redactCliDiagnostic()}",
                        true,
                    )
                    1
                }
                is KodexCleanOutcome.Rejected -> {
                    output(
                        "Kodex clean rejected (${outcome.reason}): ${outcome.detail.redactCliDiagnostic()}",
                        true,
                    )
                    1
                }
                is KodexCleanOutcome.RescueRequired -> {
                    output(
                        "Kodex installation requires independent rescue (${outcome.reason}): " +
                            "${outcome.detail.redactCliDiagnostic()}. No files were deleted; run 'kodex launcher status'.",
                        true,
                    )
                    1
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            output(
                "Kodex clean failed with an unconfirmed result: ${failure.cliDiagnostic()}. " +
                    "Run 'kodex launcher status' to inspect the installation.",
                true,
            )
            1
        }
    }

    /**
     * Explicit Linux local migration from a healthy v1 receipt to schema 2 (`linux-ext4:<uuid>`)
     * guarded by the exact raw byte SHA-256 of the existing receipt. Never prints raw UUIDs.
     */
    suspend fun executeBindVolume(
        expectedReceiptSha256: String,
        output: (message: String, error: Boolean) -> Unit,
    ): Int = withInterrupt {
        if (!isValidKodexSha256(expectedReceiptSha256)) {
            output("Invalid --receipt-sha256: expected 64 lowercase hexadecimal characters.", true)
            return@withInterrupt 2
        }
        try {
            val resolved = when (val layoutResult = resolveMaintenanceLayout()) {
                is ResolvedMaintenanceLayout.Resolved -> layoutResult.layout
                is ResolvedMaintenanceLayout.Unavailable -> {
                    output("Cannot bind Kodex installation volume: ${layoutResult.reason}", true)
                    return@withInterrupt 1
                }
            }
            if (!resolved.targetPlatform.startsWith("linux-")) {
                output(
                    "'kodex launcher bind-volume' is only supported on Linux installations (current target: ${resolved.targetPlatform}).",
                    true,
                )
                return@withInterrupt 1
            }
            when (val outcome = service.bindVolume(resolved, expectedReceiptSha256, compiledVersion)) {
                is KodexBindVolumeOutcome.Bound -> {
                    val receipt = outcome.receipt
                    output(
                        "Bound Linux ext4 volume receipt for ${resolved.installDir} " +
                            "(schema=${receipt.schemaVersion}, generation=${receipt.generation}).",
                        false,
                    )
                    0
                }
                is KodexBindVolumeOutcome.AlreadyBoundV2 -> {
                    val receipt = outcome.receipt
                    output(
                        "Installation at ${resolved.installDir} is already bound to Linux ext4 volume schema " +
                            "(schema=${receipt.schemaVersion}, generation=${receipt.generation}); no changes made.",
                        false,
                    )
                    0
                }
                is KodexBindVolumeOutcome.UnsupportedFilesystemOrCapability -> {
                    output(
                        "Cannot bind Linux volume: filesystem, mount layout, or kernel UUID capability is unsupported: " +
                            "${sanitizeVolumeDiagnostic(outcome.detail)}. Existing v1 receipt was preserved.",
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.ReceiptSha256Mismatch -> {
                    output(
                        "Refusing to bind volume: --receipt-sha256 does not match the current receipt bytes: " +
                            "${sanitizeVolumeDiagnostic(outcome.detail)}. Re-inspect the installation before retrying.",
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.Busy -> {
                    output(
                        "Installation is currently busy; stop active writers and retry 'kodex launcher bind-volume': " +
                            sanitizeVolumeDiagnostic(outcome.detail),
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.Ineligible -> {
                    output(
                        "Installation is ineligible for volume binding (${outcome.reason}): " +
                            sanitizeVolumeDiagnostic(outcome.detail),
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.RescueRequired -> {
                    output(
                        "Installation requires independent rescue (${outcome.reason}); volume binding refused: " +
                            "${sanitizeVolumeDiagnostic(outcome.detail)}. Run 'kodex launcher status'.",
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.Rejected -> {
                    output(
                        "Volume binding rejected (${outcome.reason}): ${sanitizeVolumeDiagnostic(outcome.detail)}",
                        true,
                    )
                    1
                }
                is KodexBindVolumeOutcome.Failed -> {
                    output(
                        "Volume binding failed (${outcome.reason}): ${sanitizeVolumeDiagnostic(outcome.detail)}. " +
                            "Run 'kodex launcher status' to inspect the current installation state before retrying.",
                        true,
                    )
                    1
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            output(
                "Kodex volume binding did not complete with a confirmed result: ${sanitizeVolumeDiagnostic(failure.cliDiagnostic())}. " +
                    "Run 'kodex launcher status' to inspect the installation before retrying.",
                true,
            )
            1
        }
    }

    /**
     * Shared single-binary update preparation hook for downstream ordinary CLI/TUI protocol-mismatch recovery
     * (`CliLauncherRecovery`, TUI startup). Respects `KODEX_NO_AUTO_UPDATE=1` for ordinary CLI only, refuses
     * cross-origin overwrites, and never spawns or execs a replacement process.
     */
    suspend fun prepareOrdinaryCliAutoUpdate(
        targetBackendUrl: String,
        allowClaimOfficialUnbound: Boolean = true,
    ): CliAutoUpdatePreparation {
        if (!isAutoUpdateAllowed(CliAutoUpdatePolicy.OrdinaryCli, env)) {
            return CliAutoUpdatePreparation.DisabledByEnvironment
        }
        val resolved = when (val layoutResult = resolveMaintenanceLayout()) {
            is ResolvedMaintenanceLayout.Resolved -> layoutResult.layout
            is ResolvedMaintenanceLayout.Unavailable -> {
                return CliAutoUpdatePreparation.Ineligible(
                    reason = layoutResult.reasonCode,
                    detail = layoutResult.reason,
                )
            }
        }
        val preSnapshot = try {
            service.inspectStatus(resolved, compiledVersion)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return CliAutoUpdatePreparation.Failed(
                "Unable to inspect installation before ordinary CLI auto-update: ${failure.cliDiagnostic()}",
            )
        }
        val existingReceipt = (preSnapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
        val expectedBinding = when (
            val parsed = resolveExpectedBindingForBackend(
                rawBackendUrl = targetBackendUrl,
                existingReceipt = existingReceipt,
                allowEnvLoopback = allowCliLoopback(env),
                sourceLabel = "backend URL",
            )
        ) {
            is BindingResolution.Resolved -> parsed.binding
            is BindingResolution.Invalid -> return CliAutoUpdatePreparation.OriginMismatch(parsed.reason)
        }
        if (existingReceipt != null && existingReceipt.binding() != expectedBinding) {
            return CliAutoUpdatePreparation.OriginMismatch(
                "Connected backend (${expectedBinding.releaseOrigin}) does not match installation release origin " +
                    "(${existingReceipt.releaseOrigin}); ordinary CLI/TUI connections cannot overwrite another origin's installation.",
            )
        }
        val effectiveLayout = when (val eligibility = preSnapshot.eligibility) {
            is KodexInstallationEligibility.Ready -> resolved.withCanonicalInstallDir(eligibility.canonicalInstallDir)
            is KodexInstallationEligibility.Creatable -> resolved.withCanonicalInstallDir(eligibility.canonicalInstallDir)
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return CliAutoUpdatePreparation.Ineligible(
                    reason = eligibility.reason,
                    detail = eligibility.detail.redactCliDiagnostic(),
                )
            }
        }
        val outcome = try {
            service.updateBoundInstallation(
                KodexManagedUpdateRequest(
                    layout = effectiveLayout,
                    compiledVersion = compiledVersion,
                    expectedBinding = expectedBinding,
                    allowClaimOfficialUnbound = allowClaimOfficialUnbound,
                    ifNoneMatch = null,
                    bypassCache = true,
                    sharingRetryBudgetMs = sharingRetryBudgetMs,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return CliAutoUpdatePreparation.Failed(
                "Ordinary CLI auto-update failed with an unconfirmed result: ${failure.cliDiagnostic()}",
            )
        }
        return mapOrdinaryAutoUpdateOutcome(effectiveLayout, expectedBinding, outcome)
    }

    private suspend fun commitInstallOnly(invocation: InstallOnlyInvocation): InstallOnlyWriterOutcome =
        commitInstallOnlyWithDistribution(
            invocation = invocation,
            distributionService = service,
            selfExecutableProvider = selfExecutableProvider,
            currentBinaryVersion = compiledVersion,
            targetPlatform = null,
        )

    private suspend fun runCatchingReadOnlyReceipt(layout: KodexInstallationLayout): KodexInstallationReceipt? = try {
        (service.inspectStatus(layout, compiledVersion).receiptStatus as? KodexReceiptStatus.Valid)?.receipt
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun resolveMaintenanceLayout(
        cachedExecutablePath: String? = ownExecutablePath()?.trim()?.takeIf(String::isNotEmpty),
    ): ResolvedMaintenanceLayout {
        val targetPlatform = service.currentTargetPlatform()
            ?: return ResolvedMaintenanceLayout.Unavailable(
                targetPlatform = null,
                reasonCode = KodexEligibilityRejectionReason.UnsupportedPlatform,
                reason = "Current host platform is not supported for single-binary installation management.",
            )
        val installDir = explicitInstallDir
            ?: cachedExecutablePath?.let { parentDirectoryOfExecutablePath(it, isWindows) }
            ?: return ResolvedMaintenanceLayout.Unavailable(
                targetPlatform = targetPlatform,
                reasonCode = KodexEligibilityRejectionReason.PathResolutionFailed,
                reason = "Could not resolve the current Kodex executable path; invoke the installed entry directly.",
            )
        val layout = service.resolveLayout(
            explicitInstallDir = installDir,
            targetPlatform = targetPlatform,
            env = env,
        ) ?: return ResolvedMaintenanceLayout.Unavailable(
            targetPlatform = targetPlatform,
            reasonCode = KodexEligibilityRejectionReason.PathResolutionFailed,
            reason = "Could not construct installation layout for '$installDir'.",
        )
        return ResolvedMaintenanceLayout.Resolved(layout)
    }

    private fun handleManualUpdateOutcome(
        outcome: KodexManagedUpdateOutcome,
        output: (message: String, error: Boolean) -> Unit,
    ): Int = when (outcome) {
        is KodexManagedUpdateOutcome.Updated -> {
            val receipt = outcome.receipt
            val active = receipt.active
            if (receipt.phase != KodexTransactionPhase.Committed ||
                receipt.pending != null ||
                active == null ||
                !isValidKodexSha256(active.sha256) ||
                KodexSemVer.parseOrNull(active.version) == null
            ) {
                output(
                    "Unable to confirm Kodex update: committed receipt is missing a valid active artifact. " +
                        "Run 'kodex launcher status' to inspect the installation.",
                    true,
                )
                1
            } else {
                output("${active.version} ${active.sha256}", false)
                0
            }
        }
        is KodexManagedUpdateOutcome.AlreadyUpToDate -> {
            val installed = outcome.installed
            val runningSemVer = KodexSemVer.parseOrNull(compiledVersion)
            val installedSemVer = KodexSemVer.parseOrNull(installed.version)
            if (!isValidKodexSha256(installed.sha256) || installedSemVer == null) {
                output(
                    "Unable to confirm Kodex update: installed artifact metadata is invalid. " +
                        "Run 'kodex launcher status' to inspect the installation.",
                    true,
                )
                1
            } else if (runningSemVer != null && installedSemVer > runningSemVer) {
                output(
                    "Installed Kodex ${installed.version} (${installed.sha256}) is already newer than " +
                        "the running binary ($compiledVersion); re-run 'kodex launcher update' using the installed executable.",
                    true,
                )
                1
            } else {
                output("${installed.version} ${installed.sha256}", false)
                0
            }
        }
        is KodexManagedUpdateOutcome.ConsumeNewerInstalled -> {
            output(
                "Installed Kodex ${outcome.installed.version} (${outcome.installed.sha256}) is already newer than " +
                    "the running binary ($compiledVersion); refusing to overwrite it from an older process. " +
                    "Re-run 'kodex launcher update' using the installed executable to continue updating.",
                true,
            )
            1
        }
        is KodexManagedUpdateOutcome.ManifestUnavailable -> {
            output("Kodex update failed: ${formatManifestCheckFailure(outcome.result)}", true)
            1
        }
        is KodexManagedUpdateOutcome.ManifestChangedDuringDownload -> {
            output(
                "Kodex update aborted because the release manifest changed during download " +
                    "(${outcome.initialVersion} -> ${outcome.refreshedVersion}); retry 'kodex launcher update'.",
                true,
            )
            1
        }
        is KodexManagedUpdateOutcome.DownloadFailed -> {
            output("Kodex update failed: ${formatDownloadFailure(outcome.failure, outcome.staticAttemptFailure)}", true)
            1
        }
        is KodexManagedUpdateOutcome.Busy -> {
            val activeNote = outcome.active?.let { " (active ${it.version} remains intact)" }.orEmpty()
            output(
                "Kodex update deferred because the installed executable is busy$activeNote: " +
                    outcome.detail.redactCliDiagnostic(),
                true,
            )
            1
        }
        is KodexManagedUpdateOutcome.ClaimReinstallRequired -> {
            output(formatClaimReinstallRequired(outcome.reason, outcome.detail), true)
            1
        }
        is KodexManagedUpdateOutcome.Ineligible -> {
            output(
                "Kodex installation cannot be updated (${outcome.reason}): ${outcome.detail.redactCliDiagnostic()}. " +
                    "Ordinary CLI commands and offline diagnostics remain available.",
                true,
            )
            1
        }
        is KodexManagedUpdateOutcome.Rejected -> {
            output(formatRejectedUpdate(outcome.reason, outcome.detail), true)
            1
        }
        is KodexManagedUpdateOutcome.Failed -> {
            output(
                "Kodex update failed (${outcome.reason}): ${outcome.detail.redactCliDiagnostic()}. " +
                    "Run 'kodex launcher status' to verify the current installation state.",
                true,
            )
            1
        }
        is KodexManagedUpdateOutcome.RescueRequired -> {
            output(
                "Kodex installation requires independent rescue (${outcome.reason}): " +
                    "${outcome.detail.redactCliDiagnostic()}. Automatic updates are halted; run 'kodex launcher status'.",
                true,
            )
            1
        }
    }

    private suspend fun mapOrdinaryAutoUpdateOutcome(
        layout: KodexInstallationLayout,
        expectedBinding: KodexInstallationBinding,
        outcome: KodexManagedUpdateOutcome,
    ): CliAutoUpdatePreparation = when (outcome) {
        is KodexManagedUpdateOutcome.Updated -> {
            val receipt = outcome.receipt
            val active = receipt.active
            if (receipt.phase != KodexTransactionPhase.Committed ||
                receipt.pending != null ||
                receipt.binding() != expectedBinding ||
                active == null ||
                !isValidKodexSha256(active.sha256) ||
                KodexSemVer.parseOrNull(active.version) == null
            ) {
                CliAutoUpdatePreparation.Failed("Committed update receipt is missing a valid active artifact.")
            } else if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
                verifyReadyForOrdinaryCliReentry(
                    layout = layout,
                    expectedBinding = expectedBinding,
                    expectedVersion = active.version,
                    expectedSha256 = active.sha256,
                    alreadyInstalledNewer = false,
                )
            } else {
                try {
                    CliAutoUpdatePreparation.ReadyToReenter(
                        entryExecutablePath = layout.entryPath,
                        installDir = layout.installDir,
                        expectation = KodexInstallationHandoffExpectation(
                            expectedVersion = active.version,
                            expectedSha256 = active.sha256,
                            releaseOrigin = receipt.releaseOrigin,
                            allowInsecureLoopback = receipt.allowInsecureLoopback,
                        ),
                        alreadyInstalledNewer = false,
                    )
                } catch (failure: IllegalArgumentException) {
                    CliAutoUpdatePreparation.Failed(
                        "Committed update receipt failed handoff expectation validation: ${failure.cliDiagnostic()}",
                    )
                }
            }
        }
        is KodexManagedUpdateOutcome.ConsumeNewerInstalled -> verifyReadyForOrdinaryCliReentry(
            layout = layout,
            expectedBinding = expectedBinding,
            expectedVersion = outcome.installed.version,
            expectedSha256 = outcome.installed.sha256,
            alreadyInstalledNewer = true,
        )
        is KodexManagedUpdateOutcome.AlreadyUpToDate -> CliAutoUpdatePreparation.AlreadyUpToDate(
            version = outcome.installed.version,
            sha256 = outcome.installed.sha256,
        )
        is KodexManagedUpdateOutcome.Ineligible -> CliAutoUpdatePreparation.Ineligible(
            reason = outcome.reason,
            detail = outcome.detail.redactCliDiagnostic(),
        )
        is KodexManagedUpdateOutcome.Busy -> CliAutoUpdatePreparation.Busy(
            detail = outcome.detail.redactCliDiagnostic(),
        )
        is KodexManagedUpdateOutcome.RescueRequired -> CliAutoUpdatePreparation.RescueRequired(
            reason = outcome.reason,
            detail = outcome.detail.redactCliDiagnostic(),
        )
        is KodexManagedUpdateOutcome.Rejected -> if (outcome.reason == KodexInstallationFailureReason.OriginBindingMismatch) {
            CliAutoUpdatePreparation.OriginMismatch(outcome.detail.redactCliDiagnostic())
        } else {
            CliAutoUpdatePreparation.Failed(formatRejectedUpdate(outcome.reason, outcome.detail))
        }
        is KodexManagedUpdateOutcome.ClaimReinstallRequired -> CliAutoUpdatePreparation.Failed(
            formatClaimReinstallRequired(outcome.reason, outcome.detail),
        )
        is KodexManagedUpdateOutcome.ManifestUnavailable -> CliAutoUpdatePreparation.Failed(
            formatManifestCheckFailure(outcome.result),
        )
        is KodexManagedUpdateOutcome.ManifestChangedDuringDownload -> CliAutoUpdatePreparation.Failed(
            "Release manifest changed during download (${outcome.initialVersion} -> ${outcome.refreshedVersion}).",
        )
        is KodexManagedUpdateOutcome.DownloadFailed -> CliAutoUpdatePreparation.Failed(
            formatDownloadFailure(outcome.failure, outcome.staticAttemptFailure),
        )
        is KodexManagedUpdateOutcome.Failed -> CliAutoUpdatePreparation.Failed(
            "Update failed (${outcome.reason}): ${outcome.detail.redactCliDiagnostic()}",
        )
    }

    private suspend fun verifyReadyForOrdinaryCliReentry(
        layout: KodexInstallationLayout,
        expectedBinding: KodexInstallationBinding,
        expectedVersion: String,
        expectedSha256: String,
        alreadyInstalledNewer: Boolean,
    ): CliAutoUpdatePreparation {
        val admission = try {
            service.admitManagedLaunch(
                layout = layout,
                compiledVersion = compiledVersion,
                expectation = null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return CliAutoUpdatePreparation.Failed(
                "Unable to verify updated installation under lock before CLI re-entry: ${failure.cliDiagnostic()}",
            )
        }
        val ready = when (admission) {
            is KodexManagedAdmissionOutcome.Ready -> admission
            is KodexManagedAdmissionOutcome.PermanentBlock -> return CliAutoUpdatePreparation.Failed(
                "Installation blocked before CLI re-entry (${admission.reason}): ${sanitizeVolumeDiagnostic(admission.detail)}",
            )
            is KodexManagedAdmissionOutcome.Retryable -> return CliAutoUpdatePreparation.Busy(
                detail = sanitizeVolumeDiagnostic(admission.detail),
            )
            is KodexManagedAdmissionOutcome.Failed -> return CliAutoUpdatePreparation.Failed(
                "Unable to verify installation before CLI re-entry (${admission.reason}): ${sanitizeVolumeDiagnostic(admission.detail)}",
            )
            is KodexManagedAdmissionOutcome.UnboundOfficial -> return CliAutoUpdatePreparation.Failed(
                "Installation became unbound before CLI re-entry.",
            )
        }
        val receipt = ready.receipt
        val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed && it.pending == null }?.active
        if (receipt.binding() != expectedBinding ||
            active == null ||
            active.version != expectedVersion ||
            active.sha256 != expectedSha256
        ) {
            return CliAutoUpdatePreparation.Failed(
                "Updated binary could not be re-verified from the committed receipt before CLI re-entry.",
            )
        }
        val linuxTuple = if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
            ready.linuxDirTuple ?: return CliAutoUpdatePreparation.Failed(
                "Linux v2 installation is missing handoff directory evidence; refusing CLI re-entry.",
            )
        } else {
            null
        }
        return try {
            CliAutoUpdatePreparation.ReadyToReenter(
                entryExecutablePath = ready.entryExecutablePath,
                installDir = ready.canonicalInstallDir,
                expectation = KodexInstallationHandoffExpectation(
                    expectedVersion = active.version,
                    expectedSha256 = active.sha256,
                    releaseOrigin = receipt.releaseOrigin,
                    allowInsecureLoopback = receipt.allowInsecureLoopback,
                    linuxHandoffDirTuple = linuxTuple,
                ),
                alreadyInstalledNewer = alreadyInstalledNewer,
            )
        } catch (failure: IllegalArgumentException) {
            CliAutoUpdatePreparation.Failed(
                "Committed receipt failed handoff expectation validation: ${failure.cliDiagnostic()}",
            )
        }
    }
}

private sealed interface ResolvedMaintenanceLayout {
    data class Resolved(val layout: KodexInstallationLayout) : ResolvedMaintenanceLayout
    data class Unavailable(
        val targetPlatform: String?,
        val reasonCode: KodexEligibilityRejectionReason,
        val reason: String,
    ) : ResolvedMaintenanceLayout
}

private sealed interface BindingResolution {
    data class Resolved(val binding: KodexInstallationBinding) : BindingResolution
    data class Invalid(val reason: String) : BindingResolution
}

private fun resolveExpectedBindingForBackend(
    rawBackendUrl: String,
    existingReceipt: KodexInstallationReceipt?,
    allowEnvLoopback: Boolean,
    sourceLabel: String,
): BindingResolution {
    val receiptBinding = existingReceipt?.binding()
    val allowLoopback = allowEnvLoopback ||
        (receiptBinding?.allowInsecureLoopback == true && receiptBinding.matchesReleaseOrigin(rawBackendUrl))
    val endpoint = try {
        validateBackendEndpoint(
            rawUrl = rawBackendUrl,
            allowInsecureLoopback = allowLoopback,
            stripAgentConnectSuffix = true,
        )
    } catch (_: IllegalArgumentException) {
        return BindingResolution.Invalid(
            "Invalid $sourceLabel for installation update. Use HTTPS, or allow local loopback development with " +
                "$AllowInsecureLoopbackEnvironmentVariable=1.",
        )
    }
    val binding = when {
        endpoint.httpBaseUrl == OfficialKodexBackendOrigin -> KodexInstallationBinding.official()
        receiptBinding != null && receiptBinding.releaseOrigin == endpoint.httpBaseUrl -> receiptBinding
        else -> try {
            KodexInstallationBinding.customSelfHosted(
                rawReleaseOrigin = endpoint.httpBaseUrl,
                allowInsecureLoopback = !endpoint.isSecure,
            )
        } catch (failure: IllegalArgumentException) {
            return BindingResolution.Invalid(
                "Invalid $sourceLabel binding: ${failure.cliDiagnostic()}",
            )
        }
    }
    return BindingResolution.Resolved(binding)
}

internal fun parentDirectoryOfExecutablePath(
    executablePath: String,
    isWindows: Boolean = isMaintenanceWindowsHost(),
): Path? {
    if (executablePath.isEmpty()) return null
    if (executablePath.any { ch -> ch == '\u0000' || ch == '\r' || ch == '\n' }) return null
    return if (isWindows) {
        if (executablePath.endsWith('\\') || executablePath.endsWith('/')) return null
        val isDriveAbsolute = executablePath.length >= 4 &&
            (executablePath[0] in 'A'..'Z' || executablePath[0] in 'a'..'z') &&
            executablePath[1] == ':' &&
            (executablePath[2] == '\\' || executablePath[2] == '/')
        val isUncAbsolute = executablePath.startsWith("\\\\")
        if (!isDriveAbsolute && !isUncAbsolute) return null
        val lastSep = maxOf(executablePath.lastIndexOf('\\'), executablePath.lastIndexOf('/'))
        if (isUncAbsolute) {
            if (lastSep <= 2) return null
            Path(executablePath.substring(0, lastSep))
        } else {
            if (lastSep < 2) return null
            val parent = if (lastSep == 2) executablePath.substring(0, 3) else executablePath.substring(0, lastSep)
            Path(parent)
        }
    } else {
        if (!executablePath.startsWith('/') || executablePath.length <= 1 || executablePath.endsWith('/')) return null
        val lastSlash = executablePath.lastIndexOf('/')
        if (lastSlash < 0) return null
        val parent = if (lastSlash == 0) "/" else executablePath.substring(0, lastSlash)
        Path(parent)
    }
}

private fun renderInstallationStatusSnapshot(
    snapshot: KodexInstallationStatusSnapshot,
    executablePath: String?,
    ordinaryAutoUpdateDisabled: Boolean,
): String = buildString {
    val validReceipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
    val active = validReceipt?.active
    appendLine("Kodex ${snapshot.running.compiledVersion} (${snapshot.layout.targetPlatform})")
    appendLine("install_dir: ${snapshot.layout.installDir}")
    appendLine("entry: ${snapshot.layout.entryPath}")
    appendLine("executable: ${executablePath ?: "(unavailable)"}")
    appendLine("eligibility: ${formatEligibility(snapshot.eligibility)}")
    appendLine("entry_status: ${formatEntryInspection(snapshot.entry)}")
    appendLine("receipt: ${formatReceiptStatus(snapshot.receiptStatus)}")
    appendLine("volume_domain: ${formatVolumeDomain(snapshot)}")
    appendLine("volume_evidence: ${formatVolumeEvidence(snapshot)}")
    appendLine(
        "cross_device_change_guaranteed: ${
            when (snapshot.crossDeviceChangeGuaranteed) {
                true -> "true"
                false -> "false"
                null -> "unknown"
            }
        }",
    )
    appendLine(
        "installation_kind: ${
            when (validReceipt?.installationKind) {
                KodexInstallationKind.Official -> "official"
                KodexInstallationKind.CustomSelfHosted -> "custom_self_hosted"
                null -> "(unbound)"
            }
        }",
    )
    appendLine(
        "release_origin: ${
            if (validReceipt != null) {
                validReceipt.releaseOrigin + if (validReceipt.allowInsecureLoopback) " (allow_insecure_loopback=true)" else ""
            } else {
                "(unbound)"
            }
        }",
    )
    appendLine("installed_version: ${active?.version ?: "(none)"}")
    appendLine("installed_protocol: ${active?.businessProtocol ?: "(none)"}")
    appendLine("installed_sha256: ${active?.sha256 ?: "(none)"}")
    appendLine("running_version: ${snapshot.running.compiledVersion}")
    appendLine("running_image: ${formatRunningImageEvidence(snapshot.running.evidence)}")
    appendLine(
        "running_matches_installed: ${
            when (snapshot.runningMatchesInstalled) {
                true -> "true"
                false -> "false"
                null -> "unknown"
            }
        }",
    )
    appendLine("reconciliation_required: ${snapshot.requiresReconciliation}")
    validReceipt?.pending?.let { pending ->
        appendLine("pending_target: ${pending.target.version} (${pending.target.sha256})")
    }
    appendLine("rescue_required: ${snapshot.requiresRescue}")
    snapshot.rescueDetail?.let { detail ->
        appendLine("rescue_detail: ${sanitizeVolumeDiagnostic(detail)}")
    }
    appendLine(
        "rescue_backup: ${
            snapshot.lastRescueBackup?.let { "${it.fileName} (${it.artifact.version}, ${it.artifact.sha256})" } ?: "(none)"
        }",
    )
    appendLine("retired_backups: ${snapshot.retiredBackupCount}")
    append(
        "ordinary_cli_auto_update: ${
            if (ordinaryAutoUpdateDisabled) {
                "disabled ($NoAutoUpdateEnvironmentVariable=1; managed daemons unaffected)"
            } else {
                "enabled"
            }
        }",
    )
}

private fun renderUnavailableInstallationStatus(
    compiledVersion: String,
    targetPlatform: String?,
    executablePath: String?,
    reason: String,
    ordinaryAutoUpdateDisabled: Boolean,
): String = buildString {
    appendLine("Kodex $compiledVersion (${targetPlatform ?: "unsupported"})")
    appendLine("install_dir: (unavailable)")
    appendLine("executable: ${executablePath ?: "(unavailable)"}")
    appendLine("eligibility: unavailable (${reason.redactCliDiagnostic()})")
    appendLine("running_version: $compiledVersion")
    append(
        "ordinary_cli_auto_update: ${
            if (ordinaryAutoUpdateDisabled) {
                "disabled ($NoAutoUpdateEnvironmentVariable=1; managed daemons unaffected)"
            } else {
                "enabled"
            }
        }",
    )
}

private fun renderCleanOutcome(installDir: Path, outcome: KodexCleanOutcome.Cleaned): String = buildString {
    appendLine("install_dir: $installDir")
    appendLine("removed_retired_backups: ${outcome.removedRetiredBackups.size}")
    appendLine("deferred_busy_backups: ${outcome.deferredBusyBackups.size}")
    appendLine("removed_orphan_staging: ${outcome.removedOrphanStagingFiles.size}")
    appendLine("skipped_staging: ${outcome.skippedStagingFiles.size}")
    append("preserved_rescue_backup: ${outcome.preservedRescueBackup ?: "(none)"}")
}

private fun formatEligibility(eligibility: KodexInstallationEligibility): String = when (eligibility) {
    is KodexInstallationEligibility.Ready ->
        if (eligibility.isOfficialDefaultDirectory) "ready (official_default)" else "ready (custom)"
    is KodexInstallationEligibility.Creatable ->
        if (eligibility.isOfficialDefaultDirectory) "creatable (official_default)" else "creatable (custom)"
    is KodexInstallationEligibility.ReadOnlyOrUnsupported ->
        "read_only_or_unsupported (${eligibility.reason}: ${sanitizeVolumeDiagnostic(eligibility.detail)})"
}

private fun formatEntryInspection(entry: KodexRegularFileInspection): String = when (entry) {
    KodexRegularFileInspection.Absent -> "absent"
    is KodexRegularFileInspection.Regular ->
        "regular (size=${entry.size}, sha256=${entry.sha256 ?: "(unavailable)"}, " +
            "executable=${entry.isExecutable}, owner_verified=${entry.ownerVerified})"
    is KodexRegularFileInspection.Invalid ->
        "invalid (${entry.reason}: ${sanitizeVolumeDiagnostic(entry.detail)})"
}

private val LinuxExt4VolumeIdPattern = Regex("""linux-ext4:[0-9a-fA-F]{32}""")

private fun sanitizeVolumeDiagnostic(raw: String): String =
    LinuxExt4VolumeIdPattern.replace(raw.redactCliDiagnostic(), "linux-ext4:<redacted>")

private fun formatVolumeDomain(snapshot: KodexInstallationStatusSnapshot): String {
    val reported = snapshot.volumeDomain?.trim()?.takeIf(String::isNotEmpty)
    if (reported != null) {
        return if (isValidLinuxExt4VolumeId(reported)) "linux_ext4_uuid" else sanitizeVolumeDiagnostic(reported)
    }
    return when (val receiptStatus = snapshot.receiptStatus) {
        is KodexReceiptStatus.Valid -> {
            val receipt = receiptStatus.receipt
            if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2 ||
                isValidLinuxExt4VolumeId(receipt.directoryIdentity.volumeId)
            ) {
                "linux_ext4_uuid"
            } else {
                "legacy_v1"
            }
        }
        is KodexReceiptStatus.UnsupportedSchemaVersion -> "unsupported_schema"
        is KodexReceiptStatus.VolumeEvidenceUnavailable -> "unavailable"
        is KodexReceiptStatus.VolumeEvidenceMismatch -> "mismatch"
        is KodexReceiptStatus.CorruptOrInvalid -> "corrupt_or_invalid"
        KodexReceiptStatus.Absent -> "(unbound)"
    }
}

private fun formatVolumeEvidence(snapshot: KodexInstallationStatusSnapshot): String {
    val linuxEvidence = (snapshot.eligibility as? KodexInstallationEligibility.Ready)?.linuxVolumeEvidence
    if (linuxEvidence != null) {
        return when (linuxEvidence) {
            is KodexLinuxVolumeEvidence.Ext4Uuid -> "ext4_uuid_verified"
            is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout ->
                "unsupported_filesystem_or_layout (${sanitizeVolumeDiagnostic(linuxEvidence.detail)})"
            is KodexLinuxVolumeEvidence.TransientUnavailable ->
                "transient_unavailable (${sanitizeVolumeDiagnostic(linuxEvidence.detail)})"
            is KodexLinuxVolumeEvidence.ConflictOrInvalid ->
                "conflict_or_invalid (${sanitizeVolumeDiagnostic(linuxEvidence.detail)})"
        }
    }
    return when (val receipt = snapshot.receiptStatus) {
        is KodexReceiptStatus.VolumeEvidenceUnavailable -> {
            val kind = if (receipt.transient) "transient_unavailable" else "capability_unavailable"
            "$kind (${sanitizeVolumeDiagnostic(receipt.detail)})"
        }
        is KodexReceiptStatus.VolumeEvidenceMismatch ->
            "mismatch (${sanitizeVolumeDiagnostic(receipt.detail)})"
        is KodexReceiptStatus.UnsupportedSchemaVersion ->
            "unsupported_schema_version (schema=${receipt.schemaVersion})"
        is KodexReceiptStatus.Valid ->
            if (receipt.receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) "v2_bound" else "legacy_v1_no_uuid_binding"
        KodexReceiptStatus.Absent,
        is KodexReceiptStatus.CorruptOrInvalid,
        -> "not_applicable"
    }
}

private fun formatReceiptStatus(status: KodexReceiptStatus): String = when (status) {
    KodexReceiptStatus.Absent -> "absent"
    is KodexReceiptStatus.Valid ->
        "valid (schema=${status.receipt.schemaVersion}, generation=${status.receipt.generation}, phase=${formatPhase(status.receipt.phase)})"
    is KodexReceiptStatus.CorruptOrInvalid ->
        "corrupt_or_invalid (${sanitizeVolumeDiagnostic(status.detail)})"
    is KodexReceiptStatus.UnsupportedSchemaVersion ->
        "unsupported_schema_version (schema=${status.schemaVersion})"
    is KodexReceiptStatus.VolumeEvidenceUnavailable -> {
        val kind = if (status.transient) "transient_unavailable" else "capability_unavailable"
        "volume_evidence_unavailable ($kind: ${sanitizeVolumeDiagnostic(status.detail)})"
    }
    is KodexReceiptStatus.VolumeEvidenceMismatch ->
        "volume_evidence_mismatch (${sanitizeVolumeDiagnostic(status.detail)})"
}

private fun formatPhase(phase: KodexTransactionPhase): String = when (phase) {
    KodexTransactionPhase.Committed -> "committed"
    KodexTransactionPhase.FreshStaging -> "fresh_staging"
    KodexTransactionPhase.Replacing -> "replacing"
}

private fun formatRunningImageEvidence(evidence: KodexRunningImageEvidence): String = when (evidence) {
    is KodexRunningImageEvidence.LinuxProcSelfExe ->
        "linux_proc_self_exe (sha256=${evidence.sha256}, size=${evidence.size})"
    is KodexRunningImageEvidence.MacosImageUuid ->
        "macos_image_uuid (${evidence.machOUuid})"
    is KodexRunningImageEvidence.WindowsEmbeddedReleaseId ->
        "windows_release_id (${evidence.releaseId})"
    is KodexRunningImageEvidence.Unavailable ->
        "unavailable (${evidence.reason.redactCliDiagnostic()})"
}

private fun formatManifestCheckFailure(result: KodexManagedManifestCheckResult): String = when (result) {
    is KodexManagedManifestCheckResult.Available -> "manifest available"
    is KodexManagedManifestCheckResult.NotModified -> "unexpected HTTP 304 for unconditional manifest request"
    KodexManagedManifestCheckResult.NotFound -> "release manifest not found (HTTP 404)"
    is KodexManagedManifestCheckResult.RedirectForbidden ->
        "manifest endpoint returned forbidden redirect (HTTP ${result.statusCode})"
    is KodexManagedManifestCheckResult.HttpError -> {
        val retryNote = result.retryAfterSeconds?.let { ", Retry-After ${it}s" }.orEmpty()
        "manifest request returned HTTP ${result.statusCode}$retryNote"
    }
    KodexManagedManifestCheckResult.TooLarge -> "release manifest exceeded maximum allowed size"
    is KodexManagedManifestCheckResult.InvalidManifest ->
        "release manifest failed validation: ${result.reason.redactCliDiagnostic()}"
    KodexManagedManifestCheckResult.TimedOut -> "manifest request timed out"
    is KodexManagedManifestCheckResult.TransportError ->
        "manifest transport error: ${result.reason.redactCliDiagnostic()}"
}

private fun formatDownloadFailure(
    failure: KodexManagedAttemptFailure,
    staticAttemptFailure: KodexManagedAttemptFailure?,
): String {
    val primaryStatus = failure.httpStatus?.let { " HTTP $it" }.orEmpty()
    val primaryRetry = failure.retryAfterSeconds?.let { " (Retry-After ${it}s)" }.orEmpty()
    val primary = "${failure.transport.name.lowercase()} download failed " +
        "(${failure.kind}$primaryStatus$primaryRetry): ${failure.reason.redactCliDiagnostic()}"
    if (staticAttemptFailure == null) return primary
    val staticStatus = staticAttemptFailure.httpStatus?.let { " HTTP $it" }.orEmpty()
    return "$primary; static OSS fallback prior failure (${staticAttemptFailure.kind}$staticStatus): " +
        staticAttemptFailure.reason.redactCliDiagnostic()
}

private fun formatClaimReinstallRequired(
    reason: KodexClaimRejectionReason,
    detail: String,
): String = "Unbound Kodex installation cannot be claimed ($reason): ${detail.redactCliDiagnostic()}. " +
    "Reinstall from the trusted release origin's connect script."

private fun formatRejectedUpdate(
    reason: KodexInstallationFailureReason,
    detail: String,
): String = when (reason) {
    KodexInstallationFailureReason.OriginBindingMismatch ->
        "Kodex update rejected ($reason): ${detail.redactCliDiagnostic()} (--backend-url never rebinds an existing installation)."
    else ->
        "Kodex update rejected ($reason): ${detail.redactCliDiagnostic()}"
}

private fun sanitizeMaintenanceOptionToken(token: String): String =
    (if (token.startsWith('-')) token.substringBefore('=') else token)
        .redactCliDiagnostic()
        .replace('\r', ' ')
        .replace('\n', ' ')
