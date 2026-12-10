package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.openai.client.OpenAiAuthenticationUnavailable
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.server.AgentAskDisabled
import io.github.stream29.kodex.rpc.server.AgentHistoryBoundaryInvalid
import io.github.stream29.kodex.rpc.server.AgentImageInputUnsupported
import io.github.stream29.kodex.rpc.server.AgentPendingClearPartiallyCommitted
import io.github.stream29.kodex.rpc.server.AgentProviderFailed
import io.github.stream29.kodex.rpc.server.AgentProviderUnavailable
import io.github.stream29.kodex.rpc.server.AgentTurnBusy
import io.github.stream29.kodex.rpc.server.AgentWorkingDirectoryInvalid
import io.github.stream29.kodex.rpc.server.withAuthenticatedAgentCaller
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SubagentCompletionNoticeFailed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/** Reuse the same domain services after HTTP authentication.
 * A12–A14 are deliberately unregistered here; 07 composes its own real-state/preview routes. */
internal fun CloudBusinessRoutes.registerAgentDomains(
    workspaceService: CloudAgentWorkspaceService? = null,
) {
    agentUnary(A.submit) { p, b ->
        withVerifiedCaller {
            legacy.agent.submit(p.agentId, b.content, b.expectedInvocationId)
        }
    }
    agentUnary(A.cancelRunningTurn) { p, _ -> legacy.agent.cancelRunningTurn(p.agentId) }

    agentUnary(A.spawnSubagent) { _, b ->
        val host = identity.host
        val request = if (host?.agentId == b.source.agentId && b.source.invocationId.isBlank()) {
            b.copy(source = b.source.copy(invocationId = host.invocationId))
        } else b
        legacy.agent.spawnSubagent(request)
    }
    agentUnary(A.completeAgent) { p, b ->
        val defaultInvocation = identity.host?.takeIf { it.agentId == p.agentId }?.invocationId
        legacy.agent.completeAgent(p.agentId, b.expectedInvocationId ?: defaultInvocation)
    }
    agentUnary(A.keepAgentAlive) { p, _ -> legacy.agent.keepAgentAlive(p.agentId) }

    agentUnary(A.getCacheNonce) { p, _ -> legacy.agent.getCacheNonce(p.agentId) }
    agentStream(A.getCacheNonceFlow) { p, _ -> legacy.agent.getCacheNonceFlow(p.agentId) }
    agentUnary(A.getLatestIndex) { p, _ -> legacy.agent.getLatestIndex(p.agentId) }
    agentStream(A.getLatestIndexFlow) { p, _ -> legacy.agent.getLatestIndexFlow(p.agentId) }
    agentUnary(A.countCommitsIn) { p, b ->
        legacy.agent.countCommitsIn(p.agentId, b.cacheNonce, b.fromInclusive, b.toInclusive, b.types)
    }
    agentUnary(A.getFirstCommitsIn) { p, b ->
        legacy.agent.getFirstCommitsIn(p.agentId, b.cacheNonce, b.fromInclusive, b.toInclusive, b.types, b.limit)
    }
    agentUnary(A.getLastCommitsIn) { p, b ->
        legacy.agent.getLastCommitsIn(p.agentId, b.cacheNonce, b.fromInclusive, b.toInclusive, b.types, b.limit)
    }
    agentUnary(A.summarizeWorkIntervals) { p, b ->
        legacy.agent.summarizeWorkIntervals(p.agentId, b.cacheNonce, b.ranges)
    }
    agentUnary(A.reconfigureAgentExecution) { p, b ->
        legacy.agent.reconfigureAgentExecution(p.agentId, b)
    }
    agentUnary(A.renameSession) { p, b ->
        legacy.agent.renameSession(p.agentId, b.name)
    }
    agentUnary(A.getAcpConfigOptions) { p, _ ->
        legacy.agent.getAcpConfigOptions(p.agentId)
    }
    agentStream(A.getAcpConfigOptionsFlow) { p, _ ->
        legacy.agent.getAcpConfigOptionsFlow(p.agentId)
    }
    agentUnary(A.setAcpConfigOption) { p, b ->
        legacy.agent.setAcpConfigOption(p.agentId, b.configId, b.value)
    }
    agentUnary(A.compareAndSetSettings) { p, b -> legacy.agent.compareAndSetSettings(p.agentId, b.expect, b.update) }
    agentUnary(A.revertHistory) { p, b -> legacy.agent.revertHistory(p.agentId, b.untilExclusive, b.expectedCacheNonce) }

    agentUnary(A.submitAskUserAnswer) { p, b -> legacy.agent.submitAskUserAnswer(p.agentId, p.askId, b.response) }
    agentUnary(A.createAskUser) { p, b -> legacy.agent.createAskUser(p.agentId, b.arguments, b.deliveryMode) }
    agentStream(A.awaitAskUserAnswer) { p, _ ->
        kotlinx.coroutines.flow.flow { emit(legacy.agent.awaitAskUserAnswer(p.agentId, p.askId)) }
    }
    agentUnary(A.getPendingSteer) { p, _ -> legacy.agent.getPendingSteer(p.agentId) }
    agentStream(A.getPendingSteerFlow) { p, _ -> legacy.agent.getPendingSteerFlow(p.agentId) }
    agentUnary(A.runWebSearch) { p, b -> legacy.agent.runWebSearch(p.agentId, b.commands) }
    agentUnary(A.generateImage) { p, b -> legacy.agent.generateImage(p.agentId, b.arguments) }

    agentUnary(A.resume) { p, _ -> legacy.agent.resume(p.agentId) }
    agentUnary(A.requestResume) { p, _ -> legacy.agent.requestResume(p.agentId) }
    agentUnary(A.forcedCompact) { p, _ -> legacy.agent.forcedCompact(p.agentId) }
    agentUnary(A.clearPending) { p, _ -> legacy.agent.clearPending(p.agentId) }
    agentUnary(A.getRunningTurn) { p, _ -> legacy.agent.getRunningTurn(p.agentId) }
    agentStream(A.getRunningTurnFlow) { p, _ -> legacy.agent.getRunningTurnFlow(p.agentId) }
    agentUnary(A.submitControl) { p, b ->
        withVerifiedCaller {
            legacy.agent.submitControl(p.agentId, b.command, b.expectedInvocationId)
        }
    }
    agentStream(A.observeControls) { p, _ -> legacy.agent.observeControls(p.agentId) }
    agentUnary(A.getControlResult) { p, _ -> legacy.agent.getControlResult(p.agentId, p.commandId) }
    agentUnary(A.getControlLease) { p, _ -> legacy.agent.getControlLease(p.agentId) }
    agentStream(A.observeControlLease) { p, _ -> legacy.agent.observeControlLease(p.agentId) }
    agentUnary(A.stopTurn) { p, b -> legacy.agent.stopTurn(p.agentId, b.expectedLeaseId) }

    agentUnary(A.getWorkspace) { p, _ ->
        requireNotNull(workspaceService) { "Workspace service is not configured." }.getWorkspace(p.agentId)
    }
    agentUnary(A.compareAndSetWorkspace) { p, b ->
        requireNotNull(workspaceService) { "Workspace service is not configured." }
            .compareAndSetWorkspace(p.agentId, b.expect, b.update)
    }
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
        val mapped = failure.toAgentBusinessFailure(spec.domainErrors)
        if (mapped === failure && spec.recovery == BusinessRecovery.NeverReplay &&
            failure !is CancellationException &&
            failure !is PostgresFailure && failure !is BusinessRejected) {
            throw BusinessRejected(INTERNAL, BusinessEffect.Unknown)
        }
        throw mapped
    }
}

private fun <P, B, R> CloudBusinessRoutes.agentStream(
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
        is AgentNotFound -> AGENT_NOT_FOUND to BusinessEffect.NotApplied
        is AgentNotActive -> AGENT_NOT_ACTIVE to BusinessEffect.NotApplied
        is AgentCompleted -> AGENT_COMPLETED to BusinessEffect.NotApplied
        is AgentAskDisabled -> ASK_DISABLED to BusinessEffect.NotApplied
        is AskAnswerRejected -> (if (alreadyAnswered) ASK_ALREADY_ANSWERED else ASK_NOT_FOUND) to BusinessEffect.NotApplied
        is CacheNonceMismatch -> CACHE_NONCE_MISMATCH to BusinessEffect.NotApplied
        is AgentWorkingDirectoryInvalid -> INVALID_ENVIRONMENT_OR_DIRECTORY to BusinessEffect.NotApplied
        is AgentHistoryBoundaryInvalid -> INVALID_HISTORY_BOUNDARY to BusinessEffect.NotApplied
        is AgentTurnBusy, is ConcurrentAgentRuntimeResumeException -> TURN_BUSY to BusinessEffect.NotApplied
        is AgentImageInputUnsupported -> UNSUPPORTED_IMAGE_INPUT to BusinessEffect.NotApplied
        is AgentProviderUnavailable -> PROVIDER_UNAVAILABLE to null
        is OpenAiAuthenticationUnavailable -> PROVIDER_UNAVAILABLE to BusinessEffect.NotApplied
        is AgentProviderFailed, is OpenAiResponseResultException -> PROVIDER_FAILED to null
        is AgentRunFailureReported -> AGENT_RUN_FAILURE_REPORTED to BusinessEffect.Accepted
        is SubagentCompletionNoticeFailed -> SUBAGENT_NOTICE_FAILED to BusinessEffect.Partial
        is AgentPendingClearPartiallyCommitted -> return BusinessRejected(INTERNAL, BusinessEffect.Partial)
        else -> return this
    }
    return if (code in allowed) BusinessRejected(code, effect) else this
}
