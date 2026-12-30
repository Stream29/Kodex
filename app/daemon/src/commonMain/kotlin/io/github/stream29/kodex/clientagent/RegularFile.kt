package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.readBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path

internal expect fun hostProcessPath(path: Path): Boolean
internal expect fun openHostRegular(path: Path, beforeRead: Boolean = false): RegularSource?

internal fun descriptorRejected(): Nothing = throw ClientAgentToolException(
    "PROCESS_FD_PATH_UNSUPPORTED", "Process descriptor paths are unsupported. Use a regular file.",
)

internal fun specialFileRejected(beforeRead: Boolean = false): Nothing = throw ClientAgentToolException(
    if (beforeRead) FileReadError.NotRegular else "NON_REGULAR_FILE_UNSUPPORTED",
    "Expected a regular file, not a pipe, directory or device.",
)

internal abstract class RegularSource : CoroutineRawSource {
    private val buffer = ByteArray(64 * 1024)
    protected abstract fun read(bytes: ByteArray, count: Int): Int
    final override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0)
        if (byteCount == 0L) return 0L
        val n = read(buffer, minOf(byteCount, buffer.size.toLong()).toInt())
        if (n < 0) throw IOException("File read failed.")
        if (n == 0) return -1L
        sink.write(buffer, 0, n)
        return n.toLong()
    }
}

internal suspend fun CoroutineFileSystem.isDescriptor(path: Path): Boolean =
    this === SystemCoroutineFileSystem && withContext(Dispatchers.IO) { hostProcessPath(path) }

internal suspend fun CoroutineFileSystem.checkAuthEntry(path: Path) {
    if (isDescriptor(path)) descriptorRejected()
    val metadata = if (this === SystemCoroutineFileSystem) withContext(Dispatchers.IO) { hostContextMetadataOrNull(path) }
        else metadataOrNull(path)
    if (metadata?.isRegularFile == false) specialFileRejected()
}

internal suspend fun <T> CoroutineFileSystem.useRegular(
    path: Path,
    beforeRead: Boolean = false,
    block: suspend (CoroutineRawSource) -> T,
): T {
    if (this !== SystemCoroutineFileSystem) return useSource(path, block)
    return withContext(Dispatchers.IO) {
        val source = openHostRegular(path, beforeRead) ?: if (beforeRead) {
            throw ClientAgentToolException(FileReadError.NotFound, "File not found: $path")
        } else {
            throw IOException("File not found: $path")
        }
        try { block(source) } finally { source.close() }
    }
}

internal suspend fun CoroutineFileSystem.readAuthOrNull(path: Path): String? {
    if (this !== SystemCoroutineFileSystem) {
        checkAuthEntry(path)
        return if (fingerprintOrNull(path) == null) null else readString(path)
    }
    return withContext(Dispatchers.IO) {
        val source = openHostRegular(path) ?: return@withContext null
        try { source.readBytes().decodeToString(throwOnInvalidSequence = true) } finally { source.close() }
    }
}
