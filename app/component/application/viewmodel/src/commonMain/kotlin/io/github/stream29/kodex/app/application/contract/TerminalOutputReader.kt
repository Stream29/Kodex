@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

private const val ReadLimit = 65_536u
private const val IdleMillis = 200L
private const val MaxUtf8BoundaryBytes = 3uL

public actual class TerminalOutputReader public actual constructor(
    private val session: AgentShellSession,
    private val registry: AgentShellSessionRegistry,
) {
    private val started = MutableStateFlow(false)
    private val mutableState = MutableStateFlow(TerminalOutputState(emptyList(), TerminalOutputPhase.Reading))
    public actual val state: StateFlow<TerminalOutputState> = mutableState.asStateFlow()

    private fun registered(): Boolean = registry.activeSessions.value[session.sessionId] === session

    public actual suspend fun observe(): Unit = coroutineScope {
        check(started.compareAndSet(expect = false, update = true)) { "The inspector already has a reader." }
        if (!registered()) {
            finish(TerminalOutputPhase.Removed)
            return@coroutineScope
        }
        val worker = async { readChunks() }
        val membership = launch(start = CoroutineStart.UNDISPATCHED) {
            registry.activeSessions.first { it[session.sessionId] !== session }
            finish(TerminalOutputPhase.Removed)
            worker.cancel()
        }
        try {
            worker.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (state.value.phase != TerminalOutputPhase.Removed) throw cancelled
        } finally {
            membership.cancelAndJoin()
        }
    }

    private fun finish(phase: TerminalOutputPhase, failure: Throwable? = null) {
        mutableState.update {
            if (it.phase == TerminalOutputPhase.Reading) TerminalOutputState(it.items, phase, failure) else it
        }
    }

    private suspend fun readChunks() {
        val window = TerminalOutputWindow()
        val decoder = TerminalOutputDecoder(window::append)
        var offset = 0uL
        var total = 0uL
        fun skip(bytes: ULong) {
            if (bytes == 0uL) return
            decoder.finish()
            window.omit(bytes)
        }

        try {
            while (registered()) {
                val exitBeforeRead = session.exitCode.value
                val completedBeforeRead = exitBeforeRead != null || session.completed.value
                val slice = session.readOutput(offset, ReadLimit)
                currentCoroutineContext().ensureActive()
                if (!registered()) break
                slice.checkCursor(offset, total, exited = completedBeforeRead)

                // G66 can round the start forward independently of the gap between head and tail.
                val leadingOmission = slice.offset - offset
                if (slice.head.isEmpty()) {
                    skip(leadingOmission + slice.omittedByteCount)
                } else {
                    skip(leadingOmission)
                    decoder.feed(slice.head)
                    skip(slice.omittedByteCount)
                }
                decoder.feed(slice.tail)
                val advanced = slice.nextOffset > offset
                offset = slice.nextOffset
                total = slice.totalByteCount
                val drained = completedBeforeRead && offset == total
                if (drained) decoder.finish()
                val items = window.takeSnapshot()
                if (items != null || drained) {
                    val finalPhase = if (exitBeforeRead != null) {
                        TerminalOutputPhase.Complete(exitBeforeRead)
                    } else {
                        TerminalOutputPhase.Killed
                    }
                    mutableState.update { old ->
                        if (old.phase != TerminalOutputPhase.Reading) old else TerminalOutputState(
                            items ?: old.items,
                            if (drained) finalPhase else old.phase,
                        )
                    }
                }
                if (drained) return
                if (advanced && offset != total) yield()
                else withTimeoutOrNull(IdleMillis) {
                    combine(session.exitCode, session.completed) { exit, done -> exit != null || done }.first { it }
                }
            }
            finish(TerminalOutputPhase.Removed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val phase = when (failure) {
                is ShellSessionNotRegistered -> TerminalOutputPhase.Removed
                is SessionNotActive, is AgentNotActive, is AgentNotFound -> TerminalOutputPhase.SessionInactive
                else -> TerminalOutputPhase.ReadFailed
            }
            finish(phase, failure)
        }
    }
}

private fun StdoutSlice.checkCursor(expected: ULong, previousTotal: ULong, exited: Boolean) {
    check(offset >= expected && offset - expected <= MaxUtf8BoundaryBytes) {
        "Invalid terminal output start offset $offset for requested offset $expected."
    }
    check(totalByteCount >= previousTotal && nextOffset in offset..totalByteCount) {
        "Invalid terminal output cursor: start=$offset, next=$nextOffset, total=$totalByteCount, previous total=$previousTotal."
    }
    val retained = retainedByteCount
    val advance = nextOffset - offset
    check(retained <= ReadLimit.toULong() && retained <= advance && advance - retained == omittedByteCount) {
        "Invalid terminal output byte counts: retained=$retained, omitted=$omittedByteCount, advance=$advance, limit=$ReadLimit."
    }
    // With this read limit, an anchored read can stall before the end only on an
    // incomplete final code point. G66 accounts for those bytes once the process exits.
    check(
        nextOffset > expected || nextOffset == totalByteCount ||
            (!exited && totalByteCount - nextOffset <= MaxUtf8BoundaryBytes)
    ) {
        "Terminal output cursor stalled at $nextOffset of $totalByteCount bytes (exited=$exited)."
    }
}
