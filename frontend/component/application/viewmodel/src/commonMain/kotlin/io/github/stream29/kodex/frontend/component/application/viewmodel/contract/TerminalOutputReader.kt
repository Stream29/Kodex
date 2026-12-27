@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminal
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile

private const val MaxUtf8BoundaryBytes = 3uL
private const val MaxConsecutiveRetries = 6

public actual class TerminalOutputReader public actual constructor(private val terminal: AgentTerminal) {
    private val started = MutableStateFlow(false)
    private val mutableState = MutableStateFlow(TerminalOutputState(emptyList(), TerminalOutputPhase.Reading))
    public actual val state: StateFlow<TerminalOutputState> = mutableState.asStateFlow()

    public actual suspend fun observe() {
        check(started.compareAndSet(expect = false, update = true)) { "The inspector already has a reader." }
        val window = TerminalOutputWindow()
        val decoder = TerminalOutputDecoder(window::append)
        var cursor = 0uL
        var total = 0uL
        var retries = 0
        fun skip(bytes: ULong) {
            if (bytes > 0uL) {
                decoder.finish()
                window.omit(bytes)
            }
        }

        while (true) {
            try {
                terminal.followOutput(cursor).takeWhile { frame ->
                    check(frame.ref == terminal.id) { "Output frame belongs to a different terminal." }
                    val slice = frame.slice
                    slice.checkCursor(cursor, total)
                    val leadingOmission = slice.offset - cursor
                    if (slice.head.isEmpty()) {
                        skip(leadingOmission + slice.omittedByteCount)
                    } else {
                        skip(leadingOmission)
                        decoder.feed(slice.head)
                        skip(slice.omittedByteCount)
                    }
                    decoder.feed(slice.tail)
                    if (slice.nextOffset > cursor) retries = 0
                    cursor = slice.nextOffset
                    total = slice.totalByteCount
                    val phase = if (cursor < total) TerminalOutputPhase.Reading else when (val lifecycle = frame.lifecycle) {
                        TerminalLifecycle.Running -> TerminalOutputPhase.Reading
                        is TerminalLifecycle.Exited -> TerminalOutputPhase.Complete(lifecycle.exitCode)
                        TerminalLifecycle.Killed -> TerminalOutputPhase.Killed
                    }
                    val drained = phase != TerminalOutputPhase.Reading
                    if (drained) decoder.finish()
                    val items = window.takeSnapshot()
                    if (drained || items != null) {
                        mutableState.value = TerminalOutputState(items ?: state.value.items, phase)
                    }
                    !drained
                }.collect {}
                if (state.value.phase != TerminalOutputPhase.Reading) return
                throw BusinessCallException(
                    BusinessCallFailure.Transient, "G67",
                    "Terminal output ended before a drained terminal frame (cursor=$cursor, total=$total).",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val business = failure as? BusinessCallException
                val phase = when {
                    failure is ShellSessionNotRegistered ||
                        business?.reportedError?.code == BusinessErrorCode.SHELL_NOT_REGISTERED -> TerminalOutputPhase.Removed
                    business?.reportedError?.code == BusinessErrorCode.OUTPUT_NOT_RETAINED -> TerminalOutputPhase.OutputLost
                    failure is SessionNotActive || failure is SessionNotFound ||
                        failure is AgentNotActive || failure is AgentNotFound ||
                        business?.reportedError?.code in inactiveCodes -> TerminalOutputPhase.SessionInactive
                    business?.isRetryableTerminalStream() == true -> {
                        if (retries < MaxConsecutiveRetries) {
                            delay(100L shl retries++)
                            continue
                        }
                        TerminalOutputPhase.Unavailable
                    }
                    else -> TerminalOutputPhase.ReadFailed
                }
                decoder.finish()
                mutableState.value = TerminalOutputState(window.takeSnapshot() ?: state.value.items, phase, failure)
                return
            }
        }
    }
}

private fun BusinessCallException.isRetryableTerminalStream(): Boolean = when (reportedError?.code) {
    BusinessErrorCode.BUSY, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.DEADLINE_EXCEEDED -> true
    null -> failure == BusinessCallFailure.Transient
    else -> false
}

private val inactiveCodes = setOf(
    BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.AGENT_NOT_FOUND,
)

private fun StdoutSlice.checkCursor(expected: ULong, previousTotal: ULong) {
    check(offset >= expected && offset - expected <= MaxUtf8BoundaryBytes) {
        "Invalid terminal output start offset $offset for requested offset $expected."
    }
    check(totalByteCount >= previousTotal && nextOffset in offset..totalByteCount) {
        "Invalid terminal output cursor: start=$offset, next=$nextOffset, total=$totalByteCount, previous total=$previousTotal."
    }
    val retained = retainedByteCount
    val advance = nextOffset - offset
    check(retained <= advance && advance - retained == omittedByteCount) {
        "Invalid terminal output byte counts: retained=$retained, omitted=$omittedByteCount, advance=$advance."
    }
}
