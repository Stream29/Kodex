@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.applypatch

import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path

public expect class ApplyPatchToolClient(
    workingDirectoryProvider: suspend () -> Path = { Path(".") },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
) {
    public suspend fun apply(patch: Patch): PatchApplyResult
}

/**
 * Resolved target for a patch hunk path, separating its original display path,
 * final directory-entry path (without following a final symlink), and canonical
 * content target when an existing regular file is present.
 */
public data class ResolvedPatchPath(
    public val displayPath: String,
    public val entryPath: Path,
    public val contentPath: Path? = null,
    public val entryIsSymlink: Boolean = false,
)

/**
 * Read-only baseline snapshot of a resolved path captured during planning so
 * publication can re-verify disk state under locks before modifying any file.
 */
public data class PatchFileSnapshot(
    public val resolved: ResolvedPatchPath,
    public val exists: Boolean,
    public val isRegularFile: Boolean,
    public val fingerprint: FileFingerprint? = null,
    public val readContent: String? = null,
)

/**
 * Classification of a move hunk's source and destination directory entries.
 */
public enum class PatchMoveRelation {
    /** Provably the same directory entry; update in place without deleting source. */
    SameEntry,

    /** Provably distinct directory entries; publish destination first, then delete source. */
    DistinctEntries,

    /**
     * Case-only rename on a case-insensitive host, symlink/hardlink alias, or
     * otherwise ambiguous entry identity; must be rejected before publication.
     */
    AmbiguousOrUnsupportedAlias,
}

/**
 * Planned final file write produced by in-memory sequential patch planning.
 */
public data class PatchPlannedWrite(
    public val target: ResolvedPatchPath,
    public val content: String,
    public val modeSourcePath: Path? = null,
    public val isExistingSymlinkTarget: Boolean = false,
    public val requiredParentDirectories: List<Path> = emptyList(),
)

/**
 * Planned final file deletion for a path that existed on disk before this patch
 * and ends in the deleted state after all hunks.
 */
public data class PatchPlannedDelete(
    public val target: ResolvedPatchPath,
)

/**
 * Cross-entry move recorded during planning for lock-time re-verification.
 */
public data class PatchPlannedMove(
    public val source: ResolvedPatchPath,
    public val destination: ResolvedPatchPath,
)

/**
 * Self-contained publication plan derived from in-memory hunk planning.
 *
 * [writes] and [deletes] always have disjoint [ResolvedPatchPath.entryPath] sets.
 */
public data class PatchPublicationPlan(
    public val writes: List<PatchPlannedWrite>,
    public val deletes: List<PatchPlannedDelete>,
    public val baselines: List<PatchFileSnapshot>,
    public val distinctMoves: List<PatchPlannedMove> = emptyList(),
)

/**
 * Two-phase path resolution, planning inspection, move classification, and
 * publication boundary used by [Patch.applyWith].
 */
public interface PatchFilePort {
    /**
     * Resolves [rawPath] on demand for the current hunk without requiring the
     * target to already exist on disk.
     */
    public suspend fun resolve(rawPath: String): ResolvedPatchPath

    /**
     * Inspects [target] without modifying disk. Missing paths return
     * `exists = false`; permission or I/O errors propagate directly.
     */
    public suspend fun inspect(target: ResolvedPatchPath): PatchFileSnapshot

    /**
     * Reads an existing regular file at [target] without hanging on special files.
     */
    public suspend fun readRegularFile(target: ResolvedPatchPath): String

    /**
     * Validates that parent directories for [target] can be created without
     * colliding with an existing non-directory ancestor not listed in [deletedEntries].
     *
     * @return Missing parent directories from highest to lowest, or an empty list
     * when the immediate parent directory already exists.
     */
    public suspend fun validateParentDirectories(
        target: ResolvedPatchPath,
        deletedEntries: Set<Path>,
    ): List<Path>

    /**
     * Classifies whether moving [source] to [destination] targets the same
     * directory entry, distinct entries, or an ambiguous/unsupported alias.
     */
    public suspend fun classifyMove(
        source: ResolvedPatchPath,
        sourceSnapshot: PatchFileSnapshot?,
        destination: ResolvedPatchPath,
        destinationSnapshot: PatchFileSnapshot?,
    ): PatchMoveRelation

    /**
     * Publishes [plan] by acquiring publication locks, re-verifying baselines,
     * staging all writes into exclusive sibling temporary files, atomically
     * replacing targets, deleting distinct sources, and cleaning unpublished
     * temporary files on any failure.
     */
    public suspend fun publish(plan: PatchPublicationPlan)
}

/**
 * Publishes [plan] for this port through staged temporary files, guarded replacement, and
 * cancellation-safe cleanup.
 *
 * Same-end premise: [plan] must have been generated by this port against the same filesystem
 * view, and [fileSystem] must be the same [CoroutineFileSystem] used by this port. Before
 * creating directories or writing or deleting entries, publication re-resolves and inspects
 * each planned path through this port's [resolve], [inspect], [readRegularFile],
 * [validateParentDirectories], and [classifyMove] operations, comparing directory entries,
 * content targets, symlink flags, existence, regular-file type, fingerprints, and any read
 * content.
 *
 * The caller is responsible for publication locking: this function neither acquires nor
 * releases locks. Callers that require serialization must hold the appropriate same-path
 * locks across this entire call, from re-verification through final cleanup.
 *
 * Publication is staged but not transactional. Unblocked writes are staged first, strict
 * ancestor deletes that block writes run next, blocked writes are then staged, all staged
 * files are atomically moved into place in staging order, and remaining deletes run last.
 * Created directories, completed writes, and completed deletes are not rolled back. A
 * non-cancellation failure after any write or delete completed is reported as a partial
 * publication failure with the original failure suppressed; other primary failures propagate
 * unchanged. It does not promise whole-batch atomicity or cross-process mutual exclusion.
 * Owned unpublished temporary files are cleaned without cancellation; cleanup failures are
 * suppressed under a primary failure or aggregated and thrown when no primary failure exists.
 * Cancellation is checked between steps and propagates after cleanup.
 *
 * [selectPublishPath] selects and validates each write's actual landing path, for example
 * choosing `contentPath` only when [PatchPlannedWrite.isExistingSymlinkTarget] is true instead
 * of recomputing from physical symlink flags. [prepareParentDirectory] creates missing parents
 * as needed and returns the resolved parent directory for the temporary file. [copyFileMode]
 * runs after the staged file is closed so an implementation can copy permissions as needed.
 * [moveConflictReason] supplies the end-specific reason when fresh move snapshots are no
 * longer [PatchMoveRelation.DistinctEntries].
 *
 * @param plan publication plan generated by this port; its baselines, writes, deletes, and
 * distinct moves are re-verified before any directory creation or publication mutation.
 * @param fileSystem the same coroutine filesystem used by this port, used to create parent
 * directories, stage temporary files, move staged files into place, and delete entries.
 * @param selectPublishPath selects and validates the actual landing path for each planned
 * write, and may reject missing target content or unsupported paths with port-specific errors.
 * @param prepareParentDirectory ensures the landing parent exists and returns its resolved path.
 * @param copyFileMode runs after the staged temporary file is closed and before publication,
 * allowing the implementation to copy permissions onto the temporary file when needed.
 * @param moveConflictReason returns the reason suffix appended to the move-conflict error when
 * a fresh snapshot no longer classifies as [PatchMoveRelation.DistinctEntries].
 *
 * @throws ApplyPatchException if re-verification finds a changed baseline or read content, a
 * newly appeared write target, invalid parent directories, or a move that is no longer
 * distinct; or if a non-cancellation failure occurs after at least one write or delete has
 * completed, in which case the original failure is added as suppressed to the partial
 * publication failure.
 * @throws kotlinx.coroutines.CancellationException if the caller is cancelled between steps;
 * cleanup still runs without cancellation and any cleanup failures are attached as suppressed.
 * @throws Exception if a port read or validation operation, filesystem staging or publication
 * operation, or cleanup fails; cleanup failures are suppressed under a primary failure or
 * aggregated and rethrown when no primary failure exists.
 */
public expect suspend fun PatchFilePort.publishStaged(
    plan: PatchPublicationPlan,
    fileSystem: CoroutineFileSystem,
    selectPublishPath: suspend (PatchPlannedWrite) -> Path,
    prepareParentDirectory: suspend (Path) -> Path,
    copyFileMode: suspend (PatchPlannedWrite, Path) -> Unit,
    moveConflictReason: (PatchMoveRelation) -> String,
)

/**
 * Applies this parsed patch through [port] using in-memory sequential planning
 * followed by staged publication.
 */
public expect suspend fun Patch.applyWith(port: PatchFilePort): PatchApplyResult

public object ApplyPatchTools {
    public const val Name: String = "apply_patch"

    public val spec: ToolSpec
        get() = ApplyPatchToolImplementation.spec
}

internal expect object ApplyPatchToolImplementation {
    val spec: ToolSpec
}
