package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.time.Duration.Companion.seconds

/** Read side of the cloud streaming store. It owns flow identity, retention, and cursor validation. */
public fun interface StreamingContentReader {
    public fun follow(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame>
}

/** Wake live readers after a durable write, without reporting a failed write if the wakeup fails. */
internal suspend fun TurnStore.publishDurableHead(agentId: AgentId, storage: KodexAgentStorage) {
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
    @OptIn(ExperimentalCoroutinesApi::class)
    fun head(agentId: AgentId): Flow<TimelineHead> = flow {
        val storage = access.storage(agentId)
        val refresh = flow {
            while (true) {
                emit(Unit)
                // Also reconcile out-of-band PG writes (AskUser, lifecycle) and missed Redis signals.
                delay(2.seconds)
            }
        }
        emitAll(merge(turns.subscribeHead(agentId).map { Unit }, refresh).conflate()
            .map { storage.currentHead() }
            .distinctUntilChanged())
    }

    fun turnState(agentId: AgentId) = observe(agentId) { turns.subscribeTurnState(agentId) }
    // A52 exposes the public queue shape, not the completion transaction's cleanup authorization.
    fun controls(agentId: AgentId) = observe(agentId) {
        turns.subscribeControls(agentId).map { snapshot ->
            snapshot.copy(commands = snapshot.commands.map { control ->
                if (control is TurnControl.ClearPending) control.copy(
                    completedByTerminalId = null,
                    fromCompletion = false,
                    allowedPendingKeys = null,
                    completionHeadIndex = null,
                ) else control
            })
        }
    }
    fun errors(agentId: AgentId) = observe(agentId) { turns.subscribeTurnErrors(agentId) }
    fun content(agentId: AgentId, cursor: StreamingCursor) = observe(agentId) { streaming.follow(agentId, cursor) }

    private fun <T> observe(agentId: AgentId, source: () -> Flow<T>): Flow<T> = flow {
        access.record(agentId)
        emitAll(source())
    }
}
