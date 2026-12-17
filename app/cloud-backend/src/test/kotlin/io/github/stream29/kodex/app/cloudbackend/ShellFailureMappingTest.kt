package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShellFailureMappingTest {
    @Test
    fun terminalErrorsKeepDaemonCodeAndGeneration() {
        val failed = mapShellFailure(RemoteCallState.FailedToolError("PTY allocation failed: no space", "PTY_EXHAUSTED"))
        assertTrue("PTY_EXHAUSTED" in failed.message.orEmpty())
        assertTrue("no space" in failed.message.orEmpty())
        val disconnected = mapShellFailure(RemoteCallState.FailedDisconnectedUnknownOutcome(
            ConnectionGeneration(37), DisconnectReason.SocketClosed, "WS close 1011: daemon restarting",
        ))
        assertTrue("generation 37" in disconnected.message.orEmpty())
        assertTrue("daemon restarting" in disconnected.message.orEmpty())
        val interrupted = mapShellFailure(
            RemoteCallState.FailedToolError("partial bytes may have been written", "SHELL_STDIN_INTERRUPTED"),
            defaultError = BusinessErrorCode.SHELL_STDIN_CLOSED,
        )
        assertEquals(BusinessErrorCode.UNAVAILABLE, interrupted.code)
        assertTrue("SHELL_STDIN_INTERRUPTED" in interrupted.message.orEmpty())
    }
}
