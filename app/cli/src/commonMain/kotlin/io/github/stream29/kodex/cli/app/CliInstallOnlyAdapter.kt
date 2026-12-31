package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_write_install_only_stdout
import io.github.stream29.kodex.cli.app.logininterop.kodex_cli_write_status
import io.github.stream29.kodex.clientagent.KodexManagedDistributionService
import io.github.stream29.kodex.clientagent.KodexManagedInstallOnlyDisposition
import io.github.stream29.kodex.clientagent.KodexManagedInstallOnlyOutcome
import io.github.stream29.kodex.clientagent.KodexManagedInstallOnlyRequest
import io.github.stream29.kodex.clientagent.KodexManagedManifestCheckResult
import io.github.stream29.kodex.clientagent.KodexSelfExecutableOpener
import io.github.stream29.kodex.clientagent.KodexTransactionPhase
import io.github.stream29.kodex.clientagent.createKodexManagedDistributionService
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Minimal startup-image self-copy seam for private `launcher --install-only-v1`.
 *
 * Platform implementations (`#11593` POSIX self-stream; Windows self-stream follow-up) MUST open
 * the currently executing image directly from OS startup identity and MUST NOT resolve or trust
 * `argv[0]`, `PATH`, `KODEX_LAUNCHER_BIN`, or any arbitrary mutable path.
 *
 * Returning `null` delegates to `app-daemon`'s trusted default self-executable stream once wired
 * inside [KodexManagedDistributionService.commitInstallOnly], and fails closed
 * (`SelfExecutableSourceUnavailable`) while no trusted default self-stream is provided, while still
 * permitting lock-held reread verification of an already-installed identical target.
 */
internal fun interface CliInstallOnlySelfExecutableProvider {
    fun selfExecutableOpener(): KodexSelfExecutableOpener?
}

internal object UnavailableCliInstallOnlySelfExecutableProvider : CliInstallOnlySelfExecutableProvider {
    override fun selfExecutableOpener(): KodexSelfExecutableOpener? = null
}

internal fun defaultCliInstallOnlySelfExecutableProvider(): CliInstallOnlySelfExecutableProvider =
    UnavailableCliInstallOnlySelfExecutableProvider

@OptIn(ExperimentalNativeApi::class)
private fun isWindowsInstallOnlyHost(): Boolean = Platform.osFamily == OsFamily.WINDOWS

internal fun InstallOnlyInvocation.toManagedInstallOnlyRequest(
    compiledVersion: String = GeneratedKodexApplicationVersion,
    targetPlatform: String? = null,
    selfExecutableOpener: KodexSelfExecutableOpener? = null,
): KodexManagedInstallOnlyRequest = KodexManagedInstallOnlyRequest(
    installDirectory = installDirectory,
    releaseOrigin = releaseOrigin,
    applicationVersion = applicationVersion,
    binarySha256 = binarySha256,
    allowInsecureLoopback = allowInsecureLoopback,
    compiledVersion = compiledVersion,
    targetPlatform = targetPlatform,
    selfExecutableOpener = selfExecutableOpener,
)

internal fun mapManagedInstallOnlyOutcome(
    outcome: KodexManagedInstallOnlyOutcome,
): InstallOnlyWriterOutcome = when (outcome) {
    is KodexManagedInstallOnlyOutcome.Verified -> {
        val attestation = outcome.attestation
        val receipt = attestation.receipt
        val active = receipt.active
        if (
            receipt.phase != KodexTransactionPhase.Committed ||
            receipt.pending != null ||
            active == null ||
            receipt.releaseOrigin != attestation.releaseOrigin ||
            receipt.allowInsecureLoopback != attestation.allowInsecureLoopback ||
            active.version != attestation.applicationVersion ||
            active.sha256 != attestation.binarySha256
        ) {
            InstallOnlyWriterOutcome.Unknown(
                reason = "Refusing install confirmation: reread installation receipt does not corroborate writer attestation.",
                exitCode = 1,
            )
        } else {
            InstallOnlyWriterOutcome.Verified(
                InstallOnlyVerifiedReceipt(
                    disposition = when (attestation.disposition) {
                        KodexManagedInstallOnlyDisposition.Installed -> InstallOnlyCommitDisposition.Installed
                        KodexManagedInstallOnlyDisposition.AlreadyInstalledVerified ->
                            InstallOnlyCommitDisposition.AlreadyInstalledVerified
                    },
                    installDirectory = attestation.installDirectory,
                    releaseOrigin = attestation.releaseOrigin,
                    applicationVersion = attestation.applicationVersion,
                    binarySha256 = attestation.binarySha256,
                    allowInsecureLoopback = attestation.allowInsecureLoopback,
                    lockHeldAtVerification = attestation.lockHeldAtVerification,
                    officialEntryRereadVerified = attestation.officialEntryRereadVerified,
                    receiptRereadVerified = attestation.receiptRereadVerified,
                ),
            )
        }
    }
    is KodexManagedInstallOnlyOutcome.ManifestUnavailable -> InstallOnlyWriterOutcome.Failed(
        reason = describeManifestUnavailable(outcome.result),
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.SelfOriginMismatch -> InstallOnlyWriterOutcome.Failed(
        reason = "Install-only release origin verification failed: ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.SelfExecutableSourceUnavailable -> InstallOnlyWriterOutcome.Failed(
        reason = "Install-only self-executable stream unavailable: ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.Busy -> InstallOnlyWriterOutcome.Failed(
        reason = "Install directory is busy; retry install-only later: ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.Ineligible -> InstallOnlyWriterOutcome.Failed(
        reason = "Install target is ineligible (${outcome.reason}): ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.Rejected -> InstallOnlyWriterOutcome.Failed(
        reason = "Install-only request rejected (${outcome.reason}): ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.Failed -> InstallOnlyWriterOutcome.Failed(
        reason = "Install-only transaction failed (${outcome.reason}): ${sanitizeDiagnosticText(outcome.detail)}",
        exitCode = 1,
    )
    is KodexManagedInstallOnlyOutcome.RescueRequired -> InstallOnlyWriterOutcome.Unknown(
        reason = "Install directory requires rescue (${outcome.reason}); refusing confirmation: " +
            sanitizeDiagnosticText(outcome.detail),
        exitCode = 1,
    )
}

internal suspend fun commitInstallOnlyWithDistribution(
    invocation: InstallOnlyInvocation,
    distributionService: KodexManagedDistributionService = createKodexManagedDistributionService(),
    selfExecutableProvider: CliInstallOnlySelfExecutableProvider = defaultCliInstallOnlySelfExecutableProvider(),
    currentBinaryVersion: String = GeneratedKodexApplicationVersion,
    targetPlatform: String? = null,
): InstallOnlyWriterOutcome {
    val request = invocation.toManagedInstallOnlyRequest(
        compiledVersion = currentBinaryVersion,
        targetPlatform = targetPlatform,
        selfExecutableOpener = selfExecutableProvider.selfExecutableOpener(),
    )
    val outcome = distributionService.commitInstallOnly(request)
    return mapManagedInstallOnlyOutcome(outcome)
}

/**
 * Writes the verified `KODEX-INSTALLED-V1 <bindingSha256>\n` confirmation line directly as raw
 * UTF-8 bytes (no BOM, single-byte LF without Windows CRT text-mode translation).
 *
 * Refuses to write if [text] does not strictly match the single-line confirmation format and
 * returns `false` on any short write or OS write error so installation is never falsely confirmed.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun writeInstallOnlyConfirmationStdout(text: String): Boolean {
    if (parseInstallOnlyConfirmationLine(text) == null) return false
    val bytes = try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return false
    }
    if (bytes.isEmpty()) return false
    return bytes.usePinned {
        kodex_cli_write_install_only_stdout(it.addressOf(0), bytes.size) != 0
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun writeInstallOnlyStderr(text: String): Boolean {
    if (text.isEmpty()) return true
    val bytes = text.encodeToByteArray()
    return bytes.usePinned {
        kodex_cli_write_status(it.addressOf(0), bytes.size, 1) != 0
    }
}

internal fun writeInstallOnlyOutput(text: String, error: Boolean): Boolean =
    if (error) writeInstallOnlyStderr(text) else writeInstallOnlyConfirmationStdout(text)

/**
 * Early `main` hook for private `launcher --install-only-v1`.
 *
 * Returns `null` immediately when [args] does not begin with `launcher --install-only-v1`, leaving
 * normal CLI dispatch, launcher environment capture, config, and login untouched. When matched,
 * executes strictly before config/login/auth or launcher recovery, never reads tokens or enroll
 * arguments, and writes `KODEX-INSTALLED-V1 <bindingSha256>\n` to stdout only after lock-held
 * post-commit verification confirms both the official entry and persisted receipt.
 */
internal fun runEarlyInstallOnlyIfRequested(
    args: Array<String>,
    writeStdout: (String) -> Boolean = ::writeInstallOnlyConfirmationStdout,
    writeStderr: (String) -> Unit = { writeInstallOnlyStderr(it) },
    currentBinaryVersion: String = GeneratedKodexApplicationVersion,
    isWindows: Boolean = isWindowsInstallOnlyHost(),
    targetPlatform: String? = null,
    distributionServiceFactory: () -> KodexManagedDistributionService = { createKodexManagedDistributionService() },
    selfExecutableProvider: CliInstallOnlySelfExecutableProvider = defaultCliInstallOnlySelfExecutableProvider(),
    prepareLogging: () -> Unit = ::initializeCliLogging,
): Int? {
    val arguments = args.asList()
    if (!isInstallOnlyInvocationPrefix(arguments)) return null
    prepareLogging()
    return try {
        runBlocking {
            executeInstallOnlyArguments(
                arguments = arguments,
                writeStdout = writeStdout,
                writeStderr = writeStderr,
                currentBinaryVersion = currentBinaryVersion,
                isWindows = isWindows,
            ) { invocation ->
                commitInstallOnlyWithDistribution(
                    invocation = invocation,
                    distributionService = distributionServiceFactory(),
                    selfExecutableProvider = selfExecutableProvider,
                    currentBinaryVersion = currentBinaryVersion,
                    targetPlatform = targetPlatform,
                )
            }
        }
    } catch (_: CancellationException) {
        writeStderr("Install-only transaction was cancelled; outcome is unknown.\n")
        130
    } catch (_: Throwable) {
        writeStderr("Install-only transaction aborted unexpectedly; outcome is unknown.\n")
        1
    }
}

private fun describeManifestUnavailable(result: KodexManagedManifestCheckResult): String = when (result) {
    is KodexManagedManifestCheckResult.Available ->
        "Release manifest check did not yield a usable install-only manifest."
    is KodexManagedManifestCheckResult.NotModified ->
        "Release manifest returned unexpected HTTP 304 Not Modified during install-only verification."
    KodexManagedManifestCheckResult.NotFound ->
        "Release manifest not found at bound release origin (HTTP 404)."
    is KodexManagedManifestCheckResult.RedirectForbidden ->
        "Release manifest fetch rejected forbidden HTTP redirect (${result.statusCode})."
    is KodexManagedManifestCheckResult.HttpError ->
        "Release manifest fetch failed with HTTP ${result.statusCode}."
    KodexManagedManifestCheckResult.TooLarge ->
        "Release manifest exceeded the maximum permitted size."
    is KodexManagedManifestCheckResult.InvalidManifest ->
        "Release manifest validation failed: ${sanitizeDiagnosticText(result.reason)}"
    KodexManagedManifestCheckResult.TimedOut ->
        "Release manifest fetch timed out."
    is KodexManagedManifestCheckResult.TransportError ->
        "Release manifest transport error: ${sanitizeDiagnosticText(result.reason)}"
}

private fun sanitizeDiagnosticText(raw: String): String {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> append(ch)
            }
        }
    }.trim()
    return cleaned.ifEmpty { "no additional detail" }
}
