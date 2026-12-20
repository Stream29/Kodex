package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import kotlin.test.assertFailsWith

internal class XaSut {
    private val storage = InMemoryKodexAgentStorage(OracleInitialSettings, OracleAgentId)
    private var nextAsk = 1L

    suspend fun observe(): XaObservation {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        return XaObservation(
            head.revertClock.value, frontier.turnClock.value, head.headIndex, frontier.mainTrackIndex,
            storage.getStateAt(head.revertClock, head.headIndex), storage.activeMessageWindowAt(head.headIndex, head.revertClock),
            storage.latestActiveContinuationWithIndex(head.revertClock.value, head.headIndex)?.cursor,
            storage.getCommitsIn(1L..head.headIndex).map { it.commitIndex to it.partIndex },
            storage.getAskUsersAt(head.headIndex).map { it.askId.value to it.isPending },
        )
    }

    suspend fun apply(action: XaAction) {
        val frontier = storage.currentMainTrackFrontier()
        val epoch = frontier.revertClock
        when (action) {
            XaAction.Begin -> storage.beginTurn()
            XaAction.Stale -> assertFailsWith<MainTrackFrontierMismatchException> {
                storage.commitIfAt(epoch, TurnClock(frontier.turnClock.value - 1), frontier.mainTrackIndex, listOf(Resume()))
            }
            XaAction.Rewind -> storage.revertTo(epoch, frontier.turnClock, 1L, resume = false)
            is XaAction.Append -> storage.appendTestCommits(*action.records.toTypedArray())
            is XaAction.Ask -> storage.createAskUser(oracleAskQuestions(nextAsk++),
                deliveryMode = if (action.synchronous) AskUserDeliveryMode.SynchronousCli else AskUserDeliveryMode.SteerTurn,
                expectedRevertClock = epoch)
            XaAction.Answer -> storage.getAskUsersAt(storage.latestIndex()).firstOrNull { it.isPending }?.let {
                storage.answerAskUser(it.askId, oracleAskResponse(it.askId.value), OracleTimestamp, epoch)
            }
            XaAction.Disconnect -> storage.getAskUsersAt(storage.latestIndex()).firstOrNull {
                it.deliveryMode == AskUserDeliveryMode.SynchronousCli && it.isPending
            }?.let { storage.removePendingAskUser(it.askId, epoch, OracleTimestamp) }
        }
    }
}
