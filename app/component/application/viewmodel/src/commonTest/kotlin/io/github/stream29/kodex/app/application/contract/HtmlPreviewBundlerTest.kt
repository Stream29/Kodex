package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val htmlPreviewBundlerTest by testSuite {
    test("explicit conversation links resolve local paths outside the originating workspace") {
        assertEquals("/repo/docs/a b.md", resolveEnvironmentFileReference("/repo", "./docs/a%20b.md#section"))
        assertEquals("/repo/a.kt", resolveEnvironmentFileReference("/repo", "/repo/a.kt?view=raw"))
        assertEquals("C:\\Repo\\docs\\a.md", resolveEnvironmentFileReference("C:\\Repo", "docs/a.md"))
        assertEquals("/repo-other/a.kt", resolveEnvironmentFileReference("/repo", "/repo-other/a.kt"))
        assertEquals("/other/a.kt", resolveEnvironmentFileReference("/repo", "../other/a.kt"))
        assertNull(resolveEnvironmentFileReference("/repo", "https://example.invalid/a.kt"))
        assertNull(resolveEnvironmentFileReference("/repo", "a%2fb.md"))
    }

    test("conversation links accept hostless file URIs and reject malformed or remote forms") {
        assertEquals("/repo/docs/a b.md", resolveEnvironmentFileReference("/repo", "FILE:///repo/docs/a%20b.md?view=raw#L10-L20"))
        assertEquals("/repo/a.md", resolveEnvironmentFileReference("/repo", "file:///repo/docs/../a.md#L1"))
        assertEquals("/tmp/a.md", resolveEnvironmentFileReference("/repo", "file:///tmp/a.md"))
        assertEquals("C:\\Repo\\docs\\a b.md", resolveEnvironmentFileReference("C:\\Repo", "file:///C:/Repo/docs/a%20b.md#L5"))
        assertEquals("C:\\Repo\\docs\\a.md", resolveEnvironmentFileReference("C:\\Repo", "file:///C%3A/Repo/docs/a.md"))
        assertEquals("D:\\Artifacts\\a.md", resolveEnvironmentFileReference("C:\\Repo", "file:///D:/Artifacts/a.md"))
        assertNull(resolveEnvironmentFileReference("C:\\Repo", "\\/server/share/a.md"))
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
            assertNull(resolveEnvironmentFileReference("/repo", invalid), invalid)
        }
        assertNull(resolveEnvironmentFileReference("C:\\Repo", "file:///repo/a.md"))
    }
}
