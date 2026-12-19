package io.github.stream29.kodex.agentstorage.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

private val headLogger = KotlinLogging.logger {}

/** One worker per repository. The queue holds at most one ticket per dirty Agent, including in-flight work. */
public fun CoroutineScope.postgresHeadPublisher(
    publish: suspend (AgentId, TimelineHead) -> Unit,
): (AgentId, TimelineHead) -> Unit {
    val pending = ConcurrentHashMap<AgentId, TimelineHead>()
    val tickets = Channel<AgentId>(Channel.UNLIMITED)
    // A caller using Unconfined must not run the network operation inline in trySend.
    launch(Dispatchers.Default) {
        for (id in tickets) {
            ensureActive()
            val head = pending[id] ?: continue
            try {
                publish(id, head)
            } catch (failure: Exception) {
                ensureActive()
                headLogger.warn(failure) { "Could not publish committed head $head for Agent $id." }
            }
            // A concurrent advance owns this ticket until we put it back at the tail.
            if (!pending.remove(id, head)) tickets.trySend(id)
        }
    }.invokeOnCompletion {
        tickets.cancel()
        pending.clear()
    }
    return { id, head ->
        var enqueue = false
        pending.compute(id) { _, old ->
            enqueue = old == null
            if (old == null || head.revertClock.value > old.revertClock.value ||
                (head.revertClock == old.revertClock && head.headIndex > old.headIndex)
            ) head else old
        }
        if (enqueue && tickets.trySend(id).isFailure) pending.remove(id)
    }
}
