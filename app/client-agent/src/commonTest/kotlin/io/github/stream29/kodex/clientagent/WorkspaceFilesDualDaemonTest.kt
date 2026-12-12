package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome.Succeeded
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.WorkspaceDirectoryListing
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.WorkspaceFileContent
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.WorkspaceFilePreviewKind
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WorkspaceFilesDualDaemonTest {
    @Test
    fun sameVirtualPathsDispatchToOnlyTheSelectedDaemon(): Unit = runBlocking {
        val temp = createTempTestDirectory("workspace-dual-daemon")
        val server = MockBackendWsServer()
        val fs = SystemCoroutineFileSystem
        val rootLogical = "/workspace/app"
        val fileLogical = "$rootLogical/index.html"
        try {
            val backendUrl = server.start()
            // Start and await one daemon at a time; the fixture's notification channel is shared.
            suspend fun runDaemon(label: String, platform: OsPlatform, block: suspend (EnvironmentId, Path, CompletableDeferred<Path>) -> Unit) {
                val virtualRoot = Path(temp, label)
                val directory = Path(virtualRoot, "workspace", "app")
                val file = Path(directory, "index.html")
                fs.createDirectories(directory)
                fs.writeString(file, "<h1>$label</h1>")
                fs.writeString(Path(directory, "$label.txt"), label)
                val id = EnvironmentId("workspace-$label")
                val opened = CompletableDeferred<Path>()
                val executor = DefaultClientAgentExecutor(
                    parentScope = this,
                    osPlatform = platform,
                    userContextRoots = emptyList(),
                    userHomeOverride = null,
                    defaultWorkingDirectory = null,
                    virtualRootDirectory = virtualRoot,
                    openWorkspaceFile = {
                        opened.complete(it)
                        LocalFileOpened(true)
                    },
                )
                try {
                    val daemon = ClientAgentDaemon(
                        config = ClientAgentConfig(
                            backendUrl = backendUrl,
                            environmentId = id,
                            token = "token-$label",
                            displayName = label,
                            osPlatform = platform,
                            allowInsecureLoopback = true,
                        ),
                        executor = executor,
                    )
                    try {
                        daemon.start()
                        server.awaitConnection(id, ConnectionGeneration(1L))
                        block(id, fs.resolve(file), opened)
                    } finally {
                        daemon.shutdown()
                    }
                } finally {
                    executor.close()
                }
            }

            runDaemon("linux", OsPlatform.Linux) { linuxId, linuxFile, linuxOpened ->
                runDaemon("windows", OsPlatform.Windows) { windowsId, windowsFile, windowsOpened ->
                    val environments = listOf(
                        Triple(linuxId, linuxFile, linuxOpened),
                        Triple(windowsId, windowsFile, windowsOpened),
                    )
                    for ((id, file, opened) in environments) {
                        val label = if (id == linuxId) "linux" else "windows"
                        val listCall = ExecutionCallId("$label-list")
                        server.dispatch(id, listCall, EnvironmentOperation.ListWorkspaceEntries(rootLogical, rootLogical))
                        val listing = assertIs<WorkspaceDirectoryListing>(
                            assertIs<Succeeded>(server.awaitResult(listCall).outcome).result,
                        )
                        assertEquals(listOf("index.html", "$label.txt"), listing.entries.map { it.name })
                        assertEquals(if (id == linuxId) rootLogical else "\\workspace\\app", listing.rootDirectory)

                        val readCall = ExecutionCallId("$label-read")
                        server.dispatch(id, readCall, EnvironmentOperation.ReadWorkspaceFile(rootLogical, fileLogical))
                        val content = assertIs<WorkspaceFileContent>(
                            assertIs<Succeeded>(server.awaitResult(readCall).outcome).result,
                        )
                        assertEquals(WorkspaceFilePreviewKind.Html, content.kind)
                        assertEquals("<h1>$label</h1>", content.textContent)

                        val openCall = ExecutionCallId("$label-open")
                        server.dispatch(id, openCall, EnvironmentOperation.OpenWorkspaceFileLocally(rootLogical, fileLogical))
                        assertEquals(LocalFileOpened(true), assertIs<Succeeded>(server.awaitResult(openCall).outcome).result)
                        assertEquals(file, opened.await())
                        if (id == linuxId) assertEquals(false, windowsOpened.isCompleted)
                    }
                }
            }
        } finally {
            server.close()
            deleteRecursively(temp)
        }
    }
}
