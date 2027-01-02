package io.github.stream29.kodex.auth

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies every ancestor directory of [directory] (including [directory] itself) exists, is a
 * directory, and is NOT a symbolic link (`LinkOption.NOFOLLOW_LINKS`).
 */
public fun verifyPresealNoSymlinkDirectoryChain(directory: Path): Boolean {
    val root = directory.root ?: return false
    var current = root
    val count = directory.nameCount
    for (index in 0 until count) {
        current = current.resolve(directory.getName(index))
        val attrs = try {
            Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return false
        }
        if (attrs.isSymbolicLink || !attrs.isDirectory) {
            return false
        }
    }
    return true
}

/** Opens [directory] with `NOFOLLOW_LINKS` and forces directory-entry durability via `fsync`. */
public fun fsyncPresealDirectoryNoFollow(directory: Path) {
    FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { dirChannel ->
        dirChannel.force(true)
    }
}

/**
 * Tracks atomic consumption and parent-directory `fsync` durability of a one-time pre-seal
 * bootstrap anchor (`P1-1`), including cross-process cold-start recovery.
 *
 * Explicitly distinguishes an anchor whose deletion durability has been proven on this process's
 * cold start from a newly started process that sees `NoSuchFileException` after a prior crash
 * between `Files.delete(anchorPath)` and `fsync(parent)`:
 * - On the first absence observation for a configured [anchorPath] after process start
 *   (`coldStartSyncedDir != parent`), verifies the parent directory chain is symlink-free,
 *   executes `syncDirectory(parent)`, and re-verifies `DiskState.Absent` before certifying absence.
 * - Once a deletion occurs, [pendingFsyncDirectory] stays populated (and `coldStartSyncedDir` is
 *   cleared) until `syncDirectory(parent)` succeeds and re-verifies `DiskState.Absent`.
 */
public class PresealBootstrapAnchorTracker(
    private val syncDirectory: (Path) -> Unit = ::fsyncPresealDirectoryNoFollow,
    private val onError: (Throwable) -> Unit = {},
) {
    private enum class DiskState {
        Absent,
        PresentRegular,
        UnsafeOrError,
    }

    private val anchorDirFsyncPending = AtomicReference<Path?>(null)
    private val coldStartSyncedDir = AtomicReference<Path?>(null)

    /** Non-null when an anchor was unlinked but its parent directory `fsync` has not yet succeeded. */
    public val pendingFsyncDirectory: Path?
        get() = anchorDirFsyncPending.get()

    /**
     * Returns `true` ONLY when no parent-directory `fsync` is pending, [anchorPath] is confirmed
     * absent on disk under a symlink-free parent directory chain, AND this process has proven
     * parent-directory durability via `syncDirectory(parent)` on cold start (`P1-1`).
     */
    public fun ensureNoAnchorPresent(anchorPath: Path?): Boolean {
        if (anchorDirFsyncPending.get() != null) return false
        if (anchorPath == null) return true
        if (inspectDiskState(anchorPath) != DiskState.Absent) return false
        val parent = anchorPath.parent ?: return false
        if (coldStartSyncedDir.get() == parent) return true
        return completeColdStartAbsenceProof(anchorPath, parent)
    }

    public fun isAnchorPresentOrPendingFsync(anchorPath: Path?): Boolean =
        !ensureNoAnchorPresent(anchorPath)

    /**
     * Atomically unlinks a regular non-symlink [anchorPath] and `fsync`s its parent directory.
     * Records [pendingFsyncDirectory] and clears cold-start sync proof immediately after
     * `Files.delete` succeeds so a failing `fsync` leaves the durability obligation active.
     */
    public fun consumeAtomically(anchorPath: Path): Boolean {
        val parent = anchorPath.parent ?: return false
        if (!verifyPresealNoSymlinkDirectoryChain(parent)) return false
        return try {
            val attrs = Files.readAttributes(anchorPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isSymbolicLink || !attrs.isRegularFile) return false
            Files.delete(anchorPath)
            coldStartSyncedDir.set(null)
            anchorDirFsyncPending.set(parent)
            completePendingDirFsync(anchorPath, parent)
        } catch (failure: Exception) {
            onError(failure)
            false
        }
    }

    /**
     * Ensures [anchorPath] is durably consumed:
     * - If a prior deletion failed during parent-directory `fsync`, re-checks disk state (re-deleting
     *   if the file reappeared) and retries `fsync` on the recorded parent directory; clears
     *   [pendingFsyncDirectory] ONLY after `fsync` succeeds and absence is verified.
     * - If absent on disk after cold start, proves parent-directory durability via `syncDirectory`
     *   and re-checks absence before returning `true`.
     * - If present as a regular file, unlinks and `fsync`s atomically.
     */
    public fun ensureConsumed(anchorPath: Path?): Boolean {
        val pendingDir = anchorDirFsyncPending.get()
        if (pendingDir != null) {
            if (anchorPath == null) return false
            return when (inspectDiskState(anchorPath)) {
                DiskState.Absent -> completePendingDirFsync(anchorPath, pendingDir)
                DiskState.PresentRegular -> consumeAtomically(anchorPath)
                DiskState.UnsafeOrError -> false
            }
        }
        if (anchorPath == null) return true
        return when (inspectDiskState(anchorPath)) {
            DiskState.Absent -> ensureNoAnchorPresent(anchorPath)
            DiskState.PresentRegular -> consumeAtomically(anchorPath) && ensureNoAnchorPresent(anchorPath)
            DiskState.UnsafeOrError -> false
        }
    }

    private fun completeColdStartAbsenceProof(anchorPath: Path, parent: Path): Boolean {
        if (!verifyPresealNoSymlinkDirectoryChain(parent)) return false
        return try {
            syncDirectory(parent)
            if (inspectDiskState(anchorPath) != DiskState.Absent) {
                false
            } else {
                coldStartSyncedDir.set(parent)
                true
            }
        } catch (failure: Exception) {
            onError(failure)
            false
        }
    }

    private fun completePendingDirFsync(anchorPath: Path, parent: Path): Boolean {
        if (!verifyPresealNoSymlinkDirectoryChain(parent)) return false
        return try {
            syncDirectory(parent)
            if (inspectDiskState(anchorPath) != DiskState.Absent) {
                false
            } else {
                anchorDirFsyncPending.compareAndSet(parent, null)
                val cleared = anchorDirFsyncPending.get() == null
                if (cleared) {
                    coldStartSyncedDir.set(parent)
                }
                cleared
            }
        } catch (failure: Exception) {
            onError(failure)
            false
        }
    }

    private fun inspectDiskState(anchorPath: Path): DiskState {
        val parent = anchorPath.parent ?: return DiskState.UnsafeOrError
        if (!verifyPresealNoSymlinkDirectoryChain(parent)) return DiskState.UnsafeOrError
        return try {
            val attrs = Files.readAttributes(anchorPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isSymbolicLink || !attrs.isRegularFile) {
                DiskState.UnsafeOrError
            } else {
                DiskState.PresentRegular
            }
        } catch (_: NoSuchFileException) {
            DiskState.Absent
        } catch (_: Exception) {
            DiskState.UnsafeOrError
        }
    }
}

/** Single atomic lifecycle phase for pre-seal business admission (`P1-5 D1/D2`). */
public enum class PresealAdmissionPhase {
    Open,
    PresealPending,
    /**
     * Fail-closed state entered when commit-window drain timed out AND distributed handshake lock
     * fencing/abort was NOT confirmed for every reserved publisher (`P1-5 D2`).
     * - [PresealCommitWindowCoordinator.isAdmissionClosed] is `true` (blocks all new business and
     *   new commit windows).
     * - [PresealCommitWindowCoordinator.isSealedFlag] is `false` (never claims finalized `Sealed`
     *   while an unconfirmed active token could still reach Redis).
     */
    FailClosedPendingFence,
    Sealed,
}

/** Result of a production pre-seal close transition verified against unconfirmed handshake fences (`P1-5 D2`). */
public enum class SealTransitionOutcome {
    /** All commit windows drained to zero AND zero unconfirmed handshake fences remain -> phase is `Sealed`. */
    Sealed,
    /** Commit-window drain timed out OR unconfirmed handshake fences remain -> phase is `FailClosedPendingFence`. */
    FailClosedPendingFence,
}

/**
 * Coordinates unified pre-seal admission withdrawal via a single atomic [PresealAdmissionPhase]
 * (`Open -> PresealPending -> Sealed`) with bounded active handshake commit windows (`P1-5 D`).
 *
 * Storing the phase in a single `@Volatile` reference eliminates any lock-free transition window
 * between `PresealPending` and `Sealed`: every reader (`isAdmissionClosed`, `canEnterInFlightFast`,
 * `CloudAdmission.read()`) observes a single atomic state value and can never see a transient
 * false-open read during finalization.
 */
public class PresealCommitWindowCoordinator(
    private val lock: Any,
    initialSealed: Boolean,
    private val commitWindowDrainTimeoutMillis: Long = DefaultCommitWindowDrainTimeoutMillis,
) {
    init {
        require(commitWindowDrainTimeoutMillis > 0L) {
            "commitWindowDrainTimeoutMillis must be positive: $commitWindowDrainTimeoutMillis"
        }
    }

    @Volatile
    private var phase: PresealAdmissionPhase =
        if (initialSealed) PresealAdmissionPhase.Sealed else PresealAdmissionPhase.Open

    @Volatile
    private var closed: Boolean = false

    private var activeCommitWindows: Int = 0
    private var commitWindowZeroLatch: CountDownLatch? = null

    /** Single atomic read of the current admission phase. */
    public val currentPhase: PresealAdmissionPhase
        get() = phase

    /** Finalized sealed state (true only after commit-window drain completes or fail-closed finalizes). */
    public val isSealedFlag: Boolean
        get() = phase == PresealAdmissionPhase.Sealed

    /** True while pre-seal is waiting for already-entered commit windows to exit before finalizing [isSealedFlag]. */
    public val isPresealPending: Boolean
        get() = phase == PresealAdmissionPhase.PresealPending

    /**
     * True when commit-window drain timed out without confirming every distributed handshake lock
     * fence (`P1-5 D2`): admission is 100% closed (`isAdmissionClosed == true`), yet finalized
     * [isSealedFlag] remains `false` until all fences confirm and active commit windows reach zero.
     */
    public val isFailClosedPendingFence: Boolean
        get() = phase == PresealAdmissionPhase.FailClosedPendingFence

    /** Single atomic read of unified business admission withdrawal (`phase != Open`). */
    public val isAdmissionClosed: Boolean
        get() = phase != PresealAdmissionPhase.Open

    public val isClosedLocked: Boolean
        get() = closed

    public val activeCommitWindowsLocked: Int
        get() = activeCommitWindows

    /** Fast-path non-locking admission check used before acquiring [lock] in `tryEnter`. */
    public fun canEnterInFlightFast(): Boolean = phase == PresealAdmissionPhase.Open && !closed

    /** Authoritative admission check under [lock] for `tryEnter`. */
    public fun canEnterInFlightLocked(): Boolean = phase == PresealAdmissionPhase.Open && !closed

    /** Authoritative unified admission gate (`phase != Open`) under [lock]. */
    public fun <T> withAdmissionGate(block: (sealed: Boolean) -> T): T = synchronized(lock) {
        block(phase != PresealAdmissionPhase.Open)
    }

    /** Finalized [isSealedFlag] lock (`phase == Sealed`). */
    public fun <T> withSealedStateLock(block: (sealed: Boolean) -> T): T = synchronized(lock) {
        block(phase == PresealAdmissionPhase.Sealed)
    }

    /** Enters a bounded commit window only when `phase == Open` and not closed. */
    public fun tryEnterCommitWindow(): Boolean = synchronized(lock) {
        if (phase != PresealAdmissionPhase.Open || closed) return@synchronized false
        activeCommitWindows++
        true
    }

    /** Releases a previously entered commit window and wakes any waiting pre-seal transition. */
    public fun exitCommitWindow() {
        val latchToRelease = synchronized(lock) {
            if (activeCommitWindows > 0) {
                activeCommitWindows--
            }
            if (activeCommitWindows == 0) {
                commitWindowZeroLatch.also { commitWindowZeroLatch = null }
            } else {
                null
            }
        }
        latchToRelease?.countDown()
    }

    /**
     * Atomically transitions `Open -> PresealPending` (leaving `Sealed` untouched so phase never
     * regresses) and waits up to [commitWindowDrainTimeoutMillis] for active commit windows to exit.
     */
    public fun drainActiveCommitWindowsBeforeSealing(
        onPendingMarkedLocked: () -> Unit = {},
    ): Boolean {
        val latch = synchronized(lock) {
            if (phase == PresealAdmissionPhase.Open) {
                phase = PresealAdmissionPhase.PresealPending
            }
            onPendingMarkedLocked()
            if (activeCommitWindows == 0) {
                null
            } else {
                commitWindowZeroLatch ?: CountDownLatch(1).also { commitWindowZeroLatch = it }
            }
        } ?: return true
        return try {
            latch.await(commitWindowDrainTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            synchronized(lock) { activeCommitWindows == 0 }
        }
    }

    /** Atomically transitions [phase] to `Sealed` or `Open` under [lock] in a single volatile write. */
    public fun setSealedLocked(sealed: Boolean) {
        phase = if (sealed) PresealAdmissionPhase.Sealed else PresealAdmissionPhase.Open
    }

    /**
     * Atomically transitions [phase] to [PresealAdmissionPhase.FailClosedPendingFence] under [lock]
     * (`P1-5 D2`): keeps [isAdmissionClosed] `true` while refusing to claim finalized [isSealedFlag].
     */
    public fun setFailClosedPendingFenceLocked() {
        phase = PresealAdmissionPhase.FailClosedPendingFence
    }

    /**
     * Finalizes [PresealAdmissionPhase.Sealed] under [lock] ONLY when BOTH [allFencesConfirmed]
     * is `true` AND `activeCommitWindows == 0` (`P1-5 D2`). Otherwise atomically enters or retains
     * [PresealAdmissionPhase.FailClosedPendingFence] and returns `false`.
     */
    public fun tryFinalizeSealedLocked(allFencesConfirmed: Boolean): Boolean {
        if (allFencesConfirmed && activeCommitWindows == 0) {
            phase = PresealAdmissionPhase.Sealed
            return true
        }
        phase = PresealAdmissionPhase.FailClosedPendingFence
        return false
    }

    /**
     * Finalizes [PresealAdmissionPhase.Sealed] under [lock] ONLY when [allFencesConfirmed] is `true`
     * AND `activeCommitWindows == 0` (`P1-5 D2`). Otherwise retains [PresealAdmissionPhase.FailClosedPendingFence]
     * and returns `false`.
     */
    public fun tryFinalizeSealedAfterFenceLocked(allFencesConfirmed: Boolean): Boolean =
        tryFinalizeSealedLocked(allFencesConfirmed = allFencesConfirmed)

    /**
     * Returns `true` ONLY when neither [PresealAdmissionPhase.FailClosedPendingFence],
     * [PresealAdmissionPhase.PresealPending], nor any external unconfirmed handshake fence token
     * ([hasUnconfirmedFences]) blocks a reversible `Revoke` reopen (`P1-5 D2`).
     */
    public fun canAuthorizeRevokeReopen(hasUnconfirmedFences: Boolean): Boolean =
        phase != PresealAdmissionPhase.FailClosedPendingFence &&
            phase != PresealAdmissionPhase.PresealPending &&
            !hasUnconfirmedFences

    /**
     * Executes the complete pre-seal close transition against BOTH commit-window draining AND
     * external unconfirmed handshake fence ledgers (`P1-5 D2`).
     *
     * Even when `activeCommitWindows == 0` so commit-window draining succeeds immediately, checks
     * [hasUnconfirmedFences] and invokes [reconcileFences] whenever draining timed out,
     * [isFailClosedPendingFence] is active, or [hasUnconfirmedFences] is `true`. Under [lock],
     * finalizes [PresealAdmissionPhase.Sealed] ONLY when `activeCommitWindows == 0`,
     * [precheckedFenceConfirmed] and reconciliation succeeded, AND `!hasUnconfirmedFences()`;
     * otherwise transitions atomically to [PresealAdmissionPhase.FailClosedPendingFence].
     */
    public fun sealWithFenceVerification(
        hasUnconfirmedFences: () -> Boolean,
        reconcileFences: () -> Boolean,
        onPendingMarkedLocked: () -> Unit = {},
        skipCommitWindowDrain: Boolean = false,
        precheckedFenceConfirmed: Boolean = true,
    ): SealTransitionOutcome {
        val drained = if (skipCommitWindowDrain) {
            synchronized(lock) { activeCommitWindows == 0 }
        } else {
            drainActiveCommitWindowsBeforeSealing(onPendingMarkedLocked)
        }
        var fencesConfirmed = precheckedFenceConfirmed
        val mustReconcile = !drained || isFailClosedPendingFence || hasUnconfirmedFences()
        if (mustReconcile) {
            val reconciled = try {
                reconcileFences()
            } catch (_: Throwable) {
                false
            }
            fencesConfirmed = fencesConfirmed && reconciled && !hasUnconfirmedFences()
        }
        return synchronized(lock) {
            val finalized = tryFinalizeSealedLocked(
                allFencesConfirmed = fencesConfirmed && !hasUnconfirmedFences(),
            )
            if (finalized) SealTransitionOutcome.Sealed else SealTransitionOutcome.FailClosedPendingFence
        }
    }

    /** Marks the coordinator closed under [lock]. */
    public fun markClosedLocked() {
        closed = true
    }

    public companion object {
        public const val DefaultCommitWindowDrainTimeoutMillis: Long = 5_000L
    }
}
