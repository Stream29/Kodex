package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.readBytes
import java.nio.file.Files
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val regularFileTest by testSuite {
    test("descriptor aliases are rejected before opening; transfers hold the inspected handle") {
        if (System.getProperty("os.name").startsWith("Windows")) return@test
        val dir = Files.createTempDirectory("kodex-regular")
        val ops = ClientAgentFileOperations(ClientAgentPathResolver(currentOsPlatform(), SystemCoroutineFileSystem), { error("upload") })
        try {
            val alias = Files.createSymbolicLink(dir.resolve("alias"), java.nio.file.Path.of("/dev/fd"))
            val leaf = Files.createSymbolicLink(dir.resolve("leaf"), alias.resolve("0"))
            for (path in listOf("/dev/../dev/stdin", "/proc/self/fd/0", "/proc/1/task/2/fd/3", "$alias/0", leaf.toString())) {
                assertEquals("PROCESS_FD_PATH_UNSUPPORTED", assertFailsWith<ClientAgentToolException> {
                    ops.read(EnvironmentOperation.ReadFile(path, transferId = "unused"))
                }.code)
                assertEquals("PROCESS_FD_PATH_UNSUPPORTED", assertFailsWith<ClientAgentToolException> {
                    ops.stat(EnvironmentOperation.StatFile(path, includeSha256 = true))
                }.code)
            }
            val file = dir.resolve("file")
            Files.writeString(file, "original")
            val path = Path(file.toString())
            SystemCoroutineFileSystem.useRegular(path) { source ->
                Files.delete(file)
                assertEquals(0, ProcessBuilder("mkfifo", file.toString()).start().waitFor())
                assertEquals("original", source.readBytes().decodeToString())
            }
            val stat = ops.stat(EnvironmentOperation.StatFile(file.toString()))
            assertEquals(FileKind.Other, stat.kind)
            assertFalse(stat.readable)
            assertEquals("NON_REGULAR_FILE_UNSUPPORTED", assertFailsWith<ClientAgentToolException> {
                ClientAgentConfigStore.loadAuth(path)
            }.code)
            assertEquals("NON_REGULAR_FILE_UNSUPPORTED", assertFailsWith<ClientAgentToolException> {
                ops.read(EnvironmentOperation.ReadFile(file.toString(), transferId = "unused"))
            }.code)
        } finally {
            Files.list(dir).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
            Files.delete(dir)
        }
    }
}
