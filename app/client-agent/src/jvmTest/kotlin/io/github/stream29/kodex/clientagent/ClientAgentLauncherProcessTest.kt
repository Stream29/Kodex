package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ClientAgentLauncherProcessTest {
    @Test
    fun launcherRunnerDrainsStderrAndCollectsStdoutAndExitCode() = runBlocking {
        withLauncherFixture(
            """
            System.err.print("x".repeat(256 * 1024));
            System.out.println("1.2.3 " + args[0]);
            System.exit(7);
            """.trimIndent(),
        ) { command, _ ->
            val result = runLauncherUpdate(command.copy(arguments = command.arguments + TestNextSha256))
            assertEquals(7, result.exitCode)
            assertEquals("1.2.3 $TestNextSha256", result.stdout.trim())
        }
    }

    @Test
    fun launcherRunnerTerminatesItsChildWhenCancelled() = runBlocking {
        withLauncherFixture(
            """
            var pidFile = java.nio.file.Path.of(args[0]);
            java.nio.file.Files.writeString(pidFile, Long.toString(ProcessHandle.current().pid()));
            Thread.sleep(120_000);
            """.trimIndent(),
        ) { command, directory ->
            val pidFile = Path(directory, "pid")
            val launcher = launch { runLauncherUpdate(command.copy(arguments = command.arguments + pidFile.toString())) }
            var pid: Long? = null
            while (pid == null) {
                if (SystemCoroutineFileSystem.exists(pidFile)) {
                    pid = SystemCoroutineFileSystem.readString(pidFile).toLongOrNull()
                }
                if (pid == null) delay(10)
            }
            val process = ProcessHandle.of(pid).orElseThrow()
            launcher.cancelAndJoin()
            assertFalse(process.isAlive)
        }
    }

    private suspend fun withLauncherFixture(
        body: String,
        test: suspend CoroutineScope.(ProcessCommand, Path) -> Unit,
    ) = withTimeout(15_000L) {
        val directory = createTempTestDirectory("daemon-launcher-process")
        try {
            val fixture = Path(directory, "LauncherFixture.java")
            SystemCoroutineFileSystem.writeString(
                fixture, "class LauncherFixture { public static void main(String[] args) throws Exception { $body } }",
            )
            val executable = if (currentOsPlatform() == OsPlatform.Windows) "java.exe" else "java"
            val java = Path(System.getProperty("java.home"), "bin", executable).toString()
            test(ProcessCommand(java, listOf("-Xmx64m", fixture.toString())), directory)
        } finally {
            withContext(NonCancellable) { deleteRecursively(directory) }
        }
    }
}
