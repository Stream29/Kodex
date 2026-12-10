package io.github.stream29.kodex.utils.kotlinxiocoroutines

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path

internal class BlockingCoroutineFileSystem(
    private val delegate: FileSystem,
    private val exclusiveSink: (Path, Boolean) -> CoroutineRawSink,
    private val fingerprint: (Path) -> FileFingerprint?,
    private val protectPrivateFile: (Path) -> Unit,
) : CoroutineFileSystem {
    override suspend fun exists(path: Path): Boolean =
        withContext(IoDispatcher) { delegate.exists(path) }

    override suspend fun delete(path: Path, mustExist: Boolean): Unit =
        withContext(IoDispatcher) { delegate.delete(path, mustExist) }

    override suspend fun createDirectories(path: Path, mustCreate: Boolean): Unit =
        withContext(IoDispatcher) { delegate.createDirectories(path, mustCreate) }

    override suspend fun atomicMove(source: Path, destination: Path): Unit =
        withContext(IoDispatcher) { delegate.atomicMove(source, destination) }

    override suspend fun metadataOrNull(path: Path): FileMetadata? =
        withContext(IoDispatcher) { delegate.metadataOrNull(path) }

    override suspend fun fingerprintOrNull(path: Path): FileFingerprint? =
        withContext(IoDispatcher) { fingerprint(path) }

    override suspend fun resolve(path: Path): Path =
        withContext(IoDispatcher) { delegate.resolve(path) }

    override suspend fun list(directory: Path): Collection<Path> =
        withContext(IoDispatcher) { delegate.list(directory) }

    override suspend fun <R> useSource(
        path: Path,
        block: suspend (CoroutineRawSource) -> R,
    ): R = withContext(IoDispatcher) {
        BlockingCoroutineRawSource(delegate.source(path)).use {
            currentCoroutineContext().ensureActive()
            block(it)
        }
    }

    override suspend fun <R> useSink(
        path: Path,
        append: Boolean,
        mustCreate: Boolean,
        block: suspend (CoroutineRawSink) -> R,
    ): R = withContext(IoDispatcher) {
        val sink = if (mustCreate) {
            exclusiveSink(path, append)
        } else {
            BlockingCoroutineRawSink(delegate.sink(path, append))
        }
        sink.use {
            currentCoroutineContext().ensureActive()
            block(it)
        }
    }

    override suspend fun protectPrivateFile(path: Path): Unit =
        withContext(IoDispatcher) { protectPrivateFile.invoke(path) }
}

private class BlockingCoroutineRawSource(
    private val delegate: RawSource,
) : CoroutineRawSource {
    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount: $byteCount" }
        if (byteCount == 0L) return 0L
        return withContext(IoDispatcher) {
            delegate.readAtMostTo(sink, minOf(byteCount, CoroutineIoSegmentByteCount.toLong()))
        }
    }

    override suspend fun close(): Unit =
        withContext(IoDispatcher) { delegate.close() }
}

internal class BlockingCoroutineRawSink(
    private val delegate: RawSink,
) : CoroutineRawSink {
    override suspend fun write(source: Buffer, byteCount: Long) {
        require(byteCount >= 0L) { "byteCount: $byteCount" }
        withContext(IoDispatcher) {
            var remaining = byteCount
            while (remaining > 0L) {
                val writeByteCount = minOf(remaining, CoroutineIoSegmentByteCount.toLong())
                delegate.write(source, writeByteCount)
                remaining -= writeByteCount
            }
        }
    }

    override suspend fun flush(): Unit =
        withContext(IoDispatcher) { delegate.flush() }

    override suspend fun close(): Unit =
        withContext(IoDispatcher) { delegate.close() }
}
