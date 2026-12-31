@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.wininstall.kodex_win_close_handle
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_open_running_self_image
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_pread_handle
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_verify_running_self_eof
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlin.concurrent.atomics.AtomicLong

private const val WindowsSelfInvalidHandle: Long = 0L
private const val WindowsSelfChunkBytes: Int = 64 * 1024
private const val WindowsSelfMaxHeaderBytes: Int = 256 * 1024
private const val WindowsSelfVolIdCap: Int = 64
private const val WindowsSelfFileIdCap: Int = 64
private const val WindowsSelfReleaseIdCap: Int = 256
private const val WindowsSelfDetailCap: Int = 512

private val WindowsKodexSelfExecutableOpener: KodexSelfExecutableOpener =
    WindowsVerifiedSelfExecutableOpener(Win32KodexSelfExecutableHost)

/**
 * Windows install-only running-executable self-copy opener (`#11315:513`).
 *
 * Opens the currently executing `kodex.exe` via kernel process image resolution without trusting
 * `argv[0]`, `PATH`, or reparse aliases, verifies exact PE32+ header, section table, and embedded
 * `.kdxrel` release identity equality against the loaded in-memory image before streaming and at EOF,
 * and never alters file permissions.
 */
internal actual fun kodexInstallSelfOpener(): KodexSelfExecutableOpener? =
    WindowsKodexSelfExecutableOpener

internal class WindowsOpenedSelfExecutable(
    val handle: Long,
    val size: Long,
    val volumeId: String,
    val fileId: String,
    val mtimeRaw: Long,
    val runningReleaseId: String,
    val headerPrefixBytes: ByteArray,
)

internal sealed interface WindowsSelfReadResult {
    data class Bytes(val count: Int) : WindowsSelfReadResult
    data class Error(val osError: Int) : WindowsSelfReadResult
}

internal interface WindowsSelfExecutableHost {
    fun openVerifiedHandle(): WindowsOpenedSelfExecutable?

    fun pread(handle: Long, offset: Long, buffer: ByteArray, maxBytes: Int): WindowsSelfReadResult

    fun verifyHandleAtEof(opened: WindowsOpenedSelfExecutable): String?

    fun closeHandle(handle: Long)
}

internal class WindowsVerifiedSelfExecutableOpener(
    private val host: WindowsSelfExecutableHost,
) : KodexSelfExecutableOpener {

    override suspend fun openSelfExecutable(): CoroutineRawSource? {
        currentCoroutineContext().ensureActive()
        val handleSlot = AtomicLong(WindowsSelfInvalidHandle)
        try {
            val opened = withContext(Dispatchers.IO) {
                val verified = host.openVerifiedHandle() ?: return@withContext null
                handleSlot.store(verified.handle)
                verified
            } ?: return null
            currentCoroutineContext().ensureActive()
            val source = WindowsVerifiedSelfExecutableSource(
                host = host,
                opened = opened,
            )
            if (!handleSlot.compareAndSet(opened.handle, WindowsSelfInvalidHandle)) {
                return null
            }
            return source
        } finally {
            val leakedHandle = takeAtomicSelfHandle(handleSlot)
            if (leakedHandle != WindowsSelfInvalidHandle) {
                withContext(NonCancellable + Dispatchers.IO) {
                    host.closeHandle(leakedHandle)
                }
            }
        }
    }
}

private object Win32KodexSelfExecutableHost : WindowsSelfExecutableHost {

    override fun openVerifiedHandle(): WindowsOpenedSelfExecutable? {
        if (currentLauncherTarget() != "windows-x64") return null
        val headerBuf = ByteArray(WindowsSelfMaxHeaderBytes)
        return memScoped {
            val handleOut = alloc<LongVar>()
            val sizeOut = alloc<LongVar>()
            val mtimeRawOut = alloc<LongVar>()
            val headerLenOut = alloc<IntVar>()
            val volIdBuf = allocArray<ByteVar>(WindowsSelfVolIdCap)
            val fileIdBuf = allocArray<ByteVar>(WindowsSelfFileIdCap)
            val releaseIdBuf = allocArray<ByteVar>(WindowsSelfReleaseIdCap)
            val detailBuf = allocArray<ByteVar>(WindowsSelfDetailCap)

            val ok = headerBuf.usePinned { pinned ->
                kodex_win_open_running_self_image(
                    handleOut.ptr,
                    sizeOut.ptr,
                    volIdBuf,
                    WindowsSelfVolIdCap,
                    fileIdBuf,
                    WindowsSelfFileIdCap,
                    mtimeRawOut.ptr,
                    releaseIdBuf,
                    WindowsSelfReleaseIdCap,
                    pinned.addressOf(0),
                    WindowsSelfMaxHeaderBytes,
                    headerLenOut.ptr,
                    detailBuf,
                    WindowsSelfDetailCap,
                )
            }
            if (ok == 0) return@memScoped null

            val openedHandle = handleOut.value
            val fileSize = sizeOut.value
            val headerLen = headerLenOut.value
            val volId = volIdBuf.toKString()
            val fileId = fileIdBuf.toKString()
            val releaseId = releaseIdBuf.toKString()
            if (openedHandle == WindowsSelfInvalidHandle ||
                openedHandle == -1L ||
                fileSize !in 1L..MaxKodexInstallationBinaryBytes ||
                headerLen !in 1..WindowsSelfMaxHeaderBytes ||
                headerLen.toLong() > fileSize ||
                volId.isEmpty() ||
                fileId.isEmpty() ||
                releaseId.isEmpty()
            ) {
                kodex_win_close_handle(openedHandle)
                return@memScoped null
            }

            WindowsOpenedSelfExecutable(
                handle = openedHandle,
                size = fileSize,
                volumeId = volId,
                fileId = fileId,
                mtimeRaw = mtimeRawOut.value,
                runningReleaseId = releaseId,
                headerPrefixBytes = headerBuf.copyOf(headerLen),
            )
        }
    }

    override fun pread(handle: Long, offset: Long, buffer: ByteArray, maxBytes: Int): WindowsSelfReadResult {
        if (maxBytes <= 0) return WindowsSelfReadResult.Bytes(0)
        return memScoped {
            val osErrorOut = alloc<IntVar>()
            val got = buffer.usePinned { pinned ->
                kodex_win_pread_handle(handle, offset, pinned.addressOf(0), maxBytes, osErrorOut.ptr)
            }
            if (got < 0) {
                WindowsSelfReadResult.Error(osErrorOut.value)
            } else {
                WindowsSelfReadResult.Bytes(got)
            }
        }
    }

    override fun verifyHandleAtEof(opened: WindowsOpenedSelfExecutable): String? = memScoped {
        val detailBuf = allocArray<ByteVar>(WindowsSelfDetailCap)
        val ok = kodex_win_verify_running_self_eof(
            opened.handle,
            opened.size,
            opened.volumeId,
            opened.fileId,
            opened.mtimeRaw,
            opened.runningReleaseId,
            detailBuf,
            WindowsSelfDetailCap,
        )
        if (ok != 0) null else detailBuf.toKString().ifBlank { "Running Windows image failed EOF verification." }
    }

    override fun closeHandle(handle: Long) {
        if (handle != WindowsSelfInvalidHandle && handle != -1L) {
            kodex_win_close_handle(handle)
        }
    }
}

private class WindowsVerifiedSelfExecutableSource(
    private val host: WindowsSelfExecutableHost,
    private val opened: WindowsOpenedSelfExecutable,
) : CoroutineRawSource {

    private val handleHolder: AtomicLong = AtomicLong(opened.handle)
    private val expectedSize: Long = opened.size
    private val expectedPrefix: ByteArray = opened.headerPrefixBytes
    private val capturedPrefix: ByteArray = ByteArray(opened.headerPrefixBytes.size)
    private val readBuffer: ByteArray = ByteArray(WindowsSelfChunkBytes)
    private val trailingProbe: ByteArray = ByteArray(1)
    private var capturedPrefixLength: Int = 0
    private var offset: Long = 0L
    private var eofVerified: Boolean = false

    init {
        require(opened.handle != WindowsSelfInvalidHandle && opened.handle != -1L) {
            "Self-executable handle must be open."
        }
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
        if (handleHolder.load() == WindowsSelfInvalidHandle) {
            throw IOException("Running executable stream is closed.")
        }
        if (byteCount == 0L) return 0L
        if (eofVerified) return -1L

        return withContext(Dispatchers.IO) {
            val handle = handleHolder.load()
            if (handle == WindowsSelfInvalidHandle) {
                throw IOException("Running executable stream is closed.")
            }
            if (offset >= expectedSize) {
                verifyFinalEofState(handle)
                eofVerified = true
                return@withContext -1L
            }
            val remaining = expectedSize - offset
            val toRead = minOf(byteCount, remaining, readBuffer.size.toLong()).toInt()
            val count = when (val readResult = host.pread(handle, offset, readBuffer, toRead)) {
                is WindowsSelfReadResult.Error -> {
                    throw IOException(
                        "Failed reading running Windows executable at offset $offset (OS error ${readResult.osError}).",
                    )
                }
                is WindowsSelfReadResult.Bytes -> readResult.count
            }
            if (count == 0) {
                throw IOException("Running executable truncated at $offset of $expectedSize bytes while streaming.")
            }
            if (offset < expectedPrefix.size.toLong()) {
                val prefixOffset = offset.toInt()
                val overlap = minOf(count, expectedPrefix.size - prefixOffset)
                for (index in 0 until overlap) {
                    val actualByte = readBuffer[index]
                    if (actualByte != expectedPrefix[prefixOffset + index]) {
                        throw IOException("Running executable PE header mutated during streaming.")
                    }
                    capturedPrefix[prefixOffset + index] = actualByte
                }
                val nextLength = prefixOffset + overlap
                if (nextLength > capturedPrefixLength) {
                    capturedPrefixLength = nextLength
                }
            }
            offset += count.toLong()
            sink.write(readBuffer, 0, count)
            count.toLong()
        }
    }

    override suspend fun close() {
        val handle = takeAtomicSelfHandle(handleHolder)
        if (handle != WindowsSelfInvalidHandle) {
            withContext(NonCancellable + Dispatchers.IO) {
                host.closeHandle(handle)
            }
        }
    }

    private fun verifyFinalEofState(handle: Long) {
        when (val probe = host.pread(handle, offset, trailingProbe, 1)) {
            is WindowsSelfReadResult.Error -> {
                throw IOException("Failed probing EOF on running Windows executable (OS error ${probe.osError}).")
            }
            is WindowsSelfReadResult.Bytes -> {
                if (probe.count > 0) {
                    throw IOException("Running executable grew past verified size ($expectedSize bytes) while streaming.")
                }
            }
        }
        if (capturedPrefixLength != expectedPrefix.size || !capturedPrefix.contentEquals(expectedPrefix)) {
            throw IOException("Running executable PE header prefix failed final equality check.")
        }
        host.verifyHandleAtEof(opened)?.let { detail ->
            throw IOException(detail)
        }
    }
}

private fun takeAtomicSelfHandle(slot: AtomicLong): Long {
    while (true) {
        val current = slot.load()
        if (current == WindowsSelfInvalidHandle) return WindowsSelfInvalidHandle
        if (slot.compareAndSet(current, WindowsSelfInvalidHandle)) return current
    }
}
