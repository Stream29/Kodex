package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.reflect.KFunction

private val active = arrayOf(AGENT_NOT_FOUND)
private val historyErrors = arrayOf(*active, CACHE_NONCE_MISMATCH)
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

    public val countCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryCount, Int> =
        a("A08", AgentBusiness::countCommitsIn, "/agents/{agentId}/history/count", HistoryWindow,
        errors = historyErrors).post(agentUrl, BusinessRequests.HistoryCount.serializer(), Int.serializer(), QX)
    public val getFirstCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryPage, List<IndexedAgentCommit>> =
        a("A09", AgentBusiness::getFirstCommitsIn, "/agents/{agentId}/history/first", HistoryWindow,
        errors = historyErrors).post(agentUrl, BusinessRequests.HistoryPage.serializer(), ListSerializer(IndexedAgentCommit.serializer()), QX)
    public val getLastCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryPage, List<IndexedAgentCommit>> =
        a("A10", AgentBusiness::getLastCommitsIn, "/agents/{agentId}/history/last", HistoryWindow,
        errors = historyErrors).post(agentUrl, BusinessRequests.HistoryPage.serializer(), ListSerializer(IndexedAgentCommit.serializer()), QX)
    public val summarizeWorkIntervals: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.WorkIntervals, List<WorkIntervalSummary>> =
        a("A37", AgentBusiness::summarizeWorkIntervals, "/agents/{agentId}/history/summarize-work-intervals", HistoryWindow,
        errors = historyErrors)
        .post(agentUrl, BusinessRequests.WorkIntervals.serializer(), ListSerializer(WorkIntervalSummary.serializer()), QX)
    public val compareAndSetSettings: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompareAndSet<KodexAgentSettings>, Boolean> =
        a("A11", AgentBusiness::compareAndSetSettings,
        "/agents/{agentId}/settings/compare-and-set", ActiveAgent,
        errors = arrayOf(*active, INVALID_ENVIRONMENT_OR_DIRECTORY, INVALID_SETTINGS))
        .post(agentUrl, BusinessRequests.CompareAndSet.serializer(KodexAgentSettings.serializer()), Boolean.serializer(), WX)
    public val getAcpConfigOptionsFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<AcpConfigOption>> =
        a("A41", AgentBusiness::observeAcpConfigOptions, "/agents/{agentId}/acp-config/changes", ActiveAgent,
        errors = active)
        .watch(agentUrl, ListSerializer(AcpConfigOption.serializer()))
    public val renameSession: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.RenameSession, Unit> =
        a("A43", AgentBusiness::renameSession, "/agents/{agentId}/rename", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND, SESSION_NOT_FOUND, INVALID_REQUEST))
        .command(agentUrl, BusinessRequests.RenameSession.serializer(), W)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        snapshot, history,
        countCommitsIn, getFirstCommitsIn, getLastCommitsIn, summarizeWorkIntervals,
        compareAndSetSettings, getAcpConfigOptionsFlow, renameSession,
    ) + StatelessAgentRoutes.routes
}

private fun a(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Agent, id, function.name, path, scope, errors.toSet())
