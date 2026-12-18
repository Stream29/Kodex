package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlin.test.assertEquals

val defaultClientAgentExecutorTest by testSuite {
    test("spawn passes the original command to the child without overriding injected credentials") {
        withContext(Dispatchers.Default) {
            val windows = currentOsPlatform() == OsPlatform.Windows
            val operation = EnvironmentOperation.SpawnTerminal(
                terminalId = EnvironmentTerminalRef.forCli(1),
                command = if (windows) {
                    "echo %KODEX_CMD%:%KODEX_AGENT_ID%:%KODEX_BACKEND_TOKEN%"
                } else {
                    "printf '%s:%s:%s' \"\$KODEX_CMD\" \"\$KODEX_AGENT_ID\" \"\$KODEX_BACKEND_TOKEN\""
                },
                workingDirectory = ".",
                shellSpec = if (windows) ResolvedShellSpec("cmd", ShellKind.Cmd, "cmd.exe")
                    else ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh"),
                login = false,
                tty = false,
                env = mapOf(
                    "KODEX_CMD" to "SELECT 1",
                    "KODEX_AGENT_ID" to "other",
                    "KODEX_BACKEND_TOKEN" to "other",
                    "kodex_backend_token" to "case-variant",
                ),
            )
            val output = Buffer()
            val exitCode = CompletableDeferred<Int>()
            DefaultClientAgentExecutor(defaultWorkingDirectory = Path(".")).use { executor ->
                executor.bindTerminalReportTransport { _, packet ->
                    output.write(packet.bytes)
                    packet.exitCode?.let { exitCode.complete(it) }
                    TerminalReportOutcome.Accepted(packet.offset + packet.bytes.size.toULong(), 60L)
                }
                val result = executor.execute(
                    callId = ExecutionCallId("spawn-env"),
                    agentId = null,
                    operation = operation,
                    injectedEnv = mapOf("KODEX_AGENT_ID" to "7", "KODEX_BACKEND_TOKEN" to "fixture"),
                )
                assertEquals(EnvironmentOperationResult.SpawnTerminalStarted, result)
                assertEquals(0, withTimeout(10_000) { exitCode.await() })
                assertEquals("SELECT 1:7:fixture", output.readByteArray().decodeToString().trimEnd('\r', '\n'))
            }
        }
    }
}
