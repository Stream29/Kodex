package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.provider.AgentImageInputUnsupported
import io.github.stream29.kodex.provider.AgentProviderFailed

import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.AgentHistoryBoundaryInvalid
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.AgentPendingClearPartiallyCommitted
import io.github.stream29.kodex.agentsession.AgentProviderUnavailable
import io.github.stream29.kodex.agentsession.AgentTurnBusy
import io.github.stream29.kodex.agentsession.AgentWorkingDirectoryInvalid
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/** Wire the durable Agent services, history and ACP routes. */
internal fun CloudBusinessRoutes.registerAgentDomains(
    agent: AgentControlOperations,
    sessions: SessionOperations,
    asks: AskOperations,
) {

    agentUnary(A.snapshot) { p, query ->
        requireProjectionOperator()
        agent.snapshot(p.agentId, query)
    }
    agentUnary(A.history) { p, query ->
        requireProjectionOperator()
        agent.history(p.agentId, query)
    }
    registerStatelessAgentSubscriptions(agent)

    agentUnary(S.submit) { p, b -> withVerifiedCaller { agent.submit(p.agentId, b) } }
    agentUnary(S.submitAskUserAnswer) { p, b -> withVerifiedCaller { asks.submitAskUserAnswer(p.agentId, p.askId, b.expectedEpoch, b.response) } }
    agentUnary(S.resume) { p, b -> agent.resume(p.agentId, b) }
    agentUnary(S.compact) { p, b -> agent.compact(p.agentId, b) }
    agentUnary(S.switchLlm) { p, b -> agent.switchLlm(p.agentId, b) }
    agentUnary(S.revertTo) { p, b -> agent.revertTo(p.agentId, b) }
    agentUnary(S.clearPending) { p, b -> agent.clearPending(p.agentId, b) }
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
    val mapped = toAgentBusinessFailure(allowed)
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
internal fun Throwable.toAgentBusinessFailure(allowed: Set<BusinessErrorCode>): Throwable {
    val (code, effect) = when (this) {
        is AgentNotFound, is AgentNotActive -> AGENT_NOT_FOUND to BusinessEffect.NotApplied
        is SessionNotFound -> SESSION_NOT_FOUND to BusinessEffect.NotApplied
        is AgentOperationRejected -> this.code to BusinessEffect.NotApplied
        is AskAnswerRejected -> when {
            alreadyAnswered -> ASK_ALREADY_ANSWERED
            alreadyCancelled -> ASK_ALREADY_CANCELLED
            else -> ASK_NOT_FOUND
        } to BusinessEffect.NotApplied
        is AskUserEntryNotFound -> ASK_NOT_FOUND to BusinessEffect.NotApplied
        is AskUserAlreadyAnswered -> ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        is AskUserAlreadyCancelled -> ASK_ALREADY_CANCELLED to BusinessEffect.NotApplied
        is DynamicEventException -> if (this.code == DynamicEventErrorCode.GenerationExhausted) {
            GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        } else {
            return this
        }
        is RevertClockMismatchException -> (
            if (CACHE_NONCE_MISMATCH in allowed) CACHE_NONCE_MISMATCH else REVERT_CLOCK_MISMATCH
        ) to BusinessEffect.NotApplied
        is CacheNonceMismatch -> CACHE_NONCE_MISMATCH to BusinessEffect.NotApplied
        is AgentWorkingDirectoryInvalid -> INVALID_ENVIRONMENT_OR_DIRECTORY to BusinessEffect.NotApplied
        is AgentHistoryBoundaryInvalid, is InvalidHistoryBoundaryException -> INVALID_HISTORY_BOUNDARY to BusinessEffect.NotApplied
        is AgentTurnBusy -> TURN_BUSY to BusinessEffect.NotApplied
        is AgentImageInputUnsupported -> UNSUPPORTED_IMAGE_INPUT to BusinessEffect.NotApplied
        is AgentProviderUnavailable -> PROVIDER_UNAVAILABLE to null
        is AgentProviderFailed, is OpenAiResponseResultException -> PROVIDER_FAILED to null
        is AgentRunFailureReported -> AGENT_RUN_FAILURE_REPORTED to BusinessEffect.Accepted
        is AgentPendingClearPartiallyCommitted -> return BusinessRejected(INTERNAL, BusinessEffect.Partial, cause = this)
        else -> return this
    }
    return if (code in allowed || code == INVALID_REQUEST || code == UNAVAILABLE || code == GENERATION_EXHAUSTED) {
        BusinessRejected(code, effect, cause = this)
    } else {
        this
    }
}
