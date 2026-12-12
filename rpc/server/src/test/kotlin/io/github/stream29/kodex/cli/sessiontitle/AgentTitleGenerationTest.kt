package io.github.stream29.kodex.cli.sessiontitle

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.server.FixtureAgentSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val agentTitleGenerationTest by testSuite {
    test("eligibility is read-only and launches at most one same-epoch request") {
        coroutineScope {
            val id = AgentId(1)
            val storage = InMemoryKodexAgentStorage(FixtureAgentSettings, id)
            val epoch = storage.currentHead().revertClock
            val release = CompletableDeferred<Unit>()
            var name: String? = null
            var calls = 0
            var configured = SessionTitleSettings()
            var root = true
            var queued = emptyList<TurnControl>()
            val service = BackendSessionTitleService(
                backgroundScope = this,
                readStorage = { storage },
                isRootAgent = { root },
                getSessionName = { name },
                readControls = { ControlsSnapshot(0, queued) },
                compareAndSetDefaultSessionName = { _, title -> name = title; true },
                settings = { configured },
                generator = SessionTitleGenerator { text, model, effort ->
                    assertEquals("First usable text", text)
                    assertEquals(DefaultSessionTitleModel, model)
                    assertEquals(ReasoningEffort.Low, effort)
                    calls++
                    release.await()
                    SessionTitleGenerationResult.Generated("Generated name")
                },
            )
            val content = listOf(ContentItem.InputText("  "), ContentItem.InputText("First usable text"))
            assertNull(service.prepareSubmitTitle(id, epoch, content))
            configured = SessionTitleSettings(providerId = "title-provider")
            assertNull(service.prepareSubmitTitle(id, epoch, listOf(ContentItem.InputText("  "))))
            assertNull(service.prepareSubmitTitle(id, RevertClock(epoch.value + 1L), content))
            root = false
            assertNull(service.prepareSubmitTitle(id, epoch, content))
            root = true
            queued = listOf(TurnControl.Steer("earlier", epoch, listOf(StableUserMessage(content))))
            assertNull(service.prepareSubmitTitle(id, epoch, content))
            queued = emptyList()
            assertNotNull(service.prepareSubmitTitle(id, epoch, content)) // The caller never submits this one.
            val first = assertNotNull(service.prepareSubmitTitle(id, epoch, content))
            val concurrent = assertNotNull(service.prepareSubmitTitle(id, epoch, content))
            service.launchPreparedTitle(first)
            service.launchPreparedTitle(concurrent)
            assertNull(service.prepareSubmitTitle(id, epoch, content))
            release.complete(Unit)
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            assertEquals(1, calls)
            assertEquals("Generated name", name)
            assertNull(service.prepareSubmitTitle(id, epoch, content))
        }
    }
}
