package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlin.reflect.KFunction

private val active = arrayOf(AGENT_NOT_FOUND, AGENT_NOT_ACTIVE)
private val history = arrayOf(*active, CACHE_NONCE_MISMATCH)
private val provider = arrayOf(*active, PROVIDER_UNAVAILABLE, PROVIDER_FAILED)
private val pendingSteer = ListSerializer(AgentCommit.Steerable.serializer())

/** Runtime HTTP registrations. Active output is text only, separate from state and history. */
public object AgentBusinessRoutes {
    public val spawnSubagent: BusinessHttpRoute<Unit, SubagentSpawnRequest, SubagentSpawnResult> =
        a("A01", AgentBusiness::spawnSubagent, "/subagents/spawn", SpawnSource)
        .post(SubagentSpawnRequest.serializer(), SubagentSpawnResult.serializer(), W)
    public val completeAgent: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompleteAgent, Unit> =
        a("A02", AgentBusiness::completeAgent, "/agents/{agentId}/complete", AgentInvocation,
        errors = arrayOf(*active, SUBAGENT_NOTICE_FAILED))
        .command(agentUrl, BusinessRequests.CompleteAgent.serializer(), W)
    public val keepAgentAlive: BusinessHttpRoute<BusinessParameters.Agent, Unit, Unit> =
        a("A03", AgentBusiness::keepAgentAlive, "/agents/{agentId}/keep-alive", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND)).command(agentUrl, W)
    public val getCacheNonce: BusinessHttpRoute<BusinessParameters.Agent, Unit, Long> =
        a("A04", AgentBusiness::getCacheNonce, "/agents/{agentId}/history/cache-nonce", ActiveAgent,
        errors = active).get(agentUrl, Long.serializer(), Q)
    public val getCacheNonceFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, Long> =
        a("A05", AgentBusiness::getCacheNonceFlow,
        "/agents/{agentId}/history/cache-nonce/changes", ActiveAgent, errors = active).watch(agentUrl, Long.serializer())
    public val getLatestIndex: BusinessHttpRoute<BusinessParameters.Agent, Unit, Int> =
        a("A06", AgentBusiness::getLatestIndex, "/agents/{agentId}/history/latest-index", ActiveAgent,
        errors = active).get(agentUrl, Int.serializer(), Q)
    public val getLatestIndexFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, Int> =
        a("A07", AgentBusiness::getLatestIndexFlow,
        "/agents/{agentId}/history/latest-index/changes", ActiveAgent, errors = active).watch(agentUrl, Int.serializer())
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
    public val getState: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentStateSnapshot> =
        a("A12", AgentBusiness::getState, "/agents/{agentId}/state", ActiveAgent, errors = active)
        .get(agentUrl, AgentStateSnapshot.serializer(), QX)
    public val getStateFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentStateSnapshot> =
        a("A13", AgentBusiness::getStateFlow, "/agents/{agentId}/state/changes", ActiveAgent, errors = active)
        .watch(agentUrl, AgentStateSnapshot.serializer())
    public val followText: BusinessHttpRoute<BusinessParameters.Output, Unit, String> =
        a("A14", AgentBusiness::followText, "/agents/{agentId}/outputs/{nonce}/parts/{textKey}",
        ActiveOutput, legacy = "currentFlow",
        errors = arrayOf(*active, OUTPUT_NOT_CURRENT, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE, OFFSET_NOT_UTF8_BOUNDARY))
        .get(outputUrl, String.serializer(), T, BusinessHttpResponse.Text)
    public val submit: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.Submit, Unit> =
        a("A15", AgentBusiness::submit, "/agents/{agentId}/messages", AgentInvocation,
        errors = arrayOf(*active, AGENT_COMPLETED)).command(agentUrl, BusinessRequests.Submit.serializer(), WX)
    public val submitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, BusinessRequests.SubmitAnswer, Unit> =
        a("A16", AgentBusiness::submitAskUserAnswer, "/agents/{agentId}/asks/{askId}/answer",
        Ask, errors = arrayOf(AGENT_NOT_FOUND, ASK_NOT_FOUND, ASK_ALREADY_ANSWERED))
        .command(askUrl, BusinessRequests.SubmitAnswer.serializer(), WX)
    public val getPendingSteer: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<AgentCommit.Steerable>> =
        a("A17", AgentBusiness::getPendingSteer, "/agents/{agentId}/pending-steer", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND)).get(agentUrl, pendingSteer, QX)
    public val getPendingSteerFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<AgentCommit.Steerable>> =
        a("A18", AgentBusiness::getPendingSteerFlow, "/agents/{agentId}/pending-steer/changes",
        PersistentAgent, errors = active).watch(agentUrl, pendingSteer)
    public val createAskUser: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CreateAsk, AskUserEntry> =
        a("A19", AgentBusiness::createAskUser, "/agents/{agentId}/asks", ActiveAgent,
        errors = arrayOf(*active, ASK_DISABLED)).post(agentUrl, BusinessRequests.CreateAsk.serializer(), AskUserEntry.serializer(), W)
    public val awaitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, Unit, RequestUserInputResponse> =
        a("A39", AgentBusiness::awaitAskUserAnswer, "/agents/{agentId}/asks/{askId}/await", Ask,
        legacy = null, errors = arrayOf(AGENT_NOT_FOUND, ASK_NOT_FOUND, UNAVAILABLE))
        .watch(askUrl, RequestUserInputResponse.serializer(), BusinessRecovery.FiniteStream)
    public val runWebSearch: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.WebSearch, SearchResponse> =
        a("A20", AgentBusiness::runWebSearch, "/agents/{agentId}/provider/web-search", ActiveAgent,
        errors = provider).post(agentUrl, BusinessRequests.WebSearch.serializer(), SearchResponse.serializer(), WP)
    public val generateImage: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.GenerateImage, GeneratedImagePayload> =
        a("A21", AgentBusiness::generateImage, "/agents/{agentId}/provider/images", ActiveAgent,
        errors = arrayOf(*provider, UNSUPPORTED_IMAGE_INPUT))
        .post(agentUrl, BusinessRequests.GenerateImage.serializer(), GeneratedImagePayload.serializer(), WP)
    public val resume: BusinessHttpRoute<BusinessParameters.Agent, Unit, Unit> =
        a("A22", AgentBusiness::resume, "/agents/{agentId}/turn/resume", CurrentTurn,
        errors = arrayOf(*active, AGENT_COMPLETED, AGENT_RUN_FAILURE_REPORTED, TURN_BUSY)).command(agentUrl, WL)
    public val requestResume: BusinessHttpRoute<BusinessParameters.Agent, Unit, Boolean> =
        a("A23", AgentBusiness::requestResume, "/agents/{agentId}/turn/request-resume", CurrentTurn,
        errors = arrayOf(AGENT_NOT_FOUND, AGENT_COMPLETED)).post(agentUrl, Boolean.serializer(), W)
    public val forcedCompact: BusinessHttpRoute<BusinessParameters.Agent, Unit, Int> =
        a("A24", AgentBusiness::forcedCompact, "/agents/{agentId}/turn/compact", CurrentTurn,
        errors = arrayOf(AGENT_NOT_FOUND)).post(agentUrl, Int.serializer(), WL)
    public val clearPending: BusinessHttpRoute<BusinessParameters.Agent, Unit, Int> =
        a("A25", AgentBusiness::clearPending, "/agents/{agentId}/pending-tools/clear", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND)).post(agentUrl, Int.serializer(), WL)
    public val revertHistory: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryBoundary, Unit> =
        a("A26", AgentBusiness::revertHistory, "/agents/{agentId}/history/revert", HistoryWindow,
        errors = arrayOf(AGENT_NOT_FOUND, CACHE_NONCE_MISMATCH, INVALID_HISTORY_BOUNDARY))
        .command(agentUrl, BusinessRequests.HistoryBoundary.serializer(), W)
    public val getRunningTurn: BusinessHttpRoute<BusinessParameters.Agent, Unit, Boolean> =
        a("A32", AgentBusiness::getRunningTurn, "/agents/{agentId}/turn/running", CurrentTurn,
        errors = arrayOf(AGENT_NOT_FOUND)).get(agentUrl, Boolean.serializer(), Q)
    public val getRunningTurnFlow: BusinessHttpRoute<BusinessParameters.Agent, Unit, Boolean> =
        a("A33", AgentBusiness::getRunningTurnFlow, "/agents/{agentId}/turn/running/changes",
        CurrentTurn, errors = active).watch(agentUrl, Boolean.serializer())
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
    public val reconfigureAgentExecution: BusinessHttpRoute<BusinessParameters.Agent, ReconfigureAgentExecutionRequest, ReconfigureAgentExecutionResult> =
        a("A38", AgentBusiness::reconfigureAgentExecution, "/agents/{agentId}/execution/reconfigure", ActiveAgent,
        legacy = null, errors = arrayOf(*active, INVALID_SETTINGS))
        .post(agentUrl, ReconfigureAgentExecutionRequest.serializer(), ReconfigureAgentExecutionResult.serializer(), WL)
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
    public val submitControl: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.ControlSubmission, ControlAdmission> =
        a("A44", AgentBusiness::submitControl, "/agents/{agentId}/controls", CurrentTurn, errors = active)
        .post(agentUrl, BusinessRequests.ControlSubmission.serializer(), ControlAdmission.serializer(), W)
    public val observeControls: BusinessHttpRoute<BusinessParameters.Agent, Unit, ControlQueueSnapshot> =
        a("A45", AgentBusiness::observeControls, "/agents/{agentId}/controls/changes", CurrentTurn, errors = active)
        .watch(agentUrl, ControlQueueSnapshot.serializer())
    public val getControlResult: BusinessHttpRoute<BusinessParameters.ControlResult, Unit, ControlResult?> =
        a("A46", AgentBusiness::getControlResult, "/agents/{agentId}/controls/{commandId}/result", CurrentTurn, errors = active)
        .get(controlResultUrl, ControlResult.serializer().nullable, Q)
    public val stopTurn: BusinessHttpRoute<BusinessParameters.Agent, AgentControlStopRequest, AgentControlStopResult> =
        a("A47", AgentBusiness::stopTurn, "/agents/{agentId}/controls/stop", CurrentTurn, errors = arrayOf(AGENT_NOT_FOUND))
        .post(agentUrl, AgentControlStopRequest.serializer(), AgentControlStopResult.serializer(), W)
    public val getControlLease: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentControlLease?> =
        a("A48", AgentBusiness::getControlLease, "/agents/{agentId}/turn/lease", CurrentTurn, errors = arrayOf(AGENT_NOT_FOUND))
        .get(agentUrl, AgentControlLease.serializer().nullable, Q)
    public val observeControlLease: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentControlLease?> =
        a("A49", AgentBusiness::observeControlLease, "/agents/{agentId}/turn/lease/changes", CurrentTurn, errors = active)
        .watch(agentUrl, AgentControlLease.serializer().nullable)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        spawnSubagent, completeAgent, keepAgentAlive, getCacheNonce, getCacheNonceFlow, getLatestIndex, getLatestIndexFlow,
        countCommitsIn, getFirstCommitsIn, getLastCommitsIn, summarizeWorkIntervals,
        compareAndSetSettings, getState, getStateFlow, followText,
        submit, submitAskUserAnswer, getPendingSteer, getPendingSteerFlow, createAskUser, awaitAskUserAnswer,
        runWebSearch, generateImage,
        resume, requestResume, forcedCompact, clearPending, revertHistory, getRunningTurn, getRunningTurnFlow, cancelRunningTurn,
        getWorkspace, compareAndSetWorkspace, reconfigureAgentExecution,
        getAcpConfigOptions, getAcpConfigOptionsFlow, setAcpConfigOption, renameSession,
        submitControl, observeControls, getControlResult, stopTurn, getControlLease, observeControlLease,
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
