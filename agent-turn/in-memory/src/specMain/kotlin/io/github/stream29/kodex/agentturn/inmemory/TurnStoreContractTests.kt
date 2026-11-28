@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.agentturn.contract.TurnStore

/**
 * Reusable contract verification scenarios shared across [InMemoryTurnStore] and external
 * [TurnStore] implementations (such as Redis).
 */
public expect object TurnStoreContractTests {
    public suspend fun testStartTurnAndHeartbeat(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    )

    public suspend fun testTransitionTurnStateCas(store: TurnStore)

    public suspend fun testStreamingReplayAndInvalidation(store: TurnStore)

    public suspend fun testEnqueueControlInterruptModesAndSubscriptions(store: TurnStore)

    public suspend fun testEnqueueControlIfIdle(store: TurnStore)

    public suspend fun testSignalCancelAcrossStates(store: TurnStore)

    public suspend fun testFinishTurnAndPendingControlsGuard(store: TurnStore)

    public suspend fun testControlQueueAckRemoveBatchPruneClear(store: TurnStore)

    public suspend fun testWatchdogClaimAndConditionalRemove(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    )

    public suspend fun testCommandReplyBeforeAndAfterAwait(store: TurnStore)

    public suspend fun testListActiveAgentIdsAndMultiAgentIsolation(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    )
}
