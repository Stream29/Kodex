package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val environmentFilesPathNormalizationTest by testSuite {
    test("root key normalization is idempotent across POSIX, Windows drive, UNC, and opaque roots") {
        val validCases = listOf(
            Triple("env-1", "/", EnvironmentFilesRootKey("env-1", "/")),
            Triple("  env-1  ", "/r/", EnvironmentFilesRootKey("env-1", "/r")),
            Triple("env-1", "/r/sub/.", EnvironmentFilesRootKey("env-1", "/r/sub")),
            Triple("env-1", "/r/a/../b/", EnvironmentFilesRootKey("env-1", "/r/b")),
            Triple("env-1", "  /r/sub/  ", EnvironmentFilesRootKey("env-1", "/r/sub")),
            Triple("env-1", "/r/a ", EnvironmentFilesRootKey("env-1", "/r/a ")),
            Triple("env-1", "/\\", EnvironmentFilesRootKey("env-1", "/")),
            Triple("env-1", "/\\ \\", EnvironmentFilesRootKey("env-1", "/")),
            Triple("env-win", "c:/", EnvironmentFilesRootKey("env-win", "C:\\")),
            Triple("env-win", "c:\\", EnvironmentFilesRootKey("env-win", "C:\\")),
            Triple("env-win", "c:/repo/", EnvironmentFilesRootKey("env-win", "C:\\repo")),
            Triple("env-win", "C:\\Repo\\sub\\..", EnvironmentFilesRootKey("env-win", "C:\\Repo")),
            Triple("env-win", "  d:/work/  ", EnvironmentFilesRootKey("env-win", "D:\\work")),
            Triple("env-unc", "\\\\server\\share", EnvironmentFilesRootKey("env-unc", "\\\\server\\share\\")),
            Triple("env-unc", "\\\\server\\share\\", EnvironmentFilesRootKey("env-unc", "\\\\server\\share\\")),
            Triple("env-unc", "//server/share/dir/", EnvironmentFilesRootKey("env-unc", "\\\\server\\share\\dir")),
            Triple("env-unc", "  \\\\server\\share\\dir\\  ", EnvironmentFilesRootKey("env-unc", "\\\\server\\share\\dir")),
            Triple("env-opaque", "opaque", EnvironmentFilesRootKey("env-opaque", "opaque")),
            Triple("env-opaque", "opaque\\ \\", EnvironmentFilesRootKey("env-opaque", "opaque")),
            Triple("env-opaque", "  opaque/ \\ / ", EnvironmentFilesRootKey("env-opaque", "opaque")),
            Triple("env-opaque", "opaque/sub\\ \\", EnvironmentFilesRootKey("env-opaque", "opaque/sub")),
        )

        for ((envId, rawRoot, expected) in validCases) {
            val normalized = normalizeEnvironmentFilesRootKey(envId, rawRoot)
            assertEquals(expected, normalized, "root($envId, $rawRoot)")
            val renormalized = normalizeEnvironmentFilesRootKey(
                assertNotNull(normalized).environmentId,
                normalized.rootDirectory,
            )
            assertEquals(normalized, renormalized, "idempotent root($envId, $rawRoot)")
        }

        val invalidCases = listOf(
            "" to "/r",
            "   " to "/r",
            "env-1" to "",
            "env-1" to "   ",
            "env-1" to "/r/\u0000a",
            "env-1" to "/r/a\nb",
            "env-1" to "/r/a\tb",
            "env-1" to "/r/a\u007Fb",
        )
        for ((envId, rawRoot) in invalidCases) {
            assertNull(normalizeEnvironmentFilesRootKey(envId, rawRoot), "invalid root($envId, $rawRoot)")
        }
    }

    test("expanded path normalization is idempotent and invariant to root normalization") {
        val rawRootsAndPaths = listOf(
            EnvironmentFilesRootKey("  env-posix ", "  /r/sub/..  ") to listOf(
                "/r/a",
                "/r/a/",
                "/r/a/./b/c/..",
                "  /r/a/b/  ",
                "/r/a\\b/",
                "/r/a\\b\\ \\",
                "/r/a ",
                "/r",
                "/r/",
                "/r/..\\",
                "/r/..\\ \\",
                "/r/..\\ \\ \\",
                "/r/a/..\\",
                "/\\",
                "/r/../..",
            ),
            EnvironmentFilesRootKey("env-root", "/\\ \\") to listOf(
                "/a",
                "/a/b/",
                "/a\\b/",
                "/a ",
                "/",
                "/\\",
                "/..",
                "/a/..",
            ),
            EnvironmentFilesRootKey("env-win", "  c:/Repo/sub/..  ") to listOf(
                "c:/repo/a/",
                "C:\\Repo\\a\\b\\",
                "  c:\\repo\\a\\b\\  ",
                "C:\\Repo",
                "c:/repo/",
                "C:\\Repo\\..",
                "C:\\Repo\\..\\..",
                "C:\\Repo\\..\\ \\",
                "D:\\Repo\\a",
            ),
            EnvironmentFilesRootKey("env-unc", "  //server/share/proj/  ") to listOf(
                "\\\\SERVER\\Share\\proj\\sub\\",
                "//server/share/proj/a/./b",
                "\\\\server\\share\\proj",
                "\\\\server\\share\\proj\\..",
                "\\\\server\\share\\proj\\..\\..",
            ),
            EnvironmentFilesRootKey("env-opaque", "  opaque\\ \\  ") to listOf(
                "opaque/sub\\ \\",
                "opaque\\sub/ \\",
                "opaque/sub/deep",
                "opaque",
                "opaque/",
                "opaque\\ \\",
                "opaque-other/sub",
                "other/sub",
            ),
        )

        for ((rawRoot, rawPaths) in rawRootsAndPaths) {
            val normalizedRoot = assertNotNull(
                normalizeEnvironmentFilesRootKey(rawRoot.environmentId, rawRoot.rootDirectory),
                "rawRoot=$rawRoot",
            )
            for (rawPath in rawPaths) {
                val viaRawRoot = normalizeEnvironmentFileExpandedPath(rawRoot, rawPath)
                val viaNormalizedRoot = normalizeEnvironmentFileExpandedPath(normalizedRoot, rawPath)
                assertEquals(
                    viaNormalizedRoot,
                    viaRawRoot,
                    "root normalization invariance for rawRoot=$rawRoot rawPath=$rawPath",
                )
                if (viaNormalizedRoot != null) {
                    val secondPass = normalizeEnvironmentFileExpandedPath(normalizedRoot, viaNormalizedRoot)
                    assertEquals(
                        viaNormalizedRoot,
                        secondPass,
                        "idempotency for root=$normalizedRoot path=$rawPath -> $viaNormalizedRoot",
                    )
                }
            }
        }
    }

    test("strict descendant and fixed-point boundaries match expected outputs and reject invalid paths") {
        val posixRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-posix", "/r"))
        assertEquals("/r/a", normalizeEnvironmentFileExpandedPath(posixRoot, "/r/a"))
        assertEquals("/r/a/b", normalizeEnvironmentFileExpandedPath(posixRoot, "/r/a/b/"))
        assertEquals("/r/a/b", normalizeEnvironmentFileExpandedPath(posixRoot, "  /r/a/./b/  "))
        assertEquals("/r/a\\b", normalizeEnvironmentFileExpandedPath(posixRoot, "/r/a\\b/"))
        assertEquals("/r/a\\b", normalizeEnvironmentFileExpandedPath(posixRoot, "/r/a\\b\\ \\"))
        assertEquals("/r/a ", normalizeEnvironmentFileExpandedPath(posixRoot, "/r/a "))
        listOf(
            "",
            "   ",
            "/r",
            "/r/",
            "/r/.",
            "/r/a/..",
            "/r-other/a",
            "/",
            "/other",
            "/r/..",
            "/r/../..",
            "/r/..\\",
            "/r/..\\ \\",
            "/r/..\\ \\ \\",
            "/r/a/..\\",
            "/\\",
            "/r/\u0000a",
            "/r/a\nb",
            "/r/a\u001Bb",
            "/r/a\u007Fb",
        ).forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(posixRoot, rejected), "posix rejected: $rejected")
        }

        val posixSlashRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-posix", "/"))
        assertEquals("/a", normalizeEnvironmentFileExpandedPath(posixSlashRoot, "/a/"))
        assertEquals("/a\\b", normalizeEnvironmentFileExpandedPath(posixSlashRoot, "/a\\b/"))
        assertEquals("/a ", normalizeEnvironmentFileExpandedPath(posixSlashRoot, "/a "))
        listOf("/", "/\\", "/\\ \\", "/..", "/a/..").forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(posixSlashRoot, rejected), "slash rejected: $rejected")
        }

        val winRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-win", "C:\\Repo"))
        assertEquals("C:\\repo\\sub", normalizeEnvironmentFileExpandedPath(winRoot, "c:/repo/sub/"))
        assertEquals("C:\\Repo\\a\\b", normalizeEnvironmentFileExpandedPath(winRoot, "  C:\\Repo\\a\\b\\  "))
        listOf(
            "C:\\Repo",
            "c:/repo/",
            "C:\\Repo\\..",
            "C:\\Repo\\..\\..",
            "C:\\Repo\\..\\ \\",
            "C:\\Repo-other\\sub",
            "D:\\Repo\\sub",
            "/r/sub",
        ).forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(winRoot, rejected), "win rejected: $rejected")
        }

        val winDriveRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-win", "c:\\"))
        assertEquals("C:\\sub", normalizeEnvironmentFileExpandedPath(winDriveRoot, "c:/sub/"))
        listOf("C:\\", "c:/", "C:\\..", "C:\\..\\").forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(winDriveRoot, rejected), "win drive rejected: $rejected")
        }

        val uncRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-unc", "\\\\server\\share\\proj"))
        assertEquals(
            "\\\\SERVER\\Share\\proj\\sub",
            normalizeEnvironmentFileExpandedPath(uncRoot, "//SERVER/Share/proj/sub/"),
        )
        listOf(
            "\\\\server\\share\\proj",
            "\\\\server\\share",
            "\\\\server\\share\\proj\\..",
            "\\\\server\\share\\proj\\..\\..",
        ).forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(uncRoot, rejected), "unc rejected: $rejected")
        }

        val opaqueRoot = assertNotNull(normalizeEnvironmentFilesRootKey("env-opaque", "opaque\\ \\"))
        assertEquals(EnvironmentFilesRootKey("env-opaque", "opaque"), opaqueRoot)
        assertEquals("opaque/sub", normalizeEnvironmentFileExpandedPath(opaqueRoot, "opaque/sub\\ \\"))
        assertEquals("opaque\\sub", normalizeEnvironmentFileExpandedPath(opaqueRoot, "opaque\\sub/ "))
        listOf(
            "opaque",
            "opaque/",
            "opaque\\ \\",
            "opaque-other/sub",
            "other/sub",
            "",
            "   ",
            "opaque/\u0000sub",
            "opaque/sub\n",
        ).forEach { rejected ->
            assertNull(normalizeEnvironmentFileExpandedPath(opaqueRoot, rejected), "opaque rejected: $rejected")
        }
    }
}
