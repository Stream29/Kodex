@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.*
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class AcpAccountUsageStoreTest {
    @Test
    fun staticUnsupportedNeverProbesAndOnlineChangesPreserveOnlyEligibleSnapshots() = runTest {
        val f = Fixture(this)
        val unsupported = f.add("non-agy", command = "codex")
        val isolated = f.add("isolated", args = listOf("--app-data-dir=custom"))
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient), f.usage.refreshUsage(unsupported, null))
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedProfileArgs), f.usage.refreshUsage(isolated, null))
        assertTrue(f.port.calls.tryReceive().isFailure)

        val id = f.add()
        val states = f.usage.getUsageFlow(id)
        assertEquals(Idle, states.first())
        val refreshing = async { f.usage.refreshUsage(id, null) }
        val call = f.port.calls.receive()
        assertEquals(Loading(), states.first())
        call.complete(success())
        val available = assertIs<Available>(refreshing.await())
        f.port.online(false)
        runCurrent()
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline, previous = available.snapshot), states.first())
        f.port.online(true)
        runCurrent()
        assertEquals(available, states.first())
    }

    @Test
    fun coalescesCallersAndTtlUsesServerClockWithoutAutoRetryingFailures() = runTest {
        val f = Fixture(this)
        val id = f.add()
        val readers = List(3) { async { f.usage.refreshUsage(id, null) } }
        val call = f.port.calls.receive()
        runCurrent()
        readers.first().cancelAndJoin()
        assertTrue(!call.isCancelled && f.port.calls.tryReceive().isFailure)
        call.complete(success())
        val available = assertIs<Available>(readers[1].await())
        assertEquals(available, readers[2].await())
        f.now += 59.seconds
        assertEquals(available, f.usage.refreshUsage(id, 60.seconds))
        assertTrue(f.port.calls.tryReceive().isFailure)
        f.now += 1.seconds
        val expired = async { f.usage.refreshUsage(id, 60.seconds) }
        f.port.calls.receive().complete(shell(1, "Please sign in to view account usage"))
        val notAuth = assertIs<Unavailable>(expired.await())
        assertEquals(AcpAccountUsageUnavailableReason.NotAuthenticated, notAuth.reason)
        assertNull(notAuth.previous)
        assertEquals(notAuth, f.usage.refreshUsage(id, 60.seconds))
        val recover = async { f.usage.refreshUsage(id, null) }
        f.port.calls.receive().complete(shell(1, "upstream HTTP 502"))
        val failed = assertIs<Failed>(recover.await())
        assertEquals(failed, f.usage.refreshUsage(id, 60.seconds))
        assertTrue(f.port.calls.tryReceive().isFailure)
        val manual = async { f.usage.refreshUsage(id, null) }
        f.port.calls.receive().complete(success())
        assertIs<Available>(manual.await())
    }

    @Test
    fun lateDisconnectAndLateSuccessReconcileCurrentAvailability() = runTest {
        val f = Fixture(this)
        val id = f.add()
        val staleGeneration = async { f.usage.refreshUsage(id, null) }
        val call = f.port.calls.receive()
        f.port.online(false)
        f.port.online(true)
        call.complete(AcpShellExecutionResult.EnvironmentOffline("generation 1 disconnected"))
        assertTrue("generation 1" in assertIs<Failed>(staleGeneration.await()).message)
        val lateSuccess = async { f.usage.refreshUsage(id, null) }
        val successCall = f.port.calls.receive()
        f.port.online(false)
        assertEquals(Loading(), f.usage.getUsage(id))
        successCall.complete(success())
        val offline = assertIs<Unavailable>(lateSuccess.await())
        assertEquals(AcpAccountUsageUnavailableReason.EnvironmentOffline, offline.reason)
        assertEquals(f.now, offline.previous?.fetchedAt)
    }

    @Test
    fun deletionCancelsTheProbeClosesTheStreamAndDoesNotResurrectTheSlot() = runTest {
        val f = Fixture(this)
        val id = f.add()
        val stream = f.usage.getUsageFlow(id)
        val collected = async { stream.toList() }
        val waiting = async { f.usage.refreshUsage(id, null) }
        val pending = f.port.calls.receive()
        assertTrue(f.clients.deleteClientConfig(id))
        pending.complete(success())
        runCurrent()
        assertTrue(waiting.isCancelled)
        assertTrue(f.port.cancelled)
        assertTrue(collected.await().none { it is Available })
        assertFailsWith<AcpClientNotFoundException> { f.usage.getUsage(id) }
        assertFailsWith<AcpClientNotFoundException> { f.usage.getUsageFlow(id) }
        assertFailsWith<AcpClientNotFoundException> { f.usage.refreshUsage(id, null) }
        f.add(id)
        assertEquals(Idle, f.usage.getUsage(id))
    }

    private class Fixture(scope: TestScope) {
        var now = Instant.parse("2026-12-12T00:00:00Z")
        val port = Port()
        private val configs = InMemoryAcpClientConfigStore()
        val usage = AcpAccountUsageStore(scope.backgroundScope, configs::getClientConfig, port, object : Clock {
            override fun now(): Instant = this@Fixture.now
        })
        val clients = AcpClientConfigService(scope.backgroundScope, configs, port, usage::deleteAndEvict)
        suspend fun add(id: String = "client", command: String = "agy", args: List<String> = emptyList()): String =
            clients.upsertClientConfig(id, id, "host", command, args, emptyMap()).id
    }

    private class Port : AcpEnvironmentUsagePort, AcpEnvironmentBridgeProvider {
        val calls = Channel<CompletableDeferred<AcpShellExecutionResult>>(Channel.UNLIMITED)
        private val environments = MutableStateFlow(listOf(AcpEnvironmentDescriptor("host", "Host", online = true)))
        var cancelled = false
        fun online(value: Boolean) { environments.value = listOf(environments.value.single().copy(online = value)) }
        override fun observeEnvironments() = environments
        override fun isOnline(environmentId: String) = resolveEnvironmentById(environmentId)?.online == true
        override fun listAcpEnvironments() = environments.value
        override fun resolveEnvironmentByName(name: String) = environments.value.find { it.displayName == name }
        override fun resolveEnvironmentById(environmentId: String) = environments.value.find { it.environmentId == environmentId }
        override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?):
            Pair<Long, AcpTransport> = error("No ACP transport should be opened")
        override suspend fun runExecutable(environmentId: String, executable: String, arguments: List<String>, timeoutMillis: Long):
            AcpShellExecutionResult {
            assertEquals("host", environmentId)
            assertEquals("agy", executable)
            assertEquals(listOf("usage", "--json"), arguments)
            val result = CompletableDeferred<AcpShellExecutionResult>()
            calls.send(result)
            return try { result.await() } finally { cancelled = !kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive }
        }
    }

    private companion object {
        fun shell(code: Int, text: String) = AcpShellExecutionResult.Completed(AcpShellCommandResult(code, text))
        fun success() = shell(0, """{"command":{"name":"usage","data":{"groups":[]}}}""")
    }
}
