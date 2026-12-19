package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame

public sealed interface EnvironmentFrame {
    public class Text(public val fin: Boolean, public val data: ByteArray) : EnvironmentFrame
    public class Binary(public val fin: Boolean, public val data: ByteArray) : EnvironmentFrame
    public data object Ping : EnvironmentFrame
    public data object Pong : EnvironmentFrame
    public data object Close : EnvironmentFrame
}

public class EnvironmentClose(public val code: Short, public val message: String)

public interface EnvironmentFrameSession {
    public suspend fun receive(): EnvironmentFrame?
    public suspend fun send(frame: EnvironmentFrame)
    public suspend fun sendControl(frame: EnvironmentControlFrame)
    public suspend fun awaitClose(): EnvironmentClose?
    public suspend fun close(reason: EnvironmentClose)
}
