package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private class AssetPort(private val contents: Map<String, WorkspaceFilePayload>) : WorkspaceFilesPort {
    val calls = mutableListOf<Triple<String, String?, String>>()
    val budgets = mutableListOf<Long?>()
    override suspend fun readFile(environmentId: String, path: String, workingDirectory: String?, maxBytes: Long?): WorkspaceFilePayload {
        calls += Triple(environmentId, workingDirectory, path)
        budgets += maxBytes
        return contents[path] ?: error("Missing asset")
    }
    override suspend fun listEntries(environmentId: String, directory: String, workingDirectory: String?, maxEntries: Int): WorkspaceDirectoryPage =
        error("Bundling must not list directories")
    override suspend fun writeText(
        environmentId: String, canonicalPath: String, expectedSha256: String, bytes: ByteArray, submittedSha256: String,
    ): WorkspaceFileWriteResult = error("Bundling must not write files")
    override suspend fun openLocally(environmentId: String, path: String, workingDirectory: String?): WorkspaceOpenLocalResult =
        error("Bundling must not open local files")
}

private fun text(path: String, value: String, mime: String = "text/plain") =
    WorkspaceFilePayload(path, mime, WorkspaceFileKind.Text, value.encodeToByteArray().size.toLong(), textContent = value)

val htmlPreviewBundlerTest by testSuite {
    test("nested CSS and HTML assets follow each referencing directory without sending the HTML root") {
        runTest {
            val port = AssetPort(mapOf(
                "/root/docs/css/site.css" to text("/root/docs/css/site.css", """@import url("theme/inner.css"); body { color: teal; }"""),
                "/root/docs/css/theme/inner.css" to text("/root/docs/css/theme/inner.css", """@font-face { src: url(../font.woff2) }"""),
                "/root/docs/css/font.woff2" to WorkspaceFilePayload(
                    "/root/docs/css/font.woff2", "font/woff2", WorkspaceFileKind.UnsupportedBinary, 3, binaryContent = "abc".encodeToByteArray(),
                ),
                "/root/picture.svg" to text("/root/picture.svg", "<svg/>", "image/svg+xml"),
                "/root/docs/main.js" to text("/root/docs/main.js", "document.title = 'Preview';"),
            ))
            val bundle = HtmlPreviewBundler.bundle("device-A", "/root", "/root/docs/index.html", """
                <!doctype html><link rel=stylesheet href=css/site.css><script defer src="main.js"></script>
                <style>.photo { background-image: url(../picture.svg) }</style>
                <img src="../picture.svg" style="background: url('../picture.svg')">
                <source src='../picture.svg'>
                <!-- <img src="ignored.png"> -->
            """.trimIndent(), port)
            assertEquals(listOf(
                "/root/docs/css/site.css", "/root/docs/css/theme/inner.css", "/root/docs/css/font.woff2",
                "/root/docs/main.js", "/root/picture.svg",
            ), port.calls.map { it.third })
            assertTrue(port.calls.all { it.first == "device-A" && it.second == null })
            assertTrue(bundle.warnings.isEmpty(), bundle.warnings.toString())
            assertTrue(bundle.srcdoc.startsWith("""<!doctype html><meta http-equiv="Content-Security-Policy""""))
            assertContains(bundle.srcdoc, "connect-src 'none'; form-action 'none';")
            assertContains(bundle.srcdoc, "data:font/woff2;base64,YWJj")
            assertContains(bundle.srcdoc, "data:image/svg+xml;base64,PHN2Zy8+")
            assertContains(bundle.srcdoc, "<script defer src=\"data:text/javascript;base64,")
        }
    }

    test("external and escaping references cause warnings but never fetch or navigate") {
        runTest {
            val port = AssetPort(mapOf("/root/linked.svg" to text("/outside/linked.svg", "<svg/>", "image/svg+xml")))
            val bundle = HtmlPreviewBundler.bundle("device", "/root", "/root/index.html", """
                <base href="https://example.invalid/"><meta http-equiv=refresh content="0;url=https://example.invalid/">
                <img src="../../escape.png"><img src="/outside/picture.svg"><img src="%2e%2e/escape.png"><img src="//example.invalid/image.png">
                <link rel="stylesheet" href="file:/tmp/styles.css"><link rel="stylesheet" href="file:///root/styles.css">
                <img src="file:///root/picture.svg"><script src=javascript:ignored></script>
                <a href="https://example.invalid/" ping="https://example.invalid/ping">blocked</a><a href="#section">allowed</a>
                <img src="missing.png"><img src="linked.svg">
            """.trimIndent(), port)
            assertEquals(listOf(Triple<String, String?, String>("device", null, "/root/missing.png"), Triple<String, String?, String>("device", null, "/root/linked.svg")), port.calls)
            assertTrue(bundle.warnings.any { "outside" in it && "escape.png" in it })
            assertTrue(bundle.warnings.any { "missing.png" in it && "Missing asset" in it })
            assertTrue(bundle.warnings.any { "linked.svg" in it && "canonical asset path" in it })
            assertFalse("data:image/svg+xml" in bundle.srcdoc)
            assertFalse("https://example.invalid" in bundle.srcdoc)
            assertContains(bundle.srcdoc, """href="#section"""")
        }
    }

    test("CSS import cycles do not recurse and asset counts and bytes are enforced independently") {
        runTest {
            val port = AssetPort(mapOf(
                "/root/a.css" to text("/root/a.css", "@import 'b.css'; a {}"),
                "/root/b.css" to text("/root/b.css", "@import 'a.css'; b {}"),
                "/root/script.js" to text("/root/script.js", "alert('large');"),
            ))
            val css = HtmlPreviewBundler.bundle("d", "/root", "/root/index.html",
                """<link rel=stylesheet href=a.css><script src=script.js></script>""", port, maxAssets = 2)
            assertEquals(listOf("/root/a.css", "/root/b.css"), port.calls.map { it.third })
            assertTrue(css.warnings.any { "cycle" in it })
            assertTrue(css.warnings.any { "count limit" in it })
            val bounded = HtmlPreviewBundler.bundle("d", "/root", "/root/index.html",
                """<script src=script.js></script><img src=unused.png>""", port, maxBytes = 4)
            assertEquals(4L, port.budgets.last())
            assertEquals("/root/script.js", port.calls.last().third)
            assertTrue(bounded.warnings.any { "remaining byte budget" in it })
            assertFalse("data:text/javascript" in bounded.srcdoc)
        }
    }

    test("explicit conversation links resolve local paths outside the originating workspace") {
        assertEquals("/repo/docs/a b.md", resolveWorkspaceFileReference("/repo", "./docs/a%20b.md#section"))
        assertEquals("/repo/a.kt", resolveWorkspaceFileReference("/repo", "/repo/a.kt?view=raw"))
        assertEquals("C:\\Repo\\docs\\a.md", resolveWorkspaceFileReference("C:\\Repo", "docs/a.md"))
        assertEquals("/repo-other/a.kt", resolveWorkspaceFileReference("/repo", "/repo-other/a.kt"))
        assertEquals("/other/a.kt", resolveWorkspaceFileReference("/repo", "../other/a.kt"))
        assertNull(resolveWorkspaceFileReference("/repo", "https://example.invalid/a.kt"))
        assertNull(resolveWorkspaceFileReference("/repo", "a%2fb.md"))
    }

    test("conversation links accept hostless file URIs and reject malformed or remote forms") {
        val root = "/Users/stream/ACodeSpace/push/BuildKodex"
        assertEquals(
            "$root/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md",
            resolveWorkspaceFileReference(
                root,
                "file:///Users/stream/ACodeSpace/push/BuildKodex/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md",
            ),
        )
        assertEquals(
            "$root/Kodex/settings.gradle.kts",
            resolveWorkspaceFileReference(
                root,
                "file:///Users/stream/ACodeSpace/push/BuildKodex/Kodex/settings.gradle.kts#L69-L71",
            ),
        )
        assertEquals("/repo/docs/a b.md", resolveWorkspaceFileReference("/repo", "FILE:///repo/docs/a%20b.md?view=raw#L10-L20"))
        assertEquals("/repo/a.md", resolveWorkspaceFileReference("/repo", "file:///repo/docs/../a.md#L1"))
        assertEquals("/tmp/a.md", resolveWorkspaceFileReference("/repo", "file:///tmp/a.md"))
        assertEquals("C:\\Repo\\docs\\a b.md", resolveWorkspaceFileReference("C:\\Repo", "file:///C:/Repo/docs/a%20b.md#L5"))
        assertEquals("C:\\Repo\\docs\\a.md", resolveWorkspaceFileReference("C:\\Repo", "file:///C%3A/Repo/docs/a.md"))
        assertEquals("D:\\Artifacts\\a.md", resolveWorkspaceFileReference("C:\\Repo", "file:///D:/Artifacts/a.md"))
        assertNull(resolveWorkspaceFileReference("C:\\Repo", "\\/server/share/a.md"))
        listOf(
            "file://remote-host/repo/a.md",
            "file://localhost/repo/a.md",
            "file:////server/share/a.md",
            "file:/repo/a.md",
            "file:docs/a.md",
            "file:///",
            "file:///repo",
            "file:///repo/",
            "file:///repo/../../etc/passwd",
            "file:///repo/a%2fb.md",
            "file:///repo/a%5cb.md",
            "file:///repo/a%00b.md",
            "file:///repo/%ZZ.md",
            "file:///repo/a\\b.md",
        ).forEach { invalid ->
            assertNull(resolveWorkspaceFileReference("/repo", invalid), invalid)
        }
        assertNull(resolveWorkspaceFileReference("C:\\Repo", "file:///repo/a.md"))
    }
}
