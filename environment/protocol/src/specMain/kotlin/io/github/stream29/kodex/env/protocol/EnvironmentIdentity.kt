package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.identity.ResourceOwner
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Default maximum serialized frame size in bytes (16 MiB).
 */
public const val DefaultEnvironmentMaxFrameBytes: Int = 16 * 1024 * 1024

/**
 * Default bidirectional heartbeat interval in milliseconds (15 seconds).
 */
public const val DefaultEnvironmentHeartbeatIntervalMillis: Long = 15_000L

/**
 * Default dead-connection timeout in milliseconds (40 seconds).
 */
public const val DefaultEnvironmentDeadTimeoutMillis: Long = 40_000L

/**
 * WebSocket path used by Environment Agents to establish outbound control connections.
 */
public const val AgentConnectWebSocketPath: String = "/agent/v1/connect"

/** HTTP data-plane path prefix; append `/{transferId}` for PUT (read) or GET (write). */
public const val AgentFileTransferPathPrefix: String = "/agent/v1/file-transfers"

/**
 * Stable identifier of a single Kodex Backend database instance.
 *
 * Used during handshake verification to prevent connecting an Agent or Frontend to the wrong backend.
 * Public metadata, never an authentication secret.
 */
@JvmInline
@Serializable
public value class BackendInstanceId(public val value: String) {
    init {
        require(value.isNotBlank()) { "BackendInstanceId must not be blank" }
        require(value.length <= 128) { "BackendInstanceId exceeds maximum length of 128: ${value.length}" }
    }

    override fun toString(): String = value
}

/**
 * Stable identifier of an execution environment hosted by an Environment Agent.
 *
 * Ownership identifier only; never treated as an authentication credential.
 */
@JvmInline
@Serializable
public value class EnvironmentId(public val value: String) {
    init {
        require(value.isNotBlank()) { "EnvironmentId must not be blank" }
        require(value.length <= 128) { "EnvironmentId exceeds maximum length of 128: ${value.length}" }
    }

    override fun toString(): String = value
}

/**
 * Monotonically increasing generation assigned by the Backend each time an Environment Agent connects.
 *
 * Superseding generation `N` with `N + 1` immediately invalidates all in-flight calls and late frames from `N`.
 */
@JvmInline
@Serializable
public value class ConnectionGeneration(public val value: Long) : Comparable<ConnectionGeneration> {
    init {
        require(value >= 1L) { "ConnectionGeneration must be >= 1: $value" }
    }

    /**
     * Returns the next monotonic generation (`value + 1`).
     */
    public fun next(): ConnectionGeneration {
        check(value < Long.MAX_VALUE) { "ConnectionGeneration overflow" }
        return ConnectionGeneration(value + 1L)
    }

    override fun compareTo(other: ConnectionGeneration): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}

/**
 * Unique identifier of a single remote execution call dispatched to an Environment Agent.
 */
@JvmInline
@Serializable
public value class ExecutionCallId(public val value: String) {
    init {
        require(value.isNotBlank()) { "ExecutionCallId must not be blank" }
        require(value.length <= 128) { "ExecutionCallId exceeds maximum length of 128: ${value.length}" }
    }

    override fun toString(): String = value
}

/**
 * Operating system platform of an execution environment.
 */
@Serializable
public enum class OsPlatform {
    Linux,
    Macos,
    Windows,
}

/**
 * Lifecycle status of a registered execution environment.
 */
@Serializable
public enum class EnvironmentStatus {
    Online,
    Offline,
    Revoked,
}

/**
 * Public status snapshot describing a registered execution environment.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class EnvironmentDescriptor(
    public val environmentId: EnvironmentId,
    public val displayName: String,
    public val osPlatform: OsPlatform,
    public val hostname: String,
    public val status: EnvironmentStatus,
    public val connectionGeneration: ConnectionGeneration? = null,
    public val lastHeartbeatEpochMillis: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val owner: ResourceOwner? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val readOnly: Boolean = false,
)
