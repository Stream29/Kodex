package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private data class PureListenerTestInfra(
    val scope: CoroutineScope,
    val client: OfflineModelClient,
    val catalog: io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore,
)

val pureListenerProtectionTest by testSuite {
    val infra = testFixture {
        val scope = CoroutineScope(SupervisorJob())
        val client = OfflineModelClient
        val catalog = scope.ownedProviderModelCatalog(
            client,
            config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")),
        )
        PureListenerTestInfra(scope, client, catalog)
    } closeWith {
        catalog.close()
        scope.cancel()
    }

    test("stale in-flight pure-listener DynamicEventObserved after parked stop is dropped without calling provider, bumping turn_clock, or writing source_event_id, and later await_event still fires") {
        val env = infra()
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val store = InMemoryTurnStore()
        try {
            val eventId = "agent:202:stopped:1"
            val sourceId = "event:$eventId:$testAgent"
            val awaitCall = PendingAwait(
                callId = "aw-stopped",
                arguments = AwaitEventArguments("wait other", 30, eventIds = listOf(eventId)),
                timeoutAt = testNow + 30.seconds,
            )
            val (_, f1) = storage.beginTurn()
            val pendingIdx = storage.addPendingIfAt(f1.revertClock, f1.turnClock, awaitCall, testNow)
            assertTrue(storage.stopTurn(f1.turnClock))
            val settledIdx = assertNotNull(storage.settleParkedAwaitStopIfAt(f1.revertClock, pendingIdx, f1.turnClock))
            val turnClockBefore = storage.currentMainTrackFrontier().turnClock

            var providerCalls = 0
            val provider = ScriptedProvider {
                providerCalls++
                commit(currentFrontier(), listOf(Completed.Success))
                RequestFinish.Finish
            }
            val runtime = runtimeForTest(storage, store, env.catalog, env.client, provider)

            // Both ownerAgentId=null and ownerAgentId=other(!=testAgent) pure-listener wakeups are silently dropped.
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "$sourceId:null-owner",
                    events = listOf(Work.Event.DynamicEventObserved(eventId, "stopped")),
                    sourceEventId = sourceId,
                    ownerAgentId = null,
                ),
            )
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "$sourceId:other-owner",
                    events = listOf(Work.Event.DynamicEventObserved(eventId, "stopped")),
                    sourceEventId = "$sourceId:other",
                    ownerAgentId = AgentId(202),
                ),
            )
            runtime.drainControls()

            assertEquals(0, providerCalls)
            assertEquals(turnClockBefore, storage.currentMainTrackFrontier().turnClock)
            assertEquals(settledIdx, storage.latestIndex())
            assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
            assertTrue(storage.findCommittedSourceEventIds(setOf(sourceId, "$sourceId:other")).isEmpty())

            // Re-arming await_event on the same eventId still succeeds because source_event_id was never recorded.
            val (_, f2) = storage.beginTurn()
            val newAwait = PendingAwait(
                callId = "aw-rearmed",
                arguments = AwaitEventArguments("wait other again", 30, eventIds = listOf(eventId)),
                timeoutAt = testNow + 60.seconds,
            )
            storage.addPendingIfAt(f2.revertClock, f2.turnClock, newAwait, testNow + 10.seconds)
            assertTrue(storage.stopTurn(f2.turnClock))
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "$sourceId:rearmed",
                    events = listOf(Work.Event.DynamicEventObserved(eventId, "stopped")),
                    sourceEventId = sourceId,
                    ownerAgentId = null,
                ),
            )
            runtime.drainControls()

            assertEquals(1, providerCalls)
            assertEquals(emptyList(), storage.getPendingToolsAtOrNull(storage.latestIndex()))
            assertEquals(AgentState.Completed.Success, storage.getStateAt(f2.revertClock, storage.latestIndex()))
        } finally {
            store.close()
        }
    }

    test("stale pure-listener for another event does not wake an unrelated parked AwaitPending") {
        val env = infra()
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val store = InMemoryTurnStore()
        try {
            val activeEvent = "agent:301:stopped:1"
            val staleEvent = "agent:302:stopped:1"
            val awaitCall = PendingAwait(
                callId = "aw-active",
                arguments = AwaitEventArguments("wait active", 60, eventIds = listOf(activeEvent)),
                timeoutAt = testNow + 60.seconds,
            )
            val (_, f1) = storage.beginTurn()
            val pendingIdx = storage.addPendingIfAt(f1.revertClock, f1.turnClock, awaitCall, testNow)
            assertTrue(storage.stopTurn(f1.turnClock))

            var providerCalls = 0
            val runtime = runtimeForTest(
                storage,
                store,
                env.catalog,
                env.client,
                ScriptedProvider {
                    providerCalls++
                    RequestFinish.Finish
                },
            )
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "event:$staleEvent:$testAgent",
                    events = listOf(Work.Event.DynamicEventObserved(staleEvent, "stale")),
                    sourceEventId = "event:$staleEvent:$testAgent",
                    ownerAgentId = null,
                ),
            )
            runtime.drainControls()

            assertEquals(0, providerCalls)
            assertEquals(f1.turnClock, storage.currentMainTrackFrontier().turnClock)
            assertEquals(pendingIdx, storage.latestIndex())
            assertEquals(listOf(awaitCall), storage.getPendingToolsAtOrNull(storage.latestIndex()))
            assertTrue(store.listControlsWithVersion(testAgent).commands.isEmpty())
        } finally {
            store.close()
        }
    }

    test("Owner DynamicEventObserved and multi-event Steer are preserved and invoke provider") {
        val env = infra()
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val store = InMemoryTurnStore()
        try {
            var providerCalls = 0
            val runtime = runtimeForTest(
                storage,
                store,
                env.catalog,
                env.client,
                ScriptedProvider {
                    providerCalls++
                    commit(currentFrontier(), listOf(Completed.Success))
                    RequestFinish.Finish
                },
            )

            // 1. Owner event (ownerAgentId == testAgent) is preserved even without an active wait.
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "owner-observed",
                    events = listOf(Work.Event.DynamicEventObserved("agent:401:completed", "owner completed")),
                    sourceEventId = "event:agent:401:completed:$testAgent",
                    ownerAgentId = testAgent,
                ),
            )
            runtime.drainControls()
            assertEquals(1, providerCalls)

            // 2. Multi-event Steer containing DynamicEventObserved + user message is preserved.
            store.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = "mixed-steer",
                    events = listOf(
                        Work.Event.DynamicEventObserved("agent:402:stopped:1", "observed"),
                        StableUserMessage(listOf(ContentItem.InputText("follow-up"))),
                    ),
                    ownerAgentId = null,
                ),
            )
            runtime.drainControls()
            assertEquals(2, providerCalls)
        } finally {
            store.close()
        }
    }

    test("mid-turn stale pure-listener behind UserMessage is dropped when promptSeq is zero, but preserved during active ACP prompt") {
        val env = infra()
        // Case A: promptSeq == 0 -> stale listener behind UserMessage is dropped without second provider call or source_event_id.
        val nonAcpStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val nonAcpStore = InMemoryTurnStore()
        try {
            var calls = 0
            val staleSourceId = "event:agent:501:stopped:1:$testAgent"
            val runtime = runtimeForTest(
                nonAcpStorage,
                nonAcpStore,
                env.catalog,
                env.client,
                ScriptedProvider {
                    calls++
                    commit(currentFrontier(), listOf(Completed.Success))
                    RequestFinish.Finish
                },
            )
            nonAcpStore.enqueueControl(testAgent, steer("u1"))
            nonAcpStore.enqueueControl(
                testAgent,
                TurnControl.Steer(
                    commandId = staleSourceId,
                    events = listOf(Work.Event.DynamicEventObserved("agent:501:stopped:1", "stale")),
                    sourceEventId = staleSourceId,
                    ownerAgentId = null,
                ),
            )
            runtime.drainControls()

            assertEquals(1, calls)
            assertTrue(nonAcpStorage.findCommittedSourceEventIds(setOf(staleSourceId)).isEmpty())
            assertTrue(nonAcpStore.listControlsWithVersion(testAgent).commands.isEmpty())
        } finally {
            nonAcpStore.close()
        }

        // Case B: active ACP prompt (promptSeq > 0) -> pure-listener DynamicEventObserved is preserved and delivered.
        val acpStorage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val acpStore = InMemoryTurnStore()
        try {
            var calls = 0
            val evId = "agent:502:stopped:1"
            val runtime = runtimeForTest(
                acpStorage,
                acpStore,
                env.catalog,
                env.client,
                ScriptedProvider {
                    calls++
                    if (calls == 1) {
                        advancePromptSeq()
                        acpStore.enqueueControl(
                            testAgent,
                            TurnControl.Steer(
                                commandId = "event:$evId:$testAgent",
                                events = listOf(Work.Event.DynamicEventObserved(evId, "acp wait woke")),
                                sourceEventId = "event:$evId:$testAgent",
                                ownerAgentId = null,
                            ),
                        )
                        RequestFinish.Deferred
                    } else {
                        commit(currentFrontier(), listOf(Completed.Success))
                        RequestFinish.Finish
                    }
                },
            )
            acpStore.enqueueControl(testAgent, steer("start-acp"))
            runtime.drainControls()

            assertEquals(2, calls)
            val observed = acpStorage.getCommitsIn(1L..acpStorage.latestIndex(), setOf(CommitType.WorkEvent))
                .map { it.commit }
                .filterIsInstance<Work.Event.DynamicEventObserved>()
            assertEquals(listOf(evId), observed.map { it.eventId })
        } finally {
            acpStore.close()
        }
    }
}
