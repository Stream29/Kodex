@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val historyViewportAndScrollEffectTest by testSuite {
    test("a published exact anchor becomes ineligible before its renderer consumes it") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(navigationMessage("anchor"))
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(runtime.storage, runtime.latestIndex, runtime.state),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                model.awaitNavigationReady()
                val generation = model.historyItems.value.generation
                val selected = MutableStateFlow(true)
                model.requestScrollToAnchor(1, generation) { selected.value }
                val effect = model.awaitEffect()
                assertEquals(1, assertIs<MessageHistoryItemViewModel>(
                    assertIs<HistoryScrollTarget.Item>(effect.target).item,
                ).index)
                assertTrue(effect.isCurrent())
                selected.value = false
                assertFalse(effect.isCurrent())
                model.acknowledgeScrollEffect(effect)
                assertNull(model.pendingScrollEffect.value)

                model.requestScrollToStorageIndex(1)
                assertTrue(model.awaitEffect().isCurrent(), "Ordinary Locate has no Agent-tab guard.")
            } finally {
                model.close()
            }
        }
    }
    for (latest in listOf(false, true)) {
        test("blocked original structural read plus 256 navigations retains newest ${if (latest) "latest" else "exact item"}") {
            coroutineScope {
                val runtime = HistoryTestBinding()
                runtime.modify { storage ->
                    storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                    for (index in 1..20) storage.commit(navigationMessage("$index"))
                }
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val armed = MutableStateFlow(false)
                val original = runtime.storage
                val storage = object : KodexAgentStorage by original {
                    override suspend fun getFirstCommitsIn(
                        range: IntRange,
                        types: Set<AgentCommitType>,
                        limit: Int,
                        expectedRevertClock: RevertClock?,
                    ): List<IndexedAgentCommit> {
                        if (range == 7..7 && types == AgentCommitType.IndexTypes && armed.compareAndSet(true, false)) {
                            entered.complete(Unit)
                            release.await()
                        }
                        return original.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                    }
                }
                val model = createAgentHistoryViewModel(
                    AgentHistorySource(storage, runtime.latestIndex, runtime.state),
                    supervisorChildScope(), MutableStateFlow(false),
                )
                try {
                    model.awaitNavigationReady()
                    model.requestScrollToStorageIndex(5)
                    val stale = model.awaitEffect()
                    armed.value = true
                    model.requestScrollToStorageIndex(7)
                    withContext(Dispatchers.Default) { withTimeout(5.seconds) { entered.await() } }
                    // No loop can consume while the real read is blocked. Exceeds Channel.BUFFERED.
                    repeat(256) { number ->
                        if (number % 2 == 0) model.requestScrollToLatest()
                        else model.requestScrollToStorageIndex(3)
                    }
                    if (latest) model.requestScrollToLatest() else model.requestScrollToStorageIndex(3)
                    assertNull(model.pendingScrollEffect.value)
                    release.complete(Unit)
                    val newest = model.awaitEffect()
                    if (latest) assertEquals(HistoryScrollTarget.Latest, newest.target)
                    else assertEquals(3, assertIs<MessageHistoryItemViewModel>(
                        assertIs<HistoryScrollTarget.Item>(newest.target).item,
                    ).index)
                    model.acknowledgeScrollEffect(stale)
                    assertSame(newest, model.pendingScrollEffect.value)
                    model.awaitNavigationReady()
                    assertSame(newest, model.pendingScrollEffect.value, "Late mount must still receive newest intent.")
                } finally {
                    release.complete(Unit)
                    model.close()
                }
            }
        }
    }
    test("saturated navigation followed by nonce withdrawal preserves new Latest after queued invalidation drains") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                // UpdateLatestTurn's duration is a FIFO barrier after Invalidate, not a transient effect probe.
                storage.commit(navigationMessage("1"), Clock.System.now())
                for (index in 2..20) storage.commit(navigationMessage("$index"))
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val armed = MutableStateFlow(false)
            val original = runtime.storage
            val storage = object : KodexAgentStorage by original {
                override suspend fun getFirstCommitsIn(
                    range: IntRange,
                    types: Set<AgentCommitType>,
                    limit: Int,
                    expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (range == 7..7 && types == AgentCommitType.IndexTypes && armed.compareAndSet(true, false)) {
                        entered.complete(Unit)
                        release.await()
                    }
                    return original.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val nonce = MutableStateFlow(40L)
            val running = MutableStateFlow(false)
            val scheduler = TestCoroutineScheduler()
            val owner = Job(coroutineContext[Job])
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, runtime.latestIndex, runtime.state, nonce),
                CoroutineScope(coroutineContext + owner + StandardTestDispatcher(scheduler) + scheduler), running,
            )
            suspend fun settleUntil(condition: () -> Boolean) = withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    do { scheduler.runCurrent(); yield() } while (!condition())
                    scheduler.runCurrent()
                }
            }
            try {
                settleUntil { model.loadState.value == AgentHistoryLoadState.Ready }
                model.requestScrollToLatest()
                settleUntil { model.pendingScrollEffect.value != null }
                val stale = model.pendingScrollEffect.value!!
                val old = model.historyItems.value
                val oldChild = assertIs<MessageHistoryItemViewModel>(old.peek(0))
                assertIs<MessageHistoryItemState.Ready>(oldChild.state.value)
                armed.value = true
                model.requestScrollToStorageIndex(7)
                settleUntil { entered.isCompleted }
                repeat(256) { number ->
                    if (number % 2 == 0) model.requestScrollToLatest()
                    else model.requestScrollToStorageIndex(3)
                }
                nonce.value = 41
                // The real nonce collector withdraws old navigation and suspends sending
                // Invalidate into the full channel while getExact(7) still holds the read gate.
                scheduler.runCurrent()
                assertNull(model.pendingScrollEffect.value)
                model.requestScrollToLatest()
                running.value = true
                scheduler.runCurrent() // Queue the turn barrier behind the suspended Invalidate sender.
                release.complete(Unit)
                settleUntil { model.activeTurnDuration.value != null }
                // Every saturated wake and Invalidate preceding this FIFO barrier has been consumed.
                running.value = false
                settleUntil { model.activeTurnDuration.value == null }
                assertEquals(AgentHistoryLoadState.Ready, model.loadState.value)
                val finalWindow = model.historyItems.value
                assertEquals(41L, finalWindow.generation)
                val finalChild = assertIs<MessageHistoryItemViewModel>(finalWindow.peek(0))
                assertEquals(20, finalChild.index)
                val finalEffect = assertIs<HistoryScrollEffect>(model.pendingScrollEffect.value)
                assertEquals(41L, finalEffect.generation)
                assertEquals(HistoryScrollTarget.Latest, finalEffect.target)
                assertTrue(model.followsLatest.value)
                assertFalse(model.contains(old.generation, 20))
                old[0]
                assertFailsWith<IllegalStateException> { oldChild.readTimestamp() }
                for (index in 0 until finalWindow.size) assertNotSame(oldChild, finalWindow.peek(index))
                finalWindow[0]
                settleUntil { finalChild.state.value is MessageHistoryItemState.Ready }
                assertIs<MessageHistoryItemState.Ready>(finalChild.state.value)
                finalChild.readTimestamp() // New child has the current load context, unlike the released one.
                model.acknowledgeScrollEffect(stale)
                assertSame(finalEffect, model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(finalEffect)
                assertNull(model.pendingScrollEffect.value)
            } finally {
                release.complete(Unit)
                model.close()
                owner.cancel()
                settleUntil { owner.isCompleted }
                owner.join()
            }
        }
    }
    for (rewrite in listOf(false, true)) {
        for (appendAfterCompletion in listOf(false, true)) {
            test("delayed ${if (rewrite) "rewrite" else "revert"} completion retains new nonce Latest${if (appendAfterCompletion) " beyond captured end" else ""}") {
                coroutineScope {
                    val runtime = HistoryTestBinding()
                    runtime.modify { storage ->
                        storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                        storage.commit(navigationMessage("1"), Clock.System.now())
                        for (index in 2..20) storage.commit(navigationMessage("$index"))
                    }
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val armed = MutableStateFlow(false)
                    val original = runtime.storage
                    val storage = object : KodexAgentStorage by original {
                        override suspend fun getFirstCommitsIn(
                            range: IntRange,
                            types: Set<AgentCommitType>,
                            limit: Int,
                            expectedRevertClock: RevertClock?,
                        ): List<IndexedAgentCommit> {
                            if (range == 7..7 && types == AgentCommitType.IndexTypes && armed.compareAndSet(true, false)) {
                                entered.complete(Unit)
                                release.await()
                            }
                            return original.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                        }
                    }
                    // Control delivery, not History behavior: real storage/runtime mutation below,
                    // actual VM nonce/state collectors and bounded command channel throughout.
                    val latest = MutableStateFlow(20)
                    val state = MutableStateFlow<Boolean>(false)
                    val nonce = MutableStateFlow(40L)
                    val running = MutableStateFlow(false)
                    val scheduler = TestCoroutineScheduler()
                    val owner = Job(coroutineContext[Job])
                    val ownerScope = CoroutineScope(
                        coroutineContext + owner + StandardTestDispatcher(scheduler) + scheduler,
                    )
                    val model = createAgentHistoryViewModel(
                        AgentHistorySource(storage, latest, state, nonce), ownerScope, running,
                    )
                    suspend fun settleUntil(condition: () -> Boolean) = withContext(Dispatchers.Default) {
                        withTimeout(5.seconds) {
                            do { scheduler.runCurrent(); yield() } while (!condition())
                            scheduler.runCurrent()
                        }
                    }
                    try {
                        settleUntil { model.loadState.value == AgentHistoryLoadState.Ready }
                        model.requestScrollToLatest()
                        settleUntil { model.pendingScrollEffect.value != null }
                        val stale = model.pendingScrollEffect.value!!
                        val old = model.historyItems.value
                        val oldChild = assertIs<MessageHistoryItemViewModel>(old.peek(0))
                        assertIs<MessageHistoryItemState.Ready>(oldChild.state.value)
                        armed.value = true
                        model.requestScrollToStorageIndex(7)
                        settleUntil { entered.isCompleted }
                        repeat(256) { number ->
                            if (number % 2 == 0) model.requestScrollToLatest()
                            else model.requestScrollToStorageIndex(3)
                        }
                        state.value = true
                        scheduler.runCurrent() // Capture the operation's start cursor, before mutation.
                        val endIndex = if (rewrite) 20 else 3
                        runtime.modify {
                            it.revert(endIndex)
                            it.commit(navigationMessage("replacement"))
                        }
                        assertEquals(endIndex, runtime.latestIndex.value)
                        latest.value = endIndex
                        nonce.value = 41
                        scheduler.runCurrent() // Refresh/Invalidate senders wait behind saturated wakes.
                        state.value = false
                        scheduler.runCurrent() // Actual state collector queues ExternalWriteFinished.
                        if (appendAfterCompletion) {
                            runtime.modify { it.commit(navigationMessage("appended")) }
                            latest.value = endIndex + 1
                            scheduler.runCurrent() // Completion's end is now stale, nonce is still 41.
                        }
                        assertNull(model.pendingScrollEffect.value)
                        model.requestScrollToLatest()
                        val published = CompletableDeferred<Pair<HistoryScrollEffect, HistoryItemWindow>>()
                        ownerScope.launch(UnconfinedTestDispatcher(scheduler)) {
                            val effect = model.pendingScrollEffect.first { it?.generation == 41L }!!
                            // Capture at publication, not after drain: a second replacement must fail
                            // exact identity assertions even if it leaves an equivalent destination.
                            published.complete(effect to model.historyItems.value)
                        }
                        running.value = true
                        scheduler.runCurrent() // FIFO duration barrier is AFTER completion's sender.
                        release.complete(Unit)
                        settleUntil { model.activeTurnDuration.value != null }
                        assertTrue(published.isCompleted, "New navigation must publish before the FIFO barrier.")
                        val (effect, window) = published.await()
                        val child = assertIs<MessageHistoryItemViewModel>(window.peek(0))
                        assertSame(window, model.historyItems.value, "Completion must not replace the new window.")
                        assertSame(child, model.historyItems.value.peek(0))
                        assertSame(effect, model.pendingScrollEffect.value, "Completion must not withdraw the effect.")
                        assertEquals(41L, window.generation)
                        assertEquals(latest.value, child.index)
                        assertEquals(HistoryScrollTarget.Latest, effect.target)
                        assertEquals(41L, effect.generation)
                        assertFalse(window.hasNewer, "Captured end must not regress the actual latest cursor.")
                        assertTrue(model.followsLatest.value)
                        assertEquals(AgentHistoryLoadState.Ready, model.loadState.value)
                        assertFalse(model.contains(old.generation, 20))
                        old[0]
                        assertFailsWith<IllegalStateException> { oldChild.readTimestamp() }
                        assertNotSame(oldChild, child)
                        window[0]
                        settleUntil { child.state.value is MessageHistoryItemState.Ready }
                        val expected = if (appendAfterCompletion) "appended" else "replacement"
                        assertEquals(navigationMessage(expected), assertIs<MessageHistoryItemState.Ready>(child.state.value).event)
                        child.readTimestamp()
                        running.value = false
                        settleUntil { model.activeTurnDuration.value == null }
                        // No renderer was mounted, and repeated/stale acknowledgments are harmless.
                        assertSame(window, model.historyItems.value)
                        model.acknowledgeScrollEffect(stale)
                        model.acknowledgeScrollEffect(stale)
                        assertSame(effect, model.pendingScrollEffect.value)
                        model.acknowledgeScrollEffect(effect)
                        assertNull(model.pendingScrollEffect.value)
                    } finally {
                        release.complete(Unit)
                        model.close()
                        owner.cancel()
                        settleUntil { owner.isCompleted }
                        owner.join()
                    }
                }
            }
        }
    }

    test("no nonce same cursor destructive rewrite releases old child and withdraws its exact effect") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify {
                it.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                it.commit(navigationMessage("1"), Clock.System.now())
                for (index in 2..8) it.commit(navigationMessage("$index"))
            }
            val latest = MutableStateFlow(8)
            val state = MutableStateFlow<Boolean>(false)
            val running = MutableStateFlow(false)
            val scheduler = TestCoroutineScheduler()
            val owner = Job(coroutineContext[Job])
            val model = createAgentHistoryViewModel(
                AgentHistorySource(runtime.storage, latest, state),
                CoroutineScope(coroutineContext + owner + StandardTestDispatcher(scheduler) + scheduler), running,
            )
            suspend fun settleUntil(condition: () -> Boolean) = withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    do { scheduler.runCurrent(); yield() } while (!condition())
                    scheduler.runCurrent()
                }
            }
            try {
                settleUntil { model.loadState.value == AgentHistoryLoadState.Ready }
                model.requestScrollToStorageIndex(8)
                settleUntil { model.pendingScrollEffect.value != null }
                val effect = model.pendingScrollEffect.value!!
                val old = model.historyItems.value
                val oldChild = assertIs<MessageHistoryItemViewModel>(assertIs<HistoryScrollTarget.Item>(effect.target).item)
                assertIs<MessageHistoryItemState.Ready>(oldChild.state.value)
                state.value = true
                scheduler.runCurrent()
                runtime.modify {
                    it.revert(8)
                    it.commit(navigationMessage("rewritten without nonce"))
                }
                assertEquals(8, runtime.latestIndex.value)
                // No cursor/nonce notification can perform this invalidation for the completion.
                state.value = false
                scheduler.runCurrent()
                running.value = true
                scheduler.runCurrent()
                settleUntil { model.activeTurnDuration.value != null }
                val window = model.historyItems.value
                assertEquals(old.generation + 1, window.generation)
                assertNotSame(old, window)
                assertNull(model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(effect)
                assertNull(model.pendingScrollEffect.value)
                old[0]
                assertFailsWith<IllegalStateException> { oldChild.readTimestamp() }
                assertFalse(model.contains(old.generation, 8))
                val child = assertIs<MessageHistoryItemViewModel>(window[0])
                assertNotSame(oldChild, child)
                settleUntil { child.state.value is MessageHistoryItemState.Ready }
                assertEquals(
                    navigationMessage("rewritten without nonce"),
                    assertIs<MessageHistoryItemState.Ready>(child.state.value).event,
                )
                model.requestScrollToLatest()
                settleUntil { model.pendingScrollEffect.value != null }
                val current = model.pendingScrollEffect.value!!
                assertEquals(window.generation, current.generation)
                model.acknowledgeScrollEffect(effect)
                assertSame(current, model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(current)
                assertNull(model.pendingScrollEffect.value)
            } finally {
                model.close()
                owner.cancel()
                settleUntil { owner.isCompleted }
                owner.join()
            }
        }
    }

    test("unmounted repeated exact targets persist and stale acknowledgments cannot consume them") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (index in 1..20) {
                    if (index in setOf(3, 9, 20)) storage.commit(navigationMessage("$index"))
                    else storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Clock.System.now())
                }
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitNavigationReady()
                model.requestScrollToStorageIndex(3)
                val first = model.awaitEffect()
                val firstTarget = assertIs<HistoryScrollTarget.Item>(first.target).item
                assertEquals(3, assertIs<MessageHistoryItemViewModel>(firstTarget).index)
                assertSame(firstTarget, model.historyItems.value.peek(0))
                assertTrue(model.historyItems.value.hasNewer)
                assertFalse(model.followsLatest.value)

                // No renderer/mount or acknowledgment has occurred.
                model.awaitNavigationReady()
                assertSame(first, model.pendingScrollEffect.value)
                model.requestScrollToStorageIndex(3)
                val second = model.awaitEffect()
                assertNotSame(first, second, "StateFlow must not deduplicate repeated destinations.")
                assertSame(firstTarget, assertIs<HistoryScrollTarget.Item>(second.target).item)
                model.acknowledgeScrollEffect(first)
                assertSame(second, model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(second)
                assertNull(model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(first)
                assertNull(model.pendingScrollEffect.value)

                model.requestScrollToLatest()
                val latest = model.awaitEffect()
                assertEquals(HistoryScrollTarget.Latest, latest.target)
                assertEquals(20, assertIs<MessageHistoryItemViewModel>(model.historyItems.value.peek(0)).index)
                assertFalse(model.historyItems.value.hasNewer)
                assertTrue(model.followsLatest.value)
                model.requestScrollToLatest()
                val latestAgain = model.awaitEffect()
                assertNotSame(latest, latestAgain)
                model.acknowledgeScrollEffect(latest)
                assertSame(latestAgain, model.pendingScrollEffect.value)
            } finally {
                model.close()
            }
        }
    }

    test("nonce invalidation and close withdraw pending destinations and reject old windows") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (index in 1..8) storage.commit(navigationMessage("$index"))
            }
            val nonce = MutableStateFlow(40L)
            val model = createAgentHistoryViewModel(
                AgentHistorySource(runtime.storage, runtime.latestIndex, runtime.state, nonce),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                model.awaitNavigationReady()
                model.requestScrollToStorageIndex(3)
                val effect = model.awaitEffect()
                val old = model.historyItems.value
                nonce.value = 41
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) {
                        model.historyItems.first { it.generation == 41L && it.size > 0 }
                    }
                }
                model.awaitNavigationReady()
                assertNull(model.pendingScrollEffect.value)
                model.setFollowsLatest(model.historyItems.value, false)
                model.setFollowsLatest(old, true)
                assertFalse(model.followsLatest.value)
                model.reportViewport(old, listOf(old.peek(0)))
                model.acknowledgeScrollEffect(effect)
                assertNull(model.pendingScrollEffect.value)
                assertFalse(model.contains(old.generation, 3))

                model.requestScrollToStorageIndex(3)
                val beforeClose = model.awaitEffect()
                val window = model.historyItems.value
                model.close()
                assertNull(model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(beforeClose)
                model.requestScrollToStorageIndex(1)
                model.requestScrollToLatest()
                model.reportViewport(window, listOf(window.peek(0)))
                model.setFollowsLatest(window, true)
                window[0]
                assertNull(model.pendingScrollEffect.value)
                assertSame(window, model.historyItems.value)
                assertFalse(model.contains(window.generation, 3))
                assertFalse(model.followsLatest.value)
            } finally {
                model.close()
            }
        }
    }

    test("revert withdraws the exact pending target without retargeting its old child") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (index in 1..8) storage.commit(navigationMessage("$index"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitNavigationReady()
                model.requestScrollToStorageIndex(7)
                val effect = model.awaitEffect()
                runtime.modify { it.revert(4) }
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) {
                        model.historyItems.first { it.generation > effect.generation && it.size > 0 }
                    }
                }
                assertNull(model.pendingScrollEffect.value)
                model.acknowledgeScrollEffect(effect)
                assertNull(model.pendingScrollEffect.value)
                assertEquals(3, assertIs<MessageHistoryItemViewModel>(model.historyItems.value.peek(0)).index)
            } finally {
                model.close()
            }
        }
    }

    test("sparse paging protects the latest valid visible chunks and rejects stale or foreign reports") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (i in 1..1_200) {
                    if (i % 3 == 0) storage.commit(navigationMessage("${i / 3}"))
                    else storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Clock.System.now())
                }
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitNavigationReady()
                val stale = model.historyItems.value
                model.page(stale, newer = false)
                val wide = model.historyItems.value
                assertEquals(HistoryPaging.MaxSize, wide.size)
                val visible = wide.peek(170) // Sparse storage index, not an ordinal cursor.
                val callerList = mutableListOf(visible)
                model.reportViewport(wide, callerList)
                callerList.clear() // Accepted reports must not borrow a mutable caller list.
                model.reportViewport(stale, listOf(stale.peek(0)))
                model.reportViewport(wide, listOf(
                    io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel(
                        999, kotlin.time.Duration.ZERO,
                    ),
                ))
                model.setFollowsLatest(wide, false)
                model.page(wide, newer = false)
                val older = model.historyItems.value
                assertTrue(older.size <= HistoryPaging.MaxSize)
                assertTrue(older.hasNewer)
                assertTrue((0 until older.size).any { older.peek(it) === visible })
                assertTrue(older.messageIndexes().zipWithNext().all { (a, b) -> a - b == 3 })
                model.setFollowsLatest(older, true)
                assertFalse(model.followsLatest.value, "Newest viewport is not newest storage.")

                model.reportViewport(older, listOf(visible))
                model.page(older, newer = true)
                val newer = model.historyItems.value
                assertTrue((0 until newer.size).any { newer.peek(it) === visible })
                assertTrue(newer.messageIndexes().zipWithNext().all { (a, b) -> a - b == 3 })
                assertTrue(newer.hasOlder)
            } finally {
                model.close()
            }
        }
    }

    test("visible Work Group identity protects its structural chunk rather than its child count") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(navigationMessage("one"))
                for (index in 2..20) storage.commit(StableFallbackJsonTool(
                    callId = "call-$index", name = "tool-$index",
                    arguments = JsonObject(emptyMap()), result = JsonPrimitive("done"), success = true,
                ))
                storage.commit(navigationMessage("seal"))
                for (index in 22..30) storage.commit(navigationMessage("$index"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitNavigationReady()
                val wide = model.historyItems.value
                val group = assertIs<WorkGroupHistoryItemViewModel>(wide.peek(wide.size - 2))
                assertEquals(19, group.itemCount)
                assertEquals(2..20, group.indexRange)
                model.reportViewport(wide, listOf(group))
                val bounded = model.historyItems.value
                assertEquals(12, bounded.size, "Nineteen children are one top-level item.")
                assertSame(group, bounded.peek(10))
                assertEquals(21, assertIs<MessageHistoryItemViewModel>(bounded.peek(9)).index)
                assertEquals(1, assertIs<MessageHistoryItemViewModel>(bounded.peek(11)).index)
            } finally {
                model.close()
            }
        }
    }

    test("active turn duration performs zero storage reads while idle and zero polling reads across 1 Hz timer ticks") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(
                    cwd = AgentCwd("env-test", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                ))
                storage.commit(navigationMessage("turn 1"), Clock.System.now())
            }
            var turnStartReads = 0
            var totalStorageReads = 0
            val original = runtime.storage
            val countingStorage = object : KodexAgentStorage by original {
                override suspend fun getLastCommitsIn(
                    range: IntRange,
                    types: Set<AgentCommitType>,
                    limit: Int,
                    expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    totalStorageReads++
                    if (types == AgentCommitType.TurnTerminalTypes) turnStartReads++
                    return original.getLastCommitsIn(range, types, limit, expectedRevertClock)
                }

                override suspend fun getFirstCommitsIn(
                    range: IntRange,
                    types: Set<AgentCommitType>,
                    limit: Int,
                    expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    totalStorageReads++
                    return original.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val latest = MutableStateFlow(1)
            val state = MutableStateFlow(false)
            val nonce = MutableStateFlow(10L)
            val running = MutableStateFlow(false)
            val scheduler = TestCoroutineScheduler()
            val owner = Job(coroutineContext[Job])
            val ownerScope = CoroutineScope(
                coroutineContext + owner + StandardTestDispatcher(scheduler) + scheduler,
            )
            val model = createAgentHistoryViewModel(
                AgentHistorySource(countingStorage, latest, state, nonce), ownerScope, running,
            )
            suspend fun settleUntil(condition: () -> Boolean) = withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    do { scheduler.runCurrent(); yield() } while (!condition())
                    scheduler.runCurrent()
                }
            }
            try {
                // 1. Idle load & seek: 0 TurnTerminalTypes reads for activeTurnStart.
                settleUntil { model.loadState.value == AgentHistoryLoadState.Ready }
                assertNull(model.activeTurnDuration.value)
                assertEquals(0, turnStartReads, "Idle history must not query active turn start")

                // 2. Starting an active turn evaluates turn start once; 10 seconds of 1 Hz ticks issue 0 storage reads.
                running.value = true
                settleUntil { model.activeTurnDuration.value != null }
                assertEquals(1, turnStartReads, "Active turn start must be evaluated once on turn activation")
                val readsAfterActivation = totalStorageReads
                repeat(10) {
                    scheduler.advanceTimeBy(1_000)
                    scheduler.runCurrent()
                }
                assertEquals(
                    readsAfterActivation,
                    totalStorageReads,
                    "1 Hz active turn timer ticks must be local-only with zero storage reads",
                )
                assertEquals(1, turnStartReads)
                assertTrue(model.activeTurnDuration.value != null)

                // 3. Real head advance re-evaluates once; subsequent ticks stay at 0 reads.
                runtime.modify { it.commit(navigationMessage("turn 1 follow-up"), Clock.System.now()) }
                latest.value = 2
                settleUntil { model.historyItems.value.size == 2 && turnStartReads == 2 }
                assertEquals(2, turnStartReads)
                val readsAfterHeadAdvance = totalStorageReads
                repeat(5) {
                    scheduler.advanceTimeBy(1_000)
                    scheduler.runCurrent()
                }
                assertEquals(readsAfterHeadAdvance, totalStorageReads)

                // 4. Stopping the turn clears activeTurnDuration with 0 additional storage reads.
                val readsBeforeStop = totalStorageReads
                running.value = false
                settleUntil { model.activeTurnDuration.value == null }
                assertEquals(readsBeforeStop, totalStorageReads, "Stopping active turn must issue zero storage reads")
            } finally {
                model.close()
                owner.cancel()
                settleUntil { owner.isCompleted }
                owner.join()
            }
        }
    }
}

private fun navigationMessage(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun HistoryItemWindow.messageIndexes(): List<Int> =
    List(size) { assertIs<MessageHistoryItemViewModel>(peek(it)).index }

private suspend fun AgentHistoryViewModel.awaitNavigationReady() = withContext(Dispatchers.Default) {
    withTimeout(5.seconds) {
        val state = loadState.first { it == AgentHistoryLoadState.Ready || it is AgentHistoryLoadState.Failed }
        check(state == AgentHistoryLoadState.Ready) { "$state" }
    }
}

private suspend fun AgentHistoryViewModel.awaitEffect(): HistoryScrollEffect =
    withContext(Dispatchers.Default) {
        withTimeout(5.seconds) { pendingScrollEffect.first { it != null }!! }
    }

private suspend fun AgentHistoryViewModel.page(window: HistoryItemWindow, newer: Boolean) {
    awaitNavigationReady()
    window[if (newer) 0 else window.size - 1]
    withContext(Dispatchers.Default) {
        withTimeout(5.seconds) { historyItems.first { it !== window } }
    }
    awaitNavigationReady()
}
