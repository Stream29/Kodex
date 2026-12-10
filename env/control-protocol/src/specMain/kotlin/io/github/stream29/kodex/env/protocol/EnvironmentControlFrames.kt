package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.openai.CallToolResult
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Advertises that a daemon can decode an explicit ACP bridge command and arguments. */
public const val EnvironmentAcpClientProfilesHeader: String = "Kodex-Acp-Client-Profiles"
/** Advertises that a daemon can decode the optional ACP bridge environment field. */
public const val EnvironmentAcpBridgeEnvironmentHeader: String = "Kodex-Acp-Bridge-Environment"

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
     * Asynchronous incremental stdout/stderr chunk emitted for a watched background terminal session.
     */
    @Serializable
    @SerialName("terminal_output_push")
    public data class TerminalOutputPush(
        public val generation: ConnectionGeneration,
        public val sessionId: Int,
        public val registrationNonce: String,
        public val offset: ULong,
        public val dataBase64: String,
        public val omittedByteCount: ULong = 0uL,
    ) : EnvironmentControlFrame

    /**
     * Asynchronous push notification emitted when a background terminal session exits on the Agent.
     */
    @Serializable
    @SerialName("terminal_exited_push")
    public data class TerminalExitedPush(
        public val generation: ConnectionGeneration,
        public val agentId: AgentId? = null,
        public val sessionId: Int,
        public val registrationNonce: String,
        public val commandName: String,
        public val tailOutput: String,
        public val exitCode: Int,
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

    /** Opens a transparent ACP stdio bridge using the specified executable and literal arguments. */
    @Serializable
    @SerialName("acp_bridge_open")
    @OptIn(ExperimentalSerializationApi::class)
    public data class AcpBridgeOpen(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
        public val command: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val args: List<String> = emptyList(),
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val environment: Map<String, String> = emptyMap(),
    ) : EnvironmentControlFrame {
        init {
            require(command.isNotBlank()) { "ACP bridge command must not be blank." }
        }

        override fun toString(): String =
            "AcpBridgeOpen(generation=$generation, bridgeId=$bridgeId, command=${redactMcpDiagnostic(command)}, environmentKeys=${environment.keys})"
    }

    /** Backend request asking the Environment Agent to close an open ACP stdio bridge. */
    @Serializable
    @SerialName("acp_bridge_close")
    public data class AcpBridgeClose(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
    ) : EnvironmentControlFrame

    /** Bidirectional chunked raw byte stream frame for ACP stdio NDJSON-RPC (reassembled by `\n`). */
    @Serializable
    @SerialName("acp_stream_chunk")
    public data class AcpStreamChunk(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
        public val dataBase64: String,
    ) : EnvironmentControlFrame

    /** Asynchronous bridge lifecycle notification pushed by the Environment Agent. */
    @Serializable
    @SerialName("acp_bridge_state_push")
    public data class AcpBridgeStatePush(
        public val generation: ConnectionGeneration,
        public val bridgeId: String,
        public val state: AcpBridgeState,
    ) : EnvironmentControlFrame
}

/** Lifecycle state reported by an Environment Agent for one hosted ACP stdio bridge. */
@Serializable
public sealed interface AcpBridgeState {
    @Serializable
    @SerialName("ready")
    public data object Ready : AcpBridgeState

    @Serializable
    @SerialName("exited")
    public data class Exited(
        public val exitCode: Int? = null,
        public val message: String? = null,
    ) : AcpBridgeState
}

/**
 * Environment-scoped operation executed on a target Environment Agent.
 */
@Serializable
public sealed interface EnvironmentOperation {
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
    ) : EnvironmentOperation

    @Serializable
    @SerialName("write_stdin")
    public data class WriteStdin(
        public val sessionId: Int,
        public val registrationNonce: String,
        public val chars: String = "",
        public val yieldTimeMillis: Long = 250L,
        public val maxOutputTokens: Int? = null,
        public val closeInput: Boolean = false,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("close_shell_session")
    public data class CloseShellSession(
        public val sessionId: Int,
        public val registrationNonce: String,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("apply_patch")
    public data class ApplyPatch(
        public val workingDirectory: String,
        public val patch: String,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("read_media")
    public data class ReadMedia(
        public val workingDirectory: String,
        public val path: String,
        public val maxBytes: Long,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("validate_directory")
    public data class ValidateDirectory(
        public val path: String,
    ) : EnvironmentOperation

    @Serializable
    @SerialName("list_directories")
    public data class ListDirectories(
        public val path: String? = null,
    ) : EnvironmentOperation

    /**
     * Scans project and host-user context files under [workingDirectory] using [sources].
     */
    @Serializable
    @SerialName("scan_environment_context")
    public data class ScanEnvironmentContext(
        public val workingDirectory: String,
        public val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
    ) : EnvironmentOperation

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
        public val originalTokenCount: Long? = null,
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
        public val nearestExistingAncestor: String? = null,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("directory_listing")
    public data class DirectoryListing(
        public val path: String,
        public val parentPath: String?,
        public val entries: List<String>,
    ) : EnvironmentOperationResult

    @Serializable
    @SerialName("environment_context_scanned")
    public data class EnvironmentContextScanned(
        public val canonicalWorkingDirectory: String,
        public val files: List<DiscoveredContextFile>,
    ) : EnvironmentOperationResult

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
