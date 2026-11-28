package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DualEnvironmentIsolationTest {

    private val testJson = Json { ignoreUnknownKeys = true }

    @Test
    fun dualEnvironmentsIsolateContextDiscoveryAndSkipUnchangedFilesViaFingerprints(): Unit = runBlocking {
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
                userHomeOverride = linuxHome,
                virtualRootDirectory = linuxHostRoot,
            )
            val winExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Windows,
                userHomeOverride = winHome,
                virtualRootDirectory = winHostRoot,
            )

            val daemonLinux = ClientAgentDaemon(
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
            val daemonWin = ClientAgentDaemon(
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

                // 1. EvaluateContextPaths for same logical path `/workspace/app` on both hosts.
                val evalLinuxCall = ExecutionCallId("eval-linux")
                val evalWinCall = ExecutionCallId("eval-win")
                server.dispatch(envLinux, evalLinuxCall, EnvironmentOperation.EvaluateContextPaths("/workspace/app"))
                server.dispatch(envWin, evalWinCall, EnvironmentOperation.EvaluateContextPaths("/workspace/app"))

                val evalLinux = assertIs<EnvironmentOperationResult.ContextPathsEvaluated>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(evalLinuxCall).outcome).result,
                )
                val evalWin = assertIs<EnvironmentOperationResult.ContextPathsEvaluated>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(evalWinCall).outcome).result,
                )
                assertEquals("/workspace/app", evalLinux.canonicalWorkingDirectory)
                assertEquals("\\workspace\\app", evalWin.canonicalWorkingDirectory)
                assertTrue(evalLinux.skillPaths.any { "linux-deploy" in it && "win-build" !in it })
                assertTrue(evalWin.skillPaths.any { "win-build" in it && "linux-deploy" !in it })

                // 2. First ScanEnvironmentContext returns full content strictly scoped per environment.
                val scanLinux1Call = ExecutionCallId("scan-linux-1")
                val scanWin1Call = ExecutionCallId("scan-win-1")
                server.dispatch(envLinux, scanLinux1Call, EnvironmentOperation.ScanEnvironmentContext("/workspace/app"))
                server.dispatch(envWin, scanWin1Call, EnvironmentOperation.ScanEnvironmentContext("/workspace/app"))

                val scanLinux1 = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(scanLinux1Call).outcome).result,
                )
                val scanWin1 = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(scanWin1Call).outcome).result,
                )

                val linuxBodies = scanLinux1.files.mapNotNull { it.content }.joinToString("\n")
                val winBodies = scanWin1.files.mapNotNull { it.content }.joinToString("\n")
                assertTrue("LINUX_USER_INSTRUCTIONS_ONLY" in linuxBodies)
                assertTrue("LINUX_PROJECT_AGENTS_MD" in linuxBodies)
                assertTrue("LINUX_OVERRIDE_RULE" in linuxBodies)
                assertFalse("WINDOWS_" in linuxBodies, "Linux scan must never contain Windows context")

                assertTrue("WINDOWS_USER_INSTRUCTIONS_ONLY" in winBodies)
                assertTrue("WINDOWS_PROJECT_AGENTS_MD" in winBodies)
                assertFalse("LINUX_" in winBodies, "Windows scan must never contain Linux context")
                assertTrue(scanLinux1.files.all { !it.unchanged && it.content != null })
                assertTrue(scanWin1.files.all { !it.unchanged && it.content != null })

                // 3. Second scan passing knownFingerprints returns unchanged=true, content=null!
                val linuxFingerprints = scanLinux1.files.associate { it.path to it.fingerprint }
                val scanLinux2Call = ExecutionCallId("scan-linux-2")
                server.dispatch(
                    envLinux,
                    scanLinux2Call,
                    EnvironmentOperation.ScanEnvironmentContext("/workspace/app", knownFingerprints = linuxFingerprints),
                )
                val scanLinux2 = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(scanLinux2Call).outcome).result,
                )
                assertEquals(scanLinux1.files.size, scanLinux2.files.size)
                assertTrue(scanLinux2.files.all { it.unchanged && it.content == null })

                // 4. Modify one file in env-linux -> ONLY that file returns updated body!
                SystemCoroutineFileSystem.writeString(
                    Path(linuxWorkspace, "AGENTS.md"),
                    "LINUX_PROJECT_AGENTS_MD_V2",
                )
                val scanLinux3Call = ExecutionCallId("scan-linux-3")
                server.dispatch(
                    envLinux,
                    scanLinux3Call,
                    EnvironmentOperation.ScanEnvironmentContext("/workspace/app", knownFingerprints = linuxFingerprints),
                )
                val scanLinux3 = assertIs<EnvironmentOperationResult.EnvironmentContextScanned>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(scanLinux3Call).outcome).result,
                )
                val changedFiles = scanLinux3.files.filter { !it.unchanged }
                assertEquals(1, changedFiles.size)
                assertEquals("LINUX_PROJECT_AGENTS_MD_V2", changedFiles.single().content)
                val unchangedFiles = scanLinux3.files.filter { it.unchanged }
                assertEquals(scanLinux1.files.size - 1, unchangedFiles.size)
                assertTrue(unchangedFiles.all { it.content == null })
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
                virtualRootDirectory = linuxHostRoot,
            )
            val winExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Windows,
                virtualRootDirectory = winHostRoot,
            )

            val daemonLinux = ClientAgentDaemon(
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
            val daemonWin = ClientAgentDaemon(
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
                server.dispatch(envLinux, linuxValidCall, EnvironmentOperation.ValidateDirectory("/workspace//./app"))
                server.dispatch(envLinux, linuxWrongCaseCall, EnvironmentOperation.ValidateDirectory("/workspace/APP"))

                val linuxValid = assertIs<EnvironmentOperationResult.DirectoryValidation>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(linuxValidCall).outcome).result,
                )
                assertTrue(linuxValid.valid)
                assertEquals("/workspace/app", linuxValid.canonicalPath)

                val linuxWrongCase = assertIs<EnvironmentOperationResult.DirectoryValidation>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(linuxWrongCaseCall).outcome).result,
                )
                assertFalse(linuxWrongCase.valid)
                assertNull(linuxWrongCase.canonicalPath)

                // Windows normalizes drive & slashes and matches case-insensitively!
                val winValidCall = ExecutionCallId("val-win-ok")
                server.dispatch(envWin, winValidCall, EnvironmentOperation.ValidateDirectory("c:/WORKSPACE/App"))
                val winValid = assertIs<EnvironmentOperationResult.DirectoryValidation>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(winValidCall).outcome).result,
                )
                assertTrue(winValid.valid)
                assertEquals("C:\\workspace\\app", winValid.canonicalPath)

                // ListDirectories reflects each environment's own filesystem & separator!
                val listLinuxCall = ExecutionCallId("list-linux")
                val listWinCall = ExecutionCallId("list-win")
                server.dispatch(envLinux, listLinuxCall, EnvironmentOperation.ListDirectories("/workspace/app"))
                server.dispatch(envWin, listWinCall, EnvironmentOperation.ListDirectories("c:\\workspace\\app"))

                val listLinux = assertIs<EnvironmentOperationResult.DirectoryListing>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(listLinuxCall).outcome).result,
                )
                assertEquals("/workspace/app", listLinux.path)
                assertEquals("/workspace", listLinux.parentPath)
                assertEquals(listOf("/workspace/app/alpha", "/workspace/app/beta"), listLinux.entries)

                val listWin = assertIs<EnvironmentOperationResult.DirectoryListing>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(listWinCall).outcome).result,
                )
                assertEquals("C:\\workspace\\app", listWin.path)
                assertEquals("C:\\workspace", listWin.parentPath)
                assertEquals(listOf("C:\\workspace\\app\\delta", "C:\\workspace\\app\\gamma"), listWin.entries)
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
    fun dualEnvironmentsIsolateLocalStdioMcpServersToolsAndCalls() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-dual-mcp")
        val server = MockBackendWsServer(heartbeatIntervalMillis = 500L)

        try {
            val baseUrl = server.start()
            val envA = EnvironmentId("env-mcp-a")
            val envB = EnvironmentId("env-mcp-b")

            val daemonA = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "mcp-token-a",
                    environmentId = envA,
                    displayName = "MCP Host A",
                    allowInsecureLoopback = true,
                    localMcpServers = mapOf(
                        "local_stdio" to createEchoStdioMcpConfig(
                            serverLabel = "server-on-env-a",
                            toolName = "ping_env",
                            responseText = "RESPONSE_FROM_ENV_A",
                            workingDirectory = tempDir,
                        ),
                    ),
                ),
            )
            val daemonB = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "mcp-token-b",
                    environmentId = envB,
                    displayName = "MCP Host B",
                    allowInsecureLoopback = true,
                    localMcpServers = mapOf(
                        "local_stdio" to createEchoStdioMcpConfig(
                            serverLabel = "server-on-env-b",
                            toolName = "ping_env",
                            responseText = "RESPONSE_FROM_ENV_B",
                            workingDirectory = tempDir,
                        ),
                        "only_on_b" to createEchoStdioMcpConfig(
                            serverLabel = "only-b",
                            toolName = "b_special",
                            responseText = "ONLY_B_OK",
                            workingDirectory = tempDir,
                        ),
                    ),
                ),
            )

            daemonA.start()
            daemonB.start()
            try {
                server.awaitConnection(envA, ConnectionGeneration(1L))
                server.awaitConnection(envB, ConnectionGeneration(1L))

                // ListLocalMcpServers on both environments.
                val serversACall = ExecutionCallId("mcp-servers-a")
                val serversBCall = ExecutionCallId("mcp-servers-b")
                server.dispatch(envA, serversACall, EnvironmentOperation.ListLocalMcpServers)
                server.dispatch(envB, serversBCall, EnvironmentOperation.ListLocalMcpServers)

                val serversA = testJson.decodeFromString(
                    ListSerializer(McpManagedServerState.serializer()),
                    assertIs<EnvironmentOperationResult.LocalMcpServers>(
                        assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(serversACall).outcome).result,
                    ).serversJson,
                )
                val serversB = testJson.decodeFromString(
                    ListSerializer(McpManagedServerState.serializer()),
                    assertIs<EnvironmentOperationResult.LocalMcpServers>(
                        assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(serversBCall).outcome).result,
                    ).serversJson,
                )
                assertEquals(listOf("local_stdio"), serversA.map { it.serverName })
                assertEquals(listOf("local_stdio", "only_on_b"), serversB.map { it.serverName })

                // ListLocalMcpTools & CallLocalMcpTool on same server name ("local_stdio") return isolated results!
                val toolsACall = ExecutionCallId("mcp-tools-a")
                val toolsBCall = ExecutionCallId("mcp-tools-b")
                server.dispatch(envA, toolsACall, EnvironmentOperation.ListLocalMcpTools("local_stdio"))
                server.dispatch(envB, toolsBCall, EnvironmentOperation.ListLocalMcpTools("local_stdio"))

                val toolsA = testJson.decodeFromString(
                    ListSerializer(McpCatalogTool.serializer()),
                    assertIs<EnvironmentOperationResult.LocalMcpTools>(
                        assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(toolsACall).outcome).result,
                    ).toolsJson,
                )
                val toolsB = testJson.decodeFromString(
                    ListSerializer(McpCatalogTool.serializer()),
                    assertIs<EnvironmentOperationResult.LocalMcpTools>(
                        assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(toolsBCall).outcome).result,
                    ).toolsJson,
                )
                assertEquals(listOf("ping_env"), toolsA.map { it.toolName })
                assertTrue("server-on-env-a" in toolsA.single().description)
                assertEquals(listOf("ping_env"), toolsB.map { it.toolName })
                assertTrue("server-on-env-b" in toolsB.single().description)

                val callACall = ExecutionCallId("mcp-call-a")
                val callBCall = ExecutionCallId("mcp-call-b")
                server.dispatch(
                    envA,
                    callACall,
                    EnvironmentOperation.CallLocalMcpTool("local_stdio", "ping_env", """{"input":"hi"}"""),
                )
                server.dispatch(
                    envB,
                    callBCall,
                    EnvironmentOperation.CallLocalMcpTool("local_stdio", "ping_env", """{"input":"hi"}"""),
                )

                val resA = assertIs<EnvironmentOperationResult.LocalMcpToolResult>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(callACall).outcome).result,
                )
                val resB = assertIs<EnvironmentOperationResult.LocalMcpToolResult>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(callBCall).outcome).result,
                )
                assertFalse(resA.isError)
                assertFalse(resB.isError)
                val parsedA = testJson.decodeFromString(CallToolResult.serializer(), resA.contentJson)
                val parsedB = testJson.decodeFromString(CallToolResult.serializer(), resB.contentJson)
                assertTrue("RESPONSE_FROM_ENV_A" in parsedA.content.toString())
                assertTrue("RESPONSE_FROM_ENV_B" in parsedB.content.toString())

                // Calling `only_on_b` on envA must fail cleanly!
                val crossCall = ExecutionCallId("mcp-cross-fail")
                server.dispatch(envA, crossCall, EnvironmentOperation.ListLocalMcpTools("only_on_b"))
                assertIs<EnvironmentCallOutcome.ToolError>(server.awaitResult(crossCall).outcome)

                // ReconnectLocalMcpServer works cleanly on envA.
                val reconnectCall = ExecutionCallId("mcp-reconnect-a")
                server.dispatch(envA, reconnectCall, EnvironmentOperation.ReconnectLocalMcpServer("local_stdio"))
                val reconnected = assertIs<EnvironmentOperationResult.LocalMcpServers>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(server.awaitResult(reconnectCall).outcome).result,
                )
                assertTrue("local_stdio" in reconnected.serversJson)
            } finally {
                daemonA.shutdown()
                daemonB.shutdown()
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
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
            )
            val daemonB = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = baseUrl,
                    token = "hook-token-b",
                    environmentId = envB,
                    displayName = "Hook Host B",
                    allowInsecureLoopback = true,
                ),
            )

            daemonA.start()
            daemonB.start()
            try {
                server.awaitConnection(envA, ConnectionGeneration(1L))
                server.awaitConnection(envB, ConnectionGeneration(1L))

                val hookACall = ExecutionCallId("hook-a")
                val hookBCall = ExecutionCallId("hook-b")
                server.dispatch(
                    envA,
                    hookACall,
                    EnvironmentOperation.InvokeEnvironmentHook(
                        hookName = "on_turn_complete",
                        command = "cat > hook-output.json",
                        workingDirectory = dirA.toString(),
                        payloadJson = """{"event":"turn_complete","env":"A"}""",
                    ),
                )
                server.dispatch(
                    envB,
                    hookBCall,
                    EnvironmentOperation.InvokeEnvironmentHook(
                        hookName = "on_turn_complete",
                        command = "cat > hook-output.json && exit 3",
                        workingDirectory = dirB.toString(),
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
