package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnNotAdmittedException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Wake live readers after a durable write, without reporting a failed write if the wakeup fails. */
internal suspend fun TimelineHeadBus.publishDurableHead(agentId: AgentId, storage: KodexAgentStorage) {
    try {
        publishHead(agentId, storage.currentHead())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AgentEffectsLogger.warn(failure) { "Could not publish the durable head for Agent $agentId." }
    }
}

internal class RuntimeStreams(
    private val access: AgentAccess,
    private val turns: TurnStore,
    private val streaming: StreamingContentReader,
) {
    fun head(agentId: AgentId, acp: AcpBridgeRegistry?): Flow<TimelineHead> = channelFlow {
        val storage = access.storage(agentId, AgentAction.Personal)
        val heads = turns.headInvalidations(agentId).durableHeads { storage.currentHead() }
        if (acp == null) return@channelFlow heads.collect { send(it) }
        heads.map { head ->
            send(head)
            val key = storage.getSettingsAtOrNull(head.headIndex.coerceAtLeast(0))?.acpBridgeKey(agentId)
            head.revertClock to key
        }.distinctUntilChanged().collectLatest { (_, key) ->
            // Reassert the durable head on attachment and option changes, without creating a commit.
            if (key != null) acp.observeConfigOptions(key).conflate().collect { send(storage.currentHead()) }
        }
    }

    fun turnState(agentId: AgentId): Flow<TurnState> = observe(agentId) { turns.subscribeTurnState(agentId) }
    fun controls(agentId: AgentId): Flow<ControlsSnapshot> = observe(agentId) {
        turns.subscribeControls(agentId).catch { failure ->
            when (failure) {
                is TurnAgentDeletedException -> throw AgentNotFound(failure)
                is TurnNotAdmittedException -> throw AgentOperationRejected(
                    SessionRejectionReason.UNAVAILABLE,
                    failure.message ?: "Controls stream is unavailable.",
                ).apply { initCause(failure) }
                else -> throw failure
            }
        }
    }
    fun content(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> =
        observe(agentId) { streaming.follow(agentId, cursor) }

    private fun <T> observe(agentId: AgentId, source: () -> Flow<T>): Flow<T> = flow {
        access.requireStreamOwner(agentId)
        emitAll(source())
    }
}

/** Subscription readiness, reconnects and writes invalidate the durable head, even with no Redis snapshot. */
internal fun Flow<Unit>.withPeriodicReconcile(interval: Duration = 30.seconds): Flow<Unit> {
    if (interval.isInfinite()) return conflate()
    val reconcile = flow {
        while (true) {
            // Repair missed publications and out-of-band writes.
            delay(interval)
            emit(Unit)
        }
    }
    return merge(this, reconcile).conflate()
}

internal fun Flow<Unit>.durableHeads(read: suspend () -> TimelineHead): Flow<TimelineHead> =
    withPeriodicReconcile().map { read() }.distinctUntilChanged()
