package io.github.stream29.kodex.mcp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** Settings required to maintain the application-wide MCP server set. */
public interface McpSettings {
    public val mcpServers: Map<String, McpServerConfiguration>
}

/**
 * A persisted MCP secret whose diagnostic rendering never reveals its value.
 *
 * The inline serializer keeps the existing YAML/TOML-like string shape while
 * the dedicated type prevents data-class, collection, and exception rendering
 * from accidentally printing credentials.
 */
@JvmInline
@Serializable
public value class McpSecret(
    public val value: String,
) {
    override fun toString(): String = RedactedMcpSecret
}

/** OAuth client identity and browser callback configuration. */
@Serializable
public data class McpOAuthClient(
    @SerialName("client_id")
    public val clientId: String? = null,
    @SerialName("client_secret")
    public val clientSecret: McpSecret? = null,
    @SerialName("redirect_uri")
    public val redirectUri: String = DefaultMcpOAuthRedirectUri,
    @SerialName("authorization_endpoint")
    public val authorizationEndpoint: String? = null,
    @SerialName("token_endpoint")
    public val tokenEndpoint: String? = null,
) {
    init {
        require(clientId == null || clientId.isNotBlank()) {
            "An MCP OAuth client id must be absent or non-blank."
        }
        require(clientId != null || clientSecret == null) {
            "An MCP OAuth client secret requires a client id."
        }
        require(redirectUri.isNotBlank()) { "An MCP OAuth redirect URI must not be blank." }
    }
}

/** Persisted OAuth state for one Streamable HTTP server. */
@Serializable
public sealed interface McpOAuthConfiguration {
    public val client: McpOAuthClient
    public val resource: String?
    public val scopes: List<String>

    /** Client metadata is configured, but browser authorization has not completed. */
    @Serializable
    @SerialName("uninitialized")
    public data class Uninitialized(
        override val client: McpOAuthClient,
        override val resource: String? = null,
        override val scopes: List<String> = emptyList(),
    ) : McpOAuthConfiguration

    /** Browser authorization completed and its latest token set is persisted. */
    @Serializable
    @SerialName("initialized")
    public data class Initialized(
        override val client: McpOAuthClient,
        override val resource: String? = null,
        override val scopes: List<String> = emptyList(),
        @SerialName("resolved_authorization_endpoint")
        public val resolvedAuthorizationEndpoint: String,
        @SerialName("resolved_token_endpoint")
        public val resolvedTokenEndpoint: String,
        @SerialName("token_endpoint_auth_method")
        public val tokenEndpointAuthMethod: McpOAuthTokenEndpointAuthMethod =
            McpOAuthTokenEndpointAuthMethod.ClientSecretPost,
        @SerialName("access_token")
        public val accessToken: McpSecret,
        @SerialName("refresh_token")
        public val refreshToken: McpSecret? = null,
        @SerialName("token_type")
        public val tokenType: String = "Bearer",
        @SerialName("expires_at_epoch_seconds")
        public val expiresAtEpochSeconds: Long? = null,
    ) : McpOAuthConfiguration {
        init {
            require(client.clientId != null) {
                "An initialized MCP OAuth configuration must have a client id."
            }
            require(resolvedAuthorizationEndpoint.isNotBlank()) {
                "An initialized MCP OAuth authorization endpoint must not be blank."
            }
            require(resolvedTokenEndpoint.isNotBlank()) {
                "An initialized MCP OAuth token endpoint must not be blank."
            }
            require(tokenType.isNotBlank()) { "An MCP OAuth token type must not be blank." }
        }
    }
}

/** OAuth token-endpoint client authentication selected during discovery. */
@Serializable
public enum class McpOAuthTokenEndpointAuthMethod {
    @SerialName("client_secret_basic")
    ClientSecretBasic,

    @SerialName("client_secret_post")
    ClientSecretPost,

    @SerialName("none")
    None,
}

/** Configuration for one application-wide MCP server. */
@Serializable
public sealed interface McpServerConfiguration {
    public val enabled: Boolean

    /** User-facing server summary, not a credential field. */
    public val description: String

    /** A server reached through MCP Streamable HTTP. */
    @Serializable
    @SerialName("streamable_http")
    public data class StreamableHttp(
        public val url: String,
        public val headers: Map<String, McpSecret> = emptyMap(),
        public val oauth: McpOAuthConfiguration? = null,
        override val enabled: Boolean = true,
        override val description: String = "",
    ) : McpServerConfiguration {
        init {
            require(url.isNotBlank()) { "An MCP Streamable HTTP URL must not be blank." }
        }
    }

    /** An MCP server launched by a shell in its configured environment. [command] may contain secrets. */
    @Serializable
    @SerialName("stdio")
    public data class Stdio(
        public val command: String,
        @SerialName("environment_id")
        public val environmentId: String,
        override val enabled: Boolean = true,
        override val description: String = "",
    ) : McpServerConfiguration {
        init {
            validateStdioShellCommand(command)
            require(environmentId.isNotBlank()) { "An MCP stdio environment id must not be blank." }
        }

        override fun toString(): String =
            "Stdio(command=${redactMcpDiagnostic(command)}, environmentId=$environmentId, enabled=$enabled, description=$description)"
    }
}

internal fun validateStdioShellCommand(command: String) {
    require(command.isNotBlank()) { "An MCP stdio command must not be blank." }
    require(command.none { it == '\r' || it == '\n' || it == '\u0000' }) {
        "An MCP stdio command must be a single line and contain no NUL characters."
    }
}

public const val DefaultMcpOAuthRedirectUri: String = "http://127.0.0.1:8765/callback"

/** OAuth identity bound to browser authorization and persisted MCP credentials. */
public data class McpOAuthLoginIdentity(
    public val client: McpOAuthClient,
    public val resource: String?,
    public val scopes: List<String>,
)

public fun McpOAuthConfiguration.loginIdentity(): McpOAuthLoginIdentity =
    McpOAuthLoginIdentity(
        client = client,
        resource = resource,
        scopes = scopes,
    )

/**
 * Returns MCP server names whose persisted OAuth identity in [before] was removed or changed
 * in [after] so any live interactive OAuth attempt for those names must be cancelled.
 */
public expect fun invalidatedMcpOAuthServerNames(
    before: Map<String, McpServerConfiguration>,
    after: Map<String, McpServerConfiguration>,
): Set<String>

private const val RedactedMcpSecret: String = "<redacted>"
