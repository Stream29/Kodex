package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Target operation for OpenAI OAuth login: either create a new credential or re-login an existing one. */
@Serializable
public sealed interface OpenAiOAuthTarget {
    @Serializable
    @SerialName("create_new")
    public data class CreateNew(public val label: String? = null) : OpenAiOAuthTarget {
        init {
            require(label == null || label.isNotBlank()) { "An OpenAI credential label must be null or non-blank." }
        }
    }

    @Serializable
    @SerialName("relogin")
    public data class Relogin(public val credentialId: String) : OpenAiOAuthTarget {
        init {
            require(credentialId.isNotBlank()) { "An OpenAI credential id must not be blank." }
        }
    }
}

/** Credential destination bound by the backend when preparing a login, not on each callback. */
@Serializable
public sealed interface OAuthTarget {
    @Serializable
    @SerialName("openai")
    public data class OpenAi(
        public val target: OpenAiOAuthTarget = OpenAiOAuthTarget.CreateNew(),
    ) : OAuthTarget

    @Serializable
    @SerialName("mcp")
    public data class Mcp(public val serverName: String) : OAuthTarget {
        init {
            require(serverName.isNotBlank()) { "An MCP OAuth target must have a server name." }
        }
    }
}

/** Authoritative MCP OAuth browser callback URI currently served by this backend. */
@Serializable
public data class McpOAuthRedirectUri(
    @SerialName("redirect_uri") public val redirectUri: String,
) {
    init {
        require(redirectUri.isNotBlank()) { "An MCP OAuth redirect URI must not be blank." }
    }
}
