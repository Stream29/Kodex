package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlin.reflect.KFunction

@Serializable
public data class AgentStatePosition(
    public val agentId: AgentId,
    public val revertClock: RevertClock,
    /** Inclusive history position; `-1` is empty. */
    public val commitIndex: Int,
) {
    init {
        require(commitIndex >= -1)
    }
}

/** Session-kernel operations registered through [AgentBusinessRoutes.all]. */
public object StatelessAgentRoutes {
    public val stateAt: BusinessHttpRoute<AgentStatePosition, Unit, AgentStateSnapshot> =
        agent("A56", AgentBusiness::getStateAt, "/history/state", BusinessScope.HistoryWindow,
            REVERT_CLOCK_MISMATCH, INVALID_HISTORY_BOUNDARY)
            .get(statePositionUrl, AgentStateSnapshot.serializer(), BusinessBudget.QX)

    public val headChanges: BusinessHttpRoute<BusinessParameters.Agent, Unit, TimelineHead> =
        agent("A50", AgentBusiness::observeHead, "/history/head/changes", BusinessScope.PersistentAgent)
            .watch(agentUrl, TimelineHead.serializer())

    public val turnState: BusinessHttpRoute<BusinessParameters.Agent, Unit, TurnState> =
        agent("A51", AgentBusiness::observeTurnState, "/turn/state/changes", BusinessScope.CurrentTurn)
            .watch(agentUrl, TurnState.serializer())

    public val controlsSnapshot: BusinessHttpRoute<BusinessParameters.Agent, Unit, ControlsSnapshot> =
        agent("A52", AgentBusiness::observeControlsSnapshot, "/controls/changes", BusinessScope.CurrentTurn)
            .watch(agentUrl, ControlsSnapshot.serializer())

    /** Ordered JSON frames inside the existing SSE snapshot envelope; never auto-replay the request. */
    public val streamingContent: BusinessHttpRoute<BusinessParameters.Agent, StreamingCursor, StreamingContentFrame> =
        agent("A53", AgentBusiness::observeStreamingContent, "/streaming-content", BusinessScope.ActiveOutput,
            STREAM_NOT_CURRENT, STREAM_NOT_RETAINED, OFFSET_OUT_OF_RANGE)
            .post(agentUrl, StreamingCursor.serializer(), StreamingContentFrame.serializer(), BusinessBudget.S,
                recovery = BusinessRecovery.FiniteStream, response = BusinessHttpResponse.Snapshot)

    public val subscriptions: List<BusinessHttpRoute<*, *, *>> =
        listOf(headChanges, turnState, controlsSnapshot, streamingContent)

    public val submit: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.Submit, TurnControlAccepted> =
        agent("A57", AgentBusiness::submit, "/messages", BusinessScope.AgentInvocation, CONTROL_PAYLOAD_CONFLICT)
            .accept(agentUrl, TurnControlRequests.Submit.serializer(), BusinessBudget.WX)

    /** Returns the entry persisted under the supplied epoch, not a command acceptance. */
    public val submitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, BusinessRequests.SubmitAnswer, AskUserEntry> =
        agent(
            "A58",
            AgentBusiness::submitAskUserAnswer,
            "/asks/{askId}/answer",
            BusinessScope.Ask,
            ASK_NOT_FOUND,
            ASK_ALREADY_ANSWERED,
            ASK_ALREADY_CANCELLED,
            REVERT_CLOCK_MISMATCH,
            GENERATION_EXHAUSTED,
        ).post(askUrl, BusinessRequests.SubmitAnswer.serializer(), AskUserEntry.serializer(), BusinessBudget.WX)

    public val resume: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch, TurnControlAccepted> =
        turnControl("A59", AgentBusiness::resume, "/turn/resume").accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val compact: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch, TurnControlAccepted> =
        turnControl("A60", AgentBusiness::compact, "/turn/compact").accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val switchLlm: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.SwitchLlm, TurnControlAccepted> =
        turnControl("A61", AgentBusiness::switchLlm, "/execution/reconfigure")
            .accept(agentUrl, TurnControlRequests.SwitchLlm.serializer(), BusinessBudget.WX)

    public val revertTo: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.RevertTo, TurnControlAccepted> =
        turnControl("A62", AgentBusiness::revertTo, "/history/revert").accept(agentUrl, TurnControlRequests.RevertTo.serializer())

    public val clearPending: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch, TurnControlAccepted> =
        turnControl("A63", AgentBusiness::clearPending, "/pending-tools/clear")
            .accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val controls: List<BusinessHttpRoute<*, *, TurnControlAccepted>> =
        listOf(submit, resume, compact, switchLlm, revertTo, clearPending)

    /** Subagent-only completion; root Sessions are rejected with [BusinessErrorCode.INVALID_REQUEST]. */
    public val completeAgent: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompleteAgent, AgentCompletionReceipt> =
        agent("A64", AgentBusiness::completeAgent, "/complete", BusinessScope.AgentInvocation, INVALID_REQUEST)
            .post(agentUrl, BusinessRequests.CompleteAgent.serializer(), AgentCompletionReceipt.serializer(), BusinessBudget.W)

    public val stop: BusinessHttpRoute<BusinessParameters.Agent, AgentControlStopRequest, StopResult> =
        agent("A65", AgentBusiness::stop, "/controls/stop", BusinessScope.CurrentTurn)
            .post(agentUrl, AgentControlStopRequest.serializer(), StopResult.serializer(), BusinessBudget.W)

    /** Subagent-only reopen; root Sessions are rejected with [BusinessErrorCode.INVALID_REQUEST]. */
    public val reopenAgent: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentReopenReceipt> =
        agent("A66", AgentBusiness::reopenAgent, "/reopen", BusinessScope.PersistentAgent, INVALID_REQUEST)
            .post(agentUrl, AgentReopenReceipt.serializer(), BusinessBudget.W)

    public val routes: List<BusinessHttpRoute<*, *, *>> =
        listOf(stateAt, submitAskUserAnswer, completeAgent, stop, reopenAgent) + subscriptions + controls
}

private val statePositionUrl = BusinessUrl(
    AgentStatePosition.serializer(),
    path = agentUrl.path,
    query = listOf(BusinessUrlField("revertClock", BusinessToken.Long), BusinessUrlField("commitIndex", BusinessToken.Int)),
)

private fun agent(
    id: String,
    method: KFunction<*>,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(
    BusinessFamily.Agent, id, method.name, "/agents/{agentId}$path", scope, setOf(AGENT_NOT_FOUND, *errors),
)

private fun turnControl(id: String, method: KFunction<*>, path: String): BusinessOperation =
    agent(id, method, path, BusinessScope.PersistentAgent, CONTROL_PAYLOAD_CONFLICT)

private fun <P, B> BusinessOperation.accept(
    url: BusinessUrl<P>, body: KSerializer<B>, budget: BusinessBudget = BusinessBudget.W,
): BusinessHttpRoute<P, B, TurnControlAccepted> = route(
    BusinessHttpMethod.POST, url, body, TurnControlAccepted.serializer(), BusinessHttpResponse.Json, budget,
    recovery = BusinessRecovery.TurnControl, successStatus = BusinessControlAcceptedStatus,
)
