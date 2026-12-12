package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private class AssetPort(private val contents: Map<String, WorkspaceFilePayload>) : WorkspaceFilesPort {
    val calls = mutableListOf<Triple<String, String, String>>()
    val budgets = mutableListOf<Long?>()
    override suspend fun readFile(environmentId: String, rootDirectory: String, path: String, maxBytes: Long?): WorkspaceFilePayload {
        calls += Triple(environmentId, rootDirectory, path)
        budgets += maxBytes
        return contents[path] ?: error("Missing asset")
    }
    override suspend fun listEntries(environmentId: String, rootDirectory: String, directory: String, maxEntries: Int): WorkspaceDirectoryPage =
        error("Bundling must not list directories")
    override suspend fun openLocally(environmentId: String, rootDirectory: String, path: String): WorkspaceOpenLocalResult =
        error("Bundling must not open local files")
}

private fun text(path: String, value: String, mime: String = "text/plain") =
    WorkspaceFilePayload(path, mime, WorkspaceFileKind.Text, value.encodeToByteArray().size.toLong(), textContent = value)

val htmlPreviewBundlerTest by testSuite {
    test("nested CSS and HTML assets follow each referencing directory and retain one device and root") {
        runTest {
            val port = AssetPort(mapOf(
                "/root/docs/css/site.css" to text("/root/docs/css/site.css", """@import url("theme/inner.css"); body { color: teal; }"""),
                "/root/docs/css/theme/inner.css" to text("/root/docs/css/theme/inner.css", """@font-face { src: url(../font.woff2) }"""),
                "/root/docs/css/font.woff2" to WorkspaceFilePayload(
                    "/root/docs/css/font.woff2", "font/woff2", WorkspaceFileKind.UnsupportedBinary, 3, dataBase64 = "YWJj",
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
            assertTrue(port.calls.all { it.first == "device-A" && it.second == "/root" })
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
            val port = AssetPort(emptyMap())
            val bundle = HtmlPreviewBundler.bundle("device", "/root", "/root/index.html", """
                <base href="https://example.invalid/"><meta http-equiv=refresh content="0;url=https://example.invalid/">
                <img src="../../escape.png"><img src="%2e%2e/escape.png"><img src="//example.invalid/image.png">
                <link rel="stylesheet" href="file:/tmp/styles.css"><script src=javascript:ignored></script>
                <a href="https://example.invalid/" ping="https://example.invalid/ping">blocked</a><a href="#section">allowed</a>
                <img src="missing.png">
            """.trimIndent(), port)
            assertEquals(listOf(Triple("device", "/root", "/root/missing.png")), port.calls)
            assertTrue(bundle.warnings.any { "outside" in it && "escape.png" in it })
            assertTrue(bundle.warnings.any { "missing.png" in it && "Missing asset" in it })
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

    test("conversation links accept rooted local paths and never cross the originating workspace") {
        assertEquals("/repo/docs/a b.md", resolveWorkspaceFileReference("/repo", "./docs/a%20b.md#section"))
        assertEquals("/repo/a.kt", resolveWorkspaceFileReference("/repo", "/repo/a.kt?view=raw"))
        assertEquals("C:\\Repo\\docs\\a.md", resolveWorkspaceFileReference("C:\\Repo", "docs/a.md"))
        assertNull(resolveWorkspaceFileReference("/repo", "/repo-other/a.kt"))
        assertNull(resolveWorkspaceFileReference("/repo", "../a.kt"))
        assertNull(resolveWorkspaceFileReference("/repo", "https://example.invalid/a.kt"))
        assertNull(resolveWorkspaceFileReference("/repo", "a%2fb.md"))
    }
}
