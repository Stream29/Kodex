package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Closed coproduct addressing the four resource types whose ownership can transfer between user and tenant. */
@Serializable
public sealed interface ResourceRef {
    /** Subset addressing resources selected in UI by stable identity; excludes name-based [McpServer]. */
    @Serializable
    public sealed interface Selected : ResourceRef

    @Serializable @SerialName("provider")
    public data class Provider(public val providerId: String) : Selected

    @Serializable @SerialName("environment")
    public data class Environment(public val environmentId: EnvironmentId) : Selected

    @Serializable @SerialName("mcp_server")
    public data class McpServer(public val serverName: String) : ResourceRef

    @Serializable @SerialName("mcp_server_by_id")
    public data class McpServerById(public val serverId: String) : Selected

    @Serializable @SerialName("acp_client")
    public data class AcpClient(public val clientId: String) : Selected
}
