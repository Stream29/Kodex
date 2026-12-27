package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.env.protocol.RemoteCallState

public enum class TerminalReason {
    INVALID_REQUEST,
    SHELL_NOT_REGISTERED,
    SHELL_STDIN_CLOSED,
    GENERATION_EXHAUSTED,
    OUTPUT_NOT_RETAINED,
    OUTPUT_INCOMPLETE,
    OFFSET_OUT_OF_RANGE,
    BUSY,
    UNAVAILABLE,
}

public enum class TerminalOperation { Spawn, Write }

public sealed class TerminalRejected(message: String? = null, cause: Throwable? = null) : Exception(message, cause) {
    public class Remote(public val operation: TerminalOperation, public val state: RemoteCallState) : TerminalRejected()
    public class Local(public val reason: TerminalReason, message: String? = null, cause: Throwable? = null) :
        TerminalRejected(message, cause)
    public class Closed : TerminalRejected()
}
