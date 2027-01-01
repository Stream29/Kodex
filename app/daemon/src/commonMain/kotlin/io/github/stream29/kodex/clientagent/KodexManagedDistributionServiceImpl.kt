package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSink
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

private const val SelfCopyChunkBytes: Int = 64 * 1024

public actual fun defaultKodexInstallationService(): KodexInstallationService =
    createKodexInstallationService(platform = kodexInstallationPlatform())

internal fun createDefaultKodexManagedDistributionService(
    platform: KodexInstallationPlatformPort? = null,
    budgets: KodexManagedDistributionBudgets = KodexManagedDistributionBudgets(),
    httpClient: HttpClient? = null,
    nowEpochMillis: (() -> Long)? = null,
    randomTransactionId: (() -> String)? = null,
): DefaultKodexManagedDistributionService {
    val resolvedPlatform = platform ?: kodexInstallationPlatform()
    val installation = createKodexInstallationService(
        platform = resolvedPlatform,
        nowEpochMillis = nowEpochMillis,
        randomTransactionId = randomTransactionId,
    )
    return DefaultKodexManagedDistributionService(
        platform = resolvedPlatform,
        installation = installation,
        budgets = budgets.toInternalBudgets(),
        externalHttpClient = httpClient,
    )
}

public actual fun createKodexManagedDistributionService(
    platform: KodexInstallationPlatformPort?,
    budgets: KodexManagedDistributionBudgets,
    httpClient: HttpClient?,
    nowEpochMillis: (() -> Long)?,
    randomTransactionId: (() -> String)?,
): KodexManagedDistributionService = createDefaultKodexManagedDistributionService(
    platform = platform,
    budgets = budgets,
    httpClient = httpClient,
    nowEpochMillis = nowEpochMillis,
    randomTransactionId = randomTransactionId,
)

/**
 * Single-round daemon manifest discovery outcome produced by
 * [DefaultKodexManagedDistributionService.discoverUpdateCandidate] without acquiring the
 * installation lock or hashing on-disk files.
 */
internal sealed interface KodexDaemonManifestDiscovery {
    data class UpgradeCandidate(
        val manifest: KodexDistributionManifest,
        val target: KodexDistributionTarget,
        val targetArtifact: EnvironmentCliTarget,
        val budget: KodexDistributionBudgetWindow,
    ) : KodexDaemonManifestDiscovery

    data class UpToDate(
        val httpStatus: Int,
        val etag: String?,
        val notModified: Boolean,
    ) : KodexDaemonManifestDiscovery

    data class DowngradeForbidden(
        val manifestVersion: String,
    ) : KodexDaemonManifestDiscovery

    data class SameVersionContentMismatch(
        val version: String,
        val detail: String,
    ) : KodexDaemonManifestDiscovery

    data class UnsupportedTarget(
        val targetPlatform: String,
    ) : KodexDaemonManifestDiscovery

    data class InvalidStartupArtifact(
        val detail: String,
    ) : KodexDaemonManifestDiscovery

    data class Unavailable(
        val result: KodexManagedManifestCheckResult,
    ) : KodexDaemonManifestDiscovery
}

internal class DefaultKodexManagedDistributionService(
    private val platform: KodexInstallationPlatformPort,
    private val installation: KodexInstallationService,
    private val budgets: KodexDistributionBudgets,
    private val externalHttpClient: HttpClient?,
) : KodexManagedDistributionService {

    override fun currentTargetPlatform(): String? = currentLauncherTarget()

    override fun resolveLayout(
        explicitInstallDir: Path?,
        targetPlatform: String?,
        env: ((String) -> String?)?,
    ): KodexInstallationLayout? {
        val resolvedTarget = targetPlatform ?: currentTargetPlatform() ?: return null
        val resolvedEnv = env ?: ::environmentVariable
        return installation.resolveLayout(
            explicitInstallDir = explicitInstallDir,
            targetPlatform = resolvedTarget,
            env = resolvedEnv,
        )
    }

    override suspend fun inspectStatus(
        layout: KodexInstallationLayout,
        compiledVersion: String,
    ): KodexInstallationStatusSnapshot = installation.inspectStatus(layout, compiledVersion)

    override suspend fun reconcile(layout: KodexInstallationLayout): KodexReconcileOutcome =
        installation.reconcile(layout)

    override suspend fun verifyHandoffLaunch(
        layout: KodexInstallationLayout,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): KodexHandoffVerification = installation.verifyHandoffLaunch(layout, expectation, compiledVersion)

    override suspend fun clean(
        layout: KodexInstallationLayout,
        orphanStagingMinAgeMillis: Long,
    ): KodexCleanOutcome = installation.clean(layout, orphanStagingMinAgeMillis)

    override suspend fun admitManagedLaunch(
        layout: KodexInstallationLayout,
        compiledVersion: String,
        expectation: KodexInstallationHandoffExpectation?,
    ): KodexManagedAdmissionOutcome = installation.admitManagedLaunch(
        layout = layout,
        compiledVersion = compiledVersion,
        expectation = expectation,
    )

    override suspend fun bindVolume(
        layout: KodexInstallationLayout,
        expectedReceiptSha256: String,
        compiledVersion: String,
    ): KodexBindVolumeOutcome = installation.bindVolume(
        layout = layout,
        expectedReceiptSha256 = expectedReceiptSha256,
        compiledVersion = compiledVersion,
    )

    override suspend fun checkManifest(
        binding: KodexInstallationBinding,
        ifNoneMatch: String?,
        bypassCache: Boolean,
    ): KodexManagedManifestCheckResult = fetchBoundManifest(
        binding = binding,
        ifNoneMatch = ifNoneMatch,
        bypassCache = bypassCache,
        budget = null,
    ).toPublicManifestResult()

    internal suspend fun fetchBoundManifest(
        binding: KodexInstallationBinding,
        ifNoneMatch: String? = null,
        bypassCache: Boolean = false,
        budget: KodexDistributionBudgetWindow? = null,
    ): KodexDistributionManifestResult {
        val source = binding.toDistributionSource()
        return withDistributionClient { client ->
            client.fetchManifest(
                source = source,
                ifNoneMatch = if (bypassCache) null else ifNoneMatch,
                bypassCache = bypassCache,
                budget = budget,
            )
        }
    }

    /**
     * Performs the bound daemon's single initial manifest fetch outside the installation lock and
     * compares the target metadata directly against the startup-verified [startupArtifact]
     * `(version, sha256, size)` so up-to-date polls and `304 Not Modified` responses neither
     * acquire the installation lock nor hash on-disk files.
     */
    internal suspend fun discoverUpdateCandidate(
        layout: KodexInstallationLayout,
        binding: KodexInstallationBinding,
        compiledVersion: String,
        startupArtifact: KodexInstalledArtifact,
        ifNoneMatch: String? = null,
        bypassCache: Boolean = false,
    ): KodexDaemonManifestDiscovery {
        val runningSemVer = KodexSemVer.parseOrNull(compiledVersion)
            ?: return KodexDaemonManifestDiscovery.InvalidStartupArtifact(
                "compiledVersion '$compiledVersion' is not a strict X.Y.Z tuple.",
            )
        val startupSemVer = KodexSemVer.parseOrNull(startupArtifact.version)
        if (startupSemVer == null || startupArtifact.version != compiledVersion) {
            return KodexDaemonManifestDiscovery.InvalidStartupArtifact(
                "Startup-verified artifact version '${startupArtifact.version}' does not match compiledVersion '$compiledVersion'.",
            )
        }
        if (!isValidKodexSha256(startupArtifact.sha256) || startupArtifact.size !in 1L..MaxKodexInstallationBinaryBytes) {
            return KodexDaemonManifestDiscovery.InvalidStartupArtifact(
                "Startup-verified artifact digest or byte length is invalid.",
            )
        }
        val distTarget = KodexDistributionTarget.fromLabel(layout.targetPlatform)
            ?: return KodexDaemonManifestDiscovery.UnsupportedTarget(layout.targetPlatform)

        val budget = KodexDistributionBudgetWindow(budgets)
        return when (
            val check = fetchBoundManifest(
                binding = binding,
                ifNoneMatch = ifNoneMatch,
                bypassCache = bypassCache,
                budget = budget,
            )
        ) {
            is KodexDistributionManifestResult.NotModified -> KodexDaemonManifestDiscovery.UpToDate(
                httpStatus = 304,
                etag = check.etag,
                notModified = true,
            )
            is KodexDistributionManifestResult.Available -> {
                val manifest = check.manifest
                val targetSemVer = KodexSemVer.parse(manifest.version.raw)
                val targetArtifact = manifest.target(distTarget)
                when {
                    targetSemVer < runningSemVer -> KodexDaemonManifestDiscovery.DowngradeForbidden(
                        manifestVersion = manifest.version.raw,
                    )
                    targetSemVer == runningSemVer -> {
                        if (targetArtifact.sha256 == startupArtifact.sha256 &&
                            targetArtifact.size == startupArtifact.size
                        ) {
                            KodexDaemonManifestDiscovery.UpToDate(
                                httpStatus = 200,
                                etag = manifest.etag,
                                notModified = false,
                            )
                        } else {
                            KodexDaemonManifestDiscovery.SameVersionContentMismatch(
                                version = manifest.version.raw,
                                detail = "Manifest version ${manifest.version.raw} matches startup-verified version " +
                                    "but SHA-256 or byte length differs.",
                            )
                        }
                    }
                    else -> KodexDaemonManifestDiscovery.UpgradeCandidate(
                        manifest = manifest,
                        target = distTarget,
                        targetArtifact = targetArtifact,
                        budget = budget,
                    )
                }
            }
            else -> KodexDaemonManifestDiscovery.Unavailable(result = check.toPublicManifestResult())
        }
    }

    override suspend fun updateBoundInstallation(
        request: KodexManagedUpdateRequest,
    ): KodexManagedUpdateOutcome = executeBoundUpdate(
        request = request,
        discoveredManifest = null,
        existingBudget = null,
    )

    /**
     * Single-round serial entry for bound daemon auto-update consuming the already-fetched,
     * source-bound [discoveredManifest] from [discoverUpdateCandidate] without performing a
     * second initial manifest read or switching candidates.
     */
    internal suspend fun updateBoundInstallationWithDiscoveredManifest(
        request: KodexManagedUpdateRequest,
        discoveredManifest: KodexDistributionManifest,
        budget: KodexDistributionBudgetWindow? = null,
    ): KodexManagedUpdateOutcome = executeBoundUpdate(
        request = request,
        discoveredManifest = discoveredManifest,
        existingBudget = budget,
    )

    private suspend fun executeBoundUpdate(
        request: KodexManagedUpdateRequest,
        discoveredManifest: KodexDistributionManifest?,
        existingBudget: KodexDistributionBudgetWindow?,
    ): KodexManagedUpdateOutcome {
        if (request.sharingRetryBudgetMs < 0L) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "sharingRetryBudgetMs must be non-negative: ${request.sharingRetryBudgetMs}",
            )
        }
        val distTarget = KodexDistributionTarget.fromLabel(request.layout.targetPlatform)
            ?: return KodexManagedUpdateOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                detail = "Unsupported distribution target platform: ${request.layout.targetPlatform}",
            )

        val budget = existingBudget ?: KodexDistributionBudgetWindow(budgets)

        // Phase 1 (short lock, zero network): reconcile existing installation state.
        val reconciledOutcome = try {
            installation.reconcile(request.layout)
        } catch (busy: KodexInstallationLockBusyException) {
            return KodexManagedUpdateOutcome.Busy(
                detail = busy.message ?: "Installation lock is busy.",
                active = null,
            )
        }
        val (receipt, liveEntry) = when (reconciledOutcome) {
            is KodexReconcileOutcome.Healthy -> reconciledOutcome.receipt to reconciledOutcome.entry
            is KodexReconcileOutcome.RecoveredCommitted -> reconciledOutcome.receipt to reconciledOutcome.entry
            is KodexReconcileOutcome.RecoveredRolledBack -> reconciledOutcome.receipt to reconciledOutcome.entry
            is KodexReconcileOutcome.Ineligible -> {
                return KodexManagedUpdateOutcome.Ineligible(reconciledOutcome.reason, reconciledOutcome.detail)
            }
            is KodexReconcileOutcome.RescueRequired -> {
                return KodexManagedUpdateOutcome.RescueRequired(
                    reason = reconciledOutcome.reason,
                    detail = reconciledOutcome.detail,
                    receipt = reconciledOutcome.receipt,
                )
            }
            KodexReconcileOutcome.Uninstalled,
            is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
            -> {
                return KodexManagedUpdateOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InstallationNotInitialized,
                    detail = "No bound installation exists; fresh installation is required.",
                )
            }
            is KodexReconcileOutcome.UnboundEntry -> {
                if (!request.allowClaimOfficialUnbound) {
                    return KodexManagedUpdateOutcome.Rejected(
                        reason = KodexInstallationFailureReason.UnboundEntryRequiresClaimOrReinstall,
                        detail = "Existing executable is unbound; claim official installation or reinstall.",
                    )
                }
                return claimOfficialUnboundDuringUpdate(request, distTarget, budget)
            }
        }

        val active = receipt.active
            ?: return KodexManagedUpdateOutcome.RescueRequired(
                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                detail = "Committed installation receipt is missing active artifact.",
                receipt = receipt,
            )

        val binding = receipt.binding()
        if (request.expectedBinding != null && request.expectedBinding != binding) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.OriginBindingMismatch,
                detail = "Installation binding (${binding.releaseOrigin}) does not match expected origin (${request.expectedBinding.releaseOrigin}).",
            )
        }

        // Pre-download running-image & A -> B -> C guard (re-verified authoritatively inside lock).
        val running = platform.inspectRunningImage(request.compiledVersion)
        val runningSemVer = KodexSemVer.parseOrNull(running.compiledVersion)
            ?: return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.InvalidCompiledVersion,
                detail = "Running compiledVersion is not a strict X.Y.Z tuple: ${running.compiledVersion}",
            )
        val activeSemVer = KodexSemVer.parse(active.version)
        if (activeSemVer > runningSemVer) {
            return KodexManagedUpdateOutcome.ConsumeNewerInstalled(
                installed = active,
                receiptGeneration = receipt.generation,
            )
        }
        if (activeSemVer < runningSemVer) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.RunningVersionAheadOfInstalled,
                detail = "Running version ${running.compiledVersion} is newer than installed ${active.version}.",
            )
        }
        val preCheckEligibility = platform.inspectInstallation(request.layout).effectiveEligibility(request.layout.targetPlatform)
        val runningMatches = if (preCheckEligibility is KodexInstallationEligibility.Ready) {
            runningMatchesInstalledArtifact(running, active, liveEntry, preCheckEligibility, receipt.schemaVersion)
        } else {
            false
        }
        if (!runningMatches) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.RunningImageMismatch,
                detail = "Running executable startup image does not match verified installed entry.",
            )
        }

        val distSource = binding.toDistributionSource()
        val baselineGeneration = receipt.generation

        if (discoveredManifest != null) {
            if (discoveredManifest.source != distSource) {
                return KodexManagedUpdateOutcome.Rejected(
                    reason = KodexInstallationFailureReason.OriginBindingMismatch,
                    detail = "Discovered manifest source (${discoveredManifest.source.httpBaseUrl}) does not match installation binding (${distSource.httpBaseUrl}).",
                )
            }
            if (!binding.validateManifestStaticBaseUrl(discoveredManifest.raw.staticBaseUrl)) {
                return KodexManagedUpdateOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InvalidManifest,
                    detail = "Discovered manifest static_base_url is not allowed for ${binding.kind} binding.",
                )
            }
            compareCandidateAgainstActive(
                initialManifest = discoveredManifest,
                distTarget = distTarget,
                active = active,
                activeSemVer = activeSemVer,
                baselineGeneration = baselineGeneration,
            )?.let { return it }
        }

        // Phases 2-4 (strictly OUTSIDE installation lock): initial manifest (when not pre-fetched) ->
        // locked staging + download -> unconditional post-download manifest re-fetch.
        var heldSlot: HeldKodexStagingSlot? = null
        var releaseSlotOnExit = true
        try {
            val stagedOutcome = withDistributionClient { client ->
                val initialManifest = if (discoveredManifest != null) {
                    discoveredManifest
                } else {
                    when (
                        val check = client.fetchManifest(
                            source = distSource,
                            ifNoneMatch = if (request.bypassCache) null else request.ifNoneMatch,
                            bypassCache = request.bypassCache,
                            budget = budget,
                        )
                    ) {
                        is KodexDistributionManifestResult.Available -> check.manifest
                        is KodexDistributionManifestResult.NotModified -> {
                            return@withDistributionClient StagedUpdateOutcome.Done(
                                KodexManagedUpdateOutcome.AlreadyUpToDate(
                                    installed = active,
                                    receiptGeneration = baselineGeneration,
                                    etag = check.etag,
                                    claimedOfficialUnbound = false,
                                ),
                            )
                        }
                        else -> {
                            return@withDistributionClient StagedUpdateOutcome.Done(
                                KodexManagedUpdateOutcome.ManifestUnavailable(
                                    result = check.toPublicManifestResult(),
                                ),
                            )
                        }
                    }
                }

                if (discoveredManifest == null) {
                    compareCandidateAgainstActive(
                        initialManifest = initialManifest,
                        distTarget = distTarget,
                        active = active,
                        activeSemVer = activeSemVer,
                        baselineGeneration = baselineGeneration,
                    )?.let { return@withDistributionClient StagedUpdateOutcome.Done(it) }
                }

                val writePort = InstallationStagingWritePort(
                    installation = installation,
                    platform = platform,
                    layout = request.layout,
                    allowCreateDirectory = false,
                )
                val downloaded = when (
                    val downloadResult = client.downloadAndVerify(
                        candidate = initialManifest.candidate(distTarget),
                        writePort = writePort,
                        budget = budget,
                    )
                ) {
                    is KodexDistributionDownloadResult.Verified -> downloadResult
                    is KodexDistributionDownloadResult.Failed -> {
                        return@withDistributionClient StagedUpdateOutcome.Done(
                            KodexManagedUpdateOutcome.DownloadFailed(
                                failure = downloadResult.failure.toPublicAttemptFailure(),
                                staticAttemptFailure = downloadResult.staticAttemptFailure?.toPublicAttemptFailure(),
                            ),
                        )
                    }
                }
                // Ownership of the staging slot and its held lock transfers immediately on success.
                heldSlot = downloaded.staged

                // Unconditional post-download manifest re-read (strictly no If-None-Match).
                val refreshedManifest = when (
                    val recheck = client.fetchManifest(
                        source = distSource,
                        ifNoneMatch = null,
                        bypassCache = true,
                        budget = budget,
                    )
                ) {
                    is KodexDistributionManifestResult.Available -> recheck.manifest
                    else -> {
                        return@withDistributionClient StagedUpdateOutcome.Done(
                            KodexManagedUpdateOutcome.ManifestUnavailable(
                                result = recheck.toPublicManifestResult(),
                            ),
                        )
                    }
                }

                if (!initialManifest.matchesCommitCandidate(refreshedManifest, distTarget)) {
                    return@withDistributionClient StagedUpdateOutcome.Done(
                        KodexManagedUpdateOutcome.ManifestChangedDuringDownload(
                            initialVersion = initialManifest.version.raw,
                            refreshedVersion = refreshedManifest.version.raw,
                        ),
                    )
                }

                StagedUpdateOutcome.ReadyToCommit(
                    heldSlot = downloaded.staged,
                    refreshedManifest = refreshedManifest,
                    refreshedTarget = refreshedManifest.target(distTarget),
                    transport = downloaded.transport,
                    staticAttemptFailure = downloaded.staticAttemptFailure,
                )
            }

            val readyToCommit = when (stagedOutcome) {
                is StagedUpdateOutcome.Done -> return stagedOutcome.outcome
                is StagedUpdateOutcome.ReadyToCommit -> stagedOutcome
            }

            val slot = readyToCommit.heldSlot.slot
            val candidate = KodexVerifiedCandidate(
                transactionId = slot.transactionId,
                stagedFileName = slot.fileName,
                manifest = readyToCommit.refreshedManifest.raw,
                target = readyToCommit.refreshedTarget,
                sourceReleaseOrigin = binding.releaseOrigin,
                allowInsecureLoopback = binding.allowInsecureLoopback,
            )

            // Phase 5 (short lock, zero network): authoritative lock-held re-verification and atomic replace.
            // Do not unlink a slot that an interrupted commit may already have recorded in a pending receipt.
            releaseSlotOnExit = false
            val commitOutcome = try {
                installation.commitUpdate(
                    layout = request.layout,
                    candidate = candidate,
                    compiledVersion = request.compiledVersion,
                    expectedGeneration = baselineGeneration,
                    sharingRetryBudgetMs = request.sharingRetryBudgetMs,
                )
            } catch (busy: KodexInstallationLockBusyException) {
                releaseSlotOnExit = true
                return KodexManagedUpdateOutcome.Busy(
                    detail = busy.message ?: "Installation lock is busy.",
                    active = active,
                )
            }

            return when (commitOutcome) {
                is KodexInstallOutcome.Installed -> {
                    val previous = commitOutcome.previous ?: active
                    KodexManagedUpdateOutcome.Updated(
                        receipt = commitOutcome.receipt,
                        previous = previous,
                        transport = readyToCommit.transport.toPublicTransport(),
                        etag = readyToCommit.refreshedManifest.etag,
                        staticAttemptFailure = readyToCommit.staticAttemptFailure?.toPublicAttemptFailure(),
                    )
                }
                is KodexInstallOutcome.AlreadyInstalled -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.AlreadyUpToDate(
                        installed = commitOutcome.installed,
                        receiptGeneration = commitOutcome.receiptGeneration,
                        etag = readyToCommit.refreshedManifest.etag,
                        claimedOfficialUnbound = false,
                    )
                }
                is KodexInstallOutcome.ConsumeNewerInstalled -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.ConsumeNewerInstalled(
                        installed = commitOutcome.installed,
                        receiptGeneration = commitOutcome.receiptGeneration,
                    )
                }
                is KodexInstallOutcome.Busy -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.Busy(commitOutcome.detail, commitOutcome.active)
                }
                is KodexInstallOutcome.Ineligible -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.Ineligible(commitOutcome.reason, commitOutcome.detail)
                }
                is KodexInstallOutcome.Rejected -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.Rejected(commitOutcome.reason, commitOutcome.detail)
                }
                is KodexInstallOutcome.Failed -> {
                    releaseSlotOnExit = true
                    KodexManagedUpdateOutcome.Failed(commitOutcome.reason, commitOutcome.detail)
                }
                is KodexInstallOutcome.RescueRequired -> {
                    // Never remove staged files when RescueRequired; receipt may reference pending.stagedFileName.
                    KodexManagedUpdateOutcome.RescueRequired(
                        reason = commitOutcome.reason,
                        detail = commitOutcome.detail,
                        receipt = commitOutcome.receipt,
                    )
                }
            }
        } finally {
            val tracked = heldSlot
            if (tracked != null) {
                withContext(NonCancellable) {
                    tracked.releaseLockQuietly()
                    if (releaseSlotOnExit) {
                        discardSlotQuietly(tracked.slot)
                    }
                }
            }
        }
    }

    private fun compareCandidateAgainstActive(
        initialManifest: KodexDistributionManifest,
        distTarget: KodexDistributionTarget,
        active: KodexInstalledArtifact,
        activeSemVer: KodexSemVer,
        baselineGeneration: Long,
    ): KodexManagedUpdateOutcome? {
        val targetSemVer = KodexSemVer.parse(initialManifest.version.raw)
        val initialTargetArtifact = initialManifest.target(distTarget)
        if (targetSemVer < activeSemVer) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.DowngradeForbidden,
                detail = "Refusing downgrade from ${active.version} to ${initialManifest.version.raw}.",
            )
        }
        if (targetSemVer == activeSemVer) {
            return if (initialTargetArtifact.sha256 == active.sha256 &&
                initialTargetArtifact.size == active.size
            ) {
                KodexManagedUpdateOutcome.AlreadyUpToDate(
                    installed = active,
                    receiptGeneration = baselineGeneration,
                    etag = initialManifest.etag,
                    claimedOfficialUnbound = false,
                )
            } else {
                KodexManagedUpdateOutcome.Rejected(
                    reason = KodexInstallationFailureReason.SameVersionContentMismatch,
                    detail = "Manifest version ${active.version} matches installed version but digest or size differs.",
                )
            }
        }
        return null
    }

    override suspend fun commitInstallOnly(
        request: KodexManagedInstallOnlyRequest,
    ): KodexManagedInstallOnlyOutcome {
        if (request.sharingRetryBudgetMs < 0L) {
            return KodexManagedInstallOnlyOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "sharingRetryBudgetMs must be non-negative: ${request.sharingRetryBudgetMs}",
            )
        }
        val targetPlatform = request.targetPlatform ?: currentTargetPlatform()
            ?: return KodexManagedInstallOnlyOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                detail = "Current host platform does not support single-binary self-installation.",
            )
        val distTarget = KodexDistributionTarget.fromLabel(targetPlatform)
            ?: return KodexManagedInstallOnlyOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                detail = "Unsupported distribution target platform: $targetPlatform",
            )

        validateInstallOnlyRawFields(request, platform.osPlatform())?.let { error ->
            return KodexManagedInstallOnlyOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = error,
            )
        }

        val binding = resolveInstallOnlyBinding(request)
            ?: return KodexManagedInstallOnlyOutcome.Rejected(
                reason = KodexInstallationFailureReason.OriginBindingMismatch,
                detail = "Install-only release origin or loopback consent violates canonical binding rules.",
            )

        val layout = KodexInstallationLayout(
            installDir = Path(request.installDirectory),
            targetPlatform = targetPlatform,
        )

        // Pre-check installation eligibility before any network or disk side effects.
        when (val preEligibility = platform.inspectInstallation(layout).effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexManagedInstallOnlyOutcome.Ineligible(preEligibility.reason, preEligibility.detail)
            }
            is KodexInstallationEligibility.Ready -> {
                if (binding.kind == KodexInstallationKind.CustomSelfHosted && preEligibility.isOfficialDefaultDirectory) {
                    return KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                        detail = "Self-hosted installation cannot occupy the official default path.",
                    )
                }
            }
            is KodexInstallationEligibility.Creatable -> {
                if (binding.kind == KodexInstallationKind.CustomSelfHosted && preEligibility.isOfficialDefaultDirectory) {
                    return KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                        detail = "Self-hosted installation cannot occupy the official default path.",
                    )
                }
            }
        }

        val running = platform.inspectRunningImage(request.compiledVersion)
        if (running.compiledVersion != request.applicationVersion) {
            return KodexManagedInstallOnlyOutcome.Rejected(
                reason = KodexInstallationFailureReason.RunningImageMismatch,
                detail = "Compiled version (${running.compiledVersion}) does not match requested version (${request.applicationVersion}).",
            )
        }

        val budget = KodexDistributionBudgetWindow(budgets)
        val distSource = binding.toDistributionSource()

        // Step 1 (OUTSIDE lock): re-verify target version and SHA-256 against the bound release origin's manifest v2.
        val initialManifest: Pair<KodexDistributionManifest?, KodexManagedManifestCheckResult?> =
            withDistributionClient { client ->
                when (
                    val check = client.fetchManifest(
                        source = distSource,
                        ifNoneMatch = null,
                        bypassCache = true,
                        budget = budget,
                    )
                ) {
                    is KodexDistributionManifestResult.Available -> check.manifest to null
                    else -> null to check.toPublicManifestResult()
                }
            }
        val manifestError = initialManifest.second
        val verifiedManifest = initialManifest.first
        if (verifiedManifest == null) {
            return KodexManagedInstallOnlyOutcome.ManifestUnavailable(
                result = manifestError ?: KodexManagedManifestCheckResult.TransportError("Manifest unavailable."),
            )
        }
        val manifestTarget = verifiedManifest.target(distTarget)
        if (verifiedManifest.version.raw != request.applicationVersion ||
            manifestTarget.sha256 != request.binarySha256
        ) {
            return KodexManagedInstallOnlyOutcome.SelfOriginMismatch(
                detail = "Bound release origin manifest (${verifiedManifest.version.raw}, ${manifestTarget.sha256}) " +
                    "does not match install-only target (${request.applicationVersion}, ${request.binarySha256}).",
            )
        }

        // Step 2 (short lock): inspect current installation state.
        val reconciled = try {
            installation.reconcile(layout)
        } catch (busy: KodexInstallationLockBusyException) {
            return KodexManagedInstallOnlyOutcome.Busy(busy.message ?: "Installation lock is busy.")
        }
        when (reconciled) {
            is KodexReconcileOutcome.Ineligible -> {
                return KodexManagedInstallOnlyOutcome.Ineligible(reconciled.reason, reconciled.detail)
            }
            is KodexReconcileOutcome.RescueRequired -> {
                return KodexManagedInstallOnlyOutcome.RescueRequired(
                    reason = reconciled.reason,
                    detail = reconciled.detail,
                    receipt = reconciled.receipt,
                )
            }
            is KodexReconcileOutcome.UnboundEntry -> {
                return KodexManagedInstallOnlyOutcome.Rejected(
                    reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                    detail = "Install directory already contains an unbound entry; migration is required separately.",
                )
            }
            is KodexReconcileOutcome.Healthy,
            is KodexReconcileOutcome.RecoveredCommitted,
            is KodexReconcileOutcome.RecoveredRolledBack,
            -> {
                // Idempotent same-target confirmation (#11315:513): only if existing installation matches
                // exact binding, version, SHA-256, running image content, and lock-held reread of entry & receipt.
                return attestCommittedInstallOnlyInLock(
                    layout = layout,
                    request = request,
                    binding = binding,
                    expectedSize = manifestTarget.size,
                    running = running,
                    disposition = KodexManagedInstallOnlyDisposition.AlreadyInstalledVerified,
                )
            }
            KodexReconcileOutcome.Uninstalled,
            is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
            -> Unit
        }

        // Step 3 (OUTSIDE lock): stage a verified self-copy into the exclusive installation staging slot
        // while holding platform.holdStagingSlotLock(slot) across staging, manifest re-read, and commit.
        val runningEvidence = running.evidence
        if (runningEvidence is KodexRunningImageEvidence.Unavailable) {
            return KodexManagedInstallOnlyOutcome.Rejected(
                reason = KodexInstallationFailureReason.RunningImageMismatch,
                detail = "Running executable image evidence is unavailable: ${runningEvidence.reason}",
            )
        }
        val opener = request.selfExecutableOpener
            ?: kodexInstallSelfOpener()
            ?: return KodexManagedInstallOnlyOutcome.SelfExecutableSourceUnavailable(
                detail = "Running executable self-copy source is unavailable on this host.",
            )
        val selfSource = try {
            opener.openSelfExecutable()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return KodexManagedInstallOnlyOutcome.SelfExecutableSourceUnavailable(
                detail = "Failed to open running executable for self-copy: ${failure.safeClientAgentCause()}",
            )
        } ?: return KodexManagedInstallOnlyOutcome.SelfExecutableSourceUnavailable(
            detail = "Running executable self-copy source is unavailable on this host.",
        )

        val slot = try {
            when (val allocated = installation.prepareStagingSlot(layout, allowCreateDirectory = true)) {
                is KodexStagingSlotResult.Allocated -> allocated.slot
                is KodexStagingSlotResult.Ineligible -> {
                    selfSource.closeQuietly()
                    return KodexManagedInstallOnlyOutcome.Ineligible(allocated.reason, allocated.detail)
                }
                is KodexStagingSlotResult.Failed -> {
                    selfSource.closeQuietly()
                    return KodexManagedInstallOnlyOutcome.Failed(allocated.reason, allocated.detail)
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { selfSource.closeQuietly() }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) { selfSource.closeQuietly() }
            return KodexManagedInstallOnlyOutcome.Failed(
                reason = KodexInstallationFailureReason.StagingAllocationFailed,
                detail = "Failed to allocate staging slot: ${failure.safeClientAgentCause()}",
            )
        }

        val slotLock = try {
            platform.holdStagingSlotLock(slot)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                selfSource.closeQuietly()
                discardSlotQuietly(slot)
            }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                selfSource.closeQuietly()
                discardSlotQuietly(slot)
            }
            return KodexManagedInstallOnlyOutcome.Failed(
                reason = KodexInstallationFailureReason.StagingAllocationFailed,
                detail = "Failed to hold staging slot lock: ${failure.safeClientAgentCause()}",
            )
        }

        val heldSlot = HeldKodexStagingSlot(slot = slot, slotLock = slotLock)
        var releaseSlotOnExit = true
        val attestDisposition: Pair<KodexManagedInstallOnlyDisposition, Long> = try {
            val stageError = copyAndVerifySelfToSlot(
                source = selfSource,
                layout = layout,
                slot = slot,
                target = distTarget,
                expectedSize = manifestTarget.size,
                expectedSha256 = request.binarySha256,
            )
            if (stageError != null) {
                return stageError
            }

            // Step 4 (OUTSIDE lock): unconditional manifest re-fetch before entering the installation lock.
            val refreshedManifestPair: Pair<KodexDistributionManifest?, KodexManagedManifestCheckResult?> =
                withDistributionClient { client ->
                    when (
                        val recheck = client.fetchManifest(
                            source = distSource,
                            ifNoneMatch = null,
                            bypassCache = true,
                            budget = budget,
                        )
                    ) {
                        is KodexDistributionManifestResult.Available -> recheck.manifest to null
                        else -> null to recheck.toPublicManifestResult()
                    }
                }
            val refreshedManifest = refreshedManifestPair.first
            if (refreshedManifest == null) {
                return KodexManagedInstallOnlyOutcome.ManifestUnavailable(
                    result = refreshedManifestPair.second ?: KodexManagedManifestCheckResult.TransportError("Manifest unavailable."),
                )
            }
            val refreshedTarget = refreshedManifest.target(distTarget)
            if (!verifiedManifest.matchesCommitCandidate(refreshedManifest, distTarget)) {
                return KodexManagedInstallOnlyOutcome.SelfOriginMismatch(
                    detail = "Bound release origin manifest changed before commit (${refreshedManifest.version.raw}).",
                )
            }

            // Step 5 (short lock): commit fresh install through single installation transaction.
            val candidate = KodexVerifiedCandidate(
                transactionId = slot.transactionId,
                stagedFileName = slot.fileName,
                manifest = refreshedManifest.raw,
                target = refreshedTarget,
                sourceReleaseOrigin = binding.releaseOrigin,
                allowInsecureLoopback = binding.allowInsecureLoopback,
            )
            releaseSlotOnExit = false
            val freshOutcome = try {
                installation.commitFreshInstall(
                    layout = layout,
                    binding = binding,
                    candidate = candidate,
                    compiledVersion = request.compiledVersion,
                    requireRunningMatchesCandidate = true,
                    sharingRetryBudgetMs = request.sharingRetryBudgetMs,
                )
            } catch (busy: KodexInstallationLockBusyException) {
                releaseSlotOnExit = true
                return KodexManagedInstallOnlyOutcome.Busy(busy.message ?: "Installation lock is busy.")
            }

            when (freshOutcome) {
                is KodexInstallOutcome.Installed -> {
                    KodexManagedInstallOnlyDisposition.Installed to refreshedTarget.size
                }
                is KodexInstallOutcome.AlreadyInstalled -> {
                    releaseSlotOnExit = true
                    KodexManagedInstallOnlyDisposition.AlreadyInstalledVerified to refreshedTarget.size
                }
                is KodexInstallOutcome.ConsumeNewerInstalled -> {
                    releaseSlotOnExit = true
                    return KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                        detail = "Install directory already contains a newer installed version (${freshOutcome.installed.version}).",
                    )
                }
                is KodexInstallOutcome.Busy -> {
                    releaseSlotOnExit = true
                    return KodexManagedInstallOnlyOutcome.Busy(freshOutcome.detail)
                }
                is KodexInstallOutcome.Ineligible -> {
                    releaseSlotOnExit = true
                    return KodexManagedInstallOnlyOutcome.Ineligible(freshOutcome.reason, freshOutcome.detail)
                }
                is KodexInstallOutcome.Rejected -> {
                    releaseSlotOnExit = true
                    return KodexManagedInstallOnlyOutcome.Rejected(freshOutcome.reason, freshOutcome.detail)
                }
                is KodexInstallOutcome.Failed -> {
                    releaseSlotOnExit = true
                    return KodexManagedInstallOnlyOutcome.Failed(freshOutcome.reason, freshOutcome.detail)
                }
                is KodexInstallOutcome.RescueRequired -> {
                    return KodexManagedInstallOnlyOutcome.RescueRequired(
                        reason = freshOutcome.reason,
                        detail = freshOutcome.detail,
                        receipt = freshOutcome.receipt,
                    )
                }
            }
        } finally {
            withContext(NonCancellable) {
                heldSlot.releaseLockQuietly()
                if (releaseSlotOnExit) {
                    discardSlotQuietly(slot)
                }
            }
        }

        // Step 6 (short lock): reread both persisted receipt and official entry before emitting confirmation.
        return attestCommittedInstallOnlyInLock(
            layout = layout,
            request = request,
            binding = binding,
            expectedSize = attestDisposition.second,
            running = running,
            disposition = attestDisposition.first,
        )
    }

    private suspend fun claimOfficialUnboundDuringUpdate(
        request: KodexManagedUpdateRequest,
        distTarget: KodexDistributionTarget,
        budget: KodexDistributionBudgetWindow,
    ): KodexManagedUpdateOutcome {
        val officialBinding = KodexInstallationBinding.official()
        if (request.expectedBinding != null && request.expectedBinding != officialBinding) {
            return KodexManagedUpdateOutcome.Rejected(
                reason = KodexInstallationFailureReason.OriginBindingMismatch,
                detail = "Unbound official claim requires the official distribution binding.",
            )
        }
        val officialSource = KodexDistributionSource.official()
        val manifest: Pair<KodexDistributionManifest?, KodexManagedManifestCheckResult?> =
            withDistributionClient { client ->
                when (
                    val check = client.fetchManifest(
                        source = officialSource,
                        ifNoneMatch = null,
                        bypassCache = true,
                        budget = budget,
                    )
                ) {
                    is KodexDistributionManifestResult.Available -> check.manifest to null
                    else -> null to check.toPublicManifestResult()
                }
            }
        val verifiedManifest = manifest.first
            ?: return KodexManagedUpdateOutcome.ManifestUnavailable(
                result = manifest.second ?: KodexManagedManifestCheckResult.TransportError("Official manifest unavailable."),
            )
        val claim = try {
            installation.claimOfficialUnboundEntry(
                layout = request.layout,
                manifest = verifiedManifest.raw,
                target = verifiedManifest.target(distTarget),
                compiledVersion = request.compiledVersion,
            )
        } catch (busy: KodexInstallationLockBusyException) {
            return KodexManagedUpdateOutcome.Busy(
                detail = busy.message ?: "Installation lock is busy.",
                active = null,
            )
        }
        return when (claim) {
            is KodexClaimOutcome.Claimed -> {
                val active = claim.receipt.active
                    ?: return KodexManagedUpdateOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Claimed receipt is missing active artifact.",
                        receipt = claim.receipt,
                    )
                KodexManagedUpdateOutcome.AlreadyUpToDate(
                    installed = active,
                    receiptGeneration = claim.receipt.generation,
                    etag = verifiedManifest.etag,
                    claimedOfficialUnbound = true,
                )
            }
            is KodexClaimOutcome.AlreadyBound -> {
                val active = claim.receipt.active
                    ?: return KodexManagedUpdateOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Bound receipt is missing active artifact.",
                        receipt = claim.receipt,
                    )
                KodexManagedUpdateOutcome.AlreadyUpToDate(
                    installed = active,
                    receiptGeneration = claim.receipt.generation,
                    etag = verifiedManifest.etag,
                    claimedOfficialUnbound = false,
                )
            }
            is KodexClaimOutcome.Ineligible -> {
                KodexManagedUpdateOutcome.Ineligible(claim.reason, claim.detail)
            }
            is KodexClaimOutcome.ReinstallRequired -> {
                KodexManagedUpdateOutcome.ClaimReinstallRequired(claim.reason, claim.detail)
            }
            is KodexClaimOutcome.Failed -> {
                KodexManagedUpdateOutcome.Failed(claim.reason, claim.detail)
            }
        }
    }

    private suspend fun copyAndVerifySelfToSlot(
        source: CoroutineRawSource,
        layout: KodexInstallationLayout,
        slot: KodexStagingSlot,
        target: KodexDistributionTarget,
        expectedSize: Long,
        expectedSha256: String,
    ): KodexManagedInstallOnlyOutcome? {
        var sink: RawSink? = null
        try {
            val inspectedSlot = platform.inspectRegularFileInDirectory(
                installDir = slot.path.parent ?: layout.installDir,
                fileName = slot.fileName,
                expectedDirIdentity = slot.directoryIdentity,
                computeSha256 = false,
            )
            if (inspectedSlot !is KodexRegularFileInspection.Regular ||
                !inspectedSlot.ownerVerified ||
                inspectedSlot.fileIdentity.volumeId != slot.directoryIdentity.volumeId
            ) {
                return KodexManagedInstallOnlyOutcome.Failed(
                    reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                    detail = "Allocated staging slot failed pre-write regular-file and volume check.",
                )
            }
            val openedSink = withContext(Dispatchers.IO) {
                SystemFileSystem.sink(slot.path, append = false)
            }
            sink = openedSink
            val verifier = KodexDistributionBinaryVerifier(
                target = target,
                expectedSize = expectedSize,
                expectedSha256 = expectedSha256,
            )
            val readBuffer = Buffer()
            while (true) {
                currentCoroutineContext().ensureActive()
                val readCount = source.readAtMostTo(readBuffer, SelfCopyChunkBytes.toLong())
                if (readCount < 0L) break
                if (readCount == 0L) continue
                val chunk = readBuffer.readByteArray()
                if (!verifier.update(chunk, 0, chunk.size)) {
                    return KodexManagedInstallOnlyOutcome.SelfOriginMismatch(
                        detail = "Running executable exceeds manifest size ($expectedSize bytes).",
                    )
                }
                withContext(Dispatchers.IO) {
                    val out = Buffer()
                    out.write(chunk, 0, chunk.size)
                    openedSink.write(out, chunk.size.toLong())
                }
            }
            when (val verified = verifier.finish()) {
                is KodexDistributionVerificationResult.Failed -> {
                    return KodexManagedInstallOnlyOutcome.SelfOriginMismatch(verified.reason)
                }
                is KodexDistributionVerificationResult.Verified -> Unit
            }
            withContext(Dispatchers.IO) {
                openedSink.flush()
                openedSink.close()
            }
            sink = null
            platform.markExecutableAndSync(slot.path)
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return KodexManagedInstallOnlyOutcome.Failed(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "Failed while staging self-copy binary: ${failure.safeClientAgentCause()}",
            )
        } finally {
            withContext(NonCancellable) {
                sink?.closeQuietly()
                source.closeQuietly()
            }
        }
    }

    private suspend fun attestCommittedInstallOnlyInLock(
        layout: KodexInstallationLayout,
        request: KodexManagedInstallOnlyRequest,
        binding: KodexInstallationBinding,
        expectedSize: Long,
        running: KodexRunningImageIdentity,
        disposition: KodexManagedInstallOnlyDisposition,
    ): KodexManagedInstallOnlyOutcome {
        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexManagedInstallOnlyOutcome.Failed(
                    reason = KodexInstallationFailureReason.InstallationNotInitialized,
                    detail = "Installation directory absent during lock-held reread attestation.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexManagedInstallOnlyOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }
        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val rechecked = platform.inspectInstallation(canonicalLayout)
                    .effectiveEligibility(canonicalLayout.targetPlatform) as? KodexInstallationEligibility.Ready
                if (rechecked == null ||
                    rechecked.canonicalInstallDir != preReady.canonicalInstallDir ||
                    rechecked.directoryIdentity != preReady.directoryIdentity ||
                    rechecked.isOfficialDefaultDirectory != preReady.isOfficialDefaultDirectory ||
                    rechecked.liveMountId != preReady.liveMountId ||
                    rechecked.liveDeviceId != preReady.liveDeviceId
                ) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory identity changed during reread attestation.",
                    )
                }

                // Reread persisted receipt from disk under lock.
                val receiptRead = platform.readPrivateText(canonicalLayout.receiptPath, MaxKodexInstallationReceiptBytes)
                val receipt = when (receiptRead) {
                    is KodexPrivateTextRead.Content -> decodeKodexInstallationReceipt(receiptRead.text)
                    else -> null
                } ?: return@withInstallationLock KodexManagedInstallOnlyOutcome.RescueRequired(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Persisted installation receipt could not be reread and decoded under lock.",
                    receipt = null,
                )

                val structureError = validateReceiptStructure(
                    receipt = receipt,
                    layout = canonicalLayout,
                    directoryIdentity = rechecked.directoryIdentity,
                    isOfficialDefaultDirectory = rechecked.isOfficialDefaultDirectory,
                    linuxVolumeEvidence = rechecked.linuxVolumeEvidence,
                )
                if (structureError != null) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.RescueRequired(
                        reason = structureError.reason,
                        detail = structureError.detail,
                        receipt = receipt,
                    )
                }
                if (receipt.phase != KodexTransactionPhase.Committed || receipt.active == null) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Reread installation receipt is not in Committed phase.",
                        receipt = receipt,
                    )
                }
                if (receipt.binding() != binding) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.OriginBindingMismatch,
                        detail = "Existing installation binding (${receipt.releaseOrigin}) differs from requested (${binding.releaseOrigin}).",
                    )
                }
                val active = receipt.active
                if (active.version != request.applicationVersion ||
                    active.sha256 != request.binarySha256 ||
                    active.size != expectedSize
                ) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                        detail = "Installed entry (${active.version}, ${active.sha256}) does not match requested target (${request.applicationVersion}, ${request.binarySha256}).",
                    )
                }
                if (!runningMatchesCandidateContent(running, active)) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.Rejected(
                        reason = KodexInstallationFailureReason.RunningImageMismatch,
                        detail = "Running installer image identity does not match installed entry.",
                    )
                }

                // Reread official installed entry from disk with full SHA-256 under lock.
                val entry = platform.inspectRegularFileInDirectory(
                    installDir = canonicalLayout.installDir,
                    fileName = canonicalLayout.entryFileName,
                    expectedDirIdentity = rechecked.directoryIdentity,
                    expectedMountId = rechecked.liveMountId,
                    computeSha256 = true,
                )
                if (entry !is KodexRegularFileInspection.Regular ||
                    !entryMatchesArtifact(entry, active, rechecked, receipt.schemaVersion)
                ) {
                    return@withInstallationLock KodexManagedInstallOnlyOutcome.RescueRequired(
                        reason = KodexRescueReason.PostReplaceReadBackFailed,
                        detail = "Official entry reread verification failed under lock.",
                        receipt = receipt,
                    )
                }

                KodexManagedInstallOnlyOutcome.Verified(
                    KodexManagedInstallOnlyAttestation(
                        disposition = disposition,
                        installDirectory = request.installDirectory,
                        releaseOrigin = request.releaseOrigin,
                        applicationVersion = request.applicationVersion,
                        binarySha256 = request.binarySha256,
                        allowInsecureLoopback = request.allowInsecureLoopback,
                        receipt = receipt,
                        lockHeldAtVerification = true,
                        officialEntryRereadVerified = true,
                        receiptRereadVerified = true,
                    ),
                )
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexManagedInstallOnlyOutcome.Busy(busy.message ?: "Installation lock is busy.")
        }
    }

    private suspend fun <R> withDistributionClient(
        block: suspend (KodexDistributionClient) -> R,
    ): R = if (externalHttpClient != null) {
        block(KodexDistributionClient(http = externalHttpClient, budgets = budgets))
    } else {
        withKodexDistributionHttp(budgets = budgets, block = block)
    }

    private suspend fun discardSlotQuietly(slot: KodexStagingSlot) {
        runCatching { installation.releaseStagingSlot(slot) }
    }
}

private sealed interface StagedUpdateOutcome {
    data class Done(val outcome: KodexManagedUpdateOutcome) : StagedUpdateOutcome
    data class ReadyToCommit(
        val heldSlot: HeldKodexStagingSlot,
        val refreshedManifest: KodexDistributionManifest,
        val refreshedTarget: EnvironmentCliTarget,
        val transport: KodexDistributionTransport,
        val staticAttemptFailure: KodexDistributionAttemptFailure?,
    ) : StagedUpdateOutcome
}

private class HeldKodexStagingSlot(
    val slot: KodexStagingSlot,
    private var slotLock: AutoCloseable?,
) {
    suspend fun releaseLockQuietly() {
        val lock = slotLock ?: return
        slotLock = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { lock.close() }
        }
    }
}

private class InstallationStagingWritePort(
    private val installation: KodexInstallationService,
    private val platform: KodexInstallationPlatformPort,
    private val layout: KodexInstallationLayout,
    private val allowCreateDirectory: Boolean,
) : KodexDistributionWritePort<HeldKodexStagingSlot> {
    override suspend fun openExclusiveStage(expectedSize: Long): KodexDistributionWriteSession<HeldKodexStagingSlot> {
        val slot = when (val result = installation.prepareStagingSlot(layout, allowCreateDirectory)) {
            is KodexStagingSlotResult.Allocated -> result.slot
            is KodexStagingSlotResult.Ineligible -> {
                throw IOException("Installation directory ineligible (${result.reason}): ${result.detail}")
            }
            is KodexStagingSlotResult.Failed -> {
                throw IOException("Failed to allocate staging slot (${result.reason}): ${result.detail}")
            }
        }
        val slotLock = try {
            platform.holdStagingSlotLock(slot)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { runCatching { installation.releaseStagingSlot(slot) } }
            throw cancelled
        } catch (failure: Exception) {
            runCatching { installation.releaseStagingSlot(slot) }
            throw failure
        }
        val heldSlot = HeldKodexStagingSlot(slot = slot, slotLock = slotLock)
        val inspected = try {
            platform.inspectRegularFileInDirectory(
                installDir = slot.path.parent ?: layout.installDir,
                fileName = slot.fileName,
                expectedDirIdentity = slot.directoryIdentity,
                computeSha256 = false,
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                heldSlot.releaseLockQuietly()
                runCatching { installation.releaseStagingSlot(slot) }
            }
            throw cancelled
        } catch (failure: Exception) {
            heldSlot.releaseLockQuietly()
            runCatching { installation.releaseStagingSlot(slot) }
            throw failure
        }
        if (inspected !is KodexRegularFileInspection.Regular ||
            !inspected.ownerVerified ||
            inspected.fileIdentity.volumeId != slot.directoryIdentity.volumeId
        ) {
            heldSlot.releaseLockQuietly()
            runCatching { installation.releaseStagingSlot(slot) }
            throw IOException("Allocated staging slot failed regular-file or volume verification.")
        }
        val sink = try {
            withContext(Dispatchers.IO) {
                SystemFileSystem.sink(slot.path, append = false)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                heldSlot.releaseLockQuietly()
                runCatching { installation.releaseStagingSlot(slot) }
            }
            throw cancelled
        } catch (failure: Exception) {
            heldSlot.releaseLockQuietly()
            runCatching { installation.releaseStagingSlot(slot) }
            throw failure
        }
        return InstallationStagingWriteSession(
            heldSlot = heldSlot,
            sink = sink,
            platform = platform,
            installation = installation,
        )
    }
}

private class InstallationStagingWriteSession(
    private val heldSlot: HeldKodexStagingSlot,
    private val sink: RawSink,
    private val platform: KodexInstallationPlatformPort,
    private val installation: KodexInstallationService,
) : KodexDistributionWriteSession<HeldKodexStagingSlot> {
    private var closed: Boolean = false
    private var discarded: Boolean = false

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (closed || discarded) {
            throw IOException("Cannot write to closed or discarded staging session.")
        }
        if (length == 0) return
        val slice = buffer.copyOfRange(offset, offset + length)
        withContext(Dispatchers.IO) {
            val out = Buffer()
            out.write(slice, 0, slice.size)
            sink.write(out, slice.size.toLong())
        }
    }

    override suspend fun finish(): HeldKodexStagingSlot {
        if (discarded) throw IOException("Cannot finalize a discarded staging session.")
        if (!closed) {
            withContext(Dispatchers.IO) {
                sink.flush()
                sink.close()
            }
            closed = true
        }
        platform.markExecutableAndSync(heldSlot.slot.path)
        return heldSlot
    }

    override suspend fun discard() {
        if (discarded) return
        discarded = true
        var closeFailure: Throwable? = null
        if (!closed) {
            closed = true
            closeFailure = withContext(NonCancellable + Dispatchers.IO) {
                runCatching { sink.close() }.exceptionOrNull()
            }
        }
        heldSlot.releaseLockQuietly()
        val deleteResult = withContext(NonCancellable) {
            installation.releaseStagingSlot(heldSlot.slot)
        }
        if (deleteResult is KodexDeleteResult.Failed) {
            throw IOException(deleteResult.detail)
        }
        if (deleteResult is KodexDeleteResult.Busy) {
            throw IOException("Staging file busy during cleanup: ${deleteResult.detail}")
        }
        if (closeFailure != null) {
            throw IOException("Failed to close staging sink before discard.", closeFailure)
        }
    }
}

private fun KodexManagedDistributionBudgets.toInternalBudgets(): KodexDistributionBudgets =
    KodexDistributionBudgets(
        manifestTimeoutMillis = manifestTimeoutMillis,
        staticDownloadTimeoutMillis = staticDownloadTimeoutMillis,
        totalDownloadBudgetMillis = totalDownloadBudgetMillis,
        totalUpdateBudgetMillis = totalUpdateBudgetMillis,
        connectTimeoutMillis = connectTimeoutMillis,
    )

private fun KodexInstallationBinding.toDistributionSource(): KodexDistributionSource =
    if (kind == KodexInstallationKind.Official) {
        KodexDistributionSource.official()
    } else {
        KodexDistributionSource.fromBoundBackendUrl(
            boundBackendUrl = releaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
        )
    }

private fun KodexDistributionManifestResult.toPublicManifestResult(): KodexManagedManifestCheckResult =
    when (this) {
        is KodexDistributionManifestResult.Available -> KodexManagedManifestCheckResult.Available(
            manifest = manifest.raw,
            etag = manifest.etag,
        )
        is KodexDistributionManifestResult.NotModified -> KodexManagedManifestCheckResult.NotModified(etag)
        KodexDistributionManifestResult.NotFound -> KodexManagedManifestCheckResult.NotFound
        is KodexDistributionManifestResult.RedirectForbidden -> KodexManagedManifestCheckResult.RedirectForbidden(statusCode)
        is KodexDistributionManifestResult.HttpError -> KodexManagedManifestCheckResult.HttpError(
            statusCode = statusCode,
            retryAfterSeconds = retryAfterSeconds,
            retryable = retryable,
        )
        KodexDistributionManifestResult.TooLarge -> KodexManagedManifestCheckResult.TooLarge
        is KodexDistributionManifestResult.InvalidManifest -> KodexManagedManifestCheckResult.InvalidManifest(reason)
        KodexDistributionManifestResult.TimedOut -> KodexManagedManifestCheckResult.TimedOut
        is KodexDistributionManifestResult.TransportError -> KodexManagedManifestCheckResult.TransportError(reason)
    }

private fun KodexDistributionTransport.toPublicTransport(): KodexManagedDownloadTransport = when (this) {
    KodexDistributionTransport.StaticOss -> KodexManagedDownloadTransport.StaticOss
    KodexDistributionTransport.BackendOrigin -> KodexManagedDownloadTransport.BackendOrigin
}

private fun KodexDistributionDownloadFailureKind.toPublicFailureKind(): KodexManagedDownloadFailureKind = when (this) {
    KodexDistributionDownloadFailureKind.TimedOut -> KodexManagedDownloadFailureKind.TimedOut
    KodexDistributionDownloadFailureKind.RedirectForbidden -> KodexManagedDownloadFailureKind.RedirectForbidden
    KodexDistributionDownloadFailureKind.HttpError -> KodexManagedDownloadFailureKind.HttpError
    KodexDistributionDownloadFailureKind.InvalidResponse -> KodexManagedDownloadFailureKind.InvalidResponse
    KodexDistributionDownloadFailureKind.WireSizeExceeded -> KodexManagedDownloadFailureKind.WireSizeExceeded
    KodexDistributionDownloadFailureKind.DecodedSizeExceeded -> KodexManagedDownloadFailureKind.DecodedSizeExceeded
    KodexDistributionDownloadFailureKind.CorruptStream -> KodexManagedDownloadFailureKind.CorruptStream
    KodexDistributionDownloadFailureKind.SizeMismatch -> KodexManagedDownloadFailureKind.SizeMismatch
    KodexDistributionDownloadFailureKind.Sha256Mismatch -> KodexManagedDownloadFailureKind.Sha256Mismatch
    KodexDistributionDownloadFailureKind.InvalidExecutableHeader -> KodexManagedDownloadFailureKind.InvalidExecutableHeader
    KodexDistributionDownloadFailureKind.TransportError -> KodexManagedDownloadFailureKind.TransportError
    KodexDistributionDownloadFailureKind.LocalStorageError -> KodexManagedDownloadFailureKind.LocalStorageError
}

private fun KodexDistributionAttemptFailure.toPublicAttemptFailure(): KodexManagedAttemptFailure =
    KodexManagedAttemptFailure(
        transport = transport.toPublicTransport(),
        kind = kind.toPublicFailureKind(),
        reason = reason,
        httpStatus = httpStatus,
        retryAfterSeconds = retryAfterSeconds,
    )

private fun validateInstallOnlyRawFields(
    request: KodexManagedInstallOnlyRequest,
    osPlatform: OsPlatform,
): String? {
    val fields = listOf(
        "installDirectory" to request.installDirectory,
        "releaseOrigin" to request.releaseOrigin,
        "applicationVersion" to request.applicationVersion,
        "binarySha256" to request.binarySha256,
    )
    for ((name, value) in fields) {
        if (value.isEmpty()) return "$name must not be empty."
        if (value.startsWith('\uFEFF')) return "$name must not start with UTF-8 BOM."
        if (value.any { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }) {
            return "$name must not contain CR, LF, NUL, or ASCII control characters."
        }
    }
    if (osPlatform == OsPlatform.Windows) {
        val dir = request.installDirectory
        if (dir.startsWith("\\\\")) {
            return "Windows installDirectory must be a local drive path, not UNC."
        }
        val validDrive = dir.length > 3 &&
            (dir[0] in 'a'..'z' || dir[0] in 'A'..'Z') &&
            dir[1] == ':' &&
            dir[2] == '\\'
        if (!validDrive || dir.split('\\', '/').any { it == ".." }) {
            return "Windows installDirectory must be an absolute local drive path without '..' segments."
        }
    } else {
        val dir = request.installDirectory
        if (!dir.startsWith("/") || dir == "/" || dir.split('/').any { it == ".." }) {
            return "POSIX installDirectory must be an absolute non-root path without '..' segments."
        }
    }
    if (KodexSemVer.parseOrNull(request.applicationVersion) == null) {
        return "applicationVersion must be a strict X.Y.Z version tuple."
    }
    if (KodexSemVer.parseOrNull(request.compiledVersion) == null) {
        return "compiledVersion must be a strict X.Y.Z version tuple."
    }
    if (request.applicationVersion != request.compiledVersion) {
        return "applicationVersion (${request.applicationVersion}) must match compiledVersion (${request.compiledVersion})."
    }
    if (!isValidKodexSha256(request.binarySha256)) {
        return "binarySha256 must be 64 lowercase hexadecimal characters."
    }
    return null
}

private fun resolveInstallOnlyBinding(request: KodexManagedInstallOnlyRequest): KodexInstallationBinding? {
    val endpoint = runCatching {
        validateBackendEndpoint(
            rawUrl = request.releaseOrigin,
            allowInsecureLoopback = request.allowInsecureLoopback,
            stripAgentConnectSuffix = false,
        )
    }.getOrNull() ?: return null
    if (endpoint.httpBaseUrl != request.releaseOrigin) return null
    if (request.allowInsecureLoopback) {
        val isLoopback = endpoint.host == "localhost" || endpoint.host == "127.0.0.1" || endpoint.host == "[::1]"
        if (!isLoopback || request.releaseOrigin == OfficialKodexBackendOrigin) return null
    }
    return if (request.releaseOrigin == OfficialKodexBackendOrigin) {
        KodexInstallationBinding.official()
    } else {
        runCatching {
            KodexInstallationBinding.customSelfHosted(
                rawReleaseOrigin = request.releaseOrigin,
                allowInsecureLoopback = request.allowInsecureLoopback,
            )
        }.getOrNull()
    }
}

private suspend fun CoroutineRawSource.closeQuietly() {
    runCatching { close() }
}

private suspend fun RawSink.closeQuietly() {
    withContext(Dispatchers.IO) {
        runCatching { close() }
    }
}
