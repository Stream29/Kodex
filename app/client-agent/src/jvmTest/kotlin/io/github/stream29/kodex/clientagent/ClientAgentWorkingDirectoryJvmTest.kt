package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.ContextWorkingDirectoryStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClientAgentWorkingDirectoryJvmTest {
    @Test
    fun danglingSymlinkIsMissingButSymlinkLoopIsAnIoFailure(): Unit = runBlocking {
        val platform = currentOsPlatform()
        if (platform == OsPlatform.Windows) return@runBlocking
        val root = createTempTestDirectory("kodex-cwd-symlinks")
        val directory = Path.of(root.toString())
        val dangling = directory.resolve("dangling")
        val loop = directory.resolve("loop")
        try {
            Files.createSymbolicLink(dangling, Path.of("absent-target"))
            Files.createSymbolicLink(loop, loop.fileName)
            val scanner = ClientAgentContextScanner(
                ClientAgentPathResolver(platform, SystemCoroutineFileSystem),
                userContextRoots = emptyList(),
            )

            assertEquals(
                ContextWorkingDirectoryStatus.MissingOrNotDirectory,
                scanner.scanEnvironmentContext(dangling.toString()).workingDirectoryStatus,
            )
            assertFailsWith<IOException> { scanner.scanEnvironmentContext(loop.toString()) }
        } finally {
            Files.deleteIfExists(loop)
            Files.deleteIfExists(dangling)
            deleteRecursively(root)
        }
    }
}
