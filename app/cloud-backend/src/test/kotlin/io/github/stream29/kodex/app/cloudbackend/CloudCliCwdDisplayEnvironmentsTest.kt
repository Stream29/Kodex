@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.contract.AgentCatalogItem
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.BoundedByteStream
import io.github.stream29.kodex.environment.host.BoundedByteStreamFactory
import io.github.stream29.kodex.environment.host.CommandRoute
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentCommandStore
import io.github.stream29.kodex.environment.host.EnvironmentDiagnostics
import io.github.stream29.kodex.environment.host.EnvironmentEnvInjector
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.EnvironmentOwnerDirectory
import io.github.stream29.kodex.environment.host.EnvironmentStore
import io.github.stream29.kodex.environment.host.InjectedEnvironment
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.OnShellsDiscovered
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.mcp.cloud.EnvironmentStdioMcpControl
import io.github.stream29.kodex.mcp.cloud.StdioMcpDirectory
import io.github.stream29.kodex.mcp.cloud.StdioMcpSnapshot
import io.github.stream29.kodex.mcp.cloud.StdioMcpStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class CloudCliCwdDisplayEnvironmentsTest {
    private class InMemoryEnvironmentStore(
        initialRecords: List<PersistedEnvironmentRecord>,
    ) : EnvironmentStore {
        private val lock = Any()
        private val records = linkedMapOf<EnvironmentId, PersistedEnvironmentRecord>().apply {
            for (record in initialRecords) put(record.environmentId, record)
        }
        private val generations = mutableMapOf<EnvironmentId, Long>()

        override val ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined

        override fun listEnvironments(): List<PersistedEnvironmentRecord> =
            synchronized(lock) { records.values.toList() }

        override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean =
            synchronized(lock) { records[environmentId]?.revokedAt != null }

        override fun upsertEnvironment(
            environmentId: EnvironmentId,
            displayName: String,
            osPlatform: OsPlatform,
            hostname: String,
        ): PersistedEnvironmentRecord = synchronized(lock) {
            val now = Instant.fromEpochSeconds(1_700_000_000L)
            val record = PersistedEnvironmentRecord(
                environmentId = environmentId,
                displayName = displayName,
                osPlatform = osPlatform,
                hostname = hostname,
                createdAt = records[environmentId]?.createdAt ?: now,
            )
            records[environmentId] = record
            record
        }

        override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
            synchronized(lock) {
                val existing = records[environmentId] ?: return null
                if (existing.revokedAt != null) return null
                val next = (generations[environmentId] ?: 0L) + 1L
                generations[environmentId] = next
                ConnectionGeneration(next)
            }

        override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean =
            synchronized(lock) { generations[environmentId] == generation.value }

        override fun updateEnvironmentHeartbeat(
            environmentId: EnvironmentId,
            heartbeatAt: Instant,
            generation: ConnectionGeneration,
        ): Boolean = synchronized(lock) {
            val existing = records[environmentId] ?: return false
            if (generations[environmentId] != generation.value) return false
            records[environmentId] = existing.copy(lastHeartbeatAt = heartbeatAt)
            true
        }

        override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? =
            synchronized(lock) { records[environmentId] }

        override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
            synchronized(lock) {
                val existing = records[environmentId] ?: return null
                if (existing.revokedAt != null) return null
                existing.copy(displayName = displayName).also { records[environmentId] = it }
            }
    }

    private class CountingEnvironmentOwnerDirectory : EnvironmentOwnerDirectory {
        private val lock = Any()
        private val leases = linkedMapOf<EnvironmentId, EnvironmentOwner>()
        private val snapshotCounter = AtomicInteger(0)
        val snapshotRequests = CopyOnWriteArrayList<List<EnvironmentId>>()

        val snapshotCalls: Int get() = snapshotCounter.get()

        override val changes: String = "test:env:changes"

        override fun takeover(id: EnvironmentId): String = "test:env:takeover:${id.value}"

        override suspend fun current(id: EnvironmentId): EnvironmentOwner? = synchronized(lock) { leases[id] }

        override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> {
            snapshotCounter.incrementAndGet()
            snapshotRequests += ids.toList()
            return synchronized(lock) {
                ids.mapNotNull { id -> leases[id]?.let { id to it } }.toMap()
            }
        }

        override suspend fun signal(channel: String) = Unit

        override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = synchronized(lock) {
            val current = leases[id]
            if (current != null && current.generation >= owner.generation) return false
            leases[id] = owner
            true
        }

        override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean =
            synchronized(lock) { leases[id] == owner }

        override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = synchronized(lock) {
            if (leases[id] != owner) return false
            leases.remove(id)
            true
        }

        override suspend fun <T> withSubscription(
            channel: String,
            capacity: Int,
            block: suspend (ReceiveChannel<*>) -> T,
        ): T {
            val ch = Channel<Unit>(capacity)
            return try {
                block(ch)
            } finally {
                ch.close()
            }
        }
    }

    private data class HubFixture(
        val store: InMemoryEnvironmentStore,
        val owners: CountingEnvironmentOwnerDirectory,
        val hub: EnvironmentConnectionHub,
    )

    private fun record(
        id: String,
        displayName: String,
        osPlatform: OsPlatform = OsPlatform.Macos,
        hostname: String = "host-$id",
        revokedAt: Instant? = null,
    ): PersistedEnvironmentRecord = PersistedEnvironmentRecord(
        environmentId = EnvironmentId(id),
        displayName = displayName,
        osPlatform = osPlatform,
        hostname = hostname,
        revokedAt = revokedAt,
        createdAt = Instant.fromEpochSeconds(1_700_000_000L),
    )

    private fun <T : Any> allocateWithoutConstructor(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return allocateInstance.invoke(unsafe, type) as T
    }

    private fun Any.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun createHubFixture(records: List<PersistedEnvironmentRecord>): HubFixture {
        val store = InMemoryEnvironmentStore(records)
        val owners = CountingEnvironmentOwnerDirectory()
        val stateLock = Any()
        val stdioMcp = EnvironmentStdioMcpControl(
            stateLock = stateLock,
            transport = { _, _, _ ->
                RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, "test stub")
            },
            directory = StdioMcpDirectory(object : StdioMcpStore {
                override suspend fun withChanges(block: suspend (ReceiveChannel<*>, ReceiveChannel<*>) -> Unit) = Unit
                override suspend fun read(ids: List<EnvironmentId>): Map<EnvironmentId, StdioMcpSnapshot> = emptyMap()
                override suspend fun update(
                    previous: Map<EnvironmentId, StdioMcpSnapshot>,
                    current: Map<EnvironmentId, StdioMcpSnapshot>,
                    ttlSeconds: Long,
                ) = Unit

                override fun forLog(failure: Throwable): Throwable = failure
            }),
        )
        val auth = object : EnvironmentAuthPort {
            override val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-test")
            override fun isTokenActive(tokenId: String): Boolean = true
            override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
            override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
            override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> =
                "agent-token" to "client-token"
        }
        val injector = object : EnvironmentEnvInjector {
            override suspend fun inject(
                environmentId: EnvironmentId,
                operation: EnvironmentOperation.SpawnTerminal,
                agentId: AgentId,
                invocationId: String?,
            ): InjectedEnvironment = InjectedEnvironment("cred-1", emptyMap())

            override suspend fun revokeCredential(credentialId: String) = Unit
            override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) = Unit
        }
        val commands = EnvironmentCommandStore { id, owner, _ ->
            object : CommandRoute {
                override val stream: String = "cmd:${id.value}:${owner.generation.value}"
                override suspend fun enqueue(key: String, kind: String, payload: String): Boolean = false
                override suspend fun missing(keys: Array<String>): List<String> = emptyList()
                override suspend fun peek(): List<String>? = null
                override suspend fun reply(key: String): String? = null
                override suspend fun release(key: String) = Unit
                override suspend fun claim(key: String, entryId: String): String? = null
                override suspend fun admit(key: String): Boolean = false
                override suspend fun finish(key: String, reply: String) = Unit
            }
        }
        val streams = object : BoundedByteStreamFactory {
            override suspend fun create(
                id: String,
                owner: String,
                direction: String,
                generation: Long,
                creatorWrites: Boolean,
                ttl: Duration,
                metadata: String,
            ): BoundedByteStream = error("Unexpected byte stream creation")

            override suspend fun claim(id: String, owner: String, direction: String): BoundedByteStream.Claim =
                BoundedByteStream.Claim.Forbidden
        }
        val channel = EnvironmentChannel(
            stateLock = stateLock,
            onStdioConnected = { _, _, _ -> },
            onStdioDisconnected = { },
            onStdioState = { _, _ -> },
            admitStdio = { _, _, _ -> false },
            store = store,
            auth = auth,
            injector = injector,
            onShellsDiscovered = OnShellsDiscovered { _, _, _ -> },
            onRevoked = OnEnvironmentRevoked { false to emptyList() },
            owners = owners,
            commands = commands,
            replicaId = "replica-test",
            config = EnvironmentHubConfig(),
            clock = Clock.System,
            openAcp = { _, _ -> },
            diagnostics = object : EnvironmentDiagnostics {
                override fun forLog(failure: Throwable): Throwable = failure
                override fun describe(failure: Throwable): String = failure.message ?: failure::class.simpleName.orEmpty()
            },
            streams = streams,
            rateLimiter = IpAttemptLimiter { true },
            newEnrollmentToken = { "token" },
        )
        val hub = allocateWithoutConstructor(EnvironmentConnectionHub::class.java).apply {
            setField("channel", channel)
            setField("stdioMcp", stdioMcp)
            setField("backendUrlProvider", { "" })
        }
        return HubFixture(store = store, owners = owners, hub = hub)
    }

    private fun createCloudCliBackend(
        admission: CloudAdmission,
        bridge: CloudEnvironmentRuntimeBridge,
    ): CloudCliBackend = allocateWithoutConstructor(CloudCliBackend::class.java).apply {
        setField("admission", admission)
        setField("environmentBridge", bridge)
    }

    @Test
    fun mountedHubReturnsFullInventoryWithZeroOwnerSnapshotsWhileGetEnvironmentsReadsOwners() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val fixture = createHubFixture(
                listOf(
                    record("env-mac", "macbook", OsPlatform.Macos),
                    record("env-linux", "linux-box", OsPlatform.Linux),
                    record("env-revoked", "retired-box", OsPlatform.Linux, revokedAt = Instant.fromEpochSeconds(1_700_000_100L)),
                ),
            )
            assertTrue(
                fixture.owners.claim(
                    EnvironmentId("env-mac"),
                    EnvironmentOwner(ConnectionGeneration(5L), "replica-1", "/Users/dev/.kodex"),
                ),
            )

            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = Dispatchers.Unconfined)
            bridge.attachHub(fixture.hub)
            val admission = CloudAdmission(scope) {}
            val cliBackend = createCloudCliBackend(admission, bridge)

            assertEquals(0, fixture.owners.snapshotCalls)

            val viaBackend = cliBackend.getEnvironmentsForCwdDisplay()
            val viaAdmissionRead = admission.read { bridge.currentMount()?.environments.orEmpty() }
            assertEquals(viaBackend, viaAdmissionRead)
            assertEquals(
                listOf(
                    Triple("env-mac", "macbook", EnvironmentStatus.Offline),
                    Triple("env-linux", "linux-box", EnvironmentStatus.Offline),
                    Triple("env-revoked", "retired-box", EnvironmentStatus.Revoked),
                ),
                viaBackend.map { Triple(it.environmentId.value, it.displayName, it.status) },
            )
            assertEquals(0, fixture.owners.snapshotCalls)

            val liveViaBridge = bridge.getEnvironments()
            assertEquals(1, fixture.owners.snapshotCalls)
            assertEquals(
                listOf(EnvironmentId("env-mac"), EnvironmentId("env-linux"), EnvironmentId("env-revoked")),
                fixture.owners.snapshotRequests.single(),
            )
            assertEquals(
                listOf(
                    Triple("env-mac", EnvironmentStatus.Online, ConnectionGeneration(5L)),
                    Triple("env-linux", EnvironmentStatus.Offline, null),
                    Triple("env-revoked", EnvironmentStatus.Revoked, null),
                ),
                liveViaBridge.map { Triple(it.environmentId.value, it.status, it.connectionGeneration) },
            )

            val liveViaBackend = cliBackend.getEnvironments()
            assertEquals(liveViaBridge, liveViaBackend)
            assertEquals(2, fixture.owners.snapshotCalls)

            // Subsequent display reads still trigger zero additional owner snapshots.
            assertEquals(viaBackend, cliBackend.getEnvironmentsForCwdDisplay())
            assertEquals(2, fixture.owners.snapshotCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onlineLeaseTransitionsDoNotChangeAgentListCwdOrTriggerOwnerSnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val macId = EnvironmentId("env-mac")
            val fixture = createHubFixture(
                listOf(
                    record("env-mac", "macbook", OsPlatform.Macos),
                    record("env-other", "unrelated-node", OsPlatform.Linux),
                ),
            )
            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = Dispatchers.Unconfined)
            bridge.attachHub(fixture.hub)
            val admission = CloudAdmission(scope) {}
            val cliBackend = createCloudCliBackend(admission, bridge)

            val page = AgentCatalogPage(
                items = listOf(
                    AgentCatalogItem(
                        agentId = AgentId(10),
                        rootAgentId = AgentId(10),
                        parentAgentId = null,
                        sessionType = AgentSessionType.Active.wireName,
                        name = "root-mac",
                        state = AgentState.UserMessage,
                        running = true,
                        cwd = AgentCwd("env-mac", "/repo"),
                        createdAt = Instant.fromEpochSeconds(10L),
                        updatedAt = Instant.fromEpochSeconds(20L),
                    ),
                    AgentCatalogItem(
                        agentId = AgentId(11),
                        rootAgentId = AgentId(10),
                        parentAgentId = AgentId(10),
                        sessionType = AgentSessionType.Subagent.wireName,
                        name = "child-mac",
                        state = AgentState.Completed.Success,
                        running = false,
                        cwd = AgentCwd("env-mac", "/repo/sub"),
                        createdAt = Instant.fromEpochSeconds(11L),
                        updatedAt = Instant.fromEpochSeconds(21L),
                    ),
                ),
                hasMore = false,
            )
            val engine = object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage = page

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> =
                    cliBackend.getEnvironmentsForCwdDisplay()
            }.engine()

            suspend fun runAgentList(): List<Pair<String, Boolean>> {
                val body = engine.runCliText("agent", "list")
                val envelope = Json.parseToJsonElement(body).jsonObject
                assertEquals(JsonPrimitive(true), envelope["ok"])
                return envelope.getValue("result").jsonObject.getValue("items").jsonArray.map { row ->
                    val obj = row.jsonObject
                    obj.getValue("cwd").jsonPrimitive.content to obj.getValue("running").jsonPrimitive.boolean
                }
            }

            val expected = listOf("macbook:/repo" to true, "macbook:/repo/sub" to false)

            // 1. Offline
            assertEquals(expected, runAgentList())
            assertEquals(0, fixture.owners.snapshotCalls)

            // 2. Online generation 1
            val gen1 = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/Users/dev/.kodex")
            assertTrue(fixture.owners.claim(macId, gen1))
            assertEquals(expected, runAgentList())
            assertEquals(0, fixture.owners.snapshotCalls)

            // 3. Online generation 2 (takeover / reconnect)
            val gen2 = EnvironmentOwner(ConnectionGeneration(2L), "replica-b", "/Users/dev/.kodex")
            assertTrue(fixture.owners.claim(macId, gen2))
            assertEquals(expected, runAgentList())
            assertEquals(0, fixture.owners.snapshotCalls)

            // Confirm the live owner projection really sees generation 2 when explicitly queried.
            val live = bridge.getEnvironments().single { it.environmentId == macId }
            assertEquals(EnvironmentStatus.Online, live.status)
            assertEquals(ConnectionGeneration(2L), live.connectionGeneration)
            assertEquals(1, fixture.owners.snapshotCalls)

            // 4. Back to offline
            assertTrue(fixture.owners.release(macId, gen2))
            assertEquals(expected, runAgentList())
            assertEquals(1, fixture.owners.snapshotCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun renameAndRefreshIsImmediatelyVisibleWithoutCrossRequestCaching() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val macId = EnvironmentId("env-mac")
            val fixture = createHubFixture(
                listOf(
                    record("env-mac", "macbook-before", OsPlatform.Macos),
                    record("env-extra", "extra", OsPlatform.Linux),
                ),
            )
            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = Dispatchers.Unconfined)
            bridge.attachHub(fixture.hub)
            val admission = CloudAdmission(scope) {}
            val cliBackend = createCloudCliBackend(admission, bridge)

            assertEquals(
                "macbook-before",
                cliBackend.getEnvironmentsForCwdDisplay().single { it.environmentId == macId }.displayName,
            )
            assertEquals(0, fixture.owners.snapshotCalls)

            // Rename via inventory refreshes environmentsFlow; subsequent display read sees new name with 0 new snapshots.
            fixture.hub.channel.inventory.rename(macId, "macbook-after")
            val snapshotsAfterRename = fixture.owners.snapshotCalls
            assertEquals(
                "macbook-after",
                cliBackend.getEnvironmentsForCwdDisplay().single { it.environmentId == macId }.displayName,
            )
            assertEquals(snapshotsAfterRename, fixture.owners.snapshotCalls)

            // Out-of-band store rename followed by refreshEnvironments() is also visible immediately on the next read.
            fixture.store.renameEnvironment(macId, "macbook-final")
            fixture.hub.channel.inventory.refreshEnvironments()
            val snapshotsAfterRefresh = fixture.owners.snapshotCalls
            assertEquals(
                "macbook-final",
                cliBackend.getEnvironmentsForCwdDisplay().single { it.environmentId == macId }.displayName,
            )
            assertEquals(snapshotsAfterRefresh, fixture.owners.snapshotCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unmountedDetachedAndReattachedHubReadsActiveHubWithoutCapturingOldHub() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val first = createHubFixture(listOf(record("env-1", "alpha", OsPlatform.Linux)))
            val second = createHubFixture(listOf(record("env-2", "beta", OsPlatform.Macos)))
            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = Dispatchers.Unconfined)
            val admission = CloudAdmission(scope) {}
            val cliBackend = createCloudCliBackend(admission, bridge)

            // Unmounted bridge returns empty list.
            assertEquals(emptyList(), cliBackend.getEnvironmentsForCwdDisplay())
            assertEquals(0, first.owners.snapshotCalls)
            assertEquals(0, second.owners.snapshotCalls)

            // Attach first hub.
            bridge.attachHub(first.hub)
            assertEquals(listOf("alpha"), cliBackend.getEnvironmentsForCwdDisplay().map { it.displayName })
            assertEquals(0, first.owners.snapshotCalls)

            // Detaching an unrelated hub leaves the mounted hub intact.
            bridge.detachHub(second.hub)
            assertEquals(listOf("alpha"), cliBackend.getEnvironmentsForCwdDisplay().map { it.displayName })
            assertEquals(0, first.owners.snapshotCalls)

            // Detaching the mounted hub returns empty list.
            bridge.detachHub(first.hub)
            assertEquals(emptyList(), cliBackend.getEnvironmentsForCwdDisplay())
            assertEquals(0, first.owners.snapshotCalls)

            // Attach first hub and directly switch to second hub via attachHub: must read second hub, never capture first.
            bridge.attachHub(first.hub)
            assertEquals(listOf("alpha"), cliBackend.getEnvironmentsForCwdDisplay().map { it.displayName })
            bridge.attachHub(second.hub)
            assertEquals(listOf("beta"), cliBackend.getEnvironmentsForCwdDisplay().map { it.displayName })
            assertEquals(0, first.owners.snapshotCalls)
            assertEquals(0, second.owners.snapshotCalls)

            // Mutating the old hub after replacement must not affect reads from the bridge.
            first.hub.channel.inventory.rename(EnvironmentId("env-1"), "alpha-stale")
            assertEquals(listOf("beta"), cliBackend.getEnvironmentsForCwdDisplay().map { it.displayName })
            assertEquals(0, second.owners.snapshotCalls)

            // Detaching the second hub returns empty list again.
            bridge.detachHub(second.hub)
            assertEquals(emptyList(), cliBackend.getEnvironmentsForCwdDisplay())
            assertEquals(0, second.owners.snapshotCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun admissionStoppingRejectsCwdDisplayReadWithBackendStopping() = runBlocking {
        val fixture = createHubFixture(listOf(record("env-mac", "macbook", OsPlatform.Macos)))
        val bridge = CloudEnvironmentRuntimeBridge(dispatcher = Dispatchers.Unconfined)
        bridge.attachHub(fixture.hub)

        val stoppedScope = CoroutineScope(Job().apply { cancel() })
        val stoppedScopeAdmission = CloudAdmission(stoppedScope) {}
        val stoppedBackend = createCloudCliBackend(stoppedScopeAdmission, bridge)

        assertFailsWith<BackendStopping> {
            stoppedBackend.getEnvironmentsForCwdDisplay()
        }
        assertFailsWith<BackendStopping> {
            stoppedScopeAdmission.read { bridge.currentMount()?.environments.orEmpty() }
        }
        assertEquals(0, fixture.owners.snapshotCalls)

        val activeScope = CoroutineScope(SupervisorJob())
        try {
            val rejectingAdmission = CloudAdmission(activeScope) { throw BackendStopping() }
            val rejectingBackend = createCloudCliBackend(rejectingAdmission, bridge)

            assertFailsWith<BackendStopping> {
                rejectingBackend.getEnvironmentsForCwdDisplay()
            }
            assertFailsWith<BackendStopping> {
                rejectingAdmission.read { bridge.currentMount()?.environments.orEmpty() }
            }
            assertEquals(0, fixture.owners.snapshotCalls)
        } finally {
            activeScope.cancel()
        }
    }
}
