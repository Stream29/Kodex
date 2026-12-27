package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic

public fun TerminalRejected.toBusinessRejected(): BusinessRejected = when (this) {
    is TerminalRejected.Remote -> remoteFailure(state, operation)
    is TerminalRejected.Closed -> BusinessRejected(UNAVAILABLE)
    is TerminalRejected.Local -> BusinessRejected(
        code = when (reason) {
            TerminalReason.INVALID_REQUEST -> BusinessErrorCode.INVALID_REQUEST
            TerminalReason.SHELL_NOT_REGISTERED -> BusinessErrorCode.SHELL_NOT_REGISTERED
            TerminalReason.SHELL_STDIN_CLOSED -> BusinessErrorCode.SHELL_STDIN_CLOSED
            TerminalReason.GENERATION_EXHAUSTED -> BusinessErrorCode.GENERATION_EXHAUSTED
            TerminalReason.OUTPUT_NOT_RETAINED -> BusinessErrorCode.OUTPUT_NOT_RETAINED
            TerminalReason.OUTPUT_INCOMPLETE -> BusinessErrorCode.UNAVAILABLE
            TerminalReason.OFFSET_OUT_OF_RANGE -> BusinessErrorCode.OFFSET_OUT_OF_RANGE
            TerminalReason.BUSY -> BusinessErrorCode.BUSY
            TerminalReason.UNAVAILABLE -> BusinessErrorCode.UNAVAILABLE
        },
        effect = BusinessEffect.NotApplied,
        message = message,
        cause = cause,
    )
}

private fun remoteFailure(state: RemoteCallState, operation: TerminalOperation): BusinessRejected {
    val defaultError = when (operation) {
        TerminalOperation.Spawn -> UNAVAILABLE
        TerminalOperation.Write -> SHELL_STDIN_CLOSED
    }
    val code: BusinessErrorCode = when (state) {
        is RemoteCallState.FailedToolError -> when (state.code) {
            SHELL_NOT_REGISTERED.name -> SHELL_NOT_REGISTERED
            SHELL_STDIN_CLOSED.name -> SHELL_STDIN_CLOSED
            "SHELL_STDIN_INTERRUPTED" -> UNAVAILABLE
            else -> defaultError
        }
        else -> UNAVAILABLE
    }
    val message = when (state) {
        is RemoteCallState.FailedToolError ->
            state.code?.let { "[$it] " }.orEmpty() + state.message
        is RemoteCallState.FailedDisconnectedUnknownOutcome ->
            "Daemon disconnected after dispatch (generation ${state.generation.value}, reason=${state.reason}); " +
                "side effects may have occurred. ${state.message}"
        is RemoteCallState.FailedNotDispatched -> "Not dispatched (${state.reason}): ${state.message}"
        is RemoteCallState.CancelledByBackend -> "Daemon call cancelled${state.reason?.let { ": $it" }.orEmpty()}."
        else -> "Unexpected terminal call state: ${state::class.simpleName}."
    }
    return BusinessRejected(code, message = message.protectEnvironmentDiagnostic())
}
