@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

public val EnvironmentTerminalRetention: Duration = 10.minutes
public const val EnvironmentTerminalMaxRetainedBytes: Int = 1024 * 1024

/** Opaque 128-bit reference identifying a backend-tracked environment terminal across devices. */
@JvmInline
@Serializable
public value class EnvironmentTerminalRef(public val value: String) {
    init {
        require(isBusinessOpaqueReference(value)) { "Invalid environment terminal reference" }
    }
}

@Serializable
public enum class EnvironmentTerminalStatus {
    @SerialName("running") Running,
    @SerialName("exited") Exited,
    @SerialName("disconnected") Disconnected,
}

@Serializable
public data class EnvironmentTerminalSummary(
    public val ref: EnvironmentTerminalRef,
    public val environmentId: String,
    public val environmentName: String,
    public val agentId: AgentId? = null,
    public val sessionId: Int,
    public val agentSessionId: Int? = null,
    public val registrationNonce: String,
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
    public val yieldTimeMs: Long = 10_000L,
    public val maxOutputTokens: UInt? = null,
    public val tty: Boolean = true,
    public val login: Boolean = true,
    public val ttlSeconds: Long? = null,
)

@Serializable
public data class EnvironmentTerminalWriteRequest(
    public val chars: String,
    public val closeInput: Boolean = false,
    public val yieldTimeMs: Long = 250L,
    public val maxOutputTokens: UInt? = null,
)

@Serializable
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

@Serializable
public data class EnvironmentTerminalAwaitRequest(
    public val refs: List<EnvironmentTerminalRef>,
    public val timeoutMs: Long = 300_000L,
)

@Serializable
public data class EnvironmentTerminalAwaitState(
    public val terminals: List<EnvironmentTerminalSummary>,
    public val completedRefs: List<EnvironmentTerminalRef> = emptyList(),
    public val allDone: Boolean = false,
    public val timedOut: Boolean = false,
)
