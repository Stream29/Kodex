package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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

/**
 * Output stream classification for incremental [EnvironmentControlFrame.CallChunk] payloads.
 */
@Serializable
public enum class ChunkStream {
    Stdout,
    Stderr,
    MediaBytes,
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
        public val protocolVersion: Int,
        public val expectedBackendInstanceId: BackendInstanceId?,
        public val environmentId: EnvironmentId,
        public val displayName: String,
        public val osPlatform: OsPlatform,
        public val hostname: String,
        public val capabilities: EnvironmentCapabilities,
    ) : EnvironmentControlFrame

    /**
     * Acceptance frame sent by the Backend once [AgentHello] and credentials pass validation.
     */
    @Serializable
    @SerialName("backend_welcome")
    public data class BackendWelcome(
        public val protocolVersion: Int,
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
     * Ordered streaming payload chunk sent from Environment Agent to Backend.
     */
    @Serializable
    @SerialName("call_chunk")
    public data class CallChunk(
        public val callId: ExecutionCallId,
        public val generation: ConnectionGeneration,
        public val sequence: Long,
        public val stream: ChunkStream,
        public val dataBase64: String,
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

    /**
     * Asynchronous push notification emitted when a background terminal session exits on the Agent.
     */
    @Serializable
    @SerialName("terminal_exited_push")
    public data class TerminalExitedPush(
        public val generation: ConnectionGeneration,
        public val agentId: AgentId,
        public val sessionId: Int,
        public val commandName: String,
        public val tailOutput: String,
        public val exitCode: Int,
    ) : EnvironmentControlFrame
}

/**
 * Environment-scoped operation executed on a target Environment Agent.
 */
@Serializable
public sealed interface EnvironmentOperation {
    /**
     * Capability that the target environment must advertise before this operation can be dispatched.
     */
    public val requiredCapability: EnvironmentCapability

    @Serializable
    @SerialName("exec_command")
    public data class ExecCommand(
        public val command: String,
        public val workingDirectory: String,
        public val shell: String? = null,
        public val login: Boolean = false,
        public val tty: Boolean = true,
        public val yieldTimeMillis: Long = 10_000L,
        public val maxOutputTokens: Int? = null,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Shell
    }

    @Serializable
    @SerialName("write_stdin")
    public data class WriteStdin(
        public val sessionId: Int,
        public val chars: String = "",
        public val yieldTimeMillis: Long = 250L,
        public val maxOutputTokens: Int? = null,
        public val closeInput: Boolean = false,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Shell
    }

    @Serializable
    @SerialName("read_shell_output")
    public data class ReadShellOutput(
        public val sessionId: Int,
        public val offset: ULong,
        public val limit: UInt,
        public val registrationNonce: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Shell
    }

    @Serializable
    @SerialName("close_shell_session")
    public data class CloseShellSession(
        public val sessionId: Int,
        public val registrationNonce: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Shell
    }

    @Serializable
    @SerialName("apply_patch")
    public data class ApplyPatch(
        public val workingDirectory: String,
        public val patch: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Filesystem
    }

    @Serializable
    @SerialName("read_media")
    public data class ReadMedia(
        public val workingDirectory: String,
        public val path: String,
        public val maxBytes: Long,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Filesystem
    }

    @Serializable
    @SerialName("validate_directory")
    public data class ValidateDirectory(
        public val path: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Directory
    }

    @Serializable
    @SerialName("list_directories")
    public data class ListDirectories(
        public val path: String? = null,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Directory
    }

    @Serializable
    @SerialName("evaluate_context_paths")
    public data class EvaluateContextPaths(
        public val workingDirectory: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.ContextDiscovery
    }

    /**
     * Scans project and host-user context files under [workingDirectory], returning full bodies
     * only for files whose fingerprint differs from [knownFingerprints].
     */
    @Serializable
    @SerialName("scan_environment_context")
    public data class ScanEnvironmentContext(
        public val workingDirectory: String,
        public val knownFingerprints: Map<String, String> = emptyMap(),
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.ContextDiscovery
    }

    @Serializable
    @SerialName("list_local_mcp_servers")
    public data object ListLocalMcpServers : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.LocalMcp
    }

    @Serializable
    @SerialName("list_local_mcp_tools")
    public data class ListLocalMcpTools(
        public val serverName: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.LocalMcp
    }

    @Serializable
    @SerialName("call_local_mcp_tool")
    public data class CallLocalMcpTool(
        public val serverName: String,
        public val toolName: String,
        public val argumentsJson: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.LocalMcp
    }

    @Serializable
    @SerialName("reconnect_local_mcp_server")
    public data class ReconnectLocalMcpServer(
        public val serverName: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.LocalMcp
    }

    @Serializable
    @SerialName("invoke_environment_hook")
    public data class InvokeEnvironmentHook(
        public val hookName: String,
        public val command: String,
        public val workingDirectory: String,
        public val payloadJson: String,
    ) : EnvironmentOperation {
        override val requiredCapability: EnvironmentCapability
            get() = EnvironmentCapability.Hooks
    }
}

/**
 * Metadata and optional body of a context file discovered on a target environment.
 */
@Serializable
public data class DiscoveredContextFile(
    public val path: String,
    public val scope: String,
    public val kind: String,
    public val fingerprint: String,
    public val content: String? = null,
    public val unchanged: Boolean = false,
)

/**
 * Successful operation payload returned inside [EnvironmentCallOutcome.Succeeded].
 */
@Serializable
public sealed interface EnvironmentOperationResult {
    @Serializable
    @SerialName("shell_output")
    public data class ShellOutput(
        public val sessionId: Int?,
        public val registrationNonce: String?,
        public val output: String,
        public val exitCode: Int?,
        public val running: Boolean,
        public val totalBytes: ULong = 0uL,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("patch_applied")
    public data class PatchApplied(
        public val summary: String,
        public val affectedFiles: List<String>,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("media_read")
    public data class MediaRead(
        public val mimeType: String,
        public val dataBase64: String,
        public val byteSize: Long,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("directory_validation")
    public data class DirectoryValidation(
        public val valid: Boolean,
        public val canonicalPath: String?,
        public val error: String? = null,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("directory_listing")
    public data class DirectoryListing(
        public val path: String,
        public val parentPath: String?,
        public val entries: List<String>,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("context_paths_evaluated")
    public data class ContextPathsEvaluated(
        public val canonicalWorkingDirectory: String,
        public val instructionPaths: List<String>,
        public val skillPaths: List<String>,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("environment_context_scanned")
    public data class EnvironmentContextScanned(
        public val canonicalWorkingDirectory: String,
        public val files: List<DiscoveredContextFile>,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("local_mcp_servers")
    public data class LocalMcpServers(
        public val serversJson: String,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("local_mcp_tools")
    public data class LocalMcpTools(
        public val toolsJson: String,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("local_mcp_tool_result")
    public data class LocalMcpToolResult(
        public val contentJson: String,
        public val isError: Boolean = false,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("hook_invoked")
    public data class HookInvoked(
        public val exitCode: Int,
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

    @Serializable
    @SerialName("duplicate_rejected")
    public data class DuplicateRejected(
        public val message: String,
    ) : EnvironmentCallOutcome
}
