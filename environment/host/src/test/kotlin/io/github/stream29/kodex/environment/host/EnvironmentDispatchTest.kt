@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject

private object NoopFrameSession : EnvironmentFrameSession {
    override suspend fun receive(): EnvironmentFrame? = null
    override suspend fun send(frame: EnvironmentFrame) = Unit
    override suspend fun sendControl(frame: EnvironmentControlFrame) = Unit
    override suspend fun awaitClose(): EnvironmentClose? = null
    override suspend fun close(reason: EnvironmentClose) = Unit
}

private fun EnvironmentControlFrame.asText() = EnvironmentFrame.Text(
    true, EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), this).encodeToByteArray(),
)

// Reference one lease by its complete wire value. Unlike the script, compare parsed Longs.
private class LeaseModel {
    var value: String? = null

    fun acquire(candidate: String): Boolean {
        fun generation(raw: String): Long? {
            val digits = raw.substringBefore(',').removePrefix("""{"generation":""")
            val number = digits.toLongOrNull() ?: return null
            return number.takeIf { it > 0 && raw.startsWith("""{"generation":$it,""") }
        }
        val next = generation(candidate) ?: return false
        val previous = value
        if (previous != null) {
            val current = generation(previous) ?: return false
            if (next <= current && previous != candidate) return false
        }
        value = candidate
        return true
    }

    fun release(owner: EnvironmentOwner): Boolean {
        if (value != Json.encodeToString(owner)) return false
        value = null
        return true
    }
}

private class SessionModel : EnvironmentFrameSession by NoopFrameSession {
    val id = EnvironmentId("env-model")
    val generation = ConnectionGeneration(2)
    val lease = LeaseModel()
    val incoming = Channel<EnvironmentFrame>(Channel.UNLIMITED)
    val sent = mutableListOf<EnvironmentControlFrame>()
    val closes = mutableListOf<Short>()
    val stdio = mutableListOf<String>()
    val releases = mutableListOf<EnvironmentOwner>()
    val persisted = mutableListOf<Instant>()
    val logged = mutableListOf<Throwable>()
    val revocations = mutableListOf<String>()
    val revokedGenerations = mutableListOf<ConnectionGeneration?>()
    var ownerReads = 0
    var tokenActive = true
    var issued = 0
    var revoke: suspend () -> Unit = {}
    var reads = 0
    var registrations = 0
    var claims = 0
    var register: () -> ConnectionGeneration? = { generation }
    var current: () -> Boolean = { true }
    var revoked: () -> Boolean = { error("unexpected independent revocation read") }
    var route: CommandRoute? = null
    var subscribe: suspend (String) -> Channel<Unit> = { error("unused") }
    var welcome: () -> Unit = {}
    var beforeClaim: suspend () -> Unit = {}
    var afterClaim: suspend () -> Unit = {}
    var beforeRelease: suspend () -> Unit = {}

    override suspend fun receive(): EnvironmentFrame? {
        reads++
        return incoming.receiveCatching().getOrNull()
    }

    override suspend fun sendControl(frame: EnvironmentControlFrame) {
        sent.add(frame)
        if (frame is EnvironmentControlFrame.BackendWelcome) welcome()
    }

    override suspend fun close(reason: EnvironmentClose) {
        closes.add(reason.code)
    }

    suspend fun handshake(hub: EnvironmentChannel, sendHello: Boolean = true) {
        if (sendHello) incoming.send(
            EnvironmentControlFrame.AgentHello("1", hub.backendInstanceId, id, "host", OsPlatform.Linux, "host", "/home").asText(),
        )
        hub.runAgentWebSocketSession(this, AuthenticatedTokenContext("tok", id), "1")
    }
}

private fun minimalChannel(
    model: SessionModel = SessionModel(),
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    clock: Clock = Clock.System,
    config: EnvironmentHubConfig = EnvironmentHubConfig(),
    commandRoute: CommandRoute? = null,
): EnvironmentChannel = EnvironmentChannel(
    stateLock = Any(),
    onStdioConnected = { _, _, _ -> model.stdio.add("connected") },
    onStdioDisconnected = { model.stdio.add("disconnected") },
    onStdioState = { _, _ -> },
    admitStdio = { _, _, _ -> true },
    store = object : EnvironmentStore {
        override val ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override fun listEnvironments(): List<PersistedEnvironmentRecord> = emptyList()
        override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = model.revoked()
        override fun registerHandshake(
            environmentId: EnvironmentId, displayName: String, osPlatform: OsPlatform, hostname: String,
            discoveredShells: List<AutoDetectedShell>, hostDefaultShell: String?,
        ): ConnectionGeneration? {
            model.registrations++
            return model.register()
        }
        override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration) = model.current()
        override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration) =
            model.persisted.add(heartbeatAt)
        override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? = null
        override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? = null
    },
    auth = object : EnvironmentAuthPort {
        override val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-model-test")
        override fun isTokenActive(tokenId: String): Boolean = model.tokenActive
        override fun findRevokedConnections(connections: Collection<ActiveConnectionAuthCheck>): Set<ActiveConnectionAuthCheck> = emptySet()
        override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
        override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
        override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String) = error("unused")
    },
    injector = object : EnvironmentEnvInjector {
        override suspend fun inject(environmentId: EnvironmentId, operation: EnvironmentOperation.SpawnTerminal, agentId: AgentId, invocationId: String?) =
            InjectedEnvironment("credential-${++model.issued}", emptyMap())
        override suspend fun revokeCredential(credentialId: String) {
            model.revocations.add(credentialId)
            model.revoke()
        }
        override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) {
            model.revokedGenerations.add(generation)
        }
    },
    onRevoked = OnEnvironmentRevoked { false to emptyList() },
    owners = object : EnvironmentOwnerDirectory {
        override val changes: String = "changes"
        override fun takeover(id: EnvironmentId): String = "takeover:${id.value}"
        override suspend fun current(id: EnvironmentId): EnvironmentOwner? {
            model.ownerReads++
            return model.lease.value?.let { Json.decodeFromString<EnvironmentOwner>(it) }
        }
        override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> = emptyMap()
        override suspend fun signal(channel: String) = Unit
        override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean {
            model.claims++
            model.beforeClaim()
            return model.lease.acquire(Json.encodeToString(owner)).also { model.afterClaim() }
        }
        override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner) = current(id) == owner
        override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean {
            model.releases.add(owner)
            model.beforeRelease()
            return model.lease.release(owner)
        }
        override suspend fun <T> withSubscription(channel: String, capacity: Int, block: suspend (ReceiveChannel<*>) -> T): T {
            val signals = model.subscribe(channel)
            return try { block(signals) } finally { signals.cancel() }
        }
    },
    commands = EnvironmentCommandStore { _, _, _ -> checkNotNull(commandRoute ?: model.route) },
    replicaId = "replica-model",
    config = config,
    clock = clock,
    timeSource = timeSource,
    openAcp = { _, _ -> },
    diagnostics = object : EnvironmentDiagnostics {
        override fun forLog(failure: Throwable): Throwable = failure.also(model.logged::add)
        override fun describe(failure: Throwable): String = failure.message.orEmpty()
    },
    streams = object : BoundedByteStreamFactory {
        override suspend fun create(id: String, owner: String, direction: String, generation: Long, creatorWrites: Boolean, ttl: Duration, metadata: String) = error("unused")
        override suspend fun claim(id: String, owner: String, direction: String) = BoundedByteStream.Claim.Gone
    },
    rateLimiter = IpAttemptLimiter { true },
    newEnrollmentToken = { "enr-model" },
)

// Independent receipt model: only outstanding keys of the exact holder can move to sealed.
// The caller's observation (including a missing receipt) need not coincide with the write.
private class RelayModel : CommandRoute {
    val session = SessionModel()
    val live = LiveAgentSession(session.id, "tok", session.generation, "/home", session)
    val outstanding = mutableSetOf<String>()
    val receipts = mutableMapOf<String, String>()
    val heads = ArrayDeque<CommandPeek.Head>()
    var beforeRead: (String) -> Unit = {}
    var beforeAdmit: suspend (String) -> Unit = {}
    var beforeFinish: suspend (String, String) -> Unit = { _, _ -> }
    private var observed: String? = null
    private val lease = Json.encodeToString(live.owner("replica-model"))
    override val stream = "commands"

    init {
        check(session.lease.acquire(lease))
        session.route = this
        session.subscribe = { Channel(1) }
    }

    fun channel(timeSource: TimeSource.WithComparableMarks, config: EnvironmentHubConfig = EnvironmentHubConfig()) =
        minimalChannel(session, timeSource, config = config).also { it.liveSessions[session.id] = live }

    fun offer(key: String, kind: String = "call", bytes: Long = 1) {
        outstanding.add(key)
        heads.addLast(CommandPeek.Head("id-$key", key, kind, bytes))
    }

    override suspend fun peek(): CommandPeek {
        beforeRead("peek")
        if (session.lease.value != lease) return CommandPeek.LostOwner
        return heads.firstOrNull() ?: CommandPeek.Empty
    }

    override suspend fun claim(key: String, entryId: String): CommandClaim {
        beforeRead("claim")
        if (session.lease.value != lease) return CommandClaim.LostOwner
        val head = heads.removeFirst()
        assertEquals(head.entryId, entryId)
        assertEquals(head.key, key)
        if (key !in outstanding) return CommandClaim.Skipped
        val payload = if (head.kind == "open") {
            Json.encodeToString(AcpOpenRequest(session.id, key, "worker", null, null, "cmd", emptyList(), ""))
        } else {
            Json.encodeToString(EnvironmentCommandRequest(ExecutionCallId(key), EnvironmentOperation.ProbeShells, null, null, null))
        }
        return CommandClaim.Claimed(payload)
    }

    override suspend fun admit(key: String): Boolean {
        beforeAdmit(key)
        return key in outstanding
    }

    override suspend fun missing(keys: Array<String>): List<String> {
        beforeRead("missing")
        return keys.filterNot { it in outstanding || it in receipts }
    }

    override suspend fun finish(key: String, reply: String) {
        beforeFinish(key, reply)
        seal(key, reply)
    }

    fun seal(key: String, reply: String) {
        if (session.lease.value == lease && outstanding.remove(key)) receipts[key] = reply
    }

    override suspend fun release(key: String) { outstanding.remove(key); receipts.remove(key) }
    override suspend fun reply(key: String) = receipts[key] ?: observed
    override suspend fun enqueue(key: String, kind: String, payload: String) = CommandEnqueueResult.Enqueued
    override suspend fun <T> withCallReply(block: suspend (String, ReceiveChannel<Unit>) -> T): T {
        val signals = session.subscribe(stream)
        return try { block("request", signals) } finally { signals.cancel() }
    }

    suspend fun observe(hub: EnvironmentChannel, status: String?): RemoteCallState {
        observed = status
        return hub.relayEnvironmentCommand(
            session.id, live.owner(hub.replicaId), ExecutionCallId("read"), EnvironmentOperation.ProbeShells,
            null, null, null,
        )
    }
}

private fun CoroutineScope.startPump(model: RelayModel, hub: EnvironmentChannel): Job =
    launch { hub.runEnvironmentCommands(model.live) }.also { model.live.sessionJob = it }

private suspend fun relayTimeout() = assertFailsWith<TimeoutCancellationException> {
    withTimeout(0L) { awaitCancellation() }
}

// An oversized frame can be admitted only when all previously held bytes are free.
private fun assertRelayBudgetFree(hub: EnvironmentChannel) {
    assertEquals(RelayByteBudget.BudgetSnapshot(activeCount = 0, usedBytes = 0L, waiterCount = 0), hub.relayByteBudget.snapshotForTest())
}

// JVM coroutine stack recovery may rethrow a copy with the original as its cause.
private fun assertOriginal(expected: Throwable, actual: Throwable?) {
    if (actual === expected) return
    assertEquals(expected::class, checkNotNull(actual)::class)
    assertSame(expected, actual.cause)
}

// Extra state prevents stack recovery from copying the shared failure in the self-suppression case.
private class DispatchFailure(val stage: String) : IllegalStateException(stage)

private suspend fun SessionModel.dispatchSpawn(
    admitRelay: (suspend () -> Boolean)? = null,
    onSent: (Job, PendingCallHandle) -> Unit = { _, _ -> error("Unexpected dispatch") },
): Result<RemoteCallState> = coroutineScope {
    val hub = minimalChannel(this@dispatchSpawn)
    val live = LiveAgentSession(id, "tok", generation, "/home", NoopFrameSession)
    hub.liveSessions[id] = live
    check(lease.acquire(Json.encodeToString(live.owner(hub.replicaId))))
    val spawn = EnvironmentOperation.SpawnTerminal(
        EnvironmentTerminalRef("1:1"), "true", "/work", ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh"),
    )
    var result: Result<RemoteCallState>? = null
    val call = launch(start = CoroutineStart.UNDISPATCHED) {
        result = runCatching {
            hub.executeDispatchCall(
                id, spawn, AgentId(1), ExecutionCallId("spawn"), null,
                exactSession = if (admitRelay == null) null else live, admitRelay = admitRelay,
            )
        }
    }
    assertEquals(1, issued)
    if (live.pendingCalls.isNotEmpty()) {
        val frame = assertIs<EnvironmentControlFrame.DispatchCall>(live.outgoing.pollControlForTest())
        onSent(call, live.pendingCalls.getValue(frame.callId))
    }
    call.join()
    checkNotNull(result)
}

// One attempt, recording historical facts separately from the two independently expiring leases.
// Reserve precedes the first submit. A lost submit receipt can replay only that second operation.
private data class SubmissionModel(
    var evidence: Boolean = false,
    var permit: Boolean = false,
    var owner: Boolean = true,
    var appends: Int = 0,
    var claimed: Boolean = false,
    var admitted: Boolean = false,
    var result: String? = null,
) : CommandRoute {
    override val stream = "model"
    override suspend fun <T> withCallReply(block: suspend (String, ReceiveChannel<Unit>) -> T): T =
        block("k", Channel<Unit>(1).apply { close() })
    private val eligible get() = evidence && owner && permit
    var replyReads = 0

    fun reserve(): Boolean {
        if (evidence) return false
        evidence = true
        permit = true
        return true
    }

    override suspend fun enqueue(key: String, kind: String, payload: String) = when {
        !evidence -> CommandEnqueueResult.Unknown
        appends > 0 -> CommandEnqueueResult.Enqueued
        !eligible -> CommandEnqueueResult.NotDispatched
        else -> CommandEnqueueResult.Enqueued.also { appends++ }
    }

    override suspend fun peek() = error("unused")
    override suspend fun claim(key: String, entryId: String): CommandClaim {
        if (!owner) return CommandClaim.LostOwner
        if (!eligible || appends == 0 || claimed) return CommandClaim.Skipped
        claimed = true
        return CommandClaim.Claimed("payload")
    }

    override suspend fun admit(key: String): Boolean {
        if (!evidence || !owner || !claimed || result != null || !(permit || admitted)) return false
        permit = false
        admitted = true
        return true
    }

    override suspend fun finish(key: String, reply: String) {
        if (owner && evidence && claimed && result == null) result = reply
    }

    override suspend fun reply(key: String): String? {
        replyReads++
        return when {
            !evidence -> null
            result != null -> result
            eligible || (owner && admitted) -> "pending"
            admitted -> null
            else -> "offline"
        }
    }

    override suspend fun missing(keys: Array<String>) =
        keys.filter { !evidence || (claimed && !admitted && result == null && !permit) }

    override suspend fun release(key: String) {
        evidence = false
        permit = false
    }
}

val environmentDispatchTest by testSuite {
    test("submit replays preserve a single append and admission excludes offline at every reachable cut") {
        val seen = mutableSetOf<SubmissionModel>()
        suspend fun visit(attempt: SubmissionModel) {
            if (!seen.add(attempt)) return
            val status = attempt.reply("k")
            val missing = attempt.missing(arrayOf("k"))
            if (!attempt.evidence) {
                assertNull(status)
                assertEquals(listOf("k"), missing)
            } else if (attempt.result != null || attempt.admitted) {
                assertEquals(attempt.result ?: "pending".takeIf { attempt.owner }, status, attempt.toString())
                assertTrue(missing.isEmpty())
            } else if (!attempt.permit || !attempt.owner) {
                assertEquals("offline", status)
                assertEquals(attempt.claimed && !attempt.permit, missing.isNotEmpty())
            } else {
                assertEquals("pending", status)
                assertTrue(missing.isEmpty())
            }

            val next = attempt.copy()
            val submission = next.enqueue("k", "call", "payload")
            assertTrue(next.appends <= 1, attempt.toString())
            when {
                !attempt.evidence -> assertEquals(CommandEnqueueResult.Unknown, submission)
                attempt.appends > 0 -> assertEquals(CommandEnqueueResult.Enqueued, submission)
                status == "offline" -> assertEquals(CommandEnqueueResult.NotDispatched, submission)
                else -> assertEquals(1, next.appends)
            }
            visit(next)
            val claim = attempt.copy()
            val payload = claim.claim("k", "1")
            when {
                !attempt.owner -> assertEquals(CommandClaim.LostOwner, payload)
                status != "pending" || attempt.claimed || attempt.appends == 0 -> assertEquals(CommandClaim.Skipped, payload)
                else -> assertEquals(CommandClaim.Claimed("payload"), payload)
            }
            visit(claim)
            val admission = attempt.copy()
            val accepted = admission.admit("k")
            if (attempt.admitted && status == "pending") assertTrue(accepted)
            if (status != "pending" || !attempt.claimed) assertFalse(accepted)
            if (accepted) assertFalse(admission.permit)
            visit(admission)
            visit(attempt.copy().apply { finish("k", "{}") })
            visit(attempt.copy().apply { release("k") })
            visit(attempt.copy(owner = false))
            visit(attempt.copy(permit = false))
            visit(attempt.copy(evidence = false))
        }
        val initial = SubmissionModel()
        assertTrue(initial.reserve())
        assertFalse(initial.reserve())
        visit(initial)
        assertTrue(seen.any { it.admitted && it.result != null })
    }

    test("only proven rejection excludes side effects; only acknowledged submissions allow open") {
        val id = EnvironmentId("env-model")
        val owner = EnvironmentOwner(ConnectionGeneration(1), "other", "/home")
        val open = AcpOpenRequest(id, "bridge", "worker", null, null, "cmd", emptyList(), "")
        val completed = SubmissionModel(
            evidence = true, appends = 1, claimed = true, admitted = true,
            result = """{"outcome":{"type":"cancelled","reason":"done"}}""",
        )
        val rejected = SubmissionModel(owner = false).apply { reserve() }
        val lost = completed.copy(evidence = false)
        for (attempt in listOf(completed, rejected, lost)) {
            val route = attempt.copy()
            val hub = minimalChannel(commandRoute = route)
            val state = hub.relayEnvironmentCommand(
                id, owner, ExecutionCallId("k"), EnvironmentOperation.ProbeShells, null, null, null,
            )
            assertEquals(if (attempt == completed) 1 else 0, route.replyReads)
            assertFalse(route.evidence || route.permit)
            assertEquals(attempt == rejected, !state.sideEffectsPossible)
            when (attempt) {
                completed -> assertEquals(RemoteCallState.CancelledByBackend("done"), state)
                rejected -> assertIs<RemoteCallState.FailedNotDispatched>(state)
                lost -> assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state)
            }
            val acp = minimalChannel(commandRoute = attempt.copy())
            if (attempt == completed) acp.forwardAcpOpen(owner, open)
            else assertFailsWith<IllegalStateException> { acp.forwardAcpOpen(owner, open) }
        }
    }

    test("receipt seals once; release and takeover fence late writes but preserve earlier evidence") {
        val model = RelayModel()
        model.outstanding.addAll(listOf("first", "cancelled", "late"))
        model.finish("first", "{}")
        model.finish("first", "duplicate")
        model.release("cancelled")
        model.finish("cancelled", "late")
        assertTrue(model.session.lease.acquire(Json.encodeToString(model.live.owner("next").copy(generation = model.live.generation.next()))))
        model.finish("late", "late")
        assertEquals("{}", model.reply("first"))
        assertNull(model.reply("cancelled"))
        assertNull(model.reply("late"))
    }

    test("detach partitions admitting, queued and sent keys before release; only sent calls have uncertain effects") {
        for (reason in listOf(DisconnectReason.EnvironmentRevoked, DisconnectReason.HeartbeatTimeout, DisconnectReason.GenerationSuperseded)) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            val live = model.live
            var reads = 0
            model.session.revoked = { reads++; false }
            val keys = setOf("sent", "queued", "admitting")
            model.outstanding.addAll(keys)
            val relay = launch {
                for (key in keys) launch {
                    hub.executeDispatchCall(
                        live.environmentId, EnvironmentOperation.ProbeShells, null, ExecutionCallId(key), null, live,
                        relayKey = key, admitRelay = { if (key == "admitting") awaitCancellation() else true },
                    )
                }
            }
            live.sessionJob = relay
            runCurrent()
            assertEquals(setOf("admitting"), live.admittingRelayKeys)
            val sent = assertIs<EnvironmentControlFrame.DispatchCall>(live.outgoing.pollControlForTest())
            assertEquals(ExecutionCallId("sent"), sent.callId)
            live.pendingCalls.getValue(sent.callId).deferred.invokeOnCompletion { assertTrue(relay.isCancelled) }
            val superseded = reason == DisconnectReason.GenerationSuperseded
            model.beforeFinish = { _, _ -> assertTrue(relay.isCancelled && !superseded) }
            model.session.beforeRelease = { assertEquals(if (superseded) emptySet() else keys, model.receipts.keys) }
            hub.detachSession(live, reason, "disconnect")
            relay.join()
            assertTrue(live.pendingCalls.isEmpty() && live.admittingRelayKeys.isEmpty())
            assertNull(model.session.lease.value)
            if (!superseded) for (key in keys) {
                val state = model.observe(hub, model.receipts.getValue(key))
                assertEquals(key == "sent", state.sideEffectsPossible)
                if (key == "sent") {
                    assertEquals(reason, assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state).reason)
                    if (reason == DisconnectReason.EnvironmentRevoked) {
                        assertEquals(DirectoryQueryFailure.EnvironmentRevoked, RemoteExecutionResult.Failure(state, live.environmentId, "").directoryFailure())
                    }
                } else assertEquals(NotDispatchedReason.EnvironmentOffline, assertIs<RemoteCallState.FailedNotDispatched>(state).reason)
            }
            assertEquals(0, reads)
        }
    }

    test("disconnect writes share one deadline; one failed or suspended write cannot prevent cleanup") {
        runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            model.outstanding.addAll(listOf("error", "slow", "other"))
            model.live.admittingRelayKeys.addAll(model.outstanding)
            model.beforeFinish = { key, _ ->
                when (key) {
                    "error" -> error("write")
                    "slow" -> awaitCancellation()
                }
            }
            hub.detachSession(model.live, DisconnectReason.SocketClosed)
            assertEquals(setOf("other"), model.receipts.keys)
            assertEquals("write", model.session.logged.single().message)
            assertEquals(1_000L, testScheduler.currentTime)
            assertNull(model.session.lease.value)
            assertEquals(listOf<Short>(1001), model.session.closes)
        }
    }

    test("only a missing receipt needs revocation evidence; failure to classify never proves no side effects") {
        for (evidence in listOf("offline", "revoked", "active", "failure", "timeout")) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            val timeout = relayTimeout()
            var reads = 0
            model.session.revoked = {
                reads++
                when (evidence) {
                    "failure" -> error("query")
                    "timeout" -> throw timeout
                    else -> evidence == "revoked"
                }
            }
            val offline = evidence == "offline"
            val state = model.observe(hub, if (offline) "offline" else null)
            assertEquals(if (offline) 0 else 1, reads)
            assertEquals(!offline, state.sideEffectsPossible)
            if (offline) assertIs<RemoteCallState.FailedNotDispatched>(state)
            else assertEquals(
                if (evidence == "revoked") DisconnectReason.EnvironmentRevoked else DisconnectReason.SocketClosed,
                assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state).reason,
            )
        }
    }

    test("a relay read fault backs off independently, retains no unclaimed bytes and recovers periodic cancellation") {
        for (site in listOf("stream", "monitor", "peek", "claim", "missing")) for (timeout in listOf(false, true)) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            val failure = if (timeout) relayTimeout() else IllegalStateException(site)
            val attempts = mutableListOf<Long>()
            val subscriptions = mutableSetOf<String>()
            fun read(operation: String) {
                if (operation == site) {
                    attempts.add(testScheduler.currentTime)
                    if (attempts.size == 1) throw failure
                }
            }
            model.session.subscribe = { channel ->
                read(if (channel == model.stream) "stream" else "monitor")
                subscriptions.add(channel)
                Channel<Unit>(1).also { if (channel == model.stream) it.trySend(Unit) }
            }
            model.beforeRead = ::read
            model.offer("work")
            val pump = startPump(model, hub)
            runCurrent()
            assertEquals(listOf(0L), attempts)
            assertEquals(1, model.session.logged.size)
            if (site == "monitor" || site == "missing") {
                assertEquals(1, model.live.pendingCalls.size)
            } else {
                assertTrue(model.live.pendingCalls.isEmpty())
                assertTrue("${model.stream}:cancel" in subscriptions)
                assertRelayBudgetFree(hub)
            }
            advanceTimeBy(200)
            runCurrent()
            assertEquals(200L, attempts[1])
            assertEquals(2, subscriptions.size)
            assertEquals(1, model.live.pendingCalls.size)
            model.release("work") // No wakeup: the monitor has to sweep.
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(model.live.pendingCalls.isEmpty() && model.receipts.isEmpty())
            assertTrue(pump.isActive && !model.live.closed)
            assertEquals(0, model.session.ownerReads)
            pump.cancelAndJoin()
            assertRelayBudgetFree(hub)
        }
    }

    test("closed subscriptions rebuild; cancellation still polls during failed resubscription and idle heads are reread") {
        runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            var stream = 0
            var monitor = 0
            model.session.subscribe = { channel ->
                val attempt = if (channel == model.stream) ++stream else ++monitor
                if (channel != model.stream && attempt == 2) error("subscription unavailable")
                Channel<Unit>(1).also { if (attempt == 1) it.close() }
            }
            model.offer("first")
            val pump = startPump(model, hub)
            runCurrent()
            assertEquals(1, model.live.pendingCalls.size)
            model.release("first")
            advanceTimeBy(200)
            runCurrent()
            assertEquals(2, monitor)
            assertTrue(model.live.pendingCalls.isEmpty())
            // The inline pump leaves the closed stream subscription at t=200ms after cancellation, then backs off 200ms.
            advanceTimeBy(200)
            runCurrent()
            assertEquals(2, stream)
            model.offer("next")
            advanceTimeBy(hub.config.heartbeatIntervalMillis)
            runCurrent()
            assertEquals(3, monitor)
            assertEquals(setOf(ExecutionCallId("next")), model.live.pendingCalls.keys)
            assertEquals(0, model.session.ownerReads)
            pump.cancelAndJoin()
        }
    }

    test("lost owner releases before authority reads; revocation precedes supersession and lease loss") {
        val cases = mapOf(
            "environment" to DisconnectReason.EnvironmentRevoked, "token" to DisconnectReason.EnvironmentRevoked,
            "generation" to DisconnectReason.GenerationSuperseded, "lease" to DisconnectReason.SocketClosed,
            "failure" to DisconnectReason.SocketClosed, "timeout" to DisconnectReason.SocketClosed,
        )
        for (stage in listOf("peek", "claim")) for ((evidence, expected) in cases) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            val timeout = relayTimeout()
            model.offer("item")
            model.beforeRead = { if (it == stage) model.session.lease.value = null }
            model.session.tokenActive = evidence != "token"
            model.session.current = { evidence == "lease" }
            var reads = 0
            model.session.revoked = {
                reads++
                assertRelayBudgetFree(hub)
                when (evidence) {
                    "failure" -> error("authority unavailable")
                    "timeout" -> throw timeout
                    else -> evidence == "environment"
                }
            }
            val pump = startPump(model, hub)
            runCurrent()
            assertTrue(pump.isCompleted && model.live.closed)
            assertEquals(expected, model.live.disconnect?.reason)
            assertEquals(1, reads)
            assertEquals(0, model.session.ownerReads)
            assertEquals(1, model.session.releases.size)
            assertEquals(listOf<Short>(1001), model.session.closes)
            assertEquals(
                model.live.generation.takeUnless { expected == DisconnectReason.EnvironmentRevoked },
                model.session.revokedGenerations.single(),
            )
            if (evidence == "failure") assertTrue("authority unavailable" in model.live.disconnect?.details.orEmpty())
            assertEquals(0L, testScheduler.currentTime)
        }
    }

    test("a frozen success retries until cancellation or deadline; only a failed final seal retires the lease") {
        for (end in listOf("retry", "cancel", "lostAck", "fallback", "stalled", "unwritable")) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource, EnvironmentHubConfig(400, 800))
            val signals = Channel<Unit>(1)
            model.session.subscribe = { if (it.endsWith(":cancel")) signals else Channel(1) }
            val attempts = mutableListOf<Pair<Long, String>>()
            model.beforeFinish = { key, json ->
                val now = testScheduler.currentTime
                attempts.add(now to json)
                when {
                    end == "stalled" && now == 0L -> awaitCancellation()
                    end == "unwritable" -> error("write unavailable")
                    end == "retry" && now > 0 -> Unit
                    now < 800 -> {
                        if (end == "lostAck") model.seal(key, json)
                        error("no acknowledgement")
                    }
                }
            }
            model.offer("work")
            val pump = startPump(model, hub)
            runCurrent()
            val sent = assertIs<EnvironmentControlFrame.DispatchCall>(model.live.outgoing.pollControlForTest())
            val result = EnvironmentOperationResult.FileDeleted(true)
            val frame = EnvironmentControlFrame.CallResult(sent.callId, sent.generation, EnvironmentCallOutcome.Succeeded(result))
            assertIs<CallResultResolution.Accepted>(handleIncomingCallResult(hub, model.live, frame))
            runCurrent()
            if (end == "cancel") {
                model.release("work")
                signals.send(Unit)
            }
            advanceTimeBy(800)
            runCurrent()
            val times = when (end) {
                "retry" -> listOf(0L, 200L)
                "cancel" -> listOf(0L)
                "stalled" -> listOf(0L, 800L)
                else -> listOf(0L, 200L, 600L, 800L)
            }
            assertEquals(times, attempts.map { it.first }, end)
            val success = attempts.first().second
            assertTrue(attempts.all { (at, json) -> (at < 800) == (json == success) })
            assertEquals(RemoteCallState.Succeeded(result), model.observe(hub, success))
            when (end) {
                "retry", "lostAck" -> assertEquals(success, model.receipts["work"])
                "cancel", "unwritable" -> assertTrue(model.receipts.isEmpty())
                else -> assertEquals(
                    DisconnectReason.SocketClosed,
                    assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(model.observe(hub, model.receipts.getValue("work"))).reason,
                )
            }
            assertNull(model.live.outgoing.pollControlForTest())
            assertEquals(end == "unwritable", model.live.closed)
            assertEquals(end == "unwritable", model.session.lease.value == null)
            if (end == "unwritable") assertTrue("write unavailable" in model.live.disconnect?.details.orEmpty())
            pump.cancelAndJoin()
            assertRelayBudgetFree(hub)
        }
    }

    test("open and call failures are local; pump exit joins every suspended admission and returns all capacity") {
        for (kind in listOf("open", "call")) runTest {
            val model = RelayModel()
            val hub = model.channel(testScheduler.timeSource)
            val running = mutableSetOf<String>()
            model.beforeAdmit = { key ->
                if (key.startsWith("failed")) error("admission failed: $key")
                running.add(key)
                try { awaitCancellation() } finally { running.remove(key) }
            }
            model.offer("failed-$kind", kind)
            model.offer(kind, kind)
            val pump = startPump(model, hub)
            runCurrent()
            assertEquals(setOf(kind), running)
            if (kind == "call") {
                assertEquals(setOf("failed-call"), model.receipts.keys)
                val state = model.observe(hub, model.receipts.getValue("failed-call"))
                assertTrue("admission failed: failed-call" in assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state).message)
            } else {
                assertTrue(model.receipts.isEmpty())
            }
            assertTrue(pump.isActive && !model.live.closed)
            pump.cancelAndJoin()
            assertTrue(running.isEmpty() && model.live.admittingRelayKeys.isEmpty())
            assertRelayBudgetFree(hub)
        }
    }

    test("RelayByteBudget enforces First-Fit admission, FIFO release grants, oversized exclusivity, and leak-free cancellation") {
        runTest {
            val mib = 1024L * 1024L
            val maxBytes = DefaultControlOutgoingMaxBytes
            val budget = RelayByteBudget(maxBytes)

            // 10 MiB active + 8 MiB waiting -> 1 KiB bypasses via First-Fit (no HOL blocking).
            val hold10 = CompletableDeferred<Unit>()
            val smallEntered = CompletableDeferred<Unit>()
            val largeEntered = CompletableDeferred<Unit>()
            val largeRelease = CompletableDeferred<Unit>()
            val largeSecondEntered = CompletableDeferred<Unit>()
            val job10 = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(10L * mib) { hold10.await() }
            }
            val job8 = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(8L * mib) {
                    largeEntered.complete(Unit)
                    largeRelease.await()
                }
            }
            val jobSmall = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(1024L) { smallEntered.complete(Unit) }
            }
            assertTrue(smallEntered.isCompleted)
            assertFalse(largeEntered.isCompleted)
            assertEquals(RelayByteBudget.BudgetSnapshot(activeCount = 1, usedBytes = 10L * mib, waiterCount = 1), budget.snapshotForTest())
            jobSmall.join()

            // Waiter 1 (8 MiB) blocks waiter 2 (10 MiB); release atomically grants waiter 1 in FIFO order.
            val job10Second = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(10L * mib) { largeSecondEntered.complete(Unit) }
            }
            hold10.complete(Unit)
            runCurrent()
            assertTrue(largeEntered.isCompleted)
            assertFalse(largeSecondEntered.isCompleted)
            assertEquals(RelayByteBudget.BudgetSnapshot(activeCount = 1, usedBytes = 8L * mib, waiterCount = 1), budget.snapshotForTest())
            largeRelease.complete(Unit)
            runCurrent()
            assertTrue(largeSecondEntered.isCompleted)
            job10.join()
            job8.join()
            job10Second.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            // Oversized frame waits for idle, runs exclusively (blocking even 0 B), and handles Long.MAX_VALUE without overflow.
            val smallHold = CompletableDeferred<Unit>()
            val oversizedEntered = CompletableDeferred<Unit>()
            val oversizedHold = CompletableDeferred<Unit>()
            val zeroEntered = CompletableDeferred<Unit>()
            val smallHolder = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(1L) { smallHold.await() }
            }
            val oversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes + 1L) {
                    oversizedEntered.complete(Unit)
                    oversizedHold.await()
                }
            }
            val zeroAfterOversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { zeroEntered.complete(Unit) }
            }
            // Note: First-Fit admits 0 B while 1 B is active (sum <= maxBytes); oversized still waits.
            assertTrue(zeroEntered.isCompleted)
            assertFalse(oversizedEntered.isCompleted)
            zeroAfterOversized.join()

            smallHold.complete(Unit)
            runCurrent()
            assertTrue(oversizedEntered.isCompleted)
            val zeroDuringOversizedEntered = CompletableDeferred<Unit>()
            val zeroDuringOversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { zeroDuringOversizedEntered.complete(Unit) }
            }
            assertFalse(zeroDuringOversizedEntered.isCompleted)
            oversizedHold.complete(Unit)
            runCurrent()
            assertTrue(zeroDuringOversizedEntered.isCompleted)
            smallHolder.join()
            oversized.join()
            zeroDuringOversized.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            val maxHold = CompletableDeferred<Unit>()
            val maxBlockedZero = CompletableDeferred<Unit>()
            val maxJob = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(Long.MAX_VALUE) { maxHold.await() }
            }
            val afterMax = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { maxBlockedZero.complete(Unit) }
            }
            assertFalse(maxBlockedZero.isCompleted)
            maxHold.complete(Unit)
            runCurrent()
            assertTrue(maxBlockedZero.isCompleted)
            maxJob.join()
            afterMax.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            // Cancellation via deferred, coroutine cancel, block exception, and grant-vs-cancel interleaving never leak.
            val fillHold = CompletableDeferred<Unit>()
            val filler = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes) { fillHold.await() }
            }
            val cancelSignal = CompletableDeferred<Unit>()
            var deferredCancelledResult: String? = "unset"
            val waiterDeferred = launch(start = CoroutineStart.UNDISPATCHED) {
                deferredCancelledResult = budget.withBytes(4L * mib, cancelled = cancelSignal) { "ran" }
            }
            val waiterCoro = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(4L * mib) { error("should not run") }
            }
            cancelSignal.complete(Unit)
            waiterCoro.cancel()
            runCurrent()
            assertNull(deferredCancelledResult)
            assertTrue(waiterCoro.isCancelled)
            assertEquals(RelayByteBudget.BudgetSnapshot(1, maxBytes, 0), budget.snapshotForTest())

            // Grant happens in the same release turn before the waiter resumes and observes cancellation.
            val raceSignal = CompletableDeferred<Unit>()
            var raceResult: String? = "unset"
            val raceWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
                raceResult = budget.withBytes(4L * mib, cancelled = raceSignal) { "ran" }
            }
            val behindRaceEntered = CompletableDeferred<Unit>()
            val behindRace = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes) { behindRaceEntered.complete(Unit) }
            }
            fillHold.complete(Unit) // Atomically grants raceWaiter before it resumes.
            raceSignal.complete(Unit) // Completes cancellation before raceWaiter resumes.
            runCurrent()
            assertNull(raceResult)
            assertTrue(behindRaceEntered.isCompleted)
            filler.join()
            waiterDeferred.join()
            waiterCoro.join()
            raceWaiter.join()
            behindRace.join()

            // Block failure and negative byte request return capacity cleanly.
            assertFailsWith<IllegalStateException> {
                budget.withBytes(-10L) { error("boom") }
            }
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())
        }
    }

    test("AgentSessionOutgoing completes control frame settled on handoff completion, removal, and close without early release") {
        runTest {
            val gen = ConnectionGeneration(12L)
            val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 2048L)
            val callPop = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-pop"), gen, operation = EnvironmentOperation.StatFile("/a"))
            val callRemove = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-rem"), gen, operation = EnvironmentOperation.StatFile("/b"))
            val callClose = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-close"), gen, operation = EnvironmentOperation.StatFile("/c"))
            val callNeedSpace = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-space"), gen, operation = EnvironmentOperation.ApplyPatch("/w", "p".repeat(600)))
            val settledPop = CompletableDeferred<Unit>()
            val settledRemove = CompletableDeferred<Unit>()
            val settledClose = CompletableDeferred<Unit>()
            val settledNeedSpace = CompletableDeferred<Unit>()

            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callPop, settled = settledPop))
            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callRemove, settled = settledRemove))
            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callClose, settled = settledClose))
            assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(callNeedSpace, settled = settledNeedSpace))
            assertFalse(settledNeedSpace.isCompleted)

            // Dequeue transfers settled without completing it prematurely.
            val popped = assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull())
            assertEquals(callPop, popped.frame)
            assertSame(settledPop, popped.settled)
            assertFalse(settledPop.isCompleted)

            // removeUnsentDispatch settles only the removed item.
            assertTrue(outgoing.removeUnsentDispatch(callRemove.callId))
            assertTrue(settledRemove.isCompleted)
            assertFalse(settledPop.isCompleted)
            assertFalse(settledClose.isCompleted)

            // closeAndCollectUnsentCallIds settles queued items, leaving already-popped item to its writer.
            assertEquals(setOf(callClose.callId), outgoing.closeAndCollectUnsentCallIds())
            assertTrue(settledClose.isCompleted)
            assertFalse(settledPop.isCompleted)

            // Closed enqueue does not settle caller's deferred.
            val settledClosed = CompletableDeferred<Unit>()
            assertEquals(ControlEnqueueResult.Closed, outgoing.tryEnqueueControl(callClose, settled = settledClosed))
            assertFalse(settledClosed.isCompleted)

            // Writer completion finally settles the popped item.
            popped.settled?.complete(Unit)
            assertTrue(settledPop.isCompleted)
        }
    }

    test("non-retained outcomes survive revoke failure or timeout, but not a fatal error") {
        val outcomes = listOf(null, RemoteCallState.FailedToolError("failed"), RemoteCallState.CancelledByBackend("cancelled"))
        for (outcome in outcomes) for (failure in listOf(IllegalStateException("revoke"), null, AssertionError("fatal"))) runTest {
            val model = SessionModel()
            model.revoke = { throw (failure ?: awaitCancellation()) }
            val result = model.dispatchSpawn(admitRelay = { outcome != null }) { _, handle ->
                handle.deferred.complete(checkNotNull(outcome))
            }
            assertEquals(listOf("credential-1"), model.revocations)
            if (failure is Error) {
                assertOriginal(failure, result.exceptionOrNull())
            } else {
                if (outcome == null) assertFalse(assertIs<RemoteCallState.FailedNotDispatched>(result.getOrThrow()).sideEffectsPossible)
                else assertEquals(outcome, result.getOrThrow())
                if (failure != null) assertOriginal(failure, model.logged.single())
                else {
                    assertIs<TimeoutCancellationException>(model.logged.single())
                    assertEquals(EnvironmentHubConfig().deadTimeoutMillis, testScheduler.currentTime)
                }
            }
        }
    }

    test("local and relay caller cancellation keep the original cancellation and log the suppressed revoke failure") {
        for (relay in listOf(false, true)) for (failure in listOf(IllegalStateException("revoke"), null)) runTest {
            val model = SessionModel()
            val cancel = if (relay) RelayCallerCancelled() else CancellationException("caller")
            model.revoke = { throw (failure ?: awaitCancellation()) }
            val result = model.dispatchSpawn(admitRelay = if (relay) ({ true }) else null) { call, _ -> call.cancel(cancel) }
            val thrown = assertIs<CancellationException>(result.exceptionOrNull())
            assertOriginal(cancel, thrown)
            assertEquals(listOf("credential-1"), model.revocations)
            val cleanup = thrown.suppressed.single()
            assertSame(cleanup, model.logged.single())
            if (failure != null) assertOriginal(failure, cleanup) else assertIs<TimeoutCancellationException>(cleanup)
        }
    }

    test("post-issue admission failure remains primary without duplicate logging or self-suppression") {
        for (same in listOf(false, true)) runTest {
            val model = SessionModel()
            val primary = DispatchFailure("admission")
            val cleanup = if (same) primary else DispatchFailure("revoke")
            model.revoke = { throw cleanup }
            val result = model.dispatchSpawn(admitRelay = { throw primary })
            assertSame(primary, result.exceptionOrNull())
            assertEquals(listOf("credential-1"), model.revocations)
            if (same) assertTrue(primary.suppressed.isEmpty()) else assertSame(cleanup, primary.suppressed.single())
            assertTrue(model.logged.isEmpty())
        }
    }

    test("success, unknown outcome and non-caller relay cancellation after send retain the credential") {
        val outcomes = listOf(
            RemoteCallState.Succeeded(EnvironmentOperationResult.SpawnTerminalStarted),
            RemoteCallState.FailedDisconnectedUnknownOutcome(ConnectionGeneration(2), DisconnectReason.SocketClosed, "lost"),
            null,
        )
        for (outcome in outcomes) runTest {
            val model = SessionModel()
            val stopped = CancellationException("relay stopped")
            val result = model.dispatchSpawn(admitRelay = { true }) { call, handle ->
                if (outcome == null) call.cancel(stopped) else handle.deferred.complete(outcome)
            }
            if (outcome == null) assertOriginal(stopped, result.exceptionOrNull()) else assertEquals(outcome, result.getOrThrow())
            assertTrue(model.revocations.isEmpty())
        }
    }

    test("heartbeat deadlines use elapsed time; incoming activity moves death but never the independent send cadence") {
        // (timeout, incoming ping, watchdog startup lag) -> (send instants, death instant).
        val cases = listOf(
            Triple(40_000L, 0L, 0L) to listOf(15_000L, 30_000L),
            Triple(16_000L, 0L, 0L) to listOf(15_000L),
            Triple(40_000L, 5_000L, 0L) to listOf(15_000L, 30_000L),
            Triple(40_000L, 8_000L, 0L) to listOf(15_000L, 30_000L, 45_000L),
            Triple(40_000L, 0L, 31_000L) to listOf(31_000L),
            Triple(40_000L, 0L, 40_000L) to emptyList(),
        )
        for ((input, expected) in cases) runTest {
            val (timeout, pingAt, lag) = input
            val model = SessionModel()
            val stamps = mutableListOf<Long>()
            val wall = object : Clock {
                override fun now(): Instant {
                    val t = testScheduler.currentTime
                    stamps.add(t)
                    return Instant.fromEpochMilliseconds(if (t < 30_000) 180_000 else 60_000)
                }
            }
            val hub = minimalChannel(model, testScheduler.timeSource, wall, EnvironmentHubConfig(deadTimeoutMillis = timeout))
            val start = hub.timeSource.markNow()
            val live = LiveAgentSession(model.id, "tok", model.generation, "/home", model, lastActivityMark = start)
            hub.liveSessions[model.id] = live
            val observed = mutableListOf<Pair<Long, Long>>()
            launch {
                while (true) {
                    val item = live.outgoing.nextItemOrNull() ?: break
                    val beat = assertIs<EnvironmentControlFrame.Heartbeat>(assertIs<OutboundWsItem.Control>(item).frame)
                    observed.add(testScheduler.currentTime to beat.timestampEpochMillis)
                }
            }
            advanceTimeBy(lag)
            launch { sessionHeartbeatWatchdog(hub, live, start) }
            if (pingAt > 0) {
                advanceTimeBy(pingAt)
                model.incoming.send(EnvironmentFrame.Ping)
                model.incoming.close()
                processIncomingAgentFrames(hub, model, live)
            }
            val death = timeout + pingAt
            advanceTimeBy(death - testScheduler.currentTime)
            assertFalse(live.closed)
            runCurrent()
            assertEquals(DisconnectReason.HeartbeatTimeout, live.disconnect?.reason)
            assertEquals(expected, stamps, input.toString())
            assertEquals(expected.map { it to if (it < 30_000) 180_000L else 60_000L }, observed)
        }
    }

    test("wall jumps do not trigger death or alter the 30s persistence window; stored Instants remain wall timestamps") {
        runTest {
            val model = SessionModel()
            var epoch = 120_000L
            val wall = object : Clock { override fun now() = Instant.fromEpochMilliseconds(epoch) }
            val hub = minimalChannel(model, testScheduler.timeSource, wall)
            val live = LiveAgentSession(model.id, "tok", model.generation, "/home", model, lastActivityMark = hub.timeSource.markNow())
            hub.liveSessions[model.id] = live
            launch { processIncomingAgentFrames(hub, model, live) }
            launch { sessionHeartbeatWatchdog(hub, live) }
            runCurrent()
            suspend fun beat(delta: Long, wallDelta: Long) {
                epoch += wallDelta
                advanceTimeBy(delta)
                model.incoming.send(EnvironmentControlFrame.Heartbeat(live.generation, 1L).asText())
                runCurrent()
            }
            beat(29_999, 60_000)
            assertTrue(model.persisted.isEmpty())
            beat(1, -60_000)
            beat(30_000, -60_000)
            assertEquals(listOf(120_000L, 60_000L).map(Instant::fromEpochMilliseconds), model.persisted)
            model.incoming.close()
            advanceTimeBy(40_000)
            assertFalse(live.closed)
            runCurrent()
            assertEquals(DisconnectReason.HeartbeatTimeout, live.disconnect?.reason)
        }
    }

    test("drain cancels Hello, fences registration and Welcome, never retires a predecessor after the gate closes") {
        for (point in listOf("entry", "receive", "registered", "welcome")) runTest {
            val model = SessionModel()
            val hub = minimalChannel(model, testScheduler.timeSource)
            val old = LiveAgentSession(model.id, "old", ConnectionGeneration(1), "/old", NoopFrameSession)
            if (point != "welcome") hub.liveSessions[model.id] = old
            when (point) {
                "entry" -> hub.closeAdmission()
                "registered" -> model.register = { hub.closeAdmission(); model.generation }
                "welcome" -> model.welcome = hub::closeAdmission
            }
            val task = launch(start = CoroutineStart.UNDISPATCHED) { model.handshake(hub, sendHello = point != "receive") }
            if (point == "receive") {
                assertFalse(task.isCompleted)
                hub.closeAdmission()
            }
            task.join()
            assertFalse(task.isCancelled)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(if (point == "entry") 0 else 1, model.reads)
            assertEquals(if (point == "registered" || point == "welcome") 1 else 0, model.registrations)
            assertEquals(0, model.claims)
            assertEquals(listOf<Short>(1001), model.closes)
            assertEquals(if (point == "welcome") 1 else 0, model.sent.size)
            assertTrue(model.sent.all { it is EnvironmentControlFrame.BackendWelcome })
            assertTrue(model.stdio.isEmpty() && model.releases.isEmpty())
            if (point != "welcome") assertEquals(old, hub.liveSession(model.id))
            hub.closeAll()
            assertFalse(hub.isAcceptingConnections)
        }
    }

    test("successful publication leaves admission atomically; repeated drain retains Live until closeAll") {
        runTest {
            val model = SessionModel()
            val hub = minimalChannel(model)
            val ticket = checkNotNull(hub.beginHandshakeAdmission(coroutineContext[kotlinx.coroutines.Job]))
            val live = LiveAgentSession(model.id, "tok", model.generation, "/home", model, phase = SessionPhase.Staging)
            assertTrue(hub.stageSession(live))
            assertTrue(hub.tryPublishAdmittedSession(ticket, live))
            repeat(2) { hub.closeAdmission() }
            assertTrue(ticket.handshakeJob.isActive)
            hub.finishHandshakeAdmission(ticket)
            assertEquals("/home", hub.liveSession(model.id)?.kodexHome)
            assertEquals(SessionPhase.Live, live.phase)
            assertEquals(listOf("connected"), model.stdio)
            repeat(2) { hub.closeAll() }
            assertNull(hub.beginHandshakeAdmission(null))
            assertFalse(hub.tryPublishAdmittedSession(ticket, live))
            assertEquals(SessionPhase.Closed, live.phase)
            assertEquals(listOf("connected", "disconnected"), model.stdio)
            assertEquals(listOf<Short>(1001), model.closes)
        }
    }

    test("owner encoding, high generation wins in both orders, exact replay, and invalid candidate or incumbent") {
        val special = "\"generation\":999"
        fun encode(n: Long, replica: String) = Json.encodeToString(EnvironmentOwner(ConnectionGeneration(n), replica, special))
        for (n in listOf(1L, 9L, 1L shl 53, Long.MAX_VALUE - 1)) {
            val low = encode(n, "a")
            val high = encode(n + 1, special)
            assertTrue(low.startsWith("""{"generation":$n,"""))
            assertTrue(high.startsWith("""{"generation":${n + 1},"""))
            assertEquals(EnvironmentOwner(ConnectionGeneration(n + 1), special, special), Json.decodeFromString<EnvironmentOwner>(high))
            for (ordered in listOf(true, false)) {
                val lease = LeaseModel()
                if (ordered) assertTrue(lease.acquire(low))
                assertTrue(lease.acquire(high))
                assertTrue(lease.acquire(high))
                assertFalse(lease.acquire(encode(n + 1, "other")))
                assertFalse(lease.acquire(low))
                assertFalse(lease.release(Json.decodeFromString<EnvironmentOwner>(low)))
                assertEquals(high, lease.value)
            }
        }
        for (bad in listOf("0", "-1", "01", "1e2", "1.0", "\"1\"", "9223372036854775808", "10000000000000000000")) {
            val lease = LeaseModel()
            val invalid = """{"generation":$bad,"replicaId":"a","kodexHome":"/"}"""
            assertFalse(lease.acquire(invalid))
            assertNull(lease.value)
            lease.value = invalid
            assertFalse(lease.acquire(invalid))
            assertFalse(lease.acquire(encode(Long.MAX_VALUE, "b")))
            assertEquals(invalid, lease.value)
        }
    }

    test("revocation rejects before Welcome; losing a claim closes without disturbing the higher generation") {
        for (revoked in listOf(true, false)) runTest {
            val model = SessionModel()
            val hub = minimalChannel(model)
            val successor = EnvironmentOwner(model.generation.next(), "other", "/next")
            if (revoked) model.register = { null } else hub.owners.claim(model.id, successor)
            model.handshake(hub)
            if (revoked) {
                assertEquals(HandshakeErrorCode.ENVIRONMENT_REVOKED, assertIs<EnvironmentControlFrame.HandshakeRejected>(model.sent.single()).code)
                assertEquals(0, model.claims)
                assertEquals(listOf<Short>(1008), model.closes)
            } else {
                assertIs<EnvironmentControlFrame.BackendWelcome>(model.sent.single())
                assertEquals(successor, hub.owners.current(model.id))
                assertEquals(model.generation, model.releases.single().generation)
                assertEquals(listOf<Short>(1001), model.closes)
            }
            assertTrue(model.stdio.isEmpty())
            assertNull(hub.liveSession(model.id))
        }
    }

    test("claim visibility permits only same-generation local enqueue; every failed staging exit settles unsent calls") {
        for (exit in listOf("superseded", "failure", "cancel", "drain", "publish")) runTest {
            val model = SessionModel()
            val hub = minimalChannel(model, testScheduler.timeSource)
            val receipt = CompletableDeferred<Unit>()
            val visible = CompletableDeferred<Unit>()
            model.beforeClaim = {
                assertIs<EnvironmentControlFrame.BackendWelcome>(model.sent.single())
                assertEquals(SessionPhase.Staging, hub.liveSession(model.id)?.phase)
                assertIs<RemoteCallState.FailedNotDispatched>(hub.dispatchCall(model.id, EnvironmentOperation.ProbeShells))
            }
            model.afterClaim = {
                visible.complete(Unit)
                receipt.await()
                when (exit) {
                    "failure" -> error("claim receipt lost")
                    "superseded" -> model.current = { false }
                    "publish" -> model.current = { hub.closeAdmission(); true }
                }
            }
            val task = launch { model.handshake(hub) }
            visible.await()
            val live = checkNotNull(hub.liveSession(model.id))
            assertEquals(SessionPhase.Staging, live.phase)
            // The shared lease is visible before local publication; exact-session users still wait for Live.
            assertEquals("/home", hub.kodexHome(model.id))
            assertFailsWith<IllegalStateException> { hub.attachAcpBridge(live, "bridge", 1) }
            assertIs<RemoteCallState.FailedNotDispatched>(
                hub.executeDispatchCall(model.id, EnvironmentOperation.ProbeShells, null, null, null, exactSession = live),
            )
            val calls = List(2) { index ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    hub.dispatchCall(model.id, EnvironmentOperation.ProbeShells, callId = ExecutionCallId("pending-$index"))
                }
            }
            assertEquals(2, live.pendingCalls.size)
            val result = EnvironmentControlFrame.CallResult(
                live.pendingCalls.keys.first(), live.generation, EnvironmentCallOutcome.Cancelled("late"),
            )
            assertEquals(CallResultResolution.Dropped(CallResultDropReason.SessionInactive, null), resolveCallResult(hub, live, result))
            assertTrue(model.stdio.isEmpty())
            assertEquals(1, model.reads)
            val release = CompletableDeferred<Unit>()
            val drain = when (exit) {
                "drain" -> {
                    model.beforeRelease = { release.await() }
                    hub.closeAdmission()
                    val closing = async { hub.closeAll() }
                    runCurrent()
                    assertFalse(closing.isCompleted)
                    release.complete(Unit)
                    closing
                }
                "cancel" -> { task.cancel(); null }
                else -> { receipt.complete(Unit); null }
            }
            drain?.await()
            task.join()
            assertEquals(exit == "cancel", task.isCancelled)
            assertEquals(SessionPhase.Closed, live.phase)
            assertTrue(live.pendingCalls.isEmpty() && model.stdio.isEmpty())
            assertNull(hub.liveSession(model.id))
            assertNull(model.lease.value)
            assertEquals(live.owner(hub.replicaId), model.releases.single())
            assertIs<EnvironmentControlFrame.BackendWelcome>(model.sent.single())
            assertEquals(listOf<Short>(1001), model.closes)
            if (exit == "superseded") assertEquals(DisconnectReason.GenerationSuperseded, live.disconnect?.reason)
            for (call in calls) assertEquals(
                NotDispatchedReason.EnvironmentOffline, assertIs<RemoteCallState.FailedNotDispatched>(call.await()).reason,
            )
        }
    }

    test("detach before a late claim commits needs a second exact release; closeAll waits for it") {
        for (overtaken in listOf(false, true)) runTest {
            val model = SessionModel()
            val hub = minimalChannel(model, testScheduler.timeSource)
            val commit = CompletableDeferred<Unit>()
            val successor = EnvironmentOwner(model.generation.next(), "next", "/next")
            model.beforeClaim = { withContext(NonCancellable) { commit.await() } }
            model.afterClaim = { if (overtaken) model.lease.acquire(Json.encodeToString(successor)) }
            val task = launch { model.handshake(hub) }
            runCurrent()
            val staged = checkNotNull(hub.liveSession(model.id))
            val closing = async { hub.closeAll() }
            runCurrent()
            assertTrue(staged.closed)
            assertFalse(closing.isCompleted)
            assertEquals(1, model.releases.size)
            commit.complete(Unit)
            closing.await()
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(List(2) { staged.owner(hub.replicaId) }, model.releases)
            assertEquals(if (overtaken) successor else null, hub.owners.current(model.id))
            assertTrue(model.stdio.isEmpty())
            assertEquals(listOf<Short>(1001), model.closes)
            task.join()
        }
    }

    test("remote call failure classification, diagnostic sanitization, config bounds, and AgentHello version precheck") {
        val envId = EnvironmentId("env-unit-1")
        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            assertFalse(state.sideEffectsPossible)
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue("FAILED_NOT_DISPATCHED" in msg && "no side effects occurred" in msg)
        }
        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(ConnectionGeneration(3L), reason, "dropped")
            assertTrue(state.sideEffectsPossible)
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue("FAILED_DISCONNECTED_UNKNOWN_OUTCOME" in msg && "side effects MAY have occurred" in msg && reason.name in msg)
        }

        val rawSecret = "sk-proj-secret12345678901234567890"
        val safe = ExecutionCallId("call-1\nBearer $rawSecret\tkdx_${"a".repeat(43)}").safeDiagnosticId()
        assertFalse('\n' in safe || '\r' in safe || '\t' in safe || rawSecret in safe)
        assertTrue("\\u000a" in safe && "[redacted]" in safe)

        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 0L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L) }

        assertEquals(
            "0.14.2",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.14.2","capabilities":{}}""", "0.15.0"),
        )
        assertEquals(
            "5",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":5}""", "0.15.0"),
        )
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.15.0"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"heartbeat","protocolVersion":"0.14.2"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("not-json", "0.15.0"))
    }

    test("AgentSessionOutgoing enforces heartbeat preemption, config sync coalescing, ACP backpressure/barriers/sealing, anti-starvation, and close quota reclamation") {
        val gen = ConnectionGeneration(7L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 1024L, acpDataMaxFrames = 2, acpDataMaxBytes = 1024L)

        // Heartbeat coalescing preempts control & ACP data.
        val dispatch1 = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-1"), gen, operation = EnvironmentOperation.StatFile("/work"))
        val first = outgoing.openAcpBridge("b-1")
        val acpWire1 = encodeAcpBinaryFrame(gen, "b-1", AcpBinaryEncoding.Identity, "aaa".encodeToByteArray())
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(dispatch1))
        assertTrue(first.sendBinaryFrame(acpWire1))
        outgoing.requestHeartbeat(100L)
        outgoing.requestHeartbeat(250L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 250L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(dispatch1), outgoing.nextItemOrNull())
        assertContentEquals(acpWire1, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())

        // Config sync coalescing stays ordered ahead of subsequent McpCallTool even when control lane is saturated.
        val large = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-large"), gen, operation = EnvironmentOperation.ApplyPatch("/work", "p".repeat(1200)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(large))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 2L, mapOf("s" to StdioMcpSpec("old")))))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 3L, mapOf("s" to StdioMcpSpec("new")))))
        assertEquals(OutboundWsItem.Control(large), outgoing.nextItemOrNull())
        val mcpCall = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-mcp"), gen, operation = EnvironmentOperation.McpCallTool("s", "echo", buildJsonObject {}))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(mcpCall))
        assertEquals(3L, assertIs<EnvironmentControlFrame.McpStdioConfigSync>(assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull()).frame).revision)
        assertEquals(OutboundWsItem.Control(mcpCall), outgoing.nextItemOrNull())

        // Bounded ACP backpressure, tail close barrier sealing, anti-starvation after 8 controls, and urgent close preemption.
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            val normal = outgoing.openAcpBridge("b-2")
            val chunkA = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "A".encodeToByteArray())
            val chunkB = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "B".encodeToByteArray())
            val chunkC = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "C".encodeToByteArray())
            assertTrue(normal.sendBinaryFrame(chunkA))
            assertTrue(normal.sendBinaryFrame(chunkB))
            val blocked = async(start = CoroutineStart.UNDISPATCHED) { normal.sendBinaryFrame(chunkC) }
            assertFalse(blocked.isCompleted)
            assertContentEquals(chunkA, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
            assertTrue(blocked.await())

            // The serial dispatcher holds the woken sender until we suspend after draining the barrier.
            val late = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "LATE".encodeToByteArray())
            val retry = async(start = CoroutineStart.UNDISPATCHED) { normal.sendBinaryFrame(late) }
            assertFalse(retry.isCompleted)
            val normalClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-2")
            val barrierBytes = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), normalClose).encodeToByteArray().size.toLong()
            assertFailsWith<IllegalArgumentException> { outgoing.enqueuePriorityControl(normalClose) }
            assertTrue(normal.enqueueCloseBarrier())
            assertFalse(normal.enqueueCloseBarrier())
            assertFalse(normal.enqueueUrgentClose())
            assertFalse(normal.seal())
            assertEquals(chunkB.size.toLong() + chunkC.size.toLong() + barrierBytes, outgoing.acpDataQueuedBytesForTest())
            assertFalse(normal.sendBinaryFrame(late))

            val burst = List(9) { i -> EnvironmentControlFrame.DispatchCall(ExecutionCallId("burst-$i"), gen, operation = EnvironmentOperation.StatFile("/w/$i")) }
            burst.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }
            val drained = List(12) { checkNotNull(outgoing.nextItemOrNull()) }
            for (i in 0 until 8) assertEquals(OutboundWsItem.Control(burst[i]), drained[i])
            assertContentEquals(chunkB, assertIs<OutboundWsItem.AcpData>(drained[8]).frame.data)
            assertEquals(OutboundWsItem.Control(burst[8]), drained[9])
            assertContentEquals(chunkC, assertIs<OutboundWsItem.AcpData>(drained[10]).frame.data)
            assertEquals(normalClose, assertIs<OutboundWsItem.AcpCloseBarrier>(drained[11]).controlFrame)
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())
            assertFalse(retry.isCompleted)
            assertFalse(retry.await())
            assertFalse(normal.enqueueAck(1L))
            assertFalse(normal.sendBinaryFrame(late))
            assertEquals(0, outgoing.pendingAcpAckCountForTest())
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())

            val failed = outgoing.openAcpBridge("b-3")
            val sibling = outgoing.openAcpBridge("b-4")
            val failedChunk = encodeAcpBinaryFrame(gen, "b-3", AcpBinaryEncoding.Identity, "D".encodeToByteArray())
            val siblingChunk = encodeAcpBinaryFrame(gen, "b-4", AcpBinaryEncoding.Identity, "E".encodeToByteArray())
            val urgentClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-3")
            assertTrue(failed.sendBinaryFrame(failedChunk))
            assertTrue(sibling.sendBinaryFrame(siblingChunk))
            assertTrue(failed.enqueueUrgentClose())
            assertFalse(failed.enqueueUrgentClose())
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertEquals(OutboundWsItem.Control(urgentClose), outgoing.nextItemOrNull())

            assertTrue(first.sendBinaryFrame(acpWire1))
            assertTrue(first.enqueueAck(1L))
            assertTrue(first.seal())
            assertFalse(first.seal())
            assertFalse(first.enqueueCloseBarrier())
            assertFalse(first.enqueueUrgentClose())
            assertEquals(0, outgoing.pendingAcpAckCountForTest())
            assertNull(outgoing.pollControlForTest())
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertContentEquals(siblingChunk, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        }

        // closeAndCollectUnsentCallIds returns only still-queued DispatchCalls and zeroes quotas.
        val popped = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-pop"), gen, operation = EnvironmentOperation.StatFile("/a"))
        val unsent = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-unsent"), gen, operation = EnvironmentOperation.StatFile("/b"))
        assertTrue(outgoing.enqueuePriorityControl(popped))
        assertTrue(outgoing.enqueuePriorityControl(unsent))
        assertEquals(OutboundWsItem.Control(popped), outgoing.nextItemOrNull())
        assertEquals(setOf(unsent.callId), outgoing.closeAndCollectUnsentCallIds())
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertNull(outgoing.nextItemOrNull())
    }

    test("AgentSessionOutgoing merges monotonic AcpBridgeAck, bypasses saturated control lane, prevents starvation, and cleans up on close") {
        val gen = ConnectionGeneration(9L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 512L, acpDataMaxFrames = 8, acpDataMaxBytes = 4096L)

        assertFailsWith<IllegalArgumentException> { outgoing.openAcpBridge(" ") }
        val first = outgoing.openAcpBridge("b-1")
        val second = outgoing.openAcpBridge("b-2")
        assertFailsWith<IllegalArgumentException> { first.enqueueAck(0L) }
        assertTrue(first.enqueueAck(5L))
        assertTrue(second.enqueueAck(2L))
        assertTrue(first.enqueueAck(3L))
        assertTrue(first.enqueueAck(12L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-1", 12L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-2", 2L)), outgoing.nextItemOrNull())

        val sat = EnvironmentControlFrame.DispatchCall(ExecutionCallId("sat-1"), gen, operation = EnvironmentOperation.ApplyPatch("/w", "x".repeat(600)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(sat))
        assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(sat.copy(callId = ExecutionCallId("sat-2"))))
        assertTrue(outgoing.openAcpBridge("b-sat").enqueueAck(7L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-sat", 7L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(sat), outgoing.nextItemOrNull())

        // Continuous acks cannot starve control or ACP data.
        val dataBridge = outgoing.openAcpBridge("b-data")
        val ackBridge = outgoing.openAcpBridge("b-a")
        repeat(10) { i -> outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(ExecutionCallId("f-$i"), gen, operation = EnvironmentOperation.StatFile("/$i"))) }
        repeat(3) { i -> dataBridge.sendBinaryFrame(encodeAcpBinaryFrame(gen, "b-data", AcpBinaryEncoding.Identity, "d$i".encodeToByteArray())) }
        ackBridge.enqueueAck(1L)
        var acks = 0; var controls = 0; var data = 0; var nextW = 2L
        repeat(20) {
            when (val item = checkNotNull(outgoing.nextItemOrNull())) {
                is OutboundWsItem.Control -> if (item.frame is EnvironmentControlFrame.AcpBridgeAck) {
                    acks++; ackBridge.enqueueAck(nextW++)
                } else controls++
                is OutboundWsItem.AcpData -> data++
                is OutboundWsItem.AcpCloseBarrier -> error("unexpected")
            }
        }
        assertTrue(acks > 0 && controls >= 8 && data >= 1)

        val barrier = outgoing.openAcpBridge("b-barrier")
        val urgent = outgoing.openAcpBridge("b-urgent")
        assertTrue(barrier.enqueueAck(4L))
        assertTrue(urgent.enqueueAck(5L))
        assertTrue(outgoing.openAcpBridge("b-keep").enqueueAck(6L))
        assertTrue(barrier.enqueueCloseBarrier())
        assertFalse(barrier.enqueueAck(8L))
        assertTrue(urgent.enqueueUrgentClose())
        assertFalse(urgent.enqueueAck(9L))
        val seen = mutableSetOf<String>()
        while (outgoing.pendingAcpAckCountForTest() > 0) {
            ((outgoing.nextItemOrNull() as? OutboundWsItem.Control)?.frame as? EnvironmentControlFrame.AcpBridgeAck)?.let { seen += it.bridgeId }
        }
        assertEquals(setOf("b-keep"), seen - setOf("b-a"))
        val closing = outgoing.openAcpBridge("b-close")
        assertTrue(closing.enqueueAck(10L))
        outgoing.closeAndCollectUnsentCallIds()
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertFalse(closing.enqueueAck(11L))
        assertFalse(closing.seal())
    }

    test("EnvironmentAcpTransport enforces monotonic notifyAcked, HandoffFull fuse, and post-close cleanup") {
        val gen = ConnectionGeneration(11L)
        val outgoing = AgentSessionOutgoing(gen)
        val live = LiveAgentSession(EnvironmentId("env-acp"), "tok-1", gen, "/tmp/kodex", NoopFrameSession, outgoing)
        var released = false
        val transport = EnvironmentAcpTransport(maxChunks = 2, bridgeId = "b-fuse", live = live, release = { released = true })

        assertFailsWith<IllegalArgumentException> { transport.notifyAcked(0L) }
        transport.notifyAcked(2L); transport.notifyAcked(1L); transport.notifyAcked(5L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-fuse", 5L)), outgoing.nextItemOrNull())

        assertNull(transport.acceptChunk("c1".encodeToByteArray()))
        assertNull(transport.acceptChunk("c2".encodeToByteArray()))
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.acceptChunk("c3".encodeToByteArray()))

        transport.notifyAcked(6L)
        assertTrue(transport.end(AcpBridgeCloseCause.HandoffFull))
        assertTrue(released && !transport.isOpen)
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.closed.await())
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeClose(gen, "b-fuse")), outgoing.nextItemOrNull())
        transport.notifyAcked(7L)
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
    }

    test("resolveCallResult and detachSession enforce single delivery, generation/handle/session fencing, and unsent vs unknown-outcome classification") {
        val hub = minimalChannel()
        val envId = EnvironmentId("env-fence")
        val gen1 = ConnectionGeneration(1L)
        val gen2 = ConnectionGeneration(2L)
        val live1 = LiveAgentSession(envId, "tok-1", gen1, "/tmp/k", NoopFrameSession)
        val live2 = LiveAgentSession(envId, "tok-2", gen2, "/tmp/k", NoopFrameSession)
        hub.liveSessions[envId] = live1

        val okId = ExecutionCallId("c-ok")
        val wrongGenId = ExecutionCallId("c-wrong-gen")
        val wrongOwnerId = ExecutionCallId("c-wrong-owner")
        val okHandle = PendingCallHandle(live1, okId, gen1)
        val wrongGenHandle = PendingCallHandle(live1, wrongGenId, ConnectionGeneration(99L))
        val wrongOwnerHandle = PendingCallHandle(live2, wrongOwnerId, gen1)
        live1.pendingCalls[okId] = okHandle
        live1.pendingCalls[wrongGenId] = wrongGenHandle
        live1.pendingCalls[wrongOwnerId] = wrongOwnerHandle

        val okOutcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true))

        // Generation mismatch and handle mismatch drop without mutating handles.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.GenerationMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen2, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongGenId, gen1, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongOwnerId, gen1, okOutcome)),
        )
        assertTrue(okId in live1.pendingCalls)

        // Exact match accepts once; duplicate drops as NoPendingCall.
        val accepted = assertIs<CallResultResolution.Accepted>(
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )
        assertEquals(okHandle, accepted.handle)
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.NoPendingCall, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )

        // detachSession classifies queued DispatchCalls as FailedNotDispatched and already-sent ones as FailedDisconnectedUnknownOutcome.
        val sentId = ExecutionCallId("c-sent")
        val queuedId = ExecutionCallId("c-queued")
        val sentHandle = PendingCallHandle(live1, sentId, gen1)
        val queuedHandle = PendingCallHandle(live1, queuedId, gen1)
        live1.pendingCalls.clear()
        live1.pendingCalls[sentId] = sentHandle
        live1.pendingCalls[queuedId] = queuedHandle
        live1.outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(queuedId, gen1, operation = EnvironmentOperation.ProbeShells))

        hub.detachSession(live1, DisconnectReason.HeartbeatTimeout, "idle")
        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(sentHandle.deferred.await())
        assertIs<RemoteCallState.FailedNotDispatched>(queuedHandle.deferred.await())

        // Detached session reports SessionInactive with activeGeneration=null, and activeGeneration=gen2 once superseded.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = null),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
        hub.liveSessions[envId] = live2
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = gen2),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
    }
}
