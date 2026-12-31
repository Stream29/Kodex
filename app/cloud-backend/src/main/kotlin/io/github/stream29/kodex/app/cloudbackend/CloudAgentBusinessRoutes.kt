package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters

import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

internal suspend fun PostgresDatabase.requireAgentOwner(
    agentId: AgentId,
    action: AgentAction,
    missing: BusinessErrorCode = AGENT_NOT_FOUND,
): UserContext = (reviewAgentTarget(agentId, action) as? AgentAccessDecision.Allowed)?.owner ?: rejectBusiness(missing)

internal suspend fun PostgresDatabase.requireBusinessTarget(parameters: Any?, action: AgentAction) {
    when (parameters) {
        is BusinessParameters.Agent -> requireAgentOwner(parameters.agentId, action)
        is BusinessParameters.Ask -> requireAgentOwner(parameters.agentId, AgentAction.Ask)
        is BusinessParameters.Root -> requireAgentOwner(parameters.rootAgentId, action, SESSION_NOT_FOUND)
    }
}

/** Wire the durable Agent services, history, current context sources and ACP routes. */
internal fun CloudBusinessRoutes.registerAgentDomains(
    agent: AgentControlOperations,
    sessions: SessionOperations,
    asks: AskOperations,
    contextSources: ContextSourcesService,
) {

    agentUnary(A.snapshot) { p, query ->
        requireProjectionOperator()
        agent.snapshot(p.agentId, query)
    }
    agentUnary(A.history) { p, query ->
        requireProjectionOperator()
        agent.history(p.agentId, query)
    }
    agentUnary(A.contextSources) { p, query ->
        requireProjectionOperator()
        contextSources.handle(p.agentId, query) { call -> daemon(call) }
    }
    registerStatelessAgentSubscriptions(agent)

    agentUnary(S.submit) { p, b -> withVerifiedCaller { agent.submit(p.agentId, b) } }
    agentUnary(S.submitAskUserAnswer) { p, b -> withVerifiedCaller { asks.submitAskUserAnswer(p.agentId, p.askId, b.expectedRevertClock, b.response) } }
    agentUnary(S.resume) { p, b -> agent.resume(p.agentId, b) }
    agentUnary(S.compact) { p, b -> agent.compact(p.agentId, b) }
    agentUnary(S.compactResult) { p, b -> agent.compactResult(p.agentId, b) }
    agentUnary(S.switchLlm) { p, b -> agent.switchLlm(p.agentId, b) }
    agentUnary(S.revertTo) { p, b -> agent.revertTo(p.agentId, b) }
    agentUnary(S.stop) { p, b -> agent.stop(p.agentId, b) }

    agentUnary(A.renameAgent) { p, b -> sessions.renameAgent(p.agentId, b.name) }
}

private suspend fun <T> CloudBusinessCall.withVerifiedCaller(block: suspend () -> T): T {
    val host = identity.host ?: return block()
    return withAuthenticatedAgentCaller(host.agentId, host.invocationId, block)
}

private fun <P, B, R> CloudBusinessRoutes.agentUnary(
    spec: BusinessHttpRoute<P, B, R>,
    handle: suspend CloudBusinessCall.(P, B) -> R,
) = unary(spec) { p, b ->
    try {
        handle(p, b)
    } catch (failure: Exception) {
        val command = spec.recovery == BusinessRecovery.NeverReplay || spec.recovery == BusinessRecovery.TurnControl
        throw failure.toAgentUnaryFailure(spec.domainErrors, command)
    }
}

private fun Exception.toAgentUnaryFailure(allowed: Set<BusinessErrorCode>, command: Boolean): Throwable {
    val mapped = toAgentBusinessFailure(allowed, command)
    return if (mapped === this && command &&
        this !is CancellationException && this !is PostgresFailure && this !is BusinessRejected) {
        BusinessRejected(INTERNAL, BusinessEffect.Unknown, cause = this)
    } else mapped
}

internal fun <P, B, R> CloudBusinessRoutes.agentStream(
    spec: BusinessHttpRoute<P, B, R>,
    open: CloudBusinessCall.(P, B) -> Flow<R>,
) = stream(spec) { p, b ->
    try {
        open(p, b).catch { throw it.toAgentBusinessFailure(spec.domainErrors) }
    } catch (failure: Exception) {
        throw failure.toAgentBusinessFailure(spec.domainErrors)
    }
}

/** Only typed, domain-proven facts cross the wire. Cancellation and opaque failures stay opaque. */
internal fun Throwable.toAgentBusinessFailure(allowed: Set<BusinessErrorCode>, command: Boolean = false): Throwable {
    val (code, effect) = when (this) {
        is AgentNotFound, is AgentNotActive -> AGENT_NOT_FOUND to BusinessEffect.NotApplied
        is SessionNotFound -> SESSION_NOT_FOUND to BusinessEffect.NotApplied
        is AgentOperationRejected -> toBusinessRejected().code to BusinessEffect.NotApplied
        is AskUserUnavailable -> ASK_UNAVAILABLE to BusinessEffect.NotApplied
        is AskUserAlreadyAnswered -> ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        is DynamicEventException -> if (this.code == DynamicEventErrorCode.GenerationExhausted) {
            GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        } else {
            return this
        }
        is RevertClockMismatchException -> REVERT_CLOCK_MISMATCH to BusinessEffect.NotApplied
        is InvalidHistoryBoundaryException -> INVALID_HISTORY_BOUNDARY to BusinessEffect.NotApplied
        is AgentRunFailureReported -> AGENT_RUN_FAILURE_REPORTED to BusinessEffect.Accepted
        else -> return normalizeRejection()
    }
    return if (code in allowed || code == INVALID_REQUEST || code == UNAVAILABLE || code == GENERATION_EXHAUSTED) {
        val diagnostic = if (this is AgentOperationRejected && code == INVALID_REQUEST) message else null
        BusinessRejected(code, effect, message = diagnostic, cause = this)
    } else if (this is AgentOperationRejected) {
        // Prevent downstream normalizeRejection() from re-exposing a route-disallowed AgentOperationRejected code.
        BusinessRejected(INTERNAL, if (command) BusinessEffect.Unknown else null, cause = this)
    } else {
        this
    }
}
