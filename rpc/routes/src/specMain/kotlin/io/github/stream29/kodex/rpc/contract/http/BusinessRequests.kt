package io.github.stream29.kodex.rpc.contract.http


import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.McpServerTarget
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Closed coproduct addressing the four resource types whose ownership can transfer between user and tenant. */
@Serializable
public sealed interface ResourceRef {
    @Serializable @SerialName("provider")
    public data class Provider(public val providerId: String) : ResourceRef

    @Serializable @SerialName("environment")
    public data class Environment(public val environmentId: EnvironmentId) : ResourceRef

    @Serializable @SerialName("mcp_server")
    public data class McpServer(public val serverName: String) : ResourceRef

    @Serializable @SerialName("acp_client")
    public data class AcpClient(public val clientId: String) : ResourceRef
}

/** Path and query DTOs are never duplicated in a JSON body. */
public object BusinessParameters {
    @Serializable public data class Agent(public val agentId: AgentId)
    @Serializable public data class Root(public val rootAgentId: AgentId)
    @Serializable public data class Ask(public val agentId: AgentId, public val askId: AskId)
    @Serializable public data class Attempt(public val ref: AttemptRef)
    @Serializable public data class Terminal(public val ref: EnvironmentTerminalRef)
    @Serializable public data class TerminalFollow(public val ref: EnvironmentTerminalRef, public val offset: ULong = 0uL)
    @Serializable public data class Provider(public val providerId: String)
    @Serializable public data class AcpClient(public val clientId: String)
    @Serializable public data class Environment(public val environmentId: EnvironmentId)
}

/** Only HTTP request envelopes; existing reusable request and result values retain their identities. */
public object BusinessRequests {
    @Serializable public data class AccessId(public val id: String)
    @Serializable public data class WriteScope(public val scope: ResourceScope? = null)
    @Serializable public data class ConsumeReset(public val creditId: String, public val scope: ResourceScope? = null)
    @Serializable public data class StartOAuth(public val target: OAuthTarget, public val scope: ResourceScope? = null)
    @Serializable public data class FrontendError(public val message: String?)
    @Serializable public data class ProviderId(public val providerId: String, public val scope: ResourceScope? = null)
    @Serializable public data class RefreshAcpClientUsage(public val maxAgeSeconds: Long? = null, public val scope: ResourceScope? = null)
    @Serializable public data class McpServer(public val serverName: String, public val scope: ResourceScope? = null)
    @Serializable public data class McpServerCommand(public val target: McpServerTarget, public val scope: ResourceScope? = null)
    @Serializable public data class SetMcpServerEnabled(
        public val target: McpServerTarget, public val enabled: Boolean, public val scope: ResourceScope? = null,
    )
    @Serializable public data class ListHooks(public val kind: UserNotificationHookKind)
    @Serializable public data class DeleteHook(public val hookId: String)
    @Serializable public data class RevokeEnvironment(public val environmentId: EnvironmentId, public val scope: ResourceScope? = null)
    @Serializable public data class RenameEnvironment(
        public val environmentId: EnvironmentId, public val displayName: String, public val scope: ResourceScope? = null,
    )
    @Serializable public data class DeleteSchedule(public val scheduleId: Long)
    @Serializable public data class UpdateSchedule(
        public val scheduleId: Long,
        public val trigger: ScheduleTriggerSpec? = null,
        public val description: String? = null,
        public val message: String? = null,
        public val enabled: Boolean? = null,
    )
    @Serializable public data class HistoryBoundary(public val untilExclusive: Long, public val expectedCacheNonce: Long)
    @Serializable public data class SubmitAnswer(
        public val expectedEpoch: RevertClock,
        public val response: RequestUserInputResponse,
    )
    @Serializable public data class EnvironmentTerminalList(
        public val environmentName: String? = null,
        public val agentId: AgentId? = null,
    )
    @Serializable public data class UpsertAcpClientConfig(
        public val id: String? = null,
        public val name: String,
        public val environmentId: String,
        public val command: String,
        public val args: List<String> = emptyList(),
        public val defaults: Map<String, String> = emptyMap(),
        public val scope: ResourceScope? = null,
    )
    @Serializable public data class DeleteAcpClientConfig(public val id: String, public val scope: ResourceScope? = null)
    @Serializable public data class ProbeAcpClientConfig(
        public val id: String,
        public val cwd: String? = null,
        public val scope: ResourceScope? = null,
    )
    @Serializable public data class RenameAgent(
        public val name: String,
    )
    @Serializable public data class TransferResourceScope(
        public val resource: ResourceRef,
        public val targetScope: ResourceScope,
    )
}

public const val BusinessFrontendErrorMaxTextBytes: Int = 8192
