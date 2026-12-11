package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.UUID
import kotlin.time.Clock

internal fun stoppedEdge(agentId: AgentId, turnClock: TurnClock): String =
    "agent:${agentId.value}:turn:${turnClock.value}:stopped"

/** Registers each pending call's first-winner select; there is no local waiter after the turn. */
internal class TurnAwaitEvents(
    private val agentId: AgentId,
    private val router: EventRouter,
    private val lifecycle: AwaitLifecycleObserver?,
    private val terminals: () -> UnifiedExecClient,
    private val clock: Clock,
) {
    suspend fun resolve(host: RuntimeProviderHost, pending: List<PendingAwait>): Boolean {
        val frontier = host.currentFrontier()
        var completed = false
        for (call in pending) {
            host.requireActiveTurn()
            val stopped = call.arguments.events.filterIsInstance<AwaitEventInput.AgentStopped>()
            val invalid = when {
                stopped.any { it.agentId == agentId.value } -> "An Agent cannot await its own stop."
                call.arguments.events.any { it is AwaitEventInput.TerminalExited && it.terminalId == null } ->
                    "Awaiting terminal exit requires an opaque terminal ID."
                else -> null
            }
            if (invalid != null) {
                host.settlePending(call, call.completed(StableAwaitEventResult.Failure(invalid)))
                completed = true
                continue
            }
            val terminalIds = call.arguments.terminalIds
            val singleTerminal = terminalIds.singleOrNull()
                ?.takeIf { call.arguments.events.all { event -> event is AwaitEventInput.TerminalExited } }
            if (singleTerminal != null) {
                val settled = terminalLevel(terminalIds) ?: StableAwaitEventResult.Failure(
                    "Awaiting only terminal ${singleTerminal.value} can wait indefinitely. Add a timeout event.",
                )
                host.settlePending(call, call.completed(settled))
                completed = true
                continue
            }
            val target = AwaitTarget(agentId, frontier.revertClock, call.callId)
            val groupId = UUID.nameUUIDFromBytes(
                "${agentId.value}:${frontier.revertClock.value}:${call.callId}".encodeToByteArray(),
            ).toString()
            val terminalsByKey = terminalIds.associateBy { "terminal:${it.value}:exited" }
            val stopLevels = stopped.associateWith { lifecycle?.agent(AgentId(it.agentId)) }
            val keys = terminalsByKey.keys + stopLevels.mapNotNull { (event, level) ->
                level?.let { stoppedEdge(AgentId(event.agentId), it.turnClock) }
            }
            // Direct user/AskUser/schedule wakes already enqueue work in the Agent's FIFO.
            // They need no second producer; use a private key only when the select has no edge or timeout.
            val selection = router.await(EventSelectionRequest(
                groupId, keys.ifEmpty {
                    if (call.timeoutAt == null) setOf("agent:${agentId.value}:await:$groupId:steer") else emptySet()
                },
                call.timeoutAt, target,
            ))
            val result = when (selection) {
                EventSelection.Cancelled -> StableAwaitEventResult.Failure("Await registration was cancelled.")
                EventSelection.Won.Timeout -> success(timedOut = true)
                is EventSelection.Won.Event -> terminalsByKey[selection.key]?.let { terminal ->
                    val payload = selection.payload as? JsonObject
                    val status = when ((payload?.get("status") as? JsonPrimitive)?.content?.lowercase()) {
                        "disconnected" -> AwaitEventTrigger.TerminalExited.Status.Disconnected
                        else -> AwaitEventTrigger.TerminalExited.Status.Exited
                    }
                    val code = (payload?.get("exitCode") as? JsonPrimitive)?.intOrNull
                        ?: (payload?.get("exit_code") as? JsonPrimitive)?.intOrNull
                    success(AwaitEventTrigger.TerminalExited(terminal, status, code))
                } ?: stoppedLevel(stopped)
                EventSelection.Pending -> terminalLevel(terminalIds) ?: stoppedLevel(stopped)
            }
            if (result != null) {
                host.settlePending(call, call.completed(result))
                completed = true
            }
        }
        return completed
    }

    suspend fun completeForSteer(host: RuntimeProviderHost, pending: List<PendingAwait>) {
        for (call in pending) host.settlePending(call, call.completed(success()))
    }

    private suspend fun terminalLevel(ids: Set<EnvironmentTerminalRef>): StableAwaitEventResult? {
        for (id in ids) {
            val local = terminals().activeSessions.value[id]
            val localExit = local?.exitCode?.value
            val remote = lifecycle?.terminal(id)
            val event = when {
                localExit != null -> AwaitEventTrigger.TerminalExited(id, AwaitEventTrigger.TerminalExited.Status.Exited, localExit)
                local?.isUnavailable == true -> AwaitEventTrigger.TerminalExited(id, AwaitEventTrigger.TerminalExited.Status.Disconnected, null)
                remote?.state == AwaitLifecycleObserver.TerminalState.Exited ->
                    AwaitEventTrigger.TerminalExited(id, AwaitEventTrigger.TerminalExited.Status.Exited, remote.exitCode)
                remote?.state == AwaitLifecycleObserver.TerminalState.Disconnected ->
                    AwaitEventTrigger.TerminalExited(id, AwaitEventTrigger.TerminalExited.Status.Disconnected, remote.exitCode)
                else -> null
            }
            if (event != null) return success(event)
        }
        return null
    }

    private suspend fun stoppedLevel(stopped: List<AwaitEventInput.AgentStopped>): StableAwaitEventResult? {
        for (event in stopped) {
            val level = lifecycle?.agent(AgentId(event.agentId))
                ?: return StableAwaitEventResult.Failure("Unknown Agent ID: ${event.agentId}.")
            if (level.hasStopped(event.expectedCacheNonce)) {
                return success(AwaitEventTrigger.AgentStopped(event.agentId, level.revertClock.value))
            }
        }
        return null
    }

    private fun success(trigger: AwaitEventTrigger? = null, timedOut: Boolean = false) =
        StableAwaitEventResult.Output(AwaitEventOutput(clock.now(), listOfNotNull(trigger), timedOut))

    private fun PendingAwait.completed(result: StableAwaitEventResult) =
        StableAwait(callId, itemId, arguments, result)
}
