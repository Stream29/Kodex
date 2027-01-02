@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val TestProtocolVersion = "0.24.0"
private val TestBackendInstanceId = BackendInstanceId("backend-instance-test")
private val TestTenantOwner = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000011"))
private val FixedInstant = Instant.fromEpochSeconds(1_700_000_000L)

private object FixedTestClock : Clock {
    override fun now(): Instant = FixedInstant
}

private object TestDiagnostics : EnvironmentDiagnostics {
    override fun forLog(failure: Throwable): Throwable = failure
    override fun describe(failure: Throwable): String = failure.message ?: failure::class.simpleName.orEmpty()
}

private object TestAuthPort : EnvironmentAuthPort {
    override val backendInstanceId: BackendInstanceId = TestBackendInstanceId
    override fun isTokenActive(tokenId: String): Boolean = true
    override fun findRevokedConnections(connections: Collection<ActiveConnectionAuthCheck>): Set<ActiveConnectionAuthCheck> = emptySet()
    override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
    override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
    override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> = "tok" to "secret"
}

private object TestInjector : EnvironmentEnvInjector {
    override suspend fun inject(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation.SpawnTerminal,
        agentId: AgentId,
        invocationId: String?,
    ): InjectedEnvironment = InjectedEnvironment("cred", emptyMap())

    override suspend fun revokeCredential(credentialId: String) = Unit
    override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) = Unit
}

private object TestStreams : BoundedByteStreamFactory {
    override suspend fun create(
        id: String,
        owner: String,
        direction: String,
        generation: Long,
        creatorWrites: Boolean,
        ttl: Duration,
        metadata: String,
    ): BoundedByteStream = error("unused in handshake tests")

    override suspend fun claim(id: String, owner: String, direction: String): BoundedByteStream.Claim = BoundedByteStream.Claim.Gone
}

private object IdleCommandRoute : CommandRoute {
    override val stream: String = "test:commands"
    override suspend fun <T> withCallReply(block: suspend (key: String, wakeups: ReceiveChannel<Unit>) -> T): T {
        val wakeups = Channel<Unit>(1)
        return try {
            block("k", wakeups)
        } finally {
            wakeups.close()
        }
    }

    override suspend fun enqueue(key: String, kind: String, payload: String): CommandEnqueueResult = CommandEnqueueResult.Enqueued
    override suspend fun missing(keys: Array<String>): List<String> = emptyList()
    override suspend fun peek(): CommandPeek = CommandPeek.Empty
    override suspend fun reply(key: String): String? = null
    override suspend fun release(key: String) = Unit
    override suspend fun claim(key: String, entryId: String): CommandClaim = CommandClaim.Skipped
    override suspend fun admit(key: String): Boolean = true
    override suspend fun finish(key: String, reply: String): CommandFinishResult = CommandFinishResult.Written
}

private class ScriptedFrameSession(
    hello: EnvironmentControlFrame.AgentHello,
    private val onSendControl: suspend (EnvironmentControlFrame) -> Unit = {},
) : EnvironmentFrameSession {
    private val incoming = Channel<EnvironmentFrame>(Channel.UNLIMITED)
    val closes = CopyOnWriteArrayList<EnvironmentClose>()
    private val closedDeferred = CompletableDeferred<EnvironmentClose?>()

    init {
        sendIncoming(hello)
    }

    fun sendIncoming(frame: EnvironmentControlFrame) {
        val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame).encodeToByteArray()
        incoming.trySend(EnvironmentFrame.Text(fin = true, data = encoded))
    }

    fun closeIncoming() {
        closedDeferred.complete(null)
        incoming.close()
    }

    override suspend fun receive(): EnvironmentFrame? = incoming.receiveCatching().getOrNull()
    override suspend fun send(frame: EnvironmentFrame) = Unit
    override suspend fun sendControl(frame: EnvironmentControlFrame) {
        onSendControl(frame)
    }

    override suspend fun awaitClose(): EnvironmentClose? = closedDeferred.await()
    override suspend fun close(reason: EnvironmentClose) {
        closes.add(reason)
        closedDeferred.complete(reason)
        incoming.close()
    }
}

private class PassiveOpenFrameSession : EnvironmentFrameSession {
    override suspend fun receive(): EnvironmentFrame? = null
    override suspend fun send(frame: EnvironmentFrame) = Unit
    override suspend fun sendControl(frame: EnvironmentControlFrame) = Unit
    override suspend fun awaitClose(): EnvironmentClose? = null
    override suspend fun close(reason: EnvironmentClose) = Unit
}

private class FakePresealGate(
    private val events: MutableList<String>? = null,
    private val onExitCommitWindow: (() -> Unit)? = null,
) : ExternalPresealGate {
    private val lock = Any()

    @Volatile
    var presealPending: Boolean = false

    @Volatile
    var failClosedPendingFence: Boolean = false

    @Volatile
    var sealedFlag: Boolean = false

    var activeCommitWindows: Int = 0
        private set

    override val isSealed: Boolean
        get() = sealedFlag || presealPending || failClosedPendingFence

    override fun <T> withGateLock(block: (sealed: Boolean) -> T): T = synchronized(lock) {
        block(sealedFlag || presealPending || failClosedPendingFence)
    }

    override fun <T> withCommitWindowLock(block: (sealed: Boolean) -> T): T = synchronized(lock) {
        block(sealedFlag)
    }

    override fun tryEnterCommitWindow(): Boolean = synchronized(lock) {
        if (sealedFlag || presealPending || failClosedPendingFence) return@synchronized false
        activeCommitWindows++
        events?.add("enterCommitWindow")
        true
    }

    fun applyFenceTimeoutResult(allConfirmed: Boolean): Boolean = synchronized(lock) {
        presealPending = false
        if (allConfirmed && activeCommitWindows == 0) {
            failClosedPendingFence = false
            sealedFlag = true
            true
        } else {
            failClosedPendingFence = true
            sealedFlag = false
            false
        }
    }

    fun tryRevokeReopen(): Boolean = synchronized(lock) {
        if (failClosedPendingFence || presealPending) return@synchronized false
        sealedFlag = false
        true
    }

    override fun exitCommitWindow() {
        synchronized(lock) {
            if (activeCommitWindows > 0) activeCommitWindows--
            events?.add("exitCommitWindow")
        }
        onExitCommitWindow?.invoke()
    }
}

private class FakeEnvironmentStore(
    private val envId: EnvironmentId,
    initialGeneration: Long,
    initialOwner: ResourceOwner = TestTenantOwner,
) : EnvironmentStore {
    private val metaLock = Any()
    private val rowLock = Semaphore(1)
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.Default

    private var revoked: Boolean = false
    private var owner: ResourceOwner = initialOwner
    private var generation: Long = initialGeneration
    val registerAttemptCount = AtomicInteger(0)
    val rollbackAttemptCount = AtomicInteger(0)
    val lockedInspectCount = AtomicInteger(0)
    val heartbeatUpdateCalls = AtomicInteger(0)
    var onBeforeCommitHook: ((EnvironmentHandshakeRegistration) -> Unit)? = null
    var onRollbackHook: ((EnvironmentId, ConnectionGeneration, ConnectionGeneration?) -> Unit)? = null
    /**
     * Optional post-`beforeCommit` hook invoked while `rowLock` is still held, BEFORE publishing
     * `generation = next.value`. Calling `transferRowLockOwnership()` transfers responsibility for
     * calling `unlockRow()` to the hook (for example, to a background thread simulating an in-flight
     * PG server COMMIT that completes after a client JDBC socket timeout).
     */
    var onCommitPhaseHook: ((
        registration: EnvironmentHandshakeRegistration,
        commitNow: () -> Unit,
        unlockRow: () -> Unit,
        transferRowLockOwnership: () -> Unit,
    ) -> Unit)? = null

    fun currentGen(): ConnectionGeneration? = synchronized(metaLock) {
        if (generation >= 1L) ConnectionGeneration(generation) else null
    }

    fun setRemoteGeneration(newGen: Long) {
        synchronized(metaLock) { generation = newGen }
    }

    override fun listEnvironments(): List<PersistedEnvironmentRecord> = emptyList()
    override fun listVisibleEnvironments(caller: UserContext): List<PersistedEnvironmentRecord> = emptyList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = synchronized(metaLock) {
        environmentId != envId || revoked
    }

    /** Plain non-locking MVCC SELECT (reads current committed snapshot without waiting on rowLock). */
    override fun inspectHandshakeEnvironment(environmentId: EnvironmentId): EnvironmentHandshakePreflight? =
        synchronized(metaLock) {
            if (environmentId != envId || revoked) return null
            EnvironmentHandshakePreflight(
                owner = owner,
                currentGeneration = if (generation >= 1L) ConnectionGeneration(generation) else null,
                lastHeartbeatAt = FixedInstant,
            )
        }

    /** Row-lock serialized SELECT ... FOR UPDATE (waits on rowLock up to 2000ms before reading). */
    override fun inspectHandshakeEnvironmentLocked(environmentId: EnvironmentId): EnvironmentHandshakePreflight? {
        lockedInspectCount.incrementAndGet()
        if (!rowLock.tryAcquire(2_000L, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("simulated PG lock_timeout on inspectHandshakeEnvironmentLocked")
        }
        return try {
            inspectHandshakeEnvironment(environmentId)
        } finally {
            rowLock.release()
        }
    }

    override fun registerHandshake(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentHandshakeRegistration? = when (
        val res = registerHandshakeAttempt(
            environmentId, displayName, osPlatform, hostname, discoveredShells, hostDefaultShell,
        )
    ) {
        is EnvironmentHandshakeRegisterResult.Committed -> res.registration
        else -> null
    }

    override fun registerHandshakeAttempt(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
        expectedOwner: ResourceOwner?,
        expectedPreviousGeneration: ConnectionGeneration?,
        checkExpectedPreviousGeneration: Boolean,
        beforeCommit: ((EnvironmentHandshakeRegistration) -> Boolean)?,
    ): EnvironmentHandshakeRegisterResult {
        if (!rowLock.tryAcquire(2_000L, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("simulated PG lock_timeout on registerHandshakeAttempt")
        }
        var rowLockTransferred = false
        var committedByHook = false
        try {
            registerAttemptCount.incrementAndGet()
            val reg = synchronized(metaLock) {
                if (environmentId != envId || revoked) return EnvironmentHandshakeRegisterResult.Revoked
                if (expectedOwner != null && owner != expectedOwner) {
                    return EnvironmentHandshakeRegisterResult.OwnerChanged(owner)
                }
                val prev = if (generation >= 1L) ConnectionGeneration(generation) else null
                if (checkExpectedPreviousGeneration && prev != expectedPreviousGeneration) {
                    return EnvironmentHandshakeRegisterResult.AbortedBeforeCommit
                }
                val next = ConnectionGeneration(generation + 1L)
                EnvironmentHandshakeRegistration(generation = next, owner = owner, previousGeneration = prev)
            }
            onBeforeCommitHook?.invoke(reg)
            if (beforeCommit != null && !beforeCommit(reg)) {
                return EnvironmentHandshakeRegisterResult.AbortedBeforeCommit
            }
            onCommitPhaseHook?.invoke(
                reg,
                {
                    synchronized(metaLock) { generation = reg.generation.value }
                    committedByHook = true
                },
                { rowLock.release() },
                { rowLockTransferred = true },
            )
            if (!committedByHook) {
                synchronized(metaLock) {
                    generation = reg.generation.value
                }
            }
            return EnvironmentHandshakeRegisterResult.Committed(reg)
        } finally {
            if (!rowLockTransferred) {
                rowLock.release()
            }
        }
    }

    override fun rollbackUnpublishedGeneration(
        environmentId: EnvironmentId,
        expectedNewGeneration: ConnectionGeneration,
        previousGeneration: ConnectionGeneration?,
    ): Boolean {
        if (!rowLock.tryAcquire(2_000L, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("simulated PG lock_timeout on rollbackUnpublishedGeneration")
        }
        return try {
            onRollbackHook?.invoke(environmentId, expectedNewGeneration, previousGeneration)
            synchronized(metaLock) {
                rollbackAttemptCount.incrementAndGet()
                if (environmentId != envId || revoked || generation != expectedNewGeneration.value) {
                    return false
                }
                generation = previousGeneration?.value ?: 0L
                true
            }
        } finally {
            rowLock.release()
        }
    }

    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean =
        synchronized(metaLock) { environmentId == envId && !revoked && this.generation == generation.value }

    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean {
        heartbeatUpdateCalls.incrementAndGet()
        return isCurrentGeneration(environmentId, generation)
    }

    override fun bindEnvironment(caller: UserContext, environmentId: EnvironmentId): PersistedEnvironmentRecord? = null
    override fun renameEnvironment(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        environmentId: EnvironmentId,
        displayName: String,
    ): Boolean = false

    override fun transferEnvironmentScope(
        caller: UserContext,
        environmentId: EnvironmentId,
        targetScope: ResourceScope,
    ): EnvironmentScopeTransferResult = EnvironmentScopeTransferResult.Forbidden
}

private class FakeEnvironmentOwnerDirectory(
    initialOwner: Pair<EnvironmentId, EnvironmentOwner>? = null,
    private val events: MutableList<String>? = null,
    private val claimHook: (suspend (EnvironmentId, EnvironmentOwner, () -> Boolean) -> Boolean)? = null,
    private val currentHook: (suspend (EnvironmentId, () -> EnvironmentOwner?) -> EnvironmentOwner?)? = null,
    private val abortLockHook: (suspend (EnvironmentId, String, () -> Boolean) -> Boolean)? = null,
    private val renewHook: (suspend (EnvironmentId, EnvironmentOwner, () -> Boolean) -> Boolean)? = null,
    private val releaseLockHook: (suspend (EnvironmentId, String, () -> Boolean) -> Boolean)? = null,
) : EnvironmentOwnerDirectory {
    private val lock = Any()
    private val ownersMap = mutableMapOf<EnvironmentId, EnvironmentOwner>()
    private val handshakeLocks = mutableMapOf<EnvironmentId, String>()
    val releaseOwnerCalls = AtomicInteger(0)
    val claimWithLockCalls = AtomicInteger(0)
    val renewOwnerCalls = AtomicInteger(0)
    val hasAnyLockCalls = AtomicInteger(0)
    val rollbackLockRenewCalls = AtomicInteger(0)
    val releaseLockCalls = AtomicInteger(0)
    val releasedGenerations = CopyOnWriteArrayList<ConnectionGeneration>()

    init {
        if (initialOwner != null) {
            ownersMap[initialOwner.first] = initialOwner.second
        }
    }

    fun expireHandshakeLock(id: EnvironmentId) {
        synchronized(lock) { handshakeLocks.remove(id) }
    }

    fun replaceHandshakeLock(id: EnvironmentId, otherToken: String) {
        synchronized(lock) { handshakeLocks[id] = "$HandshakeLockActivePrefix$otherToken" }
    }

    fun putOwnerDirectly(id: EnvironmentId, owner: EnvironmentOwner) {
        synchronized(lock) { ownersMap[id] = owner }
    }

    fun expireOwnerDirectly(id: EnvironmentId) {
        synchronized(lock) { ownersMap.remove(id) }
    }

    fun currentLockState(id: EnvironmentId): String? = synchronized(lock) { handshakeLocks[id] }

    fun currentLockToken(id: EnvironmentId): String? = synchronized(lock) {
        handshakeLocks[id]?.removePrefix(HandshakeLockActivePrefix)?.removePrefix(HandshakeLockAbortedPrefix)
    }

    override val changes: String = "test:changes"
    override fun takeover(id: EnvironmentId): String = "test:takeover:${id.value}"

    override suspend fun current(id: EnvironmentId): EnvironmentOwner? {
        val defaultRead = { synchronized(lock) { ownersMap[id] } }
        return currentHook?.invoke(id, defaultRead) ?: defaultRead()
    }

    override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> = synchronized(lock) {
        ids.mapNotNull { id -> ownersMap[id]?.let { id to it } }.toMap()
    }

    override suspend fun signal(channel: String) = Unit

    override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean {
        val defaultClaim = {
            synchronized(lock) {
                val existing = ownersMap[id]
                if (existing == null || existing == owner || owner.generation.value > existing.generation.value) {
                    ownersMap[id] = owner
                    true
                } else {
                    false
                }
            }
        }
        return claimHook?.invoke(id, owner, defaultClaim) ?: defaultClaim()
    }

    override suspend fun claimWithHandshakeLock(
        id: EnvironmentId,
        owner: EnvironmentOwner,
        lockToken: String,
    ): Boolean {
        claimWithLockCalls.incrementAndGet()
        val activeValue = "$HandshakeLockActivePrefix$lockToken"
        val defaultAtomicClaim = {
            synchronized(lock) {
                if (handshakeLocks[id] != activeValue) {
                    false
                } else {
                    val existing = ownersMap[id]
                    if (existing == null || existing == owner || owner.generation.value > existing.generation.value) {
                        ownersMap[id] = owner
                        true
                    } else {
                        false
                    }
                }
            }
        }
        return claimHook?.invoke(id, owner, defaultAtomicClaim) ?: defaultAtomicClaim()
    }

    override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean {
        renewOwnerCalls.incrementAndGet()
        val defaultRenew = { synchronized(lock) { ownersMap[id] == owner } }
        return renewHook?.invoke(id, owner, defaultRenew) ?: defaultRenew()
    }

    override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean {
        releaseOwnerCalls.incrementAndGet()
        releasedGenerations.add(owner.generation)
        return synchronized(lock) {
            if (ownersMap[id] == owner) {
                ownersMap.remove(id)
                true
            } else {
                false
            }
        }
    }

    override suspend fun tryAcquireHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean =
        synchronized(lock) {
            if (id in handshakeLocks) {
                false
            } else {
                handshakeLocks[id] = "$HandshakeLockActivePrefix$token"
                events?.add("acquireHandshakeLock")
                true
            }
        }

    override suspend fun isHandshakeLockHeld(id: EnvironmentId, token: String): Boolean =
        synchronized(lock) {
            val current = handshakeLocks[id]
            current == "$HandshakeLockActivePrefix$token" || current == "$HandshakeLockAbortedPrefix$token"
        }

    override suspend fun renewHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean =
        synchronized(lock) { handshakeLocks[id] == "$HandshakeLockActivePrefix$token" }

    override suspend fun abortHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        val activeValue = "$HandshakeLockActivePrefix$token"
        val abortedValue = "$HandshakeLockAbortedPrefix$token"
        val defaultAbort = {
            synchronized(lock) {
                val current = handshakeLocks[id]
                if (current == activeValue || current == abortedValue) {
                    handshakeLocks[id] = abortedValue
                    events?.add("abortHandshakeLock")
                    true
                } else {
                    false
                }
            }
        }
        return abortLockHook?.invoke(id, token, defaultAbort) ?: defaultAbort()
    }

    override suspend fun renewHandshakeLockForRollback(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        rollbackLockRenewCalls.incrementAndGet()
        return synchronized(lock) {
            val current = handshakeLocks[id]
            current == "$HandshakeLockActivePrefix$token" || current == "$HandshakeLockAbortedPrefix$token"
        }
    }

    override suspend fun hasAnyHandshakeLock(id: EnvironmentId): Boolean {
        hasAnyLockCalls.incrementAndGet()
        return synchronized(lock) { id in handshakeLocks }
    }

    override suspend fun releaseHandshakeLock(id: EnvironmentId, token: String): Boolean {
        releaseLockCalls.incrementAndGet()
        val defaultRelease = {
            synchronized(lock) {
                val current = handshakeLocks[id]
                if (current == "$HandshakeLockActivePrefix$token" || current == "$HandshakeLockAbortedPrefix$token") {
                    handshakeLocks.remove(id)
                    events?.add("releaseHandshakeLock")
                    true
                } else {
                    false
                }
            }
        }
        return releaseLockHook?.invoke(id, token, defaultRelease) ?: defaultRelease()
    }

    override suspend fun <T> withSubscription(
        channel: String,
        capacity: Int,
        block: suspend (ReceiveChannel<*>) -> T,
    ): T {
        val ch = Channel<Unit>(capacity.coerceAtLeast(1))
        return try {
            block(ch)
        } finally {
            ch.close()
        }
    }
}

private fun sampleHello(envId: EnvironmentId) = EnvironmentControlFrame.AgentHello(
    protocolVersion = TestProtocolVersion,
    expectedBackendInstanceId = TestBackendInstanceId,
    environmentId = envId,
    displayName = "Runner",
    osPlatform = OsPlatform.Linux,
    hostname = "runner.local",
    kodexHome = "/home/runner/.kodex",
)

private fun testChannel(
    store: EnvironmentStore,
    owners: EnvironmentOwnerDirectory,
    presealGate: ExternalPresealGate = NoOpPresealGate,
    onStdioConnected: (EnvironmentId, ConnectionGeneration) -> Unit = { _, _ -> },
    replicaId: String = "replica-local",
    config: EnvironmentHubConfig = EnvironmentHubConfig(),
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    unsettledCodes: MutableList<String>,
): EnvironmentChannel = EnvironmentChannel(
    stateLock = Any(),
    onStdioConnected = { id, gen, _ -> onStdioConnected(id, gen) },
    onStdioDisconnected = {},
    onStdioState = { _, _ -> },
    admitStdio = { _, _, _ -> true },
    store = store,
    auth = TestAuthPort,
    injector = TestInjector,
    onRevoked = OnEnvironmentRevoked { _, _, _ -> false to emptyList() },
    owners = owners,
    commands = EnvironmentCommandStore { _, _, _ -> IdleCommandRoute },
    replicaId = replicaId,
    config = config,
    clock = FixedTestClock,
    diagnostics = TestDiagnostics,
    streams = TestStreams,
    rateLimiter = IpAttemptLimiter { true },
    newEnrollmentToken = { "enroll" },
    timeSource = timeSource,
    presealGate = presealGate,
    onEnvironmentUnsettled = { unsettledCodes.add(it) },
)

val environmentHandshakePresealTest by testSuite {
    test("P1-5 B: confirmed owner claim promotes reserved Publishing session to Live even if presealPending flips during claim") {
        runBlocking {
            withTimeout(5_000L) {
                val envId = EnvironmentId("env-claim-live")
                val events = CopyOnWriteArrayList<String>()
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate(events)
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                val owners = FakeEnvironmentOwnerDirectory(
                    initialOwner = envId to oldOwner,
                    events = events,
                    claimHook = { _, _, applyClaim ->
                        // Pre-seal becomes pending mid-claim after local publish slot was already reserved.
                        gate.presealPending = true
                        events.add("claimStartUnderPresealPending")
                        applyClaim()
                    },
                )
                val channel = testChannel(
                    store = store,
                    owners = owners,
                    presealGate = gate,
                    onStdioConnected = { _, gen -> events.add("commitReservedLive:${gen.value}") },
                    unsettledCodes = unsettled,
                )

                val oldWs = PassiveOpenFrameSession()
                val oldLive = LiveAgentSession(
                    environmentId = envId,
                    tokenId = "tok-old",
                    generation = ConnectionGeneration(1L),
                    kodexHome = "/home/old/.kodex",
                    wsSession = oldWs,
                    envOwner = TestTenantOwner,
                    phase = SessionPhase.Live,
                )
                channel.sessions.liveSessions[envId] = oldLive

                val newWs = ScriptedFrameSession(sampleHello(envId))
                val handshakeFinished = CompletableDeferred<Unit>()
                val sessionJob = launch {
                    channel.runAgentWebSocketSession(
                        session = newWs,
                        tokenContext = AuthenticatedTokenContext("tok-new", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = {
                            events.add("onHandshakeFinished")
                            handshakeFinished.complete(Unit)
                        },
                    )
                }

                handshakeFinished.await()

                val activeLive = assertNotNull(channel.currentLiveSession(envId))
                assertEquals(ConnectionGeneration(2L), activeLive.generation)
                assertTrue(oldLive.closed)
                assertTrue(oldLive.socketCloseDone.isCompleted)
                assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation)
                assertEquals(ConnectionGeneration(2L), store.currentGen())
                assertEquals(0, gate.activeCommitWindows)
                assertNull(owners.currentLockToken(envId))
                assertTrue(unsettled.isEmpty(), "Expected zero unsettled codes, got $unsettled")

                val commitIdx = events.indexOf("commitReservedLive:2")
                val exitWindowIdx = events.indexOf("exitCommitWindow")
                val releaseLockIdx = events.indexOf("releaseHandshakeLock")
                val finishedIdx = events.indexOf("onHandshakeFinished")
                assertTrue(commitIdx in 0 until releaseLockIdx, "Expected commit before releaseHandshakeLock: $events")
                assertTrue(releaseLockIdx < exitWindowIdx, "Expected releaseHandshakeLock before exitCommitWindow: $events")
                assertTrue(exitWindowIdx < finishedIdx, "Expected exitCommitWindow before onHandshakeFinished: $events")

                newWs.closeIncoming()
                sessionJob.join()
            }
        }
    }

    test("P1-5 B: lost claim reply AFTER Redis committed B reconciles authoritatively and promotes B to Live with zero owner loss") {
        runBlocking {
            withTimeout(5_000L) {
                val envId = EnvironmentId("env-claim-lost-reply-committed")
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate()
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                val owners = FakeEnvironmentOwnerDirectory(
                    initialOwner = envId to oldOwner,
                    claimHook = { _, _, applyClaim ->
                        // Redis ACTUALLY commits B first, then the client reply is lost!
                        assertTrue(applyClaim())
                        throw IllegalStateException("simulated network drop after Redis SET")
                    },
                )
                val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)

                val oldLive = LiveAgentSession(
                    environmentId = envId,
                    tokenId = "tok-old",
                    generation = ConnectionGeneration(1L),
                    kodexHome = "/home/old/.kodex",
                    wsSession = PassiveOpenFrameSession(),
                    envOwner = TestTenantOwner,
                    phase = SessionPhase.Live,
                )
                channel.sessions.liveSessions[envId] = oldLive

                val newWs = ScriptedFrameSession(sampleHello(envId))
                val handshakeFinished = CompletableDeferred<Unit>()
                val sessionJob = launch {
                    channel.runAgentWebSocketSession(
                        session = newWs,
                        tokenContext = AuthenticatedTokenContext("tok-new", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { handshakeFinished.complete(Unit) },
                    )
                }

                handshakeFinished.await()

                val activeLive = assertNotNull(channel.currentLiveSession(envId))
                assertEquals(ConnectionGeneration(2L), activeLive.generation)
                assertTrue(oldLive.closed)
                assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation)
                assertEquals(ConnectionGeneration(2L), store.currentGen())
                assertFalse(
                    ConnectionGeneration(2L) in owners.releasedGenerations,
                    "Must NEVER release newly committed owner B; released=${owners.releasedGenerations}",
                )
                assertEquals(0, store.rollbackAttemptCount.get(), "Must NEVER roll back committed owner B")
                assertEquals(0, gate.activeCommitWindows)
                assertNull(owners.currentLockToken(envId))
                assertTrue(unsettled.isEmpty(), "Authoritatively reconciled B must settle cleanly: $unsettled")

                newWs.closeIncoming()
                sessionJob.join()
            }
        }
    }

    test("P1-5 B: lost claim reply BEFORE Redis write preserves A without calling release(B); unconfirmable read-back keeps A and marks unsettled") {
        runBlocking {
            withTimeout(5_000L) {
                // Subcase 1: claim throws BEFORE writing B -> authoritative read sees A still owns Redis ->
                // preserves A, never calls release(B), safely rolls back PG.
                run {
                    val envId = EnvironmentId("env-claim-lost-reply-uncommitted")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to oldOwner,
                        claimHook = { _, _, _ -> throw IllegalStateException("simulated timeout before Redis write") },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)

                    val oldLive = LiveAgentSession(
                        environmentId = envId,
                        tokenId = "tok-old",
                        generation = ConnectionGeneration(1L),
                        kodexHome = "/home/old/.kodex",
                        wsSession = PassiveOpenFrameSession(),
                        envOwner = TestTenantOwner,
                        phase = SessionPhase.Live,
                    )
                    channel.sessions.liveSessions[envId] = oldLive

                    val newWs = ScriptedFrameSession(sampleHello(envId))
                    var finishedCalled = false
                    channel.runAgentWebSocketSession(
                        session = newWs,
                        tokenContext = AuthenticatedTokenContext("tok-new", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { finishedCalled = true },
                    )

                    assertFalse(finishedCalled)
                    assertSame(oldLive, channel.currentLiveSession(envId))
                    assertEquals(oldOwner, owners.current(envId))
                    assertEquals(0, owners.releaseOwnerCalls.get(), "Must NEVER call release(B) when A still owns Redis")
                    assertEquals(ConnectionGeneration(1L), store.currentGen())
                    assertEquals(0, gate.activeCommitWindows)
                    assertNull(owners.currentLockToken(envId))
                    assertTrue(unsettled.isEmpty(), "Authoritatively reconciled non-commit with intact A should settle cleanly: $unsettled")
                }

                // Subcase 2: BOTH claim AND authoritative read-back fail -> retains newWs & Publishing
                // reconciliation slot until newWs closes (never immediately discards B), never calls
                // release(B), never detaches local A, never alters PG, and records unknown claim unsettled.
                run {
                    val envId = EnvironmentId("env-claim-double-unknown")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to oldOwner,
                        claimHook = { _, _, _ -> throw IllegalStateException("simulated claim timeout") },
                        currentHook = { _, _ -> throw IllegalStateException("simulated redis unreachable during reconcile") },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    channel.doubleUnknownReconcilePollMillis = 20L

                    val oldLive = LiveAgentSession(
                        environmentId = envId,
                        tokenId = "tok-old",
                        generation = ConnectionGeneration(1L),
                        kodexHome = "/home/old/.kodex",
                        wsSession = PassiveOpenFrameSession(),
                        envOwner = TestTenantOwner,
                        phase = SessionPhase.Live,
                    )
                    channel.sessions.liveSessions[envId] = oldLive

                    val newWs = ScriptedFrameSession(sampleHello(envId))
                    var finishedCalled = false
                    val handshakeJob = launch {
                        channel.runAgentWebSocketSession(
                            session = newWs,
                            tokenContext = AuthenticatedTokenContext("tok-new", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { finishedCalled = true },
                        )
                    }

                    // Verify B retains the live socket & unresolved reconciliation state while Redis is down.
                    while (channel.unresolvedPublishReconciliationGeneration(envId) == null ||
                        "environment_handshake_redis_claim_unknown" !in unsettled
                    ) {
                        delay(5L)
                    }
                    assertEquals(ConnectionGeneration(2L), channel.unresolvedPublishReconciliationGeneration(envId))
                    assertTrue(handshakeJob.isActive, "B must keep reconciling while newWs stays alive")
                    assertTrue("environment_handshake_redis_claim_unknown" in unsettled, "Expected unsettled code, got $unsettled")

                    // Socket closes while Redis remains permanently unreachable -> clean exit with zero blind mutations.
                    newWs.closeIncoming()
                    handshakeJob.join()

                    assertFalse(finishedCalled)
                    assertSame(oldLive, channel.currentLiveSession(envId))
                    assertNull(channel.unresolvedPublishReconciliationGeneration(envId))
                    assertEquals(0, owners.releaseOwnerCalls.get(), "Must NEVER delete potentially live owner B when unreadable")
                    assertEquals(0, store.rollbackAttemptCount.get(), "Must NEVER blindly mutate PG when Redis outcome is unreadable")
                    assertEquals(0, gate.activeCommitWindows)
                }
            }
        }
    }

    test("P1-5 C: distributed handshake lock blocks concurrent replica before any PG generation bump") {
        runBlocking {
            withTimeout(5_000L) {
                val envId = EnvironmentId("env-dist-lock")
                val unsettled = CopyOnWriteArrayList<String>()
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                assertTrue(owners.tryAcquireHandshakeLock(envId, "replica-b:lock", HandshakeDistributedLockTtlMillis))

                val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)
                val ws = ScriptedFrameSession(sampleHello(envId))
                channel.runAgentWebSocketSession(
                    session = ws,
                    tokenContext = AuthenticatedTokenContext("tok-c", envId),
                    expectedProtocolVersion = TestProtocolVersion,
                    refreshStdioForHandshake = { _, _ -> },
                )

                assertEquals(0, store.registerAttemptCount.get())
                assertEquals(ConnectionGeneration(1L), store.currentGen())
                assertTrue(owners.isHandshakeLockHeld(envId, "replica-b:lock"))
                assertTrue(ws.closes.any { it.code == 1001.toShort() })
                assertTrue(unsettled.isEmpty(), "Clean lock contention before PG mutation should not mark unsettled: $unsettled")
            }
        }
    }

    test("P1-5 C: CAS rollback miss with higher PG generation requires authoritative owner >= currentPgGen") {
        runBlocking {
            withTimeout(5_000L) {
                // Subcase 1: PG advanced to 3 without a published owner >= 3 -> MUST mark unsettled.
                run {
                    val envId = EnvironmentId("env-cas-miss-unsafe")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)

                    val ws = ScriptedFrameSession(sampleHello(envId)) { frame ->
                        if (frame is EnvironmentControlFrame.BackendWelcome) {
                            store.setRemoteGeneration(3L)
                            throw IllegalStateException("welcome send failed")
                        }
                    }
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )

                    assertEquals(ConnectionGeneration(3L), store.currentGen())
                    assertTrue(
                        "environment_handshake_welcome_rollback_unconfirmed" in unsettled,
                        "Higher PG generation without published owner MUST mark unsettled: $unsettled",
                    )
                }

                // Subcase 2: PG advanced to 3 AND authoritative owner proves generation 3 -> safe.
                run {
                    val envId = EnvironmentId("env-cas-miss-safe")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)

                    val ws = ScriptedFrameSession(sampleHello(envId)) { frame ->
                        if (frame is EnvironmentControlFrame.BackendWelcome) {
                            store.setRemoteGeneration(3L)
                            owners.putOwnerDirectly(
                                envId,
                                EnvironmentOwner(ConnectionGeneration(3L), "replica-c", "/home/c/.kodex", TestTenantOwner),
                            )
                            throw IllegalStateException("welcome send failed")
                        }
                    }
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )

                    assertTrue(unsettled.isEmpty(), "Authoritative owner >= currentPgGen should exempt unsettled: $unsettled")
                }
            }
        }
    }

    test("P1-5 C: expired or stolen lock fence blocks PG commit, Redis claimWithHandshakeLock, and stale PG rollback") {
        runBlocking {
            withTimeout(5_000L) {
                // Subcase 1: Lock replaced by another replica before PG beforeCommit -> PG aborts with ZERO bump!
                run {
                    val envId = EnvironmentId("env-fence-pg-commit")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                    store.onBeforeCommitHook = {
                        owners.replaceHandshakeLock(envId, "replica-other:stolen-lock")
                    }
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)
                    val ws = ScriptedFrameSession(sampleHello(envId))
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-stale", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )
                    assertEquals(ConnectionGeneration(1L), store.currentGen(), "Stale lock MUST abort PG before COMMIT")
                    assertEquals(oldOwner, owners.current(envId))
                    assertEquals("replica-other:stolen-lock", owners.currentLockToken(envId))
                    assertTrue(unsettled.isEmpty(), "Clean abort before PG COMMIT must not mark unsettled: $unsettled")
                }

                // Subcase 2: Lock replaced right before Redis claimWithHandshakeLock -> atomic Redis fence
                // rejects claim without touching owner A, and pre-rollback fence skips PG mutation!
                run {
                    val envId = EnvironmentId("env-fence-redis-claim")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    lateinit var ownersRef: FakeEnvironmentOwnerDirectory
                    ownersRef = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to oldOwner,
                        claimHook = { id, _, applyAtomicClaim ->
                            ownersRef.replaceHandshakeLock(id, "replica-c:lock")
                            applyAtomicClaim()
                        },
                    )
                    val channel = testChannel(store = store, owners = ownersRef, unsettledCodes = unsettled)
                    val oldLive = LiveAgentSession(
                        environmentId = envId,
                        tokenId = "tok-old",
                        generation = ConnectionGeneration(1L),
                        kodexHome = "/home/a/.kodex",
                        wsSession = PassiveOpenFrameSession(),
                        envOwner = TestTenantOwner,
                        phase = SessionPhase.Live,
                    )
                    channel.sessions.liveSessions[envId] = oldLive

                    val ws = ScriptedFrameSession(sampleHello(envId))
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )
                    assertEquals(oldOwner, ownersRef.current(envId), "Atomic Lua fence MUST reject stale claim without altering A")
                    assertSame(oldLive, channel.currentLiveSession(envId))
                    assertEquals(0, store.rollbackAttemptCount.get(), "Stale executor with lost lock MUST NOT alter PG")
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue(
                        "environment_handshake_lock_lost_before_rollback" in unsettled,
                        "Expected pre-rollback lock-lost unsettled code, got $unsettled",
                    )
                }

                // Subcase 3: Distributed lock expired before rollback -> pre-rollback fence SKIPS PG rollback!
                run {
                    val envId = EnvironmentId("env-lock-lost")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)

                    val ws = ScriptedFrameSession(sampleHello(envId)) { frame ->
                        if (frame is EnvironmentControlFrame.BackendWelcome) {
                            owners.expireHandshakeLock(envId)
                            throw IllegalStateException("welcome send failed")
                        }
                    }
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )

                    assertEquals(0, store.rollbackAttemptCount.get(), "Stale executor MUST NOT execute PG rollback after losing lock")
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue(
                        "environment_handshake_lock_lost_before_rollback" in unsettled,
                        "Expired lock before rollback MUST mark unsettled: $unsettled",
                    )
                }

                // Subcase 4: Lock still held and CAS 3 -> 2 hits, but restored prevGen=2 is unowned (owner is still gen=1).
                run {
                    val envId = EnvironmentId("env-orphan-prev")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 2L)
                    val oldOwner = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to oldOwner)
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)

                    val ws = ScriptedFrameSession(sampleHello(envId)) { frame ->
                        if (frame is EnvironmentControlFrame.BackendWelcome) {
                            throw IllegalStateException("welcome send failed")
                        }
                    }
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-c", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )

                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue(
                        "environment_handshake_welcome_rollback_unconfirmed_prev_gen_unconfirmed" in unsettled,
                        "Rollback to unowned prevGen MUST mark unsettled: $unsettled",
                    )
                }
            }
        }
    }

    test("P1-5 D2: commit-window timeout aborts lock to aborted:<token>, rejects late claim, rolls back PG to n, and keeps real live A settling") {
        runBlocking {
            withTimeout(10_000L) {
                val envId = EnvironmentId("env-d2-timeout-abort-full-loop")
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate()
                val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                val claimEntered = CompletableDeferred<Unit>()
                val releaseClaim = CompletableDeferred<Unit>()
                val owners = FakeEnvironmentOwnerDirectory(
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            claimEntered.complete(Unit)
                            releaseClaim.await()
                        }
                        applyAtomicClaim()
                    },
                )
                val channel = testChannel(
                    store = store,
                    owners = owners,
                    presealGate = gate,
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 50L, deadTimeoutMillis = 10_000L),
                    unsettledCodes = unsettled,
                )

                // 1. Start REAL session A (generation 1) running real maintainOwnership + heartbeat loop.
                val wsA = ScriptedFrameSession(sampleHello(envId))
                val aFinished = CompletableDeferred<Unit>()
                val jobA = launch {
                    channel.runAgentWebSocketSession(
                        session = wsA,
                        tokenContext = AuthenticatedTokenContext("tok-a", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { aFinished.complete(Unit) },
                    )
                }
                aFinished.await()
                val liveA = assertNotNull(channel.currentLiveSession(envId))
                assertEquals(ConnectionGeneration(1L), liveA.generation)
                assertEquals(ConnectionGeneration(1L), store.currentGen())
                val ownerA = assertNotNull(owners.current(envId))
                assertEquals(ConnectionGeneration(1L), ownerA.generation)

                // 2. Start replacement B (bumps PG to 2), stall inside claimWithHandshakeLock.
                val wsB = ScriptedFrameSession(sampleHello(envId))
                var bFinished = false
                val jobB = launch {
                    channel.runAgentWebSocketSession(
                        session = wsB,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { bFinished = true },
                    )
                }
                claimEntered.await()
                assertEquals(1, gate.activeCommitWindows)
                assertEquals(ConnectionGeneration(2L), store.currentGen())

                // 3. Pre-seal commit-window timeout invokes abortReservedHandshakeLocksAndAwaitGrace:
                //    transitions lock active:<token> -> aborted:<token> (blocks claim, preserves PG rollback).
                gate.presealPending = true
                val releaseAfterAbort = launch {
                    while (owners.currentLockState(envId)?.startsWith(HandshakeLockAbortedPrefix) != true) {
                        delay(5L)
                    }
                    releaseClaim.complete(Unit)
                }
                val settled = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 2_000L)
                releaseAfterAbort.join()
                gate.sealedFlag = true
                gate.presealPending = false
                jobB.join()

                // 4. Full closed-loop proof: PG restored to 1, Redis A/1, local Live A/1, lock deleted,
                //    zero unsettled, and REAL live A continues passing maintainOwnership + Heartbeat!
                assertTrue(settled, "Aborted reserved publisher should roll back PG and settle cleanly within grace")
                assertFalse(bFinished, "Aborted handshake MUST NOT publish Live after commit-window timeout")
                assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG generation MUST be accurately restored to n=1")
                assertEquals(ownerA, owners.current(envId), "Redis owner MUST remain A/1 untouched")
                assertSame(liveA, channel.currentLiveSession(envId), "Original live A MUST stay intact locally")
                assertEquals(0, gate.activeCommitWindows)
                assertNull(owners.currentLockToken(envId), "Distributed handshake lock must be released after PG rollback")
                assertTrue(unsettled.isEmpty(), "Clean two-state abort+rollback must leave zero unsettled errors: $unsettled")

                val renewBefore = owners.renewOwnerCalls.get()
                wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 1L))
                delay(180L)
                assertTrue(owners.renewOwnerCalls.get() > renewBefore, "Real A must keep renewing ownership after rollback")
                assertFalse(liveA.closed, "Real A must remain Live and settleable after PG rollback")
                assertSame(liveA, channel.currentLiveSession(envId))

                wsA.closeIncoming()
                jobA.join()
            }
        }
    }

    test("P1-5 D2: unconfirmed abortHandshakeLock records unsettled, local claimFencedBeforeSend blocks late claim, and late in-flight win stays unsettled") {
        runBlocking {
            withTimeout(10_000L) {
                // Subcase 1: abortHandshakeLock returns false while B is paused before sending claim ->
                // returns false, marks preseal_handshake_lock_abort_unconfirmed + preseal_reserved_publish_unsettled,
                // and local claimFencedBeforeSend prevents B from ever calling claimWithHandshakeLock.
                run {
                    val envId = EnvironmentId("env-d2-abort-unconfirmed-fenced")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to ownerA,
                        abortLockHook = { _, _, _ -> false },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    val reservedReached = CompletableDeferred<Unit>()
                    val resumeAfterFence = CompletableDeferred<Unit>()
                    channel.onAfterReserveBeforeClaimForTest = {
                        reservedReached.complete(Unit)
                        resumeAfterFence.await()
                    }
                    val liveA = LiveAgentSession(
                        environmentId = envId,
                        tokenId = "tok-a",
                        generation = ConnectionGeneration(1L),
                        kodexHome = "/home/old/.kodex",
                        wsSession = PassiveOpenFrameSession(),
                        envOwner = TestTenantOwner,
                        phase = SessionPhase.Live,
                    )
                    channel.sessions.liveSessions[envId] = liveA

                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    var bFinished = false
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bFinished = true },
                        )
                    }
                    reservedReached.await()

                    val confirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                    assertFalse(confirmed, "Failed abortHandshakeLock + unsettled grace MUST return false")
                    // Unconfirmed fence MUST keep gate in FailClosedPendingFence (isSealed=true, sealedFlag=false)!
                    assertFalse(gate.applyFenceTimeoutResult(confirmed))
                    assertTrue(gate.failClosedPendingFence)
                    assertTrue(gate.isSealed)
                    assertFalse(gate.sealedFlag, "Unconfirmed abort MUST NOT advance pre-seal to finalized Sealed")
                    assertTrue(
                        "preseal_handshake_lock_abort_unconfirmed" in unsettled,
                        "Expected preseal_handshake_lock_abort_unconfirmed, got $unsettled",
                    )
                    assertTrue(
                        "preseal_reserved_publish_unsettled" in unsettled,
                        "Expected preseal_reserved_publish_unsettled, got $unsettled",
                    )

                    resumeAfterFence.complete(Unit)
                    jobB.join()

                    assertFalse(bFinished)
                    assertEquals(0, owners.claimWithLockCalls.get(), "claimFencedBeforeSend MUST block late Redis claim")
                    assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG must roll back cleanly to n=1")
                    assertEquals(ownerA, owners.current(envId))
                    assertSame(liveA, channel.currentLiveSession(envId))
                    assertNull(owners.currentLockToken(envId))

                    // Only AFTER reservation settled and activeCommitWindows == 0 may retry finalize Sealed.
                    val retryConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                    assertTrue(retryConfirmed)
                    assertTrue(gate.applyFenceTimeoutResult(retryConfirmed))
                    assertTrue(gate.sealedFlag)
                    assertFalse(gate.failClosedPendingFence)
                }

                // Subcase 2: B already entered claimWithHandshakeLock when abortHandshakeLock fails,
                // gate stays FailClosedPendingFence (NOT Sealed) until B settles and commit window exits,
                // and B retains late-claim unsettled fault after settling A cleanly.
                run {
                    val envId = EnvironmentId("env-d2-abort-unconfirmed-late-win")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val claimEntered = CompletableDeferred<Unit>()
                    val releaseClaim = CompletableDeferred<Unit>()
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to ownerA,
                        claimHook = { _, _, applyAtomicClaim ->
                            claimEntered.complete(Unit)
                            releaseClaim.await()
                            applyAtomicClaim()
                        },
                        abortLockHook = { _, _, _ -> false },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    val liveA = LiveAgentSession(
                        environmentId = envId,
                        tokenId = "tok-a",
                        generation = ConnectionGeneration(1L),
                        kodexHome = "/home/old/.kodex",
                        wsSession = PassiveOpenFrameSession(),
                        envOwner = TestTenantOwner,
                        phase = SessionPhase.Live,
                    )
                    channel.sessions.liveSessions[envId] = liveA

                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    val bFinished = CompletableDeferred<Unit>()
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bFinished.complete(Unit) },
                        )
                    }
                    claimEntered.await()

                    val confirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                    assertFalse(confirmed)
                    assertFalse(gate.applyFenceTimeoutResult(confirmed))
                    assertTrue(gate.failClosedPendingFence)
                    assertFalse(gate.sealedFlag, "Must remain FailClosedPendingFence while unconfirmed reservation is live")
                    assertTrue("preseal_handshake_lock_abort_unconfirmed" in unsettled)
                    assertTrue("preseal_reserved_publish_unsettled" in unsettled)

                    releaseClaim.complete(Unit)
                    bFinished.await()

                    assertTrue(liveA.closed, "Authoritatively committed B must settle local A cleanly")
                    assertEquals(ConnectionGeneration(2L), channel.currentLiveSession(envId)?.generation)
                    assertTrue(
                        "environment_handshake_late_claim_committed_after_fence" in unsettled,
                        "Late commit after fence MUST preserve unsettled/fail-closed fault: $unsettled",
                    )
                    val retryConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                    assertTrue(retryConfirmed)
                    assertTrue(gate.applyFenceTimeoutResult(retryConfirmed))
                    assertTrue(gate.sealedFlag)

                    wsB.closeIncoming()
                    jobB.join()
                }
            }
        }
    }

    test("P1-5 C: row-lock serialized verification rolls back unpublished PG commit under aborted lock when exclusive, marks unsettled when lock is lost, and fences late COMMIT") {
        runBlocking {
            withTimeout(10_000L) {
                // Subcase 1A: Client JDBC call throws timeout while PG server still holds rowLock and
                // commits generation 2 after 120ms, AND this attempt still holds the exclusive Redis lock ->
                // plain SELECT saw stale 1, inspectHandshakeEnvironmentLocked waits on rowLock and reads 2,
                // atomically aborts lock to aborted:<token>, rolls back PG cleanly to 1, and REAL live A
                // continues passing maintainOwnership + DB Heartbeat!
                run {
                    val envId = EnvironmentId("env-c-row-lock-rollback-safe")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val timeSource = TestTimeSource()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                    val owners = FakeEnvironmentOwnerDirectory()
                    val channel = testChannel(
                        store = store,
                        owners = owners,
                        config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 60_000L),
                        timeSource = timeSource,
                        unsettledCodes = unsettled,
                    )

                    // Start REAL live A (gen 1) first.
                    val wsA = ScriptedFrameSession(sampleHello(envId))
                    val aReady = CompletableDeferred<Unit>()
                    val jobA = launch {
                        channel.runAgentWebSocketSession(
                            session = wsA,
                            tokenContext = AuthenticatedTokenContext("tok-a", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { aReady.complete(Unit) },
                        )
                    }
                    aReady.await()
                    val liveA = assertNotNull(channel.currentLiveSession(envId))
                    val ownerA = assertNotNull(owners.current(envId))
                    assertEquals(ConnectionGeneration(1L), store.currentGen())

                    // Now B's PG registration holds rowLock on a background thread committing gen=2 after 120ms,
                    // while B's client JDBC call immediately throws socket timeout.
                    var plainSnapshotDuringInFlightCommit: ConnectionGeneration? = null
                    store.onCommitPhaseHook = { _, commitNow, unlockRow, transferRowLockOwnership ->
                        transferRowLockOwnership()
                        val serverCommitThread = Thread {
                            try {
                                Thread.sleep(120L)
                                commitNow()
                            } finally {
                                unlockRow()
                            }
                        }
                        serverCommitThread.isDaemon = true
                        serverCommitThread.start()
                        plainSnapshotDuringInFlightCommit = store.inspectHandshakeEnvironment(envId)?.currentGeneration
                        throw IllegalStateException("simulated JDBC socket read timeout while PG COMMIT is still in flight")
                    }

                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    var caughtError: Throwable? = null
                    try {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                        )
                    } catch (err: Exception) {
                        caughtError = err
                    }
                    assertNotNull(caughtError)
                    assertEquals(
                        ConnectionGeneration(1L),
                        plainSnapshotDuringInFlightCommit,
                        "Plain non-locking SELECT still saw stale gen=1 while server COMMIT held rowLock",
                    )
                    assertTrue(store.lockedInspectCount.get() >= 1, "Must use row-lock serialized inspectHandshakeEnvironmentLocked")
                    assertEquals(1, store.rollbackAttemptCount.get(), "Must safely roll back unpublished PG commit under aborted lock")
                    assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG MUST be accurately restored to n=1, not left at 2")
                    assertEquals(ownerA, owners.current(envId))
                    assertNull(owners.currentLockToken(envId), "Aborted lock must be cleanly released after rollback")
                    assertTrue(unsettled.isEmpty(), "Confirmed rollback to n=1 with intact A must leave zero unsettled: $unsettled")

                    // Prove REAL live A continues passing maintainOwnership + DB Heartbeat cleanly!
                    val renewBefore = owners.renewOwnerCalls.get()
                    val hbBefore = store.heartbeatUpdateCalls.get()
                    timeSource += 31.seconds
                    wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 40L))
                    delay(180L)
                    assertTrue(owners.renewOwnerCalls.get() > renewBefore)
                    assertTrue(store.heartbeatUpdateCalls.get() > hbBefore)
                    assertFalse(liveA.closed, "Real live A must remain Live after PG rollback")
                    assertSame(liveA, channel.currentLiveSession(envId))

                    wsA.closeIncoming()
                    jobA.join()
                }

                // Subcase 1B: PG commits 2 under rowLock after client timeout AND distributed lock was lost/stolen ->
                // row-lock verification detects 2, abortHandshakeLock returns false -> refuses unauthorized PG
                // rollback and records unsettled to block cutover!
                run {
                    val envId = EnvironmentId("env-c-row-lock-lost-lock")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to ownerA)
                    store.onCommitPhaseHook = { _, commitNow, unlockRow, transferRowLockOwnership ->
                        transferRowLockOwnership()
                        val serverCommitThread = Thread {
                            try {
                                Thread.sleep(100L)
                                commitNow()
                            } finally {
                                unlockRow()
                            }
                        }
                        serverCommitThread.isDaemon = true
                        serverCommitThread.start()
                        // Lock stolen by another replica before rollback verification!
                        owners.replaceHandshakeLock(envId, "replica-c:stolen-lock")
                        throw IllegalStateException("simulated JDBC socket timeout with lost distributed lock")
                    }
                    val channel = testChannel(store = store, owners = owners, unsettledCodes = unsettled)
                    val ws = ScriptedFrameSession(sampleHello(envId))
                    var caughtError: Throwable? = null
                    try {
                        channel.runAgentWebSocketSession(
                            session = ws,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                        )
                    } catch (err: Exception) {
                        caughtError = err
                    }
                    assertNotNull(caughtError)
                    assertTrue(store.lockedInspectCount.get() >= 1)
                    assertEquals(0, store.rollbackAttemptCount.get(), "Must NEVER roll back PG after losing exclusive lock")
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue("environment_handshake_lock_lost_before_rollback" in unsettled, "Expected lock_lost: $unsettled")
                    assertTrue("environment_handshake_pg_commit_error_unknown" in unsettled, "Expected pg_commit_error_unknown: $unsettled")
                }

                // Subcase 2: Slow JDBC COMMIT exceeds HandshakePgMaxCommitWindowMillis (5000ms) ->
                // NEVER sends BackendWelcome or claimWithHandshakeLock, aborts lock to aborted:<token>,
                // and cleanly rolls back PG 2 -> 1 preserving owner A.
                run {
                    val envId = EnvironmentId("env-c-late-commit-window")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val timeSource = TestTimeSource()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-a", "/home/a/.kodex", TestTenantOwner)
                    val owners = FakeEnvironmentOwnerDirectory(initialOwner = envId to ownerA)
                    store.onCommitPhaseHook = { _, commitNow, _, _ ->
                        commitNow()
                        // Simulate 6s COMMIT stall exceeding the 5s safe commit window.
                        timeSource += 6.seconds
                    }
                    var welcomeSent = false
                    val channel = testChannel(
                        store = store,
                        owners = owners,
                        timeSource = timeSource,
                        unsettledCodes = unsettled,
                    )
                    val ws = ScriptedFrameSession(sampleHello(envId)) { frame ->
                        if (frame is EnvironmentControlFrame.BackendWelcome) {
                            welcomeSent = true
                        }
                    }
                    channel.runAgentWebSocketSession(
                        session = ws,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                    )
                    assertFalse(welcomeSent, "Late PG COMMIT MUST NOT send BackendWelcome")
                    assertEquals(0, owners.claimWithLockCalls.get(), "Late PG COMMIT MUST NOT call claimWithHandshakeLock")
                    assertEquals(ConnectionGeneration(1L), store.currentGen(), "Late PG COMMIT with held lock must roll back PG to n=1")
                    assertEquals(ownerA, owners.current(envId))
                    assertNull(owners.currentLockToken(envId))
                    assertTrue(unsettled.isEmpty(), "Clean late-commit abort+rollback must leave zero unsettled: $unsettled")
                }
            }
        }
    }

    test("P1-5 B: double-unknown retains newWs and protects real live A during outage, then seamlessly promotes B or rolls back PG to keep A settling") {
        runBlocking {
            withTimeout(15_000L) {
                // Branch 1: claim ACTUALLY committed B in Redis, reply lost + Redis outage makes
                // owners.current & owners.renew fail transiently; real A runs maintainOwnership +
                // Heartbeat without prematurely detaching; once Redis recovers with Found(B),
                // retained live newWs seamlessly promotes B to Live and settles A!
                run {
                    val envId = EnvironmentId("env-b-double-unknown-branch-b-wins")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val timeSource = TestTimeSource()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                    val redisOutage = AtomicBoolean(false)
                    val currentCallsDuringOutage = AtomicInteger(0)
                    val owners = FakeEnvironmentOwnerDirectory(
                        claimHook = { _, owner, applyAtomicClaim ->
                            if (owner.generation == ConnectionGeneration(2L)) {
                                // Redis ACTUALLY commits B, then enters transient outage before replying!
                                assertTrue(applyAtomicClaim())
                                redisOutage.set(true)
                                throw IllegalStateException("simulated network drop after Redis SET")
                            }
                            applyAtomicClaim()
                        },
                        currentHook = { _, defaultRead ->
                            if (redisOutage.get()) {
                                currentCallsDuringOutage.incrementAndGet()
                                throw IllegalStateException("simulated Redis outage on current()")
                            }
                            defaultRead()
                        },
                        renewHook = { _, _, defaultRenew ->
                            if (redisOutage.get()) {
                                throw IllegalStateException("simulated Redis outage on renew()")
                            }
                            defaultRenew()
                        },
                    )
                    val channel = testChannel(
                        store = store,
                        owners = owners,
                        config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 60_000L),
                        timeSource = timeSource,
                        unsettledCodes = unsettled,
                    )
                    channel.doubleUnknownReconcilePollMillis = 25L
                    channel.doubleUnknownReconcileMaxMillis = 120_000L

                    // Start real Live A (gen 1) running maintainOwnership + incoming frame loop.
                    val wsA = ScriptedFrameSession(sampleHello(envId))
                    val aReady = CompletableDeferred<Unit>()
                    val jobA = launch {
                        channel.runAgentWebSocketSession(
                            session = wsA,
                            tokenContext = AuthenticatedTokenContext("tok-a", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { aReady.complete(Unit) },
                        )
                    }
                    aReady.await()
                    val liveA = assertNotNull(channel.currentLiveSession(envId))
                    assertEquals(ConnectionGeneration(1L), liveA.generation)

                    // Start B -> commits B in Redis, hits double-unknown -> retains newWs & protects A.
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    val bPromoted = CompletableDeferred<Unit>()
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bPromoted.complete(Unit) },
                        )
                    }
                    while (channel.unresolvedPublishReconciliationGeneration(envId) == null) {
                        delay(5L)
                    }
                    // Advance past 30s DB heartbeat persist throttle so A's Heartbeat ACTUALLY runs
                    // updateEnvironmentHeartbeat (which observes PG=2 != A=1) during Redis outage!
                    timeSource += 31.seconds
                    wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 10L))
                    delay(180L)
                    assertTrue(store.heartbeatUpdateCalls.get() >= 1, "Real A DB heartbeat mismatch check must have run")
                    assertFalse(liveA.closed, "Real A MUST NOT prematurely self-detach during double-unknown reconciliation")
                    assertTrue(currentCallsDuringOutage.get() >= 2, "B must actively poll Redis while retaining newWs")
                    assertEquals(ConnectionGeneration(2L), channel.unresolvedPublishReconciliationGeneration(envId))

                    // Redis recovers returning Found(B) -> B seamlessly promotes to Live & settles A!
                    redisOutage.set(false)
                    bPromoted.await()

                    val liveB = assertNotNull(channel.currentLiveSession(envId))
                    assertEquals(ConnectionGeneration(2L), liveB.generation)
                    assertTrue(liveA.closed, "Promoted B must settle and close old A")
                    assertNull(channel.unresolvedPublishReconciliationGeneration(envId))
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation)
                    assertFalse(ConnectionGeneration(2L) in owners.releasedGenerations, "Must never release live B")
                    assertEquals(0, store.rollbackAttemptCount.get(), "Must never roll back committed B")
                    assertTrue("environment_handshake_redis_claim_unknown" in unsettled)

                    wsB.closeIncoming()
                    jobB.join()
                    jobA.join()
                }

                // Branch 2: claim threw BEFORE writing Redis (A still owns Redis), plus Redis outage ->
                // real A runs maintainOwnership + Heartbeat without detaching -> Redis recovers returning
                // Found(A) -> B aborts lock to aborted:<token>, rolls back PG 2 -> 1, exits cleanly ->
                // real A passes post-recovery maintainOwnership + Heartbeat and stays active Live!
                run {
                    val envId = EnvironmentId("env-b-double-unknown-branch-a-wins")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val timeSource = TestTimeSource()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                    val redisOutage = AtomicBoolean(false)
                    val currentCallsDuringOutage = AtomicInteger(0)
                    val owners = FakeEnvironmentOwnerDirectory(
                        claimHook = { _, owner, applyAtomicClaim ->
                            if (owner.generation == ConnectionGeneration(2L)) {
                                // Claim fails BEFORE touching Redis (A still owns Redis), then outage begins.
                                redisOutage.set(true)
                                throw IllegalStateException("simulated network drop BEFORE Redis SET")
                            }
                            applyAtomicClaim()
                        },
                        currentHook = { _, defaultRead ->
                            if (redisOutage.get()) {
                                currentCallsDuringOutage.incrementAndGet()
                                throw IllegalStateException("simulated Redis outage on current()")
                            }
                            defaultRead()
                        },
                        renewHook = { _, _, defaultRenew ->
                            if (redisOutage.get()) {
                                throw IllegalStateException("simulated Redis outage on renew()")
                            }
                            defaultRenew()
                        },
                    )
                    val channel = testChannel(
                        store = store,
                        owners = owners,
                        config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 60_000L),
                        timeSource = timeSource,
                        unsettledCodes = unsettled,
                    )
                    channel.doubleUnknownReconcilePollMillis = 25L
                    channel.doubleUnknownReconcileMaxMillis = 120_000L

                    // Start real Live A (gen 1).
                    val wsA = ScriptedFrameSession(sampleHello(envId))
                    val aReady = CompletableDeferred<Unit>()
                    val jobA = launch {
                        channel.runAgentWebSocketSession(
                            session = wsA,
                            tokenContext = AuthenticatedTokenContext("tok-a", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { aReady.complete(Unit) },
                        )
                    }
                    aReady.await()
                    val liveA = assertNotNull(channel.currentLiveSession(envId))
                    val ownerA = assertNotNull(owners.current(envId))
                    assertEquals(ConnectionGeneration(1L), liveA.generation)

                    // Start B -> bumps PG to 2, fails before Redis SET, hits double-unknown.
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    var bFinished = false
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bFinished = true },
                        )
                    }
                    while (channel.unresolvedPublishReconciliationGeneration(envId) == null) {
                        delay(5L)
                    }
                    assertEquals(ConnectionGeneration(2L), store.currentGen())

                    // Real A executes maintainOwnership + DB Heartbeat check during outage and MUST stay Live!
                    timeSource += 31.seconds
                    wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 20L))
                    delay(180L)
                    assertTrue(store.heartbeatUpdateCalls.get() >= 1, "Real A DB heartbeat mismatch check must have run")
                    assertFalse(liveA.closed, "Real A MUST NOT prematurely detach while B reconciles double-unknown")
                    assertTrue(currentCallsDuringOutage.get() >= 2)

                    // Redis recovers returning Found(A) -> B aborts lock, rolls back PG 2 -> 1, exits cleanly!
                    redisOutage.set(false)
                    jobB.join()

                    assertFalse(bFinished, "Uncommitted B must NOT publish Live")
                    assertNull(channel.unresolvedPublishReconciliationGeneration(envId))
                    assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG MUST be rolled back to n=1 for A")
                    assertEquals(ownerA, owners.current(envId), "Redis MUST still hold A/1")
                    assertEquals(0, owners.releaseOwnerCalls.get(), "Must NEVER call release(B) when A still owns Redis")
                    assertNull(owners.currentLockToken(envId), "Handshake lock must be cleaned up after rollback")
                    assertTrue("environment_handshake_redis_claim_unknown" in unsettled)

                    // Prove REAL A continues passing maintainOwnership + DB Heartbeat post-recovery!
                    val renewAfterRecoveryBefore = owners.renewOwnerCalls.get()
                    val hbAfterRecoveryBefore = store.heartbeatUpdateCalls.get()
                    timeSource += 31.seconds
                    wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 30L))
                    delay(200L)
                    assertTrue(
                        owners.renewOwnerCalls.get() > renewAfterRecoveryBefore,
                        "Real A must continue passing real maintainOwnership renewals after B rolls back",
                    )
                    assertTrue(
                        store.heartbeatUpdateCalls.get() > hbAfterRecoveryBefore,
                        "Real A must continue persisting DB heartbeats after PG rolls back to n=1",
                    )
                    assertFalse(liveA.closed, "Real A must remain Live and settleable post-recovery")
                    assertSame(liveA, channel.currentLiveSession(envId))

                    wsA.closeIncoming()
                    jobA.join()
                }
            }
        }
    }

    test("P1-5 B: cross-replica two EnvironmentChannel instances protect live A on replica-1 via shared Redis lock beyond 4500ms grace and never reuse unconfirmed pre-abort snapshot") {
        runBlocking {
            withTimeout(20_000L) {
                val envId = EnvironmentId("env-b-cross-replica-two-channels")
                val unsettledA = CopyOnWriteArrayList<String>()
                val unsettledB = CopyOnWriteArrayList<String>()
                val timeSourceA = TestTimeSource()
                val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                val failAbortLock = AtomicBoolean(true)
                val abortAttempts = AtomicInteger(0)
                val owners = FakeEnvironmentOwnerDirectory(
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            // B on replica-2 fails BEFORE mutating Redis; A on replica-1 stays Redis owner!
                            throw IllegalStateException("simulated replica-2 claim timeout before Redis SET")
                        }
                        applyAtomicClaim()
                    },
                    abortLockHook = { _, _, applyAbort ->
                        abortAttempts.incrementAndGet()
                        if (failAbortLock.get()) {
                            // Abort unconfirmed! B MUST NOT reuse pre-abort Found(A) to roll back PG early.
                            false
                        } else {
                            applyAbort()
                        }
                    },
                )

                // TWO COMPLETELY INDEPENDENT EnvironmentChannel instances simulating replica-1 and replica-2:
                // ZERO shared in-memory stateLock or unresolvedPublishReconciliations map!
                val channelA = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-1",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 50L, deadTimeoutMillis = 120_000L),
                    timeSource = timeSourceA,
                    unsettledCodes = unsettledA,
                )
                channelA.doubleUnknownReconcilePollMillis = 40L

                val channelB = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 50L, deadTimeoutMillis = 120_000L),
                    timeSource = TimeSource.Monotonic,
                    unsettledCodes = unsettledB,
                )
                channelB.doubleUnknownReconcilePollMillis = 40L
                channelB.doubleUnknownReconcileMaxMillis = 15_000L

                // 1. Start REAL live A (gen 1) on replica-1 (channelA).
                val wsA = ScriptedFrameSession(sampleHello(envId))
                val aReady = CompletableDeferred<Unit>()
                val jobA = launch {
                    channelA.runAgentWebSocketSession(
                        session = wsA,
                        tokenContext = AuthenticatedTokenContext("tok-a", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { aReady.complete(Unit) },
                    )
                }
                aReady.await()
                val liveA = assertNotNull(channelA.currentLiveSession(envId))
                val ownerA = assertNotNull(owners.current(envId))
                assertEquals("replica-1", ownerA.replicaId)
                assertEquals(ConnectionGeneration(1L), liveA.generation)

                // 2. Start replacement B (gen 2) on replica-2 (channelB).
                //    B bumps PG to 2, claim fails before Redis write, first current() sees Found(A),
                //    abortHandshakeLock fails -> B MUST NOT reuse pre-abort Found(A); B enters bounded
                //    reconciliation renewing handshake-lock:<envId> in Redis!
                val wsB = ScriptedFrameSession(sampleHello(envId))
                var bFinished = false
                val jobB = launch {
                    channelB.runAgentWebSocketSession(
                        session = wsB,
                        tokenContext = AuthenticatedTokenContext("tok-b", envId),
                        expectedProtocolVersion = TestProtocolVersion,
                        refreshStdioForHandshake = { _, _ -> },
                        onHandshakeFinished = { bFinished = true },
                    )
                }
                while (channelB.unresolvedPublishReconciliationGeneration(envId) == null ||
                    "environment_handshake_redis_claim_unknown" !in unsettledB
                ) {
                    delay(10L)
                }

                // Prove ZERO in-memory reconciliation sharing between replica-1 and replica-2!
                assertNull(
                    channelA.unresolvedPublishReconciliationGeneration(envId),
                    "replica-1 MUST NOT share replica-2's in-memory reconciliation map",
                )
                assertEquals(ConnectionGeneration(2L), store.currentGen())
                assertTrue(owners.hasAnyHandshakeLock(envId))

                // 3. Hold unconfirmed abort across > 4500ms (exceeding HandshakeRemoteCommitGraceMillis=4500ms!)
                //    while replica-1 runs real maintainOwnership AND DB Heartbeat mismatch checks.
                delay(1_600L)
                timeSourceA += 31.seconds
                wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 100L))
                delay(1_600L)
                timeSourceA += 31.seconds
                wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 200L))
                delay(1_600L)

                // After 4,800ms (> 4,500ms grace):
                assertTrue(jobB.isActive, "B MUST keep reconciling while abortHandshakeLock stays unconfirmed")
                assertTrue(abortAttempts.get() >= 3, "B must retry abortHandshakeLock during reconciliation")
                assertEquals(0, store.rollbackAttemptCount.get(), "B MUST NOT roll back PG using stale pre-abort read while abort is unconfirmed")
                assertTrue(owners.rollbackLockRenewCalls.get() >= 5, "B must keep renewing Redis handshake lock during reconciliation")
                assertTrue(owners.hasAnyLockCalls.get() >= 5, "replica-1 must observe shared Redis hasAnyHandshakeLock")
                assertTrue(store.heartbeatUpdateCalls.get() >= 2, "replica-1 DB heartbeat mismatch checks must have executed")
                assertFalse(liveA.closed, "Cross-replica A on replica-1 MUST NOT self-detach past 4500ms grace while Redis lock is held")
                assertSame(liveA, channelA.currentLiveSession(envId))

                // 4. Now allow abortHandshakeLock to succeed -> B transitions lock to aborted:<token>,
                //    performs fresh post-abort authoritative read Found(A), rolls back PG 2 -> 1, and exits cleanly!
                failAbortLock.set(false)
                jobB.join()

                assertFalse(bFinished)
                assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG MUST be rolled back to 1 after confirmed abort + post-abort read")
                assertEquals(ownerA, owners.current(envId))
                assertFalse(owners.hasAnyHandshakeLock(envId), "Redis handshake lock must be deleted after rollback")
                assertEquals(0, owners.releaseOwnerCalls.get())
                assertNull(channelB.unresolvedPublishReconciliationGeneration(envId))

                // 5. Verify replica-1's A stays stably Live and healthy after PG=1 and lock deletion!
                val renewBefore = owners.renewOwnerCalls.get()
                val hbBefore = store.heartbeatUpdateCalls.get()
                timeSourceA += 31.seconds
                wsA.sendIncoming(EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 300L))
                delay(200L)
                assertTrue(owners.renewOwnerCalls.get() > renewBefore)
                assertTrue(store.heartbeatUpdateCalls.get() > hbBefore)
                assertFalse(liveA.closed, "Live A on replica-1 must continue settling after cross-replica rollback")
                assertSame(liveA, channelA.currentLiveSession(envId))

                wsA.closeIncoming()
                jobA.join()
            }
        }
    }

    test("P1-5 B: cross-replica background fence reconciler keeps shared Redis lock alive past reconcile timeout, protects real A on replica-1, then rolls back PG 2->1 once abort recovers") {
        runBlocking {
            withTimeout(20_000L) {
                val envId = EnvironmentId("env-b-cross-replica-beyond-reconcile-timeout")
                val unsettledA = CopyOnWriteArrayList<String>()
                val unsettledB = CopyOnWriteArrayList<String>()
                val timeSourceA = TestTimeSource()
                val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                val failAbortLock = AtomicBoolean(true)
                val abortAttempts = AtomicInteger(0)
                val owners = FakeEnvironmentOwnerDirectory(
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            throw IllegalStateException("simulated replica-2 claim timeout before Redis SET")
                        }
                        applyAtomicClaim()
                    },
                    abortLockHook = { _, _, applyAbort ->
                        abortAttempts.incrementAndGet()
                        if (failAbortLock.get()) {
                            false
                        } else {
                            applyAbort()
                        }
                    },
                )

                val channelA = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-1",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 120_000L),
                    timeSource = timeSourceA,
                    unsettledCodes = unsettledA,
                )
                channelA.doubleUnknownReconcilePollMillis = 30L

                val channelB = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 120_000L),
                    timeSource = TimeSource.Monotonic,
                    unsettledCodes = unsettledB,
                )
                channelB.doubleUnknownReconcilePollMillis = 30L
                channelB.doubleUnknownReconcileMaxMillis = 300L
                channelB.backgroundFenceReconcilePollMillis = 30L

                try {
                    // 1. Start REAL live A (gen 1) on replica-1 (channelA).
                    val wsA = ScriptedFrameSession(sampleHello(envId))
                    val aReady = CompletableDeferred<Unit>()
                    val jobA = launch {
                        channelA.runAgentWebSocketSession(
                            session = wsA,
                            tokenContext = AuthenticatedTokenContext("tok-a", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { aReady.complete(Unit) },
                        )
                    }
                    aReady.await()
                    val liveA = assertNotNull(channelA.currentLiveSession(envId))
                    val ownerA = assertNotNull(owners.current(envId))
                    assertEquals("replica-1", ownerA.replicaId)
                    assertEquals(ConnectionGeneration(1L), liveA.generation)

                    // 2. Start replacement B (gen 2) on replica-2 (channelB) with short 300ms reconcile
                    //    budget while abort stays unconfirmed -> B's handshake times out & exits, handing
                    //    lock ownership to the channel-scoped single-flight background reconciler WITHOUT
                    //    releasing the shared Redis handshake lock!
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    var bFinished = false
                    val jobB = launch {
                        channelB.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bFinished = true },
                        )
                    }
                    // Wait until foreground 300ms reconcile timeout elapses and hands off concrete token
                    // to the background reconciler (detaching reservedPublishers while keeping wsB parked).
                    while (channelB.unconfirmedFenceTokenCount() == 0 ||
                        channelB.sessions.snapshotReservedPublishers().isNotEmpty()
                    ) {
                        delay(15L)
                    }

                    assertFalse(bFinished, "Timed-out replacement B must NOT publish Live")
                    assertTrue(
                        channelB.sessions.snapshotReservedPublishers().isEmpty(),
                        "Local Publishing reservation must be empty after foreground handoff",
                    )
                    assertEquals(
                        1,
                        channelB.unconfirmedFenceTokenCount(),
                        "Concrete unconfirmed fence token MUST persist independently of reservedPublishers",
                    )
                    val handedOffToken = assertNotNull(
                        owners.currentLockToken(envId),
                        "Shared Redis handshake lock MUST remain held after reconcile timeout",
                    )
                    assertTrue(channelB.hasUnconfirmedFenceToken(handedOffToken))
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertNull(channelA.unresolvedPublishReconciliationGeneration(envId))
                    assertNull(channelA.activePublishReconciliationGeneration(envId))
                    assertTrue("environment_handshake_redis_claim_unknown" in unsettledB)

                    // 3. Keep abort failing for 4,800ms AFTER handoff (exceeding BOTH the 300ms
                    //    reconcile timeout AND the 4,500ms HandshakeRemoteCommitGraceMillis!) while
                    //    replica-1 runs real maintainOwnership + multiple DB Heartbeat mismatch rounds.
                    //    If the shared lock had been dropped on reconcile timeout, live A would self-detach!
                    val renewsAfterJobBExit = owners.rollbackLockRenewCalls.get()
                    val hasAnyBefore = owners.hasAnyLockCalls.get()
                    delay(1_600L)
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 100L),
                    )
                    delay(1_600L)
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 200L),
                    )
                    delay(1_600L)

                    assertTrue(
                        owners.rollbackLockRenewCalls.get() > renewsAfterJobBExit,
                        "Background reconciler MUST keep renewing Redis handshake lock after foreground handoff",
                    )
                    assertTrue(
                        owners.hasAnyLockCalls.get() > hasAnyBefore,
                        "replica-1 MUST observe shared Redis hasAnyHandshakeLock continuously",
                    )
                    assertTrue(store.heartbeatUpdateCalls.get() >= 2, "replica-1 DB heartbeat checks must have run")
                    assertEquals(0, store.rollbackAttemptCount.get(), "Must NEVER roll back PG while abort is unconfirmed")
                    assertTrue(channelB.hasUnconfirmedFenceToken(handedOffToken))
                    assertFalse(
                        liveA.closed,
                        "Real live A on replica-1 MUST survive past reconcile timeout AND 4500ms grace without self-detaching",
                    )
                    assertSame(liveA, channelA.currentLiveSession(envId))

                    // 4. Restore abort after > 5,100ms total -> background reconciler automatically completes
                    //    abort + fresh post-abort Found(A) + PG rollback 2->1 + confirmed lock release,
                    //    and wakes parked jobB to exit cleanly!
                    failAbortLock.set(false)
                    while (channelB.unconfirmedFenceTokenCount() > 0) {
                        delay(15L)
                    }
                    jobB.join()
                    assertFalse(bFinished, "Non-owner B must exit without publishing Live")

                    assertEquals(0, channelB.unconfirmedFenceTokenCount())
                    assertFalse(channelB.hasUnconfirmedFenceToken(handedOffToken))
                    assertEquals(
                        ConnectionGeneration(1L),
                        store.currentGen(),
                        "Background reconciler MUST restore PG generation 2 -> 1 after confirmed abort + post-abort read",
                    )
                    assertEquals(ownerA, owners.current(envId))
                    assertFalse(owners.hasAnyHandshakeLock(envId), "Shared Redis lock must be released once PG rollback is confirmed")
                    assertNull(owners.currentLockToken(envId))
                    assertEquals(0, owners.releaseOwnerCalls.get())
                    assertTrue(abortAttempts.get() >= 2)

                    // 5. Prove real A on replica-1 continues stably in PG=1 / Redis=A/1 post-reconciliation!
                    val renewBefore = owners.renewOwnerCalls.get()
                    val hbBefore = store.heartbeatUpdateCalls.get()
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 300L),
                    )
                    delay(180L)
                    assertTrue(owners.renewOwnerCalls.get() > renewBefore)
                    assertTrue(store.heartbeatUpdateCalls.get() > hbBefore)
                    assertFalse(liveA.closed, "Real A on replica-1 must keep settling cleanly in PG=1 / Redis=A/1")
                    assertSame(liveA, channelA.currentLiveSession(envId))

                    wsA.closeIncoming()
                    jobA.join()
                } finally {
                    channelB.closeAll()
                    channelA.closeAll()
                }
            }
        }
    }

    test("P1-5 D2: empty reservedPublishers snapshot and activeCommitWindows == 0 never prematurely finalize FailClosedPendingFence or allow Revoke until concrete token abort, PG settlement, and release are confirmed") {
        runBlocking {
            withTimeout(15_000L) {
                // Subcase 1: abort fails during Publishing -> B exits reconcile timeout leaving
                // reservedPublishers empty & activeCommitWindows == 0 -> retry MUST still return false
                // and keep FailClosedPendingFence (rejecting Revoke); abort recovers & rolls back PG
                // 2->1 while release STILL fails -> retry MUST STILL return false; only after release
                // recovers does retry return true and finalize Sealed.
                run {
                    val envId = EnvironmentId("env-d2-empty-snapshot-keeps-pending-fence")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val claimEntered = CompletableDeferred<Unit>()
                    val releaseClaim = CompletableDeferred<Unit>()
                    val failAbortLock = AtomicBoolean(true)
                    val failReleaseLock = AtomicBoolean(true)
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to ownerA,
                        claimHook = { _, _, _ ->
                            claimEntered.complete(Unit)
                            releaseClaim.await()
                            throw IllegalStateException("simulated claim timeout before Redis SET")
                        },
                        abortLockHook = { _, _, applyAbort ->
                            if (failAbortLock.get()) false else applyAbort()
                        },
                        releaseLockHook = { _, _, applyRelease ->
                            if (failReleaseLock.get()) false else applyRelease()
                        },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    channel.doubleUnknownReconcilePollMillis = 25L
                    channel.doubleUnknownReconcileMaxMillis = 120L
                    channel.backgroundFenceReconcilePollMillis = 500L

                    try {
                        val liveA = LiveAgentSession(
                            environmentId = envId,
                            tokenId = "tok-a",
                            generation = ConnectionGeneration(1L),
                            kodexHome = "/home/old/.kodex",
                            wsSession = PassiveOpenFrameSession(),
                            envOwner = TestTenantOwner,
                            phase = SessionPhase.Live,
                        )
                        channel.sessions.liveSessions[envId] = liveA

                        val wsB = ScriptedFrameSession(sampleHello(envId))
                        var bFinished = false
                        val jobB = launch {
                            channel.runAgentWebSocketSession(
                                session = wsB,
                                tokenContext = AuthenticatedTokenContext("tok-b", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                                onHandshakeFinished = { bFinished = true },
                            )
                        }
                        claimEntered.await()
                        val concreteToken = assertNotNull(owners.currentLockToken(envId))

                        // 1. Pre-seal drain timeout triggers abortReservedHandshakeLocksAndAwaitGrace while abort fails.
                        gate.presealPending = true
                        val firstConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertFalse(firstConfirmed)
                        assertFalse(gate.applyFenceTimeoutResult(firstConfirmed))
                        assertTrue(gate.failClosedPendingFence)
                        assertTrue(gate.isSealed)
                        assertFalse(gate.sealedFlag)
                        assertFalse(gate.tryRevokeReopen(), "Revoke MUST be blocked while in FailClosedPendingFence")
                        assertTrue(channel.hasUnconfirmedFenceToken(concreteToken))

                        // 2. Release claimHook -> B hits reconcile timeout, detaches local Publishing slot,
                        //    exits commit window (activeCommitWindows == 0); then wsB disconnects so jobB exits.
                        releaseClaim.complete(Unit)
                        while (gate.activeCommitWindows > 0 || channel.sessions.snapshotReservedPublishers().isNotEmpty()) {
                            delay(15L)
                        }
                        wsB.closeIncoming()
                        jobB.join()

                        assertFalse(bFinished)
                        assertTrue(
                            channel.sessions.snapshotReservedPublishers().isEmpty(),
                            "reservedPublishers MUST be empty after B exits",
                        )
                        assertEquals(0, gate.activeCommitWindows, "activeCommitWindows MUST be 0 after B exits")
                        assertTrue(channel.hasUnconfirmedFenceToken(concreteToken))
                        assertEquals(ConnectionGeneration(2L), store.currentGen())

                        // 3. Retry with empty reservedPublishers & activeCommitWindows == 0 while abort STILL fails ->
                        //    MUST STILL return false and stay FailClosedPendingFence (rejecting Revoke)!
                        val retryWhileAbortFails = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertFalse(
                            retryWhileAbortFails,
                            "Empty reservedPublishers MUST NOT confirm fence while concrete token abort is unconfirmed",
                        )
                        assertFalse(gate.applyFenceTimeoutResult(retryWhileAbortFails))
                        assertTrue(gate.failClosedPendingFence)
                        assertTrue(gate.isSealed)
                        assertFalse(gate.sealedFlag)
                        assertFalse(gate.tryRevokeReopen(), "Revoke MUST remain blocked while fence token is unconfirmed")
                        assertTrue(channel.hasUnconfirmedFenceToken(concreteToken))

                        // 4. Restore abort (completing abort + Found(A) + PG rollback 2->1) while release STILL fails ->
                        //    MUST STILL return false and keep FailClosedPendingFence until lock release is confirmed!
                        failAbortLock.set(false)
                        val retryWhileReleaseFails = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertFalse(
                            retryWhileReleaseFails,
                            "Unconfirmed releaseHandshakeLock MUST keep concrete token pending and block Sealed",
                        )
                        assertFalse(gate.applyFenceTimeoutResult(retryWhileReleaseFails))
                        assertTrue(gate.failClosedPendingFence)
                        assertFalse(gate.sealedFlag)
                        assertFalse(gate.tryRevokeReopen())
                        assertEquals(ConnectionGeneration(1L), store.currentGen(), "PG should already be restored to 1")
                        assertTrue("environment_handshake_lock_release_unconfirmed" in unsettled)
                        assertTrue(channel.hasUnconfirmedFenceToken(concreteToken))

                        // 5. Restore release -> retry confirms full 4-step settlement, clears concrete token,
                        //    returns true, and allows transition FailClosedPendingFence -> finalized Sealed!
                        failReleaseLock.set(false)
                        val finalConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertTrue(finalConfirmed, "Retry MUST return true once abort, owner/PG, and release are all confirmed")
                        assertTrue(gate.applyFenceTimeoutResult(finalConfirmed))
                        assertTrue(gate.sealedFlag)
                        assertFalse(gate.failClosedPendingFence)
                        assertEquals(0, channel.unconfirmedFenceTokenCount())
                        assertNull(owners.currentLockToken(envId))
                        assertEquals(ConnectionGeneration(1L), store.currentGen())
                        assertEquals(ownerA, owners.current(envId))
                        assertSame(liveA, channel.currentLiveSession(envId))
                    } finally {
                        channel.closeAll()
                    }
                }

                // Subcase 2: Direct releaseHandshakeLockIfHeld() unconfirmed-release path (site c):
                // B is fenced before sending claim, rolls back PG 2->1 cleanly, but releaseHandshakeLock
                // returns false -> concrete token MUST be retained in unconfirmedFenceTokens so empty
                // reservedPublishers + activeCommitWindows == 0 stays FailClosedPendingFence until released.
                run {
                    val envId = EnvironmentId("env-d2-release-failure-retains-fence-token")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-local", "/home/old/.kodex", TestTenantOwner)
                    val failReleaseLock = AtomicBoolean(true)
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to ownerA,
                        releaseLockHook = { _, _, applyRelease ->
                            if (failReleaseLock.get()) false else applyRelease()
                        },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    channel.backgroundFenceReconcilePollMillis = 500L
                    val reservedReached = CompletableDeferred<Unit>()
                    val resumeAfterFence = CompletableDeferred<Unit>()
                    channel.onAfterReserveBeforeClaimForTest = {
                        reservedReached.complete(Unit)
                        resumeAfterFence.await()
                    }

                    try {
                        val liveA = LiveAgentSession(
                            environmentId = envId,
                            tokenId = "tok-a",
                            generation = ConnectionGeneration(1L),
                            kodexHome = "/home/old/.kodex",
                            wsSession = PassiveOpenFrameSession(),
                            envOwner = TestTenantOwner,
                            phase = SessionPhase.Live,
                        )
                        channel.sessions.liveSessions[envId] = liveA

                        val wsB = ScriptedFrameSession(sampleHello(envId))
                        val jobB = launch {
                            channel.runAgentWebSocketSession(
                                session = wsB,
                                tokenContext = AuthenticatedTokenContext("tok-b", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                            )
                        }
                        reservedReached.await()
                        val concreteToken = assertNotNull(owners.currentLockToken(envId))

                        gate.presealPending = true
                        val firstConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertFalse(firstConfirmed)
                        assertFalse(gate.applyFenceTimeoutResult(firstConfirmed))
                        assertTrue(gate.failClosedPendingFence)
                        assertFalse(gate.tryRevokeReopen())

                        // B skips claim, rolls back PG 2->1, then hits release failure in finally!
                        resumeAfterFence.complete(Unit)
                        jobB.join()

                        assertTrue(channel.sessions.snapshotReservedPublishers().isEmpty())
                        assertEquals(0, gate.activeCommitWindows)
                        assertEquals(ConnectionGeneration(1L), store.currentGen())
                        assertTrue("environment_handshake_lock_release_unconfirmed" in unsettled)
                        assertTrue(channel.hasUnconfirmedFenceToken(concreteToken))

                        val retryWhileReleaseFails = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertFalse(retryWhileReleaseFails)
                        assertFalse(gate.applyFenceTimeoutResult(retryWhileReleaseFails))
                        assertTrue(gate.failClosedPendingFence)
                        assertFalse(gate.sealedFlag)
                        assertFalse(gate.tryRevokeReopen())

                        failReleaseLock.set(false)
                        val finalConfirmed = channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 60L)
                        assertTrue(finalConfirmed)
                        assertTrue(gate.applyFenceTimeoutResult(finalConfirmed))
                        assertTrue(gate.sealedFlag)
                        assertFalse(gate.failClosedPendingFence)
                        assertEquals(0, channel.unconfirmedFenceTokenCount())
                        assertNull(owners.currentLockToken(envId))
                        assertSame(liveA, channel.currentLiveSession(envId))
                    } finally {
                        channel.closeAll()
                    }
                }
            }
        }
    }

    test("P1-5 B1: post-timeout Found(B) promotes still-open newWs to real Live (Scheme A), and when newWs physically closed NEVER deletes B or clears fence ledger until legally superseded (Scheme B)") {
        runBlocking {
            withTimeout(20_000L) {
                // Subcase 1 (Scheme A): claim ACTUALLY commits B in Redis then throws; owners.current
                // stays Unavailable past 300ms foreground reconcile budget while newWs stays OPEN ->
                // Redis recovers returning Found(B) -> background reconciler promotes B to real Live,
                // settles A, confirms lock release, clears ledger, and NEVER deletes B from Redis!
                run {
                    val envId = EnvironmentId("env-b1-scheme-a-promote-live-after-timeout")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                    val currentUnavailable = AtomicBoolean(true)
                    val owners = FakeEnvironmentOwnerDirectory(
                        claimHook = { _, owner, applyAtomicClaim ->
                            if (owner.generation == ConnectionGeneration(2L)) {
                                // Redis ACTUALLY commits B first, then reply is lost!
                                check(applyAtomicClaim())
                                throw IllegalStateException("simulated claim reply lost AFTER Redis SET B")
                            }
                            applyAtomicClaim()
                        },
                        currentHook = { _, defaultRead ->
                            if (currentUnavailable.get()) {
                                throw IllegalStateException("simulated Redis unavailable during foreground reconcile")
                            }
                            defaultRead()
                        },
                    )
                    val channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                    channel.doubleUnknownReconcilePollMillis = 25L
                    channel.doubleUnknownReconcileMaxMillis = 250L
                    channel.backgroundFenceReconcilePollMillis = 25L

                    try {
                        // Start real live A (gen 1) on same replica.
                        currentUnavailable.set(false)
                        val wsA = ScriptedFrameSession(sampleHello(envId))
                        val aReady = CompletableDeferred<Unit>()
                        val jobA = launch {
                            channel.runAgentWebSocketSession(
                                session = wsA,
                                tokenContext = AuthenticatedTokenContext("tok-a", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                                onHandshakeFinished = { aReady.complete(Unit) },
                            )
                        }
                        aReady.await()
                        val liveA = assertNotNull(channel.currentLiveSession(envId))
                        assertEquals(ConnectionGeneration(1L), liveA.generation)

                        // Now simulate double-unknown after Redis ACTUALLY commits B (gen 2) with wsB OPEN.
                        currentUnavailable.set(true)
                        val wsB = ScriptedFrameSession(sampleHello(envId))
                        val bPromotedReady = CompletableDeferred<Unit>()
                        val jobB = launch {
                            channel.runAgentWebSocketSession(
                                session = wsB,
                                tokenContext = AuthenticatedTokenContext("tok-b", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                                onHandshakeFinished = { bPromotedReady.complete(Unit) },
                            )
                        }

                        // Wait past 250ms foreground reconcile timeout: commit window exits, reservedPublishers
                        // empties, and concrete token is handed off to background reconciler while wsB stays parked!
                        while (!channel.hasUnconfirmedHandshakeFences() ||
                            gate.activeCommitWindows > 0 ||
                            channel.sessions.snapshotReservedPublishers().isNotEmpty()
                        ) {
                            delay(15L)
                        }
                        assertFalse(bPromotedReady.isCompleted)
                        assertEquals(0, gate.activeCommitWindows)
                        assertTrue(channel.sessions.snapshotReservedPublishers().isEmpty())
                        assertEquals(1, channel.unconfirmedFenceTokenCount())
                        assertEquals(ConnectionGeneration(2L), store.currentGen())

                        // Redis recovers -> background reconciler reads Found(B), promotes parked wsB to real Live,
                        // settles A, releases lock, clears ledger, and wakes jobB into its live session loop!
                        currentUnavailable.set(false)
                        bPromotedReady.await()
                        while (channel.hasUnconfirmedHandshakeFences()) {
                            delay(15L)
                        }

                        val liveB = assertNotNull(channel.currentLiveSession(envId))
                        assertEquals(ConnectionGeneration(2L), liveB.generation)
                        assertFalse(liveB.closed)
                        assertTrue(liveA.closed, "Previous session A MUST be settled when background promotes B")
                        assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation)
                        assertFalse(
                            ConnectionGeneration(2L) in owners.releasedGenerations,
                            "Must NEVER call owners.release for committed B owner (gen 2)",
                        )
                        assertNull(owners.currentLockToken(envId))
                        assertEquals(0, channel.unconfirmedFenceTokenCount())
                        assertEquals(ConnectionGeneration(2L), store.currentGen())

                        // Prove promoted B is genuinely running its live session loop (processes Heartbeat).
                        val hbBefore = store.heartbeatUpdateCalls.get()
                        wsB.sendIncoming(
                            EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(2L), timestampEpochMillis = 999L),
                        )
                        delay(120L)
                        assertFalse(liveB.closed)
                        assertSame(liveB, channel.currentLiveSession(envId))
                        assertTrue(store.heartbeatUpdateCalls.get() >= hbBefore)

                        wsB.closeIncoming()
                        jobB.join()
                        jobA.join()
                    } finally {
                        channel.closeAll()
                    }
                }

                // Subcase 2 (Scheme B): claim ACTUALLY commits B in Redis then throws; owners.current stays
                // Unavailable while newWs PHYSICALLY DISCONNECTS -> Redis recovers returning Found(B) ->
                // background reconciler MUST NOT call owners.release(B) and MUST NOT clear concrete token
                // from unconfirmedFenceTokens (`abortReservedHandshakeLocksAndAwaitGrace() == false`) until
                // a new reconnect C (gen 3) legally supersedes B (PG=3, Redis=C/3)!
                run {
                    val envId = EnvironmentId("env-b1-scheme-b-disconnected-keeps-ledger")
                    val unsettled = CopyOnWriteArrayList<String>()
                    val gate = FakePresealGate()
                    val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                    val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-1", "/home/old/.kodex", TestTenantOwner)
                    val currentUnavailable = AtomicBoolean(true)
                    val claimCommittedB = CompletableDeferred<Unit>()
                    val owners = FakeEnvironmentOwnerDirectory(
                        initialOwner = envId to ownerA,
                        claimHook = { _, owner, applyAtomicClaim ->
                            if (owner.generation == ConnectionGeneration(2L)) {
                                check(applyAtomicClaim())
                                claimCommittedB.complete(Unit)
                                throw IllegalStateException("simulated claim reply lost AFTER Redis SET B")
                            }
                            applyAtomicClaim()
                        },
                        currentHook = { _, defaultRead ->
                            if (currentUnavailable.get()) {
                                throw IllegalStateException("simulated Redis unavailable")
                            }
                            defaultRead()
                        },
                    )
                    val channel = testChannel(
                        store = store,
                        owners = owners,
                        replicaId = "replica-2",
                        presealGate = gate,
                        unsettledCodes = unsettled,
                    )
                    channel.doubleUnknownReconcilePollMillis = 25L
                    channel.doubleUnknownReconcileMaxMillis = 250L
                    channel.backgroundFenceReconcilePollMillis = 40L

                    try {
                        val wsB = ScriptedFrameSession(sampleHello(envId))
                        var bFinished = false
                        val jobB = launch {
                            channel.runAgentWebSocketSession(
                                session = wsB,
                                tokenContext = AuthenticatedTokenContext("tok-b", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                                onHandshakeFinished = { bFinished = true },
                            )
                        }
                        claimCommittedB.await()
                        val tokenB = assertNotNull(owners.currentLockToken(envId))

                        // Physically disconnect wsB while Redis is still unavailable -> jobB exits, handing off
                        // concrete tokenB with pendingPromotion = null.
                        wsB.closeIncoming()
                        jobB.join()
                        assertFalse(bFinished)
                        assertEquals(0, gate.activeCommitWindows)
                        assertTrue(channel.hasUnconfirmedFenceToken(tokenB))

                        // Redis recovers returning Found(B) with NO live B -> Scheme B MUST NEVER delete B
                        // and MUST retain tokenB in unconfirmedFenceTokens so abortReservedHandshakeLocksAndAwaitGrace() == false!
                        currentUnavailable.set(false)
                        delay(150L)

                        assertEquals(0, owners.releaseOwnerCalls.get(), "Scheme B MUST NEVER call owners.release(B)")
                        assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation, "Redis owner B must remain intact")
                        assertEquals(ConnectionGeneration(2L), store.currentGen())
                        assertTrue(channel.hasUnconfirmedFenceToken(tokenB), "Concrete tokenB MUST stay in unconfirmedFenceTokens")
                        assertTrue(channel.hasUnconfirmedHandshakeFences())
                        assertFalse(
                            channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L),
                            "abortReservedHandshakeLocksAndAwaitGrace MUST return false while committed orphan B is unresolved",
                        )
                        assertTrue("environment_handshake_unconfirmed_fence_claimed_by_target_without_live" in unsettled)

                        // Fresh daemon reconnect C (gen 3) legally supersedes B -> PG=3, Redis=C/3 ->
                        // now Scheme B verifies locked PG (3 > 2) & Redis (3 >= 3) and cleanly clears tokenB!
                        val wsC = ScriptedFrameSession(sampleHello(envId))
                        val cReady = CompletableDeferred<Unit>()
                        val jobC = launch {
                            channel.runAgentWebSocketSession(
                                session = wsC,
                                tokenContext = AuthenticatedTokenContext("tok-c", envId),
                                expectedProtocolVersion = TestProtocolVersion,
                                refreshStdioForHandshake = { _, _ -> },
                                onHandshakeFinished = { cReady.complete(Unit) },
                            )
                        }
                        cReady.await()
                        assertEquals(ConnectionGeneration(3L), store.currentGen())
                        assertEquals(ConnectionGeneration(3L), owners.current(envId)?.generation)

                        assertTrue(
                            channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L),
                            "Once legally superseded by higher published gen 3, concrete tokenB may be cleared",
                        )
                        assertEquals(0, channel.unconfirmedFenceTokenCount())
                        assertFalse(channel.hasUnconfirmedHandshakeFences())

                        wsC.closeIncoming()
                        jobC.join()
                    } finally {
                        channel.closeAll()
                    }
                }
            }
        }
    }

    test("P1-5 B2: foreground PG 2->1 rollback failure after confirmed non-owner and abort hands off concrete lockToken without releasing lock, protecting cross-replica A until PG recovers") {
        runBlocking {
            withTimeout(20_000L) {
                val envId = EnvironmentId("env-b2-fg-pg-rollback-failure-handoff")
                val unsettledA = CopyOnWriteArrayList<String>()
                val unsettledB = CopyOnWriteArrayList<String>()
                val timeSourceA = TestTimeSource()
                val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                val failPgRollback = AtomicBoolean(true)
                store.onRollbackHook = { _, _, _ ->
                    if (failPgRollback.get()) {
                        throw IllegalStateException("simulated PG rollback failure after confirmed abort")
                    }
                }
                val owners = FakeEnvironmentOwnerDirectory(
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            throw IllegalStateException("simulated claim timeout before Redis SET")
                        }
                        applyAtomicClaim()
                    },
                )

                val channelA = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-1",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 120_000L),
                    timeSource = timeSourceA,
                    unsettledCodes = unsettledA,
                )
                val channelB = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    config = EnvironmentHubConfig(heartbeatIntervalMillis = 40L, deadTimeoutMillis = 120_000L),
                    timeSource = TimeSource.Monotonic,
                    unsettledCodes = unsettledB,
                )
                channelB.doubleUnknownReconcilePollMillis = 25L
                channelB.doubleUnknownReconcileMaxMillis = 250L
                channelB.backgroundFenceReconcilePollMillis = 30L

                try {
                    // 1. Start real live A (gen 1) on replica-1.
                    val wsA = ScriptedFrameSession(sampleHello(envId))
                    val aReady = CompletableDeferred<Unit>()
                    val jobA = launch {
                        channelA.runAgentWebSocketSession(
                            session = wsA,
                            tokenContext = AuthenticatedTokenContext("tok-a", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { aReady.complete(Unit) },
                        )
                    }
                    aReady.await()
                    val liveA = assertNotNull(channelA.currentLiveSession(envId))
                    val ownerA = assertNotNull(owners.current(envId))
                    assertEquals(ConnectionGeneration(1L), liveA.generation)
                    val releaseLockCountBeforeB = owners.releaseLockCalls.get()

                    // 2. Replacement B on replica-2 hits claim error, confirms Redis == Found(A) + abort == true
                    //    (aborted:<token>), then PG rollback 2->1 THROWS! Foreground MUST return false from
                    //    rollbackOrMarkUnsettled/trySettleDefinitive, hand off concrete lockToken to background
                    //    WITHOUT releasing the shared lock, and exit jobB cleanly!
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    var bFinished = false
                    val jobB = launch {
                        channelB.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { bFinished = true },
                        )
                    }
                    jobB.join()

                    assertFalse(bFinished)
                    assertEquals(
                        releaseLockCountBeforeB,
                        owners.releaseLockCalls.get(),
                        "Foreground MUST NOT release shared handshake lock when PG 2->1 rollback failed",
                    )
                    val heldToken = assertNotNull(
                        owners.currentLockToken(envId),
                        "aborted:<token> lock MUST stay held by background reconciler while PG == 2",
                    )
                    assertEquals("$HandshakeLockAbortedPrefix$heldToken", owners.currentLockState(envId))
                    assertTrue(channelB.hasUnconfirmedFenceToken(heldToken))
                    assertTrue(channelB.hasUnconfirmedHandshakeFences())
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue("environment_handshake_claim_unknown_reconciled_rollback_unconfirmed" in unsettledB)

                    // 3. Keep PG rollback failing for > 4,800ms (> 4,500ms HandshakeRemoteCommitGraceMillis)
                    //    while replica-1 runs real maintainOwnership + DB Heartbeat mismatch rounds.
                    val renewsBefore = owners.rollbackLockRenewCalls.get()
                    val hasAnyBefore = owners.hasAnyLockCalls.get()
                    delay(1_600L)
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 100L),
                    )
                    delay(1_600L)
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 200L),
                    )
                    delay(1_600L)

                    assertTrue(owners.rollbackLockRenewCalls.get() > renewsBefore)
                    assertTrue(owners.hasAnyLockCalls.get() > hasAnyBefore)
                    assertTrue(store.heartbeatUpdateCalls.get() >= 2)
                    assertFalse(liveA.closed, "Cross-replica real A MUST NOT self-detach while background retries PG rollback")
                    assertSame(liveA, channelA.currentLiveSession(envId))

                    // 4. Restore PG rollback -> background reconciler automatically rolls back PG 2->1,
                    //    confirms lock release, clears unconfirmedFenceTokens, and A keeps settling stably!
                    failPgRollback.set(false)
                    while (channelB.hasUnconfirmedHandshakeFences()) {
                        delay(15L)
                    }

                    assertEquals(0, channelB.unconfirmedFenceTokenCount())
                    assertEquals(ConnectionGeneration(1L), store.currentGen())
                    assertEquals(ownerA, owners.current(envId))
                    assertNull(owners.currentLockToken(envId))
                    assertTrue(owners.releaseLockCalls.get() > releaseLockCountBeforeB)

                    val renewBefore = owners.renewOwnerCalls.get()
                    val hbBefore = store.heartbeatUpdateCalls.get()
                    timeSourceA += 31.seconds
                    wsA.sendIncoming(
                        EnvironmentControlFrame.Heartbeat(generation = ConnectionGeneration(1L), timestampEpochMillis = 300L),
                    )
                    delay(180L)
                    assertTrue(owners.renewOwnerCalls.get() > renewBefore)
                    assertTrue(store.heartbeatUpdateCalls.get() > hbBefore)
                    assertFalse(liveA.closed)
                    assertSame(liveA, channelA.currentLiveSession(envId))

                    wsA.closeIncoming()
                    jobA.join()
                } finally {
                    channelB.closeAll()
                    channelA.closeAll()
                }
            }
        }
    }

    test("P1-5 D2: releaseHandshakeLock and unconfirmedFenceTokens registration strictly precede exitCommitWindow with zero controller-observable gap") {
        runBlocking {
            withTimeout(10_000L) {
                val envId = EnvironmentId("env-d2-gap-free-release-before-exit-window")
                val events = CopyOnWriteArrayList<String>()
                val unsettled = CopyOnWriteArrayList<String>()
                val store = FakeEnvironmentStore(envId, initialGeneration = 0L)
                val failRelease = AtomicBoolean(true)
                val owners = FakeEnvironmentOwnerDirectory(
                    events = events,
                    releaseLockHook = { _, _, applyRelease ->
                        events.add("releaseHandshakeLockAttempt")
                        if (failRelease.get()) false else applyRelease()
                    },
                )
                lateinit var channel: EnvironmentChannel
                val fencesVisibleAtExitWindow = AtomicBoolean(false)
                val gate = FakePresealGate(
                    events = events,
                    onExitCommitWindow = {
                        // At the EXACT instant activeCommitWindows decrements to 0, the failed lock
                        // release MUST ALREADY be recorded in unconfirmedFenceTokens (zero gap!).
                        fencesVisibleAtExitWindow.set(channel.hasUnconfirmedHandshakeFences())
                    },
                )
                channel = testChannel(store = store, owners = owners, presealGate = gate, unsettledCodes = unsettled)
                channel.backgroundFenceReconcilePollMillis = 500L

                try {
                    val ws = ScriptedFrameSession(sampleHello(envId))
                    val ready = CompletableDeferred<Unit>()
                    val job = launch {
                        channel.runAgentWebSocketSession(
                            session = ws,
                            tokenContext = AuthenticatedTokenContext("tok-1", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = {
                                events.add("onHandshakeFinished")
                                ready.complete(Unit)
                            },
                        )
                    }
                    ready.await()

                    assertEquals(0, gate.activeCommitWindows)
                    assertTrue(
                        fencesVisibleAtExitWindow.get(),
                        "unconfirmedFenceTokens MUST already be visible when exitCommitWindow() executes (zero gap)",
                    )
                    assertTrue(channel.hasUnconfirmedHandshakeFences())
                    val releaseAttemptIdx = events.indexOf("releaseHandshakeLockAttempt")
                    val exitWindowIdx = events.indexOf("exitCommitWindow")
                    val finishedIdx = events.indexOf("onHandshakeFinished")
                    assertTrue(
                        releaseAttemptIdx in 0 until exitWindowIdx,
                        "releaseHandshakeLock MUST execute strictly before exitCommitWindow: $events",
                    )
                    assertTrue(
                        exitWindowIdx < finishedIdx,
                        "exitCommitWindow MUST execute before onHandshakeFinished: $events",
                    )

                    // Normal-drain seal path sees activeCommitWindows == 0 yet hasUnconfirmedHandshakeFences() == true
                    // -> abortReservedHandshakeLocksAndAwaitGrace() returns false until lock release succeeds!
                    assertFalse(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))
                    failRelease.set(false)
                    assertTrue(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))
                    assertFalse(channel.hasUnconfirmedHandshakeFences())

                    ws.closeIncoming()
                    job.join()
                } finally {
                    channel.closeAll()
                }
            }
        }
    }

    test("P1-5 B1 R11: promotion state and Live publication are linearized under stateLock so pre-publish cancellation never detaches or releases Redis owner B") {
        runBlocking {
            withTimeout(15_000L) {
                val envId = EnvironmentId("env-b1-r11-linearized-cancel-vs-promote")
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate()
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-1", "/home/old/.kodex", TestTenantOwner)
                val currentUnavailable = AtomicBoolean(true)
                val claimCommittedB = CompletableDeferred<Unit>()
                val owners = FakeEnvironmentOwnerDirectory(
                    initialOwner = envId to ownerA,
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            check(applyAtomicClaim())
                            claimCommittedB.complete(Unit)
                            throw IllegalStateException("simulated claim reply lost AFTER Redis SET B")
                        }
                        applyAtomicClaim()
                    },
                    currentHook = { _, defaultRead ->
                        if (currentUnavailable.get()) {
                            throw IllegalStateException("simulated Redis unavailable")
                        }
                        defaultRead()
                    },
                )
                val channel = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    presealGate = gate,
                    unsettledCodes = unsettled,
                )
                channel.doubleUnknownReconcilePollMillis = 25L
                channel.doubleUnknownReconcileMaxMillis = 120L
                channel.backgroundFenceReconcilePollMillis = 40L

                try {
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                        )
                    }
                    claimCommittedB.await()
                    val tokenB = assertNotNull(owners.currentLockToken(envId))

                    // Wait until foreground inline reconcile times out and parks B in PendingLivePromotion.
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (gate.activeCommitWindows != 0 || !channel.hasUnconfirmedFenceToken(tokenB)) {
                        check(System.currentTimeMillis() < deadline) { "Timed out waiting for parked promotion" }
                        delay(20L)
                    }

                    // Cancel the waiting handshake coroutine BEFORE Redis recovers -> linearized closePendingPromotion
                    // MUST transition Waiting -> Closed without calling detachSession / owners.release!
                    jobB.cancel()
                    jobB.join()
                    assertEquals(0, owners.releaseOwnerCalls.get(), "Cancelling unpublished promotion MUST NEVER release Redis owner B")
                    assertNull(channel.currentLiveSession(envId))

                    // Now Redis recovers returning Found(B): tryPromotePendingFenceLive MUST return null and
                    // enter Scheme B (preserving Redis owner B & retaining tokenB until higher gen C supersedes).
                    currentUnavailable.set(false)
                    delay(160L)
                    assertEquals(0, owners.releaseOwnerCalls.get(), "Scheme B MUST NEVER delete Redis owner B")
                    assertEquals(ConnectionGeneration(2L), owners.current(envId)?.generation)
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue(channel.hasUnconfirmedFenceToken(tokenB))
                    assertFalse(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))
                } finally {
                    channel.closeAll()
                }
            }
        }
    }

    test("P1-5 B1 R11: monotonic Scheme B retains confirmed target claim even when lock release initially fails and Redis owner B later expires to Absent (never rolls back PG 2->1)") {
        runBlocking {
            withTimeout(15_000L) {
                val envId = EnvironmentId("env-b1-r11-monotonic-scheme-b-ttl-expire")
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate()
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-1", "/home/old/.kodex", TestTenantOwner)
                val currentUnavailable = AtomicBoolean(true)
                val failLockRelease = AtomicBoolean(true)
                val claimCommittedB = CompletableDeferred<Unit>()
                val owners = FakeEnvironmentOwnerDirectory(
                    initialOwner = envId to ownerA,
                    claimHook = { _, owner, applyAtomicClaim ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            check(applyAtomicClaim())
                            claimCommittedB.complete(Unit)
                            throw IllegalStateException("simulated claim reply lost AFTER Redis SET B")
                        }
                        applyAtomicClaim()
                    },
                    currentHook = { _, defaultRead ->
                        if (currentUnavailable.get()) {
                            throw IllegalStateException("simulated Redis unavailable")
                        }
                        defaultRead()
                    },
                    releaseLockHook = { _, _, applyRelease ->
                        if (failLockRelease.get()) {
                            throw IllegalStateException("simulated lock release failure in Scheme B")
                        }
                        applyRelease()
                    },
                )
                val channel = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    presealGate = gate,
                    unsettledCodes = unsettled,
                )
                channel.doubleUnknownReconcilePollMillis = 25L
                channel.doubleUnknownReconcileMaxMillis = 150L
                channel.backgroundFenceReconcilePollMillis = 40L

                try {
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                        )
                    }
                    claimCommittedB.await()
                    val tokenB = assertNotNull(owners.currentLockToken(envId))
                    wsB.closeIncoming()
                    jobB.join()

                    // Redis recovers returning Found(B) -> Scheme B latches targetClaimConfirmedWithoutLive=true,
                    // while releaseHandshakeLock throws (so aborted:<tokenB> stays held).
                    currentUnavailable.set(false)
                    val seenSchemeBDeadline = System.currentTimeMillis() + 5_000L
                    while ("environment_handshake_unconfirmed_fence_claimed_by_target_without_live" !in unsettled) {
                        check(System.currentTimeMillis() < seenSchemeBDeadline) { "Timed out waiting for Scheme B" }
                        delay(20L)
                    }
                    assertNotNull(owners.currentLockToken(envId), "Lock should still be held while release fails")
                    val renewsAfterLatch = owners.rollbackLockRenewCalls.get()

                    // Simulate Redis owner B naturally expiring (TTL -> Absent) while lock is STILL held!
                    owners.expireOwnerDirectly(envId)
                    delay(200L)

                    // Monotonic Scheme B MUST NEVER roll back PG 2 -> 1, MUST NOT renew the lock further,
                    // and MUST keep tokenB unsettled!
                    assertEquals(ConnectionGeneration(2L), store.currentGen(), "Monotonic Scheme B MUST NEVER roll back PG after B TTL expiry")
                    assertEquals(0, store.rollbackAttemptCount.get(), "Monotonic Scheme B MUST NEVER invoke rollbackUnpublishedGeneration")
                    assertEquals(renewsAfterLatch, owners.rollbackLockRenewCalls.get(), "Monotonic Scheme B MUST stop renewing its own aborted lock")
                    assertTrue(channel.hasUnconfirmedFenceToken(tokenB))
                    assertFalse(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))

                    // Lock release recovers -> aborted lock clears -> fresh reconnect C (gen 3) legally supersedes B!
                    failLockRelease.set(false)
                    val lockClearedDeadline = System.currentTimeMillis() + 5_000L
                    while (owners.currentLockToken(envId) != null) {
                        check(System.currentTimeMillis() < lockClearedDeadline) { "Timed out waiting for Scheme B lock release" }
                        delay(20L)
                    }
                    // Still unsettled until C actually publishes gen 3!
                    assertTrue(channel.hasUnconfirmedFenceToken(tokenB))

                    val wsC = ScriptedFrameSession(sampleHello(envId))
                    val cReady = CompletableDeferred<Unit>()
                    val jobC = launch {
                        channel.runAgentWebSocketSession(
                            session = wsC,
                            tokenContext = AuthenticatedTokenContext("tok-c", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                            onHandshakeFinished = { cReady.complete(Unit) },
                        )
                    }
                    cReady.await()
                    assertEquals(ConnectionGeneration(3L), store.currentGen())
                    assertEquals(ConnectionGeneration(3L), owners.current(envId)?.generation)
                    assertTrue(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))
                    assertFalse(channel.hasUnconfirmedHandshakeFences())

                    wsC.closeIncoming()
                    jobC.join()
                } finally {
                    channel.closeAll()
                }
            }
        }
    }

    test("P1-5 B2 R11: background PG rollback CAS-miss with PG already at prevGen still requires authoritative Redis prevGen confirmation before clearing fence") {
        runBlocking {
            withTimeout(15_000L) {
                val envId = EnvironmentId("env-b2-r11-cas-miss-requires-redis-prev-gen")
                val unsettled = CopyOnWriteArrayList<String>()
                val gate = FakePresealGate()
                val store = FakeEnvironmentStore(envId, initialGeneration = 1L)
                val ownerA = EnvironmentOwner(ConnectionGeneration(1L), "replica-1", "/home/old/.kodex", TestTenantOwner)
                val currentUnavailable = AtomicBoolean(true)
                val claimFailed = CompletableDeferred<Unit>()
                val owners = FakeEnvironmentOwnerDirectory(
                    initialOwner = envId to ownerA,
                    claimHook = { _, owner, _ ->
                        if (owner.generation == ConnectionGeneration(2L)) {
                            claimFailed.complete(Unit)
                            throw IllegalStateException("simulated claim network failure BEFORE Redis SET")
                        }
                        true
                    },
                    currentHook = { _, defaultRead ->
                        if (currentUnavailable.get()) {
                            throw IllegalStateException("simulated Redis unavailable")
                        }
                        defaultRead()
                    },
                )
                val channel = testChannel(
                    store = store,
                    owners = owners,
                    replicaId = "replica-2",
                    presealGate = gate,
                    unsettledCodes = unsettled,
                )
                channel.doubleUnknownReconcilePollMillis = 25L
                channel.doubleUnknownReconcileMaxMillis = 120L
                channel.backgroundFenceReconcilePollMillis = 40L

                try {
                    val wsB = ScriptedFrameSession(sampleHello(envId))
                    val jobB = launch {
                        channel.runAgentWebSocketSession(
                            session = wsB,
                            tokenContext = AuthenticatedTokenContext("tok-b", envId),
                            expectedProtocolVersion = TestProtocolVersion,
                            refreshStdioForHandshake = { _, _ -> },
                        )
                    }
                    claimFailed.await()
                    val tokenB = assertNotNull(owners.currentLockToken(envId))
                    wsB.closeIncoming()
                    jobB.join()
                    assertEquals(ConnectionGeneration(2L), store.currentGen())
                    assertTrue(channel.hasUnconfirmedFenceToken(tokenB))

                    // Switch Redis current() to return Absent (NOT Found(ownerA/gen 1)!):
                    // First poll hits PG rollback CAS (PG becomes 1), then postRead sees Absent != prevGen(1) -> returns false.
                    // Subsequent polls CAS-miss (PG is ALREADY 1!) and enter inspectPgLockedSafe(): MUST STILL return false
                    // while Redis does not authoritatively confirm ownerA (gen 1)!
                    owners.expireOwnerDirectly(envId)
                    currentUnavailable.set(false)
                    val rollbackDeadline = System.currentTimeMillis() + 5_000L
                    while (store.rollbackAttemptCount.get() < 2) {
                        check(System.currentTimeMillis() < rollbackDeadline) { "Timed out waiting for CAS-miss retry poll" }
                        delay(20L)
                    }
                    assertEquals(ConnectionGeneration(1L), store.currentGen())
                    assertTrue(
                        channel.hasUnconfirmedFenceToken(tokenB),
                        "CAS-miss with PG==prevGen MUST NOT clear fence while Redis does not confirm prevGen(1)",
                    )
                    assertFalse(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))

                    // Now Redis authoritatively confirms ownerA (gen 1) -> CAS-miss inspectPgLockedSafe confirms both
                    // lock held + Redis prevGen(1) and cleanly clears tokenB!
                    owners.putOwnerDirectly(envId, ownerA)
                    assertTrue(channel.abortReservedHandshakeLocksAndAwaitGrace(graceMillis = 50L))
                    assertFalse(channel.hasUnconfirmedFenceToken(tokenB))
                    assertFalse(channel.hasUnconfirmedHandshakeFences())
                } finally {
                    channel.closeAll()
                }
            }
        }
    }
}
