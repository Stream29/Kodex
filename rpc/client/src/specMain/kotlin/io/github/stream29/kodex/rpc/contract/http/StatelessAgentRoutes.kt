package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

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

/**
 * JSON POST with a 202 success status, which the old BusinessHttpResponse enum cannot
 * express. Keep it separate from the legacy route registry until the transport cutover.
 */
public class TurnControlRoute<P, B> internal constructor(
    private val operation: BusinessOperation,
    public val url: BusinessUrl<P>,
    public val requestSerializer: KSerializer<B>,
    public val budget: BusinessBudget,
) {
    public val family: BusinessFamily get() = operation.family
    public val id: String get() = operation.id
    public val relativePath: String get() = operation.path
    public val pathTemplate: String get() = BusinessHttpPrefix + relativePath
    public val scope: BusinessScope get() = operation.scope
    public val businessMethod: String get() = operation.businessMethod
    public val domainErrors: Set<BusinessErrorCode> get() = operation.errors
    public val method: BusinessHttpMethod get() = BusinessHttpMethod.POST
    public val status: Int get() = BusinessControlAcceptedStatus
    public val responseSerializer: KSerializer<TurnControlAccepted> get() = TurnControlAccepted.serializer()
}

/**
 * New and replacement routes only. T20 installs these instead of matching legacy paths,
 * not alongside them. Preserve A01/G45/G55/G56/A19 entity receipts and the independent
 * A41/G89/G30/G36/G71/G73/G87 subscription routes.
 */
public object StatelessAgentRoutes {
    public val head: BusinessHttpRoute<BusinessParameters.Agent, Unit, TimelineHead> =
        agent("A55", "getHead", "/history/head", BusinessScope.PersistentAgent)
            .get(agentUrl, TimelineHead.serializer(), BusinessBudget.Q)

    public val stateAt: BusinessHttpRoute<AgentStatePosition, Unit, AgentStateSnapshot> =
        agent("A56", "getStateAt", "/history/state", BusinessScope.HistoryWindow,
            REVERT_CLOCK_MISMATCH, INVALID_HISTORY_BOUNDARY)
            .get(statePositionUrl, AgentStateSnapshot.serializer(), BusinessBudget.QX)

    public val headChanges: BusinessHttpRoute<BusinessParameters.Agent, Unit, TimelineHead> =
        agent("A50", "observeHead", "/history/head/changes", BusinessScope.PersistentAgent)
            .watch(agentUrl, TimelineHead.serializer())

    public val turnState: BusinessHttpRoute<BusinessParameters.Agent, Unit, TurnState> =
        agent("A51", "observeTurnState", "/turn/state/changes", BusinessScope.CurrentTurn)
            .watch(agentUrl, TurnState.serializer())

    public val controlsSnapshot: BusinessHttpRoute<BusinessParameters.Agent, Unit, ControlsSnapshot> =
        agent("A52", "observeControlsSnapshot", "/controls/changes", BusinessScope.CurrentTurn)
            .watch(agentUrl, ControlsSnapshot.serializer())

    /** Ordered JSON frames inside the existing SSE snapshot envelope; never auto-replay the request. */
    public val streamingContent: BusinessHttpRoute<BusinessParameters.Agent, StreamingCursor, StreamingContentFrame> =
        agent("A53", "observeStreamingContent", "/streaming-content", BusinessScope.ActiveOutput,
            STREAM_NOT_CURRENT, STREAM_NOT_RETAINED, OFFSET_OUT_OF_RANGE)
            .post(agentUrl, StreamingCursor.serializer(), StreamingContentFrame.serializer(), BusinessBudget.S,
                recovery = BusinessRecovery.FiniteStream, response = BusinessHttpResponse.Snapshot)

    /** A live tap, with no initial value, read history or conflation. */
    public val turnErrors: BusinessHttpRoute<BusinessParameters.Agent, Unit, TurnError> =
        agent("A54", "observeTurnErrors", "/turn/errors", BusinessScope.CurrentTurn)
            .watch(agentUrl, TurnError.serializer(), BusinessRecovery.FiniteStream)

    public val subscriptions: List<BusinessHttpRoute<*, *, *>> =
        listOf(headChanges, turnState, controlsSnapshot, streamingContent, turnErrors)

    public val submit: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.Submit> =
        agent("A57", "submit", "/messages", BusinessScope.AgentInvocation, CONTROL_PAYLOAD_CONFLICT)
            .accept(agentUrl, TurnControlRequests.Submit.serializer(), BusinessBudget.WX)

    /** Typed durable AskUser answer (moved out of TurnControlRoute; fenced by expectedEpoch, returns persisted entry). */
    public val submitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, BusinessRequests.SubmitAnswer, AskUserEntry> =
        agent(
            "A58",
            "submitAskUserAnswer",
            "/asks/{askId}/answer",
            BusinessScope.Ask,
            ASK_NOT_FOUND,
            ASK_ALREADY_ANSWERED,
            ASK_ALREADY_CANCELLED,
            REVERT_CLOCK_MISMATCH,
            GENERATION_EXHAUSTED,
        ).post(askUrl, BusinessRequests.SubmitAnswer.serializer(), AskUserEntry.serializer(), BusinessBudget.WX)

    public val resume: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch> =
        turnControl("A59", "resume", "/turn/resume").accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val compact: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch> =
        turnControl("A60", "compact", "/turn/compact").accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val switchLlm: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.SwitchLlm> =
        turnControl("A61", "switchLlm", "/execution/reconfigure")
            .accept(agentUrl, TurnControlRequests.SwitchLlm.serializer(), BusinessBudget.WX)

    public val revertTo: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.RevertTo> =
        turnControl("A62", "revertTo", "/history/revert").accept(agentUrl, TurnControlRequests.RevertTo.serializer())

    public val clearPending: TurnControlRoute<BusinessParameters.Agent, TurnControlRequests.AtEpoch> =
        turnControl("A63", "clearPending", "/pending-tools/clear")
            .accept(agentUrl, TurnControlRequests.AtEpoch.serializer())

    public val controls: List<TurnControlRoute<*, *>> =
        listOf(submit, resume, compact, switchLlm, revertTo, clearPending)

    /** Subagent-only completion; root Sessions are rejected with [BusinessErrorCode.INVALID_REQUEST]. */
    public val completeAgent: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CompleteAgent, AgentCompletionReceipt> =
        agent("A64", "completeAgent", "/complete", BusinessScope.AgentInvocation, INVALID_REQUEST)
            .post(agentUrl, BusinessRequests.CompleteAgent.serializer(), AgentCompletionReceipt.serializer(), BusinessBudget.W)

    public val stop: BusinessHttpRoute<BusinessParameters.Agent, AgentControlStopRequest, StopResult> =
        agent("A65", "stop", "/controls/stop", BusinessScope.CurrentTurn)
            .post(agentUrl, AgentControlStopRequest.serializer(), StopResult.serializer(), BusinessBudget.W)

    /** Subagent-only reopen; root Sessions are rejected with [BusinessErrorCode.INVALID_REQUEST]. */
    public val reopenAgent: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentReopenReceipt> =
        agent("A66", "reopenAgent", "/reopen", BusinessScope.PersistentAgent, INVALID_REQUEST)
            .post(agentUrl, AgentReopenReceipt.serializer(), BusinessBudget.W)

    public val routes: List<BusinessHttpRoute<*, *, *>> =
        listOf(head, stateAt, submitAskUserAnswer, completeAgent, stop, reopenAgent) + subscriptions
}

private val statePositionUrl = BusinessUrl(
    AgentStatePosition.serializer(),
    path = agentUrl.path,
    query = listOf(BusinessUrlField("revertClock", BusinessToken.Long), BusinessUrlField("commitIndex", BusinessToken.Int)),
)

private fun agent(
    id: String,
    method: String,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(
    BusinessFamily.Agent, id, method, "/agents/{agentId}$path", scope, setOf(AGENT_NOT_FOUND, *errors), legacy = null,
)

private fun turnControl(id: String, method: String, path: String): BusinessOperation =
    agent(id, method, path, BusinessScope.PersistentAgent, CONTROL_PAYLOAD_CONFLICT)

private fun <P, B> BusinessOperation.accept(
    url: BusinessUrl<P>, body: KSerializer<B>, budget: BusinessBudget = BusinessBudget.W,
): TurnControlRoute<P, B> = TurnControlRoute(this, url, body, budget)
