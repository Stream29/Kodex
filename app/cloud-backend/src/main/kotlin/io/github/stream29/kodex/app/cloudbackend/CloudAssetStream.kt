package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.ktor.http.ContentType
import io.ktor.http.content.OutputStreamContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.callid.callId
import io.ktor.server.response.respond
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal suspend fun <T> runInterruptibleIo(block: () -> T): T = try {
    runInterruptible(Dispatchers.IO, block)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    // Interrupting a channel can surface as ClosedByInterruptException, not cancellation.
    currentCoroutineContext().ensureActive()
    throw failure
}

private fun ApplicationCall.abortAsset(primary: Exception) {
    try {
        abortBusinessTransport(primary)
    } catch (failure: Exception) {
        primary.addSuppressed(failure)
    }
}

internal fun ApplicationCall.finishAssetFailure(
    routeLabel: String,
    logger: KLogger,
    failure: Exception,
    alreadyAborted: Boolean = false,
) {
    if (!response.isCommitted) throw failure
    if (!alreadyAborted) abortAsset(failure)
    if (failure is CancellationException) throw failure
    logger.error(failure.forDiagnosticLog()) {
        "Unhandled error on $routeLabel after response commit (requestId=${callId ?: "none"})"
    }
}

internal suspend fun <S : InputStream> ApplicationCall.respondAssetStream(
    routeLabel: String,
    logger: KLogger,
    contentType: ContentType,
    open: () -> S,
    lengthOf: (S) -> Long? = { null },
    decode: (S) -> InputStream = { it },
    gzipTranscode: Boolean = false,
    setHeaders: () -> Unit,
) {
    val requestId = callId ?: "none"
    suspend fun interrupted(cause: Throwable?) {
        currentCoroutineContext().ensureActive()
        val detail = cause?.businessDiagnostic()?.singleLineDiagnostic() ?: "peer closed"
        logger.info {
            "$routeLabel response write interrupted " +
                "(requestId=$requestId, status=200, committed=${response.isCommitted}, cause=$detail)"
        }
        if (!response.isCommitted) throw pureResponseWriteDisconnect(cause)
    }

    var activeSource: InputStream? = null
    fun closeSource() {
        val source = activeSource ?: return
        activeSource = null
        source.close()
    }
    suspend fun closeRemaining(primary: Throwable?) {
        if (activeSource == null) return
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                try {
                    closeSource()
                } catch (failure: Exception) {
                    if (primary != null) primary.addSuppressed(failure)
                    else logger.warn(failure.forDiagnosticLog()) {
                        "Could not close source for $routeLabel (requestId=$requestId)"
                    }
                }
            }
        }
    }

    var primaryFailure: Throwable? = null
    try {
        val expectedLength = runInterruptibleIo {
            // Publish ownership before size(), decoder construction or dispatch back can fail.
            val raw = open()
            activeSource = raw
            val length = lengthOf(raw)
            activeSource = decode(raw)
            length
        }
        val source = checkNotNull(activeSource)
        val buffer = ByteArray(16 * 1024)
        var totalRead = 0L
        fun readChunk(): Int {
            val count = source.read(buffer)
            if (expectedLength != null) {
                if (count > 0) totalRead += count
                if (totalRead > expectedLength) {
                    throw IOException("$routeLabel asset grew: read $totalRead of $expectedLength bytes")
                }
                if (count == -1 && totalRead != expectedLength) {
                    throw EOFException("$routeLabel asset truncated: read $totalRead of $expectedLength bytes")
                }
            }
            return count
        }

        val firstRead = runInterruptibleIo(::readChunk)
        currentCoroutineContext().ensureActive()
        if (peerClosed()) return interrupted(null)

        var bodyFailure: Exception? = null
        var bodyReturnedNormally = false
        val content = OutputStreamContent(
            contentType = contentType,
            contentLength = expectedLength,
            body = {
                try {
                    writeAssetBody(this, gzipTranscode, buffer, firstRead, ::readChunk)
                    runInterruptibleIo(::closeSource)
                    bodyReturnedNormally = true
                } catch (failure: Exception) {
                    // Pin the outcome before abort changes peerClosed or Jetty's use closes the sink.
                    bodyFailure = failure
                    abortAsset(failure)
                    throw failure
                }
            },
        )
        setHeaders()
        try {
            respond(content)
        } catch (caught: Exception) {
            val pinned = bodyFailure
            if (pinned != null && pinned !is CancellationException && pinned !is AssetWriteDisconnect) {
                closeRemaining(pinned)
                finishAssetFailure(routeLabel, logger, pinned, alreadyAborted = true)
                if (caught is CancellationException) throw caught
                currentCoroutineContext().ensureActive()
                return
            }
            // Jetty waits for the final write in sink.close() after a successful body.
            when {
                pinned is CancellationException -> throw pinned
                caught is CancellationException -> finishAssetFailure(routeLabel, logger, caught, pinned != null)
                pinned is AssetWriteDisconnect -> interrupted(pinned.cause)
                bodyReturnedNormally && caught.isClosedBusinessTransport() -> {
                    if (response.isCommitted) abortAsset(caught)
                    interrupted(caught)
                }
                else -> {
                    closeRemaining(caught)
                    finishAssetFailure(routeLabel, logger, caught)
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        closeRemaining(primaryFailure)
    }
}

private suspend fun ApplicationCall.writeAssetBody(
    rawOut: OutputStream,
    gzipTranscode: Boolean,
    buffer: ByteArray,
    firstRead: Int,
    readChunk: () -> Int,
) = withContext(Dispatchers.IO) {
    val guardedOut = ResponseWriteBoundaryStream(rawOut, bufferInitialWrites = gzipTranscode)
    val gzipOut = if (gzipTranscode) FastGzipOutputStream(guardedOut) else null
    try {
        val out = gzipOut ?: guardedOut
        if (gzipOut != null) {
            currentCoroutineContext().ensureActive()
            runInterruptibleIo { guardedOut.flushBufferedHeaderAndPassThrough() }
        }
        // Ktor has committed, but Jetty commits a non-empty file only on the first write.
        if (firstRead > 0) {
            currentCoroutineContext().ensureActive()
            runInterruptibleIo { out.write(buffer, 0, firstRead) }
        }
        var count = firstRead
        while (count != -1) {
            currentCoroutineContext().ensureActive()
            if (peerClosed()) throw AssetWriteDisconnect()
            count = runInterruptibleIo(readChunk)
            if (count > 0) runInterruptibleIo { out.write(buffer, 0, count) }
        }
        if (gzipOut != null) runInterruptibleIo {
            gzipOut.finish()
            gzipOut.flush()
        }
    } finally {
        // close() would finish even a truncated source and close Jetty's sink.
        gzipOut?.endDeflater()
    }
}

private class AssetWriteDisconnect(cause: Throwable? = null) : IOException(cause)

private class ResponseWriteBoundaryStream(
    private val rawOut: OutputStream,
    bufferInitialWrites: Boolean,
) : OutputStream() {
    // GZIPOutputStream writes its header in the constructor, before we can release its Deflater.
    private var header = if (bufferInitialWrites) ByteArrayOutputStream(10) else null

    fun flushBufferedHeaderAndPassThrough() {
        val buffered = checkNotNull(header)
        header = null
        buffered.writeTo(this)
    }

    private inline fun writeThrough(block: (OutputStream) -> Unit) {
        header?.let { return block(it) }
        try {
            block(rawOut)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure.isClosedBusinessTransport()) throw AssetWriteDisconnect(failure)
            throw failure
        }
    }

    override fun write(b: Int) = writeThrough { it.write(b) }
    override fun write(b: ByteArray) = writeThrough { it.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) = writeThrough { it.write(b, off, len) }
    override fun flush() = writeThrough { it.flush() }
}

private class FastGzipOutputStream(out: OutputStream) : GZIPOutputStream(out, 16 * 1024) {
    init {
        def.setLevel(Deflater.BEST_SPEED)
    }

    fun endDeflater() = def.end()
}
