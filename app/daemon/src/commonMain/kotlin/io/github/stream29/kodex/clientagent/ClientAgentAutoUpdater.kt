@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.NormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

internal expect fun currentLauncherTarget(): String?

internal enum class DaemonUpdateTrigger(val wireValue: String) {
    BeforeReconnect("before_reconnect"),
    ProtocolRejected("protocol_rejected"),
    Online("online"),
}

internal sealed interface DaemonProtocolRejectionAction {
    /** A valid committed newer installation receipt is verified; drain and hand off. */
    data object DrainForUpdate : DaemonProtocolRejectionAction

    /** Managed protocol rejection should back off without dispatching business calls, then re-handshake. */
    data class RetryHandshake(
        val delayMillis: Long,
        val reason: String,
    ) : DaemonProtocolRejectionAction

    /** Terminal handshake rejection (e.g. INVALID_HELLO with valid manifest confirming no upgrade candidate). */
    data object TerminalReject : DaemonProtocolRejectionAction
}

/**
 * Caller-supplied managed single-binary update source (§3).
 *
 * Managed native daemons construct this explicitly from the real installation layout and bound
 * release origin without consulting `KODEX_NO_AUTO_UPDATE` or legacy launcher environment flags.
 * Library and JVM callers remain unmanaged unless they explicitly inject a source.
 */
internal class KodexManagedDaemonUpdateSource(
    val layout: KodexInstallationLayout,
    val compiledVersion: String,
    val startupArtifact: KodexInstalledArtifact,
    val binding: KodexInstallationBinding,
    val cache: DaemonCache,
    val service: DefaultKodexManagedDistributionService = createDefaultKodexManagedDistributionService(),
    val allowClaimOfficialUnbound: Boolean = false,
)

internal fun formatUnavailableDaemonUpdateSummary(
    trigger: DaemonUpdateTrigger,
    rejectCode: String? = null,
): String = buildString {
    append("daemon_update trigger=").append(trigger.wireValue)
    if (rejectCode != null) append(" rejectCode=").append(rejectCode)
    append(" manifest=skipped target=skipped guard=skipped remainingMs=0 ")
    append("update=skipped localReceipt=skipped stage=unavailable result=not_staged")
}

private class DaemonUpdateSummary(
    val trigger: DaemonUpdateTrigger,
    val rejectCode: String?,
) {
    var manifest: String = "skipped"
    var httpStatus: Int? = null
    var target: String = "skipped"
    var guard: String = "skipped"
    var remainingMs: Long = 0L
    var update: String = "skipped"
    var updateMs: Long? = null
    var transport: String? = null
    var localReceipt: String = "skipped"
    var stage: String = "init"
    var result: String = "not_staged"

    fun format(): String = buildString {
        append("daemon_update trigger=").append(trigger.wireValue)
        if (rejectCode != null) append(" rejectCode=").append(rejectCode)
        append(" updaterEnabled=true manifest=").append(manifest)
        httpStatus?.let { append(" httpStatus=").append(it) }
        append(" target=").append(target)
        append(" guard=").append(guard)
        append(" remainingMs=").append(remainingMs)
        append(" update=").append(update)
        updateMs?.let { append(" updateMs=").append(it) }
        transport?.let { append(" transport=").append(it) }
        append(" localReceipt=").append(localReceipt)
        append(" stage=").append(stage)
        append(" result=").append(result)
    }
}

private sealed interface GuardAttemptOutcome {
    data class Recorded(
        val attemptId: String,
        val attemptedAtEpochMs: Long,
    ) : GuardAttemptOutcome

    data class Cooldown(
        val guardKind: String,
        val remainingMs: Long,
    ) : GuardAttemptOutcome

    data object IoFailure : GuardAttemptOutcome
    data object WriteFailure : GuardAttemptOutcome
}

private sealed interface UpgradeAttemptEvaluation {
    data object ReadyToDrain : UpgradeAttemptEvaluation
    data class NoCandidate(val definitiveValidManifest: Boolean) : UpgradeAttemptEvaluation
    data class Cooldown(val remainingMs: Long, val reason: String) : UpgradeAttemptEvaluation
    data class Retryable(
        val reason: String,
        val retryAfterSeconds: Long? = null,
        val guardRemainingMs: Long? = null,
    ) : UpgradeAttemptEvaluation

    data class TerminalUnavailable(val reason: String) : UpgradeAttemptEvaluation
}

internal class ClientAgentAutoUpdater private constructor(
    private val backend: NormalizedBackendEndpoint,
    private val layout: KodexInstallationLayout,
    private val compiledVersion: String,
    private val startupArtifact: KodexInstalledArtifact,
    private val binding: KodexInstallationBinding,
    private val allowClaimOfficialUnbound: Boolean,
    private val service: DefaultKodexManagedDistributionService,
    private val cacheDir: Path,
    private val legacyGuardPaths: List<Path>,
    private val nowEpochMillis: () -> Long,
    private val randomAttemptId: () -> String,
    private val pollDelayMillis: () -> Long,
    private val reconnectJitterMillis: () -> Long,
    private val rejectionBackoffDelayMillis: (Long) -> Long,
    private val reportFailure: (String) -> Unit,
) {
    private val mutex = Mutex()
    private var etag: String? = null
    private var consecutiveRejectionRetries: Int = 0

    /**
     * Verified handoff expectation populated only from a valid committed installation receipt
     * (or verified `ConsumeNewerInstalled` / 5s local read-only receipt check). Never inferred
     * from the DA30 cooldown guard or ambiguous update failures.
     */
    var stagedHandoffTarget: KodexInstallationHandoffExpectation? = null
        private set

    private val backendKeyPrefix = SHA256().digest(backend.httpBaseUrl.encodeToByteArray()).toHexString().take(16)
    private val legacyBackendOriginHash = SHA256().digest(backend.origin.encodeToByteArray()).toHexString()
    private val guardPath = Path(cacheDir, "daemon-auto-update-guard-$backendKeyPrefix.json")
    private val guardLockPath = Path(cacheDir, ".${guardPath.name}.lock")

    /** Resets protocol-rejection backoff after a healthy handshake admission. */
    fun onSessionConnected() {
        consecutiveRejectionRetries = 0
    }

    suspend fun checkBeforeReconnect(
        onSummary: ((String) -> Unit)? = null,
    ): Boolean {
        delay(reconnectJitterMillis())
        return checkAndStageUpgrade(
            force = false,
            trigger = DaemonUpdateTrigger.BeforeReconnect,
            onSummary = onSummary,
        )
    }

    suspend fun awaitOnlineUpgrade(
        onSummary: ((String) -> Unit)? = null,
    ) {
        do {
            delay(pollDelayMillis())
        } while (
            !checkAndStageUpgrade(
                force = false,
                trigger = DaemonUpdateTrigger.Online,
                onSummary = onSummary,
            )
        )
    }

    suspend fun checkAndStageUpgrade(
        force: Boolean = false,
        trigger: DaemonUpdateTrigger = if (force) DaemonUpdateTrigger.ProtocolRejected else DaemonUpdateTrigger.BeforeReconnect,
        rejectCode: String? = null,
        onSummary: ((String) -> Unit)? = null,
    ): Boolean = evaluateUpgradeAttempt(
        force = force,
        trigger = trigger,
        rejectCode = rejectCode,
        onSummary = onSummary,
    ) is UpgradeAttemptEvaluation.ReadyToDrain

    /**
     * Handles explicit protocol/hello handshake rejections (`UNSUPPORTED_PROTOCOL` including HTTP 426,
     * and `INVALID_HELLO`) under §3:
     * - Drains only when a valid committed receipt confirms a newer installed executable.
     * - For `INVALID_HELLO`, terminates cleanly when a valid manifest definitively has no candidate.
     * - For managed version rejection, temporary manifest errors, 429, publishing lag, or guard
     *   cooldown, computes bounded cancellable backoff (1s..60s with jitter, respecting longer
     *   `Retry-After` and guard remaining cooldown) and instructs a re-handshake.
     * - Auth and identity rejections must never reach this method.
     */
    suspend fun handleProtocolRejection(
        code: HandshakeErrorCode,
        onSummary: ((String) -> Unit)? = null,
    ): DaemonProtocolRejectionAction {
        if (code != HandshakeErrorCode.UNSUPPORTED_PROTOCOL && code != HandshakeErrorCode.INVALID_HELLO) {
            return DaemonProtocolRejectionAction.TerminalReject
        }
        val evaluation = evaluateUpgradeAttempt(
            force = true,
            trigger = DaemonUpdateTrigger.ProtocolRejected,
            rejectCode = code.name.lowercase(),
            onSummary = onSummary,
        )
        return when (evaluation) {
            UpgradeAttemptEvaluation.ReadyToDrain -> {
                consecutiveRejectionRetries = 0
                DaemonProtocolRejectionAction.DrainForUpdate
            }
            is UpgradeAttemptEvaluation.NoCandidate -> {
                if (code == HandshakeErrorCode.INVALID_HELLO && evaluation.definitiveValidManifest) {
                    DaemonProtocolRejectionAction.TerminalReject
                } else {
                    val delayMs = computeNextRejectionDelayMillis(retryAfterSeconds = null, guardRemainingMs = null)
                    DaemonProtocolRejectionAction.RetryHandshake(
                        delayMillis = delayMs,
                        reason = "Protocol rejected (${code.name.lowercase()}); no newer manifest candidate yet, rechecking in ${delayMs}ms",
                    )
                }
            }
            is UpgradeAttemptEvaluation.Cooldown -> {
                val delayMs = computeNextRejectionDelayMillis(
                    retryAfterSeconds = null,
                    guardRemainingMs = evaluation.remainingMs,
                )
                DaemonProtocolRejectionAction.RetryHandshake(
                    delayMillis = delayMs,
                    reason = "Protocol rejected (${code.name.lowercase()}); ${evaluation.reason}, rechecking in ${delayMs}ms",
                )
            }
            is UpgradeAttemptEvaluation.Retryable -> {
                val delayMs = computeNextRejectionDelayMillis(
                    retryAfterSeconds = evaluation.retryAfterSeconds,
                    guardRemainingMs = evaluation.guardRemainingMs,
                )
                DaemonProtocolRejectionAction.RetryHandshake(
                    delayMillis = delayMs,
                    reason = "Protocol rejected (${code.name.lowercase()}); ${evaluation.reason}, rechecking in ${delayMs}ms",
                )
            }
            is UpgradeAttemptEvaluation.TerminalUnavailable -> DaemonProtocolRejectionAction.TerminalReject
        }
    }

    private suspend fun evaluateUpgradeAttempt(
        force: Boolean,
        trigger: DaemonUpdateTrigger,
        rejectCode: String?,
        onSummary: ((String) -> Unit)?,
    ): UpgradeAttemptEvaluation = mutex.withLock {
        val summary = DaemonUpdateSummary(trigger, rejectCode)
        val emitSummary: (String) -> Unit = onSummary ?: { line -> UpdateLogger.info { line } }
        var localCheckAttempted = false

        suspend fun verifyLocalReceiptOnce(
            expectedVersion: String?,
            expectedSha256: String?,
        ): Boolean {
            if (localCheckAttempted) return false
            localCheckAttempted = true
            currentCoroutineContext().ensureActive()
            summary.stage = "local_receipt_check"
            val snapshot = try {
                withTimeoutOrNull(LocalReceiptCheckTimeoutMillis) {
                    service.inspectStatus(layout, compiledVersion)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                summary.localReceipt = "read_error"
                return false
            }
            currentCoroutineContext().ensureActive()
            if (snapshot == null) {
                summary.localReceipt = "timeout"
                return false
            }
            val readyEligibility = snapshot.eligibility as? KodexInstallationEligibility.Ready
            if (readyEligibility == null) {
                summary.localReceipt = "ineligible"
                return false
            }
            if (snapshot.requiresRescue || snapshot.requiresReconciliation) {
                summary.localReceipt = if (snapshot.requiresRescue) "rescue_required" else "unreconciled"
                return false
            }
            val validReceipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
            val active = validReceipt?.takeIf { it.phase == KodexTransactionPhase.Committed }?.active
            if (validReceipt == null || active == null) {
                summary.localReceipt = "missing_or_invalid"
                return false
            }
            if (validReceipt.binding() != binding) {
                summary.localReceipt = "binding_mismatch"
                return false
            }
            val regularEntry = snapshot.entry as? KodexRegularFileInspection.Regular
            if (regularEntry == null || !entryMatchesArtifact(regularEntry, active, readyEligibility, validReceipt.schemaVersion)) {
                summary.localReceipt = "entry_mismatch"
                return false
            }
            val runningSemVer = KodexSemVer.parseOrNull(compiledVersion)
            val activeSemVer = KodexSemVer.parseOrNull(active.version)
            if (runningSemVer == null || activeSemVer == null || activeSemVer <= runningSemVer) {
                // Never back-credit same or older versions as a confirmed upgrade.
                summary.localReceipt = "not_newer"
                return false
            }
            if (expectedVersion != null && expectedSha256 != null) {
                val expectedSemVer = KodexSemVer.parseOrNull(expectedVersion)
                val matchesTargetOrNewer = when {
                    expectedSemVer == null -> false
                    activeSemVer == expectedSemVer -> active.sha256 == expectedSha256
                    else -> true // Verified installed B is strictly newer than running A (A -> B -> C or newer C').
                }
                if (!matchesTargetOrNewer) {
                    summary.localReceipt = "digest_mismatch"
                    return false
                }
            }
            markVerifiedForHandoff(active, validReceipt.releaseOrigin, validReceipt.allowInsecureLoopback)
            summary.localReceipt = "verified"
            summary.result = "receipt_verified"
            return true
        }

        try {
            if (stagedHandoffTarget != null) {
                summary.stage = "already_ready"
                summary.result = "drain_ready"
                return@withLock UpgradeAttemptEvaluation.ReadyToDrain
            }

            val runningSemVer = KodexSemVer.parseOrNull(compiledVersion)
            if (runningSemVer == null) {
                summary.stage = "compiled_version"
                summary.result = "invalid_version"
                reportFailure("Daemon auto-update unavailable: compiledVersion '$compiledVersion' is not a strict X.Y.Z tuple.")
                return@withLock UpgradeAttemptEvaluation.TerminalUnavailable("invalid compiled version")
            }

            summary.stage = "manifest"
            val discovery = try {
                service.discoverUpdateCandidate(
                    layout = layout,
                    binding = binding,
                    compiledVersion = compiledVersion,
                    startupArtifact = startupArtifact,
                    ifNoneMatch = if (force) null else etag,
                    bypassCache = force,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                summary.manifest = "transport_error"
                reportFailure("CLI manifest check failed: ${failure.safeClientAgentCause()}")
                return@withLock if (verifyLocalReceiptOnce(null, null)) {
                    UpgradeAttemptEvaluation.ReadyToDrain
                } else {
                    UpgradeAttemptEvaluation.Retryable("manifest check transport error")
                }
            }

            val candidate = when (discovery) {
                is KodexDaemonManifestDiscovery.UpgradeCandidate -> {
                    summary.manifest = "ok"
                    summary.httpStatus = 200
                    summary.stage = "target"
                    discovery
                }
                is KodexDaemonManifestDiscovery.UpToDate -> {
                    if (discovery.notModified) {
                        summary.manifest = "not_modified"
                        summary.httpStatus = discovery.httpStatus
                        discovery.etag?.let { etag = it }
                    } else {
                        summary.manifest = "ok"
                        summary.httpStatus = discovery.httpStatus
                        summary.stage = "target"
                        summary.target = "same"
                        etag = discovery.etag
                    }
                    return@withLock UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)
                }
                is KodexDaemonManifestDiscovery.DowngradeForbidden -> {
                    summary.manifest = "ok"
                    summary.httpStatus = 200
                    summary.stage = "target"
                    summary.target = "downgrade_forbidden"
                    etag = null
                    return@withLock UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)
                }
                is KodexDaemonManifestDiscovery.SameVersionContentMismatch -> {
                    summary.manifest = "ok"
                    summary.httpStatus = 200
                    summary.stage = "target"
                    summary.target = "same_version_mismatch"
                    etag = null
                    reportFailure("CLI manifest rejected: ${discovery.detail}")
                    return@withLock UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)
                }
                is KodexDaemonManifestDiscovery.UnsupportedTarget -> {
                    summary.stage = "target"
                    summary.target = "missing"
                    return@withLock UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)
                }
                is KodexDaemonManifestDiscovery.InvalidStartupArtifact -> {
                    summary.stage = "startup_artifact"
                    summary.result = "invalid_startup_artifact"
                    reportFailure("Daemon auto-update unavailable: ${discovery.detail}")
                    return@withLock UpgradeAttemptEvaluation.TerminalUnavailable("invalid startup artifact")
                }
                is KodexDaemonManifestDiscovery.Unavailable -> {
                    return@withLock when (val unavailable = discovery.result) {
                        KodexManagedManifestCheckResult.NotFound -> {
                            summary.manifest = "not_found"
                            summary.httpStatus = 404
                            if (verifyLocalReceiptOnce(null, null)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable("manifest not found (404)")
                            }
                        }
                        is KodexManagedManifestCheckResult.RedirectForbidden -> {
                            summary.manifest = "redirect_forbidden"
                            summary.httpStatus = unavailable.statusCode
                            reportFailure("CLI manifest request rejected redirect HTTP ${unavailable.statusCode}.")
                            UpgradeAttemptEvaluation.Retryable("manifest redirect rejected")
                        }
                        is KodexManagedManifestCheckResult.HttpError -> {
                            summary.manifest = "http_status"
                            summary.httpStatus = unavailable.statusCode
                            if (unavailable.statusCode == 304) {
                                etag = null
                            }
                            reportFailure("CLI manifest request failed with HTTP ${unavailable.statusCode}.")
                            if (verifyLocalReceiptOnce(null, null)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable(
                                    reason = "manifest HTTP ${unavailable.statusCode}",
                                    retryAfterSeconds = unavailable.retryAfterSeconds,
                                )
                            }
                        }
                        KodexManagedManifestCheckResult.TooLarge -> {
                            summary.manifest = "too_large"
                            summary.httpStatus = 200
                            reportFailure("CLI manifest response exceeded allowed byte limit.")
                            UpgradeAttemptEvaluation.Retryable("manifest too large")
                        }
                        is KodexManagedManifestCheckResult.InvalidManifest -> {
                            summary.manifest = "invalid_manifest"
                            summary.httpStatus = 200
                            reportFailure("CLI manifest v2 validation failed: ${unavailable.reason}")
                            if (verifyLocalReceiptOnce(null, null)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable("invalid manifest v2")
                            }
                        }
                        KodexManagedManifestCheckResult.TimedOut -> {
                            summary.manifest = "timeout"
                            reportFailure("CLI manifest request timed out.")
                            if (verifyLocalReceiptOnce(null, null)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable("manifest timed out")
                            }
                        }
                        is KodexManagedManifestCheckResult.TransportError -> {
                            summary.manifest = "transport_error"
                            reportFailure("CLI manifest request failed: ${unavailable.reason}")
                            if (verifyLocalReceiptOnce(null, null)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable("manifest transport error")
                            }
                        }
                        is KodexManagedManifestCheckResult.Available,
                        is KodexManagedManifestCheckResult.NotModified,
                        -> {
                            summary.manifest = "transport_error"
                            UpgradeAttemptEvaluation.Retryable("unexpected manifest discovery state")
                        }
                    }
                }
            }

            // A failed or cooled-down candidate must be reconsidered even if the manifest does not change.
            etag = null
            summary.target = "different"
            val candidateManifest = candidate.manifest
            val candidateVersion = candidateManifest.version.raw
            val sha256 = candidate.targetArtifact.sha256

            summary.stage = "guard"
            val recorded = when (val attempt = recordAttempt(sha256)) {
                is GuardAttemptOutcome.Recorded -> {
                    summary.guard = "recorded"
                    summary.remainingMs = 0L
                    attempt
                }
                is GuardAttemptOutcome.Cooldown -> {
                    summary.guard = attempt.guardKind
                    summary.remainingMs = attempt.remainingMs
                    return@withLock if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Cooldown(
                            remainingMs = attempt.remainingMs,
                            reason = "cooldown (${attempt.guardKind})",
                        )
                    }
                }
                GuardAttemptOutcome.IoFailure -> {
                    summary.guard = "read_io_error"
                    return@withLock if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("guard read I/O failure")
                    }
                }
                GuardAttemptOutcome.WriteFailure -> {
                    summary.guard = "write_error"
                    return@withLock if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("guard write failure")
                    }
                }
            }

            summary.stage = "update"
            val updateStart = TimeSource.Monotonic.markNow()
            val updateOutcome = try {
                service.updateBoundInstallationWithDiscoveredManifest(
                    request = KodexManagedUpdateRequest(
                        layout = layout,
                        compiledVersion = compiledVersion,
                        expectedBinding = binding,
                        allowClaimOfficialUnbound = allowClaimOfficialUnbound,
                        ifNoneMatch = null,
                        bypassCache = true,
                    ),
                    discoveredManifest = candidateManifest,
                    budget = candidate.budget,
                )
            } catch (cancelled: CancellationException) {
                summary.updateMs = updateStart.elapsedNow().inWholeMilliseconds
                summary.update = "cancelled"
                summary.result = "cancelled"
                withContext(NonCancellable) {
                    clearInterruptedAttempt(sha256, recorded.attemptId, recorded.attemptedAtEpochMs)
                }
                throw cancelled
            } catch (failure: Exception) {
                summary.updateMs = updateStart.elapsedNow().inWholeMilliseconds
                summary.update = "outcome_unknown"
                summary.result = "not_staged"
                markAttemptCompleted(sha256, recorded.attemptId, recorded.attemptedAtEpochMs)
                reportFailure("Managed update outcome unknown: ${failure.safeClientAgentCause()}")
                return@withLock if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                    UpgradeAttemptEvaluation.ReadyToDrain
                } else {
                    UpgradeAttemptEvaluation.Retryable("managed update outcome unknown")
                }
            }

            summary.updateMs = updateStart.elapsedNow().inWholeMilliseconds
            markAttemptCompleted(sha256, recorded.attemptId, recorded.attemptedAtEpochMs)

            when (updateOutcome) {
                is KodexManagedUpdateOutcome.Updated -> {
                    val committedReceipt = updateOutcome.receipt
                    val committedActive = committedReceipt.active
                    val committedVersion = committedActive?.version?.let(KodexSemVer::parseOrNull)
                    if (committedReceipt.phase == KodexTransactionPhase.Committed &&
                        committedActive != null &&
                        committedVersion != null &&
                        committedReceipt.binding() == binding &&
                        committedVersion > runningSemVer
                    ) {
                        currentCoroutineContext().ensureActive()
                        markVerifiedForHandoff(
                            artifact = committedActive,
                            releaseOrigin = committedReceipt.releaseOrigin,
                            allowInsecureLoopback = committedReceipt.allowInsecureLoopback,
                        )
                        summary.transport = updateOutcome.transport.name.lowercase()
                        summary.update = "committed"
                        summary.stage = "completed"
                        summary.result = "staged"
                        UpdateLogger.info {
                            "Managed update committed ${committedActive.version} (${committedActive.sha256}); draining for automatic restart"
                        }
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        summary.update = "receipt_invalid"
                        summary.result = "not_staged"
                        reportFailure("Managed update returned an unverified receipt; refusing handoff.")
                        if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                            UpgradeAttemptEvaluation.ReadyToDrain
                        } else {
                            UpgradeAttemptEvaluation.Retryable("post-update receipt invalid")
                        }
                    }
                }
                is KodexManagedUpdateOutcome.ConsumeNewerInstalled -> {
                    val installedSemVer = KodexSemVer.parseOrNull(updateOutcome.installed.version)
                    if (installedSemVer != null && installedSemVer > runningSemVer) {
                        currentCoroutineContext().ensureActive()
                        markVerifiedForHandoff(
                            artifact = updateOutcome.installed,
                            releaseOrigin = binding.releaseOrigin,
                            allowInsecureLoopback = binding.allowInsecureLoopback,
                        )
                        summary.update = "consume_newer_installed"
                        summary.stage = "completed"
                        summary.result = "staged"
                        UpdateLogger.info {
                            "Verified newer installed binary ${updateOutcome.installed.version} (${updateOutcome.installed.sha256}) already present; draining for handoff"
                        }
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        summary.update = "consume_not_newer"
                        summary.result = "not_staged"
                        UpgradeAttemptEvaluation.Retryable("installed binary not newer than running version")
                    }
                }
                is KodexManagedUpdateOutcome.AlreadyUpToDate -> {
                    val installedSemVer = KodexSemVer.parseOrNull(updateOutcome.installed.version)
                    if (installedSemVer != null && installedSemVer > runningSemVer) {
                        markVerifiedForHandoff(
                            artifact = updateOutcome.installed,
                            releaseOrigin = binding.releaseOrigin,
                            allowInsecureLoopback = binding.allowInsecureLoopback,
                        )
                        summary.update = "already_newer_installed"
                        summary.stage = "completed"
                        summary.result = "staged"
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        summary.update = "up_to_date"
                        summary.result = "not_staged"
                        UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)
                    }
                }
                is KodexManagedUpdateOutcome.ManifestUnavailable -> {
                    summary.update = "manifest_unavailable"
                    summary.result = "not_staged"
                    val retryAfter = (updateOutcome.result as? KodexManagedManifestCheckResult.HttpError)?.retryAfterSeconds
                    reportFailure("Managed update manifest re-verification failed: ${updateOutcome.result}")
                    if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("manifest unavailable during update", retryAfterSeconds = retryAfter)
                    }
                }
                is KodexManagedUpdateOutcome.ManifestChangedDuringDownload -> {
                    summary.update = "manifest_changed"
                    summary.result = "not_staged"
                    val changeDetail = if (updateOutcome.initialVersion == updateOutcome.refreshedVersion) {
                        "Manifest metadata changed during download for ${updateOutcome.initialVersion}"
                    } else {
                        "Manifest rotated during download (${updateOutcome.initialVersion} -> ${updateOutcome.refreshedVersion})"
                    }
                    reportFailure("$changeDetail; skipping commit without retrying replacement candidate.")
                    if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("manifest changed during download")
                    }
                }
                is KodexManagedUpdateOutcome.DownloadFailed -> {
                    summary.update = "download_${updateOutcome.failure.kind.name.lowercase()}"
                    summary.transport = updateOutcome.failure.transport.name.lowercase()
                    summary.httpStatus = updateOutcome.failure.httpStatus
                    summary.result = "not_staged"
                    reportFailure("Managed update download failed (${updateOutcome.failure.kind}): ${updateOutcome.failure.reason}")
                    if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable(
                            reason = "download failed (${updateOutcome.failure.kind})",
                            retryAfterSeconds = updateOutcome.failure.retryAfterSeconds,
                        )
                    }
                }
                is KodexManagedUpdateOutcome.Busy -> {
                    summary.update = "busy"
                    summary.result = "not_staged"
                    reportFailure("Managed update deferred because installation entry is busy: ${updateOutcome.detail}")
                    if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("installation entry busy")
                    }
                }
                is KodexManagedUpdateOutcome.Ineligible -> {
                    summary.update = "ineligible_${updateOutcome.reason.name.lowercase()}"
                    summary.result = "not_staged"
                    reportFailure("Managed update ineligible (${updateOutcome.reason}): ${updateOutcome.detail}")
                    UpgradeAttemptEvaluation.TerminalUnavailable("installation ineligible (${updateOutcome.reason})")
                }
                is KodexManagedUpdateOutcome.ClaimReinstallRequired -> {
                    summary.update = "claim_reinstall_required"
                    summary.result = "not_staged"
                    reportFailure("Unbound official installation cannot be claimed (${updateOutcome.reason}): ${updateOutcome.detail}")
                    UpgradeAttemptEvaluation.TerminalUnavailable("reinstall required (${updateOutcome.reason})")
                }
                is KodexManagedUpdateOutcome.RescueRequired -> {
                    summary.update = "rescue_${updateOutcome.reason.name.lowercase()}"
                    summary.result = "not_staged"
                    reportFailure("Installation requires independent rescue (${updateOutcome.reason}): ${updateOutcome.detail}")
                    UpgradeAttemptEvaluation.TerminalUnavailable("rescue required (${updateOutcome.reason})")
                }
                is KodexManagedUpdateOutcome.Rejected -> {
                    summary.update = "rejected_${updateOutcome.reason.name.lowercase()}"
                    summary.result = "not_staged"
                    reportFailure("Managed update rejected (${updateOutcome.reason}): ${updateOutcome.detail}")
                    when (updateOutcome.reason) {
                        KodexInstallationFailureReason.DowngradeForbidden,
                        KodexInstallationFailureReason.SameVersionContentMismatch,
                        -> UpgradeAttemptEvaluation.NoCandidate(definitiveValidManifest = true)

                        KodexInstallationFailureReason.GenerationConflict,
                        KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                        KodexInstallationFailureReason.InstallationDirectoryChanged,
                        -> {
                            if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                                UpgradeAttemptEvaluation.ReadyToDrain
                            } else {
                                UpgradeAttemptEvaluation.Retryable("update rejected (${updateOutcome.reason})")
                            }
                        }

                        else -> UpgradeAttemptEvaluation.TerminalUnavailable("update rejected (${updateOutcome.reason})")
                    }
                }
                is KodexManagedUpdateOutcome.Failed -> {
                    summary.update = "failed_${updateOutcome.reason.name.lowercase()}"
                    summary.result = "not_staged"
                    reportFailure("Managed update failed (${updateOutcome.reason}): ${updateOutcome.detail}")
                    if (verifyLocalReceiptOnce(candidateVersion, sha256)) {
                        UpgradeAttemptEvaluation.ReadyToDrain
                    } else {
                        UpgradeAttemptEvaluation.Retryable("update failed (${updateOutcome.reason})")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            summary.result = "cancelled"
            throw cancelled
        } finally {
            emitSummary(summary.format())
            if (summary.result != "cancelled" && summary.target == "different" && stagedHandoffTarget == null) {
                emitSummary(
                    "Daemon update not confirmed. Check 'kodex daemon status --config <path>', " +
                        "'kodex launcher status', and 'kodex environment list' for the original environment.",
                )
            }
        }
    }

    private fun markVerifiedForHandoff(
        artifact: KodexInstalledArtifact,
        releaseOrigin: String,
        allowInsecureLoopback: Boolean,
    ) {
        stagedHandoffTarget = KodexInstallationHandoffExpectation(
            expectedVersion = artifact.version,
            expectedSha256 = artifact.sha256,
            releaseOrigin = releaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
        )
    }

    private fun computeNextRejectionDelayMillis(
        retryAfterSeconds: Long?,
        guardRemainingMs: Long?,
    ): Long {
        val shift = consecutiveRejectionRetries.coerceAtMost(6)
        consecutiveRejectionRetries = (consecutiveRejectionRetries + 1).coerceAtMost(30)
        val baseMillis = minOf(MinRejectionBackoffMillis * (1L shl shift), MaxRejectionBackoffMillis)
        val jitteredBackoff = rejectionBackoffDelayMillis(baseMillis)
            .coerceIn(MinRejectionBackoffMillis, MaxRejectionBackoffMillis)
        val retryAfterMillis = retryAfterSeconds
            ?.coerceAtLeast(0L)
            ?.let { seconds -> if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L }
            ?: 0L
        val guardWaitMillis = guardRemainingMs?.coerceAtLeast(0L) ?: 0L
        return maxOf(jitteredBackoff, retryAfterMillis, guardWaitMillis)
    }

    private suspend fun recordAttempt(sha256: String): GuardAttemptOutcome {
        val fs = SystemCoroutineFileSystem
        return try {
            withGuardLock {
                val now = nowEpochMillis()
                when (val read = readCurrentGuard()) {
                    is GuardReadResult.Present -> {
                        val previous = read.attempt
                        val cooldown = if (!previous.completed) InterruptedCooldownMillis else CooldownMillis
                        val elapsed = now - previous.attemptedAtEpochMs
                        if (previous.backendUrl == backend.httpBaseUrl &&
                            previous.targetSha256 == sha256 &&
                            elapsed in 0 until cooldown
                        ) {
                            val label = if (previous.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                            UpdateLogger.warn { "Skipping daemon auto-update to $sha256: already attempted within $label" }
                            return@withGuardLock GuardAttemptOutcome.Cooldown(
                                guardKind = if (previous.completed) "completed_cooldown" else "interrupted_cooldown",
                                remainingMs = (cooldown - elapsed).coerceAtLeast(0L),
                            )
                        }
                    }
                    is GuardReadResult.Corrupt -> {
                        reportFailure(
                            "Auto-update cooldown guard $guardPath is corrupt and will be replaced: ${read.cause.safeClientAgentCause()}",
                        )
                    }
                    is GuardReadResult.IoFailure -> {
                        reportFailure("Could not read auto-update cooldown guard $guardPath: ${read.cause.safeClientAgentCause()}")
                        return@withGuardLock GuardAttemptOutcome.IoFailure
                    }
                    GuardReadResult.Missing -> {
                        isBlockedByLegacyGuard(sha256, now)?.let { return@withGuardLock it }
                    }
                }
                val attemptId = randomAttemptId()
                try {
                    // Mark in-flight under short sidecar lock before invoking the distribution service.
                    fs.writePrivateStringAtomically(
                        guardPath,
                        GuardJson.encodeToString(
                            UpgradeAttempt(
                                backendUrl = backend.httpBaseUrl,
                                targetSha256 = sha256,
                                attemptedAtEpochMs = now,
                                completed = false,
                                attemptId = attemptId,
                            ),
                        ),
                    )
                    GuardAttemptOutcome.Recorded(attemptId = attemptId, attemptedAtEpochMs = now)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure("Could not maintain auto-update cooldown guard $guardPath: ${failure.safeClientAgentCause()}")
                    GuardAttemptOutcome.WriteFailure
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not acquire auto-update cooldown guard lock $guardLockPath: ${failure.safeClientAgentCause()}")
            GuardAttemptOutcome.WriteFailure
        }
    }

    private suspend fun isBlockedByLegacyGuard(sha256: String, now: Long): GuardAttemptOutcome.Cooldown? {
        for (legacyPath in legacyGuardPaths) {
            when (val read = readLegacyGuard(legacyPath)) {
                GuardReadResult.Missing -> Unit
                is GuardReadResult.Present -> {
                    val legacy = read.attempt
                    val cooldown = if (!legacy.completed) InterruptedCooldownMillis else CooldownMillis
                    val elapsed = now - legacy.attemptedAtEpochMs
                    if (legacy.backendOriginHash == legacyBackendOriginHash &&
                        legacy.targetSha256 == sha256 &&
                        elapsed in 0 until cooldown
                    ) {
                        val label = if (legacy.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                        UpdateLogger.warn {
                            "Skipping daemon auto-update to $sha256: already attempted within $label (inherited from legacy guard $legacyPath)"
                        }
                        return GuardAttemptOutcome.Cooldown(
                            guardKind = if (legacy.completed) "legacy_completed_cooldown" else "legacy_interrupted_cooldown",
                            remainingMs = (cooldown - elapsed).coerceAtLeast(0L),
                        )
                    }
                }
                is GuardReadResult.Corrupt -> {
                    reportFailure(
                        "Ignoring corrupt legacy auto-update cooldown guard $legacyPath: ${read.cause.safeClientAgentCause()}",
                    )
                }
                is GuardReadResult.IoFailure -> {
                    reportFailure(
                        "Ignoring unreadable legacy auto-update cooldown guard $legacyPath: ${read.cause.safeClientAgentCause()}",
                    )
                }
            }
        }
        return null
    }

    private suspend fun markAttemptCompleted(
        sha256: String,
        attemptId: String,
        attemptedAtEpochMs: Long,
    ) {
        val fs = SystemCoroutineFileSystem
        try {
            withGuardLock {
                when (val read = readCurrentGuard()) {
                    is GuardReadResult.Present -> {
                        val existing = read.attempt
                        // Only finalize our own in-flight attempt; never clobber another installation's newer record.
                        if (existing.backendUrl == backend.httpBaseUrl &&
                            existing.targetSha256 == sha256 &&
                            existing.attemptedAtEpochMs == attemptedAtEpochMs &&
                            existing.attemptId == attemptId &&
                            !existing.completed
                        ) {
                            fs.writePrivateStringAtomically(
                                guardPath,
                                GuardJson.encodeToString(existing.copy(completed = true)),
                            )
                        }
                    }
                    GuardReadResult.Missing,
                    is GuardReadResult.Corrupt,
                    -> {
                        fs.writePrivateStringAtomically(
                            guardPath,
                            GuardJson.encodeToString(
                                UpgradeAttempt(
                                    backendUrl = backend.httpBaseUrl,
                                    targetSha256 = sha256,
                                    attemptedAtEpochMs = attemptedAtEpochMs,
                                    completed = true,
                                    attemptId = attemptId,
                                ),
                            ),
                        )
                    }
                    is GuardReadResult.IoFailure -> {
                        reportFailure("Could not verify auto-update cooldown guard $guardPath before completion: ${read.cause.safeClientAgentCause()}")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not finalize auto-update cooldown guard $guardPath: ${failure.safeClientAgentCause()}")
        }
    }

    private suspend fun clearInterruptedAttempt(
        sha256: String,
        attemptId: String,
        attemptedAtEpochMs: Long,
    ) {
        val fs = SystemCoroutineFileSystem
        try {
            withGuardLock {
                val read = readCurrentGuard()
                if (read is GuardReadResult.Present) {
                    val existing = read.attempt
                    // Normal cancellation deletes ONLY this attempt's own in-flight record (matched by attemptId).
                    if (existing.backendUrl == backend.httpBaseUrl &&
                        existing.targetSha256 == sha256 &&
                        existing.attemptedAtEpochMs == attemptedAtEpochMs &&
                        existing.attemptId == attemptId &&
                        !existing.completed
                    ) {
                        fs.delete(guardPath, mustExist = false)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort cleanup on cancellation; incomplete guards expire quickly via InterruptedCooldownMillis.
        }
    }

    private suspend fun <T> withGuardLock(block: suspend () -> T): T {
        val fs = SystemCoroutineFileSystem
        fs.createDirectories(cacheDir)
        // Never unlink the stable sidecar lock file: concurrent installations sharing this cache root may await it.
        return withLocalGuardMutex(guardLockPath) {
            withAuthFileLock(guardLockPath) {
                block()
            }
        }
    }

    private suspend fun readCurrentGuard(): GuardReadResult<UpgradeAttempt> = readGuardFile(
        path = guardPath,
        decode = { GuardJson.decodeFromString<UpgradeAttempt>(it) },
        validate = { it.backendUrl.isNotBlank() && Sha256.matches(it.targetSha256) },
        diagnosticFields = UpgradeAttemptFields,
    )

    private suspend fun readLegacyGuard(path: Path): GuardReadResult<LegacyUpgradeAttempt> = readGuardFile(
        path = path,
        decode = { GuardJson.decodeFromString<LegacyUpgradeAttempt>(it) },
        validate = { Sha256.matches(it.backendOriginHash) && Sha256.matches(it.targetSha256) },
        diagnosticFields = LegacyUpgradeAttemptFields,
    )

    private suspend fun <T> readGuardFile(
        path: Path,
        decode: (String) -> T,
        validate: (T) -> Boolean,
        diagnosticFields: Set<String>,
    ): GuardReadResult<T> {
        val rawBytes = try {
            withContext(Dispatchers.IO) {
                val source = openHostRegular(path) ?: return@withContext null
                try {
                    val buffer = Buffer()
                    while (buffer.size <= MaxGuardBytes) {
                        val read = source.readAtMostTo(buffer, MaxGuardBytes + 1 - buffer.size)
                        if (read == -1L) break
                    }
                    buffer.readByteArray()
                } finally {
                    source.close()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ClientAgentToolException) {
            return GuardReadResult.IoFailure(failure)
        } catch (failure: IOException) {
            return GuardReadResult.IoFailure(failure)
        } ?: return GuardReadResult.Missing

        if (rawBytes.size > MaxGuardBytes) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard file exceeds $MaxGuardBytes-byte limit"))
        }
        val text = try {
            rawBytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard file is not valid UTF-8"))
        }
        val decoded = try {
            decode(text)
        } catch (failure: SerializationException) {
            return GuardReadResult.Corrupt(safeClientAgentJsonCause(failure, diagnosticFields))
        }
        if (!validate(decoded)) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard record contains invalid fields"))
        }
        return GuardReadResult.Present(decoded)
    }

    companion object {
        /**
         * Creates a managed [ClientAgentAutoUpdater] bound to [source].
         *
         * Enforces that [backendUrl] matches [source.binding] and never inspects ambient opt-out
         * flags or spawns legacy launcher processes.
         */
        fun createManaged(
            backendUrl: String,
            source: KodexManagedDaemonUpdateSource,
            allowInsecureLoopback: Boolean = false,
            nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
            randomAttemptId: () -> String = { Uuid.random().toString().replace("-", "").lowercase() },
            pollDelayMillis: () -> Long = { Random.nextLong(270_000L, 330_001L) },
            reconnectJitterMillis: () -> Long = { Random.nextLong(0L, 2_001L) },
            rejectionBackoffDelayMillis: (Long) -> Long = ::defaultJitteredRejectionBackoff,
            reportFailure: (String) -> Unit = { message -> UpdateLogger.warn { message } },
        ): ClientAgentAutoUpdater {
            val backend = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
            require(source.binding.matchesReleaseOrigin(backend.httpBaseUrl)) {
                "Managed daemon target (${backend.httpBaseUrl}) does not match installation binding (${source.binding.releaseOrigin})."
            }
            return ClientAgentAutoUpdater(
                backend = backend,
                layout = source.layout,
                compiledVersion = source.compiledVersion,
                startupArtifact = source.startupArtifact,
                binding = source.binding,
                allowClaimOfficialUnbound = source.allowClaimOfficialUnbound,
                service = source.service,
                cacheDir = source.cache.root,
                legacyGuardPaths = source.cache.legacyGuards,
                nowEpochMillis = nowEpochMillis,
                randomAttemptId = randomAttemptId,
                pollDelayMillis = pollDelayMillis,
                reconnectJitterMillis = reconnectJitterMillis,
                rejectionBackoffDelayMillis = rejectionBackoffDelayMillis,
                reportFailure = reportFailure,
            )
        }
    }
}

private class GuardLockEntry(val mutex: Mutex = Mutex(), var users: Int = 0)
private val guardLockRegistryMutex = Mutex()
private val guardLockRegistry = mutableMapOf<Path, GuardLockEntry>()

private suspend fun <T> withLocalGuardMutex(path: Path, block: suspend () -> T): T {
    val entry = guardLockRegistryMutex.withLock {
        guardLockRegistry.getOrPut(path) { GuardLockEntry() }.also { it.users++ }
    }
    try {
        return entry.mutex.withLock { block() }
    } finally {
        withContext(NonCancellable) {
            guardLockRegistryMutex.withLock {
                if (--entry.users == 0) guardLockRegistry.remove(path)
            }
        }
    }
}

private fun defaultJitteredRejectionBackoff(baseMillis: Long): Long {
    val clampedBase = baseMillis.coerceIn(MinRejectionBackoffMillis, MaxRejectionBackoffMillis)
    val jitterSpan = (clampedBase / 5L).coerceAtLeast(1L)
    val minDelay = (clampedBase - jitterSpan).coerceAtLeast(MinRejectionBackoffMillis)
    val maxDelay = (clampedBase + jitterSpan).coerceAtMost(MaxRejectionBackoffMillis)
    return if (maxDelay <= minDelay) minDelay else Random.nextLong(minDelay, maxDelay + 1L)
}

private sealed interface GuardReadResult<out T> {
    data object Missing : GuardReadResult<Nothing>
    data class Present<T>(val attempt: T) : GuardReadResult<T>
    data class Corrupt(val cause: Throwable) : GuardReadResult<Nothing>
    data class IoFailure(val cause: Throwable) : GuardReadResult<Nothing>
}

@Serializable
private data class UpgradeAttempt(
    val backendUrl: String,
    val targetSha256: String,
    val attemptedAtEpochMs: Long,
    val completed: Boolean = true,
    val attemptId: String? = null,
)

@Serializable
private data class LegacyUpgradeAttempt(
    val backendOriginHash: String,
    val targetSha256: String,
    val attemptedAtEpochMs: Long,
    val completed: Boolean = true,
)

private val UpdateLogger = KotlinLogging.logger {}

@OptIn(ExperimentalSerializationApi::class)
private val GuardJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    exceptionsWithDebugInfo = false
}

private val UpgradeAttemptFields by lazy { diagnosticFieldNames(UpgradeAttempt.serializer().descriptor) }
private val LegacyUpgradeAttemptFields by lazy { diagnosticFieldNames(LegacyUpgradeAttempt.serializer().descriptor) }
internal val Sha256 = Regex("[0-9a-f]{64}")
internal const val LegacyGuardFileName = "daemon-auto-update-guard.json"
private const val MaxGuardBytes = 16L * 1024
private const val LocalReceiptCheckTimeoutMillis = 5_000L
private const val CooldownMillis = 10 * 60_000L
private const val InterruptedCooldownMillis = 15_000L
private const val MinRejectionBackoffMillis = 1_000L
private const val MaxRejectionBackoffMillis = 60_000L
