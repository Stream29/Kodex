package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.uuid.Uuid

/** Filters at ingress, so handshake markers can't be lost to output retention limits. */
@OptIn(ExperimentalAtomicApi::class)
internal class ShellMarkers {
    private val mutex = Mutex()
    private val expected = AtomicReference<Expectation?>(null)
    private var passing = false
    private var pending = ByteArray(0)
    private var diagnostics: RetainedStdoutBytes? =
        RetainedStdoutBytes(StdoutBufferDefaultQuotaByteCount, StdoutBufferHeadTailRetentionPercent)
    private var output: MutableStdoutBuffer? = null

    fun expect(marker: ShellMarker, nonce: String, release: Boolean = false): CompletableDeferred<Unit> {
        val next = Expectation(marker.text(nonce).encodeToByteArray(), release)
        check(expected.compareAndSet(null, next))
        return next.received
    }

    suspend fun emit(bytes: ByteArray, output: MutableStdoutBuffer, stderr: Boolean = false) {
        mutex.withLock {
            if (passing) {
                output.append(bytes)
                return
            }
            if (this.output == null) this.output = output
            if (stderr) {
                diagnostics?.append(bytes)
                return
            }
            val current = expected.load()
            val input = if (pending.isEmpty()) bytes else pending + bytes
            pending = ByteArray(0)
            if (current == null) {
                diagnostics?.append(input)
                return
            }
            val token = current.token
            for (index in input.indices) {
                if (input[index] != token[0]) continue
                var count = 1
                while (count < token.size && index + count < input.size && input[index + count] == token[count]) count++
                if (count < token.size && index + count < input.size) continue
                var end = index + count
                if (count == token.size && input.getOrNull(end) == '\r'.code.toByte()) end++
                if (end == input.size) {
                    diagnostics?.append(input.copyOfRange(0, index))
                    pending = input.copyOfRange(index, input.size)
                    return
                }
                if (input[end] != '\n'.code.toByte()) continue
                check(expected.compareAndSet(current, null))
                if (current.release) {
                    passing = true
                    diagnostics = null
                    if (end + 1 < input.size) {
                        output.append(input.copyOfRange(end + 1, input.size))
                    }
                } else {
                    diagnostics?.append(input.copyOfRange(0, index))
                    diagnostics?.append(input.copyOfRange(end + 1, input.size))
                }
                current.received.complete(Unit)
                return
            }
            diagnostics?.append(input)
        }
    }

    /** Releases diagnostics on early exit or failure, before the platform seals stdout. */
    suspend fun finish() {
        mutex.withLock {
            val retained = diagnostics ?: return
            diagnostics = null
            retained.append(pending)
            pending = ByteArray(0)
            passing = true
            val target = output ?: return
            val bytes = retained.read(0uL, UInt.MAX_VALUE).renderedBytes()
            if (bytes.isNotEmpty()) {
                target.append(bytes)
            }
        }
    }

    private class Expectation(val token: ByteArray, val release: Boolean) {
        val received = CompletableDeferred<Unit>()
    }
}

internal class ShellStreamProtocol(
    private val session: ProcessSession,
    private val markers: ShellMarkers,
    private val timeoutMillis: Long,
) {
    suspend fun open(shell: ResolvedShellSpec) {
        var kind = shell.baseKind
        timed("root ${shell.baseKind} readiness") {
            probe(kind)
        }
        shell.hops.forEachIndexed { index, hop ->
            timed("hop ${index + 1} ($kind → ${hop.targetKind})") {
                val nonce = nonce()
                val ack = markers.expect(ShellMarker.Ack, nonce)
                session.writeStdin(ShellKindAdapter(kind).handoffFrame(hop.script, hop.targetKind, nonce))
                awaitMarker(ack)
                probe(hop.targetKind)
            }
            kind = hop.targetKind
        }
    }

    suspend fun execute(kind: ShellKind, command: String) {
        timed("$kind command start") {
            val startNonce = nonce()
            val adapter = ShellKindAdapter(kind)
            val frames = adapter.execBatches(command, startNonce).iterator()
            while (frames.hasNext()) {
                val frame = frames.next()
                if (frames.hasNext()) {
                    // Bound bytes in flight even on canonical PTYs and nested SSH streams.
                    val batchNonce = nonce()
                    val consumed = markers.expect(ShellMarker.Ready, batchNonce)
                    session.writeStdin(frame + adapter.readyProbe(batchNonce))
                    awaitMarker(consumed)
                } else {
                    val started = markers.expect(ShellMarker.Start, startNonce, release = true)
                    session.writeStdin(frame)
                    awaitMarker(started)
                }
            }
        }
    }

    private suspend fun probe(kind: ShellKind) {
        val nonce = nonce()
        val ready = markers.expect(ShellMarker.Ready, nonce, release = false)
        session.writeStdin(ShellKindAdapter(kind).readyProbe(nonce))
        awaitMarker(ready)
    }

    private suspend fun awaitMarker(marker: CompletableDeferred<Unit>) {
        select {
            marker.onAwait { }
            session.exitCode.onAwait { code ->
                throw ProcessException("Shell exited with code $code before acknowledging the stream frame.")
            }
        }
    }

    private suspend fun timed(phase: String, block: suspend () -> Unit) {
        try {
            if (withTimeoutOrNull(timeoutMillis) { block(); true } == null) {
                throw ProcessException("Shell $phase timed out after ${timeoutMillis}ms.")
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw ProcessException("Shell $phase failed: ${failure.message}", failure)
        }
    }

    private fun nonce(): String = Uuid.random().toHexString()
}

internal class StartingShellSession(
    private val process: ProcessSession,
    private val ready: CompletableDeferred<Unit>,
    override val exitCode: CompletableDeferred<Int>,
) : ProcessSession by process {
    override suspend fun awaitReady() = ready.await()

    override suspend fun writeStdin(text: String) {
        awaitReady()
        process.writeStdin(text)
    }

    override suspend fun closeStdin() {
        awaitReady()
        process.closeStdin()
    }
}
