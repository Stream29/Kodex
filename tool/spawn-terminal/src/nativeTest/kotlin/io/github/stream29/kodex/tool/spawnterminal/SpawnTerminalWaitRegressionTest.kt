@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.ProcessException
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
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val RealTimeSmokeTimeout: Duration = 30.seconds
private val WaitCleanupTimeout: Duration = 5.seconds

private suspend fun withWaitCleanup(
    cleanup: suspend () -> Unit,
    block: suspend () -> Unit,
) {
    var originalFailure: Throwable? = null
    try {
        block()
    } catch (failure: Throwable) {
        originalFailure = failure
        throw failure
    } finally {
        try {
            withContext(NonCancellable) {
                withTimeout(WaitCleanupTimeout) { cleanup() }
            }
        } catch (cleanupFailure: Throwable) {
            val original = originalFailure
            if (original == null) throw cleanupFailure
            original.addSuppressed(cleanupFailure)
        }
    }
}

private data class WaitRegressionShellSettings(
    override val shell: Shell = spawnTerminalTestShell,
) : ShellSettings

private class ControllableStdoutBuffer : StdoutBuffer {
    private var bytes: ByteArray = ByteArray(0)
    private val mutableTotalByteCount = kotlinx.coroutines.flow.MutableStateFlow(0uL)
    override val totalByteCount: kotlinx.coroutines.flow.StateFlow<ULong> = mutableTotalByteCount

    fun append(text: String) {
        bytes += text.encodeToByteArray()
        mutableTotalByteCount.value = bytes.size.toULong()
    }

    override suspend fun read(offset: ULong, limit: UInt): StdoutSlice {
        val total = bytes.size.toULong()
        if (offset >= total) {
            return StdoutSlice(
                head = ByteArray(0),
                tail = ByteArray(0),
                omittedByteCount = 0uL,
                offset = total,
                nextOffset = total,
                totalByteCount = total,
            )
        }
        val take = minOf(total - offset, limit.toULong())
        val slice = bytes.copyOfRange(offset.toInt(), (offset + take).toInt())
        return StdoutSlice(
            head = slice,
            tail = ByteArray(0),
            omittedByteCount = 0uL,
            offset = offset,
            nextOffset = offset + take,
            totalByteCount = total,
        )
    }
}

private class ControllableProcessSession(
    val command: ShellProcessCommand,
    parentScope: CoroutineScope,
) : ProcessSession {
    private val sessionJob: CompletableJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + sessionJob)

    private val stdinChannel: Channel<String> = Channel(Channel.UNLIMITED)
    private val stdoutBuffer: ControllableStdoutBuffer = ControllableStdoutBuffer()
    private val exitCodeDeferred: CompletableDeferred<Int> = CompletableDeferred()

    override val stdout: StdoutBuffer
        get() = stdoutBuffer
    override val exitCode: Deferred<Int>
        get() = exitCodeDeferred

    override suspend fun writeStdin(text: String) {
        if (!stdinChannel.trySend(text).isSuccess) throw ProcessStdinClosedException()
    }

    override suspend fun closeStdin() {
        stdinChannel.close()
    }

    var closeCount: Int = 0
        private set

    fun appendStdout(text: String) {
        stdoutBuffer.append(text)
    }

    fun drainReceivedStdin(): List<String> = buildList {
        while (true) {
            val received = stdinChannel.tryReceive().getOrNull() ?: break
            add(received)
        }
    }

    fun completeExit(code: Int) {
        stdinChannel.close()
        exitCodeDeferred.complete(code)
    }

    override fun close() {
        closeCount += 1
        stdinChannel.close()
        sessionJob.cancel()
    }

    suspend fun joinScope() {
        sessionJob.join()
    }
}

private class ControllableShellClient(
    parentScope: CoroutineScope,
) : ShellClient {
    private val clientJob: CompletableJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val coroutineContext: CoroutineContext = parentScope.coroutineContext + clientJob

    private val createdSessions: MutableList<ControllableProcessSession> = mutableListOf()

    val sessions: List<ControllableProcessSession>
        get() = createdSessions.toList()

    override suspend fun start(command: ShellProcessCommand): ProcessSession {
        if (!isActive) throw ProcessException("Shell client is closed.")
        return ControllableProcessSession(
            command = command,
            parentScope = this,
        ).also { session ->
            createdSessions += session
        }
    }

    override fun close() {
        for (session in createdSessions) {
            session.close()
        }
        clientJob.cancel()
    }

    suspend fun closeAndJoin() {
        close()
        for (session in createdSessions) {
            session.joinScope()
        }
        clientJob.cancelAndJoin()
    }
}

private suspend fun TestScope.withVirtualSpawnHarness(
    block: suspend (SpawnTerminalToolClient, ControllableShellClient) -> Unit,
) {
    val shellClient = ControllableShellClient(this)
    val client = SpawnTerminalToolClient(
        workingDirectoryProvider = { Path(".") },
        settingsProvider = { WaitRegressionShellSettings() },
        shellClient = shellClient,
    )
    withWaitCleanup(
        cleanup = {
            client.close()
            shellClient.closeAndJoin()
        },
    ) {
        block(client, shellClient)
    }
}

private suspend fun realTimeSpawnTerminalToolClient(
    workingDirectory: Path = Path("."),
): SpawnTerminalToolClient =
    CoroutineScope(currentCoroutineContext()).SpawnTerminalToolClient(
        settingsProvider = { WaitRegressionShellSettings() },
        workingDirectoryProvider = { workingDirectory },
    )

private suspend fun SpawnTerminalToolClient.closeAndAwaitSessions() {
    val sessionJobs = activeSessions.value.values.mapNotNull { session ->
        (session as? ManagedProcessSession)?.session?.scope?.coroutineContext?.get(Job)
    }
    close()
    for (job in sessionJobs) {
        job.join()
    }
}

private val realTimeSlowAfterStdinCommand: String
    get() = if (spawnTerminalTestShell.type == ShellType.PowerShell) {
        "Write-Output ready; \$line = [Console]::In.ReadLine(); Write-Output \"ack:\$line\"; Start-Sleep -Seconds 1; Write-Output after-sleep"
    } else {
        "printf 'ready\\n'; IFS= read -r line; printf 'ack:%s\\n' \"\$line\"; sleep 1; printf 'after-sleep\\n'"
    }

val spawnTerminalVirtualRetentionRegressionTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("completed background session stays retained in activeSessions for 600000 ms and evicts afterwards") {
        runTest {
            withVirtualSpawnHarness { client, shellClient ->
                val started = client.spawnTerminal(
                    SpawnTerminalArguments(
                        cmd = "background-build",
                        name = "Observe background build",
                        timeout = 0L,
                    ),
                    EnvironmentTerminalRef.fromSequence(101L),
                    "ticket-101",
                )
                val rawSession = shellClient.sessions.single()
                rawSession.appendStdout("boot\n")

                val managed = assertNotNull(client.activeSessions.value[started.terminalId])
                val bootSlice = managed.readOutput(offset = 0uL)
                assertEquals("boot\n", bootSlice.head.decodeToString())
                assertNull(managed.exitCode.value)

                managed.writeStdin("go\n")
                assertEquals(listOf("go\n"), rawSession.drainReceivedStdin())

                rawSession.appendStdout("done\n")
                rawSession.completeExit(42)
                runCurrent()

                assertEquals(42, managed.exitCode.value)
                assertTrue(started.terminalId in client.activeSessions.value)

                advanceTimeBy(SpawnTerminalCompletedSessionRetentionMillis - 1L)
                runCurrent()
                assertTrue(
                    started.terminalId in client.activeSessions.value,
                    "Completed background session must remain addressable at 599999 ms post-exit.",
                )
                val deltaSlice = managed.readOutput(offset = bootSlice.nextOffset)
                assertEquals("done\n", deltaSlice.head.decodeToString())

                advanceTimeBy(1L)
                runCurrent()
                assertFalse(
                    started.terminalId in client.activeSessions.value,
                    "Completed background session must be evicted at 600000 ms post-exit.",
                )
            }
        }
    }
}

val spawnTerminalRealTimeSmokeTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = TestConfig.testScope(isEnabled = false, timeout = RealTimeSmokeTimeout),
) {
    test("cursor read after writeStdin collects remaining output without duplication") {
        withTimeout(RealTimeSmokeTimeout) {
            val client = realTimeSpawnTerminalToolClient()
            withWaitCleanup(cleanup = { client.closeAndAwaitSessions() }) {
                val startedAt = Clock.System.now()
                val started = client.spawnTerminal(
                    SpawnTerminalArguments(
                        cmd = realTimeSlowAfterStdinCommand,
                        name = "Wait for delayed input handling",
                        shell = spawnTerminalTestShell.path.toString(),
                        timeout = 0L,
                    ),
                    EnvironmentTerminalRef.fromSequence(102L),
                    "ticket-102",
                )
                val sessionId = started.terminalId
                val session = assertNotNull(client.activeSessions.value[sessionId])
                val cursorAfterInitial = session.readOutput(offset = 0uL).nextOffset

                session.writeStdin("resume\n")
                assertEquals(0, session.exitCode.first { it != null })

                val delta = session.readOutput(offset = cursorAfterInitial).renderedBytes().decodeToString()
                val full = session.readOutput(offset = 0uL).renderedBytes().decodeToString()
                assertEquals(1, Regex("ack:resume").findAll(full).count(), "Full output: $full")
                assertEquals(1, Regex("after-sleep").findAll(full).count(), "Full output: $full")
                assertTrue("after-sleep" in delta, "Delta output: $delta")
                assertTrue(sessionId in client.activeSessions.value)

                val snapshot = assertNotNull(
                    client.snapshotTerminal(sessionId, SpawnTerminalDefaultMaxOutputTokens, startedAt, timedOut = false),
                )
                assertEquals(0, snapshot.exitCode)
                assertEquals(TerminalExecutionStatus.Exited, snapshot.status)
            }
        }
    }
}
