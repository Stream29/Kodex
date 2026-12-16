package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val revertAndEditTest by testSuite {
    test("only ready entirely textual user messages round trip without trimming") {
        val text = "  第一行\n\n第二行  "
        fun ready(content: List<ContentItem>) =
            MessageHistoryItemState.Ready(StableUserMessage(content), Duration.ZERO)
        assertEquals(text, ready(listOf(ContentItem.InputText(text))).revertAndEditText())
        assertEquals(
            "one\n two ",
            ready(listOf(ContentItem.InputText("one\n"), ContentItem.OutputText(" two "))).revertAndEditText(),
        )
        assertEquals("", ready(emptyList()).revertAndEditText())
        assertNull(ready(listOf(ContentItem.InputImage("https://example.invalid/image"))).revertAndEditText())
        assertNull(
            ready(listOf(ContentItem.InputText(text), ContentItem.InputImage("data:image/png;base64,AA==")))
                .revertAndEditText(),
        )
        assertNull(
            MessageHistoryItemState.Ready(
                StableAssistantMessage(listOf(ContentItem.OutputText(text))), Duration.ZERO,
            ).revertAndEditText(),
        )
        assertNull(
            MessageHistoryItemState.Ready(
                StableDeveloperMessage(listOf(ContentItem.InputText(text))), Duration.ZERO,
            ).revertAndEditText(),
        )
        assertNull(
            MessageHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("History unavailable")),
            ).revertAndEditText(),
        )
        assertNull(null.revertAndEditText())
    }

    test("first user message reverts to empty history and replaces only its owner's draft") {
        val text = "  修改这条消息\n保留换行  "
        var seededRootAgentId: AgentId? = null
        val fixture = SessionViewModelTestFixture.create(
            this,
            seed = { backend, home ->
                seededRootAgentId = backend.seedHistory(
                    home,
                    "owner",
                    mapOf(1 to StableUserMessage(listOf(ContentItem.InputText(text)))),
                )
            },
        )
        try {
            val session = fixture.rpc.views.open(checkNotNull(seededRootAgentId))
            val other = fixture.persistedSession("other")
            val seededHead = withContext(Dispatchers.Default) { fixture.rpc.agentBusiness.observeHead(session.agentId).first() }
            val userIndex = seededHead.headIndex
            assertEquals(1, userIndex)
            val agent = requireNotNull(session.agent.value)
            val otherAgent = requireNotNull(other.agent.value)
            agent.composer.update("replace this draft", 0)
            otherAgent.composer.update("other draft", 3)
            val generation = withContext(Dispatchers.Default) {
                agent.history.requestScrollToStorageIndex(userIndex)
                withTimeout(5.seconds) {
                    agent.history.historyItems.first {
                        it.generation == seededHead.revertClock.value && agent.history.contains(it.generation, userIndex)
                    }.generation
                }
            }
            withContext(Dispatchers.Default) {
                revertAndEdit(agent, userIndex, generation, text)
                assertTrue(agent.head.value.revertClock != seededHead.revertClock)
                assertEquals(0, agent.head.value.headIndex)
                withTimeout(5.seconds) {
                    agent.history.historyItems.first {
                        it.generation == agent.head.value.revertClock.value && it.size == 0
                    }
                }
            }
            assertEquals(text, agent.composer.state.value.text)
            assertEquals(text.length, agent.composer.state.value.cursorOffset)
            assertEquals("other draft", otherAgent.composer.state.value.text)
            assertIs<AgentHistoryActionState.None>(agent.historyAction.value)
            assertEquals(TurnState.NotActive, agent.turnState.value)
        } finally {
            fixture.close()
        }
    }

    test("frontend waits for success and leaves draft unchanged on failure") {
        val fixture = SessionViewModelTestFixture.create(this)
        try {
            val real = requireNotNull(fixture.persistedSession("Draft owner").agent.value)
            real.composer.update("existing draft", 4)
            val original = real.composer.state.value
            val started = CompletableDeferred<Unit>()
            val result = CompletableDeferred<Unit>()
            val agent = object : AgentViewModel by real {
                override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) {
                    assertEquals(8, untilExclusive)
                    assertEquals(3L, expectedGeneration)
                    started.complete(Unit)
                    result.await()
                }
            }
            // Catch inside the child so the deliberate failure does not cancel the test scope.
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<IllegalStateException> { revertAndEdit(agent, 8, 3, "replacement") }
            }
            started.await()
            assertEquals(original, real.composer.state.value)
            result.completeExceptionally(IllegalStateException("storage failure"))
            waiting.await()
            assertEquals(original, real.composer.state.value)
        } finally {
            fixture.close()
        }
    }
}
