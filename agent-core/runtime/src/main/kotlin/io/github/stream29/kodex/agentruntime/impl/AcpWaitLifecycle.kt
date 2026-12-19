package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.AcpWaitScopeKey
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.AcpScopeArbitrationMode
import io.github.stream29.kodex.agentturn.contract.AcpScopeArbitrationResult
import io.github.stream29.kodex.agentturn.contract.AcpScopeStatus
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock

private val acpWaitLogger = KotlinLogging.logger {}

internal fun TurnControl.AcpAwaitEvent.matches(scope: AcpPromptScope): Boolean =
    leaseId == scope.leaseId && turnClock == scope.turnClock && promptSeq == scope.promptSeq && targetEpoch == scope.epoch

private fun AcpWaitScopeKey.prompt() =
    AcpPromptScope(TurnLeaseId(leaseId), turnClock, promptSeq, invocationId, attachmentGeneration, epoch)

private fun AcpPromptScope.key() =
    AcpWaitScopeKey(leaseId.value, turnClock, promptSeq, invocationId, attachmentGeneration, epoch)

internal class AcpWaitLifecycle(
    storage: MutableKodexAgentStorage,
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
    private val clock: Clock,
    private val controls: ControlsMirror = ControlsMirror(store, agentId, leaseId),
) {
    private val pg = storage as? DynamicEventAgentStorage

    suspend fun ackWait(entry: QueuedControlEntry.Valid, version: Long, id: AwaitId) {
        controls.ackExact(entry, version) {
            check(pg?.inspectManagedWaits(setOf(id))?.get(id)?.consumed != false) {
                "Cannot acknowledge pending wait $id"
            }
        }
    }

    private suspend fun arbitrate(mode: AcpScopeArbitrationMode): AcpScopeArbitrationResult {
        val result = store.arbitrateAcpPromptScope(agentId, mode)
        if (result.closableLosers.isNotEmpty()) {
            val closed = checkNotNull(pg).closeArbitratedAcpWaits(
                result.closableLosers.map { it.scope.key() to it.awaitId }, "ACP_PROMPT_CLOSED", clock.now(),
            )
            val confirmed = result.closableLosers.filter { it.awaitId in closed }
            if (confirmed.isNotEmpty()) store.pruneClosedAcpWaits(agentId, confirmed)
        }
        return result
    }

    suspend fun seal(scope: AcpPromptScope, winner: Pair<AwaitId, String>?) {
        val ids = try {
            pg?.listUnconsumedAcpWaits().orEmpty().filter { it.scope == scope.key() }.mapTo(hashSetOf()) { it.awaitId }
        } catch (failure: Exception) {
            // Fence new registrations even if the PG scan failed. Recovery will include unarmed rows.
            store.arbitrateAcpPromptScope(agentId, AcpScopeArbitrationMode.SealEmpty(scope))
            throw failure
        }
        val empty = AcpScopeArbitrationMode.SealEmpty(scope, ids)
        val result = arbitrate(
            if (winner == null) empty else AcpScopeArbitrationMode.SealWinner(scope, winner.first, winner.second, ids),
        )
        if (result is AcpScopeArbitrationResult.CannotSealWinner) arbitrate(empty)
    }

    suspend fun recover() {
        val storage = pg ?: return
        val scopes = storage.listUnconsumedAcpWaits().groupBy({ it.scope.prompt() }, { it.awaitId }).toMutableMap()
        store.inspectCurrentAcpPromptScope(agentId)?.let { (scope, status) ->
            if (status == AcpScopeStatus.Open || status == AcpScopeStatus.Winner) scopes.putIfAbsent(scope, emptyList())
        }
        for ((scope, ids) in scopes) {
            val result = arbitrate(AcpScopeArbitrationMode.RecoverStaleScope(scope, ids.toSet()))
            check(result !is AcpScopeArbitrationResult.StillActive) { "Cannot start another prompt under an active ACP scope." }
        }
    }

    /** The entry itself is the only proof across leases. Never reconstruct it from a business control. */
    suspend fun consume(
        entry: QueuedControlEntry.Valid, frontier: MainTrackFrontier, version: Long,
    ): Boolean {
        val storage = checkNotNull(pg)
        val control = entry.control as TurnControl.AcpAwaitEvent
        val id = control.awaitId
        val proof = entry.sealedScope
        if (proof == null) {
            val scope = storage.listUnconsumedAcpWaits().firstOrNull { it.awaitId == id }?.scope?.prompt()
                ?: store.inspectCurrentAcpPromptScope(agentId)?.first?.takeIf { control.matches(it) }
            if (scope != null) {
                check(control.matches(scope))
                val result = arbitrate(AcpScopeArbitrationMode.RecoverStaleScope(scope, setOf(id)))
                if (result is AcpScopeArbitrationResult.SealedWinner && result.winnerAwaitId == id) {
                    controls.refresh()
                    return false
                }
                check(result !is AcpScopeArbitrationResult.StillActive)
            }
            // A crash after PG close can leave only a raw token; it carries no invocation/generation.
            check(storage.inspectManagedWait(id)?.consumed != false)
            ackWait(entry, version, id)
            return false
        }
        check(control.matches(proof))
        if (control.targetEpoch != frontier.revertClock) {
            val closed = storage.closeArbitratedAcpWaits(listOf(proof.key() to id), "ACP_EPOCH_CHANGED", clock.now())
            check(id in closed || storage.inspectManagedWaits(setOf(id))[id]?.consumed != false)
            ackWait(entry, version, id)
            return false
        }
        val result = storage.consumeSealedAcpWaitIfAt(
            frontier.revertClock, frontier.turnClock, leaseId.value, id, control.outcome, clock.now(),
        )
        // A previous attempt may have committed the Owner event but crashed before publishing its head.
        if (result.commitIndex != null || result.alreadyConsumedOrTerminated) {
            try {
                store.publishHead(agentId, storage.currentHead())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                acpWaitLogger.warn(failure) { "Failed to publish head for agent $agentId after consuming ACP wait $id." }
            }
        }
        ackWait(entry, version, id)
        return true
    }

    suspend fun <T> terminating(epoch: RevertClock, commit: suspend () -> T): T {
        val storage = pg ?: return commit()
        val candidates = storage.listUnconsumedAcpWaits().filter { it.scope.epoch == epoch }
        val ids = candidates.mapTo(hashSetOf()) { it.awaitId }
        val scopes = candidates.mapTo(hashSetOf()) { it.scope.prompt() }
        store.inspectCurrentAcpPromptScope(agentId)?.first?.takeIf { it.epoch == epoch }?.let(scopes::add)
        for (entry in controls.refresh().entries) {
            if (entry !is QueuedControlEntry.Valid) continue
            val command = entry.control as? TurnControl.AcpAwaitEvent ?: continue
            if (command.targetEpoch != epoch) continue
            ids.add(command.awaitId)
            entry.sealedScope?.let(scopes::add)
        }
        for (scope in scopes) {
            store.arbitrateAcpPromptScope(agentId, AcpScopeArbitrationMode.ForbidNewSeal(scope))
        }
        val result = commit()
        if (ids.isNotEmpty()) {
            val remaining = storage.listUnconsumedAcpWaits().filter { it.awaitId in ids }
            if (remaining.isNotEmpty()) {
                val closed = storage.closeArbitratedAcpWaits(
                    remaining.map { it.scope to it.awaitId }, "ACP_TURN_TERMINATED", clock.now(),
                )
                check(remaining.all { it.awaitId in closed } || storage.inspectManagedWaits(ids).values.all { it.consumed })
            }
            val snapshot = controls.refresh()
            for (entry in snapshot.entries) {
                if (entry !is QueuedControlEntry.Valid) continue
                val command = entry.control as? TurnControl.AcpAwaitEvent ?: continue
                if (command.awaitId !in ids || command.targetEpoch != epoch) continue
                val latest = controls.current()
                val current = latest.entries.firstOrNull { it.rawToken == entry.rawToken } as? QueuedControlEntry.Valid
                    ?: continue
                if (current.control == command && current.sealedScope == entry.sealedScope) {
                    ackWait(current, latest.version, command.awaitId)
                }
            }
        }
        return result
    }
}
