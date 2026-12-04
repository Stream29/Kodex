package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessCaller
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.server.ActiveTextRuntime
import io.github.stream29.kodex.rpc.server.BackendServices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Registers the FHP-07 active state and append-only UTF-8 text routes (`A12`–`A14`)
 * onto [CloudBusinessRoutes] and binds [activeTextStore] as the runtime's text sink.
 */
internal fun CloudBusinessRoutes.registerActiveTextDomains(
    services: BackendServices,
    activeTextStore: RedisActiveTextStore,
) {
    val activeRuntime = services.runtime as? ActiveTextRuntime
        ?: error("BackendServices.runtime must implement ActiveTextRuntime")
    registerActiveTextDomains(activeRuntime, activeTextStore)
}

internal fun CloudBusinessRoutes.registerActiveTextDomains(
    activeRuntime: ActiveTextRuntime,
    activeTextStore: RedisActiveTextStore,
) {
    activeRuntime.attachActiveTextSink(activeTextStore)

    unary(A.getState) { p, _ ->
        try {
            if (identity.caller == BusinessCaller.AgentCli && identity.credential?.verify?.invoke() != true) {
                throw BusinessRejected(UNAUTHENTICATED, BusinessEffect.NotApplied)
            }
            activeRuntime.getStateSnapshot(p.agentId)
        } catch (failure: Exception) {
            throw failure.toAgentBusinessFailure(A.getState.domainErrors)
        }
    }

    stream(A.getStateFlow) { p, _ ->
        try {
            activeRuntime.getStateSnapshotFlow(p.agentId)
                .catch { throw it.toAgentBusinessFailure(A.getStateFlow.domainErrors) }
        } catch (failure: Exception) {
            throw failure.toAgentBusinessFailure(A.getStateFlow.domainErrors)
        }
    }

    stream(A.followText) { p, _ ->
        val initial = try {
            activeRuntime.getStateSnapshot(p.agentId)
        } catch (failure: Exception) {
            throw failure.toAgentBusinessFailure(A.followText.domainErrors)
        }
        if (!initial.matchesTextPart(p.nonce, p.textKey)) {
            throw BusinessRejected(OUTPUT_NOT_CURRENT)
        }
        when (activeTextStore.validateCursor(p.agentId, p.nonce, p.textKey, p.offset)) {
            RedisActiveTextStore.CursorValidation.Valid -> Unit
            RedisActiveTextStore.CursorValidation.NotRetained -> {
                val rechecked = runCatching { activeRuntime.getStateSnapshot(p.agentId) }.getOrNull()
                if (rechecked?.matchesTextPart(p.nonce, p.textKey) != true) {
                    throw BusinessRejected(OUTPUT_NOT_CURRENT)
                }
                throw BusinessRejected(OUTPUT_NOT_RETAINED)
            }
            RedisActiveTextStore.CursorValidation.OffsetOutOfRange ->
                throw BusinessRejected(OFFSET_OUT_OF_RANGE)
            RedisActiveTextStore.CursorValidation.OffsetNotUtf8Boundary ->
                throw BusinessRejected(OFFSET_NOT_UTF8_BOUNDARY)
        }
        followCurrentPart(activeRuntime, activeTextStore, p.agentId, p.nonce, p.textKey, p.offset)
    }
}

private fun followCurrentPart(
    activeRuntime: ActiveTextRuntime,
    activeTextStore: RedisActiveTextStore,
    agentId: io.github.stream29.kodex.agentstorage.cleanmodels.AgentId,
    nonce: Long,
    textKey: TextKey,
    offset: UInt,
): Flow<String> = flow {
    val detached = CompletableDeferred<Throwable>()
    coroutineScope {
        val stateWatcher = launch {
            try {
                activeRuntime.getStateSnapshotFlow(agentId).collect { snapshot ->
                    if (!snapshot.matchesTextPart(nonce, textKey)) {
                        detached.complete(BusinessRejected(OUTPUT_NOT_CURRENT))
                        throw CancellationException("Output identity no longer current")
                    }
                }
                detached.complete(BusinessRejected(AGENT_NOT_ACTIVE))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val mapped = failure.toAgentBusinessFailure(A.followText.domainErrors)
                detached.complete(mapped)
            }
        }
        try {
            activeTextStore.follow(
                agentId = agentId,
                nonce = nonce,
                textKey = textKey,
                startOffset = offset,
                detached = detached,
                isStillCurrent = {
                    val snapshot = try {
                        activeRuntime.getStateSnapshot(agentId)
                    } catch (failure: Exception) {
                        val mapped = failure.toAgentBusinessFailure(A.followText.domainErrors)
                        detached.complete(mapped)
                        return@follow false
                    }
                    snapshot.matchesTextPart(nonce, textKey)
                },
            ).collect { chunk ->
                emit(chunk)
            }
        } finally {
            stateWatcher.cancel()
        }
    }
}

private fun AgentStateSnapshot.matchesTextPart(nonce: Long, textKey: TextKey): Boolean =
    this is AgentStateSnapshot.ActiveOutput &&
        this.nonce == nonce &&
        this.parts.any { it is OutputPart.Text && it.textKey == textKey }
