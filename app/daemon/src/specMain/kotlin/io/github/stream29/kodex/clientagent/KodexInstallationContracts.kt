package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.io.files.Path

/** Thrown when the installation lock is currently busy (transient, retryable before side effects). */
public class KodexInstallationLockBusyException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Result of reading a private installation-owned UTF-8 text file without following symlinks. */
public sealed interface KodexPrivateTextRead {
    public data object Absent : KodexPrivateTextRead
    public data class Content(public val text: String) : KodexPrivateTextRead
    public data class Invalid(
        public val reason: KodexEligibilityRejectionReason,
        public val detail: String,
    ) : KodexPrivateTextRead
    public data class TooLarge(public val maxBytes: Long) : KodexPrivateTextRead
    public data class Failed(public val detail: String) : KodexPrivateTextRead
}

/** Result of creating a same-directory transaction backup hardlink prior to replacement. */
public sealed interface KodexBackupLinkResult {
    public data object Created : KodexBackupLinkResult
    public data class Failed(public val detail: String) : KodexBackupLinkResult
}

/** Result of a single-step same-directory atomic file replacement. */
public sealed interface KodexAtomicReplaceResult {
    public data object Replaced : KodexAtomicReplaceResult
    public data class Busy(public val detail: String) : KodexAtomicReplaceResult
    public data class Failed(public val detail: String) : KodexAtomicReplaceResult
}

/** Result of removing an installation-owned regular file without following symlinks. */
public sealed interface KodexDeleteResult {
    public data object Deleted : KodexDeleteResult
    public data object AlreadyAbsent : KodexDeleteResult
    public data class Busy(public val detail: String) : KodexDeleteResult
    public data class Failed(public val detail: String) : KodexDeleteResult
}

/**
 * Minimal OS/filesystem primitive port required to implement [KodexInstallationService] on
 * POSIX (`posixMain`/`linuxMain`/`macosMain`), Windows (`mingwMain`), and JVM (`jvmMain`).
 *
 * Implementations must perform only local OS/filesystem operations—never network I/O, process
 * spawning, or termination of occupying processes.
 */
public interface KodexInstallationPlatformPort {
    /** Operating system family of the current host. */
    public fun osPlatform(): OsPlatform

    /**
     * Resolves the official default installation directory (`$HOME/.local/bin` on POSIX,
     * `%LOCALAPPDATA%\kodex\bin` on Windows), or `null` when required environment values are absent.
     */
    public fun resolveOfficialDefaultDir(env: (String) -> String?): Path?

    /**
     * Inspects parent chain, local volume/filesystem capabilities (including Windows 10 1809+
     * local NTFS hardlink + `FileRenameInfoEx` support), owner/ACL/mode, privilege elevation,
     * temporary/shared-directory exclusions, and symlink/reparse rules without creating directories.
     */
    public suspend fun inspectInstallation(layout: KodexInstallationLayout): KodexInstallationInspection

    /**
     * Captures startup running-image identity without trusting mutable paths:
     * - Linux: opens `/proc/self/exe` directly, stat's and hashes the open descriptor.
     * - macOS: reads `LC_UUID` from the loaded Mach-O executable image.
     * - Windows: reads the explicitly embedded unique release identifier (never PE timestamp).
     */
    public suspend fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity

    /**
     * Opens [path] without following symlinks or reparse points, checks regular-file type and user
     * ownership/writability, collects identity, size, executable status, mtime, and image evidence,
     * and computes lowercase hex SHA-256 from the same open descriptor/handle when [computeSha256] is `true`.
     */
    public suspend fun inspectRegularFile(
        path: Path,
        computeSha256: Boolean = true,
    ): KodexRegularFileInspection

    /**
     * Creates the installation directory for a [KodexInstallationEligibility.Creatable] layout with
     * owner-private permissions and returns its re-verified [KodexInstallationEligibility].
     */
    public suspend fun ensureInstallDirectory(layout: KodexInstallationLayout): KodexInstallationEligibility

    /**
     * Acquires both intra-process and inter-process exclusive locks on the stable sidecar
     * [lockPath] (creating it if absent, never unlinking it), runs [block], and releases in `finally`.
     *
     * POSIX implementations should pair a process-local mutex per canonical path with `flock`;
     * Windows implementations should pair a process-local mutex with `LockFileEx`.
     */
    public suspend fun <T> withInstallationLock(
        lockPath: Path,
        block: suspend () -> T,
    ): T

    /**
     * Atomically creates a new empty owner-only regular staging file `Path(installDir, fileName)`
     * (`O_CREAT | O_EXCL` on POSIX, `CREATE_NEW` on Windows) for lock-free writing by the caller.
     */
    public suspend fun createExclusiveStagingFile(
        installDir: Path,
        fileName: String,
    ): Path

    /**
     * Ensures [path] is executable by the current user (`0755`/`0700` on POSIX, owner-only write)
     * and flushes file contents to durable storage (`fsync` / `FlushFileBuffers`).
     */
    public suspend fun markExecutableAndSync(path: Path)

    /**
     * Reads UTF-8 text from a private, user-owned, non-symlink regular file up to [maxBytes].
     */
    public suspend fun readPrivateText(
        path: Path,
        maxBytes: Long = MaxKodexInstallationReceiptBytes,
    ): KodexPrivateTextRead

    /**
     * Atomically persists private UTF-8 text (`0600` / user-only ACL) to `Path(dir, targetFileName)`
     * via same-directory temp file, file fsync, atomic rename, and parent directory fsync.
     */
    public suspend fun writePrivateTextAtomically(
        dir: Path,
        targetFileName: String,
        content: String,
    )

    /**
     * Preserves the verified live entry by creating a same-directory hardlink at [backupPath]
     * pointing to [entryPath] (POSIX `link` + dir `fsync`; Windows `CreateHardLinkW`), never
     * moving [entryPath] away first.
     */
    public suspend fun createTransactionBackupHardlink(
        entryPath: Path,
        backupPath: Path,
    ): KodexBackupLinkResult

    /**
     * Atomically replaces [targetPath] with [sourcePath] in one same-directory step:
     * - POSIX: `rename` + parent directory `fsync`.
     * - Windows 10 1809+ NTFS: handle opened with `FILE_SHARE_DELETE` + `FileRenameInfoEx`
     *   (`FILE_RENAME_FLAG_REPLACE_IF_EXISTS | FILE_RENAME_FLAG_POSIX_SEMANTICS`), retrying
     *   transient sharing violations within [sharingRetryBudgetMs].
     *
     * Must never move [targetPath] away first, write in place, or terminate occupying processes.
     */
    public suspend fun atomicReplaceFile(
        sourcePath: Path,
        targetPath: Path,
        sharingRetryBudgetMs: Long,
    ): KodexAtomicReplaceResult

    /**
     * Deletes an installation-owned regular file without following symlinks. Must return
     * [KodexDeleteResult.Busy] when a Windows hardlink/file is currently occupied so it can be
     * retained in `retired_backups` for deferred cleanup.
     */
    public suspend fun deleteOwnedFile(path: Path): KodexDeleteResult

    /** Lists direct child entry names inside [dir] (non-recursive, excluding `.` and `..`). */
    public suspend fun listDirectoryNames(dir: Path): List<String>

    /** Inspects a regular file inside a verified installation directory without crossing mounts or following symlinks. */
    public suspend fun inspectRegularFileInDirectory(
        installDir: Path,
        fileName: String,
        expectedDirIdentity: KodexDirectoryIdentity? = null,
        expectedMountId: Long? = null,
        computeSha256: Boolean = true,
    ): KodexRegularFileInspection = inspectRegularFile(Path(installDir, fileName), computeSha256)

    /** Acquires a non-blocking/exclusive per-slot lock across lock-free download when supported (Linux). */
    public suspend fun holdStagingSlotLock(slot: KodexStagingSlot): AutoCloseable? = null

    /** Sweeps an unreferenced staging file, returning [KodexDeleteResult.Busy] without blocking if a slot lock is held. */
    public suspend fun trySweepUnreferencedStagingFile(
        installDir: Path,
        fileName: String,
    ): KodexDeleteResult = deleteOwnedFile(Path(installDir, fileName))

    /** Executes verified Linux same-PID `fexecve` from a dirfd-relative read-only ELF fd; never retries by path. */
    public fun executeLinuxFdHandoff(
        installDir: Path,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ): Nothing = throw UnsupportedOperationException("Linux fd handoff is unavailable on this platform.")
}

/**
 * Single authoritative installation transaction service consumed by `app-cli`, `app-daemon`,
 * and the future single-binary install mode.
 *
 * Guarantees:
 * - Single shared installation lock and private atomic receipt per installation directory.
 * - Never holds the installation lock while waiting for network I/O, drain, or external processes.
 * - Re-verifies eligibility, manifest v2, origin binding, running-image identity, entry state, and
 *   same-directory staged binary digest inside the lock before any mutation.
 * - Enforces strict numeric `X.Y.Z` monotonic upgrades, `A -> B -> C` consumption ordering,
 *   two-sided crash reconciliation, rescue backup retention, and installation-scoped cleanup.
 */
public interface KodexInstallationService {
    /**
     * Resolves an explicit installation directory or the host's official default directory into a
     * [KodexInstallationLayout], or `null` if the default directory cannot be determined.
     */
    public fun resolveLayout(
        explicitInstallDir: Path?,
        targetPlatform: String,
        env: (String) -> String?,
    ): KodexInstallationLayout?

    /**
     * Returns a side-effect-free diagnostic snapshot for `launcher status`, `daemon status`,
     * and offline checks without creating directories, acquiring locks, or inferring running
     * version from the entry or lock file.
     */
    public suspend fun inspectStatus(
        layout: KodexInstallationLayout,
        compiledVersion: String,
    ): KodexInstallationStatusSnapshot

    /**
     * Allocates an exclusive same-directory staging slot outside the installation lock so callers
     * can stream, verify, and flush the decoded binary before re-fetching the manifest and calling
     * [commitFreshInstall] or [commitUpdate].
     */
    public suspend fun prepareStagingSlot(
        layout: KodexInstallationLayout,
        allowCreateDirectory: Boolean = false,
    ): KodexStagingSlotResult

    /** Releases an uncommitted lock-free staging slot after a failed or cancelled download/verification. */
    public suspend fun releaseStagingSlot(slot: KodexStagingSlot): KodexDeleteResult

    /**
     * Acquires the short installation lock, inspects both sides of any interrupted transaction per
     * receipt, finalizes or rolls back deterministically, sweeps deletable retired backups, or
     * stops and reports [KodexReconcileOutcome.RescueRequired].
     */
    public suspend fun reconcile(layout: KodexInstallationLayout): KodexReconcileOutcome

    /**
     * Claims an unbound single executable at the official default path if and only if no receipt
     * or unsettled artifacts exist and both the on-disk entry and running image match the current
     * official manifest v2 version and SHA-256.
     */
    public suspend fun claimOfficialUnboundEntry(
        layout: KodexInstallationLayout,
        manifest: EnvironmentCliManifest,
        target: EnvironmentCliTarget,
        compiledVersion: String,
    ): KodexClaimOutcome

    /**
     * Commits a first-time installation after verifying inside the lock that the entry, receipt,
     * and any recoverable/backup artifacts are all absent and the same-directory staged binary
     * matches the validated manifest v2 target (and running image when [requireRunningMatchesCandidate] is `true`).
     */
    public suspend fun commitFreshInstall(
        layout: KodexInstallationLayout,
        binding: KodexInstallationBinding,
        candidate: KodexVerifiedCandidate,
        compiledVersion: String,
        requireRunningMatchesCandidate: Boolean = true,
        sharingRetryBudgetMs: Long = DefaultWindowsSharingRetryBudgetMs,
    ): KodexInstallOutcome

    /**
     * Commits a single-step atomic upgrade of an already-bound installation after lock-held
     * reconciliation, binding verification, `A -> B -> C` guard, strict `X.Y.Z` monotonic check,
     * staged binary re-verification, backup hardlink preservation, atomic replacement, and
     * post-replace read-back verification.
     */
    public suspend fun commitUpdate(
        layout: KodexInstallationLayout,
        candidate: KodexVerifiedCandidate,
        compiledVersion: String,
        expectedGeneration: Long? = null,
        sharingRetryBudgetMs: Long = DefaultWindowsSharingRetryBudgetMs,
    ): KodexInstallOutcome

    /**
     * Verifies startup identity after an update handoff against the expected version, SHA-256,
     * release-origin binding, verified receipt, and running startup image evidence.
     */
    public suspend fun verifyHandoffLaunch(
        layout: KodexInstallationLayout,
        expectation: KodexInstallationHandoffExpectation,
        compiledVersion: String,
    ): KodexHandoffVerification

    /**
     * Performs installation-scoped local cleanup (`launcher clean`): reconciles first, refuses if
     * rescue is required, preserves the live entry, last rescue backup, receipt, and lock, deletes
     * only confirmed retired backups and aged unreferenced staging files, and never touches legacy
     * user caches outside the installation directory.
     */
    public suspend fun clean(
        layout: KodexInstallationLayout,
        orphanStagingMinAgeMillis: Long = DefaultOrphanStagingMinAgeMillis,
    ): KodexCleanOutcome

    /** Single-lock unified managed admission & handoff verification reused by `daemon run` without lockless reread. */
    public suspend fun admitManagedLaunch(
        layout: KodexInstallationLayout,
        compiledVersion: String,
        expectation: KodexInstallationHandoffExpectation? = null,
    ): KodexManagedAdmissionOutcome

    /** Explicitly migrates a healthy Linux v1 receipt to schema 2 (`linux-ext4:<uuid>`) after exact byte-digest verification. */
    public suspend fun bindVolume(
        layout: KodexInstallationLayout,
        expectedReceiptSha256: String,
        compiledVersion: String,
    ): KodexBindVolumeOutcome
}

/** Creates the common transaction engine backed by a host-specific [platform] primitive port. */
public expect fun createKodexInstallationService(
    platform: KodexInstallationPlatformPort,
    nowEpochMillis: (() -> Long)? = null,
    randomTransactionId: (() -> String)? = null,
): KodexInstallationService

/** Serializes [receipt] to canonical JSON with defaults and explicit nulls preserved. */
public expect fun encodeKodexInstallationReceipt(receipt: KodexInstallationReceipt): String

/** Strictly decodes [json] into a [KodexInstallationReceipt], rejecting unknown fields or malformed JSON. */
public expect fun decodeKodexInstallationReceipt(json: String): KodexInstallationReceipt?
