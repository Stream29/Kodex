package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path

internal sealed interface ManagedEnrollAdmission {
    data class Admitted(
        val canonicalLayout: KodexInstallationLayout,
        val expectation: KodexInstallationHandoffExpectation,
    ) : ManagedEnrollAdmission

    data class PreRedeemHandoff(
        val handoff: ClientAgentEnrollPreRedeemHandoffTarget,
    ) : ManagedEnrollAdmission

    data class Rejected(val reason: String) : ManagedEnrollAdmission
}

internal fun resolveEnrollManagedLaunchContext(
    options: ClientAgentEnrollOptions,
): ClientAgentEnrollManagedLaunchContext? = options.managedLaunch

internal fun validateEnrollPreRedeemHandoffPayload(
    payload: ClientAgentEnrollPreRedeemHandoffPayload,
) {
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
    require(targetEndpoint.httpBaseUrl == payload.releaseOrigin) {
        "enrollTarget.httpBaseUrl must match releaseOrigin: ${payload.enrollTarget.httpBaseUrl} != ${payload.releaseOrigin}"
    }
    payload.installDir?.let { dir ->
        require(dir.isNotBlank() && dir.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "installDir must not be blank or contain CR, LF, or NUL."
        }
    }
}

/**
 * Validates an explicit `--kodex-bin` wrapper for background service registration before token
 * redemption, without referencing legacy launcher environment variables or core cache layouts.
 */
internal suspend fun validateManagedEnrollWrapper(
    raw: String,
    osPlatform: OsPlatform,
    fileSystem: CoroutineFileSystem,
): Path {
    require(raw.isNotBlank() && raw.none { it == '\u0000' || it == '\r' || it == '\n' }) {
        "Invalid --kodex-bin: executable path must be non-blank and must not contain NUL, CR, or LF."
    }
    requireServiceText(
        raw,
        "Invalid --kodex-bin: executable path cannot be represented losslessly. Enrollment token was not redeemed.",
    )
    val resolved = resolveEnrollExecutablePath(Path(raw), osPlatform)
    val resolvedText = resolved.toString()
    require(
        isStrictAbsoluteServicePath(resolvedText, osPlatform) &&
            resolvedText.trimEnd() == resolvedText &&
            resolvedText.none { it == '\u0000' || it == '\r' || it == '\n' },
    ) {
        "Invalid --kodex-bin: executable path must resolve to an unchanged absolute path."
    }
    requireServiceText(
        resolvedText,
        "Invalid --kodex-bin: resolved executable path cannot be represented losslessly. Enrollment token was not redeemed.",
    )
    if (currentNativeExecutablePath() != null && osPlatform == currentOsPlatform()) {
        val image = try {
            daemonLaunchImage(resolved, executable = true)
        } catch (_: Exception) {
            null
        }
        check(image != null) {
            "Invalid --kodex-bin: executable wrapper was not found or is not an executable regular file."
        }
    } else {
        check(fileSystem.exists(resolved)) {
            "Invalid --kodex-bin: executable wrapper was not found."
        }
    }
    return resolved
}

private fun isStrictAbsoluteServicePath(path: String, platform: OsPlatform): Boolean = when (platform) {
    OsPlatform.Linux, OsPlatform.Macos -> path.startsWith('/')
    OsPlatform.Windows -> {
        val hasDriveRoot = path.length >= 3 &&
            (path[0] in 'a'..'z' || path[0] in 'A'..'Z') &&
            path[1] == ':' &&
            (path[2] == '\\' || path[2] == '/')
        hasDriveRoot || path.startsWith("\\\\")
    }
}

/**
 * Enforces BIN17 §2–§3 managed enroll admission and forced pre-redeem update check against the
 * single [KodexManagedDistributionService] / [KodexInstallationService] transaction boundary.
 *
 * Guarantees:
 * - Runs strictly BEFORE any enrollment token redemption or configuration write.
 * - Never creates or consults a separate DA30 cooldown guard or legacy launcher fallback.
 * - Re-enters at most once before redeeming ([ManagedEnrollAdmission.PreRedeemHandoff]); any
 *   ineligibility, binding mismatch, startup mismatch, manifest/download failure, rescue state,
 *   or second version jump fails closed so the single-use enrollment token is never consumed.
 */
internal suspend fun admitAndUpdateBeforeEnrollRedeem(
    target: DaemonLaunchTarget.Enroll,
    allowInsecureLoopback: Boolean,
    protocolVersion: String,
    managedContext: ClientAgentEnrollManagedLaunchContext,
    env: (String) -> String?,
    distributionService: KodexManagedDistributionService,
    installationService: KodexInstallationService,
): ManagedEnrollAdmission {
    if (managedContext.expectedEnrollTarget != null && managedContext.expectedEnrollTarget != target) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll target mismatch before redeem: expected ${managedContext.expectedEnrollTarget.httpBaseUrl}, " +
                "resolved ${target.httpBaseUrl}. Enrollment token was not redeemed.",
        )
    }

    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion)
        ?: return ManagedEnrollAdmission.Rejected(
            "Managed enroll requires a strict X.Y.Z compiled version, got '$protocolVersion'. Enrollment token was not redeemed.",
        )

    val layout = distributionService.resolveLayout(
        explicitInstallDir = managedContext.installDir,
        targetPlatform = null,
        env = env,
    ) ?: return ManagedEnrollAdmission.Rejected(
        "Managed enroll cannot resolve a supported single-binary installation target or directory. Enrollment token was not redeemed.",
    )

    val isReentry = managedContext.preRedeemUpdateAttempted || managedContext.handoffExpectation != null
    var handoffVerifiedExact = true
    val handoffExpectation = managedContext.handoffExpectation
    if (handoffExpectation != null) {
        when (val verification = distributionService.verifyHandoffLaunch(layout, handoffExpectation, protocolVersion)) {
            is KodexHandoffVerification.ExactMatch -> {
                if (!verification.receipt.binding().matchesReleaseOrigin(target.httpBaseUrl)) {
                    return ManagedEnrollAdmission.Rejected(
                        "Managed enroll target (${target.httpBaseUrl}) does not match installation binding " +
                            "(${verification.receipt.releaseOrigin}). Enrollment token was not redeemed.",
                    )
                }
            }
            is KodexHandoffVerification.AcceptedNewerVersion -> {
                handoffVerifiedExact = false
                if (!verification.receipt.binding().matchesReleaseOrigin(target.httpBaseUrl)) {
                    return ManagedEnrollAdmission.Rejected(
                        "Managed enroll target (${target.httpBaseUrl}) does not match installation binding " +
                            "(${verification.receipt.releaseOrigin}). Enrollment token was not redeemed.",
                    )
                }
            }
            is KodexHandoffVerification.SupersededByNewerInstalled -> {
                return ManagedEnrollAdmission.Rejected(
                    "A newer Kodex version (${verification.installed.version}) was installed after the single " +
                        "pre-redeem enroll handoff (running ${verification.runningVersion}). Re-run 'kodex daemon enroll' " +
                        "with the installed binary; enrollment token was not redeemed.",
                )
            }
            is KodexHandoffVerification.Rejected -> {
                return ManagedEnrollAdmission.Rejected(
                    "Post-handoff enroll startup verification failed (${verification.reason}): ${verification.detail}. " +
                        "Enrollment token was not redeemed.",
                )
            }
        }
    }

    val reconciled = when (val initial = distributionService.reconcile(layout)) {
        is KodexReconcileOutcome.UnboundEntry -> {
            if (isReentry || !managedContext.allowClaimOfficialUnbound) {
                return ManagedEnrollAdmission.Rejected(
                    "Managed enroll entry is unbound without a receipt; trusted reinstallation is required. Enrollment token was not redeemed.",
                )
            }
            if (target.httpBaseUrl != OfficialKodexBackendOrigin || allowInsecureLoopback) {
                return ManagedEnrollAdmission.Rejected(
                    "Unbound single binary can only be claimed against the official origin $OfficialKodexBackendOrigin. Enrollment token was not redeemed.",
                )
            }
            val manifestCheck = distributionService.checkManifest(
                binding = KodexInstallationBinding.official(),
                ifNoneMatch = null,
                bypassCache = true,
            )
            val officialManifest = (manifestCheck as? KodexManagedManifestCheckResult.Available)?.manifest
                ?: return ManagedEnrollAdmission.Rejected(
                    "Cannot claim unbound official binary before enroll: failed to verify current official manifest " +
                        "($manifestCheck). Enrollment token was not redeemed.",
                )
            val officialTarget = officialManifest.targets[layout.targetPlatform]
                ?: return ManagedEnrollAdmission.Rejected(
                    "Official manifest is missing target '${layout.targetPlatform}'. Enrollment token was not redeemed.",
                )
            when (
                val claim = installationService.claimOfficialUnboundEntry(
                    layout = layout,
                    manifest = officialManifest,
                    target = officialTarget,
                    compiledVersion = protocolVersion,
                )
            ) {
                is KodexClaimOutcome.Claimed,
                is KodexClaimOutcome.AlreadyBound,
                -> distributionService.reconcile(layout)

                is KodexClaimOutcome.Ineligible -> {
                    return ManagedEnrollAdmission.Rejected(
                        "Managed enroll installation ineligible (${claim.reason}): ${claim.detail}. Enrollment token was not redeemed.",
                    )
                }
                is KodexClaimOutcome.ReinstallRequired -> {
                    return ManagedEnrollAdmission.Rejected(
                        "Unbound official binary cannot be claimed (${claim.reason}): ${claim.detail}. " +
                            "Trusted reinstallation is required; enrollment token was not redeemed.",
                    )
                }
                is KodexClaimOutcome.Failed -> {
                    return ManagedEnrollAdmission.Rejected(
                        "Failed to claim unbound official binary (${claim.reason}): ${claim.detail}. Enrollment token was not redeemed.",
                    )
                }
            }
        }
        else -> initial
    }

    val (receipt, liveEntry) = when (reconciled) {
        is KodexReconcileOutcome.Healthy -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.RecoveredCommitted -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.RecoveredRolledBack -> reconciled.receipt to reconciled.entry
        is KodexReconcileOutcome.Ineligible -> {
            return ManagedEnrollAdmission.Rejected(
                "Managed enroll cannot proceed on ineligible installation (${reconciled.reason}): ${reconciled.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexReconcileOutcome.RescueRequired -> {
            return ManagedEnrollAdmission.Rejected(
                "Managed enroll blocked: installation requires independent rescue (${reconciled.reason}): ${reconciled.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        KodexReconcileOutcome.Uninstalled,
        is KodexReconcileOutcome.RecoveredRolledBackToUninstalled,
        is KodexReconcileOutcome.UnboundEntry,
        -> {
            return ManagedEnrollAdmission.Rejected(
                "Managed enroll requires a verified bound installation receipt before redeeming. Enrollment token was not redeemed.",
            )
        }
    }

    val active = receipt.active
        ?: return ManagedEnrollAdmission.Rejected(
            "Committed installation receipt is missing active artifact. Enrollment token was not redeemed.",
        )

    val binding = receipt.binding()
    if (!binding.matchesReleaseOrigin(target.httpBaseUrl)) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll backend (${target.httpBaseUrl}) does not match installation release origin " +
                "(${binding.releaseOrigin}); --backend-url does not rebind an installation. Enrollment token was not redeemed.",
        )
    }

    val statusSnapshot = distributionService.inspectStatus(layout, protocolVersion)
    val readyEligibility = statusSnapshot.eligibility as? KodexInstallationEligibility.Ready
    if (readyEligibility == null) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll installation directory is not ready (${statusSnapshot.eligibility}). Enrollment token was not redeemed.",
        )
    }
    val canonicalLayout = statusSnapshot.layout
    if (!canonicalLayout.entryPath.isAbsolute || !canonicalLayout.installDir.isAbsolute) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll installation layout did not resolve to absolute paths. Enrollment token was not redeemed.",
        )
    }

    val activeSemVer = KodexSemVer.parse(active.version)
    if (activeSemVer > runningSemVer) {
        if (isReentry) {
            return ManagedEnrollAdmission.Rejected(
                "Installed version (${active.version}) is newer than running version ($protocolVersion), " +
                    "and enroll already performed its single pre-redeem handoff. Re-run 'kodex daemon enroll' " +
                    "with the installed binary; enrollment token was not redeemed.",
            )
        }
        val handoff = verifyPreRedeemHandoffTarget(
            distributionService = distributionService,
            layout = canonicalLayout,
            protocolVersion = protocolVersion,
            binding = binding,
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            enrollTarget = target,
            manifestVerified = false,
        ) ?: return ManagedEnrollAdmission.Rejected(
            "Failed to verify newer installed binary before enroll handoff. Enrollment token was not redeemed.",
        )
        return ManagedEnrollAdmission.PreRedeemHandoff(handoff)
    }
    if (activeSemVer < runningSemVer) {
        return ManagedEnrollAdmission.Rejected(
            "Running version $protocolVersion is ahead of installed receipt version ${active.version}; " +
                "refusing enroll. Enrollment token was not redeemed.",
        )
    }
    if (!runningMatchesInstalledArtifact(statusSnapshot.running, active, liveEntry, readyEligibility, receipt.schemaVersion)) {
        return ManagedEnrollAdmission.Rejected(
            "Running executable startup image does not match verified installed entry ${canonicalLayout.entryPath}. " +
                "Enrollment token was not redeemed.",
        )
    }

    if (isReentry) {
        if (!managedContext.manifestVerifiedBeforeHandoff || !handoffVerifiedExact) {
            val manifestCheck = distributionService.checkManifest(
                binding = binding,
                ifNoneMatch = null,
                bypassCache = true,
            )
            val manifest = (manifestCheck as? KodexManagedManifestCheckResult.Available)?.manifest
                ?: return ManagedEnrollAdmission.Rejected(
                    "Pre-redeem manifest check failed after handoff ($manifestCheck). Enrollment token was not redeemed.",
                )
            val manifestTarget = manifest.targets[canonicalLayout.targetPlatform]
                ?: return ManagedEnrollAdmission.Rejected(
                    "Bound manifest is missing target '${canonicalLayout.targetPlatform}'. Enrollment token was not redeemed.",
                )
            val manifestSemVer = KodexSemVer.parseOrNull(manifest.version)
                ?: return ManagedEnrollAdmission.Rejected(
                    "Bound manifest returned invalid version '${manifest.version}'. Enrollment token was not redeemed.",
                )
            if (manifestSemVer > activeSemVer) {
                return ManagedEnrollAdmission.Rejected(
                    "Newer Kodex version ${manifest.version} is available, but enroll already performed its single " +
                        "pre-redeem handoff (running ${active.version}). Re-run 'kodex daemon enroll' with the " +
                        "installed binary; enrollment token was not redeemed.",
                )
            }
            if (manifestSemVer < activeSemVer) {
                return ManagedEnrollAdmission.Rejected(
                    "Bound manifest version ${manifest.version} is older than installed ${active.version}; " +
                        "refusing downgrade. Enrollment token was not redeemed.",
                )
            }
            if (manifestTarget.sha256 != active.sha256 || manifestTarget.size != active.size) {
                return ManagedEnrollAdmission.Rejected(
                    "Bound manifest digest or size for ${manifest.version} does not match installed binary. " +
                        "Enrollment token was not redeemed.",
                )
            }
        }
        return verifyAdmittedCurrentEntry(
            distributionService = distributionService,
            layout = canonicalLayout,
            protocolVersion = protocolVersion,
            binding = binding,
        )
    }

    // First enroll invocation: perform forced pre-redeem update check against the bound origin.
    return when (
        val updateOutcome = distributionService.updateBoundInstallation(
            KodexManagedUpdateRequest(
                layout = canonicalLayout,
                compiledVersion = protocolVersion,
                expectedBinding = binding,
                allowClaimOfficialUnbound = false,
                ifNoneMatch = null,
                bypassCache = true,
            ),
        )
    ) {
        is KodexManagedUpdateOutcome.AlreadyUpToDate -> {
            verifyAdmittedCurrentEntry(
                distributionService = distributionService,
                layout = canonicalLayout,
                protocolVersion = protocolVersion,
                binding = binding,
            )
        }
        is KodexManagedUpdateOutcome.Updated -> {
            val updatedActive = updateOutcome.receipt.active
                ?: return ManagedEnrollAdmission.Rejected(
                    "Updated installation receipt is missing active artifact. Enrollment token was not redeemed.",
                )
            val handoff = verifyPreRedeemHandoffTarget(
                distributionService = distributionService,
                layout = canonicalLayout,
                protocolVersion = protocolVersion,
                binding = binding,
                expectedVersion = updatedActive.version,
                expectedSha256 = updatedActive.sha256,
                enrollTarget = target,
                manifestVerified = true,
            ) ?: return ManagedEnrollAdmission.Rejected(
                "Updated installation failed local read-back verification before enroll handoff. Enrollment token was not redeemed.",
            )
            ManagedEnrollAdmission.PreRedeemHandoff(handoff)
        }
        is KodexManagedUpdateOutcome.ConsumeNewerInstalled -> {
            val handoff = verifyPreRedeemHandoffTarget(
                distributionService = distributionService,
                layout = canonicalLayout,
                protocolVersion = protocolVersion,
                binding = binding,
                expectedVersion = updateOutcome.installed.version,
                expectedSha256 = updateOutcome.installed.sha256,
                enrollTarget = target,
                manifestVerified = false,
            ) ?: return ManagedEnrollAdmission.Rejected(
                "Newer installed binary failed local read-back verification before enroll handoff. Enrollment token was not redeemed.",
            )
            ManagedEnrollAdmission.PreRedeemHandoff(handoff)
        }
        is KodexManagedUpdateOutcome.ManifestUnavailable -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update check failed because the bound manifest was unavailable (${updateOutcome.result}). " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.ManifestChangedDuringDownload -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update aborted because the release manifest changed during download " +
                    "(${updateOutcome.initialVersion} -> ${updateOutcome.refreshedVersion}). Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.DownloadFailed -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update download failed (${updateOutcome.failure.kind}): ${updateOutcome.failure.reason}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.Busy -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update blocked because the installation entry is currently busy: ${updateOutcome.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.ClaimReinstallRequired -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update requires trusted reinstallation (${updateOutcome.reason}): ${updateOutcome.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.Ineligible -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update blocked on ineligible installation (${updateOutcome.reason}): ${updateOutcome.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.Rejected -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update rejected (${updateOutcome.reason}): ${updateOutcome.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.Failed -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update failed (${updateOutcome.reason}): ${updateOutcome.detail}. " +
                    "Enrollment token was not redeemed.",
            )
        }
        is KodexManagedUpdateOutcome.RescueRequired -> {
            ManagedEnrollAdmission.Rejected(
                "Pre-redeem update blocked because the installation requires independent rescue " +
                    "(${updateOutcome.reason}): ${updateOutcome.detail}. Enrollment token was not redeemed.",
            )
        }
    }
}

private suspend fun verifyPreRedeemHandoffTarget(
    distributionService: KodexManagedDistributionService,
    layout: KodexInstallationLayout,
    protocolVersion: String,
    binding: KodexInstallationBinding,
    expectedVersion: String,
    expectedSha256: String,
    enrollTarget: DaemonLaunchTarget.Enroll,
    manifestVerified: Boolean,
): ClientAgentEnrollPreRedeemHandoffTarget? {
    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion) ?: return null
    val expectedSemVer = KodexSemVer.parseOrNull(expectedVersion) ?: return null
    val snapshot = try {
        distributionService.inspectStatus(layout, protocolVersion)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    val readyEligibility = snapshot.eligibility as? KodexInstallationEligibility.Ready ?: return null
    if (snapshot.requiresRescue || snapshot.requiresReconciliation) return null

    val receipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt ?: return null
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed }?.active ?: return null
    if (receipt.binding() != binding) return null

    val entry = snapshot.entry as? KodexRegularFileInspection.Regular ?: return null
    if (!entryMatchesArtifact(entry, active, readyEligibility, receipt.schemaVersion)) return null

    val activeSemVer = KodexSemVer.parseOrNull(active.version) ?: return null
    if (activeSemVer <= runningSemVer) return null
    if (activeSemVer < expectedSemVer) return null
    if (activeSemVer == expectedSemVer && active.sha256 != expectedSha256) return null
    if (!snapshot.layout.entryPath.isAbsolute || !snapshot.layout.installDir.isAbsolute) return null

    val effectiveManifestVerified = manifestVerified &&
        active.version == expectedVersion &&
        active.sha256 == expectedSha256
    return ClientAgentEnrollPreRedeemHandoffTarget(
        entryExecutablePath = snapshot.layout.entryPath,
        installDir = snapshot.layout.installDir,
        enrollTarget = enrollTarget,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
        manifestVerified = effectiveManifestVerified,
    )
}

private suspend fun verifyAdmittedCurrentEntry(
    distributionService: KodexManagedDistributionService,
    layout: KodexInstallationLayout,
    protocolVersion: String,
    binding: KodexInstallationBinding,
): ManagedEnrollAdmission {
    val runningSemVer = KodexSemVer.parseOrNull(protocolVersion)
        ?: return ManagedEnrollAdmission.Rejected(
            "Managed enroll requires a strict X.Y.Z compiled version, got '$protocolVersion'. Enrollment token was not redeemed.",
        )
    val snapshot = try {
        distributionService.inspectStatus(layout, protocolVersion)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return ManagedEnrollAdmission.Rejected(
            "Pre-redeem installation recheck failed (${failure.message ?: failure::class.simpleName}). Enrollment token was not redeemed.",
        )
    }
    val readyEligibility = snapshot.eligibility as? KodexInstallationEligibility.Ready
    if (readyEligibility == null) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll installation directory is no longer ready (${snapshot.eligibility}). Enrollment token was not redeemed.",
        )
    }
    if (snapshot.requiresRescue || snapshot.requiresReconciliation) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll installation requires reconciliation or rescue before redeeming. Enrollment token was not redeemed.",
        )
    }
    val receipt = (snapshot.receiptStatus as? KodexReceiptStatus.Valid)?.receipt
        ?: return ManagedEnrollAdmission.Rejected(
            "Managed enroll receipt is missing or invalid on pre-redeem recheck. Enrollment token was not redeemed.",
        )
    val active = receipt.takeIf { it.phase == KodexTransactionPhase.Committed }?.active
        ?: return ManagedEnrollAdmission.Rejected(
            "Managed enroll receipt is not committed on pre-redeem recheck. Enrollment token was not redeemed.",
        )
    if (receipt.binding() != binding) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll installation binding changed during pre-redeem check. Enrollment token was not redeemed.",
        )
    }
    val entry = snapshot.entry as? KodexRegularFileInspection.Regular
        ?: return ManagedEnrollAdmission.Rejected(
            "Managed enroll formal entry is missing or invalid on pre-redeem recheck. Enrollment token was not redeemed.",
        )
    if (!entryMatchesArtifact(entry, active, readyEligibility, receipt.schemaVersion)) {
        return ManagedEnrollAdmission.Rejected(
            "Managed enroll formal entry does not match committed receipt on pre-redeem recheck. Enrollment token was not redeemed.",
        )
    }
    val activeSemVer = KodexSemVer.parseOrNull(active.version)
        ?: return ManagedEnrollAdmission.Rejected(
            "Committed installation receipt has invalid version '${active.version}'. Enrollment token was not redeemed.",
        )
    if (activeSemVer != runningSemVer) {
        return ManagedEnrollAdmission.Rejected(
            "Installed version (${active.version}) diverged from running version ($protocolVersion) before redeem. " +
                "Enrollment token was not redeemed.",
        )
    }
    if (!runningMatchesInstalledArtifact(snapshot.running, active, entry, readyEligibility, receipt.schemaVersion)) {
        return ManagedEnrollAdmission.Rejected(
            "Running executable startup image does not match verified installed entry ${snapshot.layout.entryPath}. " +
                "Enrollment token was not redeemed.",
        )
    }
    if (!snapshot.layout.entryPath.isAbsolute || !snapshot.layout.installDir.isAbsolute) {
        return ManagedEnrollAdmission.Rejected(
            "Verified installation layout does not resolve to absolute paths. Enrollment token was not redeemed.",
        )
    }
    return ManagedEnrollAdmission.Admitted(
        canonicalLayout = snapshot.layout,
        expectation = KodexInstallationHandoffExpectation(
            expectedVersion = active.version,
            expectedSha256 = active.sha256,
            releaseOrigin = receipt.releaseOrigin,
            allowInsecureLoopback = receipt.allowInsecureLoopback,
        ),
    )
}
