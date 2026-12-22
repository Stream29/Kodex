package io.github.stream29.kodex.tool.applypatch

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val deriveNewContentModelTest by testSuite {
    test("preserves pure CRLF across update, multi-chunk, append, context anchor, EOF, and trailing blank fallback") {
        assertEquals(
            "alpha\r\nBETA\r\ngamma\r\n",
            deriveNewContent(
                path = "sample.txt",
                originalContent = "alpha\r\nbeta\r\ngamma\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("alpha", "beta"),
                        newLines = listOf("alpha", "BETA"),
                    ),
                ),
            ),
        )

        assertEquals(
            "header\r\nONE\r\nmid\r\ntail_anchor\r\nTWO\r\nappended\r\n",
            deriveNewContent(
                path = "multi.txt",
                originalContent = "header\r\none\r\nmid\r\ntail_anchor\r\ntwo\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        changeContext = "header",
                        oldLines = listOf("one"),
                        newLines = listOf("ONE"),
                    ),
                    UpdateFileChunk(
                        changeContext = "tail_anchor",
                        oldLines = listOf("two"),
                        newLines = listOf("TWO"),
                        isEndOfFile = true,
                    ),
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("appended"),
                    ),
                ),
            ),
        )

        assertEquals(
            "first\r\nSECOND\r\n",
            deriveNewContent(
                path = "fallback.txt",
                originalContent = "first\r\nsecond\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("second", ""),
                        newLines = listOf("SECOND", ""),
                    ),
                ),
            ),
        )
    }

    test("preserves exact-before-trimEnd matching priority on pure CRLF files") {
        assertEquals(
            "foo  \r\nbar\r\n",
            deriveNewContent(
                path = "priority.txt",
                originalContent = "foo  \r\nfoo\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("foo"),
                        newLines = listOf("bar"),
                    ),
                ),
            ),
        )
    }

    test("preserves pure LF update, append, and delete-to-empty semantics") {
        assertEquals(
            "alpha\nBETA\ngamma\ndelta\n",
            deriveNewContent(
                path = "lf.txt",
                originalContent = "alpha\nbeta\ngamma\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("beta"),
                        newLines = listOf("BETA"),
                    ),
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("delta"),
                    ),
                ),
            ),
        )

        assertEquals(
            "",
            deriveNewContent(
                path = "delete-lf.txt",
                originalContent = "only\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("only"),
                        newLines = emptyList(),
                    ),
                ),
            ),
        )
    }

    test("handles empty chunks, missing trailing newline, delete-to-empty, and real trailing blank lines") {
        assertEquals(
            "no-eol\rwith-cr",
            deriveNewContent(
                path = "noop.txt",
                originalContent = "no-eol\rwith-cr",
                chunks = emptyList(),
            ),
        )

        assertEquals(
            "ALPHA\r\nbeta\r\n",
            deriveNewContent(
                path = "no-eol-crlf-update.txt",
                originalContent = "alpha\r\nbeta",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("alpha"),
                        newLines = listOf("ALPHA"),
                    ),
                ),
            ),
        )

        assertEquals(
            "alpha\r\nbeta\r\ngamma\r\n",
            deriveNewContent(
                path = "no-eol-crlf-append.txt",
                originalContent = "alpha\r\nbeta",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("gamma"),
                    ),
                ),
            ),
        )

        assertEquals(
            "",
            deriveNewContent(
                path = "delete-crlf.txt",
                originalContent = "a\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("a"),
                        newLines = emptyList(),
                    ),
                ),
            ),
        )

        assertEquals(
            "A\r\n\r\n",
            deriveNewContent(
                path = "trailing-blank-crlf.txt",
                originalContent = "a\r\n\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("a"),
                        newLines = listOf("A"),
                    ),
                ),
            ),
        )

        assertEquals(
            "A\n\n",
            deriveNewContent(
                path = "trailing-blank-lf.txt",
                originalContent = "a\n\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("a"),
                        newLines = listOf("A"),
                    ),
                ),
            ),
        )

        assertEquals(
            "\r\n",
            deriveNewContent(
                path = "single-blank-crlf.txt",
                originalContent = "\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf(""),
                        newLines = listOf(""),
                    ),
                ),
            ),
        )
    }

    test("defaults to LF without recognizable separators and keeps lone CR inside line text") {
        assertEquals(
            "created\n",
            deriveNewContent(
                path = "empty.txt",
                originalContent = "",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("created"),
                    ),
                ),
            ),
        )

        assertEquals(
            "SINGLE\n",
            deriveNewContent(
                path = "single.txt",
                originalContent = "single",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("single"),
                        newLines = listOf("SINGLE"),
                    ),
                ),
            ),
        )

        assertEquals(
            "a\rb\nnext\n",
            deriveNewContent(
                path = "lone-cr.txt",
                originalContent = "a\rb",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("next"),
                    ),
                ),
            ),
        )

        assertEquals(
            "a\r\r\nnext\r\n",
            deriveNewContent(
                path = "double-cr-lf.txt",
                originalContent = "a\r\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = emptyList(),
                        newLines = listOf("next"),
                    ),
                ),
            ),
        )

        assertEquals(
            "A\r\nb\r\r\n",
            deriveNewContent(
                path = "crlf-plus-trailing-cr.txt",
                originalContent = "a\r\nb\r",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("a"),
                        newLines = listOf("A"),
                    ),
                ),
            ),
        )
    }

    test("preserves unreplaced endings in mixed files without normalizing whole file") {
        assertEquals(
            "alpha\r\nBETA\ngamma\r\n",
            deriveNewContent(
                path = "mixed.txt",
                originalContent = "alpha\r\nbeta\ngamma\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("beta"),
                        newLines = listOf("BETA"),
                    ),
                ),
            ),
        )
    }

    test("throws ApplyPatchException when chunk fails to match") {
        assertFailsWith<ApplyPatchException> {
            deriveNewContent(
                path = "mismatch.txt",
                originalContent = "alpha\r\nbeta\r\n",
                chunks = listOf(
                    UpdateFileChunk(
                        oldLines = listOf("missing"),
                        newLines = listOf("replacement"),
                    ),
                ),
            )
        }
    }
}
