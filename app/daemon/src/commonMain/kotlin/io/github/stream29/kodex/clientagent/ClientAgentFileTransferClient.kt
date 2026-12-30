package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePut
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.content.OutgoingContent
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readTo
import org.kotlincrypto.hash.sha2.SHA256

internal data class FileTransferDigest(val bytes: Long, val sha256: String)

internal class ClientAgentFileTransferClient(
    private val httpClient: HttpClient,
    private val httpBaseUrl: String,
    private val token: String,
) {
    private fun endpoint(transferId: String): String {
        require(transferId.isNotBlank() && transferId != "." && transferId != "..") { "Invalid file transfer ID." }
        return "${httpBaseUrl.trimEnd('/')}$AgentFileTransferPathPrefix/${transferId.encodeURLPathPart()}"
    }

    suspend fun put(
        transferId: String,
        source: CoroutineRawSource,
        offset: Long,
        length: Long,
    ): FileTransferDigest {
        val result = CompletableDeferred<FileTransferDigest>()
        val body = object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Application.OctetStream
            override val contentLength = length

            override suspend fun writeTo(channel: ByteWriteChannel) {
                val digest = SHA256()
                if (length != 0L) {
                    source.skipFileBytes(offset)
                    var sent = 0L
                    source.consumeFileBytes(length) { bytes, count ->
                        digest.update(bytes, 0, count)
                        sent += count
                        // The server may answer as soon as the final byte is visible.
                        if (sent == length) result.complete(FileTransferDigest(length, digest.digest().toHexString()))
                        channel.writeFully(bytes, 0, count)
                    }
                }
            }
        }
        // A zero-byte HTTP body need not invoke the writer on every engine.
        if (length == 0L) result.complete(FileTransferDigest(0, SHA256().digest().toHexString()))
        val requestBuilder = HttpRequestBuilder().apply {
            url(endpoint(transferId))
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(body)
        }
        val requestJob = requestBuilder.executionContext
        return try {
            httpClient.preparePut(requestBuilder).execute { response ->
                check(response.status.isSuccess()) { "File upload failed (HTTP ${response.status.value})." }
                check(result.isCompleted) { "Backend acknowledged the upload before its request body completed." }
                result.await()
            }
        } finally {
            withContext(NonCancellable) {
                requestJob.cancelAndJoin()
            }
        }
    }

    suspend fun get(transferId: String, sink: CoroutineRawSink, maxBytes: Long?): FileTransferDigest =
        httpClient.prepareGet(endpoint(transferId)) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.AcceptEncoding, "identity")
        }.execute { response ->
            check(response.status == HttpStatusCode.OK) { "File download failed (HTTP ${response.status.value})." }
            val expected = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (maxBytes != null && expected != null) enforceWriteLimit(expected <= maxBytes, maxBytes)
            val input = response.bodyAsChannel()
            val buffer = Buffer()
            val bytes = ByteArray(FileTransferChunkSize)
            val digest = SHA256()
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                // Once the limit is reached, read at most one byte to distinguish EOF from overflow.
                val remaining = maxBytes?.minus(total)
                val limit = if (remaining == null || remaining >= bytes.size) bytes.size else remaining.toInt() + 1
                val count = input.readAvailable(bytes, 0, limit)
                if (count < 0) break
                if (count == 0) continue
                if (maxBytes != null) enforceWriteLimit(count <= maxBytes - total, maxBytes)
                digest.update(bytes, 0, count)
                buffer.write(bytes, 0, count)
                sink.write(buffer, count.toLong())
                total += count
            }
            input.closedCause?.let { throw it }
            check(expected == null || expected == total) { "File download ended at $total of $expected bytes." }
            sink.flush()
            FileTransferDigest(total, digest.digest().toHexString())
        }
}

private const val FileTransferChunkSize = 64 * 1024

private suspend fun CoroutineRawSource.skipFileBytes(count: Long) {
    val buffer = Buffer()
    var remaining = count
    while (remaining > 0L) {
        currentCoroutineContext().ensureActive()
        val read = readAtMostTo(buffer, minOf(remaining, FileTransferChunkSize.toLong()))
        check(read >= 0) { "File was truncated before the requested offset." }
        remaining -= read
        buffer.clear()
    }
}

internal suspend fun CoroutineFileSystem.fileSha256(path: Path, beforeRead: Boolean = false): String {
    val digest = SHA256()
    useRegular(path, beforeRead = beforeRead) { source ->
        source.consumeFileBytes { bytes, count -> digest.update(bytes, 0, count) }
    }
    return digest.digest().toHexString()
}

private suspend fun CoroutineRawSource.consumeFileBytes(
    length: Long? = null,
    consume: suspend (ByteArray, Int) -> Unit,
) {
    val buffer = Buffer()
    val bytes = ByteArray(FileTransferChunkSize)
    var remaining = length
    while (remaining != 0L) {
        currentCoroutineContext().ensureActive()
        val count = readAtMostTo(buffer, minOf(remaining ?: Long.MAX_VALUE, bytes.size.toLong()))
        if (count < 0L) {
            check(remaining == null) { "File was truncated during transfer." }
            break
        }
        if (count == 0L) continue
        // One file read can span several Buffer segments. Consume all of them before hashing or sending.
        buffer.readTo(bytes, 0, count.toInt())
        consume(bytes, count.toInt())
        remaining = remaining?.minus(count)
    }
}

private fun enforceWriteLimit(withinLimit: Boolean, maxBytes: Long) {
    if (!withinLimit) throw ClientAgentToolException("file_too_large", "File download exceeds maxBytes ($maxBytes).")
}
