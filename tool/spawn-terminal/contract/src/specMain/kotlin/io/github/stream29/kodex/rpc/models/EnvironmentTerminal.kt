@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.tool.spawnterminal.terminalExitedEventId
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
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

@Serializable
public enum class TerminalOutputIssue {
    @SerialName("unsampled") Unsampled,
    @SerialName("unavailable") Unavailable,
    @SerialName("lost") Lost,
    @SerialName("incomplete") Incomplete,
}

@Serializable
public sealed interface TerminalCommandLifecycle {
    @Serializable
    @SerialName("running")
    public data object Running : TerminalCommandLifecycle

    @Serializable
    @SerialName("exited")
    public data class Exited(public val exitCode: Int) : TerminalCommandLifecycle

    @Serializable
    @SerialName("killed")
    public data object Killed : TerminalCommandLifecycle

    @Serializable
    @SerialName("disconnected")
    public data object Disconnected : TerminalCommandLifecycle

    @Serializable
    @SerialName("unknown")
    public data object Unknown : TerminalCommandLifecycle
}

public fun TerminalLifecycle.toCommandLifecycle(): TerminalCommandLifecycle = when (this) {
    TerminalLifecycle.Running -> TerminalCommandLifecycle.Running
    is TerminalLifecycle.Exited -> TerminalCommandLifecycle.Exited(exitCode)
    TerminalLifecycle.Killed -> TerminalCommandLifecycle.Killed
}

@Serializable
public sealed interface TerminalLifecycle {
    @Serializable
    @SerialName("running")
    public data object Running : TerminalLifecycle

    @Serializable
    @SerialName("exited")
    public data class Exited(public val exitCode: Int) : TerminalLifecycle

    @Serializable
    @SerialName("killed")
    public data object Killed : TerminalLifecycle
}

/** Directory entry. Output and lease updates do not change this projection. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class EnvironmentTerminalSummary(
    public val ref: EnvironmentTerminalRef,
    public val environmentId: String,
    public val environmentName: String,
    public val agentId: AgentId? = null,
    public val name: String = "",
    public val command: String,
    public val cwd: String,
    public val shell: String? = null,
    public val lifecycle: TerminalLifecycle,
    public val createdAt: Instant,
    /** Explicit `--ttl` deadline, independent of the active lease and retained output lifetime. */
    public val hardDeadlineAt: Instant? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("exited_event_id")
    public val exitedEventId: String = terminalExitedEventId(ref),
)

/** Point-in-time metadata and output accounting for a single terminal. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class EnvironmentTerminalDetails(
    public val ref: EnvironmentTerminalRef,
    public val environmentId: String,
    public val environmentName: String,
    public val agentId: AgentId? = null,
    public val name: String = "",
    public val command: String,
    public val cwd: String,
    public val shell: String? = null,
    public val lifecycle: TerminalLifecycle,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val totalByteCount: ULong,
    public val retainedStartOffset: ULong,
    /** Explicit `--ttl` deadline, independent of the active lease and retained output lifetime. */
    public val hardDeadlineAt: Instant? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("exited_event_id")
    public val exitedEventId: String = terminalExitedEventId(ref),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("counts_sampled")
    public val countsSampled: Boolean = false,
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
    public val lifecycle: TerminalCommandLifecycle,
    public val output: String = "",
    public val nextOffset: ULong = 0uL,
    public val totalByteCount: ULong = 0uL,
    public val originalTokenCount: UInt? = null,
    public val truncated: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val shell: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("exited_event_id")
    public val exitedEventId: String = terminalExitedEventId(ref),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("output_issue")
    public val outputIssue: TerminalOutputIssue? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("counts_sampled")
    public val countsSampled: Boolean = false,
)

@Serializable
public data class EnvironmentTerminalOutputFrame(
    public val ref: EnvironmentTerminalRef,
    public val lifecycle: TerminalLifecycle,
    public val slice: StdoutSlice,
)
