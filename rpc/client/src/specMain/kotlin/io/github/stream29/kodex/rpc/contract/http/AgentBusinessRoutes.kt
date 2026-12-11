package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.reflect.KFunction

private val active = arrayOf(AGENT_NOT_FOUND)
private val history = arrayOf(*active, CACHE_NONCE_MISMATCH)

/** Agent routes outside the stateless session kernel. */
public object AgentBusinessRoutes {
    public val countCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryCount, Int> =
        a("A08", AgentBusiness::countCommitsIn, "/agents/{agentId}/history/count", HistoryWindow,
        errors = history).post(agentUrl, BusinessRequests.HistoryCount.serializer(), Int.serializer(), QX)
    public val getFirstCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryPage, List<IndexedAgentCommit>> =
        a("A09", AgentBusiness::getFirstCommitsIn, "/agents/{agentId}/history/first", HistoryWindow,
        errors = history).post(agentUrl, BusinessRequests.HistoryPage.serializer(), ListSerializer(IndexedAgentCommit.serializer()), QX)
    public val getLastCommitsIn: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryPage, List<IndexedAgentCommit>> =
        a("A10", AgentBusiness::getLastCommitsIn, "/agents/{agentId}/history/last", HistoryWindow,
        errors = history).post(agentUrl, BusinessRequests.HistoryPage.serializer(), ListSerializer(IndexedAgentCommit.serializer()), QX)
    public val summarizeWorkIntervals: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.WorkIntervals, List<WorkIntervalSummary>> =
        a("A37", AgentBusiness::summarizeWorkIntervals, "/agents/{agentId}/history/summarize-work-intervals", HistoryWindow,
        legacy = null, errors = history)
        .post(agentUrl, BusinessRequests.WorkIntervals.serializer(), ListSerializer(WorkIntervalSummary.serializer()), QX)
    public val compareAndSetSettings: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompareAndSet<KodexAgentSettings>, Boolean> =
        a("A11", AgentBusiness::compareAndSetSettings,
        "/agents/{agentId}/settings/compare-and-set", ActiveAgent,
        errors = arrayOf(*active, INVALID_ENVIRONMENT_OR_DIRECTORY, INVALID_SETTINGS))
        .post(agentUrl, BusinessRequests.CompareAndSet.serializer(KodexAgentSettings.serializer()), Boolean.serializer(), WX)
    /** Protected route ID. The production HTTP handler for this path is [StatelessAgentRoutes.submitAskUserAnswer]. */
    public val submitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, BusinessRequests.SubmitAnswer, Unit> =
        a("A16", AgentBusiness::submitAskUserAnswer, "/agents/{agentId}/asks/{askId}/answer",
        Ask, errors = arrayOf(AGENT_NOT_FOUND, ASK_NOT_FOUND, ASK_ALREADY_ANSWERED))
        .command(askUrl, BusinessRequests.SubmitAnswer.serializer(), WX)
    public val cancelRunningTurn: BusinessHttpRoute<BusinessParameters.Agent, Unit, Unit> =
        a("A34", AgentBusiness::cancelRunningTurn, "/agents/{agentId}/turn/stop", CurrentTurn,
        errors = arrayOf(AGENT_NOT_FOUND)).command(agentUrl, W)
    public val getWorkspace: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentCwd> =
        a("A35", AgentBusiness::getWorkspace, "/agents/{agentId}/workspace", PersistentAgent,
        legacy = null, errors = arrayOf(AGENT_NOT_FOUND))
        .get(agentUrl, AgentCwd.serializer(), Q)
    public val compareAndSetWorkspace: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompareAndSet<AgentCwd>, AgentWorkspaceUpdateResult> =
        a("A36", AgentBusiness::compareAndSetWorkspace, "/agents/{agentId}/workspace/compare-and-set", ActiveAgent,
        legacy = null, errors = active)
        .post(agentUrl, BusinessRequests.CompareAndSet.serializer(AgentCwd.serializer()), AgentWorkspaceUpdateResult.serializer(), W)
    public val getAcpConfigOptions: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<AcpConfigOption>> =
        a("A40", AgentBusiness::getAcpConfigOptions, "/agents/{agentId}/acp-config", ActiveAgent,
        legacy = null, errors = active)
        .get(agentUrl, ListSerializer(AcpConfigOption.serializer()), Q)
    public val getAcpConfigOptionsFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<AcpConfigOption>> =
        a("A41", AgentBusiness::getAcpConfigOptionsFlow, "/agents/{agentId}/acp-config/changes", ActiveAgent,
        legacy = null, errors = active)
        .watch(agentUrl, ListSerializer(AcpConfigOption.serializer()))
    public val setAcpConfigOption: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.SetAcpConfigOption, List<AcpConfigOption>> =
        a("A42", AgentBusiness::setAcpConfigOption, "/agents/{agentId}/acp-config", ActiveAgent,
        legacy = null, errors = arrayOf(*active, INVALID_REQUEST, UNAVAILABLE))
        .post(agentUrl, BusinessRequests.SetAcpConfigOption.serializer(), ListSerializer(AcpConfigOption.serializer()), W)
    public val renameSession: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.RenameSession, Unit> =
        a("A43", AgentBusiness::renameSession, "/agents/{agentId}/rename", PersistentAgent,
        legacy = null, errors = arrayOf(AGENT_NOT_FOUND, INVALID_REQUEST))
        .command(agentUrl, BusinessRequests.RenameSession.serializer(), W)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        countCommitsIn, getFirstCommitsIn, getLastCommitsIn, summarizeWorkIntervals,
        compareAndSetSettings, submitAskUserAnswer, cancelRunningTurn, getWorkspace, compareAndSetWorkspace,
        getAcpConfigOptions, getAcpConfigOptionsFlow, setAcpConfigOption, renameSession,
    )
}

private fun a(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    legacy: String? = function.name,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Agent, id, function.name, path, scope, errors.toSet(), legacy)
