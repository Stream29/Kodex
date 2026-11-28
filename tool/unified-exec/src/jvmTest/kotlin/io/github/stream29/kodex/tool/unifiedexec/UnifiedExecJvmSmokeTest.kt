package io.github.stream29.kodex.tool.unifiedexec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private data class JvmTestShellSettings(
    override val shell: Shell = Shell.default,
) : ShellSettings

val unifiedExecJvmSmokeTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("default JVM ShellClient executes a real shell command") {
        val client = CoroutineScope(currentCoroutineContext()).UnifiedExecToolClient(
            settingsProvider = { JvmTestShellSettings() },
            workingDirectoryProvider = { Path(".") },
        )
        try {
            val output = client.execCommand(
                ExecCommandArguments(
                    name = "echo jvm smoke marker",
                    command = "echo kodex-jvm-unified-exec",
                    yieldTimeMillis = 5_000L,
                ),
            )
            assertEquals(0, output.exitCode)
            assertTrue("kodex-jvm-unified-exec" in output.output, output.output)
        } finally {
            client.close()
        }
    }
}
