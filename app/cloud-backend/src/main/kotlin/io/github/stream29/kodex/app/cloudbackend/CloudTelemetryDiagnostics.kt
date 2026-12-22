package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.LongCounter
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.context.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class DiagnosticLocation(val agentId: AgentId, val turnId: String)

/** Local only: bounded async writer, independent from both business I/O and OTLP. */
internal class CloudTelemetryDiagnostics(
    private val directory: Path,
    private val dropped: LongCounter,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger("kodex.telemetry")
    private val closed = AtomicBoolean(false)
    @Volatile private var shutdownForced = false
    private val lastWarnNanos = AtomicLong(System.nanoTime() - WARN_INTERVAL_NANOS)

    // Exclusively owned and released by the single writer thread.
    private var slotChannel: FileChannel? = null
    private var slotLock: FileLock? = null

    private val lane = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(QUEUE_CAPACITY),
        { worker ->
            Thread({
                try {
                    worker.run()
                } finally {
                    releaseSlot()
                }
            }, "kodex-otel-diagnostics").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun emit(
        span: SpanContext,
        location: DiagnosticLocation?,
        operation: String,
        outcome: String,
        failureMessage: String? = null,
        exceptionType: String? = null,
        cause: String? = null,
    ) {
        val bytes = try {
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val line = buildJsonObject {
                put("time", Instant.now().toString())
                put("diagnostic_id", id)
                if (span.isValid) {
                    put("trace_id", span.traceId)
                    put("span_id", span.spanId)
                }
                put("sampled", span.isSampled)
                put("operation", operation)
                put("outcome", outcome)
                failureMessage?.let { put("message", it.protectDiagnosticCredentials().boundDiagnostic()) }
                exceptionType?.let { put("exception_type", it) }
                cause?.let { put("cause", it.protectDiagnosticCredentials().boundDiagnostic()) }
                location?.let {
                    put("agent_id", it.agentId.value)
                    put("turn_id", it.turnId)
                }
            }.toString() + "\n"
            line.toByteArray(StandardCharsets.UTF_8)
        } catch (failure: Throwable) {
            recordDrop(DROPPED_CONSTRUCT_FAILURE) {
                logger.warn("Could not construct local diagnostic record", failure.forDiagnosticLog())
            }
            return
        }
        if (bytes.size.toLong() > MAX_FILE_BYTES) {
            recordDrop(DROPPED_REJECTED) {
                logger.warn(
                    "Rejected local diagnostic record exceeding $MAX_FILE_BYTES bytes (${bytes.size} bytes) at $directory",
                )
            }
            return
        }
        try {
            lane.execute { writeEncoded(bytes) }
        } catch (failure: RejectedExecutionException) {
            recordDrop(DROPPED_REJECTED) {
                logger.warn(
                    "Could not enqueue local diagnostic at ${directory.resolve(ACTIVE_FILE_NAME)}",
                    failure.forDiagnosticLog(),
                )
            }
        }
    }

    private fun writeEncoded(bytes: ByteArray) {
        try {
            ensureDirectory()
            if (!ensureSlot()) return
            val path = directory.resolve(ACTIVE_FILE_NAME)
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                validateOwnerRegularFile(path, "diagnostic")
                if (Files.size(path) + bytes.size.toLong() > MAX_FILE_BYTES) {
                    val previous = directory.resolve(PREVIOUS_FILE_NAME)
                    if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
                        check(Files.isRegularFile(previous, LinkOption.NOFOLLOW_LINKS)) {
                            "Not a regular diagnostic archive file: $previous"
                        }
                    }
                    Files.move(path, previous, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMISSIONS))
            }
            Files.write(path, bytes, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
        } catch (failure: Throwable) {
            if (isForcedShutdownInterruption(failure)) return
            recordDrop(DROPPED_WRITE_FAILURE) {
                logger.warn(
                    "Local diagnostic write failed at ${directory.resolve(ACTIVE_FILE_NAME)}",
                    failure.forDiagnosticLog(),
                )
            }
        }
    }

    private fun ensureDirectory() {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY_PERMISSIONS))
        }
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Not a diagnostic directory: $directory" }
        check(Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS) == OWNER_DIRECTORY_PERMISSIONS) {
            "Diagnostic directory must have mode 0700: $directory"
        }
    }

    private fun ensureSlot(): Boolean {
        if (slotLock?.isValid == true && slotChannel?.isOpen == true) return true
        releaseSlot()
        val lockPath = directory.resolve(LOCK_FILE_NAME)
        if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(lockPath, PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMISSIONS))
            } catch (_: FileAlreadyExistsException) {
                // Concurrent writer created the lock file first; validate below.
            }
        }
        validateOwnerRegularFile(lockPath, "diagnostic lock")
        val channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            throw failure
        }
        if (lock == null) {
            runCatching { channel.close() }
            recordDrop(DROPPED_REJECTED) {
                logger.warn("Local diagnostic slot is held by another active writer at $lockPath")
            }
            return false
        }
        slotChannel = channel
        slotLock = lock
        try {
            truncateDanglingTail(directory.resolve(ACTIVE_FILE_NAME))
        } catch (failure: Throwable) {
            releaseSlot()
            throw failure
        }
        return true
    }

    private fun validateOwnerRegularFile(path: Path, kind: String) {
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Not a regular $kind file: $path" }
        check(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) == OWNER_FILE_PERMISSIONS) {
            "Diagnostic file must have mode 0600: $path"
        }
    }

    private fun truncateDanglingTail(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        validateOwnerRegularFile(path, "diagnostic")
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size <= 0L) return
            val tailByte = ByteBuffer.allocate(1)
            readFullyAt(channel, tailByte, size - 1L)
            if (tailByte.get(0) == NEWLINE_BYTE) return

            val chunk = ByteArray(TRUNCATE_SCAN_CHUNK_BYTES)
            var end = size
            var truncatedSize = 0L
            while (end > 0L) {
                val start = maxOf(0L, end - chunk.size.toLong())
                val length = (end - start).toInt()
                val buffer = ByteBuffer.wrap(chunk, 0, length)
                readFullyAt(channel, buffer, start)
                var index = length - 1
                while (index >= 0) {
                    if (chunk[index] == NEWLINE_BYTE) {
                        truncatedSize = start + index + 1L
                        break
                    }
                    index--
                }
                if (truncatedSize > 0L) break
                end = start
            }
            channel.truncate(truncatedSize)
        }
    }

    private fun readFullyAt(channel: FileChannel, buffer: ByteBuffer, position: Long) {
        var offset = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, offset)
            if (read < 0) break
            offset += read.toLong()
        }
    }

    private fun releaseSlot() {
        val lock = slotLock
        slotLock = null
        val channel = slotChannel
        slotChannel = null
        if (lock != null) {
            runCatching { lock.release() }
        }
        if (channel != null) {
            runCatching { channel.close() }
        }
    }

    private fun isForcedShutdownInterruption(failure: Throwable): Boolean {
        if (!shutdownForced) return false
        if (Thread.currentThread().isInterrupted) return true
        return generateSequence(failure) { it.cause }.any {
            it is ClosedByInterruptException || it is InterruptedIOException || it is InterruptedException
        }
    }

    private inline fun recordDrop(attributes: Attributes, count: Long = 1L, warn: () -> Unit) {
        if (count <= 0L) return
        runCatching { dropped.add(count, attributes, Context.root()) }
        if (shouldLogWarn()) {
            runCatching { warn() }
        }
    }

    private fun shouldLogWarn(): Boolean {
        val now = System.nanoTime()
        while (true) {
            val previous = lastWarnNanos.get()
            if (now - previous < WARN_INTERVAL_NANOS) return false
            if (lastWarnNanos.compareAndSet(previous, now)) return true
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lane.shutdown()
        try {
            if (!lane.awaitTermination(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                shutdownForced = true
                val unexecuted = lane.shutdownNow()
                if (unexecuted.isNotEmpty()) {
                    recordDrop(DROPPED_SHUTDOWN_DISCARD, unexecuted.size.toLong()) {
                        logger.warn(
                            "Discarded ${unexecuted.size} pending local diagnostic record(s) after shutdown timeout at $directory",
                        )
                    }
                }
            }
        } catch (_: InterruptedException) {
            shutdownForced = true
            val unexecuted = lane.shutdownNow()
            if (unexecuted.isNotEmpty()) {
                recordDrop(DROPPED_SHUTDOWN_DISCARD, unexecuted.size.toLong()) {
                    logger.warn(
                        "Discarded ${unexecuted.size} pending local diagnostic record(s) after interrupted shutdown at $directory",
                    )
                }
            }
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        private const val QUEUE_CAPACITY = 256
        private const val MAX_FILE_BYTES = 4L * 1024L * 1024L
        private const val CLOSE_TIMEOUT_SECONDS = 1L
        private const val TRUNCATE_SCAN_CHUNK_BYTES = 8192
        private const val NEWLINE_BYTE: Byte = '\n'.code.toByte()
        private const val LOCK_FILE_NAME = "slot-0.lock"
        private const val ACTIVE_FILE_NAME = "failure-slot-0.jsonl"
        private const val PREVIOUS_FILE_NAME = "failure-slot-0.jsonl.previous"
        private val WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60)
        private val OWNER_DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------")
        private val OWNER_FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------")
        private val DROPPED_REJECTED = Attributes.builder()
            .put("signal", "diagnostics").put("reason", "rejected").build()
        private val DROPPED_CONSTRUCT_FAILURE = Attributes.builder()
            .put("signal", "diagnostics").put("reason", "construct_failure").build()
        private val DROPPED_WRITE_FAILURE = Attributes.builder()
            .put("signal", "diagnostics").put("reason", "write_failure").build()
        private val DROPPED_SHUTDOWN_DISCARD = Attributes.builder()
            .put("signal", "diagnostics").put("reason", "shutdown_discard").build()
    }
}
