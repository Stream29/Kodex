package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.env.protocol.ContextWorkingDirectoryStatus
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.normalizePathForPlatform
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClientAgentMissingWorkingDirectoryTest {
    @Test
    fun deletedOrNonDirectoryCwdOnlyScansEnabledUserSources() = runBlocking {
        val root = createTempTestDirectory("kodex-missing-context-cwd")
        val fs = SystemCoroutineFileSystem
        val home = Path(root, "home")
        val repo = Path(root, "repo")
        val cwd = Path(repo, "work")
        val custom = Path(root, "custom")
        val executor = DefaultClientAgentExecutor(
            osPlatform = currentOsPlatform(),
            userHomeOverride = home,
        )
        try {
            fs.createDirectories(Path(home, ".agents/skills/user-skill"))
            fs.createDirectories(Path(home, ".codex"))
            fs.createDirectories(Path(repo, ".git"))
            fs.createDirectories(cwd)
            fs.createDirectories(custom)
            fs.writeString(Path(home, ".agents/AGENTS.md"), "user rules")
            fs.writeString(Path(home, ".agents/skills/user-skill/SKILL.md"), "user skill")
            fs.writeString(Path(home, ".codex/AGENTS.md"), "disabled user rules")
            fs.writeString(Path(repo, "AGENTS.md"), "git rules")
            fs.writeString(Path(cwd, "AGENTS.md"), "cwd rules")
            fs.writeString(Path(custom, "AGENTS.md"), "custom user rules")
            val sources = AgentContextSourceSettings(
                codexHomeEnabled = false,
                customSources = listOf(AgentContextCustomSource(custom.toString())),
            )
            suspend fun scan(path: Path, call: String) = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                executor.execute(
                    callId = ExecutionCallId(call),
                    agentId = null,
                    operation = EnvironmentOperation.ScanEnvironmentContext(path.toString(), sources),
                    injectedEnv = emptyMap(),
                ),
            )

            val userContents = setOf("user rules", "user skill", "custom user rules")
            val before = scan(cwd, "available")
            assertFalse(before.truncated)
            assertEquals(ContextWorkingDirectoryStatus.Available, before.workingDirectoryStatus)
            assertEquals(userContents + setOf("git rules", "cwd rules"), before.files.map { it.content }.toSet())

            val oversized = Path(home, ".agents/AGENTS.override.md")
            fs.writeString(oversized, "x".repeat(256 * 1024 + 2))
            val limited = scan(cwd, "oversized")
            assertTrue(limited.truncated)
            assertEquals(before.files, limited.files)
            fs.delete(oversized)

            suspend fun assertUserOnly(path: Path, call: String) {
                val partial = scan(path, call)
                assertEquals(normalizePathForPlatform(path.toString(), currentOsPlatform()), partial.canonicalWorkingDirectory)
                assertEquals(ContextWorkingDirectoryStatus.MissingOrNotDirectory, partial.workingDirectoryStatus)
                assertEquals(setOf("user"), partial.files.map { it.scope }.toSet())
                assertEquals(userContents, partial.files.map { it.content }.toSet())
            }

            deleteRecursively(cwd)
            assertUserOnly(cwd, "deleted")
            fs.writeString(cwd, "no longer a directory")
            assertUserOnly(cwd, "replaced")
            assertUserOnly(Path(cwd, "nested"), "non-directory-ancestor")

            fs.delete(cwd)
            fs.createDirectories(cwd)
            fs.writeString(Path(cwd, "AGENTS.md"), "new cwd rules")
            val recovered = scan(cwd, "recovered")
            assertFalse(recovered.truncated)
            assertEquals(ContextWorkingDirectoryStatus.Available, recovered.workingDirectoryStatus)
            assertEquals(userContents + setOf("git rules", "new cwd rules"), recovered.files.map { it.content }.toSet())
        } finally {
            executor.close()
            deleteRecursively(root)
        }
    }

    @Test
    fun commandRejectsSelectedMissingCwdWithoutExecutingInFallbackDirectory() = runBlocking {
        val root = createTempTestDirectory("kodex-missing-exec-cwd")
        val fs = SystemCoroutineFileSystem
        val cwd = Path(root, "work")
        val marker = Path(root, "command-ran")
        val executor = DefaultClientAgentExecutor(
            osPlatform = currentOsPlatform(),
            defaultWorkingDirectory = root,
        )
        try {
            fs.createDirectories(cwd)
            fs.delete(cwd)
            val failure = assertFailsWith<IllegalArgumentException> {
                executor.execute(
                    callId = ExecutionCallId("missing-cwd-command"),
                    agentId = null,
                    operation = EnvironmentOperation.SpawnTerminal(
                        terminalId = EnvironmentTerminalRef.random(),
                        command = "echo ran > command-ran",
                        workingDirectory = cwd.toString(),
                        shellSpec = testDirectShellSpec(),
                        tty = false,
                    ),
                    injectedEnv = emptyMap(),
                )
            }
            assertTrue(failure.message.orEmpty().startsWith("Command was not executed:"))
            assertTrue(normalizePathForPlatform(cwd.toString(), currentOsPlatform()) in failure.message.orEmpty())
            assertIs<MissingWorkingDirectoryException>(failure.cause)
            assertFalse(fs.exists(marker))
            assertFalse(fs.exists(cwd))
        } finally {
            executor.close()
            deleteRecursively(root)
        }
    }

    @Test
    fun invalidInputsAndInspectionFailuresDoNotBecomePartialScans() = runBlocking {
        val root = createTempTestDirectory("kodex-invalid-context-cwd")
        try {
            val ioFailure = IOException("cwd inspection failed")
            val cancellation = CancellationException("cwd inspection cancelled")
            var inspectionFailure: Exception = ioFailure
            val fs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
                override suspend fun metadataOrNull(path: Path): FileMetadata? = throw inspectionFailure
            }
            val resolver = ClientAgentPathResolver(currentOsPlatform(), fs)
            val scanner = ClientAgentContextScanner(resolver, userContextRoots = emptyList())
            for (invalid in listOf(" ", "bad\u0000path")) {
                val failure = assertFailsWith<IllegalArgumentException> { scanner.scanEnvironmentContext(invalid) }
                assertFalse(failure is MissingWorkingDirectoryException)
            }
            assertSame(ioFailure, assertFailsWith<IOException> { scanner.scanEnvironmentContext(root.toString()) })
            inspectionFailure = cancellation
            assertSame(cancellation, assertFailsWith<CancellationException> { scanner.scanEnvironmentContext(root.toString()) })
        } finally {
            deleteRecursively(root)
        }
    }
}
