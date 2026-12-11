package io.github.stream29.kodex.tool.unifiedexec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.ProcessException
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNull

private data class JvmTestShellSettings(
    override val shell: Shell = Shell.default,
) : ShellSettings

val unifiedExecJvmSmokeTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("historical numeric terminal IDs can be read but never appear in new output") {
        val historical = Json.decodeFromString<UnifiedExecOutput>(
            """{"chunk_id":"test","wall_time_seconds":0.0,"session_id":17,"original_token_count":1,"output":"ok"}""",
        )
        assertNull(historical.terminalId)
        val ref = EnvironmentTerminalRef.random()
        assertTrue(EnvironmentTerminalRef.isValid(ref.value))
        val encoded = Json.encodeToString(historical.copy(terminalId = ref))
        assertFalse("session_id" in encoded)
        assertEquals(ref, Json.decodeFromString<UnifiedExecOutput>(encoded).terminalId)
    }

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
            assertIs<ProcessException>(failure.cause)
            assertTrue(client.activeSessions.value.isEmpty())
        } finally {
            client.close()
        }
    }
}
