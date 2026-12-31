package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentCommitsQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotQuery
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.CreateAskUserRequest
import io.github.stream29.kodex.rpc.models.ListAskUsersQuery
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlin.reflect.KFunction

private val projectionErrors = arrayOf(
    AGENT_NOT_FOUND, SESSION_NOT_FOUND, AGENT_NOT_INITIALIZED, REVERT_CLOCK_MISMATCH, INVALID_HISTORY_BOUNDARY, INVALID_REQUEST,
)

/** [all] includes the session kernel and its accepted turn controls. */
public object AgentBusinessRoutes {
    public val snapshot: BusinessHttpRoute<BusinessParameters.Agent, AgentSnapshotQuery, AgentSnapshotResult> =
        a("A67", AgentBusiness::snapshot, "/agents/{agentId}/snapshot", HistoryWindow, errors = projectionErrors)
            .post(agentUrl, AgentSnapshotQuery.serializer(), AgentSnapshotResult.serializer(), QX,
                recovery = BusinessRecovery.RetrySameQuery)
    public val history: BusinessHttpRoute<BusinessParameters.Agent, AgentHistoryQuery, AgentHistoryResult> =
        a("A68", AgentBusiness::history, "/agents/{agentId}/history", HistoryWindow, errors = projectionErrors)
            .post(agentUrl, AgentHistoryQuery.serializer(), AgentHistoryResult.serializer(), QX,
                recovery = BusinessRecovery.RetrySameQuery)
    public val contextSources: BusinessHttpRoute<BusinessParameters.Agent, ContextSourcesQuery, ContextSourcesResult> =
        AgentContextSourcesRoutes.contextSources

    public val renameAgent: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.RenameAgent, Unit> =
        a("A43", AgentBusiness::renameAgent, "/agents/{agentId}/rename", AgentConfiguration,
        errors = arrayOf(AGENT_NOT_FOUND, SESSION_NOT_FOUND, INVALID_REQUEST, INPUT_REJECTED, TARGET_REJECTED))
        .command(agentUrl, BusinessRequests.RenameAgent.serializer(), W)

    public val readCommits: BusinessHttpRoute<BusinessParameters.Agent, AgentCommitsQuery, AgentCommitsPage> =
        a("A76", AgentBusiness::readCommits, "/agents/{agentId}/commits/read", HistoryWindow,
            AGENT_NOT_FOUND, INVALID_REQUEST, INPUT_REJECTED)
            .post(agentUrl, AgentCommitsQuery.serializer(), AgentCommitsPage.serializer(), QX,
                recovery = BusinessRecovery.RetrySameQuery)

    public val statusSnapshot: BusinessHttpRoute<Unit, AgentStatusSnapshotQuery, AgentStatusSnapshotProjection> =
        a("A77", AgentBusiness::statusSnapshot, "/agents/status-snapshot", HistoryWindow,
            AGENT_NOT_FOUND, AGENT_NOT_INITIALIZED, INVALID_REQUEST, TARGET_REJECTED)
            .post(AgentStatusSnapshotQuery.serializer(), AgentStatusSnapshotProjection.serializer(), QX)

    public val createAskUser: BusinessHttpRoute<Unit, CreateAskUserRequest, AskUserReceipt> =
        a("A78", AgentBusiness::createAskUser, "/agents/asks/create", Ask,
            AGENT_NOT_FOUND, FORBIDDEN, INVALID_REQUEST, GENERATION_EXHAUSTED, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(CreateAskUserRequest.serializer(), AskUserReceipt.serializer(), WX)

    public val createAskAndWait: BusinessHttpRoute<Unit, CreateAskUserRequest, RequestUserInputResponse> =
        a("A79", AgentBusiness::createAskAndWait, "/agents/asks/create-and-wait", Ask,
            AGENT_NOT_FOUND, FORBIDDEN, INVALID_REQUEST, ASK_UNAVAILABLE, GENERATION_EXHAUSTED, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .writeWait(CreateAskUserRequest.serializer(), RequestUserInputResponse.serializer(), SX)

    public val readAskUser: BusinessHttpRoute<BusinessParameters.Ask, Unit, AskUserReceipt?> =
        a("A80", AgentBusiness::readAskUser, "/agents/{agentId}/asks/{askId}", Ask,
            AGENT_NOT_FOUND, ASK_UNAVAILABLE, INVALID_REQUEST, TARGET_REJECTED)
            .get(askUrl, AskUserReceipt.serializer().nullable, QX)

    public val listAskUsers: BusinessHttpRoute<Unit, ListAskUsersQuery, List<AskUserReceipt>> =
        a("A81", AgentBusiness::listAskUsers, "/agents/asks/list", Ask,
            AGENT_NOT_FOUND, INVALID_REQUEST, TARGET_REJECTED)
            .post(ListAskUsersQuery.serializer(), ListSerializer(AskUserReceipt.serializer()), QX)

    public val awaitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, Unit, RequestUserInputResponse> =
        a("A82", AgentBusiness::awaitAskUserAnswer, "/agents/{agentId}/asks/{askId}/wait", Ask,
            AGENT_NOT_FOUND, ASK_UNAVAILABLE, FORBIDDEN, INVALID_REQUEST, TARGET_REJECTED)
            .watch(askUrl, RequestUserInputResponse.serializer(), BusinessRecovery.FiniteStream)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        snapshot, history, contextSources, renameAgent,
        readCommits, statusSnapshot, createAskUser, createAskAndWait, readAskUser, listAskUsers, awaitAskUserAnswer,
    ) + StatelessAgentRoutes.routes
}

private fun a(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Agent, id, function.name, path, scope, errors.toSet())
