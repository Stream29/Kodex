package io.github.stream29.kodex.tool.unifiedexec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private data class JvmTestShellSettings(
    override val shell: Shell = Shell.default,
) : ShellSettings

val unifiedExecJvmSmokeTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("default JVM unified exec rejects PTY execution without running a process") {
        val client = CoroutineScope(currentCoroutineContext()).UnifiedExecToolClient(
            settingsProvider = { JvmTestShellSettings() },
            workingDirectoryProvider = { Path(".") },
        )
        try {
            val failure = assertFailsWith<UnifiedExecToolException> {
                client.execCommand(
                    ExecCommandArguments(
                        name = "Check native-only PTY boundary",
                        command = "echo must-not-run",
                        yieldTimeMillis = 5_000L,
                    ),
                )
            }
            assertTrue("native daemon" in failure.message.orEmpty())
            assertTrue(client.activeSessions.value.isEmpty())
        } finally {
            client.close()
        }
    }
}
