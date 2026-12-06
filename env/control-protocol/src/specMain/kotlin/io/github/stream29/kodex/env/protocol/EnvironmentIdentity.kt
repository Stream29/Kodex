package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Current wire protocol version for the Backend <-> Environment Agent control channel.
 */
public const val EnvironmentControlProtocolVersion: Int = 4

/**
 * Minimum backward-compatible wire protocol version accepted from legacy Environment Agents.
 */
public const val MinSupportedEnvironmentControlProtocolVersion: Int = 3

/**
 * Default maximum serialized frame size in bytes (16 MiB).
 */
public const val DefaultEnvironmentMaxFrameBytes: Int = 16 * 1024 * 1024

/**
 * Default maximum number of concurrent remote calls per Environment Agent connection.
 */
public const val DefaultEnvironmentMaxConcurrentCalls: Int = 32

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
 * Authorization role bound to an authentication token or session credential.
 */
@Serializable
public enum class TokenRole {
    FrontendClient,
    EnvironmentAgent,
    AgentCli,
    AcpCli,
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
 * Negotiated transport and execution quotas for an Environment Agent.
 */
@Serializable
public data class EnvironmentCapabilities(
    public val maxFrameBytes: Int = DefaultEnvironmentMaxFrameBytes,
    public val maxConcurrentCalls: Int = DefaultEnvironmentMaxConcurrentCalls,
    /** Whether this agent can host stdio MCP servers. */
    // Legacy protocol-v2 peers reject unknown keys; advertise only when supported.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val mcpStdio: Boolean = false,
    /** Whether this agent can host an `agy acp` transparent stdio bridge. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val agyAcp: Boolean = false,
) {
    init {
        require(maxFrameBytes > 0) { "maxFrameBytes must be positive: $maxFrameBytes" }
        require(maxConcurrentCalls > 0) { "maxConcurrentCalls must be positive: $maxConcurrentCalls" }
    }
}

/**
 * Public status snapshot describing a registered execution environment.
 */
@Serializable
public data class EnvironmentDescriptor(
    public val environmentId: EnvironmentId,
    public val displayName: String,
    public val osPlatform: OsPlatform,
    public val hostname: String,
    public val capabilities: EnvironmentCapabilities,
    public val status: EnvironmentStatus,
    public val connectionGeneration: ConnectionGeneration? = null,
    public val lastHeartbeatEpochMillis: Long? = null,
)
