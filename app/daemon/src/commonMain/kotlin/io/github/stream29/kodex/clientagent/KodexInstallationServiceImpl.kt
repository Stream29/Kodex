@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentCliTargetLabels
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.environmentCliBinaryPath
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock
import kotlin.uuid.Uuid

@OptIn(ExperimentalSerializationApi::class)
private val KodexInstallationReceiptJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
    isLenient = false
    exceptionsWithDebugInfo = false
}

private val RequiredManifestTargetSet: Set<String> = EnvironmentCliTargetLabels.toSet()

private const val LinuxExt4VolumeDomainLabel: String = "linux-ext4"
private const val LegacyV1VolumeDomainFallback: String = "legacy-v1"
private const val MaxDistinctTxIdAttempts: Int = 4

public actual fun createKodexInstallationService(
    platform: KodexInstallationPlatformPort,
    nowEpochMillis: (() -> Long)?,
    randomTransactionId: (() -> String)?,
): KodexInstallationService = DefaultKodexInstallationService(
    platform = platform,
    nowEpochMillis = nowEpochMillis ?: { Clock.System.now().toEpochMilliseconds() },
    randomTransactionId = randomTransactionId ?: { Uuid.random().toString().replace("-", "").lowercase() },
)

public actual fun encodeKodexInstallationReceipt(receipt: KodexInstallationReceipt): String =
    KodexInstallationReceiptJson.encodeToString(KodexInstallationReceipt.serializer(), receipt)

public actual fun decodeKodexInstallationReceipt(json: String): KodexInstallationReceipt? = try {
    KodexInstallationReceiptJson.decodeFromString(KodexInstallationReceipt.serializer(), json)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal class DefaultKodexInstallationService(
    private val platform: KodexInstallationPlatformPort,
    private val nowEpochMillis: () -> Long,
    private val randomTransactionId: () -> String,
) : KodexInstallationService {

    override fun resolveLayout(
        explicitInstallDir: Path?,
        targetPlatform: String,
        env: (String) -> String?,
    ): KodexInstallationLayout? {
        if (targetPlatform !in RequiredManifestTargetSet) return null
        val dir = explicitInstallDir ?: platform.resolveOfficialDefaultDir(env) ?: return null
        return KodexInstallationLayout(installDir = dir, targetPlatform = targetPlatform)
    }

    override suspend fun inspectStatus(
        layout: KodexInstallationLayout,
        compiledVersion: String,
    ): KodexInstallationStatusSnapshot {
        val inspection = platform.inspectInstallation(layout)
        val effectiveEligibility = inspection.effectiveEligibility(layout.targetPlatform)
        val running = platform.inspectRunningImage(compiledVersion)
        val effectiveLayout = when (effectiveEligibility) {
            is KodexInstallationEligibility.Ready -> layout.withCanonicalInstallDir(effectiveEligibility.canonicalInstallDir)
            is KodexInstallationEligibility.Creatable -> layout.withCanonicalInstallDir(effectiveEligibility.canonicalInstallDir)
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> layout
        }

        val readyEligibility = effectiveEligibility as? KodexInstallationEligibility.Ready
        val entry = if (readyEligibility != null) {
            inspectFileInDirectory(
                canonicalInstallDir = readyEligibility.canonicalInstallDir,
                fileName = effectiveLayout.entryFileName,
                ready = readyEligibility,
                computeSha256 = true,
            )
        } else {
            platform.inspectRegularFile(effectiveLayout.entryPath, computeSha256 = true)
        }
        val receiptRead = platform.readPrivateText(effectiveLayout.receiptPath, MaxKodexInstallationReceiptBytes)

        var rescueDetail: String? = null
        var resolvedDomain: VerifiedVolumeDomain? = null
        var volumeDomain: String? = null
        var crossDeviceChangeGuaranteed: Boolean? = null

        val receiptStatus: KodexReceiptStatus = when (receiptRead) {
            KodexPrivateTextRead.Absent -> {
                val (domainLabel, guaranteed) = inferUnboundVolumeStatus(readyEligibility, effectiveLayout.targetPlatform)
                volumeDomain = domainLabel
                crossDeviceChangeGuaranteed = guaranteed
                KodexReceiptStatus.Absent
            }
            is KodexPrivateTextRead.Content -> {
                val decoded = decodeKodexInstallationReceipt(receiptRead.text)
                if (decoded == null) {
                    val message = "Installation receipt JSON is malformed or contains unknown fields."
                    rescueDetail = message
                    KodexReceiptStatus.CorruptOrInvalid(message)
                } else {
                    classifyReceiptForStatus(
                        receipt = decoded,
                        layout = effectiveLayout,
                        eligibility = effectiveEligibility,
                    ).also { classified ->
                        rescueDetail = classified.rescueDetail
                        resolvedDomain = classified.domain
                        volumeDomain = classified.volumeDomain
                        crossDeviceChangeGuaranteed = classified.crossDeviceChangeGuaranteed
                    }.status
                }
            }
            is KodexPrivateTextRead.Invalid -> {
                val message = "Installation receipt file is invalid (${receiptRead.reason}): ${receiptRead.detail}"
                rescueDetail = message
                KodexReceiptStatus.CorruptOrInvalid(message)
            }
            is KodexPrivateTextRead.TooLarge -> {
                val message = "Installation receipt exceeds ${receiptRead.maxBytes} bytes."
                rescueDetail = message
                KodexReceiptStatus.CorruptOrInvalid(message)
            }
            is KodexPrivateTextRead.Failed -> {
                val message = "Failed to read installation receipt: ${receiptRead.detail}"
                rescueDetail = message
                KodexReceiptStatus.CorruptOrInvalid(message)
            }
        }

        val validReceipt = (receiptStatus as? KodexReceiptStatus.Valid)?.receipt
        val requiresReconciliation = validReceipt != null && validReceipt.phase != KodexTransactionPhase.Committed

        val committedActive = validReceipt?.takeIf { it.phase == KodexTransactionPhase.Committed }?.active
        if (rescueDetail == null && committedActive != null) {
            val regularEntry = entry as? KodexRegularFileInspection.Regular
            if (regularEntry == null || !entryMatchesArtifactInDomain(regularEntry, committedActive, resolvedDomain)) {
                rescueDetail = "Installed entry does not match committed receipt active artifact."
            }
        }
        if (rescueDetail == null && entry is KodexRegularFileInspection.Invalid &&
            entry.reason != KodexEligibilityRejectionReason.TransientIoFailure
        ) {
            rescueDetail = "Entry file is invalid (${entry.reason}): ${entry.detail}"
        }

        val runningMatchesInstalled: Boolean? = if (
            committedActive != null &&
            entry is KodexRegularFileInspection.Regular &&
            rescueDetail == null
        ) {
            runningMatchesArtifactInDomain(running, committedActive, entry, resolvedDomain)
        } else {
            null
        }

        return KodexInstallationStatusSnapshot(
            layout = effectiveLayout,
            eligibility = effectiveEligibility,
            entry = entry,
            running = running,
            receiptStatus = receiptStatus,
            runningMatchesInstalled = runningMatchesInstalled,
            requiresReconciliation = requiresReconciliation,
            requiresRescue = rescueDetail != null,
            rescueDetail = rescueDetail,
            lastRescueBackup = validReceipt?.lastRescueBackup,
            retiredBackupCount = validReceipt?.retiredBackups?.size ?: 0,
            volumeDomain = volumeDomain,
            crossDeviceChangeGuaranteed = crossDeviceChangeGuaranteed,
        )
    }

    override suspend fun prepareStagingSlot(
        layout: KodexInstallationLayout,
        allowCreateDirectory: Boolean,
    ): KodexStagingSlotResult {
        val inspection = platform.inspectInstallation(layout)
        val ready: KodexInstallationEligibility.Ready = when (val eligibility = inspection.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                if (!allowCreateDirectory) {
                    return KodexStagingSlotResult.Failed(
                        reason = KodexInstallationFailureReason.InstallationNotInitialized,
                        detail = "Installation directory does not exist and directory creation was not permitted.",
                    )
                }
                when (val ensured = platform.ensureInstallDirectory(layout)) {
                    is KodexInstallationEligibility.Ready -> ensured
                    is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                        return KodexStagingSlotResult.Ineligible(ensured.reason, ensured.detail)
                    }
                    is KodexInstallationEligibility.Creatable -> {
                        return KodexStagingSlotResult.Failed(
                            reason = KodexInstallationFailureReason.StagingAllocationFailed,
                            detail = "Installation directory still absent after creation attempt.",
                        )
                    }
                }
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexStagingSlotResult.Ineligible(eligibility.reason, eligibility.detail)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(ready.canonicalInstallDir)
        val baselineGeneration = readBaselineGenerationUnchecked(canonicalLayout, ready)
        val txId = randomTransactionId()
        if (!isValidKodexTransactionId(txId)) {
            return KodexStagingSlotResult.Failed(
                reason = KodexInstallationFailureReason.StagingAllocationFailed,
                detail = "Transaction ID generator returned invalid 32-hex identifier.",
            )
        }
        val fileName = kodexStagingFileName(txId)
        val createdPath = try {
            platform.createExclusiveStagingFile(ready.canonicalInstallDir, fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return KodexStagingSlotResult.Failed(
                reason = KodexInstallationFailureReason.StagingAllocationFailed,
                detail = e.message ?: "Failed to create exclusive staging file.",
            )
        }

        return KodexStagingSlotResult.Allocated(
            KodexStagingSlot(
                transactionId = txId,
                fileName = fileName,
                path = createdPath,
                directoryIdentity = ready.directoryIdentity,
                baselineGeneration = baselineGeneration,
            ),
        )
    }

    override suspend fun releaseStagingSlot(slot: KodexStagingSlot): KodexDeleteResult {
        if (!isOwnedKodexStagingFileName(slot.fileName)) {
            return KodexDeleteResult.Failed("Refusing to delete non-staging filename: ${slot.fileName}")
        }
        val parent = slot.path.parent
        return if (parent != null) {
            platform.trySweepUnreferencedStagingFile(parent, slot.fileName)
        } else {
            platform.deleteOwnedFile(slot.path)
        }
    }

    override suspend fun reconcile(layout: KodexInstallationLayout): KodexReconcileOutcome {
        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> return KodexReconcileOutcome.Uninstalled
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexReconcileOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }
        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val lockedReady = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexReconcileOutcome.Ineligible(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory eligibility, identity, or mount changed after lock acquisition.",
                    )
                reconcileInLockDetailed(canonicalLayout, lockedReady).toPublicOutcome()
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexReconcileOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = busy.message ?: "Installation lock is currently busy.",
            )
        }
    }

    override suspend fun claimOfficialUnboundEntry(
        layout: KodexInstallationLayout,
        manifest: EnvironmentCliManifest,
        target: EnvironmentCliTarget,
        compiledVersion: String,
    ): KodexClaimOutcome {
        val officialBinding = KodexInstallationBinding.official()
        val manifestError = validateManifestAndTarget(
            manifest = manifest,
            target = target,
            targetPlatform = layout.targetPlatform,
            binding = officialBinding,
        )
        if (manifestError != null) {
            return KodexClaimOutcome.ReinstallRequired(
                reason = KodexClaimRejectionReason.InvalidManifest,
                detail = manifestError,
            )
        }

        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexClaimOutcome.ReinstallRequired(
                    reason = KodexClaimRejectionReason.EntryAbsent,
                    detail = "Official installation directory does not exist.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexClaimOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }
        if (!preReady.isOfficialDefaultDirectory) {
            return KodexClaimOutcome.ReinstallRequired(
                reason = KodexClaimRejectionReason.NotOfficialDefaultPath,
                detail = "Only an unbound executable at the official default installation path can be claimed.",
            )
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexClaimOutcome.Ineligible(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory or mount changed after lock acquisition.",
                    )
                if (!ready.isOfficialDefaultDirectory) {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.NotOfficialDefaultPath,
                        detail = "Locked installation directory is not the official default path.",
                    )
                }

                when (val receiptState = loadAndValidateReceiptInLock(canonicalLayout, ready)) {
                    is LoadedReceipt.Valid -> {
                        val receipt = receiptState.receipt
                        if (receipt.phase == KodexTransactionPhase.Committed &&
                            receipt.installationKind == KodexInstallationKind.Official &&
                            receipt.releaseOrigin == OfficialKodexBackendOrigin &&
                            !receipt.allowInsecureLoopback
                        ) {
                            val existingActive = receipt.active
                            val existingEntry = inspectFileInDirectory(
                                canonicalInstallDir = ready.canonicalInstallDir,
                                fileName = canonicalLayout.entryFileName,
                                ready = ready,
                                computeSha256 = true,
                            )
                            if (existingActive != null &&
                                existingEntry is KodexRegularFileInspection.Regular &&
                                entryMatchesArtifactInDomain(existingEntry, existingActive, receiptState.domain)
                            ) {
                                return@withInstallationLock KodexClaimOutcome.AlreadyBound(receipt)
                            }
                            return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                                reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                                detail = "Existing official installation receipt does not match on-disk entry.",
                            )
                        }
                        if (receipt.phase != KodexTransactionPhase.Committed) {
                            return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                                reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                                detail = "Installation has an unsettled transaction (${receipt.phase}).",
                            )
                        }
                        return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                            reason = KodexClaimRejectionReason.BindingConflict,
                            detail = "Installation is already bound to ${receipt.releaseOrigin}.",
                        )
                    }
                    is LoadedReceipt.UnsupportedSchema -> {
                        return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                            reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                            detail = receiptState.detail,
                        )
                    }
                    is LoadedReceipt.VolumeEvidenceUnavailable -> {
                        return@withInstallationLock if (receiptState.transient) {
                            KodexClaimOutcome.Ineligible(
                                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                                detail = receiptState.detail,
                            )
                        } else {
                            KodexClaimOutcome.ReinstallRequired(
                                reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                                detail = receiptState.detail,
                            )
                        }
                    }
                    is LoadedReceipt.TransientIo -> {
                        return@withInstallationLock KodexClaimOutcome.Ineligible(
                            reason = KodexEligibilityRejectionReason.TransientIoFailure,
                            detail = receiptState.detail,
                        )
                    }
                    is LoadedReceipt.Rescue -> {
                        return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                            reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                            detail = receiptState.detail,
                        )
                    }
                    LoadedReceipt.Absent -> Unit
                }

                val selectedDomain = when (val selection = selectDomainForNewReceipt(ready, canonicalLayout.targetPlatform)) {
                    is NewInstallDomainSelection.Selected -> selection
                    is NewInstallDomainSelection.Rejected -> {
                        return@withInstallationLock KodexClaimOutcome.Ineligible(selection.reason, selection.detail)
                    }
                }

                val dirNames = safeListDirectoryNames(ready.canonicalInstallDir)
                    ?: return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.UnsettledArtifactsPresent,
                        detail = "Unable to enumerate installation directory to verify absence of unsettled artifacts.",
                    )
                val unsettled = dirNames.filter { isOwnedKodexBackupFileName(it) || isOwnedKodexStagingFileName(it) }
                if (unsettled.isNotEmpty()) {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.UnsettledArtifactsPresent,
                        detail = "Unsettled installation artifacts are present: ${unsettled.joinToString(", ")}.",
                    )
                }

                val entry = when (
                    val inspected = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = canonicalLayout.entryFileName,
                        ready = ready,
                        computeSha256 = true,
                    )
                ) {
                    KodexRegularFileInspection.Absent -> {
                        return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                            reason = KodexClaimRejectionReason.EntryAbsent,
                            detail = "Official entry executable is absent.",
                        )
                    }
                    is KodexRegularFileInspection.Invalid -> {
                        return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                            reason = KodexClaimRejectionReason.EntryVersionOrDigestMismatch,
                            detail = "Official entry file is invalid (${inspected.reason}): ${inspected.detail}",
                        )
                    }
                    is KodexRegularFileInspection.Regular -> inspected
                }

                val projectedEntryIdentity = projectFileIdentity(
                    liveFile = entry.fileIdentity,
                    liveMountId = entry.liveMountId,
                    liveDeviceId = entry.liveDeviceId,
                    domain = selectedDomain.domain,
                )
                if (projectedEntryIdentity == null ||
                    !entry.ownerVerified ||
                    !entry.isExecutable ||
                    entry.size != target.size ||
                    entry.sha256 != target.sha256
                ) {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.EntryVersionOrDigestMismatch,
                        detail = "Unbound official entry does not match current official manifest size, digest, volume, ownership, or executable mode.",
                    )
                }

                val activeArtifact = KodexInstalledArtifact(
                    version = manifest.version,
                    businessProtocol = manifest.businessProtocol,
                    sha256 = target.sha256,
                    size = target.size,
                    fileIdentity = projectedEntryIdentity,
                    imageEvidence = entry.imageEvidence,
                )

                val running = platform.inspectRunningImage(compiledVersion)
                if (!runningMatchesArtifactInDomain(running, activeArtifact, entry, selectedDomain.domain)) {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.RunningImageMismatch,
                        detail = "Running executable identity does not match the official entry being claimed.",
                    )
                }

                val txId = randomTransactionId()
                if (!isValidKodexTransactionId(txId)) {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                        detail = "Transaction ID generator returned an invalid identifier.",
                    )
                }

                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexClaimOutcome.Ineligible(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory or mount changed before persisting claimed receipt.",
                    )
                }

                val claimedReceipt = KodexInstallationReceipt(
                    schemaVersion = selectedDomain.schemaVersion,
                    installationKind = KodexInstallationKind.Official,
                    directoryIdentity = selectedDomain.domain.persistedDirectoryIdentity,
                    entryFileName = canonicalLayout.entryFileName,
                    targetPlatform = canonicalLayout.targetPlatform,
                    releaseOrigin = OfficialKodexBackendOrigin,
                    allowInsecureLoopback = false,
                    generation = 1L,
                    phase = KodexTransactionPhase.Committed,
                    transactionId = txId,
                    active = activeArtifact,
                    pending = null,
                    lastRescueBackup = null,
                    retiredBackups = emptyList(),
                    updatedAtEpochMs = nowEpochMillis(),
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, claimedReceipt)) {
                    return@withInstallationLock KodexClaimOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Failed to persist claimed official installation receipt.",
                    )
                }
                KodexClaimOutcome.Claimed(claimedReceipt)
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexClaimOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = busy.message ?: "Installation lock is currently busy.",
            )
        }
    }

    override suspend fun commitFreshInstall(
        layout: KodexInstallationLayout,
        binding: KodexInstallationBinding,
        candidate: KodexVerifiedCandidate,
        compiledVersion: String,
        requireRunningMatchesCandidate: Boolean,
        sharingRetryBudgetMs: Long,
    ): KodexInstallOutcome {
        if (sharingRetryBudgetMs < 0L) {
            return KodexInstallOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "sharingRetryBudgetMs must be non-negative: $sharingRetryBudgetMs",
            )
        }
        val candidateError = validateCandidateAgainstBinding(candidate, layout.targetPlatform, binding)
        if (candidateError != null) {
            return KodexInstallOutcome.Rejected(candidateError.reason, candidateError.detail)
        }

        val preLockInspection = platform.inspectInstallation(layout)
        val preReady: KodexInstallationEligibility.Ready = when (val eligibility = preLockInspection.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> {
                if (binding.kind == KodexInstallationKind.CustomSelfHosted && eligibility.isOfficialDefaultDirectory) {
                    return KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                        detail = "Self-hosted installation must use an explicit private directory and cannot occupy the official default path.",
                    )
                }
                eligibility
            }
            is KodexInstallationEligibility.Creatable -> {
                if (binding.kind == KodexInstallationKind.CustomSelfHosted && eligibility.isOfficialDefaultDirectory) {
                    return KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                        detail = "Self-hosted installation must use an explicit private directory and cannot occupy the official default path.",
                    )
                }
                when (val ensured = platform.ensureInstallDirectory(layout)) {
                    is KodexInstallationEligibility.Ready -> ensured
                    is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                        return KodexInstallOutcome.Ineligible(ensured.reason, ensured.detail)
                    }
                    is KodexInstallationEligibility.Creatable -> {
                        return KodexInstallOutcome.Failed(
                            reason = KodexInstallationFailureReason.StagingAllocationFailed,
                            detail = "Installation directory still absent after creation attempt.",
                        )
                    }
                }
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexInstallOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory eligibility, identity, or mount changed after lock acquisition.",
                    )
                if (binding.kind == KodexInstallationKind.CustomSelfHosted && ready.isOfficialDefaultDirectory) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                        detail = "Self-hosted installation cannot occupy the official default path.",
                    )
                }

                val selectedDomain = when (val selection = selectDomainForNewReceipt(ready, canonicalLayout.targetPlatform)) {
                    is NewInstallDomainSelection.Selected -> selection
                    is NewInstallDomainSelection.Rejected -> {
                        return@withInstallationLock KodexInstallOutcome.Ineligible(selection.reason, selection.detail)
                    }
                }

                // Re-verify inside lock that entry, receipt, and recoverable/backup artifacts are all absent.
                when (
                    val existingEntry = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = canonicalLayout.entryFileName,
                        ready = ready,
                        computeSha256 = false,
                    )
                ) {
                    KodexRegularFileInspection.Absent -> Unit
                    is KodexRegularFileInspection.Regular -> {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                            detail = "Fresh install requires entry ${canonicalLayout.entryFileName} to be absent; existing regular file found.",
                        )
                    }
                    is KodexRegularFileInspection.Invalid -> {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                            detail = "Fresh install requires entry ${canonicalLayout.entryFileName} to be absent; existing invalid entry (${existingEntry.reason}).",
                        )
                    }
                }

                when (platform.readPrivateText(canonicalLayout.receiptPath, MaxKodexInstallationReceiptBytes)) {
                    KodexPrivateTextRead.Absent -> Unit
                    is KodexPrivateTextRead.Content,
                    is KodexPrivateTextRead.Invalid,
                    is KodexPrivateTextRead.TooLarge,
                    is KodexPrivateTextRead.Failed,
                    -> {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.FreshInstallReceiptAlreadyExists,
                            detail = "Fresh install requires receipt $KodexInstallationReceiptFileName to be absent.",
                        )
                    }
                }

                val dirNames = safeListDirectoryNames(ready.canonicalInstallDir)
                    ?: return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.FreshInstallRecoverableArtifactsPresent,
                        detail = "Unable to enumerate installation directory inside lock.",
                    )
                val blockingArtifacts = dirNames.filter { name ->
                    isOwnedKodexBackupFileName(name) ||
                        (isOwnedKodexStagingFileName(name) && name != candidate.stagedFileName)
                }
                if (blockingArtifacts.isNotEmpty()) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.FreshInstallRecoverableArtifactsPresent,
                        detail = "Fresh install rejected because backup or foreign staging artifacts exist: ${blockingArtifacts.joinToString(", ")}.",
                    )
                }

                val stagedPath = canonicalLayout.stagedPath(candidate.stagedFileName)
                val verifiedStaged = verifyStagedFileInLock(
                    canonicalLayout = canonicalLayout,
                    ready = ready,
                    stagedFileName = candidate.stagedFileName,
                    domain = selectedDomain.domain,
                    liveEntryIdentity = null,
                    target = candidate.target,
                ) ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                    detail = "Staged binary failed in-lock regular-file, volume, mount, permission, executable, size, or SHA-256 verification.",
                )

                val targetArtifact = KodexInstalledArtifact(
                    version = candidate.manifest.version,
                    businessProtocol = candidate.manifest.businessProtocol,
                    sha256 = candidate.target.sha256,
                    size = candidate.target.size,
                    fileIdentity = verifiedStaged.projectedIdentity,
                    imageEvidence = verifiedStaged.regular.imageEvidence,
                )

                if (requireRunningMatchesCandidate) {
                    val running = platform.inspectRunningImage(compiledVersion)
                    if (!runningMatchesCandidateContent(running, targetArtifact)) {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.RunningImageMismatch,
                            detail = "Running installer image identity does not match the verified fresh-install candidate.",
                        )
                    }
                }

                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory or mount changed before persisting FreshStaging receipt.",
                    )
                }

                val now = nowEpochMillis()
                val stagingReceipt = KodexInstallationReceipt(
                    schemaVersion = selectedDomain.schemaVersion,
                    installationKind = binding.kind,
                    directoryIdentity = selectedDomain.domain.persistedDirectoryIdentity,
                    entryFileName = canonicalLayout.entryFileName,
                    targetPlatform = canonicalLayout.targetPlatform,
                    releaseOrigin = binding.releaseOrigin,
                    allowInsecureLoopback = binding.allowInsecureLoopback,
                    generation = 1L,
                    phase = KodexTransactionPhase.FreshStaging,
                    transactionId = candidate.transactionId,
                    active = null,
                    pending = KodexPendingTransaction(
                        transactionId = candidate.transactionId,
                        stagedFileName = candidate.stagedFileName,
                        target = targetArtifact,
                        previous = null,
                        backupFileName = null,
                        startedAtEpochMs = now,
                    ),
                    lastRescueBackup = null,
                    retiredBackups = emptyList(),
                    updatedAtEpochMs = now,
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, stagingReceipt)) {
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Failed to persist FreshStaging installation receipt.",
                    )
                }

                val replaceFailure: ReplaceFailure? = when (
                    val replaceResult = platform.atomicReplaceFile(stagedPath, canonicalLayout.entryPath, sharingRetryBudgetMs)
                ) {
                    KodexAtomicReplaceResult.Replaced -> null
                    is KodexAtomicReplaceResult.Busy -> ReplaceFailure(isBusy = true, detail = replaceResult.detail)
                    is KodexAtomicReplaceResult.Failed -> ReplaceFailure(isBusy = false, detail = replaceResult.detail)
                }
                if (replaceFailure != null) {
                    val afterEntry = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = canonicalLayout.entryFileName,
                        ready = ready,
                        computeSha256 = true,
                    )
                    if (afterEntry is KodexRegularFileInspection.Regular &&
                        entryMatchesArtifactInDomain(afterEntry, targetArtifact, selectedDomain.domain)
                    ) {
                        // Rename completed despite ambiguous status; fall through to read-back commit.
                    } else if (afterEntry is KodexRegularFileInspection.Absent) {
                        val receiptDeleted = platform.deleteOwnedFile(canonicalLayout.receiptPath)
                        if (receiptDeleted is KodexDeleteResult.Deleted || receiptDeleted is KodexDeleteResult.AlreadyAbsent) {
                            platform.trySweepUnreferencedStagingFile(ready.canonicalInstallDir, candidate.stagedFileName)
                            return@withInstallationLock if (replaceFailure.isBusy) {
                                KodexInstallOutcome.Busy(detail = replaceFailure.detail, active = null)
                            } else {
                                KodexInstallOutcome.Failed(
                                    reason = KodexInstallationFailureReason.AtomicReplaceFailed,
                                    detail = replaceFailure.detail,
                                )
                            }
                        }
                        return@withInstallationLock KodexInstallOutcome.RescueRequired(
                            reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                            detail = "Fresh install failed before replace and uncommitted receipt could not be removed.",
                            receipt = stagingReceipt,
                        )
                    } else {
                        return@withInstallationLock KodexInstallOutcome.RescueRequired(
                            reason = KodexRescueReason.UnexpectedEntryAfterFailedReplace,
                            detail = "Entry is in an unexpected state after failed fresh install replace.",
                            receipt = stagingReceipt,
                        )
                    }
                }

                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexInstallOutcome.RescueRequired(
                        reason = KodexRescueReason.PostReplaceReadBackFailed,
                        detail = "Installation directory or mount changed during fresh install replacement.",
                        receipt = stagingReceipt,
                    )
                }

                val readBack = inspectFileInDirectory(
                    canonicalInstallDir = ready.canonicalInstallDir,
                    fileName = canonicalLayout.entryFileName,
                    ready = ready,
                    computeSha256 = true,
                )
                val projectedReadBack = (readBack as? KodexRegularFileInspection.Regular)?.let {
                    projectFileIdentity(it.fileIdentity, it.liveMountId, it.liveDeviceId, selectedDomain.domain)
                }
                if (readBack !is KodexRegularFileInspection.Regular ||
                    projectedReadBack == null ||
                    !entryMatchesArtifactInDomain(readBack, targetArtifact, selectedDomain.domain)
                ) {
                    return@withInstallationLock KodexInstallOutcome.RescueRequired(
                        reason = KodexRescueReason.PostReplaceReadBackFailed,
                        detail = "Post-install read-back verification failed for ${canonicalLayout.entryFileName}.",
                        receipt = stagingReceipt,
                    )
                }

                val committedArtifact = targetArtifact.copy(
                    fileIdentity = projectedReadBack,
                    imageEvidence = readBack.imageEvidence ?: targetArtifact.imageEvidence,
                )
                val committedReceipt = stagingReceipt.copy(
                    phase = KodexTransactionPhase.Committed,
                    active = committedArtifact,
                    pending = null,
                    updatedAtEpochMs = nowEpochMillis(),
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committedReceipt)) {
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Entry verified on disk, but persisting Committed receipt failed; next reconcile will finalize.",
                    )
                }
                KodexInstallOutcome.Installed(receipt = committedReceipt, previous = null)
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexInstallOutcome.Busy(detail = busy.message ?: "Installation lock is currently busy.", active = null)
        }
    }

    override suspend fun commitUpdate(
        layout: KodexInstallationLayout,
        candidate: KodexVerifiedCandidate,
        compiledVersion: String,
        expectedGeneration: Long?,
        sharingRetryBudgetMs: Long,
    ): KodexInstallOutcome {
        if (sharingRetryBudgetMs < 0L) {
            return KodexInstallOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "sharingRetryBudgetMs must be non-negative: $sharingRetryBudgetMs",
            )
        }

        val preLockInspection = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLockInspection.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InstallationNotInitialized,
                    detail = "Installation directory does not exist; run fresh install first.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexInstallOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory eligibility, identity, or mount changed after lock acquisition.",
                    )

                val reconciled = reconcileInLockDetailed(canonicalLayout, ready)
                val (receipt, liveEntry, domain) = when (reconciled) {
                    is ReconcileDetailed.Healthy -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredCommitted -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredRolledBack -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    ReconcileDetailed.Uninstalled,
                    is ReconcileDetailed.RecoveredRolledBackToUninstalled,
                    -> {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.InstallationNotInitialized,
                            detail = "No committed installation exists; fresh install is required.",
                        )
                    }
                    is ReconcileDetailed.UnboundEntry -> {
                        return@withInstallationLock KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.UnboundEntryRequiresClaimOrReinstall,
                            detail = "Existing entry has no installation receipt; claim official entry or migrate separately.",
                        )
                    }
                    is ReconcileDetailed.Ineligible -> {
                        return@withInstallationLock KodexInstallOutcome.Ineligible(reconciled.reason, reconciled.detail)
                    }
                    is ReconcileDetailed.VolumeEvidenceUnavailable -> {
                        return@withInstallationLock if (reconciled.transient) {
                            KodexInstallOutcome.Ineligible(KodexEligibilityRejectionReason.TransientIoFailure, reconciled.detail)
                        } else {
                            KodexInstallOutcome.RescueRequired(
                                reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                                detail = reconciled.detail,
                                receipt = reconciled.receipt,
                            )
                        }
                    }
                    is ReconcileDetailed.UnsupportedSchema -> {
                        return@withInstallationLock KodexInstallOutcome.RescueRequired(
                            reason = KodexRescueReason.CorruptOrInvalidReceipt,
                            detail = reconciled.detail,
                            receipt = null,
                        )
                    }
                    is ReconcileDetailed.RescueRequired -> {
                        return@withInstallationLock KodexInstallOutcome.RescueRequired(
                            reason = reconciled.reason,
                            detail = reconciled.detail,
                            receipt = reconciled.receipt,
                        )
                    }
                }

                val active = receipt.active
                    ?: return@withInstallationLock KodexInstallOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Committed receipt is missing active artifact.",
                        receipt = receipt,
                    )

                val binding = receipt.binding()
                val candidateError = validateCandidateAgainstBinding(candidate, canonicalLayout.targetPlatform, binding)
                if (candidateError != null) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(candidateError.reason, candidateError.detail)
                }

                val stagedPath = canonicalLayout.stagedPath(candidate.stagedFileName)
                val running = platform.inspectRunningImage(compiledVersion)
                val runningSemVer = KodexSemVer.parseOrNull(running.compiledVersion)
                    ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InvalidCompiledVersion,
                        detail = "Running compiledVersion is not a strict X.Y.Z tuple: ${running.compiledVersion}",
                    )
                val activeSemVer = KodexSemVer.parse(active.version)

                // A -> B -> C guard: running A must never overwrite a verified newer installed B.
                if (activeSemVer > runningSemVer) {
                    safeCleanupOwnedStagingFile(canonicalLayout, ready, candidate.stagedFileName, liveEntry.fileIdentity)
                    return@withInstallationLock KodexInstallOutcome.ConsumeNewerInstalled(
                        installed = active,
                        receiptGeneration = receipt.generation,
                    )
                }
                if (activeSemVer < runningSemVer) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.RunningVersionAheadOfInstalled,
                        detail = "Running version ${running.compiledVersion} is newer than installed ${active.version}; refusing overwrite.",
                    )
                }
                if (!runningMatchesArtifactInDomain(running, active, liveEntry, domain)) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.RunningImageMismatch,
                        detail = "Running executable startup image does not match the verified installed entry.",
                    )
                }

                val targetSemVer = KodexSemVer.parse(candidate.manifest.version)
                if (targetSemVer < activeSemVer) {
                    safeCleanupOwnedStagingFile(canonicalLayout, ready, candidate.stagedFileName, liveEntry.fileIdentity)
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.DowngradeForbidden,
                        detail = "Refusing downgrade from ${active.version} to ${candidate.manifest.version}.",
                    )
                }
                if (targetSemVer == activeSemVer) {
                    safeCleanupOwnedStagingFile(canonicalLayout, ready, candidate.stagedFileName, liveEntry.fileIdentity)
                    return@withInstallationLock if (candidate.target.sha256 == active.sha256 && candidate.target.size == active.size) {
                        KodexInstallOutcome.AlreadyInstalled(
                            installed = active,
                            receiptGeneration = receipt.generation,
                        )
                    } else {
                        KodexInstallOutcome.Rejected(
                            reason = KodexInstallationFailureReason.SameVersionContentMismatch,
                            detail = "Candidate has the same version ${active.version} but a different size or SHA-256 digest.",
                        )
                    }
                }

                if (expectedGeneration != null && receipt.generation != expectedGeneration) {
                    safeCleanupOwnedStagingFile(canonicalLayout, ready, candidate.stagedFileName, liveEntry.fileIdentity)
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.GenerationConflict,
                        detail = "Installation generation changed: expected $expectedGeneration, actual ${receipt.generation}.",
                    )
                }
                if (receipt.generation == Long.MAX_VALUE) {
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Installation receipt generation counter has reached Long.MAX_VALUE.",
                    )
                }

                val verifiedStaged = verifyStagedFileInLock(
                    canonicalLayout = canonicalLayout,
                    ready = ready,
                    stagedFileName = candidate.stagedFileName,
                    domain = domain,
                    liveEntryIdentity = liveEntry.fileIdentity,
                    target = candidate.target,
                ) ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                    detail = "Staged candidate failed in-lock regular-file, volume, mount, distinct-inode, permission, executable, size, or SHA-256 verification.",
                )

                val targetArtifact = KodexInstalledArtifact(
                    version = candidate.manifest.version,
                    businessProtocol = candidate.manifest.businessProtocol,
                    sha256 = candidate.target.sha256,
                    size = candidate.target.size,
                    fileIdentity = verifiedStaged.projectedIdentity,
                    imageEvidence = verifiedStaged.regular.imageEvidence,
                )

                // Step 1: Preserve verified live entry via same-directory transaction hardlink before replacement.
                val backupFileName = kodexBackupFileName(candidate.transactionId)
                if (candidate.transactionId == receipt.transactionId ||
                    receipt.lastRescueBackup?.fileName == backupFileName ||
                    receipt.retiredBackups.any { it.fileName == backupFileName }
                ) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                        detail = "Candidate transactionId collides with an existing receipt or retained backup identifier.",
                    )
                }
                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory or mount changed before creating backup hardlink.",
                    )
                }
                val backupPath = canonicalLayout.backupPath(backupFileName)
                when (val linkResult = platform.createTransactionBackupHardlink(canonicalLayout.entryPath, backupPath)) {
                    KodexBackupLinkResult.Created -> Unit
                    is KodexBackupLinkResult.Failed -> {
                        return@withInstallationLock KodexInstallOutcome.Failed(
                            reason = KodexInstallationFailureReason.BackupCreationFailed,
                            detail = "Failed to preserve live entry backup hardlink: ${linkResult.detail}",
                        )
                    }
                }
                val backupCheck = inspectFileInDirectory(
                    canonicalInstallDir = ready.canonicalInstallDir,
                    fileName = backupFileName,
                    ready = ready,
                    computeSha256 = false,
                )
                val backupProjected = (backupCheck as? KodexRegularFileInspection.Regular)?.let {
                    projectFileIdentity(it.fileIdentity, it.liveMountId, it.liveDeviceId, domain)
                }
                if (backupCheck !is KodexRegularFileInspection.Regular ||
                    backupProjected == null ||
                    !backupCheck.fileIdentity.sameFileAs(liveEntry.fileIdentity) ||
                    !backupProjected.sameFileAs(active.fileIdentity) ||
                    backupCheck.size != active.size
                ) {
                    platform.deleteOwnedFile(backupPath)
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.BackupCreationFailed,
                        detail = "Backup hardlink verification failed against live entry identity.",
                    )
                }

                // Step 2: Persist Replacing intent atomically before touching the live entry.
                val nextGeneration = receipt.generation + 1L
                val now = nowEpochMillis()
                val replacingReceipt = receipt.copy(
                    generation = nextGeneration,
                    phase = KodexTransactionPhase.Replacing,
                    transactionId = candidate.transactionId,
                    active = active,
                    pending = KodexPendingTransaction(
                        transactionId = candidate.transactionId,
                        stagedFileName = candidate.stagedFileName,
                        target = targetArtifact,
                        previous = active,
                        backupFileName = backupFileName,
                        startedAtEpochMs = now,
                    ),
                    updatedAtEpochMs = now,
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, replacingReceipt)) {
                    platform.deleteOwnedFile(backupPath)
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Failed to persist Replacing intent receipt.",
                    )
                }

                // Step 3: Single-step same-directory atomic replacement.
                val replaceFailure: ReplaceFailure? = when (
                    val replaceResult = platform.atomicReplaceFile(stagedPath, canonicalLayout.entryPath, sharingRetryBudgetMs)
                ) {
                    KodexAtomicReplaceResult.Replaced -> null
                    is KodexAtomicReplaceResult.Busy -> ReplaceFailure(isBusy = true, detail = replaceResult.detail)
                    is KodexAtomicReplaceResult.Failed -> ReplaceFailure(isBusy = false, detail = replaceResult.detail)
                }
                if (replaceFailure != null) {
                    val afterEntry = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = canonicalLayout.entryFileName,
                        ready = ready,
                        computeSha256 = true,
                    )
                    if (afterEntry is KodexRegularFileInspection.Regular &&
                        entryMatchesArtifactInDomain(afterEntry, targetArtifact, domain)
                    ) {
                        // Replacement actually completed at the boundary; proceed to read-back commit.
                    } else if (afterEntry is KodexRegularFileInspection.Regular &&
                        entryMatchesArtifactInDomain(afterEntry, active, domain)
                    ) {
                        val rollbackOutcome = rollbackReplacingToPreviousInLock(
                            canonicalLayout = canonicalLayout,
                            ready = ready,
                            replacingReceipt = replacingReceipt,
                            previous = active,
                            liveEntryIdentity = afterEntry.fileIdentity,
                            backupFileName = backupFileName,
                            stagedFileName = candidate.stagedFileName,
                        )
                        if (rollbackOutcome != null) {
                            return@withInstallationLock rollbackOutcome
                        }
                        return@withInstallationLock if (replaceFailure.isBusy) {
                            KodexInstallOutcome.Busy(detail = replaceFailure.detail, active = active)
                        } else {
                            KodexInstallOutcome.Failed(
                                reason = KodexInstallationFailureReason.AtomicReplaceFailed,
                                detail = replaceFailure.detail,
                            )
                        }
                    } else {
                        return@withInstallationLock KodexInstallOutcome.RescueRequired(
                            reason = KodexRescueReason.UnexpectedEntryAfterFailedReplace,
                            detail = "Entry matches neither previous nor target artifact after failed atomic replace.",
                            receipt = replacingReceipt,
                        )
                    }
                }

                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexInstallOutcome.RescueRequired(
                        reason = KodexRescueReason.PostReplaceReadBackFailed,
                        detail = "Installation directory or mount changed during atomic replacement.",
                        receipt = replacingReceipt,
                    )
                }

                // Step 4: Read-back verify the replaced entry before reporting Installed.
                val readBack = inspectFileInDirectory(
                    canonicalInstallDir = ready.canonicalInstallDir,
                    fileName = canonicalLayout.entryFileName,
                    ready = ready,
                    computeSha256 = true,
                )
                val projectedReadBack = (readBack as? KodexRegularFileInspection.Regular)?.let {
                    projectFileIdentity(it.fileIdentity, it.liveMountId, it.liveDeviceId, domain)
                }
                if (readBack !is KodexRegularFileInspection.Regular ||
                    projectedReadBack == null ||
                    !entryMatchesArtifactInDomain(readBack, targetArtifact, domain)
                ) {
                    return@withInstallationLock KodexInstallOutcome.RescueRequired(
                        reason = KodexRescueReason.PostReplaceReadBackFailed,
                        detail = "Post-replace read-back verification failed for ${canonicalLayout.entryFileName}.",
                        receipt = replacingReceipt,
                    )
                }

                // Step 5: Commit receipt, rotate last rescue backup, and sweep deletable retired backups.
                val committedArtifact = targetArtifact.copy(
                    fileIdentity = projectedReadBack,
                    imageEvidence = readBack.imageEvidence ?: targetArtifact.imageEvidence,
                )
                val newLastRescue = KodexRetainedArtifact(fileName = backupFileName, artifact = active)
                val combinedRetired = buildList {
                    addAll(receipt.retiredBackups.filter { it.fileName != backupFileName })
                    val priorRescue = receipt.lastRescueBackup
                    if (priorRescue != null && priorRescue.fileName != backupFileName && none { it.fileName == priorRescue.fileName }) {
                        add(priorRescue)
                    }
                }
                val committedReceipt = replacingReceipt.copy(
                    phase = KodexTransactionPhase.Committed,
                    active = committedArtifact,
                    pending = null,
                    lastRescueBackup = newLastRescue,
                    retiredBackups = combinedRetired,
                    updatedAtEpochMs = nowEpochMillis(),
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committedReceipt)) {
                    return@withInstallationLock KodexInstallOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Entry replacement verified, but persisting Committed receipt failed; next reconcile will finalize.",
                    )
                }

                val finalReceipt = sweepRetiredBackupsInLock(canonicalLayout, ready, committedReceipt).receipt
                KodexInstallOutcome.Installed(receipt = finalReceipt, previous = active)
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexInstallOutcome.Busy(detail = busy.message ?: "Installation lock is currently busy.", active = null)
        }
    }

    override suspend fun verifyHandoffLaunch(
        layout: KodexInstallationLayout,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): KodexHandoffVerification {
        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.InstallationUnbound,
                    detail = "Installation directory does not exist during handoff verification.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.IneligibleInstallation,
                    detail = "Installation is ineligible (${eligibility.reason}): ${eligibility.detail}",
                )
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.IneligibleInstallation,
                        detail = "Installation directory or mount changed after lock acquisition.",
                    )

                // Verify Linux v2 handoff tuple, /proc/self/exe mount, and binding BEFORE any reconcile mutation.
                val preCheck = preCheckHandoffInLock(canonicalLayout, ready, expectation, compiledVersion)
                if (preCheck != null) {
                    return@withInstallationLock preCheck.toHandoffRejection()
                }

                val reconciled = reconcileInLockDetailed(canonicalLayout, ready)
                val (receipt, liveEntry, domain) = when (reconciled) {
                    is ReconcileDetailed.Healthy -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredCommitted -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredRolledBack -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    ReconcileDetailed.Uninstalled,
                    is ReconcileDetailed.RecoveredRolledBackToUninstalled,
                    is ReconcileDetailed.UnboundEntry,
                    -> {
                        return@withInstallationLock KodexHandoffVerification.Rejected(
                            reason = KodexHandoffRejectionReason.InstallationUnbound,
                            detail = "Installation has no committed receipt during handoff verification.",
                        )
                    }
                    is ReconcileDetailed.Ineligible -> {
                        return@withInstallationLock KodexHandoffVerification.Rejected(
                            reason = KodexHandoffRejectionReason.IneligibleInstallation,
                            detail = reconciled.detail,
                        )
                    }
                    is ReconcileDetailed.VolumeEvidenceUnavailable -> {
                        return@withInstallationLock KodexHandoffVerification.Rejected(
                            reason = if (reconciled.transient) {
                                KodexHandoffRejectionReason.IneligibleInstallation
                            } else {
                                KodexHandoffRejectionReason.RescueRequired
                            },
                            detail = reconciled.detail,
                        )
                    }
                    is ReconcileDetailed.UnsupportedSchema -> {
                        return@withInstallationLock KodexHandoffVerification.Rejected(
                            reason = KodexHandoffRejectionReason.RescueRequired,
                            detail = reconciled.detail,
                        )
                    }
                    is ReconcileDetailed.RescueRequired -> {
                        return@withInstallationLock KodexHandoffVerification.Rejected(
                            reason = KodexHandoffRejectionReason.RescueRequired,
                            detail = reconciled.detail,
                        )
                    }
                }

                verifyHandoffAfterReconcile(
                    receipt = receipt,
                    liveEntry = liveEntry,
                    domain = domain,
                    expectation = expectation,
                    compiledVersion = compiledVersion,
                )
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexHandoffVerification.Rejected(
                reason = KodexHandoffRejectionReason.IneligibleInstallation,
                detail = busy.message ?: "Installation lock is currently busy.",
            )
        }
    }

    override suspend fun admitManagedLaunch(
        layout: KodexInstallationLayout,
        compiledVersion: String,
        expectation: KodexInstallationHandoffExpectation?,
    ): KodexManagedAdmissionOutcome {
        val runningSemVer = KodexSemVer.parseOrNull(compiledVersion)
            ?: return KodexManagedAdmissionOutcome.PermanentBlock(
                reason = "invalid_compiled_version",
                detail = "Running compiledVersion is not a strict X.Y.Z tuple.",
            )

        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexManagedAdmissionOutcome.PermanentBlock(
                    reason = "installation_uninitialized",
                    detail = "Installation directory does not exist; reinstall or initialize first.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return eligibility.toManagedAdmissionOutcome(allowRetryable = expectation == null)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val lockedEligibility = platform.inspectInstallation(canonicalLayout)
                    .effectiveEligibility(canonicalLayout.targetPlatform)
                val ready = when (lockedEligibility) {
                    is KodexInstallationEligibility.Ready -> {
                        if (!readyMatchesPreLock(lockedEligibility, preReady)) {
                            return@withInstallationLock KodexManagedAdmissionOutcome.Failed(
                                reason = "installation_directory_changed",
                                detail = "Installation directory eligibility, identity, or mount changed after lock acquisition.",
                            )
                        }
                        lockedEligibility
                    }
                    is KodexInstallationEligibility.Creatable -> {
                        return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                            reason = "installation_uninitialized",
                            detail = "Installation directory is absent after lock acquisition.",
                        )
                    }
                    is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                        return@withInstallationLock lockedEligibility.toManagedAdmissionOutcome(allowRetryable = expectation == null)
                    }
                }

                // Handoff launch: verify v2 dir tuple, /proc/self/exe mount, and origin/expectation BEFORE any reconcile mutation.
                if (expectation != null) {
                    val preCheck = preCheckHandoffInLock(canonicalLayout, ready, expectation, compiledVersion)
                    if (preCheck != null) {
                        return@withInstallationLock preCheck.toManagedAdmissionOutcome()
                    }
                }

                val reconciled = reconcileInLockDetailed(canonicalLayout, ready)
                val (receipt, liveEntry, domain) = when (reconciled) {
                    is ReconcileDetailed.Healthy -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredCommitted -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    is ReconcileDetailed.RecoveredRolledBack -> Triple(reconciled.receipt, reconciled.entry, reconciled.domain)
                    ReconcileDetailed.Uninstalled,
                    is ReconcileDetailed.RecoveredRolledBackToUninstalled,
                    -> {
                        return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                            reason = "installation_uninitialized",
                            detail = "No committed installation exists; reinstall is required.",
                        )
                    }
                    is ReconcileDetailed.UnboundEntry -> {
                        if (expectation != null) {
                            return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                                reason = "installation_unbound",
                                detail = "Installation has no committed receipt during handoff verification.",
                            )
                        }
                        if (!ready.isOfficialDefaultDirectory) {
                            return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                                reason = "unbound_non_official_entry",
                                detail = "Unbound executable outside official default installation path requires reinstall.",
                            )
                        }
                        val isLinux = platform.osPlatform() == OsPlatform.Linux || isLinuxTargetPlatform(canonicalLayout.targetPlatform)
                        val unboundTuple = if (!isLinux) {
                            null
                        } else {
                            when (val evidence = ready.linuxVolumeEvidence) {
                                is KodexLinuxVolumeEvidence.Ext4Uuid -> {
                                    val v2Domain = buildLinuxExt4DomainOrNull(ready, evidence)
                                        ?: return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                                            reason = "volume_evidence_conflict",
                                            detail = "Linux ext4 volume evidence conflicts with live directory metadata.",
                                        )
                                    v2Domain.toHandoffDirTuple()
                                }
                                is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout -> null
                                is KodexLinuxVolumeEvidence.TransientUnavailable -> {
                                    return@withInstallationLock KodexManagedAdmissionOutcome.Retryable(
                                        reason = "volume_evidence_unavailable",
                                        detail = "Linux filesystem volume evidence is temporarily unavailable.",
                                    )
                                }
                                is KodexLinuxVolumeEvidence.ConflictOrInvalid -> {
                                    return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                                        reason = "volume_evidence_conflict",
                                        detail = "Linux filesystem volume evidence reported a mount or layout conflict.",
                                    )
                                }
                                null -> {
                                    return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                                        reason = "volume_evidence_unavailable",
                                        detail = "Linux filesystem volume evidence is unavailable for unbound official entry.",
                                    )
                                }
                            }
                        }
                        return@withInstallationLock KodexManagedAdmissionOutcome.UnboundOfficial(
                            canonicalInstallDir = ready.canonicalInstallDir,
                            entryExecutablePath = canonicalLayout.entryPath,
                            linuxDirTuple = unboundTuple,
                        )
                    }
                    is ReconcileDetailed.Ineligible -> {
                        return@withInstallationLock if (reconciled.reason == KodexEligibilityRejectionReason.TransientIoFailure) {
                            if (expectation == null && !reconciled.mutated) {
                                KodexManagedAdmissionOutcome.Retryable("transient_io_failure", reconciled.detail)
                            } else {
                                KodexManagedAdmissionOutcome.Failed("transient_io_failure", reconciled.detail)
                            }
                        } else {
                            KodexManagedAdmissionOutcome.PermanentBlock(reconciled.reason.toBlockCode(), reconciled.detail)
                        }
                    }
                    is ReconcileDetailed.VolumeEvidenceUnavailable -> {
                        return@withInstallationLock if (reconciled.transient) {
                            if (expectation == null && !reconciled.mutated) {
                                KodexManagedAdmissionOutcome.Retryable("volume_evidence_unavailable", reconciled.detail)
                            } else {
                                KodexManagedAdmissionOutcome.Failed("volume_evidence_unavailable", reconciled.detail)
                            }
                        } else {
                            KodexManagedAdmissionOutcome.PermanentBlock("volume_evidence_unavailable", reconciled.detail)
                        }
                    }
                    is ReconcileDetailed.UnsupportedSchema -> {
                        return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                            reason = "unsupported_receipt_schema",
                            detail = reconciled.detail,
                        )
                    }
                    is ReconcileDetailed.RescueRequired -> {
                        return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                            reason = reconciled.reason.toBlockCode(),
                            detail = reconciled.detail,
                        )
                    }
                }

                val active = receipt.active
                    ?: return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                        reason = "corrupt_or_invalid_receipt",
                        detail = "Committed receipt is missing active artifact.",
                    )
                val linuxDirTuple = domain.toHandoffDirTupleOrNull()

                if (expectation != null) {
                    return@withInstallationLock when (
                        val handoff = verifyHandoffAfterReconcile(
                            receipt = receipt,
                            liveEntry = liveEntry,
                            domain = domain,
                            expectation = expectation,
                            compiledVersion = compiledVersion,
                        )
                    ) {
                        is KodexHandoffVerification.ExactMatch -> KodexManagedAdmissionOutcome.Ready(
                            receipt = handoff.receipt,
                            canonicalInstallDir = ready.canonicalInstallDir,
                            entryExecutablePath = canonicalLayout.entryPath,
                            runningMatchesInstalled = true,
                            installedNewerThanRunning = false,
                            linuxDirTuple = linuxDirTuple,
                        )
                        is KodexHandoffVerification.AcceptedNewerVersion -> KodexManagedAdmissionOutcome.Ready(
                            receipt = handoff.receipt,
                            canonicalInstallDir = ready.canonicalInstallDir,
                            entryExecutablePath = canonicalLayout.entryPath,
                            runningMatchesInstalled = true,
                            installedNewerThanRunning = false,
                            linuxDirTuple = linuxDirTuple,
                        )
                        is KodexHandoffVerification.SupersededByNewerInstalled -> KodexManagedAdmissionOutcome.Ready(
                            receipt = handoff.receipt,
                            canonicalInstallDir = ready.canonicalInstallDir,
                            entryExecutablePath = canonicalLayout.entryPath,
                            runningMatchesInstalled = false,
                            installedNewerThanRunning = true,
                            linuxDirTuple = linuxDirTuple,
                        )
                        is KodexHandoffVerification.Rejected -> when (handoff.reason) {
                            KodexHandoffRejectionReason.IneligibleInstallation,
                            KodexHandoffRejectionReason.RescueRequired,
                            KodexHandoffRejectionReason.InstallationUnbound,
                            KodexHandoffRejectionReason.BindingMismatch,
                            -> KodexManagedAdmissionOutcome.PermanentBlock(handoff.reason.toBlockCode(), handoff.detail)
                            KodexHandoffRejectionReason.RunningImageMismatch,
                            KodexHandoffRejectionReason.ExpectedVersionOrDigestMismatch,
                            KodexHandoffRejectionReason.DowngradeOrUnexpectedReplacement,
                            -> KodexManagedAdmissionOutcome.Failed(handoff.reason.toBlockCode(), handoff.detail)
                        }
                    }
                }

                // Independent cold start (no prior handoff tuple or mount ID required).
                val activeSemVer = KodexSemVer.parse(active.version)
                if (activeSemVer > runningSemVer) {
                    return@withInstallationLock KodexManagedAdmissionOutcome.Ready(
                        receipt = receipt,
                        canonicalInstallDir = ready.canonicalInstallDir,
                        entryExecutablePath = canonicalLayout.entryPath,
                        runningMatchesInstalled = false,
                        installedNewerThanRunning = true,
                        linuxDirTuple = linuxDirTuple,
                    )
                }
                if (activeSemVer < runningSemVer) {
                    return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                        reason = "running_version_ahead_of_installed",
                        detail = "Running version $compiledVersion is ahead of installed receipt version ${active.version}.",
                    )
                }
                val running = platform.inspectRunningImage(compiledVersion)
                if (!runningMatchesArtifactInDomain(running, active, liveEntry, domain)) {
                    return@withInstallationLock KodexManagedAdmissionOutcome.PermanentBlock(
                        reason = "running_image_mismatch",
                        detail = "Running executable startup image does not match verified installed entry.",
                    )
                }
                KodexManagedAdmissionOutcome.Ready(
                    receipt = receipt,
                    canonicalInstallDir = ready.canonicalInstallDir,
                    entryExecutablePath = canonicalLayout.entryPath,
                    runningMatchesInstalled = true,
                    installedNewerThanRunning = false,
                    linuxDirTuple = linuxDirTuple,
                )
            }
        } catch (busy: KodexInstallationLockBusyException) {
            if (expectation != null) {
                KodexManagedAdmissionOutcome.Failed(
                    reason = "installation_lock_busy",
                    detail = busy.message ?: "Installation lock is currently busy during handoff verification.",
                )
            } else {
                KodexManagedAdmissionOutcome.Retryable(
                    reason = "installation_lock_busy",
                    detail = busy.message ?: "Installation lock is currently busy.",
                )
            }
        }
    }

    override suspend fun bindVolume(
        layout: KodexInstallationLayout,
        expectedReceiptSha256: String,
        compiledVersion: String,
    ): KodexBindVolumeOutcome {
        if (!isValidKodexSha256(expectedReceiptSha256)) {
            return KodexBindVolumeOutcome.ReceiptSha256Mismatch(
                detail = "Expected receipt SHA-256 must be 64 lowercase hexadecimal characters.",
            )
        }
        if (platform.osPlatform() != OsPlatform.Linux || !isLinuxTargetPlatform(layout.targetPlatform)) {
            return KodexBindVolumeOutcome.UnsupportedFilesystemOrCapability(
                detail = "Filesystem UUID volume binding is only supported on Linux installations.",
            )
        }
        if (KodexSemVer.parseOrNull(compiledVersion) == null) {
            return KodexBindVolumeOutcome.Rejected(
                reason = KodexInstallationFailureReason.InvalidCompiledVersion,
                detail = "Running compiledVersion is not a strict X.Y.Z tuple.",
            )
        }

        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> {
                return KodexBindVolumeOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InstallationNotInitialized,
                    detail = "Installation directory does not exist.",
                )
            }
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexBindVolumeOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexBindVolumeOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory eligibility, identity, or mount changed after lock acquisition.",
                    )

                val rawText = when (val read = platform.readPrivateText(canonicalLayout.receiptPath, MaxKodexInstallationReceiptBytes)) {
                    KodexPrivateTextRead.Absent -> {
                        return@withInstallationLock KodexBindVolumeOutcome.Rejected(
                            reason = KodexInstallationFailureReason.InstallationNotInitialized,
                            detail = "Installation receipt is absent.",
                        )
                    }
                    is KodexPrivateTextRead.Invalid -> {
                        return@withInstallationLock if (read.reason == KodexEligibilityRejectionReason.TransientIoFailure) {
                            KodexBindVolumeOutcome.Ineligible(
                                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                                detail = read.detail,
                            )
                        } else {
                            KodexBindVolumeOutcome.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Receipt file failed private regular-file check (${read.reason}): ${read.detail}",
                                receipt = null,
                            )
                        }
                    }
                    is KodexPrivateTextRead.TooLarge -> {
                        return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                            reason = KodexRescueReason.CorruptOrInvalidReceipt,
                            detail = "Receipt file exceeds maximum allowed size (${read.maxBytes} bytes).",
                            receipt = null,
                        )
                    }
                    is KodexPrivateTextRead.Failed -> {
                        return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                            reason = KodexRescueReason.CorruptOrInvalidReceipt,
                            detail = "Failed to read installation receipt: ${read.detail}",
                            receipt = null,
                        )
                    }
                    is KodexPrivateTextRead.Content -> read.text
                }

                val decoded = decodeKodexInstallationReceipt(rawText)
                    ?: return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Receipt JSON is corrupt, truncated, or contains unknown fields.",
                        receipt = null,
                    )

                // Check current state first: an already-valid schema 2 installation returns AlreadyBoundV2 without rewriting.
                if (decoded.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
                    return@withInstallationLock verifyExistingV2ForBindVolume(canonicalLayout, ready, decoded)
                }
                if (decoded.schemaVersion != KodexInstallationReceiptSchemaVersion) {
                    return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Unsupported installation receipt schema version ${decoded.schemaVersion}.",
                        receipt = decoded,
                    )
                }

                // Strict raw-byte SHA-256 verification of the existing v1 receipt before any further action.
                val actualReceiptSha256 = sha256Hex(rawText.encodeToByteArray())
                if (actualReceiptSha256 != expectedReceiptSha256) {
                    return@withInstallationLock KodexBindVolumeOutcome.ReceiptSha256Mismatch(
                        detail = "Current v1 receipt SHA-256 does not match expected --receipt-sha256.",
                    )
                }

                // Validate strict v1 structure and live directory identity; drifted v1 MUST require rescue.
                val v1Validation = validateReceiptStructure(
                    receipt = decoded,
                    layout = canonicalLayout,
                    directoryIdentity = ready.directoryIdentity,
                    isOfficialDefaultDirectory = ready.isOfficialDefaultDirectory,
                    linuxVolumeEvidence = ready.linuxVolumeEvidence,
                )
                if (v1Validation != null) {
                    return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = v1Validation.reason,
                        detail = v1Validation.detail,
                        receipt = decoded,
                    )
                }
                val active = decoded.active
                if (decoded.phase != KodexTransactionPhase.Committed || active == null || decoded.pending != null) {
                    return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Installation must be committed with no pending transaction before binding volume.",
                        receipt = decoded,
                    )
                }
                if (decoded.generation == Long.MAX_VALUE) {
                    return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Receipt generation counter has reached Long.MAX_VALUE and cannot increment.",
                    )
                }

                // Reject if any unsettled staging files or untracked backup artifacts exist.
                val dirNames = safeListDirectoryNames(ready.canonicalInstallDir)
                    ?: return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.FreshInstallRecoverableArtifactsPresent,
                        detail = "Unable to enumerate installation directory inside lock.",
                    )
                val trackedBackups = buildSet {
                    decoded.lastRescueBackup?.let { add(it.fileName) }
                    decoded.retiredBackups.forEach { add(it.fileName) }
                }
                val unsettledArtifacts = dirNames.filter { name ->
                    isOwnedKodexStagingFileName(name) ||
                        (isOwnedKodexBackupFileName(name) && name !in trackedBackups)
                }
                if (unsettledArtifacts.isNotEmpty()) {
                    return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Unsettled staging or untracked backup artifacts exist: ${unsettledArtifacts.joinToString(", ")}.",
                        receipt = decoded,
                    )
                }

                val v1Domain = VerifiedVolumeDomain.LegacyV1(
                    directoryIdentity = ready.directoryIdentity,
                    liveMountId = ready.effectiveLiveMountId(),
                    liveDeviceId = ready.liveDeviceId,
                )

                // Verify live entry against committed v1 active artifact.
                val liveEntry = inspectFileInDirectory(
                    canonicalInstallDir = ready.canonicalInstallDir,
                    fileName = canonicalLayout.entryFileName,
                    ready = ready,
                    computeSha256 = true,
                )
                if (liveEntry !is KodexRegularFileInspection.Regular ||
                    !entryMatchesArtifactInDomain(liveEntry, active, v1Domain)
                ) {
                    return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                        detail = "Live entry does not match committed v1 receipt active artifact.",
                        receipt = decoded,
                    )
                }

                // Verify running executable matches committed v1 active artifact & live entry.
                val running = platform.inspectRunningImage(compiledVersion)
                if (!runningMatchesArtifactInDomain(running, active, liveEntry, v1Domain)) {
                    return@withInstallationLock KodexBindVolumeOutcome.Rejected(
                        reason = KodexInstallationFailureReason.RunningImageMismatch,
                        detail = "Running executable image does not match verified installed v1 entry.",
                    )
                }

                // Physically verify every retained backup (lastRescueBackup + retiredBackups) on disk.
                val lastRescueInspection = decoded.lastRescueBackup?.let { retained ->
                    val inspected = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = retained.fileName,
                        ready = ready,
                        computeSha256 = true,
                    ) as? KodexRegularFileInspection.Regular
                    if (inspected == null || !entryMatchesArtifactInDomain(inspected, retained.artifact, v1Domain)) {
                        return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                            reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                            detail = "Retained backup artifact '${retained.fileName}' failed physical verification before volume binding.",
                            receipt = decoded,
                        )
                    }
                    retained to inspected
                }
                val retiredInspections = ArrayList<Pair<KodexRetainedArtifact, KodexRegularFileInspection.Regular>>(
                    decoded.retiredBackups.size,
                )
                for (retained in decoded.retiredBackups) {
                    val inspected = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = retained.fileName,
                        ready = ready,
                        computeSha256 = true,
                    ) as? KodexRegularFileInspection.Regular
                    if (inspected == null || !entryMatchesArtifactInDomain(inspected, retained.artifact, v1Domain)) {
                        return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                            reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                            detail = "Retained backup artifact '${retained.fileName}' failed physical verification before volume binding.",
                            receipt = decoded,
                        )
                    }
                    retiredInspections += retained to inspected
                }

                // Require verified Ext4Uuid volume evidence; never guess or downgrade.
                val v2Domain = when (val evidence = ready.linuxVolumeEvidence) {
                    is KodexLinuxVolumeEvidence.Ext4Uuid -> {
                        buildLinuxExt4DomainOrNull(ready, evidence)
                            ?: return@withInstallationLock KodexBindVolumeOutcome.Ineligible(
                                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                                detail = "Linux ext4 volume evidence conflicts with live directory metadata.",
                            )
                    }
                    is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout -> {
                        return@withInstallationLock KodexBindVolumeOutcome.UnsupportedFilesystemOrCapability(
                            detail = evidence.detail,
                        )
                    }
                    is KodexLinuxVolumeEvidence.TransientUnavailable -> {
                        return@withInstallationLock KodexBindVolumeOutcome.Ineligible(
                            reason = KodexEligibilityRejectionReason.TransientIoFailure,
                            detail = "Linux filesystem volume evidence is temporarily unavailable.",
                        )
                    }
                    is KodexLinuxVolumeEvidence.ConflictOrInvalid -> {
                        return@withInstallationLock KodexBindVolumeOutcome.Ineligible(
                            reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                            detail = "Linux filesystem volume evidence reported a mount or layout conflict.",
                        )
                    }
                    null -> {
                        return@withInstallationLock KodexBindVolumeOutcome.UnsupportedFilesystemOrCapability(
                            detail = "Linux ext4 filesystem volume evidence is unavailable on this host.",
                        )
                    }
                }

                // Verify entry, running image, and every retained backup project cleanly into the v2 mount/domain.
                val v2ActiveIdentity = projectFileIdentity(
                    liveFile = liveEntry.fileIdentity,
                    liveMountId = liveEntry.liveMountId,
                    liveDeviceId = liveEntry.liveDeviceId,
                    domain = v2Domain,
                ) ?: return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                    reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                    detail = "Live entry does not belong to the verified Linux ext4 mount.",
                    receipt = decoded,
                )
                val v2Active = active.copy(fileIdentity = v2ActiveIdentity)
                if (!runningMatchesArtifactInDomain(running, v2Active, liveEntry, v2Domain)) {
                    return@withInstallationLock KodexBindVolumeOutcome.Rejected(
                        reason = KodexInstallationFailureReason.RunningImageMismatch,
                        detail = "Running executable is not on the verified Linux ext4 mount.",
                    )
                }

                val v2LastRescue = lastRescueInspection?.let { (retained, inspectedBackup) ->
                    val projectedBackupId = projectFileIdentity(
                        liveFile = inspectedBackup.fileIdentity,
                        liveMountId = inspectedBackup.liveMountId,
                        liveDeviceId = inspectedBackup.liveDeviceId,
                        domain = v2Domain,
                    ) ?: return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                        detail = "Retained backup '${retained.fileName}' does not belong to the verified Linux ext4 mount.",
                        receipt = decoded,
                    )
                    retained.copy(artifact = retained.artifact.copy(fileIdentity = projectedBackupId))
                }
                val v2RetiredBackups = ArrayList<KodexRetainedArtifact>(retiredInspections.size)
                for ((retained, inspectedBackup) in retiredInspections) {
                    val projectedBackupId = projectFileIdentity(
                        liveFile = inspectedBackup.fileIdentity,
                        liveMountId = inspectedBackup.liveMountId,
                        liveDeviceId = inspectedBackup.liveDeviceId,
                        domain = v2Domain,
                    ) ?: return@withInstallationLock KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                        detail = "Retained backup '${retained.fileName}' does not belong to the verified Linux ext4 mount.",
                        receipt = decoded,
                    )
                    v2RetiredBackups += retained.copy(
                        artifact = retained.artifact.copy(fileIdentity = projectedBackupId),
                    )
                }

                val forbiddenTxIds = buildSet {
                    add(decoded.transactionId)
                    decoded.lastRescueBackup?.let { add(it.fileName.removePrefix(KodexInstallationBackupPrefix)) }
                    decoded.retiredBackups.forEach { add(it.fileName.removePrefix(KodexInstallationBackupPrefix)) }
                }
                val nextTxId = allocateDistinctTransactionId(forbiddenTxIds)
                    ?: return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Transaction ID generator failed to produce a distinct valid 32-hex identifier.",
                    )

                // Re-verify directory and live mount immediately before atomic receipt swap.
                if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                    return@withInstallationLock KodexBindVolumeOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                        detail = "Installation directory or mount changed before persisting schema 2 receipt.",
                    )
                }

                val v2Receipt = decoded.copy(
                    schemaVersion = KodexInstallationReceiptSchemaVersionV2,
                    directoryIdentity = v2Domain.persistedDirectoryIdentity,
                    generation = decoded.generation + 1L,
                    phase = KodexTransactionPhase.Committed,
                    transactionId = nextTxId,
                    active = v2Active,
                    pending = null,
                    lastRescueBackup = v2LastRescue,
                    retiredBackups = v2RetiredBackups,
                    updatedAtEpochMs = nowEpochMillis(),
                )
                if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, v2Receipt)) {
                    return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Failed to persist schema 2 installation receipt.",
                    )
                }

                // Synchronous post-write read-back verification inside the same lock.
                val postWriteReady = verifyLockedDirectory(canonicalLayout, ready)
                    ?: return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Installation directory or mount changed during post-write read-back verification.",
                    )
                val readBack = loadAndValidateReceiptInLock(canonicalLayout, postWriteReady)
                if (readBack !is LoadedReceipt.Valid || readBack.receipt != v2Receipt) {
                    return@withInstallationLock KodexBindVolumeOutcome.Failed(
                        reason = KodexInstallationFailureReason.ReceiptWriteFailed,
                        detail = "Post-write read-back verification failed for schema 2 receipt.",
                    )
                }
                KodexBindVolumeOutcome.Bound(readBack.receipt)
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexBindVolumeOutcome.Busy(detail = busy.message ?: "Installation lock is currently busy.")
        }
    }

    override suspend fun clean(
        layout: KodexInstallationLayout,
        orphanStagingMinAgeMillis: Long,
    ): KodexCleanOutcome {
        require(orphanStagingMinAgeMillis >= 0L) {
            "orphanStagingMinAgeMillis must be non-negative: $orphanStagingMinAgeMillis"
        }

        val preLock = platform.inspectInstallation(layout)
        val preReady = when (val eligibility = preLock.effectiveEligibility(layout.targetPlatform)) {
            is KodexInstallationEligibility.Ready -> eligibility
            is KodexInstallationEligibility.Creatable -> return KodexCleanOutcome.NothingToClean
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> {
                return KodexCleanOutcome.Ineligible(eligibility.reason, eligibility.detail)
            }
        }

        val canonicalLayout = layout.withCanonicalInstallDir(preReady.canonicalInstallDir)
        return try {
            platform.withInstallationLock(canonicalLayout.lockPath) {
                val ready = verifyLockedDirectory(canonicalLayout, preReady)
                    ?: return@withInstallationLock KodexCleanOutcome.Ineligible(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory or mount changed after lock acquisition.",
                    )

                val reconciled = reconcileInLockDetailed(canonicalLayout, ready)
                val pair: Pair<KodexInstallationReceipt?, KodexRegularFileInspection.Regular?> = when (reconciled) {
                    is ReconcileDetailed.Healthy -> reconciled.receipt to reconciled.entry
                    is ReconcileDetailed.RecoveredCommitted -> reconciled.receipt to reconciled.entry
                    is ReconcileDetailed.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
                    ReconcileDetailed.Uninstalled,
                    is ReconcileDetailed.RecoveredRolledBackToUninstalled,
                    -> null to null
                    is ReconcileDetailed.UnboundEntry -> {
                        return@withInstallationLock KodexCleanOutcome.Rejected(
                            reason = KodexInstallationFailureReason.UnboundEntryRequiresClaimOrReinstall,
                            detail = "Refusing to clean an unbound installation directory without a valid receipt.",
                        )
                    }
                    is ReconcileDetailed.Ineligible -> {
                        return@withInstallationLock KodexCleanOutcome.Ineligible(reconciled.reason, reconciled.detail)
                    }
                    is ReconcileDetailed.VolumeEvidenceUnavailable -> {
                        return@withInstallationLock if (reconciled.transient) {
                            KodexCleanOutcome.Ineligible(KodexEligibilityRejectionReason.TransientIoFailure, reconciled.detail)
                        } else {
                            KodexCleanOutcome.RescueRequired(
                                reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                                detail = reconciled.detail,
                                receipt = reconciled.receipt,
                            )
                        }
                    }
                    is ReconcileDetailed.UnsupportedSchema -> {
                        return@withInstallationLock KodexCleanOutcome.RescueRequired(
                            reason = KodexRescueReason.CorruptOrInvalidReceipt,
                            detail = reconciled.detail,
                            receipt = null,
                        )
                    }
                    is ReconcileDetailed.RescueRequired -> {
                        return@withInstallationLock KodexCleanOutcome.RescueRequired(
                            reason = reconciled.reason,
                            detail = reconciled.detail,
                            receipt = reconciled.receipt,
                        )
                    }
                }
                val (receipt, liveEntry) = pair

                val removedRetired = mutableListOf<String>()
                val deferredBusy = mutableListOf<String>()
                var updatedReceipt = receipt
                if (updatedReceipt != null && updatedReceipt.retiredBackups.isNotEmpty()) {
                    val sweep = sweepRetiredBackupsInLock(canonicalLayout, ready, updatedReceipt)
                    updatedReceipt = sweep.receipt
                    removedRetired.addAll(sweep.removed)
                    deferredBusy.addAll(sweep.deferred)
                }

                val removedStaging = mutableListOf<String>()
                val skippedStaging = mutableListOf<String>()
                val now = nowEpochMillis()
                val dirNames = safeListDirectoryNames(ready.canonicalInstallDir).orEmpty()
                for (name in dirNames) {
                    if (!isOwnedKodexStagingFileName(name)) continue
                    val inspected = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = name,
                        ready = ready,
                        computeSha256 = false,
                    )
                    if (inspected !is KodexRegularFileInspection.Regular || !inspected.ownerVerified) {
                        skippedStaging.add(name)
                        continue
                    }
                    if (liveEntry != null && inspected.fileIdentity.sameFileAs(liveEntry.fileIdentity)) {
                        skippedStaging.add(name)
                        continue
                    }
                    val mtime = inspected.lastModifiedEpochMs
                    if (orphanStagingMinAgeMillis > 0L && (mtime == null || now - mtime < orphanStagingMinAgeMillis)) {
                        skippedStaging.add(name)
                        continue
                    }
                    when (platform.trySweepUnreferencedStagingFile(ready.canonicalInstallDir, name)) {
                        KodexDeleteResult.Deleted -> removedStaging.add(name)
                        KodexDeleteResult.AlreadyAbsent -> Unit
                        is KodexDeleteResult.Busy,
                        is KodexDeleteResult.Failed,
                        -> skippedStaging.add(name)
                    }
                }

                if (removedRetired.isEmpty() && deferredBusy.isEmpty() && removedStaging.isEmpty() && skippedStaging.isEmpty()) {
                    KodexCleanOutcome.NothingToClean
                } else {
                    KodexCleanOutcome.Cleaned(
                        removedRetiredBackups = removedRetired,
                        deferredBusyBackups = deferredBusy,
                        removedOrphanStagingFiles = removedStaging,
                        skippedStagingFiles = skippedStaging,
                        preservedRescueBackup = updatedReceipt?.lastRescueBackup?.fileName,
                    )
                }
            }
        } catch (busy: KodexInstallationLockBusyException) {
            KodexCleanOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = busy.message ?: "Installation lock is currently busy.",
            )
        }
    }

    private suspend fun verifyExistingV2ForBindVolume(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        decoded: KodexInstallationReceipt,
    ): KodexBindVolumeOutcome {
        return when (val loaded = validateDecodedReceiptInLock(decoded, canonicalLayout, ready)) {
            is LoadedReceipt.Valid -> {
                val active = decoded.active
                if (decoded.phase != KodexTransactionPhase.Committed || active == null || decoded.pending != null) {
                    KodexBindVolumeOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Existing schema 2 receipt is not in a clean committed state.",
                        receipt = decoded,
                    )
                } else {
                    val liveEntry = inspectFileInDirectory(
                        canonicalInstallDir = ready.canonicalInstallDir,
                        fileName = canonicalLayout.entryFileName,
                        ready = ready,
                        computeSha256 = true,
                    )
                    if (liveEntry is KodexRegularFileInspection.Regular &&
                        entryMatchesArtifactInDomain(liveEntry, active, loaded.domain)
                    ) {
                        KodexBindVolumeOutcome.AlreadyBoundV2(decoded)
                    } else {
                        KodexBindVolumeOutcome.RescueRequired(
                            reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                            detail = "Existing schema 2 receipt does not match live entry on disk.",
                            receipt = decoded,
                        )
                    }
                }
            }
            is LoadedReceipt.VolumeEvidenceUnavailable -> if (loaded.transient) {
                KodexBindVolumeOutcome.Ineligible(KodexEligibilityRejectionReason.TransientIoFailure, loaded.detail)
            } else {
                KodexBindVolumeOutcome.RescueRequired(
                    reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                    detail = loaded.detail,
                    receipt = decoded,
                )
            }
            is LoadedReceipt.UnsupportedSchema -> KodexBindVolumeOutcome.RescueRequired(
                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                detail = loaded.detail,
                receipt = decoded,
            )
            is LoadedReceipt.TransientIo -> KodexBindVolumeOutcome.Ineligible(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = loaded.detail,
            )
            is LoadedReceipt.Rescue -> KodexBindVolumeOutcome.RescueRequired(
                reason = loaded.reason,
                detail = loaded.detail,
                receipt = decoded,
            )
            LoadedReceipt.Absent -> KodexBindVolumeOutcome.Rejected(
                reason = KodexInstallationFailureReason.InstallationNotInitialized,
                detail = "Installation receipt is absent.",
            )
        }
    }

    private suspend fun preCheckHandoffInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): HandoffPreCheckFailure? {
        val loaded = loadAndValidateReceiptInLock(canonicalLayout, ready)
        val handedTuple = expectation.linuxHandoffDirTuple
        return when (loaded) {
            LoadedReceipt.Absent -> if (handedTuple != null) {
                HandoffPreCheckFailure.Permanent(
                    handoffReason = KodexHandoffRejectionReason.InstallationUnbound,
                    code = "handoff_v2_tuple_without_receipt",
                    detail = "Linux schema 2 handoff tuple rejected because installation receipt is absent.",
                )
            } else {
                HandoffPreCheckFailure.Permanent(
                    handoffReason = KodexHandoffRejectionReason.InstallationUnbound,
                    code = "installation_unbound",
                    detail = "Installation has no committed receipt during handoff verification.",
                )
            }
            is LoadedReceipt.UnsupportedSchema -> HandoffPreCheckFailure.Permanent(
                handoffReason = KodexHandoffRejectionReason.RescueRequired,
                code = "unsupported_receipt_schema",
                detail = loaded.detail,
            )
            is LoadedReceipt.VolumeEvidenceUnavailable -> if (loaded.transient) {
                HandoffPreCheckFailure.Failed(
                    handoffReason = KodexHandoffRejectionReason.IneligibleInstallation,
                    code = "volume_evidence_unavailable",
                    detail = loaded.detail,
                )
            } else {
                HandoffPreCheckFailure.Permanent(
                    handoffReason = KodexHandoffRejectionReason.RescueRequired,
                    code = "volume_evidence_unavailable",
                    detail = loaded.detail,
                )
            }
            is LoadedReceipt.TransientIo -> HandoffPreCheckFailure.Failed(
                handoffReason = KodexHandoffRejectionReason.IneligibleInstallation,
                code = "transient_io_failure",
                detail = loaded.detail,
            )
            is LoadedReceipt.Rescue -> HandoffPreCheckFailure.Permanent(
                handoffReason = KodexHandoffRejectionReason.RescueRequired,
                code = loaded.reason.toBlockCode(),
                detail = loaded.detail,
            )
            is LoadedReceipt.Valid -> {
                val receipt = loaded.receipt
                val domain = loaded.domain
                val running = platform.inspectRunningImage(compiledVersion)
                val runningSemVer = KodexSemVer.parseOrNull(running.compiledVersion)
                    ?: return HandoffPreCheckFailure.Permanent(
                        handoffReason = KodexHandoffRejectionReason.RunningImageMismatch,
                        code = "invalid_compiled_version",
                        detail = "Running compiledVersion is not a strict X.Y.Z tuple.",
                    )
                val expectedSemVer = KodexSemVer.parse(expectation.expectedVersion)

                if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
                    if (domain !is VerifiedVolumeDomain.LinuxExt4V2) {
                        return HandoffPreCheckFailure.Permanent(
                            handoffReason = KodexHandoffRejectionReason.RescueRequired,
                            code = "v2_volume_evidence_missing",
                            detail = "Schema 2 receipt requires verified Linux ext4 volume evidence.",
                        )
                    }
                    if (handedTuple == null) {
                        return HandoffPreCheckFailure.Failed(
                            handoffReason = KodexHandoffRejectionReason.RunningImageMismatch,
                            code = "handoff_missing_v2_tuple",
                            detail = "Linux schema 2 automatic handoff requires directory verification tuple.",
                        )
                    }
                    if (handedTuple != domain.toHandoffDirTuple()) {
                        return HandoffPreCheckFailure.Failed(
                            handoffReason = KodexHandoffRejectionReason.RunningImageMismatch,
                            code = "handoff_v2_tuple_mismatch",
                            detail = "Linux schema 2 handoff directory tuple does not match live directory or mount.",
                        )
                    }
                    val linuxRunning = running.evidence as? KodexRunningImageEvidence.LinuxProcSelfExe
                    if (linuxRunning == null ||
                        linuxRunning.liveMountId != domain.liveMountId ||
                        linuxRunning.fileIdentity.volumeId != domain.rawDirectoryIdentity.volumeId
                    ) {
                        return HandoffPreCheckFailure.Failed(
                            handoffReason = KodexHandoffRejectionReason.RunningImageMismatch,
                            code = "handoff_running_mount_mismatch",
                            detail = "Running Linux executable is not on the verified schema 2 installation mount.",
                        )
                    }
                } else if (handedTuple != null) {
                    return HandoffPreCheckFailure.Permanent(
                        handoffReason = KodexHandoffRejectionReason.BindingMismatch,
                        code = "handoff_v2_tuple_for_v1_receipt",
                        detail = "Linux schema 2 handoff tuple cannot be used with a schema 1 installation receipt.",
                    )
                }

                val binding = receipt.binding()
                if (!binding.matchesReleaseOrigin(expectation.releaseOrigin) ||
                    binding.allowInsecureLoopback != expectation.allowInsecureLoopback
                ) {
                    return HandoffPreCheckFailure.Permanent(
                        handoffReason = KodexHandoffRejectionReason.BindingMismatch,
                        code = "handoff_binding_mismatch",
                        detail = "Installation binding (${binding.releaseOrigin}) does not match handoff expectation (${expectation.releaseOrigin}).",
                    )
                }

                // Verify running image & receipt expectation BEFORE allowing any reconcile mutation.
                if (runningSemVer < expectedSemVer) {
                    return HandoffPreCheckFailure.Failed(
                        handoffReason = KodexHandoffRejectionReason.DowngradeOrUnexpectedReplacement,
                        code = "handoff_running_version_below_expected",
                        detail = "Running executable version ${running.compiledVersion} is older than handoff target ${expectation.expectedVersion}.",
                    )
                }
                val linuxRunning = running.evidence as? KodexRunningImageEvidence.LinuxProcSelfExe
                if (runningSemVer == expectedSemVer && linuxRunning != null && linuxRunning.sha256 != expectation.expectedSha256) {
                    return HandoffPreCheckFailure.Failed(
                        handoffReason = KodexHandoffRejectionReason.ExpectedVersionOrDigestMismatch,
                        code = "handoff_running_digest_mismatch",
                        detail = "Running executable matches expected version ${expectation.expectedVersion} but SHA-256 differs.",
                    )
                }
                val candidateArtifacts = listOfNotNull(receipt.active, receipt.pending?.target)
                val highestReceiptSemVer = candidateArtifacts.map { KodexSemVer.parse(it.version) }.maxOrNull()
                if (highestReceiptSemVer == null || highestReceiptSemVer < expectedSemVer) {
                    return HandoffPreCheckFailure.Failed(
                        handoffReason = KodexHandoffRejectionReason.DowngradeOrUnexpectedReplacement,
                        code = "handoff_receipt_version_below_expected",
                        detail = "Receipt artifacts are older than handoff target ${expectation.expectedVersion}.",
                    )
                }
                if (highestReceiptSemVer == expectedSemVer &&
                    candidateArtifacts.none { it.version == expectation.expectedVersion && it.sha256 == expectation.expectedSha256 }
                ) {
                    return HandoffPreCheckFailure.Failed(
                        handoffReason = KodexHandoffRejectionReason.ExpectedVersionOrDigestMismatch,
                        code = "handoff_receipt_digest_mismatch",
                        detail = "Receipt matches expected version ${expectation.expectedVersion} but SHA-256 differs.",
                    )
                }
                null
            }
        }
    }

    private suspend fun verifyHandoffAfterReconcile(
        receipt: KodexInstallationReceipt,
        liveEntry: KodexRegularFileInspection.Regular,
        domain: VerifiedVolumeDomain,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): KodexHandoffVerification {
        val binding = receipt.binding()
        if (!binding.matchesReleaseOrigin(expectation.releaseOrigin) ||
            binding.allowInsecureLoopback != expectation.allowInsecureLoopback
        ) {
            return KodexHandoffVerification.Rejected(
                reason = KodexHandoffRejectionReason.BindingMismatch,
                detail = "Installation binding (${binding.releaseOrigin}) does not match handoff expectation (${expectation.releaseOrigin}).",
            )
        }

        // Re-check Linux v2 tuple rule against reconciled schema/domain.
        if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersionV2) {
            if (domain !is VerifiedVolumeDomain.LinuxExt4V2) {
                return KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.RescueRequired,
                    detail = "Schema 2 receipt requires verified Linux ext4 volume evidence.",
                )
            }
            val handedTuple = expectation.linuxHandoffDirTuple
            if (handedTuple == null || handedTuple != domain.toHandoffDirTuple()) {
                return KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.RunningImageMismatch,
                    detail = "Linux schema 2 handoff directory tuple is missing or does not match live mount.",
                )
            }
        } else if (expectation.linuxHandoffDirTuple != null) {
            return KodexHandoffVerification.Rejected(
                reason = KodexHandoffRejectionReason.BindingMismatch,
                detail = "Linux schema 2 handoff tuple cannot be used with a schema 1 installation receipt.",
            )
        }

        val active = receipt.active
            ?: return KodexHandoffVerification.Rejected(
                reason = KodexHandoffRejectionReason.RescueRequired,
                detail = "Committed receipt is missing active artifact.",
            )

        val running = platform.inspectRunningImage(compiledVersion)
        val expectedSemVer = KodexSemVer.parse(expectation.expectedVersion)
        val activeSemVer = KodexSemVer.parse(active.version)

        // Case 1: Running image matches verified live entry on disk.
        if (runningMatchesArtifactInDomain(running, active, liveEntry, domain)) {
            return when {
                activeSemVer == expectedSemVer && active.sha256 == expectation.expectedSha256 -> {
                    KodexHandoffVerification.ExactMatch(active = active, receipt = receipt)
                }
                activeSemVer > expectedSemVer -> {
                    KodexHandoffVerification.AcceptedNewerVersion(
                        active = active,
                        expectedVersion = expectation.expectedVersion,
                        receipt = receipt,
                    )
                }
                activeSemVer == expectedSemVer -> {
                    KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.ExpectedVersionOrDigestMismatch,
                        detail = "Installed entry matches expected version ${expectation.expectedVersion} but SHA-256 differs.",
                    )
                }
                else -> {
                    KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.DowngradeOrUnexpectedReplacement,
                        detail = "Installed entry ${active.version} is older than handoff target ${expectation.expectedVersion}.",
                    )
                }
            }
        }

        // Case 2: Concurrent upgrade replaced entry B -> C immediately after exec started B.
        if (activeSemVer > expectedSemVer && runningMatchesSupersededExpectedArtifactInDomain(running, expectation, receipt, domain)) {
            return KodexHandoffVerification.SupersededByNewerInstalled(
                runningVersion = running.compiledVersion,
                installed = active,
                receipt = receipt,
            )
        }

        return KodexHandoffVerification.Rejected(
            reason = KodexHandoffRejectionReason.RunningImageMismatch,
            detail = "Running executable identity does not match expected handoff target or verified installed entry.",
        )
    }

    private suspend fun reconcileInLockDetailed(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): ReconcileDetailed {
        val loadedReceipt = loadAndValidateReceiptInLock(canonicalLayout, ready)
        val entry = inspectFileInDirectory(
            canonicalInstallDir = ready.canonicalInstallDir,
            fileName = canonicalLayout.entryFileName,
            ready = ready,
            computeSha256 = true,
        )

        val (receipt, domain) = when (loadedReceipt) {
            is LoadedReceipt.UnsupportedSchema -> {
                return ReconcileDetailed.UnsupportedSchema(loadedReceipt.schemaVersion, loadedReceipt.detail)
            }
            is LoadedReceipt.VolumeEvidenceUnavailable -> {
                return ReconcileDetailed.VolumeEvidenceUnavailable(
                    detail = loadedReceipt.detail,
                    transient = loadedReceipt.transient,
                    receipt = loadedReceipt.receipt,
                    mutated = false,
                )
            }
            is LoadedReceipt.TransientIo -> {
                return ReconcileDetailed.Ineligible(
                    reason = KodexEligibilityRejectionReason.TransientIoFailure,
                    detail = loadedReceipt.detail,
                    mutated = false,
                )
            }
            is LoadedReceipt.Rescue -> {
                return ReconcileDetailed.RescueRequired(
                    reason = loadedReceipt.reason,
                    detail = loadedReceipt.detail,
                    receipt = loadedReceipt.receipt,
                )
            }
            LoadedReceipt.Absent -> {
                return when (entry) {
                    KodexRegularFileInspection.Absent -> {
                        val dirNames = safeListDirectoryNames(ready.canonicalInstallDir)
                        if (dirNames == null) {
                            ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.ReceiptMissingWithBackupArtifacts,
                                detail = "Unable to enumerate installation directory while receipt is absent.",
                                receipt = null,
                            )
                        } else {
                            val strayBackups = dirNames.filter(::isOwnedKodexBackupFileName)
                            if (strayBackups.isNotEmpty()) {
                                ReconcileDetailed.RescueRequired(
                                    reason = KodexRescueReason.ReceiptMissingWithBackupArtifacts,
                                    detail = "Receipt is missing while installation backup artifacts exist: ${strayBackups.joinToString(", ")}.",
                                    receipt = null,
                                )
                            } else {
                                ReconcileDetailed.Uninstalled
                            }
                        }
                    }
                    is KodexRegularFileInspection.Regular -> ReconcileDetailed.UnboundEntry(entry)
                    is KodexRegularFileInspection.Invalid -> if (entry.reason == KodexEligibilityRejectionReason.TransientIoFailure) {
                        ReconcileDetailed.Ineligible(
                            reason = KodexEligibilityRejectionReason.TransientIoFailure,
                            detail = entry.detail,
                            mutated = false,
                        )
                    } else {
                        ReconcileDetailed.RescueRequired(
                            reason = KodexRescueReason.InvalidEntryFile,
                            detail = "Entry file is invalid (${entry.reason}): ${entry.detail}",
                            receipt = null,
                        )
                    }
                }
            }
            is LoadedReceipt.Valid -> loadedReceipt.receipt to loadedReceipt.domain
        }

        if (entry is KodexRegularFileInspection.Invalid && entry.reason == KodexEligibilityRejectionReason.TransientIoFailure) {
            return ReconcileDetailed.Ineligible(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = entry.detail,
                mutated = false,
            )
        }

        return when (receipt.phase) {
            KodexTransactionPhase.Committed -> {
                val active = receipt.active
                    ?: return ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Committed receipt lacks active artifact.",
                        receipt = receipt,
                    )
                if (entry is KodexRegularFileInspection.Regular && entryMatchesArtifactInDomain(entry, active, domain)) {
                    val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, receipt).receipt
                    ReconcileDetailed.Healthy(receipt = swept, entry = entry, domain = domain)
                } else {
                    ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                        detail = "Live entry does not match committed receipt active artifact.",
                        receipt = receipt,
                    )
                }
            }

            KodexTransactionPhase.FreshStaging -> {
                val pending = receipt.pending
                    ?: return ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "FreshStaging receipt lacks pending transaction.",
                        receipt = receipt,
                    )
                when {
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifactInDomain(entry, pending.target, domain) -> {
                        val projectedId = projectFileIdentity(entry.fileIdentity, entry.liveMountId, entry.liveDeviceId, domain)
                            ?: return ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.UnexpectedEntryDuringFreshStaging,
                                detail = "FreshStaging entry failed volume/mount projection.",
                                receipt = receipt,
                            )
                        val finalizedArtifact = pending.target.copy(
                            fileIdentity = projectedId,
                            imageEvidence = entry.imageEvidence ?: pending.target.imageEvidence,
                        )
                        val committed = receipt.copy(
                            phase = KodexTransactionPhase.Committed,
                            active = finalizedArtifact,
                            pending = null,
                            updatedAtEpochMs = nowEpochMillis(),
                        )
                        if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                            return ReconcileDetailed.Ineligible(
                                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                                detail = "Installation directory or mount changed before persisting recovered FreshStaging receipt.",
                                mutated = false,
                            )
                        }
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committed)) {
                            return ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to write recovered Committed receipt after FreshStaging.",
                                receipt = receipt,
                            )
                        }
                        ReconcileDetailed.RecoveredCommitted(receipt = committed, entry = entry, domain = domain)
                    }
                    entry is KodexRegularFileInspection.Absent -> {
                        if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                            return ReconcileDetailed.Ineligible(
                                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                                detail = "Installation directory or mount changed before rolling back FreshStaging receipt.",
                                mutated = false,
                            )
                        }
                        val stagedDelete = platform.trySweepUnreferencedStagingFile(ready.canonicalInstallDir, pending.stagedFileName)
                        val receiptDelete = platform.deleteOwnedFile(canonicalLayout.receiptPath)
                        if (receiptDelete is KodexDeleteResult.Deleted || receiptDelete is KodexDeleteResult.AlreadyAbsent) {
                            ReconcileDetailed.RecoveredRolledBackToUninstalled(
                                cleanedStagedFile = stagedDelete is KodexDeleteResult.Deleted,
                            )
                        } else {
                            ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                                detail = "FreshStaging entry is absent, but uncommitted receipt could not be removed.",
                                receipt = receipt,
                            )
                        }
                    }
                    else -> ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.UnexpectedEntryDuringFreshStaging,
                        detail = "Entry is neither absent nor matching FreshStaging target.",
                        receipt = receipt,
                    )
                }
            }

            KodexTransactionPhase.Replacing -> {
                val pending = receipt.pending
                val previous = pending?.previous
                val backupFileName = pending?.backupFileName
                if (pending == null || previous == null || backupFileName == null) {
                    return ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Replacing receipt is missing pending previous artifact or backup filename.",
                        receipt = receipt,
                    )
                }
                when {
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifactInDomain(entry, pending.target, domain) -> {
                        val projectedId = projectFileIdentity(entry.fileIdentity, entry.liveMountId, entry.liveDeviceId, domain)
                            ?: return ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.UnexpectedEntryDuringReplacing,
                                detail = "Replacing target entry failed volume/mount projection.",
                                receipt = receipt,
                            )
                        val finalizedArtifact = pending.target.copy(
                            fileIdentity = projectedId,
                            imageEvidence = entry.imageEvidence ?: pending.target.imageEvidence,
                        )
                        val newLastRescue = KodexRetainedArtifact(fileName = backupFileName, artifact = previous)
                        val combinedRetired = buildList {
                            addAll(receipt.retiredBackups.filter { it.fileName != backupFileName })
                            val priorRescue = receipt.lastRescueBackup
                            if (priorRescue != null && priorRescue.fileName != backupFileName && none { it.fileName == priorRescue.fileName }) {
                                add(priorRescue)
                            }
                        }
                        val committed = receipt.copy(
                            phase = KodexTransactionPhase.Committed,
                            active = finalizedArtifact,
                            pending = null,
                            lastRescueBackup = newLastRescue,
                            retiredBackups = combinedRetired,
                            updatedAtEpochMs = nowEpochMillis(),
                        )
                        if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                            return ReconcileDetailed.Ineligible(
                                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                                detail = "Installation directory or mount changed before persisting recovered Replacing receipt.",
                                mutated = false,
                            )
                        }
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committed)) {
                            return ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to write recovered Committed receipt after Replacing.",
                                receipt = receipt,
                            )
                        }
                        val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, committed).receipt
                        ReconcileDetailed.RecoveredCommitted(receipt = swept, entry = entry, domain = domain)
                    }
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifactInDomain(entry, previous, domain) -> {
                        val combinedRetired = buildList {
                            addAll(receipt.retiredBackups)
                            val sameAsRescue = receipt.lastRescueBackup?.fileName == backupFileName
                            if (!sameAsRescue && none { it.fileName == backupFileName }) {
                                add(KodexRetainedArtifact(fileName = backupFileName, artifact = previous))
                            }
                        }
                        val restored = receipt.copy(
                            phase = KodexTransactionPhase.Committed,
                            active = previous,
                            pending = null,
                            retiredBackups = combinedRetired,
                            updatedAtEpochMs = nowEpochMillis(),
                        )
                        if (verifyLockedDirectory(canonicalLayout, ready) == null) {
                            return ReconcileDetailed.Ineligible(
                                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                                detail = "Installation directory or mount changed before rolling back Replacing receipt.",
                                mutated = false,
                            )
                        }
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, restored)) {
                            return ReconcileDetailed.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to persist restored Committed receipt during Replacing rollback.",
                                receipt = receipt,
                            )
                        }
                        safeCleanupOwnedStagingFile(canonicalLayout, ready, pending.stagedFileName, entry.fileIdentity)
                        val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, restored).receipt
                        ReconcileDetailed.RecoveredRolledBack(receipt = swept, entry = entry, domain = domain)
                    }
                    else -> ReconcileDetailed.RescueRequired(
                        reason = KodexRescueReason.UnexpectedEntryDuringReplacing,
                        detail = "Entry matches neither previous nor target artifact during Replacing reconciliation.",
                        receipt = receipt,
                    )
                }
            }
        }
    }

    private suspend fun rollbackReplacingToPreviousInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        replacingReceipt: KodexInstallationReceipt,
        previous: KodexInstalledArtifact,
        liveEntryIdentity: KodexFileIdentity,
        backupFileName: String,
        stagedFileName: String,
    ): KodexInstallOutcome.RescueRequired? {
        val combinedRetired = buildList {
            addAll(replacingReceipt.retiredBackups)
            val sameAsRescue = replacingReceipt.lastRescueBackup?.fileName == backupFileName
            if (!sameAsRescue && none { it.fileName == backupFileName }) {
                add(KodexRetainedArtifact(fileName = backupFileName, artifact = previous))
            }
        }
        val restored = replacingReceipt.copy(
            phase = KodexTransactionPhase.Committed,
            active = previous,
            pending = null,
            retiredBackups = combinedRetired,
            updatedAtEpochMs = nowEpochMillis(),
        )
        if (verifyLockedDirectory(canonicalLayout, ready) == null) {
            return KodexInstallOutcome.RescueRequired(
                reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                detail = "Installation directory or mount changed before restoring Committed receipt after failed replace.",
                receipt = replacingReceipt,
            )
        }
        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, restored)) {
            return KodexInstallOutcome.RescueRequired(
                reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                detail = "Atomic replace left old entry intact, but restoring Committed receipt failed.",
                receipt = replacingReceipt,
            )
        }
        safeCleanupOwnedStagingFile(canonicalLayout, ready, stagedFileName, liveEntryIdentity)
        sweepRetiredBackupsInLock(canonicalLayout, ready, restored)
        return null
    }

    private suspend fun sweepRetiredBackupsInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        receipt: KodexInstallationReceipt,
    ): RetiredSweepResult {
        if (receipt.retiredBackups.isEmpty()) {
            return RetiredSweepResult(receipt = receipt, removed = emptyList(), deferred = emptyList())
        }
        val preservedRescueName = receipt.lastRescueBackup?.fileName
        val removed = mutableListOf<String>()
        val deferred = mutableListOf<String>()
        val remaining = mutableListOf<KodexRetainedArtifact>()

        for (retained in receipt.retiredBackups) {
            if (!isOwnedKodexBackupFileName(retained.fileName) || retained.fileName == preservedRescueName) {
                continue
            }
            val backupPath = canonicalLayout.backupPath(retained.fileName)
            when (platform.deleteOwnedFile(backupPath)) {
                KodexDeleteResult.Deleted -> removed.add(retained.fileName)
                KodexDeleteResult.AlreadyAbsent -> Unit
                is KodexDeleteResult.Busy,
                is KodexDeleteResult.Failed,
                -> {
                    deferred.add(retained.fileName)
                    remaining.add(retained)
                }
            }
        }

        val updated = if (remaining.size != receipt.retiredBackups.size && verifyLockedDirectory(canonicalLayout, ready) != null) {
            val candidate = receipt.copy(
                retiredBackups = remaining,
                updatedAtEpochMs = nowEpochMillis(),
            )
            if (tryWriteReceiptAtomically(ready.canonicalInstallDir, candidate)) candidate else receipt
        } else {
            receipt
        }
        return RetiredSweepResult(receipt = updated, removed = removed, deferred = deferred)
    }

    private suspend fun verifyLockedDirectory(
        canonicalLayout: KodexInstallationLayout,
        preReady: KodexInstallationEligibility.Ready,
    ): KodexInstallationEligibility.Ready? {
        val rechecked = platform.inspectInstallation(canonicalLayout)
            .effectiveEligibility(canonicalLayout.targetPlatform) as? KodexInstallationEligibility.Ready
            ?: return null
        if (!readyMatchesPreLock(rechecked, preReady)) return null
        return rechecked
    }

    private fun readyMatchesPreLock(
        rechecked: KodexInstallationEligibility.Ready,
        preReady: KodexInstallationEligibility.Ready,
    ): Boolean {
        if (rechecked.canonicalInstallDir != preReady.canonicalInstallDir) return false
        if (rechecked.directoryIdentity != preReady.directoryIdentity) return false
        if (rechecked.isOfficialDefaultDirectory != preReady.isOfficialDefaultDirectory) return false
        // Stop on mid-operation mount change even if filesystem UUID is identical.
        if (rechecked.effectiveLiveMountId() != preReady.effectiveLiveMountId()) return false
        if (rechecked.liveDeviceId != preReady.liveDeviceId) return false
        val preExt4 = preReady.linuxVolumeEvidence as? KodexLinuxVolumeEvidence.Ext4Uuid
        val curExt4 = rechecked.linuxVolumeEvidence as? KodexLinuxVolumeEvidence.Ext4Uuid
        if (preExt4 != null && curExt4 != preExt4) return false
        if (preExt4 == null && curExt4 != null) return false
        return true
    }

    private suspend fun inspectFileInDirectory(
        canonicalInstallDir: Path,
        fileName: String,
        ready: KodexInstallationEligibility.Ready,
        computeSha256: Boolean,
    ): KodexRegularFileInspection = platform.inspectRegularFileInDirectory(
        installDir = canonicalInstallDir,
        fileName = fileName,
        expectedDirIdentity = ready.directoryIdentity,
        expectedMountId = ready.effectiveLiveMountId(),
        computeSha256 = computeSha256,
    )

    private suspend fun verifyStagedFileInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        stagedFileName: String,
        domain: VerifiedVolumeDomain,
        liveEntryIdentity: KodexFileIdentity?,
        target: EnvironmentCliTarget,
    ): VerifiedStagedFile? {
        val stagedPath = canonicalLayout.stagedPath(stagedFileName)
        var staged = inspectFileInDirectory(ready.canonicalInstallDir, stagedFileName, ready, computeSha256 = true)
            as? KodexRegularFileInspection.Regular
            ?: return null
        var projected = projectFileIdentity(staged.fileIdentity, staged.liveMountId, staged.liveDeviceId, domain)
            ?: return null
        if (!staged.ownerVerified) return null
        if (liveEntryIdentity != null && staged.fileIdentity.sameFileAs(liveEntryIdentity)) return null
        if (staged.size != target.size || staged.sha256 != target.sha256) return null

        if (!staged.isExecutable) {
            try {
                platform.markExecutableAndSync(stagedPath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return null
            }
            staged = inspectFileInDirectory(ready.canonicalInstallDir, stagedFileName, ready, computeSha256 = true)
                as? KodexRegularFileInspection.Regular
                ?: return null
            projected = projectFileIdentity(staged.fileIdentity, staged.liveMountId, staged.liveDeviceId, domain)
                ?: return null
            if (!staged.ownerVerified || !staged.isExecutable) return null
            if (liveEntryIdentity != null && staged.fileIdentity.sameFileAs(liveEntryIdentity)) return null
            if (staged.size != target.size || staged.sha256 != target.sha256) return null
        }
        return VerifiedStagedFile(regular = staged, projectedIdentity = projected)
    }

    private suspend fun loadAndValidateReceiptInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): LoadedReceipt = when (val read = platform.readPrivateText(canonicalLayout.receiptPath, MaxKodexInstallationReceiptBytes)) {
        KodexPrivateTextRead.Absent -> LoadedReceipt.Absent
        is KodexPrivateTextRead.Invalid -> if (read.reason == KodexEligibilityRejectionReason.TransientIoFailure) {
            LoadedReceipt.TransientIo(detail = read.detail)
        } else {
            LoadedReceipt.Rescue(
                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                detail = "Receipt file failed private regular-file check (${read.reason}): ${read.detail}",
                receipt = null,
            )
        }
        is KodexPrivateTextRead.TooLarge -> LoadedReceipt.Rescue(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Receipt file exceeds maximum allowed size (${read.maxBytes} bytes).",
            receipt = null,
        )
        is KodexPrivateTextRead.Failed -> LoadedReceipt.Rescue(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Failed to read installation receipt: ${read.detail}",
            receipt = null,
        )
        is KodexPrivateTextRead.Content -> {
            val decoded = decodeKodexInstallationReceipt(read.text)
                ?: return LoadedReceipt.Rescue(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Receipt JSON is corrupt, truncated, or contains unknown fields.",
                    receipt = null,
                )
            validateDecodedReceiptInLock(decoded, canonicalLayout, ready)
        }
    }

    private fun validateDecodedReceiptInLock(
        decoded: KodexInstallationReceipt,
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): LoadedReceipt {
        if (decoded.schemaVersion != KodexInstallationReceiptSchemaVersion &&
            decoded.schemaVersion != KodexInstallationReceiptSchemaVersionV2
        ) {
            return LoadedReceipt.UnsupportedSchema(
                schemaVersion = decoded.schemaVersion,
                detail = "Unsupported installation receipt schema version ${decoded.schemaVersion}.",
            )
        }
        val structural = validateReceiptInvariantsOnly(
            receipt = decoded,
            layout = canonicalLayout,
            isOfficialDefaultDirectory = ready.isOfficialDefaultDirectory,
        )
        if (structural != null) {
            return LoadedReceipt.Rescue(reason = structural.reason, detail = structural.detail, receipt = decoded)
        }
        return when (decoded.schemaVersion) {
            KodexInstallationReceiptSchemaVersion -> {
                if (decoded.directoryIdentity != ready.directoryIdentity) {
                    LoadedReceipt.Rescue(
                        reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                        detail = "Receipt directory identity does not match current installation directory.",
                        receipt = decoded,
                    )
                } else {
                    LoadedReceipt.Valid(
                        receipt = decoded,
                        domain = VerifiedVolumeDomain.LegacyV1(
                            directoryIdentity = ready.directoryIdentity,
                            liveMountId = ready.effectiveLiveMountId(),
                            liveDeviceId = ready.liveDeviceId,
                        ),
                    )
                }
            }
            KodexInstallationReceiptSchemaVersionV2 -> {
                when (val evidence = ready.linuxVolumeEvidence) {
                    is KodexLinuxVolumeEvidence.Ext4Uuid -> {
                        val v2Domain = buildLinuxExt4DomainOrNull(ready, evidence)
                            ?: return LoadedReceipt.VolumeEvidenceUnavailable(
                                detail = "Linux ext4 volume evidence conflicts with live directory metadata.",
                                transient = false,
                                receipt = decoded,
                            )
                        if (decoded.directoryIdentity != v2Domain.persistedDirectoryIdentity) {
                            LoadedReceipt.Rescue(
                                reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                                detail = "Schema 2 receipt volume or directory identity does not match current installation directory.",
                                receipt = decoded,
                            )
                        } else {
                            LoadedReceipt.Valid(receipt = decoded, domain = v2Domain)
                        }
                    }
                    is KodexLinuxVolumeEvidence.TransientUnavailable -> LoadedReceipt.VolumeEvidenceUnavailable(
                        detail = "Linux filesystem volume evidence is temporarily unavailable for schema 2 receipt.",
                        transient = true,
                        receipt = decoded,
                    )
                    is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout -> LoadedReceipt.VolumeEvidenceUnavailable(
                        detail = "Current filesystem or mount layout does not support schema 2 Linux ext4 UUID verification.",
                        transient = false,
                        receipt = decoded,
                    )
                    is KodexLinuxVolumeEvidence.ConflictOrInvalid -> LoadedReceipt.VolumeEvidenceUnavailable(
                        detail = "Linux filesystem volume evidence reported a mount or layout conflict.",
                        transient = false,
                        receipt = decoded,
                    )
                    null -> LoadedReceipt.VolumeEvidenceUnavailable(
                        detail = "Linux filesystem volume evidence is unavailable for schema 2 receipt.",
                        transient = false,
                        receipt = decoded,
                    )
                }
            }
            else -> LoadedReceipt.UnsupportedSchema(
                schemaVersion = decoded.schemaVersion,
                detail = "Unsupported installation receipt schema version ${decoded.schemaVersion}.",
            )
        }
    }

    private fun selectDomainForNewReceipt(
        ready: KodexInstallationEligibility.Ready,
        targetPlatform: String,
    ): NewInstallDomainSelection {
        val isLinux = platform.osPlatform() == OsPlatform.Linux || isLinuxTargetPlatform(targetPlatform)
        if (!isLinux) {
            if (ready.directoryIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
                return NewInstallDomainSelection.Rejected(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Non-Linux installation directory cannot use a linux-ext4 volume domain.",
                )
            }
            return NewInstallDomainSelection.Selected(
                schemaVersion = KodexInstallationReceiptSchemaVersion,
                domain = VerifiedVolumeDomain.LegacyV1(
                    directoryIdentity = ready.directoryIdentity,
                    liveMountId = ready.effectiveLiveMountId(),
                    liveDeviceId = ready.liveDeviceId,
                ),
            )
        }

        return when (val evidence = ready.linuxVolumeEvidence) {
            is KodexLinuxVolumeEvidence.Ext4Uuid -> {
                val v2Domain = buildLinuxExt4DomainOrNull(ready, evidence)
                    ?: return NewInstallDomainSelection.Rejected(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Linux ext4 volume evidence conflicts with live directory metadata.",
                    )
                NewInstallDomainSelection.Selected(
                    schemaVersion = KodexInstallationReceiptSchemaVersionV2,
                    domain = v2Domain,
                )
            }
            is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout -> {
                if (ready.directoryIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
                    return NewInstallDomainSelection.Rejected(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Schema 1 installation directory cannot use a linux-ext4 volume identifier.",
                    )
                }
                NewInstallDomainSelection.Selected(
                    schemaVersion = KodexInstallationReceiptSchemaVersion,
                    domain = VerifiedVolumeDomain.LegacyV1(
                        directoryIdentity = ready.directoryIdentity,
                        liveMountId = ready.effectiveLiveMountId(),
                        liveDeviceId = ready.liveDeviceId,
                    ),
                )
            }
            is KodexLinuxVolumeEvidence.TransientUnavailable -> NewInstallDomainSelection.Rejected(
                reason = KodexEligibilityRejectionReason.TransientIoFailure,
                detail = "Linux filesystem volume evidence is temporarily unavailable; refusing to downgrade to schema 1.",
            )
            is KodexLinuxVolumeEvidence.ConflictOrInvalid -> NewInstallDomainSelection.Rejected(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Linux filesystem volume evidence reported a mount or layout conflict; refusing to downgrade to schema 1.",
            )
            null -> NewInstallDomainSelection.Rejected(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Linux filesystem volume evidence is unavailable; refusing to downgrade to schema 1.",
            )
        }
    }

    private fun classifyReceiptForStatus(
        receipt: KodexInstallationReceipt,
        layout: KodexInstallationLayout,
        eligibility: KodexInstallationEligibility,
    ): StatusReceiptClassification {
        if (receipt.schemaVersion != KodexInstallationReceiptSchemaVersion &&
            receipt.schemaVersion != KodexInstallationReceiptSchemaVersionV2
        ) {
            return StatusReceiptClassification(
                status = KodexReceiptStatus.UnsupportedSchemaVersion(receipt.schemaVersion),
                rescueDetail = "Unsupported installation receipt schema version ${receipt.schemaVersion}.",
                domain = null,
                volumeDomain = null,
                crossDeviceChangeGuaranteed = null,
            )
        }

        val ready = eligibility as? KodexInstallationEligibility.Ready
        val domainLabel = receiptVolumeDomainLabel(receipt)
        val structural = validateReceiptInvariantsOnly(
            receipt = receipt,
            layout = layout,
            isOfficialDefaultDirectory = ready?.isOfficialDefaultDirectory,
        )
        if (structural != null) {
            return StatusReceiptClassification(
                status = KodexReceiptStatus.CorruptOrInvalid(structural.detail),
                rescueDetail = structural.detail,
                domain = null,
                volumeDomain = domainLabel,
                crossDeviceChangeGuaranteed = false,
            )
        }

        if (receipt.schemaVersion == KodexInstallationReceiptSchemaVersion) {
            if (ready != null && receipt.directoryIdentity != ready.directoryIdentity) {
                val detail = "Receipt directory identity does not match current installation directory."
                return StatusReceiptClassification(
                    status = KodexReceiptStatus.VolumeEvidenceMismatch(detail),
                    rescueDetail = detail,
                    domain = null,
                    volumeDomain = domainLabel,
                    crossDeviceChangeGuaranteed = false,
                )
            }
            val v1Domain = ready?.let {
                VerifiedVolumeDomain.LegacyV1(
                    directoryIdentity = it.directoryIdentity,
                    liveMountId = it.effectiveLiveMountId(),
                    liveDeviceId = it.liveDeviceId,
                )
            }
            return StatusReceiptClassification(
                status = KodexReceiptStatus.Valid(receipt),
                rescueDetail = null,
                domain = v1Domain,
                volumeDomain = domainLabel,
                crossDeviceChangeGuaranteed = false,
            )
        }

        // Schema 2 (Linux ext4 UUID).
        if (ready == null) {
            val isTransient = eligibility is KodexInstallationEligibility.ReadOnlyOrUnsupported &&
                eligibility.reason == KodexEligibilityRejectionReason.TransientIoFailure
            val detail = if (isTransient) {
                "Installation directory is temporarily unavailable for schema 2 verification."
            } else {
                "Installation directory is not eligible for schema 2 verification."
            }
            return StatusReceiptClassification(
                status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = isTransient),
                rescueDetail = if (isTransient) null else detail,
                domain = null,
                volumeDomain = LinuxExt4VolumeDomainLabel,
                crossDeviceChangeGuaranteed = if (isTransient) null else false,
            )
        }

        return when (val evidence = ready.linuxVolumeEvidence) {
            is KodexLinuxVolumeEvidence.Ext4Uuid -> {
                val v2Domain = buildLinuxExt4DomainOrNull(ready, evidence)
                if (v2Domain == null) {
                    val detail = "Linux ext4 volume evidence conflicts with live directory metadata."
                    StatusReceiptClassification(
                        status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = false),
                        rescueDetail = detail,
                        domain = null,
                        volumeDomain = LinuxExt4VolumeDomainLabel,
                        crossDeviceChangeGuaranteed = false,
                    )
                } else if (receipt.directoryIdentity != v2Domain.persistedDirectoryIdentity) {
                    val detail = "Schema 2 receipt volume or directory identity does not match current installation directory."
                    StatusReceiptClassification(
                        status = KodexReceiptStatus.VolumeEvidenceMismatch(detail),
                        rescueDetail = detail,
                        domain = null,
                        volumeDomain = LinuxExt4VolumeDomainLabel,
                        crossDeviceChangeGuaranteed = false,
                    )
                } else {
                    StatusReceiptClassification(
                        status = KodexReceiptStatus.Valid(receipt),
                        rescueDetail = null,
                        domain = v2Domain,
                        volumeDomain = LinuxExt4VolumeDomainLabel,
                        crossDeviceChangeGuaranteed = true,
                    )
                }
            }
            is KodexLinuxVolumeEvidence.TransientUnavailable -> {
                val detail = "Linux filesystem volume evidence is temporarily unavailable."
                StatusReceiptClassification(
                    status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = true),
                    rescueDetail = null,
                    domain = null,
                    volumeDomain = LinuxExt4VolumeDomainLabel,
                    crossDeviceChangeGuaranteed = null,
                )
            }
            is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout -> {
                val detail = "Current filesystem or mount layout does not support schema 2 Linux ext4 UUID verification."
                StatusReceiptClassification(
                    status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = false),
                    rescueDetail = detail,
                    domain = null,
                    volumeDomain = LinuxExt4VolumeDomainLabel,
                    crossDeviceChangeGuaranteed = false,
                )
            }
            is KodexLinuxVolumeEvidence.ConflictOrInvalid -> {
                val detail = "Linux filesystem volume evidence reported a mount or layout conflict."
                StatusReceiptClassification(
                    status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = false),
                    rescueDetail = detail,
                    domain = null,
                    volumeDomain = LinuxExt4VolumeDomainLabel,
                    crossDeviceChangeGuaranteed = false,
                )
            }
            null -> {
                val detail = "Linux filesystem volume evidence is unavailable for schema 2 verification."
                StatusReceiptClassification(
                    status = KodexReceiptStatus.VolumeEvidenceUnavailable(detail = detail, transient = false),
                    rescueDetail = detail,
                    domain = null,
                    volumeDomain = LinuxExt4VolumeDomainLabel,
                    crossDeviceChangeGuaranteed = false,
                )
            }
        }
    }

    private fun inferUnboundVolumeStatus(
        ready: KodexInstallationEligibility.Ready?,
        targetPlatform: String,
    ): Pair<String?, Boolean?> {
        if (ready == null) return null to null
        val isLinux = platform.osPlatform() == OsPlatform.Linux || isLinuxTargetPlatform(targetPlatform)
        if (!isLinux) {
            return directoryVolumeDomainLabel(ready.directoryIdentity.volumeId) to false
        }
        return when (ready.linuxVolumeEvidence) {
            is KodexLinuxVolumeEvidence.Ext4Uuid -> LinuxExt4VolumeDomainLabel to true
            is KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout ->
                directoryVolumeDomainLabel(ready.directoryIdentity.volumeId) to false
            is KodexLinuxVolumeEvidence.TransientUnavailable,
            null,
            -> null to null
            is KodexLinuxVolumeEvidence.ConflictOrInvalid -> null to false
        }
    }

    private fun allocateDistinctTransactionId(forbidden: Set<String>): String? {
        repeat(MaxDistinctTxIdAttempts) {
            val candidate = randomTransactionId()
            if (isValidKodexTransactionId(candidate) && candidate !in forbidden) {
                return candidate
            }
        }
        return null
    }

    private suspend fun readBaselineGenerationUnchecked(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): Long? {
        val loaded = loadAndValidateReceiptInLock(canonicalLayout, ready) as? LoadedReceipt.Valid ?: return null
        return loaded.receipt.takeIf { it.phase == KodexTransactionPhase.Committed }?.generation
    }

    private suspend fun safeCleanupOwnedStagingFile(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
        stagedFileName: String,
        liveEntryIdentity: KodexFileIdentity,
    ) {
        val inspected = inspectFileInDirectory(
            canonicalInstallDir = ready.canonicalInstallDir,
            fileName = stagedFileName,
            ready = ready,
            computeSha256 = false,
        )
        if (inspected !is KodexRegularFileInspection.Regular) return
        if (!inspected.ownerVerified) return
        if (inspected.fileIdentity.sameFileAs(liveEntryIdentity)) return
        platform.trySweepUnreferencedStagingFile(canonicalLayout.installDir, stagedFileName)
    }

    private suspend fun safeListDirectoryNames(dir: Path): List<String>? = try {
        platform.listDirectoryNames(dir)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun tryWriteReceiptAtomically(
        dir: Path,
        receipt: KodexInstallationReceipt,
    ): Boolean = try {
        val encoded = encodeKodexInstallationReceipt(receipt)
        platform.writePrivateTextAtomically(dir, KodexInstallationReceiptFileName, encoded)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

private data class ReplaceFailure(
    val isBusy: Boolean,
    val detail: String,
)

private data class VerifiedStagedFile(
    val regular: KodexRegularFileInspection.Regular,
    val projectedIdentity: KodexFileIdentity,
)

private sealed interface VerifiedVolumeDomain {
    val persistedDirectoryIdentity: KodexDirectoryIdentity

    data class LegacyV1(
        val directoryIdentity: KodexDirectoryIdentity,
        val liveMountId: Long?,
        val liveDeviceId: String?,
    ) : VerifiedVolumeDomain {
        override val persistedDirectoryIdentity: KodexDirectoryIdentity get() = directoryIdentity
    }

    data class LinuxExt4V2(
        val rawDirectoryIdentity: KodexDirectoryIdentity,
        val uuidVolumeId: String,
        val liveMountId: Long,
        val liveDeviceId: String,
    ) : VerifiedVolumeDomain {
        override val persistedDirectoryIdentity: KodexDirectoryIdentity
            get() = rawDirectoryIdentity.copy(volumeId = uuidVolumeId)

        fun toHandoffDirTuple(): KodexLinuxHandoffDirTuple = KodexLinuxHandoffDirTuple(
            deviceId = liveDeviceId,
            directoryId = rawDirectoryIdentity.directoryId,
            mountId = liveMountId,
        )
    }

    fun toHandoffDirTupleOrNull(): KodexLinuxHandoffDirTuple? =
        (this as? LinuxExt4V2)?.toHandoffDirTuple()
}

private sealed interface NewInstallDomainSelection {
    data class Selected(
        val schemaVersion: Int,
        val domain: VerifiedVolumeDomain,
    ) : NewInstallDomainSelection

    data class Rejected(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : NewInstallDomainSelection
}

private data class StatusReceiptClassification(
    val status: KodexReceiptStatus,
    val rescueDetail: String?,
    val domain: VerifiedVolumeDomain?,
    val volumeDomain: String?,
    val crossDeviceChangeGuaranteed: Boolean?,
)

private sealed interface HandoffPreCheckFailure {
    data class Permanent(
        val handoffReason: KodexHandoffRejectionReason,
        val code: String,
        val detail: String,
    ) : HandoffPreCheckFailure

    data class Failed(
        val handoffReason: KodexHandoffRejectionReason,
        val code: String,
        val detail: String,
    ) : HandoffPreCheckFailure

    fun toHandoffRejection(): KodexHandoffVerification.Rejected = when (this) {
        is Permanent -> KodexHandoffVerification.Rejected(handoffReason, detail)
        is Failed -> KodexHandoffVerification.Rejected(handoffReason, detail)
    }

    fun toManagedAdmissionOutcome(): KodexManagedAdmissionOutcome = when (this) {
        is Permanent -> KodexManagedAdmissionOutcome.PermanentBlock(code, detail)
        is Failed -> KodexManagedAdmissionOutcome.Failed(code, detail)
    }
}

private sealed interface ReconcileDetailed {
    data class Healthy(
        val receipt: KodexInstallationReceipt,
        val entry: KodexRegularFileInspection.Regular,
        val domain: VerifiedVolumeDomain,
    ) : ReconcileDetailed

    data class RecoveredCommitted(
        val receipt: KodexInstallationReceipt,
        val entry: KodexRegularFileInspection.Regular,
        val domain: VerifiedVolumeDomain,
    ) : ReconcileDetailed

    data class RecoveredRolledBack(
        val receipt: KodexInstallationReceipt,
        val entry: KodexRegularFileInspection.Regular,
        val domain: VerifiedVolumeDomain,
    ) : ReconcileDetailed

    data class RecoveredRolledBackToUninstalled(val cleanedStagedFile: Boolean) : ReconcileDetailed
    data object Uninstalled : ReconcileDetailed
    data class UnboundEntry(val entry: KodexRegularFileInspection.Regular) : ReconcileDetailed
    data class Ineligible(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
        val mutated: Boolean = false,
    ) : ReconcileDetailed

    data class UnsupportedSchema(
        val schemaVersion: Int,
        val detail: String,
    ) : ReconcileDetailed

    data class VolumeEvidenceUnavailable(
        val detail: String,
        val transient: Boolean,
        val receipt: KodexInstallationReceipt?,
        val mutated: Boolean = false,
    ) : ReconcileDetailed

    data class RescueRequired(
        val reason: KodexRescueReason,
        val detail: String,
        val receipt: KodexInstallationReceipt?,
    ) : ReconcileDetailed

    fun toPublicOutcome(): KodexReconcileOutcome = when (this) {
        is Healthy -> KodexReconcileOutcome.Healthy(receipt, entry)
        is RecoveredCommitted -> KodexReconcileOutcome.RecoveredCommitted(receipt, entry)
        is RecoveredRolledBack -> KodexReconcileOutcome.RecoveredRolledBack(receipt, entry)
        is RecoveredRolledBackToUninstalled -> KodexReconcileOutcome.RecoveredRolledBackToUninstalled(cleanedStagedFile)
        Uninstalled -> KodexReconcileOutcome.Uninstalled
        is UnboundEntry -> KodexReconcileOutcome.UnboundEntry(entry)
        is Ineligible -> KodexReconcileOutcome.Ineligible(reason, detail)
        is UnsupportedSchema -> KodexReconcileOutcome.RescueRequired(KodexRescueReason.CorruptOrInvalidReceipt, detail, null)
        is VolumeEvidenceUnavailable -> if (transient) {
            KodexReconcileOutcome.Ineligible(KodexEligibilityRejectionReason.TransientIoFailure, detail)
        } else {
            KodexReconcileOutcome.RescueRequired(KodexRescueReason.ReceiptDirectoryIdentityMismatch, detail, receipt)
        }
        is RescueRequired -> KodexReconcileOutcome.RescueRequired(reason, detail, receipt)
    }
}

internal fun KodexInstallationInspection.effectiveEligibility(
    expectedTargetPlatform: String,
): KodexInstallationEligibility {
    if (targetPlatform != expectedTargetPlatform) {
        return KodexInstallationEligibility.ReadOnlyOrUnsupported(
            reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
            detail = "Host target platform $targetPlatform does not match requested $expectedTargetPlatform.",
        )
    }
    return eligibility
}

private sealed interface LoadedReceipt {
    data object Absent : LoadedReceipt
    data class Valid(
        val receipt: KodexInstallationReceipt,
        val domain: VerifiedVolumeDomain,
    ) : LoadedReceipt

    data class UnsupportedSchema(
        val schemaVersion: Int,
        val detail: String,
    ) : LoadedReceipt

    data class VolumeEvidenceUnavailable(
        val detail: String,
        val transient: Boolean,
        val receipt: KodexInstallationReceipt,
    ) : LoadedReceipt

    data class TransientIo(
        val detail: String,
    ) : LoadedReceipt

    data class Rescue(
        val reason: KodexRescueReason,
        val detail: String,
        val receipt: KodexInstallationReceipt?,
    ) : LoadedReceipt
}

internal data class ReceiptValidationError(
    val reason: KodexRescueReason,
    val detail: String,
)

private data class CandidateRejection(
    val reason: KodexInstallationFailureReason,
    val detail: String,
)

private data class RetiredSweepResult(
    val receipt: KodexInstallationReceipt,
    val removed: List<String>,
    val deferred: List<String>,
)

private fun isLinuxTargetPlatform(targetPlatform: String): Boolean =
    targetPlatform == "linux-x64" || targetPlatform == "linux-arm64"

private fun KodexInstallationEligibility.Ready.effectiveLiveMountId(): Long? =
    liveMountId ?: (linuxVolumeEvidence as? KodexLinuxVolumeEvidence.Ext4Uuid)?.mountId

private fun buildLinuxExt4DomainOrNull(
    ready: KodexInstallationEligibility.Ready,
    evidence: KodexLinuxVolumeEvidence.Ext4Uuid,
): VerifiedVolumeDomain.LinuxExt4V2? {
    if (!isValidLinuxExt4VolumeId(evidence.volumeId)) return null
    if (evidence.liveDeviceId != ready.directoryIdentity.volumeId) return null
    if (ready.liveMountId != null && ready.liveMountId != evidence.mountId) return null
    if (ready.liveDeviceId != null && ready.liveDeviceId != evidence.liveDeviceId) return null
    return VerifiedVolumeDomain.LinuxExt4V2(
        rawDirectoryIdentity = ready.directoryIdentity,
        uuidVolumeId = evidence.volumeId,
        liveMountId = evidence.mountId,
        liveDeviceId = evidence.liveDeviceId,
    )
}

private fun resolveVerifiedDomainOrNull(
    ready: KodexInstallationEligibility.Ready,
    schemaVersion: Int,
): VerifiedVolumeDomain? = when (schemaVersion) {
    KodexInstallationReceiptSchemaVersion -> {
        if (ready.directoryIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
            null
        } else {
            VerifiedVolumeDomain.LegacyV1(
                directoryIdentity = ready.directoryIdentity,
                liveMountId = ready.effectiveLiveMountId(),
                liveDeviceId = ready.liveDeviceId,
            )
        }
    }
    KodexInstallationReceiptSchemaVersionV2 -> {
        val ext4 = ready.linuxVolumeEvidence as? KodexLinuxVolumeEvidence.Ext4Uuid ?: return null
        buildLinuxExt4DomainOrNull(ready, ext4)
    }
    else -> null
}

private fun projectFileIdentity(
    liveFile: KodexFileIdentity,
    liveMountId: Long?,
    liveDeviceId: String?,
    domain: VerifiedVolumeDomain,
): KodexFileIdentity? = when (domain) {
    is VerifiedVolumeDomain.LegacyV1 -> {
        if (liveFile.volumeId != domain.directoryIdentity.volumeId) return null
        if (liveFile.volumeId.startsWith(LinuxExt4VolumeIdPrefix)) return null
        if (domain.liveMountId != null && liveMountId != null && liveMountId != domain.liveMountId) return null
        if (domain.liveDeviceId != null && liveDeviceId != null && liveDeviceId != domain.liveDeviceId) return null
        liveFile.withoutLinkCount()
    }
    is VerifiedVolumeDomain.LinuxExt4V2 -> {
        if (liveFile.volumeId != domain.rawDirectoryIdentity.volumeId) return null
        if (liveMountId == null || liveMountId != domain.liveMountId) return null
        if (liveDeviceId != null && liveDeviceId != domain.liveDeviceId) return null
        liveFile.withoutLinkCount().copy(volumeId = domain.uuidVolumeId)
    }
}

private fun sha256Hex(bytes: ByteArray): String = SHA256().digest(bytes).toHexString()

private fun directoryVolumeDomainLabel(volumeId: String): String {
    if (volumeId.startsWith(LinuxExt4VolumeIdPrefix)) return LinuxExt4VolumeDomainLabel
    val prefix = volumeId.substringBefore(':', missingDelimiterValue = "")
    return prefix.takeIf { it.isNotBlank() } ?: LegacyV1VolumeDomainFallback
}

private fun receiptVolumeDomainLabel(receipt: KodexInstallationReceipt): String = when (receipt.schemaVersion) {
    KodexInstallationReceiptSchemaVersionV2 -> LinuxExt4VolumeDomainLabel
    KodexInstallationReceiptSchemaVersion -> directoryVolumeDomainLabel(receipt.directoryIdentity.volumeId)
    else -> LegacyV1VolumeDomainFallback
}

private fun KodexInstallationEligibility.ReadOnlyOrUnsupported.toManagedAdmissionOutcome(
    allowRetryable: Boolean = true,
): KodexManagedAdmissionOutcome =
    if (reason == KodexEligibilityRejectionReason.TransientIoFailure) {
        if (allowRetryable) {
            KodexManagedAdmissionOutcome.Retryable("transient_io_failure", detail)
        } else {
            KodexManagedAdmissionOutcome.Failed("transient_io_failure", detail)
        }
    } else {
        KodexManagedAdmissionOutcome.PermanentBlock(reason.toBlockCode(), detail)
    }

private fun KodexEligibilityRejectionReason.toBlockCode(): String = when (this) {
    KodexEligibilityRejectionReason.UnsupportedPlatform -> "unsupported_platform"
    KodexEligibilityRejectionReason.ReadOnlyOrUnwritable -> "read_only_or_unwritable"
    KodexEligibilityRejectionReason.TransientIoFailure -> "transient_io_failure"
    KodexEligibilityRejectionReason.ElevatedProcess -> "elevated_process"
    KodexEligibilityRejectionReason.TemporaryOrSharedLocation -> "temporary_or_shared_location"
    KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem -> "remote_or_unsupported_filesystem"
    KodexEligibilityRejectionReason.SymlinkOrReparsePoint -> "symlink_or_reparse_point"
    KodexEligibilityRejectionReason.OwnerOrAclViolation -> "owner_or_acl_violation"
    KodexEligibilityRejectionReason.NonRegularEntry -> "non_regular_entry"
    KodexEligibilityRejectionReason.PathResolutionFailed -> "path_resolution_failed"
}

private fun KodexRescueReason.toBlockCode(): String = when (this) {
    KodexRescueReason.CorruptOrInvalidReceipt -> "corrupt_or_invalid_receipt"
    KodexRescueReason.ReceiptDirectoryIdentityMismatch -> "receipt_directory_identity_mismatch"
    KodexRescueReason.ReceiptBindingInvalid -> "receipt_binding_invalid"
    KodexRescueReason.ReceiptMissingWithBackupArtifacts -> "receipt_missing_with_backup_artifacts"
    KodexRescueReason.InvalidEntryFile -> "invalid_entry_file"
    KodexRescueReason.CommittedEntryMissingOrMismatched -> "committed_entry_missing_or_mismatched"
    KodexRescueReason.UnexpectedEntryDuringFreshStaging -> "unexpected_entry_during_fresh_staging"
    KodexRescueReason.UnexpectedEntryDuringReplacing -> "unexpected_entry_during_replacing"
    KodexRescueReason.UnexpectedEntryAfterFailedReplace -> "unexpected_entry_after_failed_replace"
    KodexRescueReason.PostReplaceReadBackFailed -> "post_replace_read_back_failed"
    KodexRescueReason.RollbackReceiptCleanupFailed -> "rollback_receipt_cleanup_failed"
}

private fun KodexHandoffRejectionReason.toBlockCode(): String = when (this) {
    KodexHandoffRejectionReason.IneligibleInstallation -> "ineligible_installation"
    KodexHandoffRejectionReason.RescueRequired -> "rescue_required"
    KodexHandoffRejectionReason.InstallationUnbound -> "installation_unbound"
    KodexHandoffRejectionReason.BindingMismatch -> "handoff_binding_mismatch"
    KodexHandoffRejectionReason.RunningImageMismatch -> "handoff_running_image_mismatch"
    KodexHandoffRejectionReason.ExpectedVersionOrDigestMismatch -> "handoff_expected_version_or_digest_mismatch"
    KodexHandoffRejectionReason.DowngradeOrUnexpectedReplacement -> "handoff_downgrade_or_unexpected_replacement"
}

private fun validateCandidateAgainstBinding(
    candidate: KodexVerifiedCandidate,
    targetPlatform: String,
    binding: KodexInstallationBinding,
): CandidateRejection? {
    if (!binding.matchesReleaseOrigin(candidate.sourceReleaseOrigin) ||
        binding.allowInsecureLoopback != candidate.allowInsecureLoopback
    ) {
        return CandidateRejection(
            reason = KodexInstallationFailureReason.OriginBindingMismatch,
            detail = "Candidate source origin (${candidate.sourceReleaseOrigin}) does not match installation binding (${binding.releaseOrigin}).",
        )
    }
    val manifestError = validateManifestAndTarget(
        manifest = candidate.manifest,
        target = candidate.target,
        targetPlatform = targetPlatform,
        binding = binding,
    )
    if (manifestError != null) {
        return CandidateRejection(
            reason = KodexInstallationFailureReason.InvalidManifest,
            detail = manifestError,
        )
    }
    return null
}

private fun validateManifestAndTarget(
    manifest: EnvironmentCliManifest,
    target: EnvironmentCliTarget,
    targetPlatform: String,
    binding: KodexInstallationBinding,
): String? {
    if (manifest.schemaVersion != EnvironmentCliManifestSchemaVersion) {
        return "Unsupported manifest schema_version: ${manifest.schemaVersion} (expected $EnvironmentCliManifestSchemaVersion)."
    }
    if (KodexSemVer.parseOrNull(manifest.version) == null) {
        return "Manifest version is not a strict X.Y.Z tuple: ${manifest.version}"
    }
    if (KodexSemVer.parseOrNull(manifest.businessProtocol) == null) {
        return "Manifest business_protocol is not a strict X.Y.Z tuple: ${manifest.businessProtocol}"
    }
    if (!binding.validateManifestStaticBaseUrl(manifest.staticBaseUrl)) {
        return "Manifest static_base_url is not allowed for ${binding.kind} binding: ${manifest.staticBaseUrl}"
    }
    if (manifest.targets.keys != RequiredManifestTargetSet) {
        return "Manifest targets must contain exact required platform set $RequiredManifestTargetSet."
    }
    for ((label, entryTarget) in manifest.targets) {
        val expectedPath = environmentCliBinaryPath(manifest.version, label)
        if (entryTarget.path != expectedPath) {
            return "Manifest target $label has unexpected path ${entryTarget.path} (expected $expectedPath)."
        }
        if (entryTarget.size !in 1L..MaxKodexInstallationBinaryBytes) {
            return "Manifest target $label size out of bounds: ${entryTarget.size}"
        }
        if (!isValidKodexSha256(entryTarget.sha256)) {
            return "Manifest target $label sha256 is not 64 lowercase hex chars."
        }
    }
    val selected = manifest.targets[targetPlatform]
        ?: return "Target platform $targetPlatform is missing from manifest."
    if (selected != target) {
        return "Supplied EnvironmentCliTarget does not match manifest.targets[$targetPlatform]."
    }
    return null
}

internal fun validateReceiptStructure(
    receipt: KodexInstallationReceipt,
    layout: KodexInstallationLayout,
    directoryIdentity: KodexDirectoryIdentity?,
    isOfficialDefaultDirectory: Boolean?,
    linuxVolumeEvidence: KodexLinuxVolumeEvidence? = null,
): ReceiptValidationError? {
    validateReceiptInvariantsOnly(
        receipt = receipt,
        layout = layout,
        isOfficialDefaultDirectory = isOfficialDefaultDirectory,
    )?.let { return it }

    if (directoryIdentity != null) {
        when (receipt.schemaVersion) {
            KodexInstallationReceiptSchemaVersion -> {
                if (receipt.directoryIdentity != directoryIdentity) {
                    return ReceiptValidationError(
                        reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                        detail = "Receipt directory identity does not match current installation directory.",
                    )
                }
            }
            KodexInstallationReceiptSchemaVersionV2 -> {
                val ext4 = linuxVolumeEvidence as? KodexLinuxVolumeEvidence.Ext4Uuid
                    ?: return ReceiptValidationError(
                        reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                        detail = "Schema 2 receipt requires verified Linux ext4 volume evidence.",
                    )
                if (ext4.liveDeviceId != directoryIdentity.volumeId) {
                    return ReceiptValidationError(
                        reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                        detail = "Linux ext4 volume evidence conflicts with live directory metadata.",
                    )
                }
                val expectedDir = directoryIdentity.copy(volumeId = ext4.volumeId)
                if (receipt.directoryIdentity != expectedDir) {
                    return ReceiptValidationError(
                        reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
                        detail = "Schema 2 receipt volume or directory identity does not match current installation directory.",
                    )
                }
            }
        }
    }
    return null
}

private fun validateReceiptInvariantsOnly(
    receipt: KodexInstallationReceipt,
    layout: KodexInstallationLayout,
    isOfficialDefaultDirectory: Boolean?,
): ReceiptValidationError? {
    val expectedVolumeId = receipt.directoryIdentity.volumeId
    when (receipt.schemaVersion) {
        KodexInstallationReceiptSchemaVersion -> {
            if (expectedVolumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
                return ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Schema 1 receipt cannot use a linux-ext4 volume domain.",
                )
            }
        }
        KodexInstallationReceiptSchemaVersionV2 -> {
            if (!isLinuxTargetPlatform(receipt.targetPlatform)) {
                return ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Schema 2 receipt is only valid for Linux target platforms.",
                )
            }
            if (!isValidLinuxExt4VolumeId(expectedVolumeId)) {
                return ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Schema 2 receipt directory volume_id is not a valid linux-ext4 identifier.",
                )
            }
        }
        else -> {
            return ReceiptValidationError(
                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                detail = "Unsupported receipt schema_version: ${receipt.schemaVersion}",
            )
        }
    }
    if (receipt.targetPlatform != layout.targetPlatform || receipt.entryFileName != layout.entryFileName) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Receipt targetPlatform/entryFileName does not match installation layout.",
        )
    }
    val binding = runCatching { receipt.binding() }.getOrNull()
        ?: return ReceiptValidationError(
            reason = KodexRescueReason.ReceiptBindingInvalid,
            detail = "Receipt release_origin or installation_kind violates binding invariants.",
        )
    if (binding.kind == KodexInstallationKind.CustomSelfHosted && isOfficialDefaultDirectory == true) {
        return ReceiptValidationError(
            reason = KodexRescueReason.ReceiptBindingInvalid,
            detail = "Receipt binds custom_self_hosted at the official default directory.",
        )
    }
    if (receipt.generation < 1L) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Receipt generation must be >= 1: ${receipt.generation}",
        )
    }
    if (!isValidKodexTransactionId(receipt.transactionId)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Receipt transaction_id is invalid.",
        )
    }

    receipt.lastRescueBackup?.let { retained ->
        validateRetainedArtifact(retained, "last_rescue_backup", receipt.schemaVersion, expectedVolumeId)?.let { return it }
    }
    for (retired in receipt.retiredBackups) {
        validateRetainedArtifact(retired, "retired_backups", receipt.schemaVersion, expectedVolumeId)?.let { return it }
    }

    return when (receipt.phase) {
        KodexTransactionPhase.Committed -> {
            if (receipt.active == null || receipt.pending != null) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Committed receipt must have non-null active and null pending.",
                )
            } else {
                validateArtifact(receipt.active, "active", receipt.schemaVersion, expectedVolumeId)
            }
        }
        KodexTransactionPhase.FreshStaging -> {
            val pending = receipt.pending
            if (receipt.active != null || pending == null || pending.previous != null || pending.backupFileName != null) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "FreshStaging receipt has invalid active/pending fields.",
                )
            } else if (pending.transactionId != receipt.transactionId || !isOwnedKodexStagingFileName(pending.stagedFileName)) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "FreshStaging receipt pending transactionId or stagedFileName is invalid.",
                )
            } else {
                validateArtifact(pending.target, "pending.target", receipt.schemaVersion, expectedVolumeId)
            }
        }
        KodexTransactionPhase.Replacing -> {
            val active = receipt.active
            val pending = receipt.pending
            val previous = pending?.previous
            val backupFileName = pending?.backupFileName
            if (active == null || pending == null || previous == null || backupFileName == null) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Replacing receipt requires active, pending.previous, and pending.backupFileName.",
                )
            } else if (previous != active || pending.transactionId != receipt.transactionId) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Replacing receipt active/previous/transactionId mismatch.",
                )
            } else if (!isOwnedKodexStagingFileName(pending.stagedFileName) || !isOwnedKodexBackupFileName(backupFileName)) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Replacing receipt staged or backup filename is not an owned installation name.",
                )
            } else {
                validateArtifact(active, "active", receipt.schemaVersion, expectedVolumeId)
                    ?: validateArtifact(pending.target, "pending.target", receipt.schemaVersion, expectedVolumeId)
                    ?: validateArtifact(previous, "pending.previous", receipt.schemaVersion, expectedVolumeId)
                    ?: run {
                        val activeVer = KodexSemVer.parse(active.version)
                        val targetVer = KodexSemVer.parse(pending.target.version)
                        if (targetVer <= activeVer) {
                            ReceiptValidationError(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Replacing receipt target version ${pending.target.version} is not greater than active ${active.version}.",
                            )
                        } else {
                            null
                        }
                    }
            }
        }
    }
}

private fun validateRetainedArtifact(
    retained: KodexRetainedArtifact,
    fieldName: String,
    schemaVersion: Int,
    expectedVolumeId: String,
): ReceiptValidationError? {
    if (!isOwnedKodexBackupFileName(retained.fileName)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName contains invalid backup filename: ${retained.fileName}",
        )
    }
    return validateArtifact(retained.artifact, "$fieldName.artifact", schemaVersion, expectedVolumeId)
}

private fun validateArtifact(
    artifact: KodexInstalledArtifact,
    fieldName: String,
    schemaVersion: Int,
    expectedVolumeId: String,
): ReceiptValidationError? {
    if (KodexSemVer.parseOrNull(artifact.version) == null) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName.version is not a strict X.Y.Z tuple: ${artifact.version}",
        )
    }
    if (KodexSemVer.parseOrNull(artifact.businessProtocol) == null) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName.business_protocol is not a strict X.Y.Z tuple: ${artifact.businessProtocol}",
        )
    }
    if (!isValidKodexSha256(artifact.sha256)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName.sha256 is not 64 lowercase hex chars.",
        )
    }
    if (artifact.size !in 1L..MaxKodexInstallationBinaryBytes) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName.size out of range: ${artifact.size}",
        )
    }
    val volumeId = artifact.fileIdentity.volumeId
    if (schemaVersion == KodexInstallationReceiptSchemaVersionV2 && !isValidLinuxExt4VolumeId(volumeId)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName volume_id is invalid for schema 2 receipt.",
        )
    }
    if (schemaVersion == KodexInstallationReceiptSchemaVersion && volumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName volume_id mixes schema 2 domain into schema 1 receipt.",
        )
    }
    if (volumeId != expectedVolumeId) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName volume_id does not match receipt directory volume domain.",
        )
    }
    return null
}

internal fun entryMatchesArtifact(
    entry: KodexRegularFileInspection.Regular,
    artifact: KodexInstalledArtifact,
): Boolean = entryMatchesArtifactInDomain(entry, artifact, domain = null)

internal fun entryMatchesArtifact(
    entry: KodexRegularFileInspection.Regular,
    artifact: KodexInstalledArtifact,
    ready: KodexInstallationEligibility.Ready,
    schemaVersion: Int,
): Boolean {
    val domain = resolveVerifiedDomainOrNull(ready, schemaVersion) ?: return false
    return entryMatchesArtifactInDomain(entry, artifact, domain)
}

private fun entryMatchesArtifactInDomain(
    entry: KodexRegularFileInspection.Regular,
    artifact: KodexInstalledArtifact,
    domain: VerifiedVolumeDomain?,
): Boolean {
    if (!entry.ownerVerified || !entry.isExecutable) return false
    if (entry.size != artifact.size || entry.sha256 != artifact.sha256) return false
    val identityMatches = if (domain != null) {
        projectFileIdentity(entry.fileIdentity, entry.liveMountId, entry.liveDeviceId, domain)
            ?.sameFileAs(artifact.fileIdentity) == true
    } else {
        !artifact.fileIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix) &&
            entry.fileIdentity.sameFileAs(artifact.fileIdentity)
    }
    if (!identityMatches) return false
    val expectedEvidence = artifact.imageEvidence
    if (expectedEvidence?.machOUuid != null) {
        val actualUuid = entry.imageEvidence?.machOUuid ?: return false
        if (!actualUuid.equals(expectedEvidence.machOUuid, ignoreCase = true)) return false
    }
    if (expectedEvidence?.windowsReleaseId != null) {
        val actualReleaseId = entry.imageEvidence?.windowsReleaseId ?: return false
        if (actualReleaseId != expectedEvidence.windowsReleaseId) return false
    }
    return true
}

internal fun runningMatchesInstalledArtifact(
    running: KodexRunningImageIdentity,
    artifact: KodexInstalledArtifact,
    liveEntry: KodexRegularFileInspection.Regular,
): Boolean = runningMatchesArtifactInDomain(running, artifact, liveEntry, domain = null)

internal fun runningMatchesInstalledArtifact(
    running: KodexRunningImageIdentity,
    artifact: KodexInstalledArtifact,
    liveEntry: KodexRegularFileInspection.Regular,
    ready: KodexInstallationEligibility.Ready,
    schemaVersion: Int,
): Boolean {
    val domain = resolveVerifiedDomainOrNull(ready, schemaVersion) ?: return false
    return runningMatchesArtifactInDomain(running, artifact, liveEntry, domain)
}

private fun runningMatchesArtifactInDomain(
    running: KodexRunningImageIdentity,
    artifact: KodexInstalledArtifact,
    liveEntry: KodexRegularFileInspection.Regular,
    domain: VerifiedVolumeDomain?,
): Boolean {
    if (running.compiledVersion != artifact.version) return false
    return when (val evidence = running.evidence) {
        is KodexRunningImageEvidence.LinuxProcSelfExe -> {
            if (evidence.sha256 != artifact.sha256 || evidence.size != artifact.size) return false
            if (!evidence.fileIdentity.sameFileAs(liveEntry.fileIdentity)) return false
            when (domain) {
                is VerifiedVolumeDomain.LinuxExt4V2 -> {
                    val projected = projectFileIdentity(
                        liveFile = evidence.fileIdentity,
                        liveMountId = evidence.liveMountId,
                        liveDeviceId = null,
                        domain = domain,
                    )
                    projected != null && projected.sameFileAs(artifact.fileIdentity)
                }
                is VerifiedVolumeDomain.LegacyV1 -> {
                    if (domain.liveMountId != null && evidence.liveMountId != null && evidence.liveMountId != domain.liveMountId) {
                        return false
                    }
                    evidence.fileIdentity.sameFileAs(artifact.fileIdentity)
                }
                null -> {
                    !artifact.fileIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix) &&
                        evidence.fileIdentity.sameFileAs(artifact.fileIdentity)
                }
            }
        }
        is KodexRunningImageEvidence.MacosImageUuid -> {
            val expectedUuid = liveEntry.imageEvidence?.machOUuid ?: artifact.imageEvidence?.machOUuid ?: return false
            evidence.machOUuid.equals(expectedUuid, ignoreCase = true)
        }
        is KodexRunningImageEvidence.WindowsEmbeddedReleaseId -> {
            val expectedReleaseId = liveEntry.imageEvidence?.windowsReleaseId
                ?: artifact.imageEvidence?.windowsReleaseId
                ?: return false
            evidence.releaseId == expectedReleaseId
        }
        is KodexRunningImageEvidence.Unavailable -> false
    }
}

internal fun runningMatchesCandidateContent(
    running: KodexRunningImageIdentity,
    candidateArtifact: KodexInstalledArtifact,
): Boolean {
    if (running.compiledVersion != candidateArtifact.version) return false
    return when (val evidence = running.evidence) {
        is KodexRunningImageEvidence.LinuxProcSelfExe -> {
            evidence.sha256 == candidateArtifact.sha256 && evidence.size == candidateArtifact.size
        }
        is KodexRunningImageEvidence.MacosImageUuid -> {
            val candidateUuid = candidateArtifact.imageEvidence?.machOUuid ?: return false
            evidence.machOUuid.equals(candidateUuid, ignoreCase = true)
        }
        is KodexRunningImageEvidence.WindowsEmbeddedReleaseId -> {
            val candidateReleaseId = candidateArtifact.imageEvidence?.windowsReleaseId ?: return false
            evidence.releaseId == candidateReleaseId
        }
        is KodexRunningImageEvidence.Unavailable -> false
    }
}

private fun runningMatchesSupersededExpectedArtifactInDomain(
    running: KodexRunningImageIdentity,
    expectation: KodexInstallationHandoffExpectation,
    receipt: KodexInstallationReceipt,
    domain: VerifiedVolumeDomain,
): Boolean {
    if (running.compiledVersion != expectation.expectedVersion) return false
    val historical = buildList {
        receipt.lastRescueBackup?.let { add(it.artifact) }
        addAll(receipt.retiredBackups.map { it.artifact })
    }.filter { it.version == expectation.expectedVersion && it.sha256 == expectation.expectedSha256 }

    return when (val evidence = running.evidence) {
        is KodexRunningImageEvidence.LinuxProcSelfExe -> {
            if (evidence.sha256 != expectation.expectedSha256) return false
            when (domain) {
                is VerifiedVolumeDomain.LinuxExt4V2 -> {
                    val projected = projectFileIdentity(
                        liveFile = evidence.fileIdentity,
                        liveMountId = evidence.liveMountId,
                        liveDeviceId = null,
                        domain = domain,
                    ) ?: return false
                    historical.isEmpty() || historical.any {
                        it.size == evidence.size && it.fileIdentity.sameFileAs(projected)
                    }
                }
                is VerifiedVolumeDomain.LegacyV1 -> {
                    if (evidence.fileIdentity.volumeId != domain.directoryIdentity.volumeId) return false
                    if (domain.liveMountId != null && evidence.liveMountId != null && evidence.liveMountId != domain.liveMountId) {
                        return false
                    }
                    historical.isEmpty() || historical.any {
                        it.size == evidence.size && it.fileIdentity.sameFileAs(evidence.fileIdentity)
                    }
                }
            }
        }
        is KodexRunningImageEvidence.MacosImageUuid -> {
            historical.any { artifact ->
                val uuid = artifact.imageEvidence?.machOUuid
                uuid != null && evidence.machOUuid.equals(uuid, ignoreCase = true)
            }
        }
        is KodexRunningImageEvidence.WindowsEmbeddedReleaseId -> {
            historical.any { artifact ->
                artifact.imageEvidence?.windowsReleaseId == evidence.releaseId
            }
        }
        is KodexRunningImageEvidence.Unavailable -> false
    }
}

private fun KodexFileIdentity.withoutLinkCount(): KodexFileIdentity = copy(hardLinkCount = null)
