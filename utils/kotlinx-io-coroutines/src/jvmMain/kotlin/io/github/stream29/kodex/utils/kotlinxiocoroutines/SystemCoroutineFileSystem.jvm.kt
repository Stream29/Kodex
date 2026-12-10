package io.github.stream29.kodex.utils.kotlinxiocoroutines

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.asSink
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
internal actual val IoDispatcher: CoroutineDispatcher =
    Dispatchers.IO.limitedParallelism(4, "Kodex.FileIO")

public actual val SystemCoroutineFileSystem: CoroutineFileSystem =
    JvmCoroutineFileSystem(SystemFileSystem)

private class JvmCoroutineFileSystem(
    private val delegate: FileSystem,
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
        withContext(IoDispatcher) {
            val nioPath = Paths.get(path.toString())
            val attributes = try {
                Files.readAttributes(nioPath, BasicFileAttributes::class.java)
            } catch (_: NoSuchFileException) {
                return@withContext null
            }
            FileFingerprint(
                size = attributes.size(),
                lastModifiedAtNanoseconds = attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                fileKey = attributes.fileKey()?.toString(),
            )
        }

    override suspend fun resolve(path: Path): Path =
        withContext(IoDispatcher) { delegate.resolve(path) }

    override suspend fun list(directory: Path): Collection<Path> =
        withContext(IoDispatcher) { delegate.list(directory) }

    override suspend fun <R> useSource(
        path: Path,
        block: suspend (CoroutineRawSource) -> R,
    ): R = withContext(IoDispatcher) {
        JvmCoroutineRawSource(delegate.source(path)).use {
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
        val rawSink = if (mustCreate) {
            val options = if (append) {
                arrayOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
            } else {
                arrayOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            }
            Files.newOutputStream(Paths.get(path.toString()), *options).asSink()
        } else {
            delegate.sink(path, append)
        }
        JvmCoroutineRawSink(rawSink).use {
            currentCoroutineContext().ensureActive()
            block(it)
        }
    }

    override suspend fun protectPrivateFile(path: Path): Unit =
        withContext(IoDispatcher) {
            try {
                Files.setPosixFilePermissions(
                    Paths.get(path.toString()),
                    PosixFilePermissions.fromString("rw-------"),
                )
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystems (e.g. Windows) rely on user-profile ACLs.
            }
        }
}

private class JvmCoroutineRawSource(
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

private class JvmCoroutineRawSink(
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
