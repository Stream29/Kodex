package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentCliTargetLabels
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.OfficialKodexStaticOrigin
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Current schema version for `.kodex-install.receipt.json`. */
public const val KodexInstallationReceiptSchemaVersion: Int = 1

/** Schema version 2 for Linux ext4 filesystem-UUID volume binding (`linux-ext4:<32-hex>`). */
public const val KodexInstallationReceiptSchemaVersionV2: Int = 2

/** Volume ID prefix for Linux ext4 filesystem UUID evidence (`linux-ext4:` + 32 lowercase hex). */
public const val LinuxExt4VolumeIdPrefix: String = "linux-ext4:"

/** Returns `true` iff [value] is `linux-ext4:` followed by 32 lowercase hex chars and not all zeros. */
public fun isValidLinuxExt4VolumeId(value: String): Boolean {
    if (!value.startsWith(LinuxExt4VolumeIdPrefix)) return false
    val hex = value.substring(LinuxExt4VolumeIdPrefix.length)
    return hex.length == 32 && hex.all { it in '0'..'9' || it in 'a'..'f' } && hex.any { it != '0' }
}

/** Non-persistent Linux mount/filesystem volume evidence captured once per verification segment. */
public sealed interface KodexLinuxVolumeEvidence {
    public data class Ext4Uuid(
        public val volumeId: String,
        public val mountId: Long,
        public val liveDeviceId: String,
    ) : KodexLinuxVolumeEvidence {
        init {
            require(isValidLinuxExt4VolumeId(volumeId)) { "Invalid Linux ext4 volumeId format." }
            require(mountId >= 0L) { "mountId must be non-negative: $mountId" }
            require(liveDeviceId.isNotBlank()) { "liveDeviceId must not be blank." }
        }
    }

    /** Confirmed other supported filesystem, subdir bind layout, or kernel lacks UUID ioctl; v1 strict applies on fresh/claim only. */
    public data class UnsupportedFilesystemOrLayout(public val detail: String) : KodexLinuxVolumeEvidence

    /** Transient I/O or temporary inability to read procfs/ioctl; must never downgrade to v1. */
    public data class TransientUnavailable(public val detail: String) : KodexLinuxVolumeEvidence

    /** Ambiguous mountinfo, path shadowing, or invalid kernel output; must never downgrade to v1. */
    public data class ConflictOrInvalid(public val detail: String) : KodexLinuxVolumeEvidence
}

/** Non-persistent Linux v2 installation directory tuple passed in one-shot same-process handoff env only. */
@Serializable
public data class KodexLinuxHandoffDirTuple(
    @SerialName("dev") public val deviceId: String,
    @SerialName("ino") public val directoryId: String,
    @SerialName("mnt_id") public val mountId: Long,
) {
    init {
        require(deviceId.isNotBlank() && directoryId.isNotBlank()) { "Linux handoff dir tuple IDs must not be blank." }
        require(mountId >= 0L) { "Linux handoff mountId must be non-negative: $mountId" }
    }
}

/** Stable sidecar lock file inside the installation directory; never unlinked after creation. */
public const val KodexInstallationLockFileName: String = ".kodex-install.lock"

/** Private atomic transaction receipt inside the installation directory (`0600` / user-only ACL). */
public const val KodexInstallationReceiptFileName: String = ".kodex-install.receipt.json"

/** Filename prefix for same-directory exclusive staged binaries. */
public const val KodexInstallationStagingPrefix: String = ".kodex.stage."

/** Filename suffix for same-directory exclusive staged binaries. */
public const val KodexInstallationStagingSuffix: String = ".tmp"

/** Filename prefix for same-directory transaction backup hardlinks. */
public const val KodexInstallationBackupPrefix: String = ".kodex.bak."

/** Maximum decoded executable size accepted by the installation transaction (256 MiB). */
public const val MaxKodexInstallationBinaryBytes: Long = 256L * 1024L * 1024L

/** Maximum size accepted when reading the local installation receipt (256 KiB). */
public const val MaxKodexInstallationReceiptBytes: Long = 256L * 1024L

/** Default bounded retry budget for transient Windows sharing conflicts during atomic replace. */
public const val DefaultWindowsSharingRetryBudgetMs: Long = 5_000L

/** Default minimum age before `clean` removes an unreferenced staging file, avoiding active lock-free downloads. */
public const val DefaultOrphanStagingMinAgeMillis: Long = 10L * 60L * 1000L

/** Supported native CPU architectures for the single self-updating `kodex` executable. */
public enum class KodexCpuArchitecture {
    X64,
    Arm64,
}

/** Maps an `(OsPlatform, KodexCpuArchitecture)` pair to one of the four manifest v2 target labels, or `null` if unsupported. */
public fun kodexTargetPlatformOrNull(
    osPlatform: OsPlatform,
    architecture: KodexCpuArchitecture,
): String? = when (osPlatform) {
    OsPlatform.Linux -> when (architecture) {
        KodexCpuArchitecture.X64 -> "linux-x64"
        KodexCpuArchitecture.Arm64 -> "linux-arm64"
    }
    OsPlatform.Macos -> when (architecture) {
        KodexCpuArchitecture.X64 -> null
        KodexCpuArchitecture.Arm64 -> "macos-arm64"
    }
    OsPlatform.Windows -> when (architecture) {
        KodexCpuArchitecture.X64 -> "windows-x64"
        KodexCpuArchitecture.Arm64 -> null
    }
}

/** Returns the fixed executable entry filename (`kodex` or `kodex.exe`) for a manifest v2 [targetPlatform]. */
public fun kodexEntryFileName(targetPlatform: String): String {
    require(targetPlatform in EnvironmentCliTargetLabels) {
        "Unsupported Kodex target platform: $targetPlatform"
    }
    return if (targetPlatform == "windows-x64") "kodex.exe" else "kodex"
}

/** Returns `true` iff [value] is a 32-character lowercase hexadecimal transaction identifier. */
public fun isValidKodexTransactionId(value: String): Boolean =
    value.length == 32 && value.all(::isLowercaseHexChar)

/** Returns `true` iff [value] is a 64-character lowercase hexadecimal SHA-256 digest. */
public fun isValidKodexSha256(value: String): Boolean =
    value.length == 64 && value.all(::isLowercaseHexChar)

/** Builds the installation-owned same-directory staging filename for [transactionId]. */
public fun kodexStagingFileName(transactionId: String): String {
    require(isValidKodexTransactionId(transactionId)) {
        "Kodex transactionId must be 32 lowercase hex characters: $transactionId"
    }
    return "$KodexInstallationStagingPrefix$transactionId$KodexInstallationStagingSuffix"
}

/** Builds the installation-owned same-directory backup hardlink filename for [transactionId]. */
public fun kodexBackupFileName(transactionId: String): String {
    require(isValidKodexTransactionId(transactionId)) {
        "Kodex transactionId must be 32 lowercase hex characters: $transactionId"
    }
    return "$KodexInstallationBackupPrefix$transactionId"
}

/** Returns `true` iff [fileName] strictly matches the owned staging naming pattern with no path separators. */
public fun isOwnedKodexStagingFileName(fileName: String): Boolean {
    if (!fileName.startsWith(KodexInstallationStagingPrefix) || !fileName.endsWith(KodexInstallationStagingSuffix)) {
        return false
    }
    val id = fileName.substring(
        startIndex = KodexInstallationStagingPrefix.length,
        endIndex = fileName.length - KodexInstallationStagingSuffix.length,
    )
    return isValidKodexTransactionId(id)
}

/** Returns `true` iff [fileName] strictly matches the owned backup naming pattern with no path separators. */
public fun isOwnedKodexBackupFileName(fileName: String): Boolean {
    if (!fileName.startsWith(KodexInstallationBackupPrefix)) return false
    val id = fileName.substring(startIndex = KodexInstallationBackupPrefix.length)
    return isValidKodexTransactionId(id)
}

private fun isLowercaseHexChar(ch: Char): Boolean =
    ch in '0'..'9' || ch in 'a'..'f'

/**
 * Strict `X.Y.Z` numeric tuple semantic version used for monotonic upgrade comparison.
 *
 * Pre-release suffixes, build metadata, leading zeros, and whitespace are rejected.
 */
public data class KodexSemVer(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
) : Comparable<KodexSemVer> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) {
            "KodexSemVer components must be non-negative: $major.$minor.$patch"
        }
    }

    override fun compareTo(other: KodexSemVer): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    public companion object {
        /** Parses a strict numeric `X.Y.Z` version string, or returns `null` if invalid. */
        public fun parseOrNull(raw: String): KodexSemVer? {
            val parts = raw.split('.')
            if (parts.size != 3) return null
            val major = parseNumericSegment(parts[0]) ?: return null
            val minor = parseNumericSegment(parts[1]) ?: return null
            val patch = parseNumericSegment(parts[2]) ?: return null
            return KodexSemVer(major, minor, patch)
        }

        /** Parses a strict numeric `X.Y.Z` version string, throwing [IllegalArgumentException] if invalid. */
        public fun parse(raw: String): KodexSemVer =
            parseOrNull(raw) ?: throw IllegalArgumentException("Invalid strict X.Y.Z version: $raw")

        private fun parseNumericSegment(segment: String): Int? {
            if (segment.isEmpty()) return null
            if (segment.length > 1 && segment[0] == '0') return null
            if (!segment.all { it in '0'..'9' }) return null
            return segment.toIntOrNull()?.takeIf { it >= 0 }
        }
    }
}

/** Whether an installation is bound to the official Kodex distribution or a self-hosted release origin. */
@Serializable
public enum class KodexInstallationKind {
    @SerialName("official")
    Official,

    @SerialName("custom_self_hosted")
    CustomSelfHosted,
}

/**
 * Immutable release-origin binding persisted in the installation receipt.
 *
 * Ordinary CLI/TUI invocations may connect to other backends, but updates and managed `run`/`enroll`
 * targets must match this binding; `--backend-url` never rebinds an existing installation.
 */
public data class KodexInstallationBinding(
    public val kind: KodexInstallationKind,
    public val releaseOrigin: String,
    public val allowInsecureLoopback: Boolean = false,
) {
    init {
        val endpoint = validateBackendEndpoint(
            rawUrl = releaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
            stripAgentConnectSuffix = true,
        )
        require(endpoint.httpBaseUrl == releaseOrigin) {
            "releaseOrigin must be canonical without trailing slash or connect suffix: $releaseOrigin (expected ${endpoint.httpBaseUrl})"
        }
        when (kind) {
            KodexInstallationKind.Official -> {
                require(releaseOrigin == OfficialKodexBackendOrigin) {
                    "Official installation must bind $OfficialKodexBackendOrigin, got $releaseOrigin"
                }
                require(!allowInsecureLoopback) {
                    "Official installation cannot enable allowInsecureLoopback"
                }
            }
            KodexInstallationKind.CustomSelfHosted -> {
                require(releaseOrigin != OfficialKodexBackendOrigin) {
                    "Custom self-hosted installation must not bind official origin $OfficialKodexBackendOrigin"
                }
            }
        }
    }

    /** Returns `true` iff [rawBackendUrl] normalizes to the same canonical endpoint under this binding's loopback policy. */
    public fun matchesReleaseOrigin(rawBackendUrl: String): Boolean {
        val endpoint = runCatching {
            validateBackendEndpoint(
                rawUrl = rawBackendUrl,
                allowInsecureLoopback = allowInsecureLoopback,
                stripAgentConnectSuffix = true,
            )
        }.getOrNull() ?: return false
        return endpoint.httpBaseUrl == releaseOrigin
    }

    /**
     * Validates an optional manifest `static_base_url`:
     * - Official installations accept only `null` or [OfficialKodexStaticOrigin].
     * - Self-hosted installations accept only `null` or a URL sharing the bound release origin's scheme/host/port.
     */
    public fun validateManifestStaticBaseUrl(staticBaseUrl: String?): Boolean {
        if (staticBaseUrl == null) return true
        val staticEndpoint = runCatching {
            validateBackendEndpoint(
                rawUrl = staticBaseUrl,
                allowInsecureLoopback = allowInsecureLoopback,
                stripAgentConnectSuffix = false,
            )
        }.getOrNull() ?: return false
        return when (kind) {
            KodexInstallationKind.Official -> staticEndpoint.httpBaseUrl == OfficialKodexStaticOrigin
            KodexInstallationKind.CustomSelfHosted -> {
                val boundEndpoint = parseNormalizedBackendEndpoint(
                    rawUrl = releaseOrigin,
                    stripAgentConnectSuffix = false,
                )
                staticEndpoint.origin == boundEndpoint.origin
            }
        }
    }

    public companion object {
        /** Returns the sole official Kodex distribution binding (`https://kodex.stream0.top`). */
        public fun official(): KodexInstallationBinding = KodexInstallationBinding(
            kind = KodexInstallationKind.Official,
            releaseOrigin = OfficialKodexBackendOrigin,
            allowInsecureLoopback = false,
        )

        /** Normalizes [rawReleaseOrigin] and constructs a self-hosted installation binding. */
        public fun customSelfHosted(
            rawReleaseOrigin: String,
            allowInsecureLoopback: Boolean = false,
        ): KodexInstallationBinding {
            val normalized = validateBackendEndpoint(
                rawUrl = rawReleaseOrigin,
                allowInsecureLoopback = allowInsecureLoopback,
                stripAgentConnectSuffix = true,
            ).httpBaseUrl
            return KodexInstallationBinding(
                kind = KodexInstallationKind.CustomSelfHosted,
                releaseOrigin = normalized,
                allowInsecureLoopback = allowInsecureLoopback,
            )
        }
    }
}

/** Deterministic file paths belonging to a single Kodex installation directory. */
public data class KodexInstallationLayout(
    public val installDir: Path,
    public val targetPlatform: String,
) {
    init {
        require(targetPlatform in EnvironmentCliTargetLabels) {
            "Unsupported Kodex target platform: $targetPlatform"
        }
    }

    public val entryFileName: String get() = kodexEntryFileName(targetPlatform)
    public val entryPath: Path get() = Path(installDir, entryFileName)
    public val lockPath: Path get() = Path(installDir, KodexInstallationLockFileName)
    public val receiptPath: Path get() = Path(installDir, KodexInstallationReceiptFileName)

    /** Resolves an owned staging filename inside [installDir]. */
    public fun stagedPath(fileName: String): Path {
        require(isOwnedKodexStagingFileName(fileName)) { "Not an owned staging filename: $fileName" }
        return Path(installDir, fileName)
    }

    /** Resolves an owned backup hardlink filename inside [installDir]. */
    public fun backupPath(fileName: String): Path {
        require(isOwnedKodexBackupFileName(fileName)) { "Not an owned backup filename: $fileName" }
        return Path(installDir, fileName)
    }

    /** Returns a copy pinned to [canonicalInstallDir]. */
    public fun withCanonicalInstallDir(canonicalInstallDir: Path): KodexInstallationLayout =
        copy(installDir = canonicalInstallDir)
}

/** Stable OS identity of the canonical installation directory (`st_dev`+`st_ino` or NTFS volume serial + file ID). */
@Serializable
public data class KodexDirectoryIdentity(
    @SerialName("volume_id") public val volumeId: String,
    @SerialName("directory_id") public val directoryId: String,
) {
    init {
        require(volumeId.isNotBlank()) { "volumeId must not be blank" }
        require(directoryId.isNotBlank()) { "directoryId must not be blank" }
    }
}

/** Stable OS identity of an underlying regular file (`st_dev`+`st_ino` or NTFS volume serial + file ID). */
@Serializable
public data class KodexFileIdentity(
    @SerialName("volume_id") public val volumeId: String,
    @SerialName("file_id") public val fileId: String,
    @SerialName("hard_link_count") public val hardLinkCount: Long? = null,
) {
    init {
        require(volumeId.isNotBlank()) { "volumeId must not be blank" }
        require(fileId.isNotBlank()) { "fileId must not be blank" }
        require(hardLinkCount == null || hardLinkCount >= 0L) {
            "hardLinkCount must be non-negative: $hardLinkCount"
        }
    }

    /** Compares underlying file identity while ignoring transient [hardLinkCount] changes caused by backup hardlinks. */
    public fun sameFileAs(other: KodexFileIdentity): Boolean =
        volumeId == other.volumeId && fileId == other.fileId
}

/** Platform-specific executable image metadata extracted from an on-disk binary for startup-identity correlation. */
@Serializable
public data class KodexFileImageEvidence(
    @SerialName("macho_uuid") public val machOUuid: String? = null,
    @SerialName("windows_release_id") public val windowsReleaseId: String? = null,
)

/** Startup image evidence read directly from the running executable rather than mutable argv or PATH lookups. */
public sealed interface KodexRunningImageEvidence {
    /** Linux `/proc/self/exe` opened directly, hashed, and stat'd. */
    public data class LinuxProcSelfExe(
        public val fileIdentity: KodexFileIdentity,
        public val sha256: String,
        public val size: Long,
        public val liveMountId: Long? = null,
    ) : KodexRunningImageEvidence {
        init {
            require(isValidKodexSha256(sha256)) { "LinuxProcSelfExe.sha256 must be 64 lowercase hex chars" }
            require(size in 1L..MaxKodexInstallationBinaryBytes) {
                "LinuxProcSelfExe.size out of range: $size"
            }
        }
    }

    /** macOS `LC_UUID` extracted from the currently loaded Mach-O executable image. */
    public data class MacosImageUuid(
        public val machOUuid: String,
    ) : KodexRunningImageEvidence {
        init {
            require(machOUuid.isNotBlank()) { "MacosImageUuid.machOUuid must not be blank" }
        }
    }

    /** Windows explicitly embedded unique release identifier compiled into the executable (never PE timestamp). */
    public data class WindowsEmbeddedReleaseId(
        public val releaseId: String,
    ) : KodexRunningImageEvidence {
        init {
            require(releaseId.isNotBlank()) { "WindowsEmbeddedReleaseId.releaseId must not be blank" }
        }
    }

    /** Running image evidence cannot be established on the current host runtime (e.g. JVM or unsupported host). */
    public data class Unavailable(
        public val reason: String,
    ) : KodexRunningImageEvidence
}

/** Running process identity combining compiled release version with startup image [evidence]. */
public data class KodexRunningImageIdentity(
    public val compiledVersion: String,
    public val evidence: KodexRunningImageEvidence,
)

/** Transaction phase persisted in [KodexInstallationReceipt]. */
@Serializable
public enum class KodexTransactionPhase {
    @SerialName("committed")
    Committed,

    @SerialName("fresh_staging")
    FreshStaging,

    @SerialName("replacing")
    Replacing,
}

/** Verified executable artifact recorded in the installation receipt. */
@Serializable
public data class KodexInstalledArtifact(
    public val version: String,
    @SerialName("business_protocol") public val businessProtocol: String,
    public val sha256: String,
    public val size: Long,
    @SerialName("file_identity") public val fileIdentity: KodexFileIdentity,
    @SerialName("image_evidence") public val imageEvidence: KodexFileImageEvidence? = null,
)

/** An installation-owned backup hardlink tracked for rescue retention or deferred cleanup. */
@Serializable
public data class KodexRetainedArtifact(
    @SerialName("file_name") public val fileName: String,
    public val artifact: KodexInstalledArtifact,
)

/** In-flight transaction intent persisted before atomic file replacement for crash reconciliation. */
@Serializable
public data class KodexPendingTransaction(
    @SerialName("transaction_id") public val transactionId: String,
    @SerialName("staged_file_name") public val stagedFileName: String,
    public val target: KodexInstalledArtifact,
    public val previous: KodexInstalledArtifact? = null,
    @SerialName("backup_file_name") public val backupFileName: String? = null,
    @SerialName("started_at_epoch_ms") public val startedAtEpochMs: Long,
)

/**
 * Single authoritative private atomic receipt persisted at `.kodex-install.receipt.json`.
 *
 * Binds directory identity, target platform, release origin, monotonic generation, active artifact,
 * optional in-flight intent, last rescue backup, and retired historical hardlinks awaiting cleanup.
 */
@Serializable
public data class KodexInstallationReceipt(
    @SerialName("schema_version") public val schemaVersion: Int,
    @SerialName("installation_kind") public val installationKind: KodexInstallationKind,
    @SerialName("directory_identity") public val directoryIdentity: KodexDirectoryIdentity,
    @SerialName("entry_file_name") public val entryFileName: String,
    @SerialName("target_platform") public val targetPlatform: String,
    @SerialName("release_origin") public val releaseOrigin: String,
    @SerialName("allow_insecure_loopback") public val allowInsecureLoopback: Boolean,
    public val generation: Long,
    public val phase: KodexTransactionPhase,
    @SerialName("transaction_id") public val transactionId: String,
    public val active: KodexInstalledArtifact? = null,
    public val pending: KodexPendingTransaction? = null,
    @SerialName("last_rescue_backup") public val lastRescueBackup: KodexRetainedArtifact? = null,
    @SerialName("retired_backups") public val retiredBackups: List<KodexRetainedArtifact> = emptyList(),
    @SerialName("updated_at_epoch_ms") public val updatedAtEpochMs: Long,
) {
    /** Reconstructs the validated [KodexInstallationBinding] for this receipt. */
    public fun binding(): KodexInstallationBinding = KodexInstallationBinding(
        kind = installationKind,
        releaseOrigin = releaseOrigin,
        allowInsecureLoopback = allowInsecureLoopback,
    )
}

/** Reasons why an installation path or host cannot host self-updating managed execution. */
public enum class KodexEligibilityRejectionReason {
    UnsupportedPlatform,
    ReadOnlyOrUnwritable,
    TransientIoFailure,
    ElevatedProcess,
    TemporaryOrSharedLocation,
    RemoteOrUnsupportedFilesystem,
    SymlinkOrReparsePoint,
    OwnerOrAclViolation,
    NonRegularEntry,
    PathResolutionFailed,
}

/** Eligibility result of inspecting the installation directory, parent chain, volume, ACLs, and OS capabilities. */
public sealed interface KodexInstallationEligibility {
    /** Existing directory passed all local, ownership, ACL, symlink/reparse, and atomic-replace checks. */
    public data class Ready(
        public val directoryIdentity: KodexDirectoryIdentity,
        public val canonicalInstallDir: Path,
        public val isOfficialDefaultDirectory: Boolean,
        public val linuxVolumeEvidence: KodexLinuxVolumeEvidence? = null,
        public val liveMountId: Long? = null,
        public val liveDeviceId: String? = null,
    ) : KodexInstallationEligibility

    /** Directory does not exist yet, while its existing ancestor chain satisfies every eligibility requirement. */
    public data class Creatable(
        public val canonicalInstallDir: Path,
        public val isOfficialDefaultDirectory: Boolean,
    ) : KodexInstallationEligibility

    /** Ordinary CLI commands and offline diagnostics remain usable, but updates and managed `run`/`enroll` must fail. */
    public data class ReadOnlyOrUnsupported(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexInstallationEligibility
}

/** Host inspection result for an installation directory. */
public data class KodexInstallationInspection(
    public val eligibility: KodexInstallationEligibility,
    public val targetPlatform: String,
    public val osPlatform: OsPlatform,
)

/** Result of opening and inspecting a regular file without following symlinks or reparse points. */
public sealed interface KodexRegularFileInspection {
    public data object Absent : KodexRegularFileInspection

    public data class Regular(
        public val size: Long,
        public val sha256: String?,
        public val fileIdentity: KodexFileIdentity,
        public val isExecutable: Boolean,
        public val ownerVerified: Boolean,
        public val lastModifiedEpochMs: Long? = null,
        public val imageEvidence: KodexFileImageEvidence? = null,
        public val liveMountId: Long? = null,
        public val liveDeviceId: String? = null,
    ) : KodexRegularFileInspection {
        init {
            require(size >= 0L) { "Regular file size must be non-negative: $size" }
            require(sha256 == null || isValidKodexSha256(sha256)) {
                "Regular file sha256 must be null or 64 lowercase hex chars"
            }
        }
    }

    public data class Invalid(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexRegularFileInspection
}

/** Exclusive same-directory staging slot allocated without holding the installation lock. */
public data class KodexStagingSlot(
    public val transactionId: String,
    public val fileName: String,
    public val path: Path,
    public val directoryIdentity: KodexDirectoryIdentity,
    public val baselineGeneration: Long?,
) {
    init {
        require(isValidKodexTransactionId(transactionId)) {
            "KodexStagingSlot.transactionId must be 32 lowercase hex chars"
        }
        require(fileName == kodexStagingFileName(transactionId)) {
            "KodexStagingSlot.fileName must match transactionId"
        }
    }
}

/** Result of lock-free staging slot allocation. */
public sealed interface KodexStagingSlotResult {
    public data class Allocated(public val slot: KodexStagingSlot) : KodexStagingSlotResult

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexStagingSlotResult

    public data class Failed(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexStagingSlotResult
}

/**
 * Caller-supplied candidate passed into fresh install or atomic update.
 *
 * The caller downloads/verifies/writes the decoded binary to [stagedFileName] and refreshes [manifest]
 * outside the installation lock; the transaction service strictly re-verifies every field and file
 * digest inside the installation lock before any mutation.
 */
public data class KodexVerifiedCandidate(
    public val transactionId: String,
    public val stagedFileName: String,
    public val manifest: EnvironmentCliManifest,
    public val target: EnvironmentCliTarget,
    public val sourceReleaseOrigin: String,
    public val allowInsecureLoopback: Boolean = false,
) {
    init {
        require(isValidKodexTransactionId(transactionId)) {
            "KodexVerifiedCandidate.transactionId must be 32 lowercase hex chars"
        }
        require(stagedFileName == kodexStagingFileName(transactionId)) {
            "KodexVerifiedCandidate.stagedFileName must match transactionId"
        }
    }
}

/** Expected identity propagated across an executable handoff (`exec` / Windows child spawn). */
public data class KodexInstallationHandoffExpectation(
    public val expectedVersion: String,
    public val expectedSha256: String,
    public val releaseOrigin: String,
    public val allowInsecureLoopback: Boolean = false,
    public val linuxHandoffDirTuple: KodexLinuxHandoffDirTuple? = null,
) {
    init {
        KodexSemVer.parse(expectedVersion)
        require(isValidKodexSha256(expectedSha256)) {
            "expectedSha256 must be 64 lowercase hex chars"
        }
        validateBackendEndpoint(
            rawUrl = releaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
            stripAgentConnectSuffix = true,
        )
    }
}

/** Structured rejection or failure classification for installation operations. */
public enum class KodexInstallationFailureReason {
    InvalidManifest,
    InvalidCompiledVersion,
    OriginBindingMismatch,
    CustomInstallationForbiddenAtOfficialPath,
    InstallationDirectoryChanged,
    InstallationNotInitialized,
    UnboundEntryRequiresClaimOrReinstall,
    FreshInstallTargetAlreadyExists,
    FreshInstallReceiptAlreadyExists,
    FreshInstallRecoverableArtifactsPresent,
    RunningVersionAheadOfInstalled,
    RunningImageMismatch,
    DowngradeForbidden,
    SameVersionContentMismatch,
    GenerationConflict,
    StagedCandidateVerificationFailed,
    StagingAllocationFailed,
    BackupCreationFailed,
    AtomicReplaceFailed,
    ReceiptWriteFailed,
}

/** Structured reasons requiring independent rescue instead of automatic mutation or deletion. */
public enum class KodexRescueReason {
    CorruptOrInvalidReceipt,
    ReceiptDirectoryIdentityMismatch,
    ReceiptBindingInvalid,
    ReceiptMissingWithBackupArtifacts,
    InvalidEntryFile,
    CommittedEntryMissingOrMismatched,
    UnexpectedEntryDuringFreshStaging,
    UnexpectedEntryDuringReplacing,
    UnexpectedEntryAfterFailedReplace,
    PostReplaceReadBackFailed,
    RollbackReceiptCleanupFailed,
}

/** Structured reasons why an unbound entry cannot be claimed and requires trusted reinstallation. */
public enum class KodexClaimRejectionReason {
    InvalidManifest,
    NotOfficialDefaultPath,
    EntryAbsent,
    BindingConflict,
    UnsettledTransactionOrCorruptReceipt,
    UnsettledArtifactsPresent,
    EntryVersionOrDigestMismatch,
    RunningImageMismatch,
}

/** Structured reasons why a handoff launch must refuse to proceed. */
public enum class KodexHandoffRejectionReason {
    IneligibleInstallation,
    RescueRequired,
    InstallationUnbound,
    BindingMismatch,
    RunningImageMismatch,
    ExpectedVersionOrDigestMismatch,
    DowngradeOrUnexpectedReplacement,
}

/** Read-only classification of the receipt file returned by [KodexInstallationService.inspectStatus]. */
public sealed interface KodexReceiptStatus {
    public data object Absent : KodexReceiptStatus
    public data class Valid(public val receipt: KodexInstallationReceipt) : KodexReceiptStatus
    public data class CorruptOrInvalid(public val detail: String) : KodexReceiptStatus
    public data class UnsupportedSchemaVersion(public val schemaVersion: Int) : KodexReceiptStatus
    public data class VolumeEvidenceUnavailable(public val detail: String, public val transient: Boolean) : KodexReceiptStatus
    public data class VolumeEvidenceMismatch(public val detail: String) : KodexReceiptStatus
}

/** Read-only diagnostic snapshot for a single installation (`launcher status`, `daemon status`, offline checks). */
public data class KodexInstallationStatusSnapshot(
    public val layout: KodexInstallationLayout,
    public val eligibility: KodexInstallationEligibility,
    public val entry: KodexRegularFileInspection,
    public val running: KodexRunningImageIdentity,
    public val receiptStatus: KodexReceiptStatus,
    public val runningMatchesInstalled: Boolean?,
    public val requiresReconciliation: Boolean,
    public val requiresRescue: Boolean,
    public val rescueDetail: String?,
    public val lastRescueBackup: KodexRetainedArtifact?,
    public val retiredBackupCount: Int,
    public val volumeDomain: String? = null,
    public val crossDeviceChangeGuaranteed: Boolean? = null,
)

/** Outcome of explicit Linux local `launcher bind-volume --receipt-sha256 <sha256>` migration from v1 to v2. */
public sealed interface KodexBindVolumeOutcome {
    public data class Bound(public val receipt: KodexInstallationReceipt) : KodexBindVolumeOutcome
    public data class AlreadyBoundV2(public val receipt: KodexInstallationReceipt) : KodexBindVolumeOutcome
    public data class UnsupportedFilesystemOrCapability(public val detail: String) : KodexBindVolumeOutcome
    public data class ReceiptSha256Mismatch(public val detail: String) : KodexBindVolumeOutcome
    public data class Busy(public val detail: String) : KodexBindVolumeOutcome
    public data class Ineligible(public val reason: KodexEligibilityRejectionReason, public val detail: String) : KodexBindVolumeOutcome
    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexBindVolumeOutcome
    public data class Rejected(public val reason: KodexInstallationFailureReason, public val detail: String) : KodexBindVolumeOutcome
    public data class Failed(public val reason: KodexInstallationFailureReason, public val detail: String) : KodexBindVolumeOutcome
}

/** Typed exit classification for supervised `daemon run` without string matching. */
public enum class KodexManagedExitCategory {
    CleanStop,
    PermanentInstallationBlock,
    RetryableStartupFailure,
    GeneralFailure,
}

/** Unified single-lock managed admission result reused by `daemon run` and post-handoff verification. */
public sealed interface KodexManagedAdmissionOutcome {
    public data class Ready(
        public val receipt: KodexInstallationReceipt,
        public val canonicalInstallDir: Path,
        public val entryExecutablePath: Path,
        public val runningMatchesInstalled: Boolean,
        public val installedNewerThanRunning: Boolean,
        public val linuxDirTuple: KodexLinuxHandoffDirTuple? = null,
    ) : KodexManagedAdmissionOutcome

    public data class UnboundOfficial(
        public val canonicalInstallDir: Path,
        public val entryExecutablePath: Path,
        public val linuxDirTuple: KodexLinuxHandoffDirTuple? = null,
    ) : KodexManagedAdmissionOutcome

    public data class PermanentBlock(
        public val reason: String,
        public val detail: String,
    ) : KodexManagedAdmissionOutcome

    public data class Retryable(
        public val reason: String,
        public val detail: String,
    ) : KodexManagedAdmissionOutcome

    public data class Failed(
        public val reason: String,
        public val detail: String,
    ) : KodexManagedAdmissionOutcome
}

/** Result of lock-held two-sided state reconciliation. */
public sealed interface KodexReconcileOutcome {
    public data class Healthy(
        public val receipt: KodexInstallationReceipt,
        public val entry: KodexRegularFileInspection.Regular,
    ) : KodexReconcileOutcome

    public data class RecoveredCommitted(
        public val receipt: KodexInstallationReceipt,
        public val entry: KodexRegularFileInspection.Regular,
    ) : KodexReconcileOutcome

    public data class RecoveredRolledBack(
        public val receipt: KodexInstallationReceipt,
        public val entry: KodexRegularFileInspection.Regular,
    ) : KodexReconcileOutcome

    public data class RecoveredRolledBackToUninstalled(
        public val cleanedStagedFile: Boolean,
    ) : KodexReconcileOutcome

    public data object Uninstalled : KodexReconcileOutcome

    public data class UnboundEntry(
        public val entry: KodexRegularFileInspection.Regular,
    ) : KodexReconcileOutcome

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexReconcileOutcome

    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexReconcileOutcome
}

/** Result of [KodexInstallationService.commitFreshInstall] or [KodexInstallationService.commitUpdate]. */
public sealed interface KodexInstallOutcome {
    /** Entry was atomically installed/replaced, read-back verified, and persisted as `Committed`. */
    public data class Installed(
        public val receipt: KodexInstallationReceipt,
        public val previous: KodexInstalledArtifact?,
    ) : KodexInstallOutcome

    /** Verified installed entry already matches target version and SHA-256; reused without rewriting. */
    public data class AlreadyInstalled(
        public val installed: KodexInstalledArtifact,
        public val receiptGeneration: Long,
    ) : KodexInstallOutcome

    /**
     * Installed entry `B` (including a reconciled old side of `B -> C`) is strictly newer than the
     * running process `A`. Process `A` must hand off to `B` instead of overwriting `B`.
     */
    public data class ConsumeNewerInstalled(
        public val installed: KodexInstalledArtifact,
        public val receiptGeneration: Long,
    ) : KodexInstallOutcome

    /** Atomic replace timed out due to transient file occupation (e.g. Windows sharing violation); old side remains intact. */
    public data class Busy(
        public val detail: String,
        public val active: KodexInstalledArtifact?,
    ) : KodexInstallOutcome

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexInstallOutcome

    public data class Rejected(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexInstallOutcome

    public data class Failed(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexInstallOutcome

    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexInstallOutcome
}

/** Result of attempting to claim an unbound official single-binary entry. */
public sealed interface KodexClaimOutcome {
    public data class Claimed(public val receipt: KodexInstallationReceipt) : KodexClaimOutcome
    public data class AlreadyBound(public val receipt: KodexInstallationReceipt) : KodexClaimOutcome
    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexClaimOutcome
    public data class ReinstallRequired(
        public val reason: KodexClaimRejectionReason,
        public val detail: String,
    ) : KodexClaimOutcome
    public data class Failed(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexClaimOutcome
}

/** Result of startup verification after an update handoff. */
public sealed interface KodexHandoffVerification {
    /** Running image and verified receipt match the exact handoff target version, SHA-256, and binding. */
    public data class ExactMatch(
        public val active: KodexInstalledArtifact,
        public val receipt: KodexInstallationReceipt,
    ) : KodexHandoffVerification

    /** Entry was concurrently upgraded during handoff; running image is a verified strictly newer same-binding release. */
    public data class AcceptedNewerVersion(
        public val active: KodexInstalledArtifact,
        public val expectedVersion: String,
        public val receipt: KodexInstallationReceipt,
    ) : KodexHandoffVerification

    /** Running image matches the expected version, while disk now holds a verified strictly newer same-binding release `C > B`. */
    public data class SupersededByNewerInstalled(
        public val runningVersion: String,
        public val installed: KodexInstalledArtifact,
        public val receipt: KodexInstallationReceipt,
    ) : KodexHandoffVerification

    public data class Rejected(
        public val reason: KodexHandoffRejectionReason,
        public val detail: String,
    ) : KodexHandoffVerification
}

/** Result of installation-scoped maintenance cleanup (`launcher clean`). */
public sealed interface KodexCleanOutcome {
    public data class Cleaned(
        public val removedRetiredBackups: List<String>,
        public val deferredBusyBackups: List<String>,
        public val removedOrphanStagingFiles: List<String>,
        public val skippedStagingFiles: List<String>,
        public val preservedRescueBackup: String?,
    ) : KodexCleanOutcome

    public data object NothingToClean : KodexCleanOutcome

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexCleanOutcome

    public data class Rejected(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexCleanOutcome

    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexCleanOutcome
}
