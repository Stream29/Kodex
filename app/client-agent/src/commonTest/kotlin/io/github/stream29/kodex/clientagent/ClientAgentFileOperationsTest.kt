package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.utils.HttpResponseReceived
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAgentFileOperationsTest {
    @Test
    fun digestIncludesEverySegmentOfALargeReadAndItsShortTail(): Unit = runBlocking {
        val payload = ByteArray(64 * 1024 + 17) { (it % 251).toByte() }
        val fs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
            override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R {
                val input = Buffer().apply { write(payload) }
                val source = object : CoroutineRawSource {
                    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
                        input.readAtMostTo(sink, byteCount)
                    override suspend fun close() = input.clear()
                }
                return try { block(source) } finally { source.close() }
            }
        }
        assertEquals(SHA256().digest(payload).toHexString(), fs.fileSha256(Path("multi-segment")))
    }

    @Test
    fun metadataAndMutationsUseTheRequestedWorkingDirectory(): Unit = runBlocking {
        val dir = createTempTestDirectory("daemon-vfs-metadata")
        val system = SystemCoroutineFileSystem
        var bodyReads = 0
        val fs = object : CoroutineFileSystem by system {
            override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R {
                bodyReads++
                return system.useSource(path, block)
            }
        }
        val opened = CompletableDeferred<Path>()
        val files = ClientAgentFileOperations(
            ClientAgentPathResolver(currentOsPlatform(), fs, userHomeOverride = dir),
            { error("Metadata operations must not start HTTP") },
        ) { opened.complete(it); LocalFileOpened(true) }
        try {
            val base = system.resolve(dir).toString()
            val work = files.createDirectory(EnvironmentOperation.CreateDirectory("project/work"))
            assertEquals(FileKind.Directory, work.kind)
            assertFailsWith<IllegalArgumentException> {
                files.createDirectory(EnvironmentOperation.CreateDirectory("missing/child", base, createParents = false))
            }
            files.createDirectory(EnvironmentOperation.CreateDirectory("z-dir", work.canonicalPath, createParents = false))
            files.createDirectory(EnvironmentOperation.CreateDirectory("B-dir", work.canonicalPath))
            fs.writeString(Path(dir, "project", "work", "A.txt"), "abc")
            val file = files.stat(EnvironmentOperation.StatFile("./A.txt", "project/work"))
            assertEquals(FileKind.File, file.kind)
            assertEquals(3L, file.sizeBytes)
            assertTrue(file.readable)
            assertNull(file.sha256)
            val entries = files.list(EnvironmentOperation.ListDirectory(workingDirectory = "~/project/work", maxEntries = 2))
            assertEquals(work.canonicalPath, entries.canonicalPath)
            assertEquals(listOf("B-dir", "z-dir"), entries.entries.map { it.name })
            assertTrue(entries.truncated)
            assertEquals(3, entries.totalCount)
            assertEquals(2, files.list(EnvironmentOperation.ListDirectory(work.canonicalPath, directoriesOnly = true)).totalCount)
            assertEquals(0, bodyReads)
            assertEquals(sha("abc"), files.stat(EnvironmentOperation.StatFile(file.canonicalPath, includeSha256 = true)).sha256)
            assertEquals(1, bodyReads)
            val absent = files.stat(EnvironmentOperation.StatFile("missing/deeper/file", work.canonicalPath))
            assertFalse(absent.exists)
            assertEquals(work.canonicalPath, absent.nearestExistingAncestor)

            val moved = files.move(EnvironmentOperation.MoveFile("A.txt", "../renamed.txt", work.canonicalPath))
            assertFalse(files.stat(EnvironmentOperation.StatFile(file.canonicalPath)).exists)
            assertEquals(LocalFileOpened(true), files.open(EnvironmentOperation.OpenFileLocally("../renamed.txt", work.canonicalPath)))
            assertEquals(moved.canonicalPath, opened.await().toString())
            fs.writeString(Path(dir, "project", "already.txt"), "unchanged")
            assertFailsWith<IllegalArgumentException> {
                files.move(EnvironmentOperation.MoveFile(moved.canonicalPath, "../already.txt", work.canonicalPath))
            }
            assertTrue(files.move(EnvironmentOperation.MoveFile(moved.canonicalPath, "../already.txt", work.canonicalPath, true)).exists)
            assertTrue(files.delete(EnvironmentOperation.DeleteFile(work.canonicalPath, recursive = true)).existed)
            assertFalse(files.delete(EnvironmentOperation.DeleteFile(moved.canonicalPath, mustExist = false)).existed)
            assertFailsWith<IllegalArgumentException> { files.delete(EnvironmentOperation.DeleteFile(moved.canonicalPath)) }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun websocketDispatchUsesAuthenticatedStreamingAndFastFailuresSendNothing(): Unit = runBlocking {
        val dir = createTempTestDirectory("daemon-vfs-transfer")
        val fs = SystemCoroutineFileSystem
        val puts = Channel<Pair<String, FileTransferDigest>>(Channel.UNLIMITED)
        val gets = Channel<String>(Channel.UNLIMITED)
        val envId = EnvironmentId("vfs-file-test")
        val chunk = ByteArray(64 * 1024) { (it % 251).toByte() }
        val largeChunks = 260
        val largeSha = SHA256().also { hash -> repeat(largeChunks) { hash.update(chunk, 0, chunk.size) } }.digest().toHexString()
        val server = MockBackendWsServer(
            putFile = { call ->
                assertEquals("Bearer vfs-token", call.request.headers[HttpHeaders.Authorization])
                val input = call.receiveChannel()
                val buffer = ByteArray(16 * 1024)
                val digest = SHA256()
                var total = 0L
                while (true) {
                    val size = input.readAvailable(buffer, 0, buffer.size)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                    total += size
                }
                puts.send(call.parameters["transferId"].orEmpty() to FileTransferDigest(total, digest.digest().toHexString()))
                call.respond(HttpStatusCode.NoContent)
            },
            getFile = { call ->
                assertEquals("Bearer vfs-token", call.request.headers[HttpHeaders.Authorization])
                val id = call.parameters["transferId"].orEmpty()
                gets.send(id)
                call.respondBytesWriter(contentType = ContentType.Application.OctetStream) {
                    when (id) {
                        "large-create" -> repeat(largeChunks) { writeFully(chunk, 0, chunk.size); flush() }
                        "empty-create" -> Unit
                        else -> error("Unexpected HTTP GET: $id")
                    }
                }
            },
        )
        try {
            val backend = server.start()
            val delegate = DefaultClientAgentExecutor()
            val wrapper = object : ClientAgentExecutor by delegate {}
            val daemon = ClientAgentDaemon(
                this,
                ClientAgentConfig(backend, "vfs-token", envId, "VFS File Test", allowInsecureLoopback = true),
                wrapper,
                null,
                TestDaemonProtocolVersion,
                env = { if (it == "KODEX_HOME") dir.toString() else null },
            )
            try {
                daemon.start()
                val hello = server.awaitConnection(envId).hello
                val workingDirectory = hello.kodexHome
                assertEquals(fs.resolve(dir).toString(), workingDirectory)
                assertEquals(TestDaemonProtocolVersion, hello.protocolVersion)
                suspend fun execute(id: String, operation: EnvironmentOperation): EnvironmentOperationResult {
                    val call = ExecutionCallId(id)
                    server.dispatch(envId, call, operation)
                    val outcome = server.awaitResult(call).outcome
                    return assertIs<EnvironmentCallOutcome.Succeeded>(
                        outcome, "$id: ${(outcome as? EnvironmentCallOutcome.ToolError)?.message}",
                    ).result
                }
                fs.writeString(Path(dir, "text"), "abcdef")
                val preflight = EnvironmentOperation.ReadFile("text", workingDirectory, "not-requested")
                assertIs<FileReadOutcome.TooLarge>(execute("too-large", preflight.copy(maxBytes = 2, length = 1)))
                val mismatch = assertIs<FileReadOutcome.RevisionMismatch>(
                    execute("mismatch", preflight.copy(ifMatchSha256 = sha("different"))),
                )
                assertEquals(sha("abcdef"), mismatch.stat.sha256)
                assertTrue(puts.tryReceive().isFailure)
                val range = assertIs<FileReadOutcome.Completed>(
                    execute("read-range", preflight.copy(transferId = "range", offset = 2, length = 3, ifMatchSha256 = sha("abcdef"))),
                )
                assertEquals("range" to FileTransferDigest(3, sha("cde")), puts.tryReceive().getOrThrow())
                assertEquals(3L, range.bytesTransferred)
                assertEquals(sha("cde"), range.sha256)
                assertEquals(sha("abcdef"), range.stat.sha256)

                val create = EnvironmentOperation.WriteFile("new/data", workingDirectory, "large-create", FileWriteCondition.CreateNew, true)
                val large = assertIs<FileWriteOutcome.Written>(execute("large-create", create))
                assertEquals("large-create", gets.tryReceive().getOrThrow())
                assertEquals(largeChunks.toLong() * chunk.size, large.bytesWritten)
                assertEquals(largeSha, large.sha256)
                assertEquals(largeSha, fs.fileSha256(Path(dir, "new", "data")))
                val conflict = assertIs<FileWriteOutcome.Conflict>(execute("duplicate-create", create.copy(transferId = "unused")))
                assertEquals(FileWriteConflictReason.AlreadyExists, conflict.reason)
                assertTrue(gets.tryReceive().isFailure)
                val largeRead = assertIs<FileReadOutcome.Completed>(
                    execute("large-read", EnvironmentOperation.ReadFile("new/data", workingDirectory, "large-read")),
                )
                assertEquals("large-read" to FileTransferDigest(large.bytesWritten, largeSha), puts.tryReceive().getOrThrow())
                assertEquals(largeSha, largeRead.sha256)

                val empty = assertIs<FileWriteOutcome.Written>(execute("empty", create.copy(path = "empty", transferId = "empty-create")))
                assertEquals("empty-create", gets.tryReceive().getOrThrow())
                assertEquals(0L, empty.bytesWritten)
                assertEquals(sha(""), empty.sha256)
                val emptyRead = assertIs<FileReadOutcome.Completed>(
                    execute("empty-read", EnvironmentOperation.ReadFile("empty", workingDirectory, "empty-read", maxBytes = 0)),
                )
                assertEquals("empty-read" to FileTransferDigest(0, sha("")), puts.tryReceive().getOrThrow())
                assertEquals(0L, emptyRead.bytesTransferred)
            } finally {
                daemon.shutdown()
                delegate.close()
            }
        } finally {
            server.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun downloadsPublishAtomicallyAndDropUnpublishedFilesOnConflictFailureAndCancel(): Unit = runBlocking {
        val dir = createTempTestDirectory("daemon-vfs-write")
        val fs = SystemCoroutineFileSystem
        val received = Channel<String>(Channel.UNLIMITED)
        val allowPending = CompletableDeferred<Unit>()
        val allowCancelled = CompletableDeferred<Unit>()
        val partialResponses = listOf("truncated", "cancel", "cancel-create").associateWith { CompletableDeferred<Unit>() }
        val firstChunk = "new".encodeToByteArray()
        val server = MockBackendWsServer(getFile = { call ->
            val id = call.parameters["transferId"].orEmpty()
            call.respondBytesWriter(
                contentType = ContentType.Application.OctetStream,
                contentLength = if (id == "truncated") 99L else null,
            ) {
                writeFully(firstChunk, 0, firstChunk.size)
                flush()
                received.send(id)
                when (id) {
                    "pending" -> allowPending.await()
                    "cancel", "cancel-create" -> allowCancelled.await()
                    "truncated" -> {
                        partialResponses.getValue(id).await()
                        error("Injected HTTP disconnect")
                    }
                    else -> Unit
                }
            }
        })
        val http = createClientAgentHttpClient()
        try {
            val backend = server.start()
            val envId = EnvironmentId("vfs-atomics")
            // Server flush only queues data. Interrupt an observed response, not a pending GET
            // which a native HTTP stack can transparently reissue after a disconnect.
            http.monitor.subscribe(HttpResponseReceived) { response ->
                response.call.request.url.segments.lastOrNull()?.let { partialResponses[it]?.complete(Unit) }
            }
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(backend, "vfs-token", envId, "VFS atomics", allowInsecureLoopback = true),
                httpClient = http,
                protocolVersion = TestDaemonProtocolVersion,
            )
            try {
                daemon.start()
                server.awaitConnection(envId)
                val file = Path(dir, "target")
                fs.writeString(file, "old")
                val base = EnvironmentOperation.WriteFile("target", dir.toString(), "", FileWriteCondition.Overwrite)
                suspend fun dispatch(id: String, operation: EnvironmentOperation.WriteFile): ExecutionCallId =
                    ExecutionCallId(id).also { server.dispatch(envId, it, operation.copy(transferId = id)) }
                suspend fun expectRequest(id: String) = assertEquals(id, withTimeout(5_000L) { received.receive() })
                suspend fun outcome(callId: ExecutionCallId) = server.awaitResult(callId).outcome
                suspend fun conflict(callId: ExecutionCallId) = assertIs<FileWriteOutcome.Conflict>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(outcome(callId)).result,
                )
                val cas = base.copy(condition = FileWriteCondition.IfMatch(sha("old")))
                assertEquals(FileWriteConflictReason.NotFound, conflict(dispatch("missing", cas.copy(path = "missing"))).reason)
                assertEquals(FileWriteConflictReason.RevisionMismatch, conflict(dispatch("mismatch", cas.copy(
                    condition = FileWriteCondition.IfMatch(sha("wrong")),
                ))).reason)
                assertTrue(received.tryReceive().isFailure)

                val pending = dispatch("pending", cas)
                expectRequest("pending")
                assertEquals("old", fs.readString(file))
                val overwrite = dispatch("overwrite", base)
                expectRequest("overwrite")
                val published = assertIs<FileWriteOutcome.Written>(
                    assertIs<EnvironmentCallOutcome.Succeeded>(outcome(overwrite)).result,
                )
                assertEquals(sha("new"), published.sha256)
                assertEquals("new", fs.readString(file))
                allowPending.complete(Unit)
                val conflicted = conflict(pending)
                assertEquals(FileWriteConflictReason.RevisionMismatch, conflicted.reason)
                assertEquals(sha("new"), conflicted.actualStat?.sha256)
                val casSuccess = dispatch("cas-success", cas.copy(condition = FileWriteCondition.IfMatch(sha("new"))))
                expectRequest("cas-success")
                assertIs<FileWriteOutcome.Written>(assertIs<EnvironmentCallOutcome.Succeeded>(outcome(casSuccess)).result)

                for (id in listOf("truncated", "over-limit", "cancel", "cancel-create")) {
                    val operation = when (id) {
                        "over-limit" -> base.copy(maxBytes = 2)
                        "cancel-create" -> base.copy(path = "half-created", condition = FileWriteCondition.CreateNew)
                        else -> base
                    }
                    val callId = dispatch(id, operation)
                    expectRequest(id)
                    if (id.startsWith("cancel")) {
                        withTimeout(5_000L) { partialResponses.getValue(id).await() }
                        server.cancelCall(envId, callId, "test cancellation")
                        assertIs<EnvironmentCallOutcome.Cancelled>(outcome(callId))
                    } else {
                        assertIs<EnvironmentCallOutcome.ToolError>(outcome(callId))
                    }
                    assertEquals(listOf("target"), fs.list(dir).map { it.name })
                    assertEquals("new", fs.readString(file))
                }
            } finally {
                allowPending.complete(Unit)
                allowCancelled.complete(Unit)
                partialResponses.values.forEach { it.cancel() }
                daemon.shutdown()
            }
        } finally {
            http.close()
            server.close()
            deleteRecursively(dir)
        }
    }
}

private fun sha(text: String): String = SHA256().digest(text.encodeToByteArray()).toHexString()
