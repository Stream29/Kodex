package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EnvironmentPathAndUrlTest {

    @Test
    fun identicalPathStringsAcrossTwoEnvironmentsRemainDistinct() {
        val envA = EnvironmentId("env-a")
        val envB = EnvironmentId("env-b")

        val keyA = SessionGroupKey(environmentId = envA, cwd = "/home/user/repo")
        val keyB = SessionGroupKey(environmentId = envB, cwd = "/home/user/repo")
        assertNotEquals(keyA, keyB)

        val pathA = EnvironmentPath(envA, "/home/user/repo", OsPlatform.Linux)
        val pathB = EnvironmentPath(envB, "/home/user/repo", OsPlatform.Linux)
        assertFalse(arePathsEquivalent(pathA, pathB))

        val sameEnvDifferentPlatform = EnvironmentPath(envA, "/home/user/repo", OsPlatform.Macos)
        assertFalse(arePathsEquivalent(pathA, sameEnvDifferentPlatform))
    }

    @Test
    fun posixNormalizationCollapsesSlashesResolvesDotAndPreservesTildeAndCase() {
        for (platform in listOf(OsPlatform.Linux, OsPlatform.Macos)) {
            assertEquals("/", normalizePathForPlatform("/", platform))
            assertEquals("/", normalizePathForPlatform("///./", platform))
            assertEquals("/home/user/Repo", normalizePathForPlatform("/home//user/./Repo/", platform))
            assertEquals("~/repo/sub", normalizePathForPlatform("~/./repo//sub/", platform))
            assertEquals("~", normalizePathForPlatform("~/", platform))
            assertEquals(".", normalizePathForPlatform("./.", platform))
            assertEquals("a/b", normalizePathForPlatform("./a//b/.", platform))

            assertFailsWith<IllegalArgumentException> {
                normalizePathForPlatform("/home/user/\u0000bad", platform)
            }
            assertFailsWith<IllegalArgumentException> {
                normalizePathForPlatform("   ", platform)
            }
        }

        val env = EnvironmentId("env-posix")
        assertTrue(
            arePathsEquivalent(
                EnvironmentPath(env, "/home//user/./Repo/", OsPlatform.Linux),
                EnvironmentPath(env, "/home/user/Repo", OsPlatform.Linux),
            ),
        )
        assertFalse(
            arePathsEquivalent(
                EnvironmentPath(env, "/home/user/Repo", OsPlatform.Linux),
                EnvironmentPath(env, "/home/user/repo", OsPlatform.Linux),
            ),
        )
        assertFalse(
            arePathsEquivalent(
                EnvironmentPath(env, "/Users/Alice/Repo", OsPlatform.Macos),
                EnvironmentPath(env, "/Users/alice/repo", OsPlatform.Macos),
            ),
        )
    }

    @Test
    fun windowsNormalizationHandlesDrivesRootsUncAndCaseInsensitivity() {
        assertEquals("C:\\repo\\sub", normalizePathForPlatform("c:/repo/sub/", OsPlatform.Windows))
        assertEquals("C:\\", normalizePathForPlatform("c:/", OsPlatform.Windows))
        assertEquals("C:\\", normalizePathForPlatform("c:\\\\\\.\\", OsPlatform.Windows))
        assertEquals("C:repo\\sub", normalizePathForPlatform("c:repo/./sub/", OsPlatform.Windows))
        assertEquals("C:", normalizePathForPlatform("c:", OsPlatform.Windows))
        assertEquals("\\\\server\\share", normalizePathForPlatform("//server/share/", OsPlatform.Windows))
        assertEquals(
            "\\\\server\\share\\dir\\sub",
            normalizePathForPlatform("\\\\server\\\\share/./dir//sub\\", OsPlatform.Windows),
        )
        assertEquals("a\\b", normalizePathForPlatform("./a//b/.", OsPlatform.Windows))

        assertFailsWith<IllegalArgumentException> {
            normalizePathForPlatform("C:\\repo\\\u0000bad", OsPlatform.Windows)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentPath(EnvironmentId("env-win"), "C:\\bad\u0000path", OsPlatform.Windows)
        }

        val envWin = EnvironmentId("env-win")
        assertTrue(
            arePathsEquivalent(
                EnvironmentPath(envWin, "c:/Repo/./Sub/", OsPlatform.Windows),
                EnvironmentPath(envWin, "C:\\repo\\sub", OsPlatform.Windows),
            ),
        )
        assertTrue(
            arePathsEquivalent(
                EnvironmentPath(envWin, "//Server/Share/Dir/", OsPlatform.Windows),
                EnvironmentPath(envWin, "\\\\server\\share\\dir", OsPlatform.Windows),
            ),
        )
    }

    @Test
    fun remoteBackendUrlValidationEnforcesTlsAndRejectsLeakedCredentials() {
        // Valid TLS endpoints
        validateRemoteBackendUrl("https://kodex.example.com")
        validateRemoteBackendUrl("wss://kodex.example.com/agent/v1/connect")
        validateRemoteBackendUrl("https://kodex.example.com:8443/rpc/v1")
        validateRemoteBackendUrl("wss://[::1]:8443/agent/v1/connect")
        validateRemoteBackendUrl("https://kodex.example.com/rpc/v1?client=tui")

        // Plaintext rejected by default (including loopback)
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("http://kodex.example.com") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("ws://kodex.example.com/agent/v1/connect") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("http://localhost:8080") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("ws://127.0.0.1:8080/agent/v1/connect") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("ws://[::1]:8080/agent/v1/connect") }

        // Explicit loopback opt-in allows ONLY loopback hosts
        validateRemoteBackendUrl("http://localhost:8080", allowInsecureLoopback = true)
        validateRemoteBackendUrl("ws://127.0.0.1:8080/agent/v1/connect", allowInsecureLoopback = true)
        validateRemoteBackendUrl("ws://[::1]:8080/agent/v1/connect", allowInsecureLoopback = true)
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("http://192.168.1.50:8080", allowInsecureLoopback = true)
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("ws://kodex.example.com/agent/v1/connect", allowInsecureLoopback = true)
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("http://localhost.evil.com:8080", allowInsecureLoopback = true)
        }

        // Embedded credentials and query/fragment tokens always rejected
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("https://user:pass@kodex.example.com/rpc/v1")
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("wss://secret@kodex.example.com/agent/v1/connect")
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("wss://kodex.example.com/agent/v1/connect?token=secret")
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("https://kodex.example.com/rpc/v1?foo=1&ACCESS_TOKEN=abc")
        }
        assertFailsWith<IllegalArgumentException> {
            validateRemoteBackendUrl("https://kodex.example.com/rpc/v1#token=abc")
        }

        // Malformed URLs rejected
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("ftp://kodex.example.com") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("https://kodex.example.com:99999") }
        assertFailsWith<IllegalArgumentException> { validateRemoteBackendUrl("https://kodex.example.com /rpc") }
    }
}
