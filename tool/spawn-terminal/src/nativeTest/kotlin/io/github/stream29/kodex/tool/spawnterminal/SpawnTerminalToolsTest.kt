package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.ProcessStdinClosedException
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.StdoutBuffer
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private const val oneShotSpawnCommand: String = "echo kodex-spawn-terminal"

private val realIoTestConfig: TestConfig =
    TestConfig.testScope(isEnabled = false, timeout = 30.seconds)

private val phasedOutputSpawnCommand: String
    get() = if (spawnTerminalTestShell.type == ShellType.PowerShell) {
        "Write-Output phase-one; Start-Sleep -Milliseconds 500; Write-Output phase-two"
    } else {
        "printf 'phase-one\\n'; sleep 0.5; printf 'phase-two\\n'"
    }

private data class TestShellSettings(
    override val shell: Shell = spawnTerminalTestShell,
) : ShellSettings

private suspend fun testSpawnTerminalToolClient(
    workingDirectory: Path = Path("."),
    settings: suspend () -> ShellSettings = { TestShellSettings() },
): SpawnTerminalToolClient =
    CoroutineScope(currentCoroutineContext()).SpawnTerminalToolClient(
        settingsProvider = settings,
        workingDirectoryProvider = { workingDirectory },
    )

private suspend fun SpawnTerminalToolClient.spawnAndAwaitSnapshot(
    arguments: SpawnTerminalArguments,
): SpawnTerminalOutput {
    val startedAt = Clock.System.now()
    val started = spawnTerminal(arguments, EnvironmentTerminalRef.random(), "ticket-await")
    val session = assertNotNull(activeSessions.value[started.terminalId])
    withTimeout(10.seconds) {
        session.exitCode.first { it != null }
    }
    return assertNotNull(
        snapshotTerminal(
            terminalId = started.terminalId,
            maxOutputTokens = arguments.maxOutputTokens,
            startedAt = startedAt,
            timedOut = false,
        ),
    )
}

private class CompletionTrackingProcessSession(
    override val scope: CoroutineScope,
) : ProcessSession {
    private val exitCodeDeferred: CompletableDeferred<Int> = CompletableDeferred()
    private var stdinClosed: Boolean = false

    override val stdout: StdoutBuffer = EmptyStdoutBuffer
    override val exitCode: Deferred<Int> = exitCodeDeferred

    override suspend fun writeStdin(text: String) {
        if (stdinClosed) throw ProcessStdinClosedException()
    }

    override suspend fun closeStdin() {
        stdinClosed = true
    }

    fun complete(exitCode: Int) {
        stdinClosed = true
        exitCodeDeferred.complete(exitCode)
    }

    override fun close() {
        stdinClosed = true
        scope.cancel()
    }
}

private data object EmptyStdoutBuffer : StdoutBuffer {
    override val totalByteCount: kotlinx.coroutines.flow.StateFlow<ULong> =
        MutableStateFlow(0uL)
    override suspend fun read(offset: ULong, limit: UInt): StdoutSlice = EmptyStdoutSlice
}

private val EmptyStdoutSlice: StdoutSlice =
    StdoutSlice(
        head = ByteArray(0),
        tail = ByteArray(0),
        omittedByteCount = 0uL,
        offset = 0uL,
        nextOffset = 0uL,
        totalByteCount = 0uL,
    )

val spawnTerminalToolsTest by testSuite {
    test("managed sessions retain cwd and arguments and observe process exitCode") {
        coroutineScope {
            val processScope = CoroutineScope(
                currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]),
            )
            val session = CompletionTrackingProcessSession(processScope)
            val arguments = SpawnTerminalArguments(
                cmd = "echo managed-session",
                name = "managed-label",
                timeout = 10L,
            )
            val cwd = Path("/workspace/project")
            val shellClient = object : ShellClient, CoroutineScope by processScope {
                override suspend fun start(command: ShellProcessCommand): ProcessSession = session
                override fun close() {
                    session.close()
                }
            }
            val client = SpawnTerminalToolClient(
                workingDirectoryProvider = { cwd },
                settingsProvider = { TestShellSettings() },
                shellClient = shellClient,
            )

            try {
                val allocatedRef = EnvironmentTerminalRef.fromSequence(201L)
                val started = client.spawnTerminal(arguments, allocatedRef, "ticket-201")
                assertEquals(allocatedRef, started.terminalId)
                assertNull(started.immediateResult)
                val observed = assertNotNull(client.activeSessions.value[started.terminalId])
                assertEquals(cwd, observed.cwd)
                assertSame(arguments, observed.arguments)
                assertNull(observed.exitCode.value)

                session.complete(17)

                assertEquals(17, withTimeout(1.seconds) { observed.exitCode.first { it != null } })
            } finally {
                client.close()
            }
        }
    }

    test("SpawnTerminalTools exposes spawn_terminal spec without login or tty parameters") {
        assertEquals(SpawnTerminalTools.Name, SpawnTerminalTools.spec.name)
        assertEquals(listOf("cmd", "name", "timeout"), SpawnTerminalTools.spec.parameters.required)
        assertIs<StringPropertyDefinition>(
            requireNotNull(SpawnTerminalParametersSchema.properties?.get("name")),
        )
        assertFalse(SpawnTerminalTools.spec.parameters.properties?.containsKey("login") == true)
        assertFalse(SpawnTerminalTools.spec.parameters.properties?.containsKey("tty") == true)
        val shell = assertIs<StringPropertyDefinition>(
            requireNotNull(SpawnTerminalParametersSchema.properties?.get("shell")),
        )
        assertEquals(SpawnTerminalShellDescription, shell.description)
    }

    test("spawn_terminal JSON preserves the intent name and decodes the shell") {
        val arguments = Json.decodeFromString<SpawnTerminalArguments>(
            """{"cmd":"echo test","name":" 启动开发服务 🧪 ","shell":"/opt/codex/bash","timeout":10}""",
        )

        assertEquals(" 启动开发服务 🧪 ", arguments.name)
        assertEquals("/opt/codex/bash", arguments.shell)
        assertEquals(10L, arguments.timeout)
        assertEquals(arguments, Json.decodeFromString<SpawnTerminalArguments>(Json.encodeToString(arguments)))
    }

    test("spawn_terminal JSON requires non-null name and explicit timeout") {
        assertFailsWith<SerializationException> {
            Json.decodeFromString<SpawnTerminalArguments>("""{"cmd":"echo test","timeout":10}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString<SpawnTerminalArguments>("""{"cmd":"echo test","name":null,"timeout":10}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString<SpawnTerminalArguments>("""{"cmd":"echo test","name":"Check output"}""")
        }
    }

    testFixture { testSpawnTerminalToolClient() } closeWith { close() } asParameterForEach {
        test("spawn_terminal runs a real process and returns snapshot output", testConfig = realIoTestConfig) { client ->
            val result = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = oneShotSpawnCommand,
                    name = "Print the fixture marker",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 10L,
                ),
            )
            assertEquals(0, result.exitCode)
            assertNotNull(result.terminalId)
            assertEquals(TerminalExecutionStatus.Exited, result.status)
            assertTrue(result.output.contains("kodex-spawn-terminal"))
            assertTrue(result.originalTokenCount > 0)
        }

        test("spawn_terminal captures phased output across separate bursts", testConfig = realIoTestConfig) { client ->
            val result = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = phasedOutputSpawnCommand,
                    name = "Read phased output",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 10L,
                ),
            )

            assertEquals(0, result.exitCode)
            assertTrue(result.output.contains("phase-one"))
            assertTrue(result.output.contains("phase-two"))
        }

        test("background session supports non-destructive cursor reads and writeStdin", testConfig = realIoTestConfig) { client ->
            val started = client.spawnTerminal(
                SpawnTerminalArguments(
                    cmd = interactiveSpawnCommand,
                    name = "Exercise interactive input",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 0L,
                ),
                EnvironmentTerminalRef.fromSequence(202L),
                "ticket-202",
            )

            val sessionId = started.terminalId
            assertTrue(EnvironmentTerminalRef.isValid(sessionId.value))
            val session = assertNotNull(client.activeSessions.value[sessionId])
            val initialSlice = session.readOutput(offset = 0uL)
            session.writeStdin("hello from stdin\n")

            val exitCode = withTimeout(10.seconds) {
                session.exitCode.first { code -> code != null }
            }
            assertEquals(0, exitCode)
            assertSame(session, client.activeSessions.value[sessionId])

            val fullOutput = session.readOutput(offset = 0uL).renderedBytes().decodeToString()
            val deltaOutput = session.readOutput(offset = initialSlice.nextOffset).renderedBytes().decodeToString()
            assertTrue(fullOutput.contains("ready"))
            assertTrue(fullOutput.contains("received:hello from stdin"))
            assertTrue(deltaOutput.contains("received:hello from stdin"))
        }
    }

    test("spawned commands run in a pseudoterminal", testConfig = realIoTestConfig) {
        val client = testSpawnTerminalToolClient()
        try {
            val result = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = ttyProbeSpawnCommand,
                    name = "Check PTY allocation",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 10L,
                ),
            )
            assertEquals(0, result.exitCode)
            assertTrue(result.output.contains("tty=yes"))
        } finally {
            client.close()
        }
    }

    test("new processes use the current global shell", testConfig = realIoTestConfig) {
        val settings = MutableStateFlow<ShellSettings>(
            TestShellSettings(
                shell = spawnTerminalTestShell.copy(
                    path = Path("kodex-missing-shell-${Random.nextLong()}"),
                ),
            ),
        )
        val client = testSpawnTerminalToolClient(settings = { settings.value })
        try {
            settings.value = TestShellSettings()
            val output = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = oneShotSpawnCommand,
                    name = "Read the fixture marker",
                    timeout = 10L,
                ),
            )
            assertEquals(0, output.exitCode)
            assertTrue(output.output.contains("kodex-spawn-terminal"))
        } finally {
            client.close()
        }
    }

    test(
        "spawn_terminal defaults to the client working directory",
        testConfig = realIoTestConfig,
    ) {
        val tempRoot = Path(
            SystemTemporaryDirectory,
            "kodex-spawn-terminal-cwd-dir-${Random.nextLong()}",
        ).also { dir ->
            SystemFileSystem.createDirectories(dir, mustCreate = true)
        }.let(SystemFileSystem::resolve)
        val fileName = "kodex-spawn-terminal-cwd-${Random.nextLong()}.txt"
        val outputPath = Path(tempRoot, fileName)
        val client = testSpawnTerminalToolClient(workingDirectory = tempRoot)
        try {
            val result = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = "echo session-cwd > $fileName; echo cwd-written",
                    name = "Verify the session directory",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 10L,
                ),
            )
            assertEquals(0, result.exitCode)
            assertTrue(result.output.contains("cwd-written"), "Command output: ${result.output}")
            assertTrue(
                SystemFileSystem.metadataOrNull(outputPath)?.isRegularFile == true,
                "Command output: ${result.output}",
            )
        } finally {
            client.close()
            SystemFileSystem.delete(outputPath, mustExist = false)
            SystemFileSystem.delete(tempRoot, mustExist = false)
        }
    }

    test("zero-timeout spawn returns a running session with resolved cwd", testConfig = realIoTestConfig) {
        val client = testSpawnTerminalToolClient(workingDirectory = SystemTemporaryDirectory)
        try {
            val started = client.spawnTerminal(
                SpawnTerminalArguments(
                    cmd = interactiveSpawnCommand,
                    name = "Exercise interactive execution",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 0L,
                ),
                EnvironmentTerminalRef.fromSequence(203L),
                "ticket-203",
            )
            val output = assertNotNull(started.immediateResult)
            assertNull(output.exitCode)
            val terminalId = assertNotNull(output.terminalId)
            val session = client.activeSessions.value.values.single { it.terminalId == terminalId }
            assertEquals(SystemTemporaryDirectory, session.cwd)
        } finally {
            client.close()
        }
    }

    test("owner cancellation closes the dedicated shell client") {
        val owner = CoroutineScope(
            currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]),
        )
        val client = owner.SpawnTerminalToolClient(
            settingsProvider = { TestShellSettings() },
        )
        owner.cancel()

        try {
            client.spawnTerminal(
                SpawnTerminalArguments(cmd = oneShotSpawnCommand, name = "Check the closed owner", timeout = 10L),
                EnvironmentTerminalRef.fromSequence(204L),
                "ticket-204",
            )
            fail("Cancelled owner left its spawn-terminal shell client usable.")
        } catch (failure: SpawnTerminalToolException) {
            assertTrue(failure.message.orEmpty().contains("closed", ignoreCase = true))
        }
    }
}

val spawnTerminalSessionControlIoTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("closing an observable session terminates it while retaining exitCode and output in activeSessions") {
        val client = testSpawnTerminalToolClient()
        try {
            val started = client.spawnTerminal(
                SpawnTerminalArguments(
                    cmd = interactiveSpawnCommand,
                    name = "Read output without consuming it",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 0L,
                ),
                EnvironmentTerminalRef.fromSequence(205L),
                "ticket-205",
            )
            val sessionId = started.terminalId
            val session = assertNotNull(client.activeSessions.value[sessionId])

            session.close()

            val code = withTimeout(5.seconds) {
                session.exitCode.first { observed -> observed != null }
            }
            assertNotNull(code)
            assertSame(session, client.activeSessions.value[sessionId])
            // Non-destructive read still succeeds after exit during the retention window.
            session.readOutput()
        } finally {
            client.close()
        }
    }

    test("writeStdin on a completed session raises SpawnTerminalToolException while keeping session retained") {
        val client = testSpawnTerminalToolClient()
        try {
            val started = client.spawnTerminal(
                SpawnTerminalArguments(
                    cmd = interactiveSpawnCommand,
                    name = "Verify session completion",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 0L,
                ),
                EnvironmentTerminalRef.fromSequence(206L),
                "ticket-206",
            )
            val sessionId = started.terminalId
            val session = assertNotNull(client.activeSessions.value[sessionId])

            session.writeStdin("complete\n", closeInput = true)
            withTimeout(5.seconds) {
                session.exitCode.first { observed -> observed != null }
            }

            val failure = assertFailsWith<SpawnTerminalToolException> {
                session.writeStdin("\u0003")
            }
            assertEquals("Process standard input is closed.", failure.message)
            assertTrue(sessionId in client.activeSessions.value)
        } finally {
            client.close()
        }
    }

    test("spawnTerminal forwards environmentProvider variables to spawned shell process") {
        val printEnvCommand = if (spawnTerminalTestShell.type == ShellType.PowerShell) {
            "Write-Output \"\$env:KODEX_AGENT_ID|\$env:KODEX_HOME\""
        } else {
            "printf '%s|%s\\n' \"\$KODEX_AGENT_ID\" \"\$KODEX_HOME\""
        }
        val client = CoroutineScope(currentCoroutineContext()).SpawnTerminalToolClient(
            settingsProvider = { TestShellSettings() },
            workingDirectoryProvider = { Path(".") },
            environmentProvider = {
                mapOf(
                    KodexAgentIdEnvironmentVariable to "42",
                    KodexHomeEnvironmentVariable to "/tmp/kodex-home-test",
                )
            },
        )
        try {
            val output = client.spawnAndAwaitSnapshot(
                SpawnTerminalArguments(
                    cmd = printEnvCommand,
                    name = "Verify the tool environment",
                    shell = spawnTerminalTestShell.path.toString(),
                    timeout = 5L,
                ),
            )
            assertEquals(0, output.exitCode)
            assertTrue("42|/tmp/kodex-home-test" in output.output, "Actual output: ${output.output}")
        } finally {
            client.close()
        }
    }
}
