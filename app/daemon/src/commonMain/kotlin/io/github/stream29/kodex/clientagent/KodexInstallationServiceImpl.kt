@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentCliTargetLabels
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.environmentCliBinaryPath
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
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

        val entry = platform.inspectRegularFile(effectiveLayout.entryPath, computeSha256 = true)
        val receiptRead = platform.readPrivateText(effectiveLayout.receiptPath, MaxKodexInstallationReceiptBytes)

        var rescueDetail: String? = null
        val receiptStatus: KodexReceiptStatus = when (receiptRead) {
            KodexPrivateTextRead.Absent -> KodexReceiptStatus.Absent
            is KodexPrivateTextRead.Content -> {
                val decoded = decodeKodexInstallationReceipt(receiptRead.text)
                if (decoded == null) {
                    val message = "Installation receipt JSON is malformed or contains unknown fields."
                    rescueDetail = message
                    KodexReceiptStatus.CorruptOrInvalid(message)
                } else {
                    val readyEligibility = effectiveEligibility as? KodexInstallationEligibility.Ready
                    val validationError = validateReceiptStructure(
                        receipt = decoded,
                        layout = effectiveLayout,
                        directoryIdentity = readyEligibility?.directoryIdentity,
                        isOfficialDefaultDirectory = readyEligibility?.isOfficialDefaultDirectory,
                    )
                    if (validationError != null) {
                        rescueDetail = validationError.detail
                        KodexReceiptStatus.CorruptOrInvalid(validationError.detail)
                    } else {
                        KodexReceiptStatus.Valid(decoded)
                    }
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
            if (regularEntry == null || !entryMatchesArtifact(regularEntry, committedActive)) {
                rescueDetail = "Installed entry does not match committed receipt active artifact."
            }
        }
        if (rescueDetail == null && entry is KodexRegularFileInspection.Invalid) {
            rescueDetail = "Entry file is invalid (${entry.reason}): ${entry.detail}"
        }

        val runningMatchesInstalled: Boolean? = if (committedActive != null && entry is KodexRegularFileInspection.Regular && rescueDetail == null) {
            runningMatchesInstalledArtifact(running, committedActive, entry)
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
        return platform.deleteOwnedFile(slot.path)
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val lockedReady = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexReconcileOutcome.Ineligible(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Installation directory eligibility or identity changed after lock acquisition.",
                )
            reconcileInLock(canonicalLayout, lockedReady)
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val ready = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexClaimOutcome.Ineligible(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Installation directory changed after lock acquisition.",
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
                        val existingEntry = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)
                        if (existingActive != null &&
                            existingEntry is KodexRegularFileInspection.Regular &&
                            entryMatchesArtifact(existingEntry, existingActive)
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
                is LoadedReceipt.Rescue -> {
                    return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                        reason = KodexClaimRejectionReason.UnsettledTransactionOrCorruptReceipt,
                        detail = receiptState.detail,
                    )
                }
                LoadedReceipt.Absent -> Unit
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

            val entry = when (val inspected = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)) {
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

            if (!entry.ownerVerified || !entry.isExecutable || entry.size != target.size || entry.sha256 != target.sha256) {
                return@withInstallationLock KodexClaimOutcome.ReinstallRequired(
                    reason = KodexClaimRejectionReason.EntryVersionOrDigestMismatch,
                    detail = "Unbound official entry does not match current official manifest size, digest, ownership, or executable mode.",
                )
            }

            val activeArtifact = KodexInstalledArtifact(
                version = manifest.version,
                businessProtocol = manifest.businessProtocol,
                sha256 = target.sha256,
                size = target.size,
                fileIdentity = entry.fileIdentity.withoutLinkCount(),
                imageEvidence = entry.imageEvidence,
            )

            val running = platform.inspectRunningImage(compiledVersion)
            if (!runningMatchesInstalledArtifact(running, activeArtifact, entry)) {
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

            val claimedReceipt = KodexInstallationReceipt(
                schemaVersion = KodexInstallationReceiptSchemaVersion,
                installationKind = KodexInstallationKind.Official,
                directoryIdentity = ready.directoryIdentity,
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val ready = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                    detail = "Installation directory eligibility or identity changed after lock acquisition.",
                )
            if (binding.kind == KodexInstallationKind.CustomSelfHosted && ready.isOfficialDefaultDirectory) {
                return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.CustomInstallationForbiddenAtOfficialPath,
                    detail = "Self-hosted installation cannot occupy the official default path.",
                )
            }

            // Re-verify inside lock that entry, receipt, and recoverable/backup artifacts are all absent.
            when (val existingEntry = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = false)) {
                KodexRegularFileInspection.Absent -> Unit
                is KodexRegularFileInspection.Regular,
                is KodexRegularFileInspection.Invalid,
                -> {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.FreshInstallTargetAlreadyExists,
                        detail = "Fresh install requires entry ${canonicalLayout.entryFileName} to be absent; existing entry found ($existingEntry).",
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
                        detail = "Fresh install requires receipt ${KodexInstallationReceiptFileName} to be absent.",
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
                stagedPath = stagedPath,
                expectedDirectoryIdentity = ready.directoryIdentity,
                liveEntryIdentity = null,
                target = candidate.target,
            ) ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "Staged binary failed in-lock regular-file, volume, permission, executable, size, or SHA-256 verification.",
            )

            val targetArtifact = KodexInstalledArtifact(
                version = candidate.manifest.version,
                businessProtocol = candidate.manifest.businessProtocol,
                sha256 = candidate.target.sha256,
                size = candidate.target.size,
                fileIdentity = verifiedStaged.fileIdentity.withoutLinkCount(),
                imageEvidence = verifiedStaged.imageEvidence,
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

            val now = nowEpochMillis()
            val stagingReceipt = KodexInstallationReceipt(
                schemaVersion = KodexInstallationReceiptSchemaVersion,
                installationKind = binding.kind,
                directoryIdentity = ready.directoryIdentity,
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
                val afterEntry = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)
                if (afterEntry is KodexRegularFileInspection.Regular && entryMatchesArtifact(afterEntry, targetArtifact)) {
                    // Rename completed despite ambiguous status; fall through to read-back commit.
                } else if (afterEntry is KodexRegularFileInspection.Absent) {
                    val receiptDeleted = platform.deleteOwnedFile(canonicalLayout.receiptPath)
                    if (receiptDeleted is KodexDeleteResult.Deleted || receiptDeleted is KodexDeleteResult.AlreadyAbsent) {
                        platform.deleteOwnedFile(stagedPath)
                        return@withInstallationLock if (replaceFailure.isBusy) {
                            KodexInstallOutcome.Busy(
                                detail = replaceFailure.detail,
                                active = null,
                            )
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

            val readBack = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)
            if (readBack !is KodexRegularFileInspection.Regular || !entryMatchesArtifact(readBack, targetArtifact)) {
                return@withInstallationLock KodexInstallOutcome.RescueRequired(
                    reason = KodexRescueReason.PostReplaceReadBackFailed,
                    detail = "Post-install read-back verification failed for ${canonicalLayout.entryFileName}.",
                    receipt = stagingReceipt,
                )
            }

            val committedArtifact = targetArtifact.copy(
                fileIdentity = readBack.fileIdentity.withoutLinkCount(),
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val ready = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.InstallationDirectoryChanged,
                    detail = "Installation directory eligibility or identity changed after lock acquisition.",
                )

            val reconciled = reconcileInLock(canonicalLayout, ready)
            val (receipt, liveEntry) = when (reconciled) {
                is KodexReconcileOutcome.Healthy -> reconciled.receipt to reconciled.entry
                is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt to reconciled.entry
                is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
                KodexReconcileOutcome.Uninstalled,
                is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
                -> {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.InstallationNotInitialized,
                        detail = "No committed installation exists; fresh install is required.",
                    )
                }
                is KodexReconcileOutcome.UnboundEntry -> {
                    return@withInstallationLock KodexInstallOutcome.Rejected(
                        reason = KodexInstallationFailureReason.UnboundEntryRequiresClaimOrReinstall,
                        detail = "Existing entry has no installation receipt; claim official entry or migrate separately.",
                    )
                }
                is KodexReconcileOutcome.Ineligible -> {
                    return@withInstallationLock KodexInstallOutcome.Ineligible(reconciled.reason, reconciled.detail)
                }
                is KodexReconcileOutcome.RescueRequired -> {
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
                safeCleanupOwnedStagingFile(stagedPath, liveEntry.fileIdentity)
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
            if (!runningMatchesInstalledArtifact(running, active, liveEntry)) {
                return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.RunningImageMismatch,
                    detail = "Running executable startup image does not match the verified installed entry.",
                )
            }

            val targetSemVer = KodexSemVer.parse(candidate.manifest.version)
            if (targetSemVer < activeSemVer) {
                safeCleanupOwnedStagingFile(stagedPath, liveEntry.fileIdentity)
                return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.DowngradeForbidden,
                    detail = "Refusing downgrade from ${active.version} to ${candidate.manifest.version}.",
                )
            }
            if (targetSemVer == activeSemVer) {
                safeCleanupOwnedStagingFile(stagedPath, liveEntry.fileIdentity)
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
                safeCleanupOwnedStagingFile(stagedPath, liveEntry.fileIdentity)
                return@withInstallationLock KodexInstallOutcome.Rejected(
                    reason = KodexInstallationFailureReason.GenerationConflict,
                    detail = "Installation generation changed: expected $expectedGeneration, actual ${receipt.generation}.",
                )
            }

            val verifiedStaged = verifyStagedFileInLock(
                stagedPath = stagedPath,
                expectedDirectoryIdentity = ready.directoryIdentity,
                liveEntryIdentity = liveEntry.fileIdentity,
                target = candidate.target,
            ) ?: return@withInstallationLock KodexInstallOutcome.Rejected(
                reason = KodexInstallationFailureReason.StagedCandidateVerificationFailed,
                detail = "Staged candidate failed in-lock regular-file, volume, distinct-inode, permission, executable, size, or SHA-256 verification.",
            )

            val targetArtifact = KodexInstalledArtifact(
                version = candidate.manifest.version,
                businessProtocol = candidate.manifest.businessProtocol,
                sha256 = candidate.target.sha256,
                size = candidate.target.size,
                fileIdentity = verifiedStaged.fileIdentity.withoutLinkCount(),
                imageEvidence = verifiedStaged.imageEvidence,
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
            val backupCheck = platform.inspectRegularFile(backupPath, computeSha256 = false)
            if (backupCheck !is KodexRegularFileInspection.Regular ||
                !backupCheck.fileIdentity.sameFileAs(liveEntry.fileIdentity) ||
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
                val afterEntry = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)
                if (afterEntry is KodexRegularFileInspection.Regular && entryMatchesArtifact(afterEntry, targetArtifact)) {
                    // Replacement actually completed at the boundary; proceed to read-back commit.
                } else if (afterEntry is KodexRegularFileInspection.Regular && entryMatchesArtifact(afterEntry, active)) {
                    val rollbackOutcome = rollbackReplacingToPreviousInLock(
                        canonicalLayout = canonicalLayout,
                        ready = ready,
                        replacingReceipt = replacingReceipt,
                        previous = active,
                        backupFileName = backupFileName,
                        stagedFileName = candidate.stagedFileName,
                    )
                    if (rollbackOutcome != null) {
                        return@withInstallationLock rollbackOutcome
                    }
                    return@withInstallationLock if (replaceFailure.isBusy) {
                        KodexInstallOutcome.Busy(
                            detail = replaceFailure.detail,
                            active = active,
                        )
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

            // Step 4: Read-back verify the replaced entry before reporting Installed.
            val readBack = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)
            if (readBack !is KodexRegularFileInspection.Regular || !entryMatchesArtifact(readBack, targetArtifact)) {
                return@withInstallationLock KodexInstallOutcome.RescueRequired(
                    reason = KodexRescueReason.PostReplaceReadBackFailed,
                    detail = "Post-replace read-back verification failed for ${canonicalLayout.entryFileName}.",
                    receipt = replacingReceipt,
                )
            }

            // Step 5: Commit receipt, rotate last rescue backup, and sweep deletable retired backups.
            val committedArtifact = targetArtifact.copy(
                fileIdentity = readBack.fileIdentity.withoutLinkCount(),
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val ready = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.IneligibleInstallation,
                    detail = "Installation directory changed after lock acquisition.",
                )

            val reconciled = reconcileInLock(canonicalLayout, ready)
            val (receipt, liveEntry) = when (reconciled) {
                is KodexReconcileOutcome.Healthy -> reconciled.receipt to reconciled.entry
                is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt to reconciled.entry
                is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
                KodexReconcileOutcome.Uninstalled,
                is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
                is KodexReconcileOutcome.UnboundEntry,
                -> {
                    return@withInstallationLock KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.InstallationUnbound,
                        detail = "Installation has no committed receipt during handoff verification.",
                    )
                }
                is KodexReconcileOutcome.Ineligible -> {
                    return@withInstallationLock KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.IneligibleInstallation,
                        detail = reconciled.detail,
                    )
                }
                is KodexReconcileOutcome.RescueRequired -> {
                    return@withInstallationLock KodexHandoffVerification.Rejected(
                        reason = KodexHandoffRejectionReason.RescueRequired,
                        detail = reconciled.detail,
                    )
                }
            }

            val binding = receipt.binding()
            if (!binding.matchesReleaseOrigin(expectation.releaseOrigin) ||
                binding.allowInsecureLoopback != expectation.allowInsecureLoopback
            ) {
                return@withInstallationLock KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.BindingMismatch,
                    detail = "Installation binding (${binding.releaseOrigin}) does not match handoff expectation (${expectation.releaseOrigin}).",
                )
            }

            val active = receipt.active
                ?: return@withInstallationLock KodexHandoffVerification.Rejected(
                    reason = KodexHandoffRejectionReason.RescueRequired,
                    detail = "Committed receipt is missing active artifact.",
                )

            val running = platform.inspectRunningImage(compiledVersion)
            val expectedSemVer = KodexSemVer.parse(expectation.expectedVersion)
            val activeSemVer = KodexSemVer.parse(active.version)

            // Case 1: Running image matches verified live entry on disk.
            if (runningMatchesInstalledArtifact(running, active, liveEntry)) {
                return@withInstallationLock when {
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
            if (activeSemVer > expectedSemVer && runningMatchesSupersededExpectedArtifact(running, expectation, receipt)) {
                return@withInstallationLock KodexHandoffVerification.SupersededByNewerInstalled(
                    runningVersion = running.compiledVersion,
                    installed = active,
                    receipt = receipt,
                )
            }

            KodexHandoffVerification.Rejected(
                reason = KodexHandoffRejectionReason.RunningImageMismatch,
                detail = "Running executable identity does not match expected handoff target or verified installed entry.",
            )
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
        return platform.withInstallationLock(canonicalLayout.lockPath) {
            val ready = verifyLockedDirectory(canonicalLayout, preReady)
                ?: return@withInstallationLock KodexCleanOutcome.Ineligible(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Installation directory changed after lock acquisition.",
                )

            val reconciled = reconcileInLock(canonicalLayout, ready)
            val receipt: KodexInstallationReceipt? = when (reconciled) {
                is KodexReconcileOutcome.Healthy -> reconciled.receipt
                is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt
                is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt
                KodexReconcileOutcome.Uninstalled,
                is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
                -> null
                is KodexReconcileOutcome.UnboundEntry -> {
                    return@withInstallationLock KodexCleanOutcome.Rejected(
                        reason = KodexInstallationFailureReason.UnboundEntryRequiresClaimOrReinstall,
                        detail = "Refusing to clean an unbound installation directory without a valid receipt.",
                    )
                }
                is KodexReconcileOutcome.Ineligible -> {
                    return@withInstallationLock KodexCleanOutcome.Ineligible(reconciled.reason, reconciled.detail)
                }
                is KodexReconcileOutcome.RescueRequired -> {
                    return@withInstallationLock KodexCleanOutcome.RescueRequired(
                        reason = reconciled.reason,
                        detail = reconciled.detail,
                        receipt = reconciled.receipt,
                    )
                }
            }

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
                val stagedPath = canonicalLayout.stagedPath(name)
                val inspected = platform.inspectRegularFile(stagedPath, computeSha256 = false)
                if (inspected !is KodexRegularFileInspection.Regular || !inspected.ownerVerified) {
                    skippedStaging.add(name)
                    continue
                }
                val mtime = inspected.lastModifiedEpochMs
                if (orphanStagingMinAgeMillis > 0L && (mtime == null || now - mtime < orphanStagingMinAgeMillis)) {
                    skippedStaging.add(name)
                    continue
                }
                when (platform.deleteOwnedFile(stagedPath)) {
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
    }

    private suspend fun reconcileInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): KodexReconcileOutcome {
        val loadedReceipt = loadAndValidateReceiptInLock(canonicalLayout, ready)
        val entry = platform.inspectRegularFile(canonicalLayout.entryPath, computeSha256 = true)

        val receipt = when (loadedReceipt) {
            is LoadedReceipt.Rescue -> {
                return KodexReconcileOutcome.RescueRequired(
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
                            KodexReconcileOutcome.RescueRequired(
                                reason = KodexRescueReason.ReceiptMissingWithBackupArtifacts,
                                detail = "Unable to enumerate installation directory while receipt is absent.",
                                receipt = null,
                            )
                        } else {
                            val strayBackups = dirNames.filter(::isOwnedKodexBackupFileName)
                            if (strayBackups.isNotEmpty()) {
                                KodexReconcileOutcome.RescueRequired(
                                    reason = KodexRescueReason.ReceiptMissingWithBackupArtifacts,
                                    detail = "Receipt is missing while installation backup artifacts exist: ${strayBackups.joinToString(", ")}.",
                                    receipt = null,
                                )
                            } else {
                                KodexReconcileOutcome.Uninstalled
                            }
                        }
                    }
                    is KodexRegularFileInspection.Regular -> KodexReconcileOutcome.UnboundEntry(entry)
                    is KodexRegularFileInspection.Invalid -> KodexReconcileOutcome.RescueRequired(
                        reason = KodexRescueReason.InvalidEntryFile,
                        detail = "Entry file is invalid (${entry.reason}): ${entry.detail}",
                        receipt = null,
                    )
                }
            }
            is LoadedReceipt.Valid -> loadedReceipt.receipt
        }

        return when (receipt.phase) {
            KodexTransactionPhase.Committed -> {
                val active = receipt.active
                    ?: return KodexReconcileOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Committed receipt lacks active artifact.",
                        receipt = receipt,
                    )
                if (entry is KodexRegularFileInspection.Regular && entryMatchesArtifact(entry, active)) {
                    val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, receipt).receipt
                    KodexReconcileOutcome.Healthy(receipt = swept, entry = entry)
                } else {
                    KodexReconcileOutcome.RescueRequired(
                        reason = KodexRescueReason.CommittedEntryMissingOrMismatched,
                        detail = "Live entry does not match committed receipt active artifact.",
                        receipt = receipt,
                    )
                }
            }

            KodexTransactionPhase.FreshStaging -> {
                val pending = receipt.pending
                    ?: return KodexReconcileOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "FreshStaging receipt lacks pending transaction.",
                        receipt = receipt,
                    )
                when {
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifact(entry, pending.target) -> {
                        val finalizedArtifact = pending.target.copy(
                            fileIdentity = entry.fileIdentity.withoutLinkCount(),
                            imageEvidence = entry.imageEvidence ?: pending.target.imageEvidence,
                        )
                        val committed = receipt.copy(
                            phase = KodexTransactionPhase.Committed,
                            active = finalizedArtifact,
                            pending = null,
                            updatedAtEpochMs = nowEpochMillis(),
                        )
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committed)) {
                            return KodexReconcileOutcome.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to write recovered Committed receipt after FreshStaging.",
                                receipt = receipt,
                            )
                        }
                        KodexReconcileOutcome.RecoveredCommitted(receipt = committed, entry = entry)
                    }
                    entry is KodexRegularFileInspection.Absent -> {
                        val stagedPath = canonicalLayout.stagedPath(pending.stagedFileName)
                        val stagedDelete = platform.deleteOwnedFile(stagedPath)
                        val receiptDelete = platform.deleteOwnedFile(canonicalLayout.receiptPath)
                        if (receiptDelete is KodexDeleteResult.Deleted || receiptDelete is KodexDeleteResult.AlreadyAbsent) {
                            KodexReconcileOutcome.RecoveredRolledBackToUninstalled(
                                cleanedStagedFile = stagedDelete is KodexDeleteResult.Deleted,
                            )
                        } else {
                            KodexReconcileOutcome.RescueRequired(
                                reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                                detail = "FreshStaging entry is absent, but uncommitted receipt could not be removed.",
                                receipt = receipt,
                            )
                        }
                    }
                    else -> KodexReconcileOutcome.RescueRequired(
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
                    return KodexReconcileOutcome.RescueRequired(
                        reason = KodexRescueReason.CorruptOrInvalidReceipt,
                        detail = "Replacing receipt is missing pending previous artifact or backup filename.",
                        receipt = receipt,
                    )
                }
                when {
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifact(entry, pending.target) -> {
                        val finalizedArtifact = pending.target.copy(
                            fileIdentity = entry.fileIdentity.withoutLinkCount(),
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
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, committed)) {
                            return KodexReconcileOutcome.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to write recovered Committed receipt after Replacing.",
                                receipt = receipt,
                            )
                        }
                        val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, committed).receipt
                        KodexReconcileOutcome.RecoveredCommitted(receipt = swept, entry = entry)
                    }
                    entry is KodexRegularFileInspection.Regular && entryMatchesArtifact(entry, previous) -> {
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
                        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, restored)) {
                            return KodexReconcileOutcome.RescueRequired(
                                reason = KodexRescueReason.CorruptOrInvalidReceipt,
                                detail = "Failed to persist restored Committed receipt during Replacing rollback.",
                                receipt = receipt,
                            )
                        }
                        safeCleanupOwnedStagingFile(canonicalLayout.stagedPath(pending.stagedFileName), entry.fileIdentity)
                        val swept = sweepRetiredBackupsInLock(canonicalLayout, ready, restored).receipt
                        KodexReconcileOutcome.RecoveredRolledBack(receipt = swept, entry = entry)
                    }
                    else -> KodexReconcileOutcome.RescueRequired(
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
        if (!tryWriteReceiptAtomically(ready.canonicalInstallDir, restored)) {
            return KodexInstallOutcome.RescueRequired(
                reason = KodexRescueReason.RollbackReceiptCleanupFailed,
                detail = "Atomic replace left old entry intact, but restoring Committed receipt failed.",
                receipt = replacingReceipt,
            )
        }
        safeCleanupOwnedStagingFile(canonicalLayout.stagedPath(stagedFileName), previous.fileIdentity)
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

        val updated = if (remaining.size != receipt.retiredBackups.size) {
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
        if (rechecked.canonicalInstallDir != preReady.canonicalInstallDir) return null
        if (rechecked.directoryIdentity != preReady.directoryIdentity) return null
        if (rechecked.isOfficialDefaultDirectory != preReady.isOfficialDefaultDirectory) return null
        return rechecked
    }

    private suspend fun verifyStagedFileInLock(
        stagedPath: Path,
        expectedDirectoryIdentity: KodexDirectoryIdentity,
        liveEntryIdentity: KodexFileIdentity?,
        target: EnvironmentCliTarget,
    ): KodexRegularFileInspection.Regular? {
        var staged = platform.inspectRegularFile(stagedPath, computeSha256 = true) as? KodexRegularFileInspection.Regular
            ?: return null
        if (!staged.ownerVerified) return null
        if (staged.fileIdentity.volumeId != expectedDirectoryIdentity.volumeId) return null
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
            staged = platform.inspectRegularFile(stagedPath, computeSha256 = true) as? KodexRegularFileInspection.Regular
                ?: return null
            if (!staged.ownerVerified || !staged.isExecutable) return null
            if (staged.fileIdentity.volumeId != expectedDirectoryIdentity.volumeId) return null
            if (liveEntryIdentity != null && staged.fileIdentity.sameFileAs(liveEntryIdentity)) return null
            if (staged.size != target.size || staged.sha256 != target.sha256) return null
        }
        return staged
    }

    private suspend fun loadAndValidateReceiptInLock(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): LoadedReceipt = when (val read = platform.readPrivateText(canonicalLayout.receiptPath, MaxKodexInstallationReceiptBytes)) {
        KodexPrivateTextRead.Absent -> LoadedReceipt.Absent
        is KodexPrivateTextRead.Invalid -> LoadedReceipt.Rescue(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Receipt file failed private regular-file check (${read.reason}): ${read.detail}",
            receipt = null,
        )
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
            val validation = validateReceiptStructure(
                receipt = decoded,
                layout = canonicalLayout,
                directoryIdentity = ready.directoryIdentity,
                isOfficialDefaultDirectory = ready.isOfficialDefaultDirectory,
            )
            if (validation != null) {
                LoadedReceipt.Rescue(reason = validation.reason, detail = validation.detail, receipt = decoded)
            } else {
                LoadedReceipt.Valid(decoded)
            }
        }
    }

    private suspend fun readBaselineGenerationUnchecked(
        canonicalLayout: KodexInstallationLayout,
        ready: KodexInstallationEligibility.Ready,
    ): Long? {
        val loaded = loadAndValidateReceiptInLock(canonicalLayout, ready) as? LoadedReceipt.Valid ?: return null
        return loaded.receipt.takeIf { it.phase == KodexTransactionPhase.Committed }?.generation
    }

    private suspend fun safeCleanupOwnedStagingFile(
        stagedPath: Path,
        liveEntryIdentity: KodexFileIdentity,
    ) {
        val inspected = platform.inspectRegularFile(stagedPath, computeSha256 = false)
        if (inspected !is KodexRegularFileInspection.Regular) return
        if (!inspected.ownerVerified) return
        if (inspected.fileIdentity.sameFileAs(liveEntryIdentity)) return
        platform.deleteOwnedFile(stagedPath)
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
    data class Valid(val receipt: KodexInstallationReceipt) : LoadedReceipt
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
): ReceiptValidationError? {
    if (receipt.schemaVersion != KodexInstallationReceiptSchemaVersion) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "Unsupported receipt schema_version: ${receipt.schemaVersion}",
        )
    }
    if (directoryIdentity != null && receipt.directoryIdentity != directoryIdentity) {
        return ReceiptValidationError(
            reason = KodexRescueReason.ReceiptDirectoryIdentityMismatch,
            detail = "Receipt directory identity does not match current installation directory.",
        )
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
        validateRetainedArtifact(retained, "last_rescue_backup")?.let { return it }
    }
    for (retired in receipt.retiredBackups) {
        validateRetainedArtifact(retired, "retired_backups")?.let { return it }
    }

    return when (receipt.phase) {
        KodexTransactionPhase.Committed -> {
            if (receipt.active == null || receipt.pending != null) {
                ReceiptValidationError(
                    reason = KodexRescueReason.CorruptOrInvalidReceipt,
                    detail = "Committed receipt must have non-null active and null pending.",
                )
            } else {
                validateArtifact(receipt.active, "active")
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
                validateArtifact(pending.target, "pending.target")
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
                validateArtifact(active, "active")
                    ?: validateArtifact(pending.target, "pending.target")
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
): ReceiptValidationError? {
    if (!isOwnedKodexBackupFileName(retained.fileName)) {
        return ReceiptValidationError(
            reason = KodexRescueReason.CorruptOrInvalidReceipt,
            detail = "$fieldName contains invalid backup filename: ${retained.fileName}",
        )
    }
    return validateArtifact(retained.artifact, "$fieldName.artifact")
}

private fun validateArtifact(
    artifact: KodexInstalledArtifact,
    fieldName: String,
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
    return null
}

internal fun entryMatchesArtifact(
    entry: KodexRegularFileInspection.Regular,
    artifact: KodexInstalledArtifact,
): Boolean {
    if (!entry.ownerVerified || !entry.isExecutable) return false
    if (entry.size != artifact.size || entry.sha256 != artifact.sha256) return false
    if (!entry.fileIdentity.sameFileAs(artifact.fileIdentity)) return false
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
): Boolean {
    if (running.compiledVersion != artifact.version) return false
    return when (val evidence = running.evidence) {
        is KodexRunningImageEvidence.LinuxProcSelfExe -> {
            evidence.sha256 == artifact.sha256 &&
                evidence.size == artifact.size &&
                evidence.fileIdentity.sameFileAs(artifact.fileIdentity) &&
                evidence.fileIdentity.sameFileAs(liveEntry.fileIdentity)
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

private fun runningMatchesSupersededExpectedArtifact(
    running: KodexRunningImageIdentity,
    expectation: KodexInstallationHandoffExpectation,
    receipt: KodexInstallationReceipt,
): Boolean {
    if (running.compiledVersion != expectation.expectedVersion) return false
    val historical = buildList {
        receipt.lastRescueBackup?.let { add(it.artifact) }
        addAll(receipt.retiredBackups.map { it.artifact })
    }.filter { it.version == expectation.expectedVersion && it.sha256 == expectation.expectedSha256 }

    return when (val evidence = running.evidence) {
        is KodexRunningImageEvidence.LinuxProcSelfExe -> {
            evidence.sha256 == expectation.expectedSha256 &&
                (historical.isEmpty() || historical.any { it.size == evidence.size && it.fileIdentity.sameFileAs(evidence.fileIdentity) })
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
