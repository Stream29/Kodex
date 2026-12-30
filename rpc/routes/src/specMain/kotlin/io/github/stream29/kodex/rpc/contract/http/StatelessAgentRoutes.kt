package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SwitchResult
import io.github.stream29.kodex.rpc.models.SwitchResultQuery
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.serialization.KSerializer
import kotlin.reflect.KFunction

/** Session-kernel operations registered through [AgentBusinessRoutes.all]. */
public object StatelessAgentRoutes {
    public val headChanges: BusinessHttpRoute<BusinessParameters.Agent, Unit, TimelineHead> =
        agent("A50", AgentBusiness::observeHead, "/history/head/changes", BusinessScope.LiveAgent)
            .watch(agentUrl, TimelineHead.serializer())

    public val turnState: BusinessHttpRoute<BusinessParameters.Agent, Unit, TurnState> =
        agent("A51", AgentBusiness::observeTurnState, "/turn/state/changes", BusinessScope.LiveAgent)
            .watch(agentUrl, TurnState.serializer())

    public val controlsSnapshot: BusinessHttpRoute<BusinessParameters.Agent, Unit, ControlsSnapshot> =
        agent("A52", AgentBusiness::observeControlsSnapshot, "/controls/changes", BusinessScope.LiveAgent)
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

    /** Returns the entry persisted under the supplied revert clock, not a command acceptance. */
    public val submitAskUserAnswer: BusinessHttpRoute<BusinessParameters.Ask, BusinessRequests.SubmitAnswer, AskUserEntry> =
        agent(
            "A58",
            AgentBusiness::submitAskUserAnswer,
            "/asks/{askId}/answer",
            BusinessScope.Ask,
            FORBIDDEN,
            ASK_UNAVAILABLE,
            ASK_ALREADY_ANSWERED,
            REVERT_CLOCK_MISMATCH,
            GENERATION_EXHAUSTED,
        ).post(askUrl, BusinessRequests.SubmitAnswer.serializer(), AskUserEntry.serializer(), BusinessBudget.WX)

    public val resume: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.AtRevertClock, TurnControlAccepted> =
        turnControl("A59", AgentBusiness::resume, "/turn/resume").accept(agentUrl, TurnControlRequests.AtRevertClock.serializer())

    public val compact: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.Compact, TurnControlAccepted> =
        turnControl("A60", AgentBusiness::compact, "/turn/compact").accept(agentUrl, TurnControlRequests.Compact.serializer())

    /** Read-only outcome lookup for a manual [compact] command; never dispatches or retries control. */
    public val compactResult: BusinessHttpRoute<BusinessParameters.Agent, CompactResultQuery, CompactResult> =
        agent("A71", AgentBusiness::compactResult, "/turn/compact/result", BusinessScope.HistoryWindow)
            .post(
                agentUrl,
                CompactResultQuery.serializer(),
                CompactResult.serializer(),
                BusinessBudget.Q,
                recovery = BusinessRecovery.RetrySameQuery,
            )

    public val switchLlm: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.SwitchLlm, TurnControlAccepted> =
        agent("A61", AgentBusiness::switchLlm, "/execution/reconfigure", BusinessScope.AgentConfiguration, CONTROL_PAYLOAD_CONFLICT)
            .accept(agentUrl, TurnControlRequests.SwitchLlm.serializer(), BusinessBudget.WX)

    /** Read-only outcome lookup for a [switchLlm] command; never dispatches or retries control. */
    public val switchResult: BusinessHttpRoute<BusinessParameters.Agent, SwitchResultQuery, SwitchResult> =
        agent("A70", AgentBusiness::switchResult, "/execution/reconfigure/result", BusinessScope.AgentConfiguration, REVERT_CLOCK_MISMATCH)
            .post(
                agentUrl,
                SwitchResultQuery.serializer(),
                SwitchResult.serializer(),
                BusinessBudget.Q,
                recovery = BusinessRecovery.RetrySameQuery,
            )

    public val revertTo: BusinessHttpRoute<BusinessParameters.Agent, TurnControlRequests.RevertTo, TurnControlAccepted> =
        turnControl("A62", AgentBusiness::revertTo, "/history/revert").accept(agentUrl, TurnControlRequests.RevertTo.serializer())


    public val controls: List<BusinessHttpRoute<*, *, TurnControlAccepted>> =
        listOf(submit, resume, compact, switchLlm, revertTo)

    public val stop: BusinessHttpRoute<BusinessParameters.Agent, AgentControlStopRequest, StopResult> =
        agent("A65", AgentBusiness::stop, "/controls/stop", BusinessScope.CurrentTurn)
            .post(agentUrl, AgentControlStopRequest.serializer(), StopResult.serializer(), BusinessBudget.W)

    public val routes: List<BusinessHttpRoute<*, *, *>> =
        listOf(submitAskUserAnswer, compactResult, switchResult, stop) + subscriptions + controls
}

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
