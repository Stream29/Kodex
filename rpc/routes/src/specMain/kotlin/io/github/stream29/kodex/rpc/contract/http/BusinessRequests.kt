package io.github.stream29.kodex.rpc.contract.http


import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CallerHint
import io.github.stream29.kodex.rpc.models.McpServerTarget
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** Path and query DTOs are never duplicated in a JSON body. */
public object BusinessParameters {
    @Serializable public data class Agent(public val agentId: AgentId)
    @Serializable public data class AgentOrSelf(public val agentId: AgentTargetToken)
    @Serializable public data class Root(public val rootAgentId: AgentId)
    @Serializable public data class Ask(public val agentId: AgentId, public val askId: AskId)
    @Serializable public data class Attempt(public val ref: AttemptRef)
    @Serializable public data class Terminal(public val ref: ScriptRunRef)
    @Serializable public data class TerminalFollow(public val ref: ScriptRunRef, public val offset: ULong = 0uL)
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
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class DeleteHook(
        public val hookId: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val kind: UserNotificationHookKind? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val name: String? = null,
    ) {
        init {
            val byId = hookId != null
            val byName = kind != null || name != null
            require(byId xor byName) { "DeleteHook requires either hookId or both kind and name." }
            if (hookId != null) {
                require(hookId.isNotBlank()) { "DeleteHook.hookId must not be blank." }
            } else {
                require(kind != null && !name.isNullOrBlank()) {
                    "DeleteHook by name requires both kind and non-blank name."
                }
            }
        }
    }
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class RevokeEnvironment(
        public val environmentId: EnvironmentId? = null,
        public val scope: ResourceScope? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val environmentName: String? = null,
    ) {
        init {
            require((environmentId != null) xor (environmentName != null)) {
                "RevokeEnvironment requires exactly one of environmentId or environmentName."
            }
            require(environmentName == null || environmentName.isNotBlank()) {
                "RevokeEnvironment.environmentName must not be blank."
            }
        }
    }
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class RenameEnvironment(
        public val environmentId: EnvironmentId? = null,
        public val displayName: String,
        public val scope: ResourceScope? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val environmentName: String? = null,
    ) {
        init {
            require((environmentId != null) xor (environmentName != null)) {
                "RenameEnvironment requires exactly one of environmentId or environmentName."
            }
            require(environmentName == null || environmentName.isNotBlank()) {
                "RenameEnvironment.environmentName must not be blank."
            }
        }
    }
    @Serializable public data class DeleteSchedule(public val scheduleId: Long)
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class UpdateSchedule(
        public val scheduleId: Long,
        public val trigger: ScheduleTriggerSpec? = null,
        public val description: String? = null,
        public val message: String? = null,
        public val enabled: Boolean? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val messageFile: RemoteFileRef? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val callerHint: CallerHint? = null,
    ) {
        init {
            require(message == null || messageFile == null) {
                "UpdateSchedule cannot specify both message and messageFile."
            }
        }
    }
    @Serializable public data class HistoryBoundary(public val untilExclusive: Long, public val expectedRevertClock: Long)
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class SubmitAnswer(
        public val expectedRevertClock: RevertClock? = null,
        public val response: RequestUserInputResponse? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val useCurrentRevertClock: Boolean = false,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val responseFile: RemoteFileRef? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val callerHint: CallerHint? = null,
    ) {
        init {
            require(useCurrentRevertClock xor (expectedRevertClock != null)) {
                "SubmitAnswer requires either expectedRevertClock or explicit useCurrentRevertClock = true."
            }
            require((response != null) xor (responseFile != null)) {
                "SubmitAnswer requires exactly one of response or responseFile."
            }
        }
    }
    @Serializable public data class EnvironmentTerminalList(
        public val environmentName: String? = null,
        public val agentId: AgentId? = null,
    )
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class UpsertAcpClientConfig(
        public val id: String? = null,
        public val name: String,
        public val environmentId: String? = null,
        public val command: String,
        public val args: List<String> = emptyList(),
        public val defaults: Map<String, String> = emptyMap(),
        public val scope: ResourceScope? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val environmentName: String? = null,
    ) {
        init {
            require((environmentId != null) xor (environmentName != null)) {
                "UpsertAcpClientConfig requires exactly one of environmentId or environmentName."
            }
            require(environmentId == null || environmentId.isNotBlank()) {
                "UpsertAcpClientConfig.environmentId must not be blank."
            }
            require(environmentName == null || environmentName.isNotBlank()) {
                "UpsertAcpClientConfig.environmentName must not be blank."
            }
        }
    }
    @Serializable public data class DeleteAcpClientConfig(public val id: String, public val scope: ResourceScope? = null)
    @Serializable public data class ProbeAcpClientConfig(
        public val id: String,
        public val cwd: String? = null,
        public val scope: ResourceScope? = null,
    )
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class RenameAgent(
        public val name: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val requireRoot: Boolean = false,
    )
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable public data class TransferResourceScope(
        public val resource: ResourceRef? = null,
        public val targetScope: ResourceScope,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val environmentName: String? = null,
    ) {
        init {
            require((resource != null) xor (environmentName != null)) {
                "TransferResourceScope requires exactly one of resource or environmentName."
            }
            require(environmentName == null || environmentName.isNotBlank()) {
                "TransferResourceScope.environmentName must not be blank."
            }
        }
    }
}

public const val BusinessFrontendErrorMaxTextBytes: Int = 8192
