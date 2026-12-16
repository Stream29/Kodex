package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DualEnvironmentIsolationTest {

    @Test
    fun dualEnvironmentsIsolateContextDiscoveryWithoutFingerprintCaches(): Unit = runBlocking {
        val rootDir = createTempTestDirectory("kodex-dual-context")
        val linuxHostRoot = Path(rootDir, "host-linux")
        val winHostRoot = Path(rootDir, "host-win")
        val linuxHome = Path(linuxHostRoot, "home/alice")
        val winHome = Path(winHostRoot, "C/Users/bob")
        val linuxWorkspace = Path(linuxHostRoot, "workspace/app")
        val winWorkspace = Path(winHostRoot, "workspace/app")

        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)
        try {
            // Seed identical logical path `/workspace/app` on BOTH hosts with distinct context & user homes!
            SystemCoroutineFileSystem.createDirectories(Path(linuxHome, ".kodex/skills/linux-deploy"))
            SystemCoroutineFileSystem.createDirectories(Path(linuxWorkspace, ".git"))
            SystemCoroutineFileSystem.createDirectories(Path(linuxWorkspace, "skills/repo-linux"))
            SystemCoroutineFileSystem.writeString(
                Path(linuxHome, ".kodex/AGENTS.md"),
                "LINUX_USER_INSTRUCTIONS_ONLY",
            )
            SystemCoroutineFileSystem.writeString(
                Path(linuxHome, ".kodex/skills/linux-deploy/SKILL.md"),
                "---\nname: linux-deploy\ndescription: Linux user skill\n---\nLinux deploy steps.",
            )
            SystemCoroutineFileSystem.writeString(
                Path(linuxWorkspace, "AGENTS.md"),
                "LINUX_PROJECT_AGENTS_MD",
            )
            SystemCoroutineFileSystem.writeString(
                Path(linuxWorkspace, "AGENTS.override.md"),
                "LINUX_OVERRIDE_RULE",
            )
            SystemCoroutineFileSystem.writeString(
                Path(linuxWorkspace, "skills/repo-linux/SKILL.md"),
                "---\nname: repo-linux\ndescription: Linux repo skill\n---\nLinux repo instructions.",
            )

            SystemCoroutineFileSystem.createDirectories(Path(winHome, ".kodex/skills/win-build"))
            SystemCoroutineFileSystem.createDirectories(Path(winWorkspace, ".git"))
            SystemCoroutineFileSystem.createDirectories(Path(winWorkspace, ".agents/skills/repo-win"))
            SystemCoroutineFileSystem.writeString(
                Path(winHome, ".kodex/AGENTS.md"),
                "WINDOWS_USER_INSTRUCTIONS_ONLY",
            )
            SystemCoroutineFileSystem.writeString(
                Path(winHome, ".kodex/skills/win-build/SKILL.md"),
                "---\nname: win-build\ndescription: Windows user skill\n---\nWindows build steps.",
            )
            SystemCoroutineFileSystem.writeString(
                Path(winWorkspace, "AGENTS.md"),
                "WINDOWS_PROJECT_AGENTS_MD",
            )
            SystemCoroutineFileSystem.writeString(
                Path(winWorkspace, ".agents/skills/repo-win/SKILL.md"),
                "---\nname: repo-win\ndescription: Windows repo skill\n---\nWindows repo instructions.",
            )

            val baseUrl = server.start()
            val envLinux = EnvironmentId("env-linux")
            val envWin = EnvironmentId("env-win")

            val linuxExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Linux,
                userHomeOverride = Path("/home/alice"),
                fileSystem = VirtualRootCoroutineFileSystem(linuxHostRoot, OsPlatform.Linux),
            )
            val winExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Windows,
                userHomeOverride = Path("C:/Users/bob"),
                fileSystem = VirtualRootCoroutineFileSystem(winHostRoot, OsPlatform.Windows),
            )

            val daemonLinux = virtualFileDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "token-linux",
                    environmentId = envLinux,
                    displayName = "Linux Host",
                    osPlatform = OsPlatform.Linux,
                    allowInsecureLoopback = true,
                ),
                executor = linuxExecutor,
            )
            val daemonWin = virtualFileDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "token-win",
                    environmentId = envWin,
                    displayName = "Windows Host",
                    osPlatform = OsPlatform.Windows,
                    allowInsecureLoopback = true,
                ),
                executor = winExecutor,
            )

            daemonLinux.start()
            daemonWin.start()
            try {
                server.awaitConnection(envLinux, ConnectionGeneration(1L))
                server.awaitConnection(envWin, ConnectionGeneration(1L))

                // 1. ScanEnvironmentContext returns full content strictly scoped per environment.
                val scanLinux1Call = ExecutionCallId("scan-linux-1")
                val scanWin1Call = ExecutionCallId("scan-win-1")
                server.dispatch(envLinux, scanLinux1Call, EnvironmentOperation.ScanEnvironmentContext("/workspace/app"))
                server.dispatch(envWin, scanWin1Call, EnvironmentOperation.ScanEnvironmentContext("/workspace/app"))

                suspend fun awaitScan(id: ExecutionCallId): EnvironmentOperationResult.EnvironmentContextScanned {
                    val outcome = server.awaitResult(id).outcome
                    val failure = outcome as? EnvironmentCallOutcome.ToolError
                    val success = assertIs<EnvironmentCallOutcome.Succeeded>(
                        outcome, "Context discovery $id: ${failure?.code} ${failure?.message}",
                    )
                    return assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(success.result)
                }
                val scanLinux1 = awaitScan(scanLinux1Call)
                val scanWin1 = awaitScan(scanWin1Call)
                assertEquals("/workspace/app", scanLinux1.canonicalWorkingDirectory)
                assertEquals("\\workspace\\app", scanWin1.canonicalWorkingDirectory)
                assertTrue(scanLinux1.files.any { "linux-deploy" in it.path && "win-build" !in it.path })
                assertTrue(scanWin1.files.any { "win-build" in it.path && "linux-deploy" !in it.path })

                val linuxBodies = scanLinux1.files.joinToString("\n") { it.content }
                val winBodies = scanWin1.files.joinToString("\n") { it.content }
                assertTrue("LINUX_USER_INSTRUCTIONS_ONLY" in linuxBodies)
                assertTrue("LINUX_PROJECT_AGENTS_MD" in linuxBodies)
                assertTrue("LINUX_OVERRIDE_RULE" in linuxBodies)
                assertFalse("WINDOWS_" in linuxBodies, "Linux scan must never contain Windows context")

                assertTrue("WINDOWS_USER_INSTRUCTIONS_ONLY" in winBodies)
                assertTrue("WINDOWS_PROJECT_AGENTS_MD" in winBodies)
                assertFalse("LINUX_" in winBodies, "Windows scan must never contain Linux context")

                // 2. Modify one file in env-linux -> next single bounded scan reflects updated body immediately.
                SystemCoroutineFileSystem.writeString(
                    Path(linuxWorkspace, "AGENTS.md"),
                    "LINUX_PROJECT_AGENTS_MD_V2",
                )
                val scanLinux2Call = ExecutionCallId("scan-linux-2")
                server.dispatch(
                    envLinux,
                    scanLinux2Call,
                    EnvironmentOperation.ScanEnvironmentContext("/workspace/app"),
                )
                val scanLinux2 = awaitScan(scanLinux2Call)
                assertEquals(scanLinux1.files.size, scanLinux2.files.size)
                assertTrue(scanLinux2.files.any { it.content == "LINUX_PROJECT_AGENTS_MD_V2" })
            } finally {
                daemonLinux.shutdown()
                daemonWin.shutdown()
                linuxExecutor.close()
                winExecutor.close()
            }
        } finally {
            server.close()
            deleteRecursively(rootDir)
        }
    }

    @Test
    fun dualEnvironmentsIsolateDirectoryValidationAndListingWithOsSpecificLexicalRules(): Unit = runBlocking {
        val rootDir = createTempTestDirectory("kodex-dual-dir")
        val linuxHostRoot = Path(rootDir, "host-linux")
        val winHostRoot = Path(rootDir, "host-win")

        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)
        try {
            // Linux has /workspace/app/{alpha,beta}
            SystemCoroutineFileSystem.createDirectories(Path(linuxHostRoot, "workspace/app/alpha"))
            SystemCoroutineFileSystem.createDirectories(Path(linuxHostRoot, "workspace/app/beta"))
            // Windows has C:\workspace\app\{gamma,delta}
            SystemCoroutineFileSystem.createDirectories(Path(winHostRoot, "C/workspace/app/gamma"))
            SystemCoroutineFileSystem.createDirectories(Path(winHostRoot, "C/workspace/app/delta"))

            val baseUrl = server.start()
            val envLinux = EnvironmentId("env-dir-linux")
            val envWin = EnvironmentId("env-dir-win")

            val linuxExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Linux,
                fileSystem = VirtualRootCoroutineFileSystem(linuxHostRoot, OsPlatform.Linux),
            )
            val winExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Windows,
                fileSystem = VirtualRootCoroutineFileSystem(winHostRoot, OsPlatform.Windows),
            )

            val daemonLinux = virtualFileDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "dir-linux-token",
                    environmentId = envLinux,
                    displayName = "Dir Linux",
                    osPlatform = OsPlatform.Linux,
                    allowInsecureLoopback = true,
                ),
                executor = linuxExecutor,
            )
            val daemonWin = virtualFileDaemon(
                config = ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "dir-win-token",
                    environmentId = envWin,
                    displayName = "Dir Windows",
                    osPlatform = OsPlatform.Windows,
                    allowInsecureLoopback = true,
                ),
                executor = winExecutor,
            )

            daemonLinux.start()
            daemonWin.start()
            try {
                server.awaitConnection(envLinux, ConnectionGeneration(1L))
                server.awaitConnection(envWin, ConnectionGeneration(1L))

                // Linux validates exact case, rejects mismatched case.
                val linuxValidCall = ExecutionCallId("val-linux-ok")
                val linuxWrongCaseCall = ExecutionCallId("val-linux-case")
                server.dispatch(envLinux, linuxValidCall, EnvironmentOperation.StatFile("/workspace//./app"))
                server.dispatch(envLinux, linuxWrongCaseCall, EnvironmentOperation.StatFile("/workspace/APP"))

                val linuxValid = assertIs<EnvironmentOperationResult.FileStat>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(linuxValidCall).outcome).result,
                )
                assertTrue(linuxValid.exists)
                assertEquals("/workspace/app", linuxValid.canonicalPath)

                val linuxWrongCase = assertIs<EnvironmentOperationResult.FileStat>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(linuxWrongCaseCall).outcome).result,
                )
                assertFalse(linuxWrongCase.exists)
                assertEquals("/workspace", linuxWrongCase.nearestExistingAncestor)

                // Windows normalizes drive & slashes and matches case-insensitively!
                val winValidCall = ExecutionCallId("val-win-ok")
                server.dispatch(envWin, winValidCall, EnvironmentOperation.StatFile("c:/WORKSPACE/App"))
                val winValid = assertIs<EnvironmentOperationResult.FileStat>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(winValidCall).outcome).result,
                )
                assertTrue(winValid.exists)
                assertEquals("C:\\workspace\\app", winValid.canonicalPath)

                // Listings reflect each environment's filesystem and separator.
                val listLinuxCall = ExecutionCallId("list-linux")
                val listWinCall = ExecutionCallId("list-win")
                server.dispatch(envLinux, listLinuxCall, EnvironmentOperation.ListDirectory("/workspace/app", directoriesOnly = true))
                server.dispatch(envWin, listWinCall, EnvironmentOperation.ListDirectory("c:\\workspace\\app", directoriesOnly = true))

                val listLinux = assertIs<EnvironmentOperationResult.DirectoryEntries>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(listLinuxCall).outcome).result,
                )
                assertEquals("/workspace/app", listLinux.canonicalPath)
                assertEquals("/workspace", listLinux.parentPath)
                assertEquals(listOf("/workspace/app/alpha", "/workspace/app/beta"), listLinux.entries.map { it.path })

                val listWin = assertIs<EnvironmentOperationResult.DirectoryEntries>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(listWinCall).outcome).result,
                )
                assertEquals("C:\\workspace\\app", listWin.canonicalPath)
                assertEquals("C:\\workspace", listWin.parentPath)
                assertEquals(listOf("C:\\workspace\\app\\delta", "C:\\workspace\\app\\gamma"), listWin.entries.map { it.path })
            } finally {
                daemonLinux.shutdown()
                daemonWin.shutdown()
                linuxExecutor.close()
                winExecutor.close()
            }
        } finally {
            server.close()
            deleteRecursively(rootDir)
        }
    }

    @Test
    fun dualEnvironmentsIsolateEnvironmentBusinessHooksAndStdinPayloads() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-dual-hook")
        val dirA = Path(tempDir, "env-a")
        val dirB = Path(tempDir, "env-b")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            SystemCoroutineFileSystem.createDirectories(dirA)
            SystemCoroutineFileSystem.createDirectories(dirB)
            val baseUrl = server.start()
            val envA = EnvironmentId("env-hook-a")
            val envB = EnvironmentId("env-hook-b")

            val daemonA = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "hook-token-a",
                    environmentId = envA,
                    displayName = "Hook Host A",
                    allowInsecureLoopback = true,
                ),
                protocolVersion = TestDaemonProtocolVersion,
            )
            val daemonB = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "hook-token-b",
                    environmentId = envB,
                    displayName = "Hook Host B",
                    allowInsecureLoopback = true,
                ),
                protocolVersion = TestDaemonProtocolVersion,
            )

            daemonA.start()
            daemonB.start()
            try {
                server.awaitConnection(envA, ConnectionGeneration(1L))
                server.awaitConnection(envB, ConnectionGeneration(1L))

                val hookACall = ExecutionCallId("hook-a")
                val hookBCall = ExecutionCallId("hook-b")
                val shell = testDirectShellSpec()
                fun captureStdin(directory: Path, exitCode: Int): String {
                    val output = Path(directory, "hook-output.json").toString()
                    return if (shell.kind == io.github.stream29.kodex.utils.shellclient.ShellKind.PowerShell) {
                        "\$ErrorActionPreference = 'Stop'; " +
                            "[IO.File]::WriteAllText('${output.replace("'", "''")}', [Console]::In.ReadToEnd()); exit $exitCode"
                    } else {
                        "cat > '${output.replace("'", "'\\''")}' && exit $exitCode"
                    }
                }
                server.dispatch(
                    envA,
                    hookACall,
                    EnvironmentOperation.InvokeEnvironmentHook(
                        hookName = "on_turn_complete",
                        command = captureStdin(dirA, exitCode = 0),
                        payloadJson = """{"event":"turn_complete","env":"A"}""",
                    ),
                )
                server.dispatch(
                    envB,
                    hookBCall,
                    EnvironmentOperation.InvokeEnvironmentHook(
                        hookName = "on_turn_complete",
                        command = captureStdin(dirB, exitCode = 3),
                        payloadJson = """{"event":"turn_complete","env":"B"}""",
                    ),
                )

                val hookARes = assertIs<EnvironmentOperationResult.HookInvoked>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(hookACall).outcome).result,
                )
                val hookBRes = assertIs<EnvironmentOperationResult.HookInvoked>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(hookBCall).outcome).result,
                )
                assertEquals(0, hookARes.exitCode)
                assertEquals(3, hookBRes.exitCode)
                assertEquals(
                    """{"event":"turn_complete","env":"A"}""",
                    SystemCoroutineFileSystem.readString(Path(dirA, "hook-output.json")),
                )
                assertEquals(
                    """{"event":"turn_complete","env":"B"}""",
                    SystemCoroutineFileSystem.readString(Path(dirB, "hook-output.json")),
                )
            } finally {
                daemonA.shutdown()
                daemonB.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }
}
