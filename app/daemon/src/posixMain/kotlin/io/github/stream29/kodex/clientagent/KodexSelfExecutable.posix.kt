@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import platform.posix.EINTR
import platform.posix.S_ISGID
import platform.posix.S_ISUID
import platform.posix.errno
import platform.posix.pread
import kotlin.concurrent.atomics.AtomicInt

private const val PosixSelfExecutableChunkBytes: Int = 64 * 1024

internal actual fun kodexInstallSelfOpener(): KodexSelfExecutableOpener? =
    kodexPosixSelfExecutableOpener()

/**
 * Platform-specific POSIX opener supplying a verified, non-alias stream of the currently
 * executing binary image for private install-only self-copy (`#11315:513`).
 */
internal expect fun kodexPosixSelfExecutableOpener(): KodexSelfExecutableOpener

/** Opens a verified streaming handle to the currently executing POSIX image, or `null` if unavailable. */
internal suspend fun openPosixSelfExecutable(): CoroutineRawSource? =
    kodexPosixSelfExecutableOpener().openSelfExecutable()

internal class PosixOpenedSelfExecutable(
    val fd: Int,
    val initialStat: PosixStatSnapshot,
    val headerPrefixBytes: ByteArray,
    val expectedRunningUuid: String? = null,
)

internal interface PosixSelfExecutableHost {
    fun openVerifiedHandle(): PosixOpenedSelfExecutable?

    fun statFd(fd: Int): PosixStatSnapshot?

    fun verifyHandleAtEof(
        fd: Int,
        initialStat: PosixStatSnapshot,
        streamedPrefix: ByteArray,
        expectedRunningUuid: String?,
    ): Boolean
}

internal class PosixVerifiedSelfExecutableOpener(
    private val host: PosixSelfExecutableHost,
) : KodexSelfExecutableOpener {

    override suspend fun openSelfExecutable(): CoroutineRawSource? {
        currentCoroutineContext().ensureActive()
        val fdSlot = AtomicInt(-1)
        try {
            val opened = withContext(Dispatchers.IO) {
                val handle = host.openVerifiedHandle() ?: return@withContext null
                fdSlot.store(handle.fd)
                handle
            } ?: return null
            currentCoroutineContext().ensureActive()
            val source = PosixVerifiedSelfExecutableSource(
                host = host,
                opened = opened,
            )
            if (!fdSlot.compareAndSet(opened.fd, -1)) {
                return null
            }
            return source
        } finally {
            val leakedFd = takeAtomicFd(fdSlot)
            if (leakedFd >= 0) {
                withContext(NonCancellable + Dispatchers.IO) {
                    closeRetryEintr(leakedFd)
                }
            }
        }
    }
}

internal fun preadChunkRetryEintr(
    fd: Int,
    buffer: ByteArray,
    offset: Int,
    count: Int,
    fileOffset: Long,
): Long {
    if (count <= 0) return 0L
    while (true) {
        val got = buffer.usePinned { pinned ->
            pread(fd, pinned.addressOf(offset), count.toULong(), fileOffset)
        }
        if (got >= 0L || errno != EINTR) return got
    }
}

internal fun preadExactFromFd(
    fd: Int,
    byteCount: Int,
    fileOffset: Long,
): ByteArray? {
    if (byteCount < 0 || fileOffset < 0L) return null
    if (byteCount == 0) return ByteArray(0)
    val result = ByteArray(byteCount)
    var total = 0
    while (total < byteCount) {
        val got = preadChunkRetryEintr(
            fd = fd,
            buffer = result,
            offset = total,
            count = byteCount - total,
            fileOffset = fileOffset + total.toLong(),
        )
        if (got <= 0L) return null
        total += got.toInt()
    }
    return result
}

internal fun normalizeAbsolutePosixSelfPath(raw: String): String? {
    if (raw.isEmpty() || '\u0000' in raw || !raw.startsWith('/')) return null
    val parts = raw.split('/')
    val clean = mutableListOf<String>()
    for (part in parts) {
        if (part.isEmpty() || part == ".") continue
        if (part == "..") return null
        clean.add(part)
    }
    return if (clean.isEmpty()) "/" else "/" + clean.joinToString("/")
}

private class PosixVerifiedSelfExecutableSource(
    private val host: PosixSelfExecutableHost,
    private val opened: PosixOpenedSelfExecutable,
) : CoroutineRawSource {

    private val fdHolder: AtomicInt = AtomicInt(opened.fd)
    private val expectedSize: Long = opened.initialStat.size
    private val expectedPrefix: ByteArray = opened.headerPrefixBytes
    private val capturedPrefix: ByteArray = ByteArray(opened.headerPrefixBytes.size)
    private val readBuffer: ByteArray = ByteArray(PosixSelfExecutableChunkBytes)
    private val trailingProbe: ByteArray = ByteArray(1)
    private var capturedPrefixLength: Int = 0
    private var offset: Long = 0L
    private var eofVerified: Boolean = false

    init {
        require(opened.fd >= 0) { "Self-executable descriptor must be open." }
        require(opened.initialStat.isRegularFile) { "Self-executable handle must refer to a regular file." }
        require(expectedSize in 1L..MaxKodexInstallationBinaryBytes) {
            "Self-executable size ($expectedSize) is outside valid binary bounds."
        }
        require(expectedPrefix.isNotEmpty() && expectedPrefix.size.toLong() <= expectedSize) {
            "Self-executable verified header prefix length (${expectedPrefix.size}) exceeds file size ($expectedSize)."
        }
    }

    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount must be non-negative: $byteCount" }
        currentCoroutineContext().ensureActive()
        if (fdHolder.load() < 0) {
            throw IOException("Running executable stream is closed.")
        }
        if (byteCount == 0L) return 0L
        if (eofVerified) return -1L

        return withContext(Dispatchers.IO) {
            val fd = fdHolder.load()
            if (fd < 0) {
                throw IOException("Running executable stream is closed.")
            }
            if (offset >= expectedSize) {
                verifyFinalEofState(fd)
                eofVerified = true
                return@withContext -1L
            }
            val remaining = expectedSize - offset
            val toRead = minOf(byteCount, remaining, readBuffer.size.toLong()).toInt()
            val got = preadChunkRetryEintr(
                fd = fd,
                buffer = readBuffer,
                offset = 0,
                count = toRead,
                fileOffset = offset,
            )
            if (got < 0L) {
                throw IOException("Failed reading running executable at offset $offset (${formatPosixErrno(errno)}).")
            }
            if (got == 0L) {
                throw IOException("Running executable truncated at $offset of $expectedSize bytes while streaming.")
            }
            val count = got.toInt()
            if (offset < expectedPrefix.size.toLong()) {
                val prefixOffset = offset.toInt()
                val overlap = minOf(count, expectedPrefix.size - prefixOffset)
                for (index in 0 until overlap) {
                    val actualByte = readBuffer[index]
                    if (actualByte != expectedPrefix[prefixOffset + index]) {
                        throw IOException("Running executable header mutated during streaming.")
                    }
                    capturedPrefix[prefixOffset + index] = actualByte
                }
                val nextLength = prefixOffset + overlap
                if (nextLength > capturedPrefixLength) {
                    capturedPrefixLength = nextLength
                }
            }
            offset += got
            sink.write(readBuffer, 0, count)
            got
        }
    }

    override suspend fun close() {
        val fd = takeAtomicFd(fdHolder)
        if (fd >= 0) {
            withContext(NonCancellable + Dispatchers.IO) {
                closeRetryEintr(fd)
            }
        }
    }

    private fun verifyFinalEofState(fd: Int) {
        val extra = preadChunkRetryEintr(
            fd = fd,
            buffer = trailingProbe,
            offset = 0,
            count = 1,
            fileOffset = offset,
        )
        if (extra < 0L) {
            throw IOException("Failed probing EOF on running executable (${formatPosixErrno(errno)}).")
        }
        if (extra > 0L) {
            throw IOException("Running executable grew past verified size ($expectedSize bytes) while streaming.")
        }
        if (capturedPrefixLength != expectedPrefix.size || !capturedPrefix.contentEquals(expectedPrefix)) {
            throw IOException("Running executable header prefix failed final equality check.")
        }
        val after = host.statFd(fd)
            ?: throw IOException("Post-stream fstat failed on running executable (${formatPosixErrno(errno)}).")
        val before = opened.initialStat
        if (!after.isRegularFile ||
            after.dev != before.dev ||
            after.ino != before.ino ||
            after.size != before.size ||
            after.mtimeEpochMs != before.mtimeEpochMs ||
            (after.mode and (S_ISUID or S_ISGID)) != 0
        ) {
            throw IOException("Running executable metadata changed while streaming.")
        }
        if (!host.verifyHandleAtEof(fd, before, capturedPrefix, opened.expectedRunningUuid)) {
            throw IOException("Running executable image evidence failed final EOF verification.")
        }
    }
}

private fun takeAtomicFd(slot: AtomicInt): Int {
    while (true) {
        val current = slot.load()
        if (current < 0) return -1
        if (slot.compareAndSet(current, -1)) return current
    }
}
