package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestCompartment

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private suspend fun testShellClient(): ShellClient =
    CoroutineScope(currentCoroutineContext()).ShellClient()

private suspend fun ShellClient.startTestSession(
    command: TestShellCommand,
    tty: Boolean = false,
    environment: Map<String, String> = emptyMap(),
): ProcessSession =
    start(
        ShellProcessCommand(
            command = command.command,
            shell = command.shell,
            tty = tty,
            environment = environment,
        ),
    )

private suspend fun ProcessSession.closeAndAwaitCompletion() {
    close()
    scope.coroutineContext[Job]?.join()
}

private data class CompletedProcessOutput(
    val output: String,
    val exitCode: Int,
)

private fun StdoutSlice.decodeOutput(): String =
    renderedBytes().decodeToString()

private suspend fun ProcessSession.readUntilCompleted(): CompletedProcessOutput {
    var cursor = 0uL
    val output = StringBuilder()
    repeat(100) {
        val slice = stdout.read(offset = cursor)
        cursor = slice.nextOffset
        output.append(slice.decodeOutput())
        if (exitCode.isCompleted) {
            val tailSlice = stdout.read(offset = cursor)
            output.append(tailSlice.decodeOutput())
            return CompletedProcessOutput(output.toString(), exitCode.await())
        }
        delay(100.milliseconds)
    }
    fail("Process did not finish within ten seconds.")
}

private suspend fun ProcessSession.readUntilContains(expected: String): String {
    var cursor = 0uL
    val output = StringBuilder()
    repeat(100) {
        val slice = stdout.read(offset = cursor)
        cursor = slice.nextOffset
        output.append(slice.decodeOutput())
        if (expected in output) return output.toString()
        delay(100.milliseconds)
    }
    fail("Process output did not contain $expected: $output")
}

val processSessionTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("starts a shell command and returns its output") {
        val client = testShellClient()
        val session = client.startTestSession(oneShotProcessCommand)
        try {
            val result = session.readUntilCompleted()

            assertEquals(0, result.exitCode)
            assertTrue("one-shot" in result.output)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("starts a command through the dynamically resolved default shell") {
        val client = testShellClient()
        val session = client.start(ShellProcessCommand(command = "echo default-shell", shell = Shell.default))
        try {
            val result = session.readUntilCompleted()

            assertEquals(0, result.exitCode)
            assertTrue("default-shell" in result.output)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("merges standard output and standard error streams into stdout") {
        val client = testShellClient()
        val session = client.startTestSession(separatedOutputProcessCommand)
        try {
            assertEquals(0, withTimeout(3.seconds) { session.exitCode.await() })

            val merged = session.stdout.read().decodeOutput()

            assertTrue("stdout-only" in merged)
            assertTrue("stderr-only" in merged)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("drains over 1 MiB of continuous stderr output without deadlocking") {
        val shell = oneShotProcessCommand.shell
        val command = when (shell.type) {
            ShellType.PowerShell ->
                "[Console]::Error.Write('e' * 1179648); [void][Console]::ReadLine(); [Console]::WriteLine('stderr-drain-ok')"
            else ->
                "chunk='eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'; " +
                    "i=0; while [ \$i -lt 10 ]; do chunk=\"\$chunk\$chunk\"; i=\$((i+1)); done; " +
                    "i=0; while [ \$i -lt 18 ]; do printf '%s' \"\$chunk\" >&2; i=\$((i+1)); done; " +
                    "IFS= read -r line; printf 'stderr-drain-ok\\n'"
        }
        val client = testShellClient()
        val session = client.startTestSession(TestShellCommand(command, shell))
        try {
            val result = withTimeout(10.seconds) {
                // Independent pipe readers can otherwise put the stdout marker in the
                // omitted middle of the merged stream while stderr is still draining.
                session.stdout.totalByteCount.first { it >= 1_179_648uL }
                session.writeStdin("drained\n")
                session.readUntilCompleted()
            }
            assertEquals(0, result.exitCode)
            assertTrue("stderr-drain-ok" in result.output)
            assertTrue(session.stdout.totalByteCount.value >= 1_048_576uL)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("applies command environment variables in supported execution modes") {
        val client = testShellClient()
        try {
            environmentProbeProcessCommands.forEach { command ->
                shellTestTtyModes.forEach { tty ->
                    val session = client.startTestSession(
                        command = command,
                        tty = tty,
                        environment = mapOf("KODEX_SHELL_TEST" to EnvironmentProbeValue),
                    )
                    try {
                        val result = session.readUntilCompleted()

                        assertEquals(0, result.exitCode)
                        assertTrue(
                            EnvironmentProbeValue in result.output,
                            "Expected environment value from ${command.shell.type}, tty=$tty; " +
                                "output=${result.output}",
                        )
                    } finally {
                        session.closeAndAwaitCompletion()
                    }
                }
            }
        } finally {
            client.close()
        }
    }

    if (!shellPtySupportedForTest) test("rejects a JVM PTY request instead of spawning a pipe") {
        val client = testShellClient()
        try {
            val failure = assertFailsWith<ProcessException> {
                client.startTestSession(ttyProbeProcessCommand, tty = true)
            }
            assertTrue("native daemon" in failure.message.orEmpty())
        } finally {
            client.close()
        }
    }

    if (shellPtySupportedForTest) test("attaches a tty command to a pseudoterminal") {
        val client = testShellClient()
        val session = client.startTestSession(ttyProbeProcessCommand, tty = true)
        try {
            val result = session.readUntilCompleted()

            assertEquals(
                expected = 0,
                actual = result.exitCode,
                message = "Expected a PTY probe to exit normally, but got output: ${result.output}",
            )
            assertTrue(
                actual = "tty=yes" in result.output,
                message = "Expected a PTY probe result of tty=yes, but got: ${result.output}",
            )
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    if (shellPtySupportedForTest) test("accepts interactive input through a pseudoterminal") {
        val client = testShellClient()
        val session = client.startTestSession(interactiveProcessCommand, tty = true)
        try {
            assertTrue("ready" in session.readUntilContains("ready"))
            session.writeStdin("hello from tty\n")
            val result = session.readUntilCompleted()

            assertEquals(
                expected = 0,
                actual = result.exitCode,
                message = "Expected the PTY interaction to exit normally, but got output: ${result.output}",
            )
            assertTrue(
                actual = "received:hello from tty" in result.output,
                message = "Expected the PTY to echo its input, but got: ${result.output}",
            )
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    if (shellPtySupportedForTest) test("closing a pseudoterminal session completes its lifecycle") {
        val client = testShellClient()
        val session = client.startTestSession(delayedProcessCommand, tty = true)
        try {
            session.close()
            withTimeout(10.seconds) {
                session.exitCode.await()
            }
            withTimeout(10.seconds) {
                requireNotNull(session.scope.coroutineContext[Job]).join()
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("keeps standard input open for a later send") {
        val client = testShellClient()
        val session = client.startTestSession(interactiveProcessCommand)
        try {
            assertTrue("ready" in session.readUntilContains("ready"))
            session.writeStdin("hello from stdin\n")
            val result = session.readUntilCompleted()

            assertEquals(
                expected = 0,
                actual = result.exitCode,
                message = "Expected standard-input interaction to exit normally, but got output: ${result.output}",
            )
            assertTrue(
                actual = "received:hello from stdin" in result.output,
                message = "Expected standard input to be echoed, but got: ${result.output}",
            )
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("returns an empty slice immediately when a running process has produced no output") {
        val client = testShellClient()
        val session = client.startTestSession(delayedProcessCommand)
        try {
            val result = session.stdout.read()

            assertTrue(result.isEmpty)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("cancelling a session rejects later input") {
        val client = testShellClient()
        val session = client.startTestSession(delayedProcessCommand)
        try {
            session.scope.cancel()
            try {
                session.writeStdin("late input\n")
                fail("Cancelled process session accepted input.")
            } catch (_: CancellationException) {
                // Expected: a cancelled session cannot accept input.
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("closing a session reports the terminated process exit code") {
        val client = testShellClient()
        val session = client.startTestSession(delayedProcessCommand)
        try {
            session.close()
            val terminatedExitCode = withTimeout(3.seconds) {
                session.exitCode.await()
            }
            assertTrue(terminatedExitCode != 0)
            withTimeout(3.seconds) {
                requireNotNull(session.scope.coroutineContext[Job]).join()
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("a completed process rejects later input") {
        val client = testShellClient()
        val session = client.startTestSession(oneShotProcessCommand)
        try {
            assertEquals(0, session.readUntilCompleted().exitCode)
            assertFailsWith<ProcessStdinClosedException> {
                session.writeStdin("late input\n")
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("closing a shell client cancels its session") {
        val client = testShellClient()
        val session = client.startTestSession(delayedProcessCommand)
        try {
            client.close()
            try {
                session.stdout.read()
                fail("Closed shell client left its process session usable.")
            } catch (_: CancellationException) {
                // Expected: session ownership follows the shell client.
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("cancelling the owner scope cancels its shell client") {
        val owner = CoroutineScope(
            currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]),
        )
        val client = owner.ShellClient()

        assertTrue(client.isActive)
        owner.cancel()
        assertFalse(client.isActive)
    }

    test("shell client requires an owner job") {
        val owner = object : CoroutineScope {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
        }

        assertFailsWith<IllegalArgumentException> {
            owner.ShellClient()
        }
    }

    test("repeated non-destructive reads preserve earlier and later process output") {
        val client = testShellClient()
        val session = client.startTestSession(interactiveProcessCommand)
        try {
            assertTrue("ready" in session.readUntilContains("ready"))
            val firstSnapshot = session.stdout.read(offset = 0uL).decodeOutput()
            assertTrue("ready" in firstSnapshot)
            session.writeStdin("after snapshot\n")
            val result = session.readUntilCompleted()

            assertEquals(0, result.exitCode)
            assertTrue("ready" in result.output)
            assertTrue("received:after snapshot" in result.output)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("cancelling a backpressured standard-input write releases the real session") {
        val shell = interactiveProcessCommand.shell
        val probe = when (shell.type) {
            ShellType.PowerShell -> "[void][Console]::In.ReadLine(); [Console]::WriteLine('stdin-entered'); Start-Sleep -Seconds 30"
            else -> "IFS= read -r line; printf 'stdin-entered\\n'; exec sleep 30"
        }
        val client = testShellClient()
        val session = client.startTestSession(TestShellCommand(probe, shell))
        try {
            coroutineScope {
                val sent = async(start = CoroutineStart.UNDISPATCHED) {
                    session.writeStdin("probe\n" + "x".repeat(1_048_576))
                }
                try {
                    // The child observed this write and will not read the rest.
                    session.readUntilContains("stdin-entered")
                    assertFalse(sent.isCompleted)
                } finally {
                    session.scope.cancel()
                }
                withTimeout(5.seconds) {
                    requireNotNull(session.scope.coroutineContext[Job]).join()
                    assertFailsWith<CancellationException> { sent.await() }
                }
            }
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("closing standard input sends EOF and rejects later input") {
        val client = testShellClient()
        val session = client.startTestSession(interactiveProcessCommand)
        try {
            assertTrue("ready" in session.readUntilContains("ready"))
            session.closeStdin()
            assertFailsWith<ProcessStdinClosedException> {
                session.writeStdin("late input\n")
            }
            val result = session.readUntilCompleted()

            assertEquals(0, result.exitCode)
            assertTrue("received:" in result.output)
        } finally {
            session.closeAndAwaitCompletion()
            client.close()
        }
    }

    test("parallel processes do not retain another session's standard input") {
        val client = testShellClient()
        val waiting = client.startTestSession(interactiveProcessCommand)
        val delayed = client.startTestSession(delayedProcessCommand)
        try {
            assertTrue("ready" in waiting.readUntilContains("ready"))
            waiting.closeStdin()

            val result = withTimeout(1.seconds) { waiting.readUntilCompleted() }

            assertEquals(0, result.exitCode)
            assertTrue("received:" in result.output)
        } finally {
            waiting.closeAndAwaitCompletion()
            delayed.closeAndAwaitCompletion()
            client.close()
        }
    }
}

private const val EnvironmentProbeValue: String =
    "literal %PATH% !bang! \$HOME ' \" ; & |"
