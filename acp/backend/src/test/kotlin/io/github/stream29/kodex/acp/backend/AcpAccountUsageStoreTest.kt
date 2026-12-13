@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.*
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    @Test
    fun inPlaceLaunchKeyChangeEvictsOldSlotFencesNonCancellableProbeAndReturnsNewStateToLiveWaiters() = runTest {
        val f = Fixture(this)
        val id = f.add(command = "agy", args = listOf("acp"))
        val oldStream = f.usage.getUsageFlow(id)
        val collected = async { oldStream.toList() }
        f.port.ignoreCancellation = true
        val waiter = async { f.usage.refreshUsage(id, null) }
        val inFlightProbe = f.port.calls.receive()
        runCurrent()

        // Edit launch args in place while the old probe is still running.
        f.clients.upsertClientConfig(id, "Agy v2", "host", "agy", listOf("acp", "--dangerously-skip-permissions"), emptyMap())
        runCurrent()

        // Old stream closes cleanly without publishing Available; live waiter settles to new slot's Idle without re-probing.
        assertTrue(collected.await().none { it is Available })
        assertEquals(Idle, waiter.await())
        assertTrue(f.port.calls.tryReceive().isFailure)

        // Late non-cancellable completion from the replaced probe must not pollute the new slot.
        inFlightProbe.complete(success())
        runCurrent()
        assertEquals(Idle, f.usage.getUsage(id))

        // Order 2: Probe publishes before upsert -> same-K rename preserves snapshot; K change clears snapshot & TTL.
        f.port.ignoreCancellation = false
        val probe2 = async { f.usage.refreshUsage(id, null) }
        f.port.calls.receive().complete(success())
        val available = assertIs<Available>(probe2.await())

        val stream2 = f.usage.getUsageFlow(id)
        val renameCollector = async { stream2.first() }
        assertEquals(available, renameCollector.await())
        // Same-K rename/defaults keeps slot & snapshot intact.
        f.clients.upsertClientConfig(id, "Agy Renamed", "host", "agy", listOf("acp", "--dangerously-skip-permissions"), mapOf("model" to "m"))
        assertEquals(available, f.usage.getUsage(id))

        // Failing cross-environment upsert must NOT evict the live slot.
        assertFailsWith<AcpClientConfigConflict> {
            f.clients.upsertClientConfig(id, "Wrong Env", "other-host", "agy", listOf("acp"), emptyMap())
        }
        assertEquals(available, f.usage.getUsage(id))

        // Changing K to a different command / isolated args / back (A -> B -> A) recomputes eligibility from scratch.
        f.clients.upsertClientConfig(id, "Codex", "host", "codex", emptyList(), emptyMap())
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient), f.usage.getUsage(id))
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient), f.usage.refreshUsage(id, null))
        assertTrue(f.port.calls.tryReceive().isFailure)

        f.clients.upsertClientConfig(id, "Isolated", "host", "/opt/bin/agy", listOf("--app-data-dir=/tmp/a"), emptyMap())
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedProfileArgs), f.usage.getUsage(id))
        assertTrue(f.port.calls.tryReceive().isFailure)

        f.port.online(false)
        f.clients.upsertClientConfig(id, "Back to Agy", "host", "agy", listOf("acp"), emptyMap())
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline, previous = null), f.usage.getUsage(id))
        f.port.online(true)
        runCurrent()
        assertEquals(Idle, f.usage.getUsage(id))
    }

    @Test
    fun crossInstanceStoreMutationFencesLateProbePublicationAndCloseRetiresActiveSlots() = runTest {
        val f = Fixture(this)
        val id = f.add(command = "agy", args = listOf("acp"))
        val waiter = async { f.usage.refreshUsage(id, null) }
        val pending = f.port.calls.receive()
        runCurrent()

        // Mutate the underlying store directly (bypassing local upsertAndEvict) to simulate another backend instance.
        f.configs.upsertClientConfig(id, "Remote Codex", "host", "codex", emptyList(), emptyMap())
        pending.complete(success())
        runCurrent()

        // Publication re-reads config under catalog lock, detects launch-key drift, retires old slot, and returns new state.
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient), waiter.await())
        assertEquals(Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient), f.usage.getUsage(id))

        // Caller cancellation propagates CancellationException without collapsing into slot replacement.
        f.clients.upsertClientConfig(id, "Agy", "host", "agy", listOf("acp"), emptyMap())
        val callerWaiter = async { f.usage.refreshUsage(id, null) }
        val probe2 = f.port.calls.receive()
        runCurrent()
        callerWaiter.cancel()
        assertFailsWith<CancellationException> { callerWaiter.await() }
        assertFalse(probe2.isCancelled)
        probe2.complete(success())
        runCurrent()
        assertIs<Available>(f.usage.getUsage(id))

        // Close retires all slots and rejects subsequent reads.
        f.usage.close()
        assertFailsWith<IllegalStateException> { f.usage.getUsage(id) }
    }

    private class Fixture(scope: TestScope) {
        var now = Instant.parse("2026-12-12T00:00:00Z")
        val port = Port()
        val configs = InMemoryAcpClientConfigStore()
        val usage = AcpAccountUsageStore(scope.backgroundScope, configs::getClientConfig, port, object : Clock {
            override fun now(): Instant = this@Fixture.now
        })
        val clients = AcpClientConfigService(scope.backgroundScope, configs, port, usage)
        suspend fun add(id: String = "client", command: String = "agy", args: List<String> = emptyList()): String =
            clients.upsertClientConfig(id, id, "host", command, args, emptyMap()).id
    }

    private class Port : AcpEnvironmentUsagePort, AcpEnvironmentBridgeProvider {
        val calls = Channel<CompletableDeferred<AcpShellExecutionResult>>(Channel.UNLIMITED)
        private val environments = MutableStateFlow(
            listOf(
                AcpEnvironmentDescriptor("host", "Host", online = true),
                AcpEnvironmentDescriptor("other-host", "Other", online = true),
            ),
        )
        var cancelled = false
        var ignoreCancellation = false
        fun online(value: Boolean) {
            environments.value = environments.value.map { if (it.environmentId == "host") it.copy(online = value) else it }
        }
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
            assertTrue(isAgyCommand(executable), "Unexpected usage executable: $executable")
            assertEquals(listOf("usage", "--json"), arguments)
            val result = CompletableDeferred<AcpShellExecutionResult>()
            calls.send(result)
            return if (ignoreCancellation) {
                withContext(NonCancellable) { result.await() }
            } else {
                try { result.await() } finally { cancelled = !kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive }
            }
        }
    }

    private companion object {
        fun shell(code: Int, text: String) = AcpShellExecutionResult.Completed(AcpShellCommandResult(code, text))
        fun success() = shell(0, """{"command":{"name":"usage","data":{"groups":[]}}}""")
    }
}
