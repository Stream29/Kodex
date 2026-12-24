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
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class InMemoryModelPort(
    private val files: Map<String, String> = emptyMap(),
    private val directories: Set<String> = emptySet(),
    private val entries: Map<String, Path> = emptyMap(),
    private val parents: Map<Pair<Path, Set<Path>>, List<Path>> = emptyMap(),
    private val relations: Map<Pair<String, String>, PatchMoveRelation> = emptyMap(),
    private val publishFailure: Throwable? = null,
) : PatchFilePort {
    val publishedPlans: MutableList<PatchPublicationPlan> = mutableListOf()

    override suspend fun resolve(rawPath: String): ResolvedPatchPath {
        val entry = entries[rawPath] ?: Path("/$rawPath")
        return ResolvedPatchPath(rawPath, entry, entry.takeIf { "/$rawPath" in files })
    }

    override suspend fun inspect(target: ResolvedPatchPath): PatchFileSnapshot {
        val key = "/${target.displayPath}"
        return PatchFileSnapshot(target, exists = key in files || key in directories, isRegularFile = key in files)
    }

    override suspend fun readRegularFile(target: ResolvedPatchPath): String =
        files.getValue("/${target.displayPath}")

    override suspend fun validateParentDirectories(
        target: ResolvedPatchPath,
        deletedEntries: Set<Path>,
    ): List<Path> = parents[target.entryPath to deletedEntries].orEmpty()

    override suspend fun classifyMove(
        source: ResolvedPatchPath,
        sourceSnapshot: PatchFileSnapshot?,
        destination: ResolvedPatchPath,
        destinationSnapshot: PatchFileSnapshot?,
    ): PatchMoveRelation = relations[source.displayPath to destination.displayPath] ?: PatchMoveRelation.DistinctEntries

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
            parents = mapOf((Path("/node/child.txt") to setOf(Path("/node"))) to listOf(Path("/node"))),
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
        val blockerPort = InMemoryModelPort(directories = setOf("/dir"))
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
        val selfMovePort = InMemoryModelPort(
            files = mapOf("/foo.kt" to "v1\n"),
            entries = mapOf("./sub/../foo.kt" to Path("/foo.kt")),
            relations = mapOf(("foo.kt" to "./sub/../foo.kt") to PatchMoveRelation.SameEntry),
        )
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

        val casePort = InMemoryModelPort(
            files = mapOf("/Foo.kt" to "v1\n"),
            relations = mapOf(
                ("Foo.kt" to "foo.kt") to PatchMoveRelation.AmbiguousOrUnsupportedAlias,
                ("Bar.kt" to "bar.kt") to PatchMoveRelation.AmbiguousOrUnsupportedAlias,
            ),
        )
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
