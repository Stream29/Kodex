package io.github.stream29.kodex.env.protocol

/** Closure metadata is diagnostic text, never a copy of the ACP payload. */
public sealed class AcpBridgeCloseCause(
    public val initiator: String,
    public val reason: String,
    public val notifyDaemon: Boolean,
    public val urgentClose: Boolean = false,
) {
    public data object LocalClose : AcpBridgeCloseCause("local-close", "Transport closed locally", true)
    public data object ConsumerStopped : AcpBridgeCloseCause("local-close", "Incoming stream collector stopped", true)
    public data object EmptyChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk must not be empty", true, urgentClose = true)
    public class MalformedBinaryFrame(kind: AcpBinaryFrameErrorKind) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP binary frame ($kind)", true, urgentClose = true)
    public class InvalidCompressedChunk(kind: String) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP compressed chunk ($kind)", true, urgentClose = true)
    public data object OversizedChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk exceeds 64 KiB", true, urgentClose = true)
    public data object OversizedLine : AcpBridgeCloseCause("line-limit-exceeded", "ACP JSON-RPC line exceeds 32 MiB", true, urgentClose = true)
    public data object HandoffFull : AcpBridgeCloseCause("backpressure", "ACP bridge handoff full", true, urgentClose = true)
    public data object LostOwner : AcpBridgeCloseCause("owner-lost", "ACP bridge retired or disconnected", true, urgentClose = true)
    public class RemoteExit(public val exitCode: Int?) :
        AcpBridgeCloseCause("remote-exit", "ACP process exited (exitCode=${exitCode ?: "unknown"})", false)
    public class EnvironmentDisconnect(diagnostic: String) :
        AcpBridgeCloseCause("environment-disconnect", diagnostic, false)

    public fun diagnostic(bridgeId: String): String =
        "ACP bridge closed: bridgeId=$bridgeId initiator=$initiator reason=$reason"
}
