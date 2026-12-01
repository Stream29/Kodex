@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.uuid.Uuid

private val watchdogLogger = KotlinLogging.logger {}

/**
 * Creates a [TurnWatchdog] backed by [turnStore], optional global wakeup [mq],
 * [sessionRepository], and pure-read [inspectAgent].
 */
public fun TurnWatchdog(
    turnStore: TurnStore,
    mq: MqBroker?,
    sessionRepository: KodexSessionRepository,
    inspectAgent: suspend (AgentId) -> TurnAgentSnapshot?,
): TurnWatchdog = TurnWatchdogImpl(
    turnStore = turnStore,
    mq = mq,
    sessionRepository = sessionRepository,
    inspectAgent = inspectAgent,
)

private class TurnWatchdogImpl(
    private val turnStore: TurnStore,
    private val mq: MqBroker?,
    private val sessionRepository: KodexSessionRepository,
    private val inspectAgent: suspend (AgentId) -> TurnAgentSnapshot?,
) : TurnWatchdog {
    override suspend fun reconcileExpired(limit: Int): Int {
        require(limit > 0) { "limit must be positive, got $limit." }
        val entries = turnStore.claimExpiredWatchdog(limit)
        var reconciled = 0
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val handled = try {
                reconcileExpiredEntry(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Failed to reconcile expired Turn for agent=${entry.agentId.value}" }
                false
            }
            if (handled) {
                reconciled++
            }
        }
        return reconciled
    }

    private suspend fun reconcileExpiredEntry(entry: WatchdogEntry): Boolean {
        val snapshot = inspectAgent(entry.agentId)
        val hasControls = turnStore.hasPendingControls(entry.agentId)
        if (snapshot == null || (snapshot.isLegallyParked && !hasControls)) {
            val removed = turnStore.removeWatchdogIfClaimed(entry)
            if (removed) {
                watchdogLogger.info { "Watchdog removed legally parked agent=${entry.agentId.value}" }
            }
            return removed
        }

        val resume = TurnControl.Resume(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = snapshot.frontier.epoch,
        )
        val enqueued = turnStore.enqueueControlIfIdle(entry.agentId, resume)
        if (!enqueued) {
            return false
        }
        if (mq != null) {
            publishTurnWakeup(mq, entry.agentId)
        }
        watchdogLogger.info { "Watchdog enqueued Resume wakeup for agent=${entry.agentId.value}" }
        return true
    }

    override suspend fun reconcileUndeliveredAskUser(limit: Int): Int {
        require(limit > 0) { "limit must be positive, got $limit." }
        val undelivered = sessionRepository.listUndeliveredAskUserAnswers(limit)
        if (undelivered.isEmpty()) return 0

        var recovered = 0
        val byAgent = undelivered.groupBy { it.agentId }
        for ((agentId, items) in byAgent) {
            currentCoroutineContext().ensureActive()
            val addedForAgent = try {
                reconcileUndeliveredAskUserForAgent(agentId, items)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) {
                    "Failed to reconcile undelivered ask_user answers for agent=${agentId.value}"
                }
                0
            }
            recovered += addedForAgent
        }
        return recovered
    }

    private suspend fun reconcileUndeliveredAskUserForAgent(
        agentId: AgentId,
        items: List<io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer>,
    ): Int {
        val queuedAskIds = turnStore.listPendingSteers(agentId)
            .filterIsInstance<StableAskUserEvent>()
            .mapTo(HashSet()) { it.askId }

        val missingEvents = items.mapNotNull { item ->
            val answer = item.entry.answer ?: return@mapNotNull null
            if (item.entry.askId in queuedAskIds) return@mapNotNull null
            StableAskUserEvent(
                askId = item.entry.askId,
                arguments = item.entry.questions,
                response = answer.response,
            )
        }
        if (missingEvents.isEmpty()) {
            return 0
        }

        val targetEpoch = inspectAgent(agentId)?.frontier?.epoch
        turnStore.enqueueControl(
            agentId = agentId,
            control = TurnControl.Steer(
                commandId = Uuid.generateV7().toString(),
                targetEpoch = targetEpoch,
                events = missingEvents,
            ),
            interruptMode = TurnControlInterruptMode.Steer,
        )
        if (mq != null) {
            publishTurnWakeup(mq, agentId)
        }
        watchdogLogger.info {
            "Watchdog re-enqueued ${missingEvents.size} undelivered ask_user answer(s) for agent=${agentId.value}"
        }
        return missingEvents.size
    }

    override suspend fun runLoop(intervalMs: Long) {
        require(intervalMs > 0L) { "intervalMs must be positive, got $intervalMs." }
        while (currentCoroutineContext().isActive) {
            delay(intervalMs)
            try {
                reconcileExpired()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Watchdog reconcileExpired sweep failed" }
            }
            try {
                reconcileUndeliveredAskUser()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Watchdog reconcileUndeliveredAskUser sweep failed" }
            }
        }
    }
}
