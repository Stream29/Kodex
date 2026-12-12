package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperation.ListWorkspaceEntries
import io.github.stream29.kodex.env.protocol.EnvironmentOperation.OpenWorkspaceFileLocally
import io.github.stream29.kodex.env.protocol.EnvironmentOperation.ReadWorkspaceFile
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.WorkspaceEntryKind
import io.github.stream29.kodex.env.protocol.WorkspaceFilePreviewKind
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAgentWorkspaceFilesTest {
    @Test
    fun listingIsDirectSortedAndCountsBeforeTruncation(): Unit = runBlocking {
        inWorkspace { root, files ->
            val path = root.toString()
            fs.createDirectories(Path(root, "Zfolder"))
            fs.createDirectories(Path(root, "beta"))
            fs.writeString(Path(root, "Zfolder", "hidden-from-root"), "")
            fs.writeString(Path(root, "aFile.txt"), "abc")
            fs.writeString(Path(root, "cFile.txt"), "")

            val one = files.list(ListWorkspaceEntries(path, ".", maxEntries = 0))
            assertTrue(one.truncated)
            assertEquals(4, one.totalCount)
            assertEquals("beta", one.entries.single().name)
            assertEquals(WorkspaceEntryKind.Directory, one.entries.single().kind)

            val all = files.list(ListWorkspaceEntries(path, path, maxEntries = Int.MAX_VALUE))
            assertFalse(all.truncated)
            assertEquals(listOf("beta", "Zfolder", "aFile.txt", "cFile.txt"), all.entries.map { it.name })
            val file = all.entries[2]
            assertEquals(WorkspaceEntryKind.File, file.kind)
            assertEquals(3L, file.sizeBytes)
            assertTrue(file.readable)
            assertEquals("abc", files.read(ReadWorkspaceFile(all.rootDirectory, file.path)).textContent)
        }
    }

    @Test
    fun textAssetsUseStrictUtf8AndTheirDeclaredTypes(): Unit = runBlocking {
        inWorkspace { root, files ->
            val cases = listOf(
                Triple("readme.MD", "text/markdown", WorkspaceFilePreviewKind.Markdown),
                Triple("index.html", "text/html", WorkspaceFilePreviewKind.Html),
                Triple("image.svg", "image/svg+xml", WorkspaceFilePreviewKind.Text),
                Triple("style.css", "text/css", WorkspaceFilePreviewKind.Text),
                Triple("app.js", "text/javascript", WorkspaceFilePreviewKind.Text),
                Triple("data.json", "application/json", WorkspaceFilePreviewKind.Text),
                Triple("data.xml", "application/xml", WorkspaceFilePreviewKind.Text),
                Triple("notes.txt", "text/plain", WorkspaceFilePreviewKind.Text),
                Triple("Makefile", "text/plain", WorkspaceFilePreviewKind.Text),
            )
            for ((name, mime, kind) in cases) {
                val content = if (name.endsWith(".svg")) "<svg/>" else "contents 文本\n"
                fs.writeString(Path(root, name), content)
                val result = files.read(ReadWorkspaceFile(root.toString(), name))
                assertEquals(kind, result.kind, name)
                assertEquals(mime, result.mimeType, name)
                assertEquals(content, result.textContent, name)
                assertNull(result.dataBase64)
                assertEquals(content.encodeToByteArray().size.toLong(), result.sizeBytes)
            }
            for (bytes in listOf(byteArrayOf(0, 1), byteArrayOf(0xc3.toByte(), 0x28))) {
                fs.writeBytes(Path(root, "opaque.txt"), bytes)
                val result = files.read(ReadWorkspaceFile(root.toString(), "opaque.txt"))
                assertEquals(WorkspaceFilePreviewKind.UnsupportedBinary, result.kind)
                assertNull(result.textContent)
                assertNull(result.dataBase64)
            }
        }
    }

    @Test
    fun oversizedMetadataShortCircuitsAndGrowingFilesStayBounded(): Unit = runBlocking {
        inWorkspace { root, files ->
            val path = root.toString()
            val oversized = Path(root, "large.txt")
            fs.writeBytes(oversized, ByteArray(512 * 1024 + 1))
            fs.writeBytes(Path(root, "large.bin"), ByteArray(2 * 1024 * 1024 + 1))
            fs.writeString(Path(root, "small.txt"), "1234")
            val cannotOpen = object : CoroutineFileSystem by fs {
                override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R =
                    error("oversized files must not be opened")
            }
            val metadataOnly = ClientAgentWorkspaceFiles(ClientAgentPathResolver(currentOsPlatform(), cannotOpen))
            for ((name, maxBytes) in listOf("large.txt" to Long.MAX_VALUE, "large.bin" to Long.MAX_VALUE, "small.txt" to 3L)) {
                val result = metadataOnly.read(ReadWorkspaceFile(path, name, maxBytes))
                assertEquals(WorkspaceFilePreviewKind.TooLarge, result.kind)
                assertNotNull(result.reason)
                assertNull(result.textContent)
                assertNull(result.dataBase64)
            }
            assertEquals("1234", files.read(ReadWorkspaceFile(path, "small.txt", maxBytes = 4L)).textContent)
            val growing = object : CoroutineFileSystem by fs {
                override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R {
                    fs.writeString(path, "123456789")
                    return fs.useSource(path, block)
                }
            }
            val racing = ClientAgentWorkspaceFiles(ClientAgentPathResolver(currentOsPlatform(), growing))
            val result = racing.read(ReadWorkspaceFile(path, "small.txt", maxBytes = 4))
            assertEquals(WorkspaceFilePreviewKind.TooLarge, result.kind)
            assertEquals(5L, result.sizeBytes)
        }
    }

    @Test
    fun imageMagicAndHeaderDimensionsGateBinaryPayloads(): Unit = runBlocking {
        inWorkspace { root, files ->
            val png = headerBytes("89504e470d0a1a0a 0000000d 49484452 00000002 00000003")
            val jpeg = headerBytes("ffd8 ffc0 0008 08 0003 0002 01")
            val gif = headerBytes("474946383961 0200 0300")
            val webp = headerBytes("52494646 16000000 57454250 56503858 0a000000 00000000 010000 020000")
            val bmp = headerBytes("424d 1a000000 00000000 1a000000 0c000000 0200 0300 0100 1800")
            for ((name, bytes, mime) in listOf(
                Triple("image.png", png, "image/png"),
                Triple("image.jpg", jpeg, "image/jpeg"),
                Triple("image.gif", gif, "image/gif"),
                Triple("image.webp", webp, "image/webp"),
                Triple("image.bmp", bmp, "image/bmp"),
                Triple("no-extension", png, "image/png"),
            )) {
                fs.writeBytes(Path(root, name), bytes)
                val result = files.read(ReadWorkspaceFile(root.toString(), name))
                assertEquals(WorkspaceFilePreviewKind.Image, result.kind, name)
                assertEquals(mime, result.mimeType, name)
                assertEquals(2, result.imageWidth, name)
                assertEquals(3, result.imageHeight, name)
                assertContentEquals(bytes, Base64.decode(assertNotNull(result.dataBase64)))
            }
            for ((name, bytes) in listOf("fake.jpg" to png, "broken.png" to png.copyOf(12), "fake.png" to "text".encodeToByteArray())) {
                fs.writeBytes(Path(root, name), bytes)
                val result = files.read(ReadWorkspaceFile(root.toString(), name))
                assertEquals(WorkspaceFilePreviewKind.UnsupportedBinary, result.kind, name)
                assertNull(result.dataBase64)
            }
            png[18] = 0x10
            png[19] = 1
            fs.writeBytes(Path(root, "wide.png"), png)
            val wide = files.read(ReadWorkspaceFile(root.toString(), "wide.png"))
            assertEquals(WorkspaceFilePreviewKind.TooLarge, wide.kind)
            assertEquals(4097, wide.imageWidth)
            assertNull(wide.dataBase64)
        }
    }

    @Test
    fun webFontPayloadsHaveSpecificMimesAndRequireMagic(): Unit = runBlocking {
        inWorkspace { root, files ->
            for ((name, signature) in listOf(
                "woff" to "774f4646", "woff2" to "774f4632", "ttf" to "00010000", "otf" to "4f54544f",
            )) {
                val font = headerBytes(signature).copyOf(48)
                fs.writeBytes(Path(root, "font.$name"), font)
                val result = files.read(ReadWorkspaceFile(root.toString(), "font.$name"))
                assertEquals("font/$name", result.mimeType)
                assertEquals(WorkspaceFilePreviewKind.Text, result.kind)
                assertNull(result.textContent)
                assertContentEquals(font, Base64.decode(assertNotNull(result.dataBase64)))
            }
            fs.writeString(Path(root, "not-a-font.woff"), "not a font")
            assertEquals(
                WorkspaceFilePreviewKind.UnsupportedBinary,
                files.read(ReadWorkspaceFile(root.toString(), "not-a-font.woff")).kind,
            )
        }
    }

    @Test
    fun traversalAndSiblingPrefixDoNotReachInjectedOpener(): Unit = runBlocking {
        val sandbox = createTempTestDirectory("workspace-path-boundary")
        val root = Path(sandbox, "workspace")
        val sibling = Path(sandbox, "workspace-sibling")
        val opened = mutableListOf<Path>()
        val files = ClientAgentWorkspaceFiles(ClientAgentPathResolver(currentOsPlatform(), fs)) {
            opened += it
            LocalFileOpened(true)
        }
        try {
            fs.createDirectories(root)
            fs.createDirectories(sibling)
            fs.writeString(Path(root, "inside.html"), "inside")
            val outside = Path(sibling, "outside.html")
            fs.writeString(outside, "outside")
            val rootPath = root.toString()
            assertFailsWith<IllegalArgumentException> { files.list(ListWorkspaceEntries(rootPath, sibling.toString())) }
            assertFailsWith<IllegalArgumentException> { files.read(ReadWorkspaceFile(rootPath, "../workspace/inside.html")) }
            assertFailsWith<IllegalArgumentException> { files.open(OpenWorkspaceFileLocally(rootPath, outside.toString())) }
            assertFailsWith<IllegalArgumentException> { files.open(OpenWorkspaceFileLocally(rootPath, rootPath)) }
            assertTrue(opened.isEmpty())
            assertEquals(LocalFileOpened(true), files.open(OpenWorkspaceFileLocally(rootPath, "inside.html")))
            assertEquals(listOf(fs.resolve(Path(root, "inside.html"))), opened)
        } finally {
            deleteRecursively(sandbox)
        }
    }

    @Test
    fun linuxHeadlessAndLauncherFailureAreReportedWithoutLaunchingGui(): Unit = runBlocking {
        val path = Path("/workspace/index.html")
        val noDesktop = openWorkspaceFileOnHost(OsPlatform.Linux, path, environment = { null }) {
            error("Headless host must not invoke the launcher")
        }
        assertFalse(noDesktop.started)
        assertTrue("DISPLAY" in noDesktop.message.orEmpty())

        val denied = LocalFileOpened(false, "launcher failed")
        val result = openWorkspaceFileOnHost(
            OsPlatform.Linux, path, environment = { if (it == "WAYLAND_DISPLAY") "wayland-0" else null },
        ) {
            assertEquals(path, it)
            denied
        }
        assertEquals(denied, result)
    }

    @Test
    fun windowsVirtualDrivePathsUseWindowsLexicalRulesAndCanonicalNames(): Unit = runBlocking {
        val virtualRoot = createTempTestDirectory("workspace-windows-paths")
        try {
            val workspace = Path(virtualRoot, "C", "Users", "Alice", "Documents")
            fs.createDirectories(workspace)
            fs.writeString(Path(workspace, "Readme.MD"), "# Windows")
            val files = ClientAgentWorkspaceFiles(
                ClientAgentPathResolver(OsPlatform.Windows, fs, virtualRootDirectory = virtualRoot),
            )
            val root = "c:/users/alice/documents"
            val listing = files.list(ListWorkspaceEntries(root, "."))
            assertEquals("C:\\Users\\Alice\\Documents", listing.rootDirectory)
            assertEquals("${listing.rootDirectory}\\Readme.MD", listing.entries.single().path)
            val content = files.read(ReadWorkspaceFile(root, "C:\\USERS\\Alice\\Documents\\README.md"))
            assertEquals(listing.entries.single().path, content.canonicalPath)
            assertEquals("# Windows", content.textContent)

            for (invalid in listOf("..\\Documents\\Readme.MD", "C:Readme.MD", "Readme.MD:stream", "Readme.MD.")) {
                assertFailsWith<IllegalArgumentException>(invalid) { files.read(ReadWorkspaceFile(root, invalid)) }
            }
        } finally {
            deleteRecursively(virtualRoot)
        }
    }

    private suspend fun inWorkspace(block: suspend (Path, ClientAgentWorkspaceFiles) -> Unit) {
        val root = createTempTestDirectory("workspace-preview")
        val files = ClientAgentWorkspaceFiles(ClientAgentPathResolver(currentOsPlatform(), fs))
        try {
            block(root, files)
        } finally {
            deleteRecursively(root)
        }
    }

    private val fs = SystemCoroutineFileSystem
}

private fun headerBytes(hex: String): ByteArray =
    hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
