package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerationResult
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val backendTitleRpcTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("accepted submit survives removal of a borrowed head observer; other observers see the title") {
        val generatorJob = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            generatorJob.complete(currentCoroutineContext().job)
            release.await()
            SessionTitleGenerationResult.Generated("Keep backend naming alive")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val agent = services.agent
            assertEquals("Session $id", agent.currentSettings(id).name)
            coroutineScope {
                val titleJob = services.sessionTitles.attach(this, id)
                val borrowed = launch(start = CoroutineStart.UNDISPATCHED) { agent.observeHead(id).collect {} }
                val other = async(start = CoroutineStart.UNDISPATCHED) { agent.awaitName(id, "Keep backend naming alive") }
                try {
                    agent.submit(id, TurnControlRequests.Submit("submit-1", listOf(ContentItem.InputText("Name this accepted message"))))
                    val job = withTimeout(5.seconds) { generatorJob.await() }
                    borrowed.cancelAndJoin()
                    assertTrue(job.isActive)
                    release.complete(Unit)
                    job.join()
                    assertEquals(other.await(), agent.currentSettings(id))
                    val catalog = services.global.getSessionCatalog(false).single()
                    assertEquals("Keep backend naming alive", catalog.name)
                    assertFalse(catalog.running)
                } finally {
                    release.complete(Unit)
                    titleJob.cancelAndJoin()
                }
            }
        }
    }

    test("settings CAS rename defeats delayed output without repeating generation") {
        val generatorJob = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            calls++
            generatorJob.complete(currentCoroutineContext().job)
            release.await()
            SessionTitleGenerationResult.Generated("Late automatic title")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val agent = services.agent
            coroutineScope {
                val titleJob = services.sessionTitles.attach(this, id)
                try {
                    agent.submit(id, TurnControlRequests.Submit("submit-1", listOf(ContentItem.InputText("First text"))))
                    val job = withTimeout(5.seconds) { generatorJob.await() }
                    val old = agent.currentSettings(id)
                    assertTrue(agent.compareAndSetSettings(id, old, old.copy(name = "Explicit name wins")))
                    release.complete(Unit)
                    job.join()
                    assertEquals("Explicit name wins", services.global.getSessionCatalog(false).single().name)
                    agent.submit(id, TurnControlRequests.Submit("submit-2", listOf(ContentItem.InputText("Second text"))))
                    delay(50)
                    assertEquals(1, calls)
                } finally {
                    release.complete(Unit)
                    titleJob.cancelAndJoin()
                }
            }
        }
    }

    test("history replacement rejects cancellation-insensitive late output and reopens first-text eligibility") {
        val oldJob = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            if (++calls == 1) {
                oldJob.complete(currentCoroutineContext().job)
                withContext(NonCancellable) { release.await() }
                SessionTitleGenerationResult.Generated("Obsolete generated name")
            } else {
                SessionTitleGenerationResult.Generated("Name replacement history")
            }
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val agent = services.agent
            val storage = services.sessionRepository.getAgentStorage(id) as MutableKodexAgentStorage
            coroutineScope {
                val titleJob = services.sessionTitles.attach(this, id)
                try {
                    val f1 = storage.currentMainTrackFrontier()
                    storage.commitIfAt(
                        f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                        listOf(StableUserMessage(listOf(ContentItem.InputText("Obsolete text")))),
                    )
                    val job = withTimeout(5.seconds) { oldJob.await() }
                    val beforeRevert = storage.currentMainTrackFrontier()
                    val revertedHead = storage.revertTo(beforeRevert.revertClock, beforeRevert.turnClock, 0)
                    assertNotEquals(beforeRevert.revertClock, revertedHead.revertClock)
                    release.complete(Unit)
                    job.join()
                    assertEquals(0, agent.getHead(id).headIndex)
                    assertEquals("Session $id", agent.currentSettings(id).name)
                    val f2 = storage.currentMainTrackFrontier()
                    storage.commitIfAt(
                        f2.revertClock, f2.turnClock, f2.mainTrackIndex,
                        listOf(StableUserMessage(listOf(ContentItem.InputText("Replacement text")))),
                    )
                    withTimeout(5.seconds) { agent.awaitName(id, "Name replacement history") }
                    assertEquals("Name replacement history", services.global.getSessionCatalog(false).single().name)
                    assertEquals(2, calls)
                } finally {
                    release.complete(Unit)
                    titleJob.cancelAndJoin()
                }
            }
        }
    }

    test("manual rename protects a Session N title against auto-title and one-shot stateless generation respects manual rename") {
        var calls = 0
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            calls++
            SessionTitleGenerationResult.Generated("Should not overwrite manual title")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val agent = services.agent
            val storage = services.sessionRepository.getAgentStorage(id) as MutableKodexAgentStorage
            val initial = agent.currentSettings(id)
            val name = "Session ${id.value + 999}"
            assertTrue(agent.compareAndSetSettings(id, initial, initial.copy(name = name)))
            val frontier = storage.currentMainTrackFrontier()
            storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                listOf(StableUserMessage(listOf(ContentItem.InputText("Trigger auto title if unlocked")))),
            )
            assertFalse(services.sessionTitles.generateIfEligible(id))
            assertEquals(0, calls)
            assertEquals(name, services.global.getSessionCatalog(false).single().name)
        }
    }
}

private suspend fun BackendAgentService.currentSettings(id: AgentId, index: Int? = null): KodexAgentSettings {
    val head = getHead(id)
    val toIndex = index ?: head.headIndex
    return getLastCommitsIn(
        id,
        BusinessRequests.HistoryPage(head.revertClock.value, 0, toIndex, AgentCommitType.SettingsTypes, 1),
    ).last().commit as KodexAgentSettings
}

private suspend fun BackendAgentService.awaitName(id: AgentId, name: String): KodexAgentSettings {
    val head = observeHead(id).first { h ->
        h.headIndex >= 0 && currentSettings(id, h.headIndex).name == name
    }
    return currentSettings(id, head.headIndex)
}
