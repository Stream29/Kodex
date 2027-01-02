package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Canonical JSON codec for Backend <-> Environment Agent control frames.
 */
public val EnvironmentControlJson: Json = Json {
    classDiscriminator = "frame_type"
    encodeDefaults = true
    ignoreUnknownKeys = false
}

/**
 * Machine-readable reason returned when an Environment Agent handshake is rejected.
 */
@Serializable
public enum class HandshakeErrorCode {
    UNSUPPORTED_PROTOCOL,
    BACKEND_INSTANCE_MISMATCH,
    UNAUTHORIZED,
    ROLE_FORBIDDEN,
    ENVIRONMENT_REVOKED,
    ENVIRONMENT_MISMATCH,
    INVALID_HELLO,
}

/** Launch configuration for an enabled stdio server on the receiving environment. */
@Serializable
public data class StdioMcpSpec(
    public val command: String,
) {
    override fun toString(): String = "StdioMcpSpec(command=${redactMcpDiagnostic(command)})"
}

/** The reported connection state and catalog for one hosted stdio server. */
@Serializable
public data class RemoteStdioMcpState(
    public val state: McpClientState,
    public val catalogGeneration: Long,
    public val tools: List<McpCatalogTool>,
) {
    init {
        require(state != McpClientState.AuthenticationBlocked) {
            "A remote stdio MCP server cannot be blocked on OAuth."
        }
    }
}

/**
 * Bidirectional wire frame exchanged over the Environment Agent WebSocket control channel.
 */
@Serializable
public sealed interface EnvironmentControlFrame {
    /**
     * Initial frame sent by an Environment Agent immediately after WebSocket upgrade.
     *
     * Authentication tokens are NEVER carried in this body; Bearer credentials travel strictly
     * in the HTTP `Authorization` header during the upgrade handshake.
     */
    @Serializable
    @SerialName("agent_hello")
    public data class AgentHello(
        public val protocolVersion: String,
        public val expectedBackendInstanceId: BackendInstanceId?,
        public val environmentId: EnvironmentId,
        public val displayName: String,
        public val osPlatform: OsPlatform,
        public val hostname: String,
        /** Effective KODEX_HOME path on this environment (defaults to `~/.kodex` on the daemon). */
        public val kodexHome: String,
        public val discoveredShells: List<AutoDetectedShell> = emptyList(),
        public val hostDefaultShell: String? = null,
    ) : EnvironmentControlFrame

    /**
     * Acceptance frame sent by the Backend once [AgentHello] and credentials pass validation.
     */
    @Serializable
    @SerialName("backend_welcome")
    public data class BackendWelcome(
        public val protocolVersion: String,
        public val backendInstanceId: BackendInstanceId,
        public val environmentId: EnvironmentId,
        public val connectionGeneration: ConnectionGeneration,
        public val heartbeatIntervalMillis: Long,
        public val deadTimeoutMillis: Long,
    ) : EnvironmentControlFrame

    /**
     * Rejection frame sent by the Backend before closing an unadmitted handshake.
     */
    @Serializable
    @SerialName("handshake_rejected")
    public data class HandshakeRejected(
        public val code: HandshakeErrorCode,
        public val message: String,
    ) : EnvironmentControlFrame

    /**
     * Application-level liveness heartbeat tied to the active [generation].
     */
    @Serializable
    @SerialName("heartbeat")
    public data class Heartbeat(
        public val generation: ConnectionGeneration,
        public val timestampEpochMillis: Long,
    ) : EnvironmentControlFrame

    /**
     * Graceful shutdown notice sent by an Environment Agent before disconnecting.
     */
    @Serializable
    @SerialName("agent_draining")
    public data class AgentDraining(
        public val generation: ConnectionGeneration,
        public val reason: String? = null,
    ) : EnvironmentControlFrame

    /**
     * Execution request dispatched from Backend to Environment Agent.
     */
    @Serializable
    @SerialName("dispatch_call")
    public data class DispatchCall(
        public val callId: ExecutionCallId,
        public val generation: ConnectionGeneration,
        public val agentId: AgentId? = null,
        public val operation: EnvironmentOperation,
        public val injectedEnv: Map<String, String> = emptyMap(),
    ) : EnvironmentControlFrame

    /**
     * Cooperative cancellation request for an in-flight call on [generation].
     */
    @Serializable
    @SerialName("cancel_call")
    public data class CancelCall(
        public val callId: ExecutionCallId,
        public val generation: ConnectionGeneration,
        public val reason: String? = null,
    ) : EnvironmentControlFrame

    /**
     * Terminal execution result sent from Environment Agent to Backend.
     */
    @Serializable
    @SerialName("call_result")
    public data class CallResult(
        public val callId: ExecutionCallId,
        public val generation: ConnectionGeneration,
        public val outcome: EnvironmentCallOutcome,
    ) : EnvironmentControlFrame

    /** Complete desired stdio server set for this connection generation. */
    @Serializable
    @SerialName("mcp_stdio_config_sync")
    public data class McpStdioConfigSync(
        public val generation: ConnectionGeneration,
        public val revision: Long,
        public val servers: Map<String, StdioMcpSpec>,
    ) : EnvironmentControlFrame

    /** Hosted stdio server snapshot for the reconciled configuration revision. */
    @Serializable
    @SerialName("mcp_stdio_state_push")
    public data class McpStdioStatePush(
        public val generation: ConnectionGeneration,
        public val revision: Long,
        public val servers: Map<String, RemoteStdioMcpState>,
    ) : EnvironmentControlFrame

    /** Backend request asking the Environment Agent to terminate a hosted ACP process and report [AcpBridgeState.Terminated]. */
    @Serializable
    @SerialName("acp_bridge_close")
    public data class AcpBridgeClose(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
    ) : EnvironmentControlFrame

    /** Asynchronous bridge lifecycle notification pushed by the Environment Agent. */
    @Serializable
    @SerialName("acp_bridge_state_push")
    public data class AcpBridgeStatePush(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
        public val state: AcpBridgeState,
    ) : EnvironmentControlFrame

    /** Short-lived, credential-free probe requesting observed ACP config options. */
    @Serializable
    @SerialName("acp_local_probe")
    public data class AcpLocalProbe(
        public val generation: ConnectionGeneration,
        public val probeId: String,
        public val command: String,
        public val args: List<String> = emptyList(),
        public val cwd: String,
        public val timeoutMillis: Long = MaxAcpLocalProbeTimeoutMillis,
    ) : EnvironmentControlFrame {
        init {
            require(probeId.isNotBlank()) { "ACP probeId must not be blank." }
            require(command.isNotBlank()) { "ACP probe command must not be blank." }
            require(cwd.isNotBlank()) { "ACP probe cwd must not be blank." }
            require('\u0000' !in command && args.none { '\u0000' in it } && '\u0000' !in cwd) {
                "ACP probe command, args, and cwd must not contain NUL."
            }
            require(timeoutMillis in 1L..MaxAcpLocalProbeTimeoutMillis) {
                "ACP probe timeoutMillis=$timeoutMillis must be within 1..$MaxAcpLocalProbeTimeoutMillis."
            }
        }

        override fun toString(): String =
            "AcpLocalProbe(generation=$generation, probeId=$probeId, command=${redactMcpDiagnostic(command)}, argsCount=${args.size})"
    }

    /** Daemon reply to one independent [AcpLocalProbe]. */
    @Serializable
    @SerialName("acp_local_probe_result")
    public data class AcpLocalProbeResult(
        public val generation: ConnectionGeneration,
        public val probeId: String,
        public val outcome: AcpLocalProbeOutcome,
    ) : EnvironmentControlFrame {
        init {
            require(probeId.isNotBlank()) { "ACP probeId must not be blank." }
        }

        override fun toString(): String =
            "AcpLocalProbeResult(generation=$generation, probeId=$probeId, outcome=$outcome)"
    }

    /** WS-owner request to reuse or open a Daemon-owned per-Agent ACP attachment. */
    @Serializable
    @SerialName("acp_local_acquire")
    public data class AcpLocalAcquire(
        public val target: AcpLocalTarget,
        public val mode: AcpLocalAcquireMode,
    ) : EnvironmentControlFrame {
        override fun toString(): String = "AcpLocalAcquire(target=$target, mode=$mode)"
    }

    /** Daemon reply to one [AcpLocalAcquire] tied to its exact [AcpCallIdentity]. */
    @Serializable
    @SerialName("acp_local_acquire_result")
    public data class AcpLocalAcquireResult(
        public val call: AcpCallIdentity,
        public val outcome: AcpLocalAcquireOutcome,
    ) : EnvironmentControlFrame {
        override fun toString(): String = "AcpLocalAcquireResult(call=$call, outcome=$outcome)"
    }

    /** Priority release or retire-after-use notice for one Daemon-owned ACP call or attachment. */
    @Serializable
    @SerialName("acp_local_release")
    public data class AcpLocalRelease(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long? = null,
        public val retireAfterUse: Boolean = false,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration == null || attachmentGeneration > 0L) {
                "ACP attachmentGeneration must be positive when present."
            }
        }

        override fun toString(): String =
            "AcpLocalRelease(call=$call, attachmentGeneration=$attachmentGeneration, retireAfterUse=$retireAfterUse)"
    }

    /** One ordered chunk of staged `session/prompt` parts validated before PG commit C. */
    @Serializable
    @SerialName("acp_local_prompt_stage_chunk")
    public data class AcpLocalPromptStageChunk(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val stageId: String,
        public val chunkSeq: Long,
        public val chunkOffset: Int,
        public val totalBytes: Int,
        public val isLastChunk: Boolean,
        public val payloadBase64: String,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(stageId.isNotBlank()) { "ACP stageId must not be blank." }
            require(chunkSeq > 0L) { "ACP chunkSeq must be positive." }
            require(totalBytes in 1..MaxAcpLocalStagePayloadBytes) {
                "ACP staged payload totalBytes=$totalBytes exceeds limit $MaxAcpLocalStagePayloadBytes."
            }
            require(chunkOffset in 0 until totalBytes) { "ACP chunkOffset out of range." }
            require(payloadBase64.isNotEmpty()) { "ACP chunk payload must not be empty." }
        }

        override fun toString(): String =
            "AcpLocalPromptStageChunk(call=$call, attachmentGeneration=$attachmentGeneration, stageId=$stageId, chunkSeq=$chunkSeq, offset=$chunkOffset, total=$totalBytes, last=$isLastChunk)"
    }

    /** Priority abort freeing any staged prompt bytes without cancelling or retiring a healthy bridge. */
    @Serializable
    @SerialName("acp_local_prompt_stage_abort")
    public data class AcpLocalPromptStageAbort(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val stageId: String,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(stageId.isNotBlank()) { "ACP stageId must not be blank." }
        }

        override fun toString(): String =
            "AcpLocalPromptStageAbort(call=$call, attachmentGeneration=$attachmentGeneration, stageId=$stageId)"
    }

    /** Daemon reply to a staged prompt sequence after validating AGY and the 32 MiB line limit. */
    @Serializable
    @SerialName("acp_local_prompt_stage_result")
    public data class AcpLocalPromptStageResult(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val outcome: AcpLocalStageOutcome,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
        }

        override fun toString(): String =
            "AcpLocalPromptStageResult(call=$call, attachmentGeneration=$attachmentGeneration, outcome=$outcome)"
    }

    /** Small post-commit frame authorizing Daemon to enter `session/prompt` or native `/compact`. */
    @Serializable
    @SerialName("acp_local_prompt_authorize")
    public data class AcpLocalPromptAuthorize(
        public val authorization: AcpLocalPromptAuthorization,
    ) : EnvironmentControlFrame {
        override fun toString(): String = "AcpLocalPromptAuthorize($authorization)"
    }

    /** Priority cooperative cancel request. Sequence `>= 2` requires durable `cancel_unfenced` confirmation. */
    @Serializable
    @SerialName("acp_local_prompt_cancel")
    public data class AcpLocalPromptCancel(
        public val binding: AcpCallBinding,
        public val cancelSeq: Int,
        public val cancelUnfencedConfirmed: Boolean,
    ) : EnvironmentControlFrame {
        init {
            require(cancelSeq >= 1) { "ACP cancelSeq must be >= 1." }
        }

        override fun toString(): String =
            "AcpLocalPromptCancel(binding=$binding, cancelSeq=$cancelSeq, fenced=$cancelUnfencedConfirmed)"
    }

    /** Daemon reply for one deduplicated cooperative cancel sequence. */
    @Serializable
    @SerialName("acp_local_prompt_cancel_ack")
    public data class AcpLocalPromptCancelAck(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val cancelSeq: Int,
        public val status: AcpLocalCancelStatus,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(cancelSeq >= 1) { "ACP cancelSeq must be >= 1." }
        }

        override fun toString(): String =
            "AcpLocalPromptCancelAck(call=$call, attachmentGeneration=$attachmentGeneration, cancelSeq=$cancelSeq, status=$status)"
    }

    /** Serialized live config option write on one held Daemon attachment. */
    @Serializable
    @SerialName("acp_local_config_write")
    public data class AcpLocalConfigWrite(
        public val binding: AcpCallBinding,
        public val opId: String,
        public val configId: String,
        public val value: String,
        public val step: io.github.stream29.kodex.acp.contract.AcpWriteStep,
        public val timeoutMs: Long,
    ) : EnvironmentControlFrame {
        init {
            require(step.kind == io.github.stream29.kodex.acp.contract.AcpWriteKind.Configure)
            require(opId.isNotBlank() && configId.isNotBlank()) { "ACP opId and configId must not be blank." }
            require(timeoutMs in 1L..MaxAcpLocalOperationTimeoutMillis) {
                "ACP config timeoutMs=$timeoutMs must be within 1..$MaxAcpLocalOperationTimeoutMillis."
            }
        }

        override fun toString(): String =
            "AcpLocalConfigWrite(binding=$binding, opId=$opId, configId=$configId)"
    }

    /** Daemon reply to one [AcpLocalConfigWrite]. */
    @Serializable
    @SerialName("acp_local_config_write_result")
    public data class AcpLocalConfigWriteResult(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val opId: String,
        public val outcome: AcpLocalConfigOutcome,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(opId.isNotBlank()) { "ACP opId must not be blank." }
        }

        override fun toString(): String =
            "AcpLocalConfigWriteResult(call=$call, attachmentGeneration=$attachmentGeneration, opId=$opId, outcome=$outcome)"
    }

    /** One ordered chunk of an [AcpLocalCallEvent] pushed one-way under the 64x64 KiB credit window. */
    @Serializable
    @SerialName("acp_local_event_chunk")
    public data class AcpLocalEventChunk(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val eventSeq: Long,
        public val chunkSeq: Long,
        public val chunkOffset: Int,
        public val totalBytes: Int,
        public val isLastChunk: Boolean,
        public val terminal: Boolean,
        public val payloadBase64: String,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(eventSeq > 0L && chunkSeq > 0L) { "ACP eventSeq and chunkSeq must be positive." }
            require(totalBytes in 1..MaxAcpLocalEventBytes) {
                "ACP event totalBytes=$totalBytes exceeds limit $MaxAcpLocalEventBytes."
            }
            require(chunkOffset in 0 until totalBytes) { "ACP chunkOffset out of range." }
            require(payloadBase64.isNotEmpty()) { "ACP event chunk payload must not be empty." }
        }

        override fun toString(): String =
            "AcpLocalEventChunk(call=$call, attachmentGeneration=$attachmentGeneration, eventSeq=$eventSeq, chunkSeq=$chunkSeq, offset=$chunkOffset, total=$totalBytes, last=$isLastChunk, terminal=$terminal)"
    }

    /** Priority coalesced cumulative chunk credit return for one local ACP call. */
    @Serializable
    @SerialName("acp_local_event_ack")
    public data class AcpLocalEventAck(
        public val call: AcpCallIdentity,
        public val attachmentGeneration: Long,
        public val ackedChunks: Long,
    ) : EnvironmentControlFrame {
        init {
            require(attachmentGeneration > 0L) { "ACP attachmentGeneration must be positive." }
            require(ackedChunks > 0L) { "ACP ackedChunks must be positive." }
        }

        override fun toString(): String =
            "AcpLocalEventAck(call=$call, attachmentGeneration=$attachmentGeneration, ackedChunks=$ackedChunks)"
    }
}

/** Lifecycle state reported by an Environment Agent for one hosted ACP stdio bridge. */
@Serializable
public sealed interface AcpBridgeState {
    @Serializable
    @SerialName("ready")
    public data object Ready : AcpBridgeState

    /** Reply to an idempotent Close, after process teardown (not merely stdout EOF). */
    @Serializable
    @SerialName("terminated")
    public data object Terminated : AcpBridgeState

    @Serializable
    @SerialName("exited")
    public data class Exited(
        public val exitCode: Int? = null,
        public val message: String? = null,
    ) : AcpBridgeState
}

/**
 * Environment-scoped operation executed on a target Environment Agent.
 *
 * File operations use the target OS's path syntax, including `~`. Relative paths resolve against
 * their optional working directory, or the daemon's default working directory if omitted.
 * Supplied paths must be non-blank and contain no NUL.
 */
@Serializable
public sealed interface EnvironmentOperation {
    @Serializable
    @SerialName("spawn_terminal")
    public data class SpawnTerminal(
        public val terminalId: ScriptRunRef,
        /** The original claim identity. Control traffic only; never inject into the process environment. */
        public val dispatchTicket: String,
        public val command: String,
        public val workingDirectory: String,
        public val shellSpec: ResolvedShellSpec,
        public val login: Boolean = true,
        public val tty: Boolean = true,
        /** Command-specific values such as KODEX_CMD. Dispatch-level injection takes precedence. */
        public val env: Map<String, String> = emptyMap(),
    ) : EnvironmentOperation {
        init {
            require(dispatchTicket.isNotBlank()) { "Terminal dispatch ticket must not be blank." }
        }

        override fun toString(): String = "SpawnTerminal(terminalId=$terminalId)"
    }

    @Serializable
    @SerialName("write_terminal")
    public data class WriteTerminal(
        public val terminalId: ScriptRunRef,
        public val chars: String = "",
        public val closeInput: Boolean = false,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("kill_terminal")
    public data class KillTerminal(
        public val terminalId: ScriptRunRef,
    ) : EnvironmentOperation

    /**
     * Read-only bounded pull of terminal output retained in the Daemon's memory registry.
     * [observedTotal] is non-null only for follow pulls; when caught up the Daemon waits up to 2s.
     */
    @Serializable
    @SerialName("read_terminal_output")
    public data class ReadTerminalOutput(
        public val terminalId: ScriptRunRef,
        /** The original claim identity. Control traffic only; never log or expose to users. */
        public val dispatchTicket: String,
        public val offset: ULong,
        public val limit: UInt,
        public val observedTotal: ULong? = null,
    ) : EnvironmentOperation {
        init {
            require(dispatchTicket.isNotBlank()) { "Terminal dispatch ticket must not be blank." }
            require(limit <= MaxTerminalOutputSnapshotBytes) {
                "Terminal output pull limit $limit exceeds $MaxTerminalOutputSnapshotBytes bytes."
            }
        }

        override fun toString(): String =
            "ReadTerminalOutput(terminalId=$terminalId, offset=$offset, limit=$limit, observedTotal=$observedTotal)"
    }

    /**
     * Credential-free non-terminal one-shot executable invocation (for probes such as `agy usage --json`).
     *
     * Runs directly via Layer 0 process execution with `tty = false`, stdin closed immediately,
     * no Terminals store registration, and no AgentCli token injection.
     */
    @Serializable
    @SerialName("run_one_shot_command")
    public data class RunOneShotCommand(
        public val executable: String,
        public val arguments: List<String> = emptyList(),
        public val workingDirectory: String = "~",
        public val timeoutMillis: Long = 20_000L,
        public val maxOutputBytes: Int = 262_144,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("apply_patch")
    public data class ApplyPatch(
        public val workingDirectory: String,
        public val patch: String,
    ) : EnvironmentOperation

    /**
     * Obtain metadata without reading the file body unless [includeSha256] is requested.
     * Only this standalone operation may also suggest a parent for an unreadable directory.
     */
    @Serializable
    @SerialName("stat_file")
    public data class StatFile(
        public val path: String,
        public val workingDirectory: String? = null,
        public val includeSha256: Boolean = false,
    ) : EnvironmentOperation

    /** List children of [path], or of the effective working directory when [path] is null. */
    @Serializable
    @SerialName("list_directory")
    public data class ListDirectory(
        public val path: String? = null,
        public val workingDirectory: String? = null,
        public val directoriesOnly: Boolean = false,
        public val maxEntries: Int = 500,
    ) : EnvironmentOperation

    /** Stream bytes via HTTP PUT. [offset] is zero-based; null [length] reads to EOF. */
    @Serializable
    @SerialName("read_file")
    public data class ReadFile(
        public val path: String,
        public val workingDirectory: String? = null,
        public val transferId: String,
        public val offset: Long = 0L,
        public val length: Long? = null,
        /** Optional preflight cap on the file size, not just on the requested range. */
        public val maxBytes: Long? = null,
        /** Optional full-file SHA-256 precondition, checked before HTTP transfer. */
        public val ifMatchSha256: String? = null,
    ) : EnvironmentOperation

    /** Stream bytes via HTTP GET; no request body is part of the control frame. */
    @Serializable
    @SerialName("write_file")
    public data class WriteFile(
        public val path: String,
        public val workingDirectory: String? = null,
        public val transferId: String,
        public val condition: FileWriteCondition,
        public val createParents: Boolean = false,
        public val maxBytes: Long? = null,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("create_directory")
    public data class CreateDirectory(
        public val path: String,
        public val workingDirectory: String? = null,
        public val createParents: Boolean = true,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("move_file")
    public data class MoveFile(
        public val sourcePath: String,
        public val destinationPath: String,
        public val workingDirectory: String? = null,
        public val overwrite: Boolean = false,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("delete_file")
    public data class DeleteFile(
        public val path: String,
        public val workingDirectory: String? = null,
        public val recursive: Boolean = false,
        public val mustExist: Boolean = true,
    ) : EnvironmentOperation

    /** Ask the target environment's desktop launcher to open the original file. */
    @Serializable
    @SerialName("open_file_locally")
    public data class OpenFileLocally(
        public val path: String,
        public val workingDirectory: String? = null,
    ) : EnvironmentOperation

    /**
     * Scans context files using [sources].
     *
     * When [workingDirectory] is `null`, this is an explicit custom-roots-only scan: the daemon
     * ignores built-in user roots, git root, and project flags, returns no working directory or
     * status, and tags each discovered file with its 0-based [DiscoveredContextFile.customRootIndex]
     * in [AgentContextSourceSettings.customSources].
     */
    @Serializable
    @SerialName("scan_environment_context")
    public data class ScanEnvironmentContext(
        public val workingDirectory: String? = null,
        public val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
    ) : EnvironmentOperation {
        init {
            require(workingDirectory == null || (workingDirectory.isNotBlank() && '\u0000' !in workingDirectory)) {
                "ScanEnvironmentContext.workingDirectory must be non-blank and must not contain NUL when present."
            }
        }
    }

    @Serializable
    @SerialName("invoke_environment_hook")
    public data class InvokeEnvironmentHook(
        public val hookName: String,
        public val command: String,
        public val payloadJson: String,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("mcp_call_tool")
    public data class McpCallTool(
        public val serverName: String,
        public val toolName: String,
        public val arguments: JsonObject,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("mcp_reconnect")
    public data class McpReconnect(
        public val serverName: String,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("probe_shells")
    public data object ProbeShells : EnvironmentOperation
}

/**
 * Metadata and body of a context file discovered on a target environment.
 */
@Serializable
public data class DiscoveredContextFile(
    public val path: String,
    public val scope: String,
    public val kind: String,
    public val content: String,
    /** Zero-based index into the request's `sources.customSources` for custom user roots; `null` for built-in user and project files. */
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "DiscoveredContextFile.customRootIndex must be non-negative when present."
        }
        require(customRootIndex == null || scope == "user") {
            "Only user-scoped context files may carry customRootIndex."
        }
    }
}

/** Whether the requested directory was available for discovery of project context. */
@Serializable
public enum class ContextWorkingDirectoryStatus {
    Available,
    MissingOrNotDirectory,
}

/**
 * Successful operation payload returned inside [EnvironmentCallOutcome.Succeeded].
 */
@Serializable
public sealed interface EnvironmentOperationResult {
    @Serializable
    @SerialName("spawn_terminal_started")
    public data object SpawnTerminalStarted : EnvironmentOperationResult

    @Serializable
    @SerialName("write_terminal_accepted")
    public data object WriteTerminalAccepted : EnvironmentOperationResult

    @Serializable
    @SerialName("kill_terminal_accepted")
    public data object KillTerminalAccepted : EnvironmentOperationResult

    @Serializable
    @SerialName("terminal_output_chunk")
    public data class TerminalOutputChunk(
        public val status: TerminalOutputPullStatus,
        public val totalByteCount: ULong = 0uL,
        public val offset: ULong = 0uL,
        public val nextOffset: ULong = 0uL,
        public val omittedByteCount: ULong = 0uL,
        public val headBase64: String = "",
        public val tailBase64: String = "",
        public val sealed: Boolean = false,
        public val sealIncomplete: Boolean = false,
    ) : EnvironmentOperationResult {
        init {
            require(headBase64.length + tailBase64.length <= MaxTerminalOutputPullEncodedBytes) {
                "Encoded terminal output exceeds $MaxTerminalOutputPullEncodedBytes bytes."
            }
        }
    }

    @Serializable
    @SerialName("one_shot_command_output")
    public data class OneShotCommandOutput(
        public val exitCode: Int?,
        public val output: String,
        public val timedOut: Boolean,
        public val outputTruncated: Boolean,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("patch_applied")
    public data class PatchApplied(
        public val summary: String,
        public val affectedFiles: List<String>,
    ) : EnvironmentOperationResult

    /** Metadata for the requested path, or for the destination after a move. */
    @Serializable
    @SerialName("file_stat")
    public data class FileStat(
        public val exists: Boolean,
        /** The canonical target when present, or the resolved requested path when absent. */
        public val canonicalPath: String,
        /** [FileKind.Other] when the path does not exist. */
        public val kind: FileKind,
        public val sizeBytes: Long? = null,
        /** Modification time in nanoseconds since the Unix epoch, when available. */
        public val lastModifiedNanos: Long? = null,
        /** Opaque filesystem identity, when provided by the host. */
        public val fileKey: String? = null,
        public val isSymlink: Boolean,
        public val readable: Boolean,
        /** Full-file SHA-256 in lowercase hex, when computed. */
        public val sha256: String? = null,
        /**
         * For a missing non-link, the nearest existing directory found by walking up the path.
         * For an existing unreadable directory, [EnvironmentOperation.StatFile] may instead
         * return the logical parent of the requested entry, not the canonical link target's parent.
         * This hint is not probed and does not guarantee readability. Use [exists] to detect absence.
         */
        public val nearestExistingAncestor: String? = null,
    ) : EnvironmentOperationResult

    /** Directories first, names sorted case-insensitively; [totalCount] is before truncation. */
    @Serializable
    @SerialName("directory_entries")
    public data class DirectoryEntries(
        public val canonicalPath: String,
        public val parentPath: String?,
        public val entries: List<EnvironmentEntry>,
        public val truncated: Boolean,
        public val totalCount: Int,
    ) : EnvironmentOperationResult

    /** Metadata-only read outcome. The file body travels separately over HTTP. */
    @Serializable
    public sealed interface FileReadOutcome : EnvironmentOperationResult {
        /** [sha256] hashes the bytes actually transferred, which may be a range. */
        @Serializable
        @SerialName("file_read_completed")
        public data class Completed(
            public val stat: FileStat,
            public val bytesTransferred: Long,
            public val sha256: String,
        ) : FileReadOutcome

        /** The file exceeded the requested cap; no HTTP transfer was started. */
        @Serializable
        @SerialName("file_read_too_large")
        public data class TooLarge(public val stat: FileStat) : FileReadOutcome

        /** The SHA-256 precondition failed; no HTTP transfer was started. */
        @Serializable
        @SerialName("file_read_revision_mismatch")
        public data class RevisionMismatch(public val stat: FileStat) : FileReadOutcome
    }

    @Serializable
    public sealed interface FileWriteOutcome : EnvironmentOperationResult {
        /** The complete file was published; [sha256] hashes the written bytes. */
        @Serializable
        @SerialName("file_write_written")
        public data class Written(
            public val stat: FileStat,
            public val bytesWritten: Long,
            public val sha256: String,
        ) : FileWriteOutcome

        /** Preflight conflicts start no HTTP transfer; conflicts at publication leave no new file. */
        @Serializable
        @SerialName("file_write_conflict")
        public data class Conflict(
            public val reason: FileWriteConflictReason,
            public val actualStat: FileStat?,
        ) : FileWriteOutcome
    }

    @Serializable
    @SerialName("file_deleted")
    public data class FileDeleted(
        public val existed: Boolean,
    ) : EnvironmentOperationResult

    /**
     * `started == true` only confirms that the launcher accepted the file, not that the destination
     * application loaded it. `started == false` does not prove that nothing was opened or that no
     * side effect occurred; check the target before retrying.
     */
    @Serializable
    @SerialName("local_file_opened")
    public data class LocalFileOpened(
        public val started: Boolean,
        public val message: String? = null,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("environment_context_scanned")
    public data class EnvironmentContextScanned(
        /** The canonical cwd when requested and available, the requested path when missing, or `null` for custom-roots-only scans. */
        public val canonicalWorkingDirectory: String? = null,
        /** Only user-scoped files are returned when the cwd is missing or not a directory; custom-roots-only scans return only custom user files with [DiscoveredContextFile.customRootIndex]. */
        public val files: List<DiscoveredContextFile>,
        /** Non-null if and only if [canonicalWorkingDirectory] is non-null. */
        public val workingDirectoryStatus: ContextWorkingDirectoryStatus? = null,
        /**
         * `true` when scan limits or isolated optional source/skill errors omitted files or directories,
         * or when a project instruction file (`scope == "project"` `agents_md` / `agents_override_md`)
         * crossing the 32 KiB project budget was truncated to a complete UTF-8 code-point prefix.
         * User instructions and skill files are always returned complete.
         */
        public val truncated: Boolean = false,
    ) : EnvironmentOperationResult {
        init {
            require((canonicalWorkingDirectory == null) == (workingDirectoryStatus == null)) {
                "canonicalWorkingDirectory and workingDirectoryStatus must either both be present or both be null."
            }
            if (canonicalWorkingDirectory == null) {
                require(files.all { it.scope == "user" && it.customRootIndex != null }) {
                    "Custom-roots-only scans may only return user-scoped files with customRootIndex."
                }
            } else if (workingDirectoryStatus == ContextWorkingDirectoryStatus.MissingOrNotDirectory) {
                require(files.all { it.scope == "user" }) {
                    "Only user-scoped files may be returned when the working directory is unavailable."
                }
            }
        }
    }

    @Serializable
    @SerialName("hook_invoked")
    public data class HookInvoked(
        public val exitCode: Int,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("mcp_call_tool_output")
    public data class McpCallToolOutput(
        public val result: CallToolResult,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("mcp_reconnect_output")
    public data object McpReconnectOutput : EnvironmentOperationResult

    @Serializable
    @SerialName("shells_probed")
    public data class ShellsProbed(
        public val discoveredShells: List<AutoDetectedShell>,
        public val hostDefaultShell: String? = null,
    ) : EnvironmentOperationResult
}

/**
 * Wire-level outcome reported by an Environment Agent for a dispatched call.
 */
@Serializable
public sealed interface EnvironmentCallOutcome {
    @Serializable
    @SerialName("succeeded")
    public data class Succeeded(
        public val result: EnvironmentOperationResult,
    ) : EnvironmentCallOutcome

    @Serializable
    @SerialName("tool_error")
    public data class ToolError(
        public val message: String,
        public val code: String? = null,
    ) : EnvironmentCallOutcome

    @Serializable
    @SerialName("cancelled")
    public data class Cancelled(
        public val reason: String? = null,
    ) : EnvironmentCallOutcome
}

/**
 * Machine-readable [EnvironmentCallOutcome.ToolError.code] values (forwarded as
 * [RemoteCallState.FailedToolError.code]) reserved exclusively for [EnvironmentOperation.ReadFile]
 * when the daemon confirms file invalidation before sending the first body byte.
 * No control frame, field, or [EnvironmentOperationResult.FileReadOutcome] branch is added.
 *
 * `GET /api/environments/files/content` maps these codes only before transfer `ready` completes
 * and before the HTTP response is committed:
 * - [NotFound] maps to `404 NOT_FOUND` (`BusinessEffect.NotApplied`).
 * - [NotRegular] maps to `422 INVALID_ENVIRONMENT_OR_DIRECTORY` (`BusinessEffect.NotApplied`)
 *   with `details.category = "environment_not_a_file"`.
 *
 * Legacy codes (including `NON_REGULAR_FILE_UNSUPPORTED` and `PROCESS_FD_PATH_UNSUPPORTED`),
 * unknown codes, non-`FailedToolError` outcomes, and failures after `ready` or response commit
 * fall back to the existing `requireValue()` / `EnvironmentRejected` chain (aborting the body
 * without writing JSON once streaming has started). Non-read operations retain legacy codes.
 * CLI media reads fold [NotRegular] into the existing `NON_REGULAR_FILE_UNSUPPORTED` `BadRequest`
 * branch (exit 2), while [NotFound] stays on the general failure path and descriptor handling is
 * unchanged.
 */
public object FileReadError {
    /** The requested regular file was confirmed absent before the first body byte was sent. */
    public const val NotFound: String = "FILE_READ_NOT_FOUND"

    /** The requested path was confirmed not to be a regular file before the first body byte was sent. */
    public const val NotRegular: String = "FILE_READ_NOT_REGULAR"
}
