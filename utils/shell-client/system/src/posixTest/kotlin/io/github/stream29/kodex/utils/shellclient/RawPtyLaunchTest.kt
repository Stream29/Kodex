package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RawPtyLaunchTest {
    @Test
    fun launchesWithRealWorkingDirectoryAndUnboundedArgv() = runBlocking {
        ShellClient().use { client ->
            val session = client.start(RawProcessCommand("/bin/sh",
                listOf("-c", """printf '%s\n' "$(pwd -P)" "$@" """, "args", "one", "two words", "三", "four", "five"),
                Path("/"), tty = true))
            assertEquals(0, withTimeout(5_000) { session.exitCode.await() })
            assertEquals(listOf("/", "one", "two words", "三", "four", "five"),
                session.stdout.read().renderedBytes().decodeToString().trim().lines())
        }
    }

    @Test
    fun startupReportsExecAndChdirErrnoWithoutReturningASession() = runBlocking {
        ShellClient().use { client ->
            val missing = assertFailsWith<ProcessException> {
                withTimeout(2_000) { client.start(RawProcessCommand("/no-such-kodex-executable", tty = true)) }
            }
            assertTrue(missing.message.orEmpty().contains("ENOENT"))
            val notDir = assertFailsWith<ProcessException> {
                withTimeout(2_000) { client.start(RawProcessCommand("/bin/sh", workingDirectory = Path("/bin/sh"), tty = true)) }
            }
            assertTrue(notDir.message.orEmpty().contains("ENOTDIR"))
            val denied = assertFailsWith<ProcessException> {
                withTimeout(2_000) { client.start(RawProcessCommand("/bin", tty = true)) }
            }
            assertTrue(denied.message.orEmpty().contains("EACCES"))
        }
    }
}
