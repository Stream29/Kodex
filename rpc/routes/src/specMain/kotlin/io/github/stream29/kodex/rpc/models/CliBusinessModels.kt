package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AgentSqlInputBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.validateConfiguration
import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/**
 * Server-evaluated remote file reference allowed only on eligible request text/secret content slots.
 * Evaluated after target authorization via the backend VFS gateway; never added to domain models.
 */
@Serializable
public data class RemoteFileRef(
    public val path: String,
    public val environment: String? = null,
    public val callerCwd: String? = null,
) {
    init {
        require(path.isNotBlank() && '\u0000' !in path) {
            "Remote file path must not be blank or contain NUL."
        }
        require(environment == null || (environment.isNotBlank() && '\u0000' !in environment)) {
            "Remote file environment must be null or non-blank without NUL."
        }
        require(callerCwd == null || (callerCwd.isNotBlank() && '\u0000' !in callerCwd)) {
            "Remote file callerCwd must be null or non-blank without NUL."
        }
    }
}

/**
 * Optional caller-location hint for CLI business requests that support omitted target resolution.
 * AgentCli callers always ignore this hint in favor of the authenticated host; Operator callers
 * use it only for target location, and derivation/throw still verify the live invocation pair.
 */
@Serializable
public data class CallerHint(
    public val agentId: AgentId? = null,
    public val invocationId: String? = null,
) {
    init {
        require(invocationId == null || invocationId.isNotBlank()) {
            "CallerHint.invocationId must be null or non-blank."
        }
    }
}

/**
 * URL path segment accepting either a canonical non-negative numeric Agent ID or literal `"self"`.
 * Scoped strictly to routes that explicitly opt into `BusinessToken.AgentIdOrSelf`.
 */
@JvmInline
@Serializable
public value class AgentTargetToken(public val raw: String) {
    init {
        require(raw == SelfLiteral || BusinessDecimal.intOrNull(raw)?.let { it >= 0 } == true) {
            "Invalid agent target token: expected canonical non-negative integer or '$SelfLiteral'."
        }
    }

    public val isSelf: Boolean get() = raw == SelfLiteral

    public val agentIdOrNull: AgentId?
        get() = BusinessDecimal.intOrNull(raw)?.takeIf { it >= 0 }?.let(::AgentId)

    public companion object {
        public const val SelfLiteral: String = "self"
        public val Self: AgentTargetToken = AgentTargetToken(SelfLiteral)
        public fun of(agentId: AgentId): AgentTargetToken = AgentTargetToken(agentId.value.toString())
    }
}

/**
 * Opaque expected-subject projection (`encodeExpectedSubject(instance, user, tenant)`) returned
 * by `G150` (`currentSubject`) when a caller lacks a cached browser/session subject binding before
 * accessing settings routes. Never log, persist, or echo outside the in-memory client context.
 */
@Serializable
public data class CurrentSubjectReceipt(
    public val expectedSubject: String,
) {
    init {
        require(expectedSubject.isNotBlank()) { "Expected subject must not be blank." }
    }

    override fun toString(): String = "CurrentSubjectReceipt(<redacted>)"
}

/**
 * Explicit boundary vs whole-history fork selection for `G56` (`forkAgentHistory`) without fake
 * indices or a parallel fork route. Boundary bounds are validated by `SessionOperations` so
 * invalid boundaries keep returning `INVALID_HISTORY_BOUNDARY` (422) rather than `INVALID_REQUEST`.
 */
@Serializable
public sealed interface AgentForkSelection {
    @Serializable
    @SerialName("explicit")
    public data class Explicit(
        public val untilExclusive: Long,
        public val expectedRevertClock: Long,
    ) : AgentForkSelection

    @Serializable
    @SerialName("whole")
    public data object Whole : AgentForkSelection
}

/** Creation mode for orchestrated CLI spawn (`G151`). */
@Serializable
public enum class OrchestratedSpawnMode {
    @SerialName("root")
    Root,

    @SerialName("derive_if_invoked")
    DeriveIfInvoked,
}

/** Workspace input for orchestrated spawn (`G151`) or CLI runner reconfiguration. */
@Serializable
public sealed interface CliWorkspaceInput {
    @Serializable
    @SerialName("exact")
    public data class Exact(public val cwd: AgentCwd) : CliWorkspaceInput

    @Serializable
    @SerialName("raw")
    public data class Raw(public val raw: String) : CliWorkspaceInput {
        init {
            require(raw.isNotBlank() && '\u0000' !in raw) {
                "Raw workspace selector must not be blank or contain NUL."
            }
        }
    }
}

/**
 * Execution runner input preserving existing [LlmConfig] when complete and supporting server-side
 * protocol selection when only provider/model/effort/tier were supplied.
 */
@Serializable
public sealed interface CliRunnerInput {
    @Serializable
    @SerialName("resolved")
    public data class Resolved(public val config: LlmConfig) : CliRunnerInput

    @Serializable
    @SerialName("unresolved_provider")
    public data class UnresolvedProvider(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val effort: ReasoningEffort.Known? = null,
        public val tier: ServiceTier? = null,
    ) : CliRunnerInput {
        init {
            require(providerId.isNotBlank()) { "Provider ID must not be blank." }
        }
    }
}

/** Request payload for `G151` orchestrated root/subagent creation without modifying `G45`. */
@Serializable
public data class OrchestratedSpawnRequest(
    public val mode: OrchestratedSpawnMode,
    public val callerHint: CallerHint? = null,
    public val name: String? = null,
    public val cwd: CliWorkspaceInput? = null,
    public val runner: CliRunnerInput? = null,
    public val initialMessage: String? = null,
    public val initialMessageFile: RemoteFileRef? = null,
) {
    init {
        require(initialMessage == null || initialMessageFile == null) {
            "OrchestratedSpawnRequest cannot specify both initialMessage and initialMessageFile."
        }
        require(initialMessage == null || initialMessage.isNotEmpty()) {
            "OrchestratedSpawnRequest.initialMessage must not be empty."
        }
        require(name == null || name.isNotBlank()) {
            "OrchestratedSpawnRequest.name must be null or non-blank."
        }
    }
}

@Serializable
public enum class RootSpawnStage {
    @SerialName("spawn")
    Spawn,

    @SerialName("submit")
    Submit,
}

/** Outcome of orchestrated root creation, preserving partial first-submit receipts without retrying creation. */
@Serializable
public sealed interface RootSpawnOutcome {
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("created")
    public data class Created(
        public val rootAgentId: AgentId,
        public val invocationId: String,
        public val initialRevertClock: RevertClock,
        public val submitted: Boolean,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("completion_event_id")
        public val completionEventId: String? = null,
    ) : RootSpawnOutcome

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        public val reason: SessionSpawnRejection,
    ) : RootSpawnOutcome

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("partial")
    public data class Partial(
        public val rootAgentId: AgentId,
        public val initialRevertClock: RevertClock,
        public val stage: RootSpawnStage,
        public val effect: BusinessEffect,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("completion_event_id")
        public val completionEventId: String? = null,
    ) : RootSpawnOutcome
}

@Serializable
public sealed interface OrchestratedSpawnResult {
    @Serializable
    @SerialName("root")
    public data class Root(public val outcome: RootSpawnOutcome) : OrchestratedSpawnResult

    @Serializable
    @SerialName("subagent")
    public data class Subagent(public val result: SubagentSpawnResult) : OrchestratedSpawnResult
}

/** Request payload for `A74` (`commitProgress`). Agent callers may record progress only for themselves. */
@Serializable
public data class CommitProgressRequest(
    public val commandId: String,
    public val message: String,
    public val targetAgentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(commandId.isNotBlank()) { "CommitProgressRequest.commandId must not be blank." }
        require(message.isNotBlank() && '\u0000' !in message) {
            "CommitProgressRequest.message must not be blank or contain NUL."
        }
    }
}

/** Request payload for `A75` (`throwTurn`). Binds only to the caller's own active invocation lease. */
@Serializable
public data class ThrowTurnRequest(
    public val message: String? = null,
    public val messageFile: RemoteFileRef? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require((message != null) xor (messageFile != null)) {
            "ThrowTurnRequest requires exactly one of message or messageFile."
        }
        require(message == null || message.isNotBlank()) {
            "ThrowTurnRequest.message must not be blank."
        }
    }
}

@Serializable
public data class SessionSummaryListQuery(
    public val includeArchived: Boolean = false,
)

@Serializable
public data class SessionSummaryItem(
    public val rootAgentId: AgentId,
    public val name: String?,
    public val lifecycle: SessionLifecycle,
    public val hasError: Boolean,
    public val running: Boolean,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
) {
    init {
        require(name == null || name.isNotBlank()) {
            "SessionSummaryItem.name must be null or non-blank."
        }
    }
}

@Serializable
public data class AgentListQuery(
    public val parentAgentId: AgentId? = null,
    public val sessionTypes: Set<String>? = null,
    public val offset: Int = 0,
    public val limit: Int = 20,
) {
    init {
        require(offset >= 0) { "AgentListQuery.offset must be non-negative." }
        require(limit in 1..200) { "AgentListQuery.limit must be in 1..200." }
    }
}

@Serializable
public data class AgentListItem(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val sessionType: String,
    public val name: String?,
    public val state: AgentStateValue,
    public val running: Boolean,
    public val cwd: AgentCwd,
    public val environmentName: String? = null,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
)

@Serializable
public data class AgentListPage(
    public val items: List<AgentListItem>,
    public val hasMore: Boolean,
)

@Serializable
public data class AgentCommitsQuery(
    public val types: Set<CommitType> = emptySet(),
    public val from: Long = 1L,
    public val to: Long? = null,
    public val first: Int? = null,
    public val last: Int? = null,
) {
    init {
        require(from >= 1L) { "AgentCommitsQuery.from must be >= 1." }
        require(to == null || to >= from) { "AgentCommitsQuery.to must be >= from." }
        require(first == null || last == null) { "AgentCommitsQuery cannot specify both first and last." }
        require(first == null || first > 0) { "AgentCommitsQuery.first must be positive." }
        require(last == null || last > 0) { "AgentCommitsQuery.last must be positive." }
    }
}

@Serializable
public data class AgentCommitPart(
    public val partIndex: Int,
    public val commitType: CommitType,
    public val payload: JsonElement,
) {
    init {
        require(partIndex >= 0) { "AgentCommitPart.partIndex must be non-negative." }
    }
}

@Serializable
public data class AgentCommitGroup(
    public val commitIndex: Long,
    public val createdAt: Instant,
    public val commits: List<AgentCommitPart>,
) {
    init {
        require(commitIndex > 0L) { "AgentCommitGroup.commitIndex must be positive." }
        require(commits.isNotEmpty()) { "AgentCommitGroup.commits must not be empty." }
    }
}

@Serializable
public data class AgentCommitsPage(
    public val head: TimelineHead,
    public val from: Long,
    public val to: Long,
    public val groups: List<AgentCommitGroup>,
    public val hasMore: Boolean,
)

@Serializable
public data class AgentStatusSnapshotQuery(
    public val agentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
    public val includeLiveLease: Boolean = true,
)

/**
 * KMP wire projection of an Agent's status/configuration snapshot (`A77`), sampled without exposing
 * JVM storage objects. Compaction outcomes continue to use `A71` (`compactResult`), not legacy `A70`.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class AgentStatusSnapshotProjection(
    public val agentId: AgentId,
    public val latestIndex: Long,
    public val revertClock: RevertClock,
    public val turnClock: Long,
    public val name: String,
    public val cwd: AgentCwd,
    public val environmentName: String? = null,
    public val llmConfig: RecordedLlmConfig,
    public val state: AgentStateValue,
    public val tokenMeta: LlmRequestMeta? = null,
    public val lifecycle: SessionLifecycle? = null,
    public val sessionType: String,
    public val currentStopEventId: String? = null,
    public val lastStopEventId: String? = null,
    public val nextStopEventId: String? = null,
    public val completionEventId: String? = null,
    public val pendingSnapshotIndex: Long? = null,
    public val observedAt: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val acpFrozenDefaultModel: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val acpConfigOptions: List<AcpConfigOption> = emptyList(),
) {
    init {
        require(latestIndex >= 0L) { "AgentStatusSnapshotProjection.latestIndex must be non-negative." }
        require(turnClock >= 0L) { "AgentStatusSnapshotProjection.turnClock must be non-negative." }
        require(pendingSnapshotIndex == null || pendingSnapshotIndex > 0L) {
            "AgentStatusSnapshotProjection.pendingSnapshotIndex must be positive when present."
        }
    }
}

@Serializable
public data class AgentScheduleListQuery(
    public val rootAgentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
)

@Serializable
public data class CreateScheduleRequest(
    public val trigger: ScheduleTriggerSpec,
    public val description: String,
    public val message: String? = null,
    public val messageFile: RemoteFileRef? = null,
    public val rootAgentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(description.isNotBlank()) { "CreateScheduleRequest.description must not be blank." }
        require((message != null) xor (messageFile != null)) {
            "CreateScheduleRequest requires exactly one of message or messageFile."
        }
        require(message == null || message.isNotBlank()) {
            "CreateScheduleRequest.message must not be blank."
        }
    }
}

@Serializable
public data class SpawnScriptRunRequest(
    public val environmentName: String? = null,
    public val command: String? = null,
    public val commandFile: RemoteFileRef? = null,
    public val name: String? = null,
    public val cwd: String = "~",
    public val shell: String? = null,
    public val timeoutSeconds: Long = 10L,
    public val maxOutputTokens: UInt? = null,
    public val tty: Boolean = true,
    public val login: Boolean = true,
    public val ttlSeconds: Long? = null,
    @SerialName("notify_on_exit")
    public val notifyOnExit: Boolean = true,
    public val callerHint: CallerHint? = null,
) {
    init {
        require((command != null) xor (commandFile != null)) {
            "SpawnScriptRunRequest requires exactly one of command or commandFile."
        }
        require(timeoutSeconds >= 0L) { "SpawnScriptRunRequest.timeoutSeconds must be non-negative." }
        require(ttlSeconds == null || ttlSeconds > 0L) { "SpawnScriptRunRequest.ttlSeconds must be positive." }
    }
}

@Serializable
public data class ScriptRunReadQuery(
    public val offset: ULong = 0uL,
    public val limit: UInt,
)

@Serializable
public data class WriteScriptRunRequest(
    public val chars: String? = null,
    public val charsFile: RemoteFileRef? = null,
    public val closeInput: Boolean = false,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(!(chars != null && charsFile != null)) {
            "WriteScriptRunRequest cannot specify both chars and charsFile."
        }
        require(chars != null || charsFile != null || closeInput) {
            "WriteScriptRunRequest requires chars, charsFile, or closeInput = true."
        }
    }
}

@Serializable
public data class ListMcpToolsRequest(
    public val serverName: String,
) {
    init {
        require(serverName.isNotBlank()) { "ListMcpToolsRequest.serverName must not be blank." }
    }
}

@Serializable
public data class CallMcpToolRequest(
    public val serverName: String,
    public val toolName: String,
    public val arguments: JsonObject? = null,
    public val argumentsFile: RemoteFileRef? = null,
    public val outputEnvironmentName: String? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(serverName.isNotBlank()) { "CallMcpToolRequest.serverName must not be blank." }
        require(toolName.isNotBlank()) { "CallMcpToolRequest.toolName must not be blank." }
        require(!(arguments != null && argumentsFile != null)) {
            "CallMcpToolRequest cannot specify both arguments and argumentsFile."
        }
        require(outputEnvironmentName == null || outputEnvironmentName.isNotBlank()) {
            "CallMcpToolRequest.outputEnvironmentName must be null or non-blank."
        }
    }
}

@Serializable
public data class RunWebSearchRequest(
    public val commands: SearchCommands? = null,
    public val commandsFile: RemoteFileRef? = null,
    public val agentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require((commands != null) xor (commandsFile != null)) {
            "RunWebSearchRequest requires exactly one of commands or commandsFile."
        }
    }
}

@Serializable
public data class CreateAskUserRequest(
    public val arguments: RequestUserInputArgs? = null,
    public val argumentsFile: RemoteFileRef? = null,
    public val agentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require((arguments != null) xor (argumentsFile != null)) {
            "CreateAskUserRequest requires exactly one of arguments or argumentsFile."
        }
    }
}

/** Durable AskUser receipt carrying only agent, entry, and revert clock so callers derive event IDs locally. */
@Serializable
public data class AskUserReceipt(
    public val agentId: AgentId,
    public val entry: AskUserEntry,
    public val revertClock: RevertClock,
)

@Serializable
public data class ListAskUsersQuery(
    public val agentId: AgentId? = null,
    public val callerHint: CallerHint? = null,
)

/**
 * Request DTO for read-only `agent sql` queries (`G165`, `BusinessBudget.QI` so worst-case
 * JSON-escaped 64 KiB SQL stays read-only).
 */
@Serializable
public data class AgentSqlQueryRequest(
    public val query: String? = null,
    public val queryFile: RemoteFileRef? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require((query != null) xor (queryFile != null)) {
            "AgentSqlQueryRequest requires exactly one of query or queryFile."
        }
        if (query != null) {
            require(BusinessUtf8.byteCount(query) <= AgentSqlInputBytes.toUInt()) {
                "AgentSqlQueryRequest.query exceeds $AgentSqlInputBytes UTF-8 bytes."
            }
        }
    }
}

/** Serializable KMP wire union for `agent sql --schema`, mirroring `AgentSqlSchemaOutcome`. */
@Serializable
public sealed interface AgentSqlSchemaWireOutcome {
    @Serializable
    @SerialName("success")
    public data class Success(public val schema: AgentSqlSchemaResult) : AgentSqlSchemaWireOutcome

    @Serializable
    @SerialName("failure")
    public data class Failure(public val result: AgentSqlQueryResult) : AgentSqlSchemaWireOutcome {
        init {
            require(result.error != null) {
                "AgentSqlSchemaWireOutcome.Failure requires a structured error diagnostic."
            }
        }
    }
}

/** Request DTO for `event await` (`G166`, `POST + Snapshot + FiniteStream`, `BusinessScope.EventObserve`). */
@Serializable
public data class AwaitEventsRequest(
    public val eventIds: List<String> = emptyList(),
    public val timeoutSeconds: Long? = null,
    public val message: String? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(timeoutSeconds == null || timeoutSeconds > 0L) {
            "AwaitEventsRequest.timeoutSeconds must be positive when present."
        }
        require(eventIds.all { it.isNotBlank() }) {
            "AwaitEventsRequest.eventIds must not contain blank entries."
        }
        require(eventIds.distinct().size == eventIds.size) {
            "AwaitEventsRequest.eventIds must not contain duplicates."
        }
    }
}

/** Explicit wire result for `event await`, turning managed ACP `null` turn-end into [TurnEnded]. */
@Serializable
public sealed interface AwaitEventWaitResult {
    @Serializable
    @SerialName("outcome")
    public data class Outcome(public val outcome: EventOutcome) : AwaitEventWaitResult

    @Serializable
    @SerialName("turn_ended")
    public data object TurnEnded : AwaitEventWaitResult
}

/** Serializable wire options for animated GIF image generation. */
@Serializable
public data class GenerateImageGifRequest(
    public val frameCount: Int? = null,
    public val frameDurationMs: Int? = null,
) {
    init {
        frameCount?.let { count ->
            require(count in MinImageGifFrameCount..MaxImageGifFrameCount) {
                "frameCount must be between $MinImageGifFrameCount and $MaxImageGifFrameCount (got $count)."
            }
        }
        frameDurationMs?.let { durationMs ->
            require(durationMs in MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs) {
                "frameDurationMs must be between $MinImageGifFrameDurationMs and $MaxImageGifFrameDurationMs (got $durationMs)."
            }
        }
    }
}

/** Request DTO for `kodex image` generation/editing (`G167`, `POST + Snapshot + NeverReplay`, `BusinessScope.AgentMedia`). */
@Serializable
public data class GenerateImageRequest(
    public val prompt: String,
    public val referenceImagePaths: List<String> = emptyList(),
    public val environmentName: String? = null,
    public val agentId: AgentId? = null,
    public val gif: GenerateImageGifRequest? = null,
    public val callerHint: CallerHint? = null,
) {
    init {
        require(prompt.isNotBlank()) { "GenerateImageRequest.prompt must not be blank." }
        require(referenceImagePaths.size <= MaxImageReferenceImages) {
            "GenerateImageRequest supports at most $MaxImageReferenceImages reference images."
        }
        require(referenceImagePaths.all { it.isNotBlank() && '\u0000' !in it }) {
            "GenerateImageRequest.referenceImagePaths must not contain blank or NUL paths."
        }
        require(environmentName == null || environmentName.isNotBlank()) {
            "GenerateImageRequest.environmentName must be null or non-blank."
        }
    }
}

@Serializable
public data class GenerateImageResult(
    public val path: String,
) {
    init {
        require(path.isNotBlank()) { "GenerateImageResult.path must not be blank." }
    }
}

/**
 * Target selector for MCP mutations (`G141`/`G142`/`G32`), preserving strict ID+name selection
 * for UI callers while allowing scope-bounded by-name selection for CLI callers.
 */
@Serializable
public sealed interface McpServerMutationTarget {
    @Serializable
    @SerialName("selected")
    public data class Selected(public val target: McpServerTarget) : McpServerMutationTarget

    @Serializable
    @SerialName("by_name")
    public data class ByName(public val serverName: String) : McpServerMutationTarget {
        init {
            require(serverName.isNotBlank()) { "McpServerMutationTarget.ByName.serverName must not be blank." }
        }
    }
}

/** Request payload for `G141` (`deleteMcpServer`). */
@Serializable
public data class DeleteMcpServerRequest(
    public val target: McpServerMutationTarget,
    public val scope: ResourceScope? = null,
)

/** Request payload for `G32` (`reconnectMcpServer`). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ReconnectMcpServerRequest(
    public val target: McpServerMutationTarget,
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val returnState: Boolean = false,
)

/** Request payload for `G142` (`setMcpServerEnabled`). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class SetMcpServerEnabledRequest(
    public val target: McpServerMutationTarget,
    public val enabled: Boolean,
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val returnState: Boolean = false,
)

/** Post-write receipt for `G142`/`G32`; [state] is populated iff requested and confirmed on the selected server ID. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class McpServerMutationReceipt(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val state: McpManagedServerState? = null,
)

/** Receipt for `G37` (`revokeEnvironment`), preserving initial authoritative environment ID and name for by-name calls. */
@Serializable
public data class EnvironmentRevokeReceipt(
    public val environmentId: EnvironmentId,
    public val displayName: String,
    public val removed: Boolean,
)

/** Receipt for `G145` (`transferResourceScope`), returning the transferred ref, actual owner, and optional initial environment name. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ResourceScopeTransferReceipt(
    public val resource: ResourceRef,
    public val owner: ResourceOwner,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val selectedEnvironmentName: String? = null,
)

/** Receipt for `G137` (`saveUserNotificationHook`), returning the saved hook and optional initial environment display name. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class SaveUserNotificationHookReceipt(
    public val hook: UserNotificationHook,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val selectedEnvironmentName: String? = null,
)

/**
 * Shared HTTP wire request for `G90` (`POST /providers/codex-api`, `WX`, `NeverReplay`).
 * Preserves the exact JSON wire shape of [UpsertApiKeyProviderRequest] for inline callers while
 * adding mutually exclusive remote [apiKeyFile] and optional [callerHint] slots without leaking
 * VFS file references into `:provider-catalog` domain models.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpsertApiKeyProviderWireRequest(
    public val id: String? = null,
    public val label: String,
    public val protocol: ProviderProtocol = ProviderProtocol.CodexApi,
    public val baseUrl: String? = null,
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    public val compactionStrategy: ProviderCompactionStrategy = if (protocol == ProviderProtocol.GeminiInteractions) {
        ProviderCompactionStrategy.Disabled
    } else ProviderCompactionStrategy.LocalSummary(),
    public val imageModel: String? = null,
    public val extraModelIds: List<OpenAiModelId> = emptyList(),
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
    public val geminiStore: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val apiKeyFile: RemoteFileRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(id == null || id.isNotBlank()) { "Provider id must be null or non-blank." }
        require(label.isNotBlank()) { "Provider label must not be blank." }
        require(protocol.isApiKey) { "An API key protocol is required." }
        require(!(baseUrl ?: protocol.defaultBaseUrl).isNullOrBlank()) { "Provider baseUrl must not be blank." }
        if (protocol == ProviderProtocol.GeminiInteractions) {
            require(baseUrl == null || baseUrl.trim() == protocol.defaultBaseUrl) {
                "Gemini Interactions uses a fixed Google endpoint; Vertex AI and proxies are not supported."
            }
        } else {
            require(geminiStore == null) { "Interaction storage is only configurable for Gemini Interactions." }
        }
        require(apiKey == null || apiKeyFile == null) {
            "UpsertApiKeyProviderWireRequest cannot specify both apiKey and apiKeyFile."
        }
        require(id != null || !apiKey.isNullOrBlank() || apiKeyFile != null) {
            "An API key or apiKeyFile is required on creation."
        }
        require(apiKey == null || apiKey.isNotBlank()) { "API key must not be blank." }
        require(callerHint == null || apiKeyFile != null) {
            "UpsertApiKeyProviderWireRequest.callerHint is only allowed when apiKeyFile is supplied."
        }
        protocol.validateConfiguration(capabilities, compactionStrategy, imageModel, extraModelIds, modelOverrides)
    }

    public fun toDomainRequest(resolvedApiKey: String? = apiKey): UpsertApiKeyProviderRequest =
        UpsertApiKeyProviderRequest(
            id = id,
            label = label,
            protocol = protocol,
            baseUrl = baseUrl,
            apiKey = resolvedApiKey,
            capabilities = capabilities,
            compactionStrategy = compactionStrategy,
            imageModel = imageModel,
            extraModelIds = extraModelIds,
            modelOverrides = modelOverrides,
            geminiStore = geminiStore,
            scope = scope,
        )

    override fun toString(): String = "UpsertApiKeyProviderWireRequest(id=$id, protocol=$protocol)"

    public companion object {
        public fun fromDomain(request: UpsertApiKeyProviderRequest): UpsertApiKeyProviderWireRequest =
            UpsertApiKeyProviderWireRequest(
                id = request.id,
                label = request.label,
                protocol = request.protocol,
                baseUrl = request.baseUrl,
                apiKey = request.apiKey,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                imageModel = request.imageModel,
                extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides,
                geminiStore = request.geminiStore,
                scope = request.scope,
            )
    }
}

/**
 * Shared HTTP wire request for `G91` (`POST /providers/update`, `WX`, `NeverReplay`).
 * Preserves the exact JSON wire shape of [UpdateProviderRequest] while adding mutually exclusive
 * remote [apiKeyFile] and optional [callerHint] slots without mutating `:provider-catalog` domain models.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpdateProviderWireRequest(
    public val id: String,
    public val label: String? = null,
    public val baseUrl: String? = null,
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability>? = null,
    public val compactionStrategy: ProviderCompactionStrategy? = null,
    public val imageModel: ProviderImageModelPatch? = null,
    public val extraModelIds: List<OpenAiModelId>? = null,
    public val modelOverrides: List<ProviderModelOverrideRule>? = null,
    public val geminiStore: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val apiKeyFile: RemoteFileRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(id.isNotBlank()) { "Provider id must not be blank." }
        require(label == null || label.isNotBlank()) { "Provider label must be null or non-blank." }
        require(baseUrl == null || baseUrl.isNotBlank()) { "Provider baseUrl must be null or non-blank." }
        require(capabilities == null || capabilities.isNotEmpty()) { "Provider capabilities must not be empty." }
        require(apiKey == null || apiKeyFile == null) {
            "UpdateProviderWireRequest cannot specify both apiKey and apiKeyFile."
        }
        require(apiKey == null || apiKey.isNotBlank()) { "API key must not be blank." }
        require(callerHint == null || apiKeyFile != null) {
            "UpdateProviderWireRequest.callerHint is only allowed when apiKeyFile is supplied."
        }
        extraModelIds?.let(::validateExtraModelIds)
        modelOverrides?.let(::validateModelOverrideRules)
    }

    public fun toDomainRequest(resolvedApiKey: String? = apiKey): UpdateProviderRequest =
        UpdateProviderRequest(
            id = id,
            label = label,
            baseUrl = baseUrl,
            apiKey = resolvedApiKey,
            capabilities = capabilities,
            compactionStrategy = compactionStrategy,
            imageModel = imageModel,
            extraModelIds = extraModelIds,
            modelOverrides = modelOverrides,
            geminiStore = geminiStore,
            scope = scope,
        )

    override fun toString(): String = "UpdateProviderWireRequest(id=$id)"

    public companion object {
        public fun fromDomain(request: UpdateProviderRequest): UpdateProviderWireRequest =
            UpdateProviderWireRequest(
                id = request.id,
                label = request.label,
                baseUrl = request.baseUrl,
                apiKey = request.apiKey,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                imageModel = request.imageModel,
                extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides,
                geminiStore = request.geminiStore,
                scope = request.scope,
            )
    }
}

/**
 * Shared HTTP wire request for `G110` (`POST /environments/shells/list`, `Q`, read-only).
 * Supports ID-bound calls ([environmentId]), authoritative by-name calls ([environmentName]),
 * and implicit caller-context selection (both omitted, optional [callerHint]).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ListEnvironmentShellsRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentId: EnvironmentId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(environmentId == null || environmentName == null) {
            "ListEnvironmentShellsRequest cannot specify both environmentId and environmentName."
        }
        require(environmentName == null || (environmentName.isNotBlank() && '\u0000' !in environmentName)) {
            "ListEnvironmentShellsRequest.environmentName must be null or non-blank without NUL."
        }
        require(callerHint == null || (environmentId == null && environmentName == null)) {
            "ListEnvironmentShellsRequest.callerHint is only allowed for implicit environment selection."
        }
    }
}

/**
 * Shared HTTP wire request for `G111` (`POST /environments/shells`, `WX`, `NeverReplay`).
 * Preserves the exact JSON wire shape of [UpsertEnvironmentShellRequest] for ID-bound callers
 * while supporting by-name ([environmentName]) or implicit (both omitted, optional [callerHint])
 * environment selection and post-authorization remote [scriptFile] evaluation.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpsertEnvironmentShellWireRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentId: EnvironmentId? = null,
    public val name: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val base: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val script: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val description: String? = null,
    public val mode: UpsertEnvironmentShellMode,
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val scriptFile: RemoteFileRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(environmentId == null || environmentName == null) {
            "UpsertEnvironmentShellWireRequest cannot specify both environmentId and environmentName."
        }
        require(environmentName == null || (environmentName.isNotBlank() && '\u0000' !in environmentName)) {
            "UpsertEnvironmentShellWireRequest.environmentName must be null or non-blank without NUL."
        }
        require(script == null || scriptFile == null) {
            "UpsertEnvironmentShellWireRequest cannot specify both script and scriptFile."
        }
        require(callerHint == null || scriptFile != null || (environmentId == null && environmentName == null)) {
            "UpsertEnvironmentShellWireRequest.callerHint is only allowed for implicit environment selection or scriptFile."
        }
    }

    public companion object {
        public fun fromDomain(request: UpsertEnvironmentShellRequest): UpsertEnvironmentShellWireRequest =
            UpsertEnvironmentShellWireRequest(
                environmentId = request.environmentId,
                name = request.name,
                base = request.base,
                script = request.script,
                description = request.description,
                mode = request.mode,
                scope = request.scope,
            )
    }
}

/**
 * Shared HTTP wire request for `G112` (`POST /environments/shells/delete`, `W`, `NeverReplay`).
 * Preserves the exact JSON wire shape of [DeleteEnvironmentShellRequest] for ID-bound callers
 * while supporting by-name ([environmentName]) or implicit (both omitted, optional [callerHint])
 * environment selection.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class DeleteEnvironmentShellWireRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentId: EnvironmentId? = null,
    public val name: String,
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(environmentId == null || environmentName == null) {
            "DeleteEnvironmentShellWireRequest cannot specify both environmentId and environmentName."
        }
        require(environmentName == null || (environmentName.isNotBlank() && '\u0000' !in environmentName)) {
            "DeleteEnvironmentShellWireRequest.environmentName must be null or non-blank without NUL."
        }
        require(callerHint == null || (environmentId == null && environmentName == null)) {
            "DeleteEnvironmentShellWireRequest.callerHint is only allowed for implicit environment selection."
        }
    }

    public companion object {
        public fun fromDomain(request: DeleteEnvironmentShellRequest): DeleteEnvironmentShellWireRequest =
            DeleteEnvironmentShellWireRequest(
                environmentId = request.environmentId,
                name = request.name,
                scope = request.scope,
            )
    }
}

/**
 * Shared HTTP wire request for `G114` (`POST /environments/shells/refresh`, `W`, `NeverReplay`).
 * Supports ID-bound calls ([environmentId]), authoritative by-name calls ([environmentName]),
 * and implicit caller-context selection (both omitted, optional [callerHint]).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class RefreshEnvironmentShellsRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentId: EnvironmentId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val environmentName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callerHint: CallerHint? = null,
) {
    init {
        require(environmentId == null || environmentName == null) {
            "RefreshEnvironmentShellsRequest cannot specify both environmentId and environmentName."
        }
        require(environmentName == null || (environmentName.isNotBlank() && '\u0000' !in environmentName)) {
            "RefreshEnvironmentShellsRequest.environmentName must be null or non-blank without NUL."
        }
        require(callerHint == null || (environmentId == null && environmentName == null)) {
            "RefreshEnvironmentShellsRequest.callerHint is only allowed for implicit environment selection."
        }
    }
}
