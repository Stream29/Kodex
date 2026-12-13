package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ResolvedShellProcessTest {
    @Test
    fun directPythonRetainsStdinPathUnicodeAndLineNumbers() = runBlocking {
        if (shellHostPlatform == ShellHostPlatform.Windows) return@runBlocking
        val python = requireShell(ShellKind.Python)
        ShellClient().use { client ->
            val session = client.launchShellCommand(python, """
                import sys
                assert sys.path[0] == ""
                print("α ' quoted", input())
                raise SystemExit(7)
            """.trimIndent(), tty = shellPtySupportedForTest)
            session.writeStdin("中文\n")
            assertEquals(7, awaitExit(session))
            assertTrue("α ' quoted 中文" in session.text())

            val failure = client.launchShellCommand(python, "# 1\n# 2\nraise ValueError('line')")
            assertEquals(1, awaitExit(failure))
            assertTrue("File \"<string>\", line 3" in failure.text(), failure.text())
        }
    }

    @Test
    fun largeDirectPythonScriptsLeaveNoTemporaryFiles() = runBlocking {
        if (shellHostPlatform == ShellHostPlatform.Windows) return@runBlocking
        val python = requireShell(ShellKind.Python)
        // Python opens an argv path in the large-plan runner; /proc is not needed to observe it.
        val base = createPrivateShellDirectory()
        val witness = Path(base, "path.txt")
        try {
            ShellClient().use { client ->
                val script = """
                    import inspect, sys
                    assert sys.path[0] == ''
                    with open('path.txt','w',encoding='utf-8') as witness:
                        witness.write(inspect.currentframe().f_back.f_locals['opened_path'])
                    print('large ✓')
                """.trimIndent() + "\n# " + "界".repeat(24_000)
                val session = client.launchShellCommand(
                    python, script, workingDirectory = base, tty = shellPtySupportedForTest,
                )
                assertEquals(0, awaitExit(session), session.text())
                withTimeout(10_000) { session.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
                val path = SystemFileSystem.source(witness).buffered().use { source ->
                    Path(source.readByteArray().decodeToString())
                }
                assertFalse(SystemFileSystem.exists(path))
                assertFalse(SystemFileSystem.exists(assertNotNull(path.parent)))
                assertTrue("large ✓" in session.text())
            }
        } finally {
            SystemFileSystem.delete(witness, mustExist = false)
            SystemFileSystem.delete(base)
        }
    }

    @Test
    fun opensBashStreamAndRunsLargeMultiHopPayloadWithoutEcho() = runBlocking {
        if (shellHostPlatform == ShellHostPlatform.Windows) return@runBlocking
        val bash = requireShell(ShellKind.Bash)
        ShellClient().use { client ->
            val first = bash.copy(hops = listOf(ResolvedShellHop(ShellKind.Bash,
                "export SLICE_ONE=first\nprintf 'setup-only-noise\\n'")))
            val single = client.launchShellCommand(
                first,
                "printf 'open:%s\\n' \"\$SLICE_ONE\"; exit 0",
                tty = shellPtySupportedForTest,
            )
            withTimeout(10_000) { single.awaitReady() }
            assertEquals(0, awaitExit(single))
            assertTrue("open:first" in single.text(), single.text())
            assertFalse("setup-only-noise" in single.text())

            val multi = first.copy(hops = first.hops + ResolvedShellHop(ShellKind.Bash, "export SLICE_TWO=second"))
            val script = "# " + "界".repeat(7_000) + "\nprintf 'value:%s:%s\\n' \"\$SLICE_ONE\" \"\$SLICE_TWO\"\n"
            val session = client.launchShellCommand(multi, script, tty = shellPtySupportedForTest)
            withTimeout(15_000) { session.awaitReady() }
            assertEquals(0, awaitExit(session), session.text())
            assertEquals(listOf("value:first:second"), session.text().trim().lines().filterNot { it == "exit" })
        }
    }

    @Test
    fun sshHopRelaysLargeFramesWithoutEchoWhenConfigured() = runBlocking {
        val ssh = environmentVariable("KODEX_TEST_SSH_HOP") ?: return@runBlocking
        val bash = requireShell(ShellKind.Bash)
        val shell = bash.copy(hops = listOf(ResolvedShellHop(ShellKind.Bash, "exec $ssh /bin/bash")))
        ShellClient().use { client ->
            val command = "# " + "界".repeat(7_000) + "\nprintf 'loopback-ok\\n'"
            val session = client.launchShellCommand(shell, command, tty = shellPtySupportedForTest)
            withTimeout(15_000) { session.awaitReady() }
            assertEquals(0, awaitExit(session), session.text())
            assertEquals(listOf("loopback-ok"), session.text().trim().lines().filterNot { it == "exit" })

            val python = bash.copy(kind = ShellKind.Python, hops = listOf(
                ResolvedShellHop(ShellKind.Python, "exec $ssh 'exec python3 -u -i'"),
            ))
            val interactive = client.launchShellCommand(
                python, "import sys\nassert sys.path[0] == ''\nprint('ssh:' + input())\nsys.exit(7)",
                tty = shellPtySupportedForTest,
            )
            withTimeout(15_000) { interactive.writeStdin("输入\n") }
            assertEquals(7, awaitExit(interactive), interactive.text())
            assertTrue("ssh:输入" in interactive.text(), interactive.text())
            assertFalse("__KODEX_" in interactive.text())
        }
    }

    @Test
    fun bashToPythonAndPythonToPythonPreserveStateAndExitCode() = runBlocking {
        if (shellHostPlatform == ShellHostPlatform.Windows) return@runBlocking
        val bash = requireShell(ShellKind.Bash)
        val python = requireShell(ShellKind.Python)
        val exe = "'" + python.baseExecutable.replace("'", "'\"'\"'") + "'"
        val setup = ResolvedShellHop(ShellKind.Python, "import math\nanswer = math.isqrt(49)")
        val chains = listOf(
            bash.copy(kind = ShellKind.Python,
                hops = listOf(ResolvedShellHop(ShellKind.Python, "export SLICE_VALUE=derived\nexec $exe -u -i"), setup)),
            python.copy(hops = listOf(setup)),
        )
        ShellClient().use { client ->
            for (chain in chains) {
                val session = client.launchShellCommand(chain, """
                    import sys
                    assert sys.path[0] == ""
                    print(f"{answer}:{input()}")
                    sys.exit(answer)
                """.trimIndent(), tty = shellPtySupportedForTest)
                val write = async { session.writeStdin("来自输入\n") }
                assertEquals(7, awaitExit(session), session.text())
                write.await()
                assertTrue("7:来自输入" in session.text(), session.text())
                assertFalse("__KODEX_" in session.text())
            }
        }
    }

    @Test
    fun failedOrTimedOutHandshakeExposesDiagnosticsAndSettles() = runBlocking {
        if (shellHostPlatform == ShellHostPlatform.Windows) return@runBlocking
        val bash = requireShell(ShellKind.Bash)
        SystemShellClient(PlatformShellClient(supervisorChildScope()), handshakeTimeoutMillis = 1_000).use { client ->
            for ((script, message) in listOf(
                "printf 'setup failed\\n' >&2; exit 9" to "setup failed",
                "printf 'setup stalled\\n' >&2; sleep 30" to "setup stalled",
            )) {
                val shell = bash.copy(hops = listOf(ResolvedShellHop(ShellKind.Bash, script)))
                val session = client.launchShellCommand(shell, "echo must-not-run", tty = shellPtySupportedForTest)
                val failure = assertFailsWith<ProcessException> { withTimeout(10_000) { session.awaitReady() } }
                val code = awaitExit(session)
                if (message == "setup failed") assertEquals(9, code) else assertTrue("timed out" in failure.message.orEmpty())
                assertTrue(code != 0)
                assertTrue(message in session.text(), session.text())
                assertFalse("must-not-run" in session.text())
            }
        }
    }

    private suspend fun requireShell(kind: ShellKind): ResolvedShellSpec {
        val shell = assertNotNull(discoverHostShells().shells.firstOrNull { it.kind == kind }, "Missing host $kind")
        return ResolvedShellSpec(shell.name, kind, kind, shell.executable, shell.args)
    }

    private suspend fun awaitExit(session: ProcessSession): Int = withTimeout(15_000) { session.exitCode.await() }

    private suspend fun ProcessSession.text(): String = stdout.read().renderedBytes().decodeToString()
}
