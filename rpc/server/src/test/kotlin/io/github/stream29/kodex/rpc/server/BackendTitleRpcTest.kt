package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerationResult
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

val backendTitleRpcTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("accepted submit survives removal of a borrowed name observer; other observers see the title") {
        val generatorJob = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            generatorJob.complete(currentCoroutineContext().job)
            release.await()
            SessionTitleGenerationResult.Generated("Keep backend naming alive")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val runtime = services.runtime
            assertEquals("Session $id", runtime.currentSettings(id).name)
            coroutineScope {
                val borrowed = launch(start = CoroutineStart.UNDISPATCHED) { runtime.getLatestIndexFlow(id).collect {} }
                val other = async(start = CoroutineStart.UNDISPATCHED) { runtime.awaitName(id, "Keep backend naming alive") }
                try {
                    runtime.submit(id, listOf(ContentItem.InputText("Name this accepted message")))
                    val job = generatorJob.await()
                    runtime.getRunningTurnFlow(id).first { !it }
                    borrowed.cancelAndJoin()
                    assertTrue(job.isActive)
                    assertTrue(services.global.getSessionCatalog(false).single().isActive)
                    release.complete(Unit)
                    job.join()
                    assertEquals(other.await(), runtime.currentSettings(id))
                    val catalog = services.global.getSessionCatalog(false).single()
                    assertEquals("Keep backend naming alive", catalog.name)
                    assertTrue(catalog.isActive)
                    assertFalse(catalog.running)
                } finally {
                    release.complete(Unit)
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
            val runtime = services.runtime
            try {
                runtime.submit(id, listOf(ContentItem.InputText("First text")))
                val job = generatorJob.await()
                runtime.getRunningTurnFlow(id).first { !it }
                val old = runtime.currentSettings(id)
                assertTrue(runtime.compareAndSetSettings(id, old, old.copy(name = "Explicit name wins")))
                release.complete(Unit)
                job.join()
                assertEquals("Explicit name wins", services.global.getSessionCatalog(false).single().name)
                runtime.submit(id, listOf(ContentItem.InputText("Second text")))
                runtime.getRunningTurnFlow(id).first { !it }
                assertEquals(1, calls)
            } finally {
                release.complete(Unit)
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
            val runtime = services.runtime
            try {
                runtime.submit(id, listOf(ContentItem.InputText("Obsolete text")))
                val job = oldJob.await()
                runtime.getRunningTurnFlow(id).first { !it }
                val nonce = runtime.getCacheNonce(id)
                runtime.revertHistory(id, 1, nonce)
                assertNotEquals(nonce, runtime.getCacheNonce(id))
                release.complete(Unit)
                job.join()
                assertEquals(0, runtime.getLatestIndex(id))
                assertEquals("Session $id", runtime.currentSettings(id).name)
                runtime.submit(id, listOf(ContentItem.InputText("Replacement text")))
                runtime.awaitName(id, "Name replacement history")
                assertEquals("Name replacement history", services.global.getSessionCatalog(false).single().name)
                assertEquals(2, calls)
            } finally {
                release.complete(Unit)
            }
        }
    }

    test("manual rename protects a Session N title against auto-title") {
        var calls = 0
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            calls++
            SessionTitleGenerationResult.Generated("Should not overwrite manual title")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val runtime = services.runtime
            val initial = runtime.currentSettings(id)
            val name = "Session ${id.value + 999}"
            assertTrue(runtime.compareAndSetSettings(id, initial, initial.copy(name = name)))
            runtime.submit(id, listOf(ContentItem.InputText("Trigger auto title if unlocked")))
            runtime.getRunningTurnFlow(id).first { !it }
            assertEquals(0, calls)
            assertEquals(name, services.global.getSessionCatalog(false).single().name)
        }
    }
}

private suspend fun AgentRuntimeRpc.currentSettings(id: AgentId, index: Int? = null): KodexAgentSettings =
    getLastCommitsIn(id, getCacheNonce(id), 0, index ?: getLatestIndex(id), AgentCommitType.SettingsTypes, 1)
        .last().commit as KodexAgentSettings

private suspend fun AgentRuntimeRpc.awaitName(id: AgentId, name: String): KodexAgentSettings {
    val index = getLatestIndexFlow(id).first { currentSettings(id, it).name == name }
    return currentSettings(id, index)
}
