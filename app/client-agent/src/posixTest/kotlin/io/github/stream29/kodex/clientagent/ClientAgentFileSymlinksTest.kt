package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperation.DeleteFile
import io.github.stream29.kodex.env.protocol.EnvironmentOperation.ListDirectory
import io.github.stream29.kodex.env.protocol.EnvironmentOperation.OpenFileLocally
import io.github.stream29.kodex.env.protocol.EnvironmentOperation.StatFile
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.posix.getuid
import platform.posix.symlink
import platform.posix.unlink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class ClientAgentFileSymlinksTest {
    @Test
    fun linksResolveWithoutASandboxAndRecursiveDeleteDoesNotFollowThem(): Unit = runBlocking {
        val fs = SystemCoroutineFileSystem
        val sandbox = createTempTestDirectory("workspace-symlinks")
        val root = Path(sandbox, "root")
        val rootAlias = Path(sandbox, "root-alias")
        val inside = Path(root, "inside")
        val unreadable = Path(root, "unreadable")
        val external = Path(sandbox, "outside")
        val internalLink = Path(root, "linked-inside")
        val externalLink = Path(root, "linked-outside")
        val danglingLink = Path(root, "dangling")
        val unreadableLink = Path(root, "locked-link")
        val links = listOf(rootAlias, internalLink, externalLink, danglingLink, unreadableLink)
        val files = ClientAgentFileOperations(ClientAgentPathResolver(currentOsPlatform(), fs), { error("Unexpected HTTP") }) {
            assertEquals(fs.resolve(Path(external, "index.html")), it)
            LocalFileOpened(true)
        }
        try {
            fs.createDirectories(inside)
            fs.createDirectories(unreadable)
            fs.createDirectories(external)
            fs.writeString(Path(inside, "index.html"), "inside")
            fs.writeString(Path(external, "index.html"), "outside")
            createLink(root, rootAlias)
            createLink(inside, internalLink)
            createLink(external, externalLink)
            createLink(Path(root, "missing"), danglingLink)
            createLink(unreadable, unreadableLink)
            changeMode(unreadable, 0)

            val result = files.list(ListDirectory(rootAlias.toString()))
            assertEquals(fs.resolve(root).toString(), result.canonicalPath)
            val byName = result.entries.associateBy { it.name }
            val internal = byName.getValue(internalLink.name)
            assertTrue(internal.isSymlink)
            assertTrue(internal.readable)
            assertEquals(FileKind.Directory, internal.kind)
            assertEquals(Path(fs.resolve(root), internalLink.name).toString(), internal.path)
            val content = files.stat(StatFile("$internalLink/index.html"))
            assertEquals(fs.resolve(Path(inside, "index.html")).toString(), content.canonicalPath)

            val blocked = if (getuid() == 0u) listOf(danglingLink) else listOf(danglingLink, unreadableLink)
            for (path in blocked) {
                val entry = byName.getValue(path.name)
                assertTrue(entry.isSymlink)
                assertFalse(entry.readable)
                assertEquals(if (path == danglingLink) FileKind.Other else FileKind.Directory, entry.kind)
            }
            assertEquals(fs.resolve(external).toString(), files.list(ListDirectory(externalLink.toString())).canonicalPath)
            assertEquals(LocalFileOpened(true), files.open(OpenFileLocally("linked-outside/index.html", rootAlias.toString())))
            assertTrue(files.delete(DeleteFile(externalLink.toString(), recursive = true)).existed)
            assertTrue(fs.exists(Path(external, "index.html")))
        } finally {
            if (fs.exists(unreadable)) changeMode(unreadable, 0x1c0)
            // Unlink the directory entries themselves, including dangling links.
            withContext(Dispatchers.IO) { links.forEach { unlink(it.toString()) } }
            deleteRecursively(sandbox)
        }
    }

    private suspend fun createLink(target: Path, link: Path) {
        assertEquals(0, withContext(Dispatchers.IO) { symlink(target.toString(), link.toString()) })
    }

    private suspend fun changeMode(path: Path, mode: Int) {
        // macOS and Linux use distinct mode_t widths.
        assertEquals(0, withContext(Dispatchers.IO) { platform.posix.chmod(path.toString(), mode.convert()) })
    }
}
