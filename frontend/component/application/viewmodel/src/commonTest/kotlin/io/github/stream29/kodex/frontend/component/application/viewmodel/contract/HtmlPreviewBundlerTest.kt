package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.test.*

private data class TestEnv(
    val id: String,
    val name: String,
    val platform: OsPlatform,
)

private fun List<TestEnv>.resolve(
    defaultEnvId: String,
    baseDirectory: String,
    reference: String,
): EnvironmentFileLocation? = resolveEnvironmentFileReference(
    environments = this,
    defaultEnvironmentId = defaultEnvId,
    baseDirectory = baseDirectory,
    reference = reference,
    environmentId = TestEnv::id,
    displayName = TestEnv::name,
    osPlatform = TestEnv::platform,
)

val htmlPreviewBundlerTest by testSuite {
    val linux = TestEnv("env-linux", "linux-box", OsPlatform.Linux)
    val mac = TestEnv("env-mac", "macbook", OsPlatform.Macos)
    val win = TestEnv("env-win", "win11", OsPlatform.Windows)
    val catalog = listOf(linux, mac, win)

    test("explicit conversation links resolve local paths outside the originating workspace") {
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/docs/a b.md"),
            catalog.resolve("env-linux", "/repo", "./docs/a%20b.md#section"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/a.kt"),
            catalog.resolve("env-linux", "/repo", "/repo/a.kt?view=raw"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Repo\\docs\\a.md"),
            catalog.resolve("env-win", "C:\\Repo", "docs/a.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo-other/a.kt"),
            catalog.resolve("env-linux", "/repo", "/repo-other/a.kt"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/other/a.kt"),
            catalog.resolve("env-linux", "/repo", "../other/a.kt"),
        )
        assertNull(catalog.resolve("env-linux", "/repo", "https://example.invalid/a.kt"))
        assertNull(catalog.resolve("env-linux", "/repo", "a%2fb.md"))
    }

    test("conversation links accept hostless file URIs and reject malformed or remote forms") {
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/docs/a b.md"),
            catalog.resolve("env-linux", "/repo", "FILE:///repo/docs/a%20b.md?view=raw#L10-L20"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/a.md"),
            catalog.resolve("env-linux", "/repo", "file:///repo/docs/../a.md#L1"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/tmp/a.md"),
            catalog.resolve("env-linux", "/repo", "file:///tmp/a.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Repo\\docs\\a b.md"),
            catalog.resolve("env-win", "C:\\Repo", "file:///C:/Repo/docs/a%20b.md#L5"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Repo\\docs\\a.md"),
            catalog.resolve("env-win", "C:\\Repo", "file:///C%3A/Repo/docs/a.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "D:\\Artifacts\\a.md"),
            catalog.resolve("env-win", "C:\\Repo", "file:///D:/Artifacts/a.md"),
        )
        assertNull(catalog.resolve("env-win", "C:\\Repo", "\\/server/share/a.md"))
        // Even if an environment is named "file", file: prefixes never match as an environment name.
        val withFileNamedEnv = catalog + TestEnv("env-file", "file", OsPlatform.Linux)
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
            "file:///~/secret.png",
            "file:///~",
            "file:///%7E/secret.png",
        ).forEach { invalid ->
            assertNull(withFileNamedEnv.resolve("env-linux", "/repo", invalid), invalid)
        }
        assertEquals(
            EnvironmentFileLocation("env-linux", "/tmp/local.png"),
            withFileNamedEnv.resolve("env-linux", "/repo", "file:///tmp/local.png"),
        )
        assertNull(catalog.resolve("env-win", "C:\\Repo", "file:///repo/a.md"))
    }

    test("line numbers strip before percent-decoding while %3A survives as literal colon on POSIX") {
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/Main.kt"),
            catalog.resolve("env-linux", "/repo", "Main.kt:42"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/docs/a:42.md"),
            catalog.resolve("env-linux", "/repo", "docs/a%3A42.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/docs/a:42"),
            catalog.resolve("env-linux", "/repo", "docs/a%3A42:99"),
        )
        assertEquals(
            EnvironmentFileLocation("env-mac", "/tmp/pic:10.png"),
            catalog.resolve("env-linux", "/repo", "macbook:/tmp/pic%3A10.png:25"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Repo\\Main.kt"),
            catalog.resolve("env-linux", "/repo", "win11:C:/Repo/Main.kt:12"),
        )
        assertNull(catalog.resolve("env-linux", "/repo", "tel:12345"))
        assertNull(catalog.resolve("env-linux", "/repo", "http:80"))
        assertNull(catalog.resolve("env-win", "C:\\Repo", "docs/a%3A42.md"))
    }

    test("Home-anchored ~/ paths preserve ~ for daemon expansion, normalize separators, and support ~ baseDirectory") {
        assertEquals(
            EnvironmentFileLocation("env-linux", "~/media/generated/1/img.png"),
            catalog.resolve("env-linux", "/repo", "~/media/./generated/sub/../1/img.png#preview"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "~\\Pictures\\shot 1.png"),
            catalog.resolve("env-win", "C:\\Repo", "~/Pictures/shot%201.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "~\\Pictures\\shot.png"),
            catalog.resolve("env-win", "C:\\Repo", "~\\Pictures\\sub\\..\\shot.png"),
        )
        // Base directory "~" still admits absolute, file:///, cross-env, and ~/ paths, while rejecting relative ones.
        assertEquals(
            EnvironmentFileLocation("env-linux", "/tmp/out.png"),
            catalog.resolve("env-linux", "~", "/tmp/out.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/tmp/out.png"),
            catalog.resolve("env-linux", "~", "file:///tmp/out.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "~/docs/a.md"),
            catalog.resolve("env-linux", "~", "~/docs/a.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Users\\me\\a.png"),
            catalog.resolve("env-linux", "~", "win11:C:/Users/me/a.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "~\\Downloads\\a.png"),
            catalog.resolve("env-linux", "~", "win11:~/Downloads/a.png"),
        )
        assertNull(catalog.resolve("env-linux", "~", "relative/a.png"))

        // Reject bare ~, ~/, ~user/..., lexical escape above ~, and Windows backslash on POSIX.
        listOf("~", "~/", "~/.", "~/./", "~/../secret.png", "~user/a.png", "~\\a.png").forEach { invalid ->
            assertNull(catalog.resolve("env-linux", "/repo", invalid), invalid)
        }
        listOf("~", "~/", "~\\", "~/.", "~\\..", "~user\\a.png").forEach { invalid ->
            assertNull(catalog.resolve("env-win", "C:\\Repo", invalid), invalid)
        }
    }

    test("cross-environment <env_name>:<path> enforces unique displayName match, platform, and path anchor rules") {
        // Same environment matched explicitly by name allows relative, absolute, and ~/.
        assertEquals(
            EnvironmentFileLocation("env-linux", "/repo/docs/a.md"),
            catalog.resolve("env-linux", "/repo", "linux-box:docs/a.md"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "/tmp/a.png"),
            catalog.resolve("env-linux", "/repo", "linux-box:/tmp/a.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-linux", "~/a.png"),
            catalog.resolve("env-linux", "/repo", "linux-box:~/a.png"),
        )

        // Cross environment admits absolute and Home-anchored paths, rejects relative paths and wrong platform.
        assertEquals(
            EnvironmentFileLocation("env-mac", "/Users/dev/chart.png"),
            catalog.resolve("env-linux", "/repo", "macbook:/Users/dev/chart.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-mac", "~/Desktop/chart.png"),
            catalog.resolve("env-linux", "/repo", "macbook:~/Desktop/chart.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "C:\\Users\\me\\pic.png"),
            catalog.resolve("env-linux", "/repo", "win11:C:\\Users\\me\\pic.png"),
        )
        assertEquals(
            EnvironmentFileLocation("env-win", "~\\Desktop\\pic.png"),
            catalog.resolve("env-linux", "/repo", "win11:~\\Desktop\\pic.png"),
        )
        assertNull(catalog.resolve("env-linux", "/repo", "macbook:relative.png"))
        assertNull(catalog.resolve("env-linux", "/repo", "macbook:./relative.png"))
        assertNull(catalog.resolve("env-linux", "/repo", "win11:relative.png"))
        assertNull(catalog.resolve("env-linux", "/repo", "win11:/etc/passwd"))
        assertNull(catalog.resolve("env-linux", "/repo", "macbook:C:\\Repo\\a.png"))

        // Reject unknown names, ID fallback, wrong capitalization, ambiguous duplicate names, and reserved URI schemes.
        assertNull(catalog.resolve("env-linux", "/repo", "unknown:/tmp/a.png"))
        assertNull(catalog.resolve("env-linux", "/repo", "env-mac:/tmp/a.png"))
        assertNull(catalog.resolve("env-linux", "/repo", "MacBook:/tmp/a.png"))
        val ambiguous = listOf(
            TestEnv("env-1", "shared", OsPlatform.Linux),
            TestEnv("env-2", "shared", OsPlatform.Macos),
        )
        assertNull(ambiguous.resolve("env-1", "/repo", "shared:/tmp/a.png"))
        val reservedNames = listOf(
            TestEnv("env-http", "https", OsPlatform.Linux),
            TestEnv("env-data", "data", OsPlatform.Linux),
            TestEnv("env-media", "kodex-media", OsPlatform.Linux),
            TestEnv("env-js", "javascript", OsPlatform.Linux),
            TestEnv("env-mail", "mailto", OsPlatform.Linux),
        )
        listOf(
            "https:/tmp/a.png",
            "data:/tmp/a.png",
            "kodex-media:/tmp/a.png",
            "javascript:/tmp/a.png",
            "mailto:/tmp/a.png",
        ).forEach { ref ->
            assertNull(reservedNames.resolve("env-linux", "/repo", ref), ref)
        }
    }

    test("Html preview asset reads admit only same-environment relative references strictly inside the root") {
        val root = assertNotNull(EnvironmentPath.parse("/repo"))

        assertEquals(
            "/repo/sub/style.css",
            HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "style.css"),
        )
        assertEquals(
            "/repo/shared.css",
            HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "../shared.css"),
        )
        // Lexical containment admits the requested name; canonical containment is checked after reading.
        assertEquals(
            "/repo/sub/symlink.png",
            HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "symlink.png"),
        )

        // No root means no asset read; absolute, Home, file URI, cross-environment, and escapes are rejected.
        assertNull(HtmlPreviewBundler.resolveAssetReference(null, "/repo/sub/index.html", "style.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", ".."))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "../../etc/passwd"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "/etc/hosts"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "~/secret.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "~\\secret.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "file:///repo/sub/style.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "env-linux:style.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "macbook:/repo/sub/style.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo/sub/index.html", "win11:C:/secret.png"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/outside/index.html", "style.css"))
        assertNull(HtmlPreviewBundler.resolveAssetReference(root, "/repo", "style.css"))
    }

    test("Html preview payloads require the canonical path to remain inside the bundle root") {
        val root = assertNotNull(EnvironmentPath.parse("/repo"))
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        fun payload(canonicalPath: String) = EnvironmentFilePayload(
            canonicalPath = canonicalPath,
            mimeType = "image/png",
            kind = EnvironmentFileKind.Image,
            sizeBytes = pngBytes.size.toLong(),
            binaryContent = pngBytes,
        )

        val admitted = HtmlPreviewBundler.admitAssetPayload(root, payload("/repo/sub/ok.png"), requestedBytes = 4)
        assertTrue(admitted.admitted)
        assertNull(admitted.rejection)

        // /repo/sub/symlink.png passes lexical admission, but the read result may resolve outside the root.
        for (canonicalPath in listOf(
            "/outside/secret.png",
            "/repo-other/ok.png",
            "/repo/../etc/passwd",
            "relative.png",
        )) {
            val rejected = HtmlPreviewBundler.admitAssetPayload(root, payload(canonicalPath), requestedBytes = 4)
            assertFalse(rejected.admitted, canonicalPath)
            assertEquals(
                HtmlPreviewBundler.AssetPayloadRejection.CanonicalOutsideRoot,
                rejected.rejection,
                canonicalPath,
            )
        }

        val unrooted = HtmlPreviewBundler.admitAssetPayload(null, payload("/repo/sub/ok.png"), requestedBytes = 4)
        assertEquals(HtmlPreviewBundler.AssetPayloadRejection.CanonicalOutsideRoot, unrooted.rejection)
    }

    test("HP03 prefix splitting places CSP and no-referrer after prologue and before hoisted html/head attributes in order") {
        var restoreReads = 0
        val compiledBody = "(()=>{/*compiled-preview-head*/})();"
        val input = "\uFEFF<!--lead-->&#x20;<!DOCTYPE html><!--gap--><html lang=\"en\" style=\"color:red\" onclick=\"h()\">" +
            "<head data-k=\"1\" style=\"margin:0\" onload=\"a(&quot;1&quot;)\" style=\"padding:1px\"><title>T</title></head><body>ok</body></html>"

        val out = HtmlPreviewBundler.injectPreviewPolicy(input) {
            restoreReads++
            compiledBody
        }

        assertEquals(1, restoreReads)
        val metaTag = """<meta http-equiv="Content-Security-Policy" content="${HtmlPreviewBundler.CSP}"><meta name="referrer" content="no-referrer">"""
        val expectedPrefix = "\uFEFF<!--lead-->&#x20;<!DOCTYPE html><!--gap--><html lang=\"en\"><head data-k=\"1\">"
        val expectedHtmlMerge = "<html style=\"color:red\" onclick=\"h()\">"
        val expectedHeadRestore = "<template><div style=\"margin:0\" onload=\"a(&quot;1&quot;)\" style=\"padding:1px\"></div></template>" +
            "<script>$compiledBody</script>"
        assertEquals(expectedPrefix + metaTag + expectedHtmlMerge + expectedHeadRestore + "<title>T</title></head><body>ok</body></html>", out)
        val doctypeIdx = out.indexOf("<!DOCTYPE html>")
        val metaIdx = out.indexOf(metaTag)
        val htmlHoistIdx = out.indexOf(expectedHtmlMerge)
        val headTemplateIdx = out.indexOf("<template><div")
        val restoreScriptIdx = out.indexOf("<script>$compiledBody</script>")
        val titleIdx = out.indexOf("<title>T</title>")
        assertTrue(doctypeIdx < metaIdx && metaIdx < htmlHoistIdx && htmlHoistIdx < headTemplateIdx && headTemplateIdx < restoreScriptIdx && restoreScriptIdx < titleIdx)
    }

    test("HP03 prefix splitting skips reading head restore script when head has no active attributes and preserves body") {
        var restoreReads = 0
        val input = "<!doctype html><html style=\"background:#000\"><head><title>Plain</title></head><body>__NONCE__</script></body></html>"
        val out = HtmlPreviewBundler.injectPreviewPolicy(input) {
            restoreReads++
            error("headRestoreScript must not be read when head has no hoisted attributes")
        }
        assertEquals(0, restoreReads)
        assertTrue(out.contains("<html style=\"background:#000\">"))
        assertFalse(out.contains("<template>"))
        assertTrue(out.endsWith("<title>Plain</title></head><body>__NONCE__</script></body></html>"))
    }

    test("HP03 rejects blank, tag-wrapped, and U1 dangerous markers in head restore script") {
        val doc = "<!doctype html><html><head onload=\"x()\"></head><body></body></html>"
        for (bad in listOf(
            "",
            "   \n\t ",
            "alert(1)</script><script>x()",
            "alert(1)</ScRiPt>",
            "/*<!--*/void 0;",
            "void 0;\r\n",
            "void 0;\u0000",
            "<script>void 0;</script>",
            "  <SCRIPT>void 0;",
        )) {
            assertFailsWith<IllegalArgumentException>(bad) {
                HtmlPreviewBundler.injectPreviewPolicy(doc) { bad }
            }
        }
    }
}
