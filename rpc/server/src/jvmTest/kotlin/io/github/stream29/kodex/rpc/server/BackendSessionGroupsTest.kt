package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.rpc.withService
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val backendSessionGroupsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("two independent RPC clients share committed group changes and retain Session addressing") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            suspend fun directory(name: String): Path {
                val path = Path(home, name)
                SystemCoroutineFileSystem.createDirectories(path)
                return SystemCoroutineFileSystem.resolve(path)
            }
            // createSession and settings preserve the supplied cwd, even when the
            // temp directory has a symlink spelling (such as /var on macOS).
            val oldCwd = directory("project")
            val newCwd = directory("renamed-project")
            val oldPath = oldCwd.toString()
            val newPath = newCwd.toString()
            withInMemoryRpc(services::register) { writes ->
                withInMemoryRpc(services::register) { reads ->
                    val mutator = RestoringRpcClient(writes).withService<GlobalRpc>()
                    val runtime = RestoringRpcClient(writes).withService<AgentRuntimeRpc>()
                    val observer = RestoringRpcClient(reads).withService<GlobalRpc>()
                    suspend fun change(nonces: Flow<Long>, action: suspend () -> Unit) = coroutineScope {
                        val events = nonces.produceIn(this)
                        try {
                            val before = withTimeout(5.seconds) { events.receive() }
                            action()
                            withTimeout(5.seconds) {
                                while (events.receive() == before) { /* Drain repeats. */ }
                            }
                        } finally {
                            events.cancel()
                        }
                    }

                    assertTrue(observer.listSessionGroups().isEmpty())
                    var root: AgentId? = null
                    change(observer.getSessionGroupsNonceFlow()) { root = mutator.createSession(oldCwd) }
                    val sessionId = checkNotNull(root)
                    val page = observer.listSessionsInGroup(oldPath, false, 5)
                    assertEquals(sessionId, page.entries.single().rootAgentId)
                    assertEquals(0, page.hiddenCount)

                    runtime.keepAgentAlive(sessionId)
                    val settings = runtime.getLastCommitsIn(sessionId, runtime.getCacheNonce(sessionId), 0, Int.MAX_VALUE,
                        setOf(AgentCommitType.SettingsSnapshot), 1).single().commit as KodexAgentSettings
                    val renamed = settings.copy(name = "Grouped fixture")
                    change(observer.getSessionGroupNonceFlow(oldPath)) {
                        assertTrue(runtime.compareAndSetSettings(sessionId, settings, renamed))
                    }
                    assertEquals("Grouped fixture", observer.listSessionsInGroup(oldPath, false).entries.single().name)
                    change(observer.getSessionGroupsNonceFlow()) {
                        assertTrue(runtime.compareAndSetSettings(sessionId, renamed, renamed.copy(cwd = newCwd)))
                    }
                    assertEquals(listOf(newPath), observer.listSessionGroups().map { it.cwd })
                    assertTrue(observer.listSessionGroups().single().hasUnarchived)
                    assertTrue(observer.listSessionsInGroup(oldPath, true).entries.isEmpty())
                    change(observer.getSessionGroupsNonceFlow()) { mutator.archiveSession(sessionId) }
                    assertEquals(newPath, observer.listSessionGroups().single().cwd)
                    assertFalse(observer.listSessionGroups().single().hasUnarchived)
                    assertTrue(observer.listSessionsInGroup(newPath, false, 5).entries.isEmpty())
                    assertTrue(observer.listSessionsInGroup(newPath, true, 5).entries.single().archived)
                    change(observer.getSessionGroupsNonceFlow()) { mutator.unarchiveSession(sessionId) }
                    assertTrue(observer.listSessionGroups().single().hasUnarchived)
                    assertEquals(sessionId, observer.getSessionCatalog(false).single().rootAgentId)
                    change(observer.getSessionGroupNonceFlow(newPath)) { assertTrue(mutator.deleteSession(sessionId)) }
                    assertTrue(observer.listSessionGroups().isEmpty())
                }
            }
        }
    }
}
