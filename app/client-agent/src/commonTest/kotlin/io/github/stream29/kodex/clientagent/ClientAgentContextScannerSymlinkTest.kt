package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ClientAgentContextScannerSymlinkTest {

    @Test
    fun invalidInstructionEncodingReportsFileAndCause(): Unit = runBlocking {
        val directory = createTempTestDirectory("context-invalid-encoding")
        try {
            val path = Path(directory, "AGENTS.md")
            SystemCoroutineFileSystem.writeBytes(path, byteArrayOf(0xFF.toByte()))
            val scanner = ClientAgentContextScanner(
                ClientAgentPathResolver(currentOsPlatform(), SystemCoroutineFileSystem),
                userContextRoots = emptyList(),
            )
            val failure = assertFailsWith<IllegalStateException> { scanner.scanEnvironmentContext(directory.toString()) }
            assertTrue("decode UTF-8" in failure.message.orEmpty())
            assertTrue("AGENTS.md" in failure.message.orEmpty())
            assertNotNull(failure.cause)
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun symlinkedSkillsInstructionsAndLoopsAreTrustedAndBounded(): Unit = runBlocking {
        if (currentOsPlatform() == OsPlatform.Windows) return@runBlocking

        val tempDir = createTempTestDirectory("kodex-symlink-context")
        val externalDevices = Path(tempDir, "external/devices/macbook-pro")
        val externalFiles = Path(tempDir, "external/files")
        val homeDir = Path(tempDir, "home")
        val skillsRoot = Path(homeDir, ".agents/skills")
        val fileLinkedSkillDir = Path(skillsRoot, "file-linked")
        val cycleDir = Path(skillsRoot, "cycle")
        val workspaceDir = Path(tempDir, "workspace")

        val executor = DefaultClientAgentExecutor(
            osPlatform = currentOsPlatform(),
            userHomeOverride = homeDir,
            virtualRootDirectory = null,
        )
        try {
            SystemCoroutineFileSystem.createDirectories(externalDevices)
            SystemCoroutineFileSystem.createDirectories(externalFiles)
            SystemCoroutineFileSystem.createDirectories(fileLinkedSkillDir)
            SystemCoroutineFileSystem.createDirectories(cycleDir)
            SystemCoroutineFileSystem.createDirectories(workspaceDir)

            SystemCoroutineFileSystem.writeString(
                Path(externalDevices, "SKILL.md"),
                "---\nname: macbook-pro\ndescription: symlinked device skill\n---\nMACBOOK_SYMLINK_SKILL",
            )
            SystemCoroutineFileSystem.writeString(
                Path(externalFiles, "linked-skill.md"),
                "---\nname: file-linked\ndescription: symlinked SKILL.md\n---\nLINKED_SKILL_FILE",
            )
            SystemCoroutineFileSystem.writeString(
                Path(externalFiles, "linked-agents.md"),
                "LINKED_AGENTS_MD",
            )
            SystemCoroutineFileSystem.writeString(
                Path(externalFiles, "linked-override.md"),
                "LINKED_OVERRIDE_MD",
            )

            val setupCmd = listOf(
                "ln -s '${externalDevices}' '${Path(skillsRoot, "macbook-pro")}'",
                "ln -s '${Path(externalFiles, "linked-skill.md")}' '${Path(fileLinkedSkillDir, "SKILL.md")}'",
                "ln -s '${cycleDir}' '${Path(cycleDir, "loop")}'",
                "ln -s '${Path(externalFiles, "linked-agents.md")}' '${Path(workspaceDir, "AGENTS.md")}'",
                "ln -s '${Path(externalFiles, "linked-override.md")}' '${Path(workspaceDir, "AGENTS.override.md")}'",
            ).joinToString(" && ")
            val setupOut = assertIs<EnvironmentOperationResult.OneShotCommandOutput>(
                executor.execute(
                    callId = ExecutionCallId("setup-symlinks"),
                    agentId = AgentId(1),
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", setupCmd),
                        workingDirectory = tempDir.toString(),
                        timeoutMillis = 5_000L,
                    ),
                    injectedEnv = emptyMap(),
                ),
            )
            assertEquals(0, setupOut.exitCode, "Failed to create test symlinks: ${setupOut.output}")

            val scanned = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                executor.execute(
                    callId = ExecutionCallId("scan-symlinks"),
                    agentId = AgentId(1),
                    operation = EnvironmentOperation.ScanEnvironmentContext(workspaceDir.toString()),
                    injectedEnv = emptyMap(),
                ),
            )

            val bodies = scanned.files.joinToString("\n") { it.content }
            assertTrue("MACBOOK_SYMLINK_SKILL" in bodies, "Expected symlinked skill dir to be scanned: ${scanned.files.map { it.path }}")
            assertTrue("LINKED_SKILL_FILE" in bodies, "Expected symlinked SKILL.md to be scanned: ${scanned.files.map { it.path }}")
            assertTrue("LINKED_AGENTS_MD" in bodies, "Expected symlinked AGENTS.md to be scanned: ${scanned.files.map { it.path }}")
            assertTrue("LINKED_OVERRIDE_MD" in bodies, "Expected symlinked AGENTS.override.md to be scanned: ${scanned.files.map { it.path }}")
        } finally {
            runCatching {
                executor.execute(
                    callId = ExecutionCallId("cleanup-symlinks"),
                    agentId = AgentId(1),
                    operation = EnvironmentOperation.RunOneShotCommand(
                        executable = "/bin/sh",
                        arguments = listOf("-c", "rm -rf '$tempDir'"),
                        workingDirectory = "/tmp",
                        timeoutMillis = 5_000L,
                    ),
                    injectedEnv = emptyMap(),
                )
            }
            executor.close()
        }
    }
}
