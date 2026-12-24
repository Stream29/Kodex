package io.github.stream29.kodex.utils.applypatch

import de.infix.testBalloon.framework.core.testSuite

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val patchParserEdgeCaseRustTest by testSuite {
    test("keeps indented update markers as context lines") {
        val patch = """
            *** Begin Patch
            *** Update File: a.txt
            @@
            -old a
            +new a
             *** Update File: b.txt
            @@
            -old b
            +new b
            *** End Patch
        """.trimIndent()

        assertEquals(
            listOf(
                UpdateFileHunk(
                    path = "a.txt",
                    chunks = listOf(
                        UpdateFileChunk(
                            oldLines = listOf("old a", "*** Update File: b.txt"),
                            newLines = listOf("new a", "*** Update File: b.txt"),
                        ),
                        UpdateFileChunk(
                            oldLines = listOf("old b"),
                            newLines = listOf("new b"),
                        ),
                    ),
                ),
            ),
            patch.parsePatch().hunks,
        )
    }

    test("preserves bare empty update lines") {
        val patch = """
            *** Begin Patch
            *** Update File: file.txt
            @@
             context before

             context after
            *** End Patch
        """.trimIndent()

        assertEquals(
            listOf(
                UpdateFileHunk(
                    path = "file.txt",
                    chunks = listOf(
                        UpdateFileChunk(
                            oldLines = listOf("context before", "", "context after"),
                            newLines = listOf("context before", "", "context after"),
                        ),
                    ),
                ),
            ),
            patch.parsePatch().hunks,
        )
    }

    test("normalizes CRLF line endings") {
        assertEquals(
            listOf(
                UpdateFileHunk(
                    path = "file.txt",
                    chunks = listOf(
                        UpdateFileChunk(
                            oldLines = listOf("old"),
                            newLines = listOf("new"),
                        ),
                    ),
                ),
            ),
            (
                "*** Begin Patch\r\n" +
                    "*** Update File: file.txt\r\n" +
                    "@@\r\n" +
                    "-old\r\n" +
                    "+new\r\n" +
                    "*** End Patch\r\n"
                ).parsePatch().hunks,
        )
    }

    test("rejects duplicate environment ids") {
        assertFailsWith<ApplyPatchException> {
            """
                *** Begin Patch
                *** Environment ID: first
                *** Environment ID: second
                *** End Patch
            """.trimIndent().parsePatch()
        }
    }

    test("rejects invalid patch body lines") {
        listOf(
            InvalidPatchCase(
                name = "invalid hunk header",
                patch = """
                    *** Begin Patch
                    bad
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "invalid add line",
                patch = """
                    *** Begin Patch
                    *** Add File: file.txt
                    bad
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "invalid delete body",
                patch = """
                    *** Begin Patch
                    *** Delete File: file.txt
                    bad
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "empty update",
                patch = """
                    *** Begin Patch
                    *** Update File: file.txt
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "move-only update",
                patch = """
                    *** Begin Patch
                    *** Update File: old.txt
                    *** Move to: new.txt
                    *** Delete File: other.txt
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "empty update chunk",
                patch = """
                    *** Begin Patch
                    *** Update File: file.txt
                    @@
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "end marker after empty chunk",
                patch = """
                    *** Begin Patch
                    *** Update File: file.txt
                    @@
                    *** End of File
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "consecutive context markers",
                patch = """
                    *** Begin Patch
                    *** Update File: file.txt
                    @@
                    @@
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "unmarked line after update content",
                patch = """
                    *** Begin Patch
                    *** Update File: file.txt
                    @@
                    -old
                    bad
                    *** End Patch
                """,
            ),
            InvalidPatchCase(
                name = "content after end marker",
                patch = """
                    *** Begin Patch
                    *** End Patch
                    extra
                    *** End Patch
                """,
            ),
        ).forEach { case ->
            assertFailsWith<ApplyPatchException>(case.name) {
                case.patch.trimIndent().parsePatch()
            }
        }
    }
}

private data class InvalidPatchCase(
    val name: String,
    val patch: String,
)
