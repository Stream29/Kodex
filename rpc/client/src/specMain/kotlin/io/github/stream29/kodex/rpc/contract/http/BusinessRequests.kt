package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject

/** Path and query DTOs are never duplicated in a JSON body. */
public object BusinessParameters {
    @Serializable public data class Agent(public val agentId: AgentId)
    @Serializable public data class Root(public val rootAgentId: AgentId)
    @Serializable public data class Ask(public val agentId: AgentId, public val askId: AskId)
    @Serializable public data class Attempt(public val ref: AttemptRef)
    @Serializable public data class Terminal(public val ref: EnvironmentTerminalRef)
    @Serializable public data class TerminalFollow(public val ref: EnvironmentTerminalRef, public val offset: ULong = 0uL)
    @Serializable public data class Catalog(public val includeArchived: Boolean)
    @Serializable public data class Output(
        public val agentId: AgentId, public val nonce: Long, public val textKey: TextKey, public val offset: UInt,
    )
    @Serializable public data class AcpSession(public val acpSessionId: AcpSessionId)
    @Serializable public data class AcpSubmitCommand(public val acpSessionId: AcpSessionId, public val commandId: String)
    @Serializable public data class AcpAsk(public val acpSessionId: AcpSessionId, public val askId: Int)
    @Serializable public data class AcpText(public val textKey: String)
    @Serializable public data class AcpSessionStream(
        public val acpSessionId: AcpSessionId,
        public val afterSeq: Int = -1,
    )
}

/** Only HTTP request envelopes; existing reusable request and result values retain their identities. */
public object BusinessRequests {
    @Serializable public data class AccessId(public val id: String)
    @Serializable public data class CompareAndSet<T>(public val expect: T, public val update: T)
    @Serializable public data class ConsumeReset(public val creditId: String)
    @Serializable public data class StartOAuth(public val target: OAuthTarget)
    @Serializable public data class FrontendError(public val message: String?)
    @Serializable public data class RemoveAuthentication(public val credentialId: String)
    @Serializable public data class RenameOpenAiCredential(public val id: String, public val label: String)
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
    @Serializable public data class CreateSession(public val cwd: String, public val environmentId: String)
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
    @Serializable public data class CompleteAgent(public val expectedInvocationId: String? = null)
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
    @Serializable public data class Submit(
        public val content: List<ContentItem>, public val expectedInvocationId: String? = null,
    )
    @Serializable public data class SubmitAnswer(public val response: RequestUserInputResponse)
    @Serializable public data class CreateAsk(public val arguments: RequestUserInputArgs)
    @Serializable public data class WebSearch(public val commands: SearchCommands)
    @Serializable public data class GlobalWebSearch(public val commands: SearchCommands, public val model: String? = null)
    @Serializable public data class GenerateImage(public val arguments: ImageGenToolArguments)
    @Serializable public data class EnvironmentTerminalList(
        public val environmentName: String? = null,
        public val agentId: AgentId? = null,
    )
    @Serializable public data class EnvironmentTerminalRead(
        public val offset: ULong = 0uL,
        public val limit: UInt = UInt.MAX_VALUE,
    )
    @Serializable public data class UpsertAcpConfig(
        public val provider: AcpProvider = AcpProvider.Agy,
        public val defaults: Map<String, String> = emptyMap(),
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
    @Serializable public data class ListAcpSessions(
        public val environmentName: String? = null,
        public val includeArchived: Boolean = false,
    )
    @Serializable public data class SpawnAcpSession(
        public val environmentName: String? = null,
        public val provider: AcpProvider = AcpProvider.Agy,
        public val cwd: String,
        public val configOverrides: Map<String, String> = emptyMap(),
        public val initialParts: List<AcpPromptPart>? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val clientConfigId: String? = null,
    )
    @Serializable public data class ReadAcpEvents(
        public val afterSeq: Int? = null,
        public val beforeSeq: Int? = null,
        public val limit: Int = 100,
        public val view: AcpReadView = AcpReadView.Full,
    )
    @Serializable public data class CountAcpCommits(
        public val fromInclusive: Int,
        public val toInclusive: Int,
        public val types: Set<AcpCommitType>,
    )
    @Serializable public data class QueryAcpCommits(
        public val fromInclusive: Int,
        public val toInclusive: Int,
        public val types: Set<AcpCommitType>,
        public val direction: AcpCommitDirection,
        public val limit: Int,
    )
    @Serializable public data class CreateAcpAsk(
        public val arguments: AcpAskUserArgs,
        public val waitForAnswer: Boolean = false,
    )
    @Serializable public data class SubmitAcpAnswer(public val answers: AcpAskUserAnswer)
    @Serializable public data class SubmitAcpPrompt(
        public val parts: List<AcpPromptPart>,
    )
    @Serializable public data class SubmitAcpCommand(
        public val parts: List<AcpPromptPart>,
        public val commandId: String,
    )
    @Serializable public data class SetAcpConfigOption(
        public val configId: String,
        public val value: String,
    )
    @Serializable public data class RenameAcpSession(
        public val title: String,
    )
    @Serializable public data class ArchiveAcpSession(
        public val archived: Boolean,
    )
}

public const val BusinessFrontendErrorMaxTextBytes: Int = 8192
public const val BusinessMcpMaxEncodedImageBlockBytes: Int = 10 * 1024 * 1024
