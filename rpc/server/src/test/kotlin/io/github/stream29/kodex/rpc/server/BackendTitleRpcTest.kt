package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.cli.rpc.RpcGlobalEditor
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.cli.rpc.SessionViewStatus
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerationResult
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*

val backendTitleRpcTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("accepted submit survives borrowed frontend view and Settings close and updates surviving name observers") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = CompletableDeferred<Job>()
        val generator = SessionTitleGenerator { _, _, _ ->
            job.complete(currentCoroutineContext().job)
            entered.complete(Unit)
            release.await()
            SessionTitleGenerationResult.Generated("Keep backend naming alive")
        }
        withTitleFrontend(generator) { services, home ->
            val views = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()), { throw it })
            val otherViews = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()), { throw it })
            val globalSettings = RpcGlobalSettings.open(
                services.global, this, 80,
            )
            val popup = RpcGlobalEditor(globalSettings, services.global, this, home.toString())
            try {
                SystemCoroutineFileSystem.createDirectories(home)
                val agentId = services.global.createSession(home.toString(), FixtureDaemonId)
                val origin = views.open(agentId)
                val other = otherViews.open(agentId)
                val nonce = services.runtime.getCacheNonce(agentId)
                assertEquals("Session $agentId", other.current().settings.value.name)
                origin.current().submit(listOf(ContentItem.InputText("Name this accepted message")))
                entered.await()
                services.runtime.getRunningTurnFlow(agentId).first { !it }

                views.release(origin)
                views.close()
                views.join()
                popup.close()
                globalSettings.close()
                assertEquals(SessionViewStatus.Closed, origin.status.value)
                assertTrue(job.await().isActive)
                assertTrue(services.global.getSessionCatalog(false).single().isActive)

                release.complete(Unit)
                job.await().join()
                val observed = other.current().settings.first { it.name == "Keep backend naming alive" }
                assertEquals("Keep backend naming alive", observed.name)
                val tail = services.runtime.getLatestIndexFlow(agentId).first { position ->
                    val settings = services.runtime.getLastCommitsIn(
                        agentId, nonce, 0, position, AgentCommitType.SettingsTypes, 1,
                    ).lastOrNull()?.commit as? KodexAgentSettings
                    settings?.name == observed.name
                }
                assertEquals(
                    observed,
                    services.runtime.getLastCommitsIn(
                        agentId, nonce, 0, tail, AgentCommitType.SettingsTypes, 1,
                    ).last().commit as KodexAgentSettings,
                )
                val catalog = services.global.getSessionCatalog(false).single()
                assertEquals(observed.name, catalog.name)
                assertTrue(catalog.isActive)
                assertFalse(catalog.running)
                assertTrue(services.runtime.getLatestIndex(agentId) >= 2)
            } finally {
                release.complete(Unit)
                withContext(NonCancellable) {
                    popup.close()
                    globalSettings.close()
                    views.close()
                    otherViews.close()
                    views.join()
                    otherViews.join()
                }
            }
        }
    }

    test("real SettingsTimeline CAS rename defeats delayed output without repeating generation") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = CompletableDeferred<Job>()
        var calls = 0
        withTitleFrontend(SessionTitleGenerator { _, _, _ ->
            calls++
            job.complete(currentCoroutineContext().job)
            entered.complete(Unit)
            release.await()
            SessionTitleGenerationResult.Generated("Late automatic title")
        }) { services, _ ->
            val views = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()), { throw it })
            try {
                val agentId = services.global.createSession(".", FixtureDaemonId)
                val view = views.open(agentId)
                view.current().submit(listOf(ContentItem.InputText("First text")))
                entered.await()
                services.runtime.getRunningTurnFlow(agentId).first { !it }
                val old = checkNotNull(view.current().storage.getSettingsAt(services.runtime.getLatestIndex(agentId)))
                assertTrue(view.current().settings.compareAndSet(old, old.copy(name = "Explicit name wins")))
                release.complete(Unit)
                job.await().join()
                view.current().settings.first { it.name == "Explicit name wins" }
                assertEquals("Explicit name wins", services.global.getSessionCatalog(false).single().name)
                view.current().submit(listOf(ContentItem.InputText("Second text")))
                services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertEquals(1, calls)
            } finally {
                release.complete(Unit)
                withContext(NonCancellable) {
                    views.close()
                    views.join()
                }
            }
        }
    }

    test("RPC history replacement rejects cancellation-insensitive late output and reopens first-text eligibility") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val oldJob = CompletableDeferred<Job>()
        var calls = 0
        withTitleFrontend(SessionTitleGenerator { _, _, _ ->
            calls++
            if (calls == 1) {
                oldJob.complete(currentCoroutineContext().job)
                entered.complete(Unit)
                // Simulate a supplier that completes despite cancellation: the attempt fence,
                // not merely supplier cancellation, must reject this now-obsolete result.
                withContext(NonCancellable) { release.await() }
                SessionTitleGenerationResult.Generated("Obsolete generated name")
            } else {
                SessionTitleGenerationResult.Generated("Name replacement history")
            }
        }) { services, _ ->
            val views = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()), { throw it })
            try {
                val agentId = services.global.createSession(".", FixtureDaemonId)
                val view = views.open(agentId)
                view.current().submit(listOf(ContentItem.InputText("Obsolete text")))
                entered.await()
                services.runtime.getRunningTurnFlow(agentId).first { !it }
                val oldNonce = services.runtime.getCacheNonce(agentId)
                view.current().revertHistory(1, oldNonce)
                assertNotEquals(oldNonce, services.runtime.getCacheNonce(agentId))
                release.complete(Unit)
                oldJob.await().join()
                assertEquals(0, services.runtime.getLatestIndex(agentId))
                assertEquals("Session $agentId", checkNotNull(view.current().storage.getSettingsAt(0)).name)
                assertEquals("Session $agentId", services.global.getSessionCatalog(false).single().name)
                view.current().submit(listOf(ContentItem.InputText("Replacement text")))
                view.current().settings.first { it.name == "Name replacement history" }
                services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertEquals("Name replacement history", services.global.getSessionCatalog(false).single().name)
                assertEquals(2, calls)
            } finally {
                release.complete(Unit)
                withContext(NonCancellable) {
                    views.close()
                    views.join()
                }
            }
        }
    }

    test("manual rename locks built-in session against auto-title even when renamed to a Session N pattern") {
        var calls = 0
        withTitleFrontend(SessionTitleGenerator { _, _, _ ->
            calls++
            SessionTitleGenerationResult.Generated("Should not overwrite manual title")
        }) { services, _ ->
            val views = RpcSessionViews(this, services, MutableStateFlow(services.global.getModels()), { throw it })
            try {
                val agentId = services.global.createSession(".", FixtureDaemonId)
                val view = views.open(agentId)
                val initial = checkNotNull(view.current().storage.getSettingsAt(0))
                val targetName = "Session ${agentId.value + 999}"
                assertTrue(view.current().settings.compareAndSet(initial, initial.copy(name = targetName)))
                view.current().settings.first { it.name == targetName }
                view.current().submit(listOf(ContentItem.InputText("Trigger auto title if unlocked")))
                services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertEquals(0, calls)
                assertEquals(targetName, services.global.getSessionCatalog(false).single().name)
            } finally {
                withContext(NonCancellable) {
                    views.close()
                    views.join()
                }
            }
        }
    }
}

/** Only external suppliers are mocked; Session, runtime, storage and both RPC services are real. */
private suspend fun withTitleFrontend(
    generator: SessionTitleGenerator,
    block: suspend CoroutineScope.(RpcServices, Path) -> Unit,
) {
    val home = Path(SystemTemporaryDirectory, "kodex-title-frontend-${Random.nextLong()}")
    try {
        withServices(titleGenerator = generator) { backend, _ ->
            withInMemoryRpc(backend::register) { raw ->
                block(RpcServices(RestoringRpcClient(raw)), home)
            }
        }
    } finally {
        suspend fun remove(path: Path) {
            val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
            if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { remove(it) }
            SystemCoroutineFileSystem.delete(path)
        }
        withContext(NonCancellable) { remove(home) }
    }
}
