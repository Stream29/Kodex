package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Path and query DTOs are never duplicated in a JSON body. */
public object BusinessParameters {
    @Serializable public data class Agent(public val agentId: AgentId)
    @Serializable public data class Root(public val rootAgentId: AgentId)
    @Serializable public data class Ask(public val agentId: AgentId, public val askId: AskId)
    @Serializable public data class Attempt(public val ref: AttemptRef)
    @Serializable public data class Terminal(public val ref: EnvironmentTerminalRef)
    @Serializable public data class TerminalFollow(public val ref: EnvironmentTerminalRef, public val offset: ULong = 0uL)
    @Serializable public data class SubscriptionStream(public val ref: SubscriptionStreamRef)
    @Serializable public data class Catalog(public val includeArchived: Boolean)
    @Serializable public data class Provider(public val providerId: String)
    @Serializable public data class AcpClient(public val clientId: String)
    @Serializable public data class Environment(public val environmentId: EnvironmentId)
    @Serializable public data class Output(
        public val agentId: AgentId, public val nonce: Long, public val textKey: TextKey, public val offset: UInt,
    )
    @Serializable public data class ControlResult(public val agentId: AgentId, public val commandId: String)
}

/** Only HTTP request envelopes; existing reusable request and result values retain their identities. */
public object BusinessRequests {
    @Serializable public data class AccessId(public val id: String)
    @Serializable public data class CompareAndSet<T>(public val expect: T, public val update: T)
    @Serializable public data class ConsumeReset(public val creditId: String)
    @Serializable public data class StartOAuth(public val target: OAuthTarget)
    @Serializable public data class FrontendError(public val message: String?)
    @Serializable public data class ProviderId(public val providerId: String)
    @Serializable public data class RefreshAcpClientUsage(public val maxAgeSeconds: Long? = null)
    @Serializable public data class McpServer(public val serverName: String)
    @Serializable public data class McpEnabled(public val serverName: String, public val enabled: Boolean)
    @Serializable public data class RevokeEnvironment(public val environmentId: EnvironmentId)
    @Serializable public data class RenameEnvironment(public val environmentId: EnvironmentId, public val displayName: String)
    @Serializable public data class SessionGroup(public val cwd: String?, public val environmentId: String = "")
    @Serializable public data class SessionGroupQuery(
        public val cwd: String?,
        public val includeArchived: Boolean,
        public val limit: Int? = null,
        public val environmentId: String = "",
    )
    @Serializable public data class QuerySql(public val sql: String)
    @Serializable public data class CreateSchedule(public val trigger: ScheduleTriggerSpec, public val description: String)
    @Serializable public data class DeleteSchedule(public val scheduleId: Long)
    @Serializable public data class UpdateSchedule(
        public val scheduleId: Long,
        public val trigger: ScheduleTriggerSpec? = null,
        public val description: String? = null,
    )
    @Serializable public data class CallMcp(
        public val serverName: String, public val toolName: String, public val arguments: JsonObject = JsonObject(emptyMap()),
    )
    @Serializable public data class HistoryBoundary(public val untilExclusive: Int, public val expectedCacheNonce: Long)
    @Serializable public data class CompleteAgent(
        public val outcome: AgentCompletionOutcome,
        public val reason: String? = null,
        public val expectedInvocationId: String? = null,
    ) {
        public constructor(expectedInvocationId: String? = null) :
            this(AgentCompletionOutcome.Success, expectedInvocationId = expectedInvocationId)
    }
    @Serializable public data class HistoryCount(
        public val cacheNonce: Long,
        public val fromInclusive: Int,
        public val toInclusive: Int,
        public val types: Set<AgentCommitType> = AgentCommitType.All,
    )
    @Serializable public data class HistoryPage(
        public val cacheNonce: Long,
        public val fromInclusive: Int,
        public val toInclusive: Int,
        public val types: Set<AgentCommitType> = AgentCommitType.All,
        public val limit: Int = Int.MAX_VALUE,
    )
    @Serializable public data class WorkIntervals(
        public val cacheNonce: Long,
        public val ranges: List<WorkIntervalRange>,
    )
    @Serializable public data class Submit(
        public val content: List<ContentItem>, public val expectedInvocationId: String? = null,
    )
    @Serializable public data class SubmitAnswer(
        public val expectedEpoch: RevertClock,
        public val response: RequestUserInputResponse,
    )
    @Serializable public data class CreateAsk(
        public val arguments: RequestUserInputArgs,
        public val deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    )
    @Serializable public data class WebSearch(public val commands: SearchCommands)
    @Serializable public data class GlobalWebSearch(public val commands: SearchCommands)
    @Serializable public data class GenerateImage(public val arguments: ImageGenToolArguments)
    @Serializable public data class EnvironmentTerminalList(
        public val environmentName: String? = null,
        public val agentId: AgentId? = null,
    )
    @Serializable public data class EnvironmentTerminalRead(
        public val offset: ULong = 0uL,
        public val limit: UInt = UInt.MAX_VALUE,
    )
    @Serializable public data class UpsertAcpClientConfig(
        public val id: String? = null,
        public val name: String,
        public val environmentId: String,
        public val command: String,
        public val args: List<String> = emptyList(),
        public val defaults: Map<String, String> = emptyMap(),
    )
    @Serializable public data class DeleteAcpClientConfig(public val id: String)
    @Serializable public data class ProbeAcpClientConfig(
        public val id: String,
        public val cwd: String? = null,
    )
    @Serializable public data class RenameSession(
        public val name: String,
    )
    @Serializable public data class SessionName(public val name: String?)
    @Serializable public data class ControlSubmission(
        public val command: TurnControl,
        /** Optional live invocation fence for child-originated Steer submissions. */
        public val expectedInvocationId: String? = null,
    )
}

public const val BusinessFrontendErrorMaxTextBytes: Int = 8192
public const val BusinessMcpMaxEncodedImageBlockBytes: Int = 10 * 1024 * 1024
