@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

public val EnvironmentTerminalActiveLease: Duration = 60.seconds
public val EnvironmentTerminalRetention: Duration = 1.minutes
public const val EnvironmentTerminalMaxRetainedBytes: Int = 256 * 1024

/** Opaque 128-bit reference identifying a backend-tracked environment terminal across devices. */
public typealias EnvironmentTerminalRef = io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

@Serializable
public enum class EnvironmentTerminalStatus {
    @SerialName("running") Running,
    @SerialName("exited") Exited,
    @SerialName("killed") Killed,
}

@Serializable
public data class EnvironmentTerminalSummary(
    public val ref: EnvironmentTerminalRef,
    public val environmentId: String,
    public val environmentName: String,
    public val agentId: AgentId? = null,
    public val name: String = "",
    public val command: String,
    public val cwd: String,
    public val shell: String? = null,
    public val status: EnvironmentTerminalStatus,
    public val exitCode: Int? = null,
    public val totalByteCount: ULong = 0uL,
    public val retainedStartOffset: ULong = 0uL,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val expiresAt: Instant? = null,
)

@Serializable
public data class EnvironmentTerminalSpawnRequest(
    public val environmentName: String? = null,
    public val command: String,
    public val name: String? = null,
    public val cwd: String = "~",
    public val shell: String? = null,
    public val timeoutSeconds: Long = 10L,
    public val maxOutputTokens: UInt? = null,
    public val tty: Boolean = true,
    public val login: Boolean = true,
    public val ttlSeconds: Long? = null,
    @SerialName("notify_on_exit") public val notifyOnExit: Boolean = true,
)

@Serializable
public data class EnvironmentTerminalWriteRequest(
    public val chars: String,
    public val closeInput: Boolean = false,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class EnvironmentTerminalOutputResult(
    public val ref: EnvironmentTerminalRef,
    public val environmentId: String,
    public val environmentName: String,
    public val status: EnvironmentTerminalStatus,
    public val exitCode: Int? = null,
    public val output: String = "",
    public val nextOffset: ULong = 0uL,
    public val totalByteCount: ULong = 0uL,
    public val originalTokenCount: UInt? = null,
    public val truncated: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val shell: String? = null,
)

@Serializable
public data class EnvironmentTerminalFollowChunk(
    public val ref: EnvironmentTerminalRef,
    public val status: EnvironmentTerminalStatus,
    public val exitCode: Int? = null,
    public val offset: ULong = 0uL,
    public val nextOffset: ULong = 0uL,
    public val totalByteCount: ULong = 0uL,
    public val text: String = "",
)
