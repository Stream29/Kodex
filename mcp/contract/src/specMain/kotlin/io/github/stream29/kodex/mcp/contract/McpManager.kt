package io.github.stream29.kodex.mcp.contract

import io.github.stream29.kodex.identity.ResourceOwner
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Transport kind safe to render without exposing a configured endpoint. */
@Serializable
public enum class McpTransportKind {
    StreamableHttp,
    Stdio,
}

/** Persisted and transient authentication state safe for presentation. */
@Serializable
public sealed interface McpAuthenticationState {
    @Serializable
    public data object NotConfigured : McpAuthenticationState
    @Serializable
    public data object LoginRequired : McpAuthenticationState
    @Serializable
    public data object ReauthorizationRequired : McpAuthenticationState
    @Serializable
    public data object Authorizing : McpAuthenticationState
    @Serializable
    public data object Authorized : McpAuthenticationState
    @Serializable
    public data object Refreshing : McpAuthenticationState

    @Serializable
    public data class Failed(
        public val message: String,
    ) : McpAuthenticationState {
        init {
            require(message.isNotBlank()) { "An MCP authentication failure must not be blank." }
        }
    }
}

/** Complete sanitized state for one Kodex-owned MCP server. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class McpManagedServerState(
    public val serverName: String,
    public val transport: McpTransportKind,
    public val enabled: Boolean,
    public val authentication: McpAuthenticationState,
    public val connection: McpClientState?,
    public val toolCount: Int,
    public val headerNames: List<String> = emptyList(),
    public val oauth: McpOAuthSummary? = null,
    public val streamableHttpUrl: String? = null,
    public val description: String = "",
    public val stdioEnvironmentId: String? = null,
    public val stdioCommand: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val serverId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val owner: ResourceOwner? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val readOnly: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val editGeneration: Long? = null,
) {
    init {
        require(serverName.isNotBlank()) { "An MCP server name must not be blank." }
        require(toolCount >= 0) { "An MCP tool count must not be negative." }
        require((transport == McpTransportKind.Stdio) == (stdioEnvironmentId != null)) {
            "Exactly the stdio transport must have an MCP environment id."
        }
        require(headerNames == headerNames.distinct().sorted()) {
            "MCP header names must be unique and sorted."
        }
    }

    override fun toString(): String = redactMcpDiagnostic(
        "McpManagedServerState(serverName=$serverName, transport=$transport, enabled=$enabled, " +
            "authentication=$authentication, connection=$connection, toolCount=$toolCount, headerNames=$headerNames, " +
            "oauth=$oauth, streamableHttpUrl=$streamableHttpUrl, description=$description, " +
            "stdioEnvironmentId=$stdioEnvironmentId, stdioCommand=$stdioCommand)",
        stdioCommand?.let(::mcpCommandDiagnosticSecrets).orEmpty(),
    )
}

/** Credential-free OAuth identity used by Settings editors and status rows. */
@Serializable
public data class McpOAuthSummary(
    public val clientId: String?,
    public val hasClientSecret: Boolean,
    public val redirectUri: String,
    public val authorizationEndpoint: String?,
    public val tokenEndpoint: String?,
    public val resource: String?,
    public val scopes: List<String>,
)

/** Secret input used only by a manager command and never published in state. */
@Serializable
public sealed interface McpSecretDraft {
    /** Retains the existing value while editing. Invalid for a new key. */
    @Serializable @SerialName("keep")
    public data object Keep : McpSecretDraft

    /** Replaces the value with the supplied secret. */
    @Serializable @SerialName("replace")
    public data class Replace(
        public val value: String,
    ) : McpSecretDraft {
        override fun toString(): String = "Replace(<redacted>)"
    }
}

/** Editable Streamable HTTP server input. */
@Serializable
public data class McpStreamableHttpDraft(
    public val url: String,
    public val headers: Map<String, McpSecretDraft> = emptyMap(),
    public val oauth: McpOAuthDraft? = null,
)

/** Editable stdio server input. */
@Serializable
public data class McpStdioDraft(
    public val command: String,
    public val environmentId: String,
) {
    init {
        validateStdioShellCommand(command)
    }

    override fun toString(): String = "McpStdioDraft(command=${redactMcpDiagnostic(command)}, environmentId=$environmentId)"
}

/** OAuth client input; [clientSecret] follows preserve-or-replace edit semantics. */
@Serializable
public data class McpOAuthDraft(
    public val clientId: String? = null,
    public val clientSecret: McpSecretDraft? = null,
    public val redirectUri: String,
    public val authorizationEndpoint: String? = null,
    public val tokenEndpoint: String? = null,
    public val resource: String? = null,
    public val scopes: List<String> = emptyList(),
)

/** Validated manager input for adding or editing one uniquely named server. */
@Serializable
public sealed interface McpServerDraft {
    public val serverName: String
    public val enabled: Boolean
    public val description: String

    @Serializable @SerialName("streamable_http")
    public data class StreamableHttp(
        override val serverName: String,
        override val enabled: Boolean = true,
        public val configuration: McpStreamableHttpDraft,
        override val description: String = "",
    ) : McpServerDraft

    @Serializable @SerialName("stdio")
    public data class Stdio(
        override val serverName: String,
        override val enabled: Boolean = true,
        public val configuration: McpStdioDraft,
        override val description: String = "",
    ) : McpServerDraft
}
