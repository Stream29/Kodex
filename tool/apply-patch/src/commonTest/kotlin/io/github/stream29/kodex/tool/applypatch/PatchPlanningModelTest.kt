package io.github.stream29.kodex.tool.applypatch

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.applypatch.DeleteFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class InMemoryModelPort(
    private val files: Map<String, String> = emptyMap(),
    private val directories: Set<String> = emptySet(),
    private val symlinks: Map<String, String> = emptyMap(),
    private val fileKeys: Map<String, String> = emptyMap(),
    private val caseInsensitive: Boolean = false,
    private val publishFailure: Throwable? = null,
) : PatchFilePort {
    val publishedPlans: MutableList<PatchPublicationPlan> = mutableListOf()

    private fun canonicalize(rawPath: String): Path {
        val parts = mutableListOf<String>()
        for (segment in rawPath.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts += segment
            }
        }
        return Path("/" + parts.joinToString("/"))
    }

    override suspend fun resolve(rawPath: String): ResolvedPatchPath {
        val entry = canonicalize(rawPath)
        val entryKey = entry.toString()
        val linkTarget = symlinks[entryKey]
        val contentKey = linkTarget ?: entryKey
        val contentPath = if (contentKey in files) Path(contentKey) else null
        return ResolvedPatchPath(
            displayPath = rawPath,
            entryPath = entry,
            contentPath = contentPath,
            entryIsSymlink = linkTarget != null,
        )
    }

    override suspend fun inspect(target: ResolvedPatchPath): PatchFileSnapshot {
        val key = target.entryPath.toString()
        val contentKey = symlinks[key] ?: key
        return when {
            contentKey in files -> PatchFileSnapshot(
                resolved = target,
                exists = true,
                isRegularFile = true,
                fingerprint = FileFingerprint(
                    size = files.getValue(contentKey).length.toLong(),
                    lastModifiedAtNanoseconds = 1L,
                    fileKey = fileKeys[contentKey] ?: fileKeys[key],
                ),
            )
            contentKey in directories -> PatchFileSnapshot(
                resolved = target,
                exists = true,
                isRegularFile = false,
                fingerprint = null,
            )
            else -> PatchFileSnapshot(
                resolved = target,
                exists = false,
                isRegularFile = false,
                fingerprint = null,
            )
        }
    }

    override suspend fun readRegularFile(target: ResolvedPatchPath): String {
        val key = symlinks[target.entryPath.toString()] ?: target.entryPath.toString()
        return files[key] ?: throw ApplyPatchException("File does not exist: ${target.displayPath}")
    }

    override suspend fun validateParentDirectories(
        target: ResolvedPatchPath,
        deletedEntries: Set<Path>,
    ): List<Path> {
        val missing = mutableListOf<Path>()
        var cursor = target.entryPath.parent
        while (cursor != null && cursor.toString() != "/") {
            if (cursor in deletedEntries) {
                missing += cursor
                cursor = cursor.parent
                continue
            }
            val key = cursor.toString()
            if (key in files) {
                throw ApplyPatchException(
                    "Cannot create parent directory for '${target.displayPath}': ancestor '$cursor' is not a directory.",
                )
            }
            if (key in directories) break
            missing += cursor
            cursor = cursor.parent
        }
        return missing.asReversed()
    }

    override suspend fun classifyMove(
        source: ResolvedPatchPath,
        sourceSnapshot: PatchFileSnapshot?,
        destination: ResolvedPatchPath,
        destinationSnapshot: PatchFileSnapshot?,
    ): PatchMoveRelation {
        if (source.entryPath == destination.entryPath) return PatchMoveRelation.SameEntry
        val srcContent = source.contentPath
        val dstContent = destination.contentPath
        if (
            (dstContent != null && (dstContent == source.entryPath || (srcContent != null && dstContent == srcContent))) ||
            (srcContent != null && srcContent == destination.entryPath) ||
            (caseInsensitive && source.entryPath.toString().equals(destination.entryPath.toString(), ignoreCase = true)) ||
            (sourceSnapshot?.fingerprint?.fileKey != null &&
                sourceSnapshot.fingerprint.fileKey == destinationSnapshot?.fingerprint?.fileKey)
        ) {
            return PatchMoveRelation.AmbiguousOrUnsupportedAlias
        }
        return PatchMoveRelation.DistinctEntries
    }

    override suspend fun publish(plan: PatchPublicationPlan) {
        publishedPlans += plan
        publishFailure?.let { throw it }
    }
}

val patchPlanningModelTest by testSuite {
    test("chains Add->Update, Update+Move->Update, Add->Delete net-empty, and Delete->Add same/ancestor paths") {
        // Add -> Update -> Update+Move -> Update
        val chainPort = InMemoryModelPort(files = mapOf("/old.txt" to "v1\n"))
        val chainPatch = Patch(
            patch = "",
            hunks = listOf(
                AddFileHunk("fresh.txt", "a\n"),
                UpdateFileHunk("fresh.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("a"), newLines = listOf("b")))),
                UpdateFileHunk("old.txt", movePath = "moved.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("v1"), newLines = listOf("v2")))),
                UpdateFileHunk("moved.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("v2"), newLines = listOf("v3")))),
            ),
        )
        val chainPlan = chainPatch.planWith(chainPort)
        assertEquals(
            mapOf(Path("/fresh.txt") to "b\n", Path("/moved.txt") to "v3\n"),
            chainPlan.writes.associate { it.target.entryPath to it.content },
        )
        assertEquals(Path("/old.txt"), chainPlan.writes.single { it.target.entryPath == Path("/moved.txt") }.modeSourcePath)
        assertEquals(listOf(Path("/old.txt")), chainPlan.deletes.map { it.target.entryPath })
        assertTrue(chainPlan.writes.map { it.target.entryPath }.toSet().intersect(chainPlan.deletes.map { it.target.entryPath }.toSet()).isEmpty())

        // Add (absent on disk) -> Delete produces empty net plan
        val netEmptyPort = InMemoryModelPort()
        val netEmptyPlan = Patch(
            patch = "",
            hunks = listOf(
                AddFileHunk("ephemeral.txt", "temp\n"),
                DeleteFileHunk("ephemeral.txt"),
            ),
        ).planWith(netEmptyPort)
        assertTrue(netEmptyPlan.writes.isEmpty())
        assertTrue(netEmptyPlan.deletes.isEmpty())

        // Delete -> Add same path yields write-only (no delete), and Delete file -> Add child releases ancestor
        val releasePort = InMemoryModelPort(
            files = mapOf("/same.txt" to "old\n", "/node" to "blocker\n"),
        )
        val releasePlan = Patch(
            patch = "",
            hunks = listOf(
                DeleteFileHunk("same.txt"),
                AddFileHunk("same.txt", "reborn\n"),
                DeleteFileHunk("node"),
                AddFileHunk("node/child.txt", "inside\n"),
            ),
        ).planWith(releasePort)
        assertEquals(
            mapOf(Path("/same.txt") to "reborn\n", Path("/node/child.txt") to "inside\n"),
            releasePlan.writes.associate { it.target.entryPath to it.content },
        )
        assertEquals(listOf(Path("/node")), releasePlan.deletes.map { it.target.entryPath })
        assertEquals(listOf(Path("/node")), releasePlan.writes.single { it.target.entryPath == Path("/node/child.txt") }.requiredParentDirectories)
    }

    test("rejects any later hunk failure without publishing prior hunks") {
        // Missing target in hunk 2 leaves hunk 1 unpublished
        val missingPort = InMemoryModelPort(files = mapOf("/a.txt" to "keep\n"))
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    DeleteFileHunk("a.txt"),
                    UpdateFileHunk("missing.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("x"), newLines = listOf("y")))),
                ),
            ).applyWith(missingPort)
        }
        assertTrue(missingPort.publishedPlans.isEmpty())

        // Context mismatch in hunk 2 leaves hunk 1 unpublished
        val mismatchPort = InMemoryModelPort(files = mapOf("/a.txt" to "keep\n", "/b.txt" to "real\n"))
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    UpdateFileHunk("a.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("keep"), newLines = listOf("changed")))),
                    UpdateFileHunk("b.txt", chunks = listOf(UpdateFileChunk(oldLines = listOf("wrong"), newLines = listOf("nope")))),
                ),
            ).applyWith(mismatchPort)
        }
        assertTrue(mismatchPort.publishedPlans.isEmpty())

        // Existing directory or virtual regular-file ancestor blocker rejected before publish
        val blockerPort = InMemoryModelPort(files = mapOf("/a.txt" to "ok\n"), directories = setOf("/dir"))
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    AddFileHunk("dir", "cannot overwrite directory\n"),
                ),
            ).applyWith(blockerPort)
        }
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    AddFileHunk("virt", "file\n"),
                    AddFileHunk("virt/nested.txt", "blocked\n"),
                ),
            ).applyWith(blockerPort)
        }
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    AddFileHunk("tree/leaf.txt", "leaf\n"),
                    AddFileHunk("tree", "cannot shadow directory\n"),
                ),
            ).applyWith(blockerPort)
        }
        assertTrue(blockerPort.publishedPlans.isEmpty())
    }

    test("enforces SameEntry, AmbiguousOrUnsupportedAlias, cross-hunk collision, and DistinctEntries move invariants") {
        // SameEntry: foo.kt -> ./foo.kt produces write-only with no delete
        val selfMovePort = InMemoryModelPort(files = mapOf("/foo.kt" to "v1\n"))
        val selfMovePlan = Patch(
            patch = "",
            hunks = listOf(
                UpdateFileHunk(
                    path = "foo.kt",
                    movePath = "./sub/../foo.kt",
                    chunks = listOf(UpdateFileChunk(oldLines = listOf("v1"), newLines = listOf("v2"))),
                ),
            ),
        ).planWith(selfMovePort)
        assertEquals(listOf(Path("/foo.kt")), selfMovePlan.writes.map { it.target.entryPath })
        assertEquals("v2\n", selfMovePlan.writes.single().content)
        assertTrue(selfMovePlan.deletes.isEmpty())

        // AmbiguousOrUnsupportedAlias: symlink to self
        val symlinkPort = InMemoryModelPort(
            files = mapOf("/real.txt" to "v1\n"),
            symlinks = mapOf("/link.txt" to "/real.txt"),
        )
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    UpdateFileHunk(
                        path = "real.txt",
                        movePath = "link.txt",
                        chunks = listOf(UpdateFileChunk(oldLines = listOf("v1"), newLines = listOf("v2"))),
                    ),
                ),
            ).applyWith(symlinkPort)
        }
        assertTrue(symlinkPort.publishedPlans.isEmpty())

        // AmbiguousOrUnsupportedAlias: hardlink sharing fileKey
        val hardlinkPort = InMemoryModelPort(
            files = mapOf("/h1.txt" to "v1\n", "/h2.txt" to "v1\n"),
            fileKeys = mapOf("/h1.txt" to "inode-42", "/h2.txt" to "inode-42"),
        )
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    UpdateFileHunk(
                        path = "h1.txt",
                        movePath = "h2.txt",
                        chunks = listOf(UpdateFileChunk(oldLines = listOf("v1"), newLines = listOf("v2"))),
                    ),
                ),
            ).applyWith(hardlinkPort)
        }
        assertTrue(hardlinkPort.publishedPlans.isEmpty())

        // AmbiguousOrUnsupportedAlias: case-only move and cross-hunk case collision on case-insensitive volume
        val casePort = InMemoryModelPort(files = mapOf("/Foo.kt" to "v1\n"), caseInsensitive = true)
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    UpdateFileHunk(
                        path = "Foo.kt",
                        movePath = "foo.kt",
                        chunks = listOf(UpdateFileChunk(oldLines = listOf("v1"), newLines = listOf("v2"))),
                    ),
                ),
            ).applyWith(casePort)
        }
        assertFailsWith<ApplyPatchException> {
            Patch(
                patch = "",
                hunks = listOf(
                    AddFileHunk("Bar.kt", "one\n"),
                    AddFileHunk("bar.kt", "two\n"),
                ),
            ).applyWith(casePort)
        }
        assertTrue(casePort.publishedPlans.isEmpty())
    }

    test("applyWith returns PatchApplyResult only after publish succeeds and propagates publish errors") {
        val okPort = InMemoryModelPort(files = mapOf("/a.txt" to "old\n"))
        val patch = Patch(
            patch = "",
            hunks = listOf(
                UpdateFileHunk(
                    path = "a.txt",
                    movePath = "b.txt",
                    chunks = listOf(UpdateFileChunk(oldLines = listOf("old"), newLines = listOf("new"))),
                ),
            ),
        )
        val result = patch.applyWith(okPort)
        assertEquals(1, okPort.publishedPlans.size)
        assertEquals(
            PatchApplyResult(
                PatchAffectedPaths(
                    added = emptyList(),
                    modified = listOf("b.txt"),
                    deleted = emptyList(),
                ),
            ),
            result,
        )

        val failingPort = InMemoryModelPort(
            files = mapOf("/a.txt" to "old\n"),
            publishFailure = ApplyPatchException("Partial patch publication failure"),
        )
        assertFailsWith<ApplyPatchException> {
            patch.applyWith(failingPort)
        }
        assertEquals(1, failingPort.publishedPlans.size)
    }
}
