package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.ktor.client.HttpClient
import kotlinx.io.files.Path

/** Default manifest fetch timeout in milliseconds (§1: 5s). */
public const val DefaultKodexManifestTimeoutMillis: Long = 5_000L

/** Default OSS static object timeout in milliseconds (§1: 30s within 90s download budget). */
public const val DefaultKodexStaticDownloadTimeoutMillis: Long = 30_000L

/** Default total download budget in milliseconds (§1: 90s). */
public const val DefaultKodexDownloadBudgetMillis: Long = 90_000L

/** Default enclosing update phase budget in milliseconds (§1: 120s). */
public const val DefaultKodexUpdateBudgetMillis: Long = 120_000L

/** Default TCP/TLS connect timeout in milliseconds (§1: 5s). */
public const val DefaultKodexConnectTimeoutMillis: Long = 5_000L

/** Unified timeout budgets for single-binary manifest checks, downloads, and updates. */
public data class KodexManagedDistributionBudgets(
    public val manifestTimeoutMillis: Long = DefaultKodexManifestTimeoutMillis,
    public val staticDownloadTimeoutMillis: Long = DefaultKodexStaticDownloadTimeoutMillis,
    public val totalDownloadBudgetMillis: Long = DefaultKodexDownloadBudgetMillis,
    public val totalUpdateBudgetMillis: Long = DefaultKodexUpdateBudgetMillis,
    public val connectTimeoutMillis: Long = DefaultKodexConnectTimeoutMillis,
) {
    init {
        require(manifestTimeoutMillis > 0L) { "manifestTimeoutMillis must be positive." }
        require(staticDownloadTimeoutMillis > 0L) { "staticDownloadTimeoutMillis must be positive." }
        require(totalDownloadBudgetMillis > 0L) { "totalDownloadBudgetMillis must be positive." }
        require(totalUpdateBudgetMillis > 0L) { "totalUpdateBudgetMillis must be positive." }
        require(connectTimeoutMillis > 0L) { "connectTimeoutMillis must be positive." }
        require(staticDownloadTimeoutMillis <= totalDownloadBudgetMillis) {
            "staticDownloadTimeoutMillis must not exceed totalDownloadBudgetMillis."
        }
        require(totalDownloadBudgetMillis <= totalUpdateBudgetMillis) {
            "totalDownloadBudgetMillis must not exceed totalUpdateBudgetMillis."
        }
    }
}

/** Transport used to retrieve a verified single-binary payload. */
public enum class KodexManagedDownloadTransport {
    StaticOss,
    BackendOrigin,
}

/** Failure categories reported by credential-free, redirect-disabled distribution downloads. */
public enum class KodexManagedDownloadFailureKind {
    TimedOut,
    RedirectForbidden,
    HttpError,
    InvalidResponse,
    WireSizeExceeded,
    DecodedSizeExceeded,
    CorruptStream,
    SizeMismatch,
    Sha256Mismatch,
    InvalidExecutableHeader,
    TransportError,
    LocalStorageError,
}

/** Structured diagnostic for a failed distribution download attempt. */
public data class KodexManagedAttemptFailure(
    public val transport: KodexManagedDownloadTransport,
    public val kind: KodexManagedDownloadFailureKind,
    public val reason: String,
    public val httpStatus: Int? = null,
    public val retryAfterSeconds: Long? = null,
)

/** Result of fetching and strictly validating `/downloads/cli/manifest.json` from a bound origin. */
public sealed interface KodexManagedManifestCheckResult {
    public data class Available(
        public val manifest: EnvironmentCliManifest,
        public val etag: String?,
    ) : KodexManagedManifestCheckResult

    public data class NotModified(public val etag: String?) : KodexManagedManifestCheckResult
    public data object NotFound : KodexManagedManifestCheckResult
    public data class RedirectForbidden(public val statusCode: Int) : KodexManagedManifestCheckResult

    public data class HttpError(
        public val statusCode: Int,
        public val retryAfterSeconds: Long?,
        public val retryable: Boolean,
    ) : KodexManagedManifestCheckResult

    public data object TooLarge : KodexManagedManifestCheckResult
    public data class InvalidManifest(public val reason: String) : KodexManagedManifestCheckResult
    public data object TimedOut : KodexManagedManifestCheckResult
    public data class TransportError(public val reason: String) : KodexManagedManifestCheckResult
}

/** Input for one end-to-end bound installation update (download -> stage -> re-verify -> atomic commit). */
public data class KodexManagedUpdateRequest(
    public val layout: KodexInstallationLayout,
    public val compiledVersion: String,
    public val expectedBinding: KodexInstallationBinding? = null,
    public val allowClaimOfficialUnbound: Boolean = false,
    public val ifNoneMatch: String? = null,
    public val bypassCache: Boolean = false,
    public val sharingRetryBudgetMs: Long = DefaultWindowsSharingRetryBudgetMs,
)

/** Outcome of [KodexManagedDistributionService.updateBoundInstallation]. */
public sealed interface KodexManagedUpdateOutcome {
    /** New version was downloaded, verified, re-verified under lock, atomically replaced, and read back. */
    public data class Updated(
        public val receipt: KodexInstallationReceipt,
        public val previous: KodexInstalledArtifact,
        public val transport: KodexManagedDownloadTransport,
        public val etag: String?,
        public val staticAttemptFailure: KodexManagedAttemptFailure? = null,
    ) : KodexManagedUpdateOutcome

    /** Installed verified entry already matches the latest bound manifest (or manifest returned 304). */
    public data class AlreadyUpToDate(
        public val installed: KodexInstalledArtifact,
        public val receiptGeneration: Long,
        public val etag: String?,
        public val claimedOfficialUnbound: Boolean = false,
    ) : KodexManagedUpdateOutcome

    /** Installed entry `B` is already newer than running `A`; caller must hand off to `B` without overwriting it. */
    public data class ConsumeNewerInstalled(
        public val installed: KodexInstalledArtifact,
        public val receiptGeneration: Long,
    ) : KodexManagedUpdateOutcome

    public data class ManifestUnavailable(
        public val result: KodexManagedManifestCheckResult,
    ) : KodexManagedUpdateOutcome

    public data class ManifestChangedDuringDownload(
        public val initialVersion: String,
        public val refreshedVersion: String,
    ) : KodexManagedUpdateOutcome

    public data class DownloadFailed(
        public val failure: KodexManagedAttemptFailure,
        public val staticAttemptFailure: KodexManagedAttemptFailure? = null,
    ) : KodexManagedUpdateOutcome

    public data class Busy(
        public val detail: String,
        public val active: KodexInstalledArtifact?,
    ) : KodexManagedUpdateOutcome

    public data class ClaimReinstallRequired(
        public val reason: KodexClaimRejectionReason,
        public val detail: String,
    ) : KodexManagedUpdateOutcome

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexManagedUpdateOutcome

    public data class Rejected(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexManagedUpdateOutcome

    public data class Failed(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexManagedUpdateOutcome

    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexManagedUpdateOutcome
}

/** Commit disposition for private temporary install-only mode (`#11315:513`). */
public enum class KodexManagedInstallOnlyDisposition {
    Installed,
    AlreadyInstalledVerified,
}

/**
 * Supplies a readable stream of the currently executing binary for temporary install-only self-copy
 * (`#11315:513`). Implementations must read the running image without following mutable aliases.
 */
public fun interface KodexSelfExecutableOpener {
    public suspend fun openSelfExecutable(): CoroutineRawSource?
}

/**
 * Request for private temporary install-only self-installation (`#11315:513`).
 *
 * Preserves exact raw binding fields, re-verifies against the bound release origin's manifest v2
 * outside the lock, commits a verified self-copy through the single installation transaction, and
 * attests lock-held reread of both the official entry and persisted receipt before returning success.
 */
public data class KodexManagedInstallOnlyRequest(
    public val installDirectory: String,
    public val releaseOrigin: String,
    public val applicationVersion: String,
    public val binarySha256: String,
    public val allowInsecureLoopback: Boolean,
    public val compiledVersion: String,
    public val targetPlatform: String? = null,
    public val sharingRetryBudgetMs: Long = DefaultWindowsSharingRetryBudgetMs,
    public val selfExecutableOpener: KodexSelfExecutableOpener? = null,
)

/** Lock-held post-commit attestation returned by [KodexManagedDistributionService.commitInstallOnly]. */
public data class KodexManagedInstallOnlyAttestation(
    public val disposition: KodexManagedInstallOnlyDisposition,
    public val installDirectory: String,
    public val releaseOrigin: String,
    public val applicationVersion: String,
    public val binarySha256: String,
    public val allowInsecureLoopback: Boolean,
    public val receipt: KodexInstallationReceipt,
    public val lockHeldAtVerification: Boolean,
    public val officialEntryRereadVerified: Boolean,
    public val receiptRereadVerified: Boolean,
)

/** Outcome of [KodexManagedDistributionService.commitInstallOnly]. */
public sealed interface KodexManagedInstallOnlyOutcome {
    public data class Verified(
        public val attestation: KodexManagedInstallOnlyAttestation,
    ) : KodexManagedInstallOnlyOutcome

    public data class ManifestUnavailable(
        public val result: KodexManagedManifestCheckResult,
    ) : KodexManagedInstallOnlyOutcome

    public data class SelfOriginMismatch(public val detail: String) : KodexManagedInstallOnlyOutcome

    public data class SelfExecutableSourceUnavailable(
        public val detail: String,
    ) : KodexManagedInstallOnlyOutcome

    public data class Busy(public val detail: String) : KodexManagedInstallOnlyOutcome

    public data class Ineligible(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexManagedInstallOnlyOutcome

    public data class Rejected(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexManagedInstallOnlyOutcome

    public data class Failed(
        public val reason: KodexInstallationFailureReason,
        public val detail: String,
    ) : KodexManagedInstallOnlyOutcome

    public data class RescueRequired(
        public val reason: KodexRescueReason,
        public val detail: String,
        public val receipt: KodexInstallationReceipt?,
    ) : KodexManagedInstallOnlyOutcome
}

/**
 * Unified application-layer distribution and installation service consumed by CLI and Daemon.
 *
 * Orchestrates credential-free manifest checks and bounded streaming downloads outside the
 * installation lock while delegating all locking, reconciliation, receipt persistence, and
 * atomic replacement exclusively to the single [KodexInstallationService] transaction engine.
 */
public interface KodexManagedDistributionService {
    /** Returns the current host's manifest v2 target label, or `null` if unsupported. */
    public fun currentTargetPlatform(): String?

    /** Resolves an explicit or official default installation layout using host environment when [env] is null. */
    public fun resolveLayout(
        explicitInstallDir: Path? = null,
        targetPlatform: String? = null,
        env: ((String) -> String?)? = null,
    ): KodexInstallationLayout?

    /** Read-only status snapshot for `launcher status`, `daemon status`, and offline diagnostics. */
    public suspend fun inspectStatus(
        layout: KodexInstallationLayout,
        compiledVersion: String,
    ): KodexInstallationStatusSnapshot

    /** Acquires the short installation lock and reconciles any interrupted transaction. */
    public suspend fun reconcile(layout: KodexInstallationLayout): KodexReconcileOutcome

    /** Verifies post-handoff startup identity against the expected version, SHA-256, and binding. */
    public suspend fun verifyHandoffLaunch(
        layout: KodexInstallationLayout,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): KodexHandoffVerification

    /** Performs installation-scoped cleanup (`launcher clean`) while preserving the entry and last rescue backup. */
    public suspend fun clean(
        layout: KodexInstallationLayout,
        orphanStagingMinAgeMillis: Long = DefaultOrphanStagingMinAgeMillis,
    ): KodexCleanOutcome

    /** Fetches and strictly validates `/downloads/cli/manifest.json` from [binding] without holding any lock. */
    public suspend fun checkManifest(
        binding: KodexInstallationBinding,
        ifNoneMatch: String? = null,
        bypassCache: Boolean = false,
    ): KodexManagedManifestCheckResult

    /**
     * Executes the lock-free download -> exclusive staging -> streaming verification -> manifest
     * re-verification -> short-lock atomic commit pipeline against the installation's bound origin.
     */
    public suspend fun updateBoundInstallation(
        request: KodexManagedUpdateRequest,
    ): KodexManagedUpdateOutcome

    /**
     * Executes private temporary install-only mode (`#11315:513`): re-verifies the running binary
     * against the bound release origin's manifest v2, confirms an already-installed identical
     * target or commits a verified self-copy on a clean directory, and attests lock-held reread of
     * both the official entry and persisted receipt before returning [KodexManagedInstallOnlyOutcome.Verified].
     */
    public suspend fun commitInstallOnly(
        request: KodexManagedInstallOnlyRequest,
    ): KodexManagedInstallOnlyOutcome

    /** Single-lock unified managed admission reused by `daemon run` and post-handoff verification. */
    public suspend fun admitManagedLaunch(
        layout: KodexInstallationLayout,
        compiledVersion: String,
        expectation: KodexInstallationHandoffExpectation? = null,
    ): KodexManagedAdmissionOutcome

    /** Explicitly migrates a healthy Linux v1 receipt to schema 2 (`linux-ext4:<uuid>`). */
    public suspend fun bindVolume(
        layout: KodexInstallationLayout,
        expectedReceiptSha256: String,
        compiledVersion: String,
    ): KodexBindVolumeOutcome
}

/** Creates a [KodexInstallationService] backed by the host platform's single [KodexInstallationPlatformPort]. */
public expect fun defaultKodexInstallationService(): KodexInstallationService

/**
 * Creates a [KodexManagedDistributionService] joining the single installation transaction engine
 * with credential-free distribution fetching. When [platform] is `null`, uses the host's
 * platform port; when [httpClient] is `null`, each network phase uses a fresh credential-free,
 * redirect-disabled platform client closed immediately after use.
 */
public expect fun createKodexManagedDistributionService(
    platform: KodexInstallationPlatformPort? = null,
    budgets: KodexManagedDistributionBudgets = KodexManagedDistributionBudgets(),
    httpClient: HttpClient? = null,
    nowEpochMillis: (() -> Long)? = null,
    randomTransactionId: (() -> String)? = null,
): KodexManagedDistributionService
