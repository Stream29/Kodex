package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.Limit
import io.lettuce.core.Range
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class RedisFixture(val uri: String, private val container: String? = null) : AutoCloseable {
    override fun close() {
        container?.let { docker("rm", "-f", it) }
    }

    companion object {
        fun open(): RedisFixture {
            val uri = sequenceOf(System.getProperty("kodex.test.redis.uri"), System.getenv("KODEX_TEST_REDIS_URI"))
                .filterNotNull().firstOrNull { it.isNotBlank() }
            if (uri != null) return RedisFixture(uri)

            val name = "kodex-turn-test-${UUID.randomUUID()}"
            docker("run", "-d", "--name", name, "-p", "127.0.0.1::6379", "redis:7-alpine")
            try {
                val port = docker("port", name, "6379/tcp").substringAfterLast(':').toInt()
                for (attempt in 1..50) {
                    if (runCatching { docker("exec", name, "redis-cli", "ping") }.getOrNull() == "PONG") {
                        return RedisFixture("redis://127.0.0.1:$port", name)
                    }
                    Thread.sleep(100L)
                }
                error("Redis 7 container did not become ready")
            } catch (error: Throwable) {
                runCatching { docker("rm", "-f", name) }
                throw error
            }
        }

        private fun docker(vararg args: String): String {
            val process = ProcessBuilder(listOf("docker", *args)).redirectErrorStream(true).start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Docker ${args.first()} timed out")
            }
            val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
            check(process.exitValue() == 0) { "Docker ${args.first()} failed: $text" }
            return text
        }
    }

    fun openClient(): SharedRedisClient =
        SharedRedisClient.open(RedisConnectionConfig(uri, password = System.getenv("KODEX_TEST_REDIS_PASSWORD")))

    suspend fun withStore(
        now: AtomicLong? = null,
        dedupTtlMs: Long = 86_400_000L,
        block: suspend (RedisTurnStoreHandle) -> Unit,
    ) {
        val keys = uniqueKeys()
        openClient().use { client ->
            RedisTurnStore(
                client, keys.prefix, keys.wakeupStreamKey, nowMs = now?.let { clock -> clock::get },
                dedupTtlMs = dedupTtlMs,
            ).use { block(it) }
        }
    }
}

private fun uniqueKeys() = RedisTurnKeys("kodex:turn:test:${UUID.randomUUID()}")

private suspend fun <T> contend(count: Int = 64, action: suspend (Int) -> T): List<T> = coroutineScope {
    val start = CompletableDeferred<Unit>()
    val jobs = List(count) { index -> async { start.await(); action(index) } }
    start.complete(Unit)
    jobs.awaitAll()
}

val redisTurnStoreConfigTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("validates required configuration and TTLs") {
        val uri = "redis://127.0.0.1:6379"
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = " ") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, keyPrefix = ":::") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, leaseTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, claimTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, dedupTtlMs = 0L) }
    }

    test("redacts URI, explicit and TLS credentials") {
        val config = RedisTurnStoreConfig(
            uri = "redis://alice:secret-pass@127.0.0.1:6379/0?password=query-secret&client=kodex",
            username = "acl-user",
            password = "explicit-password",
            tls = RedisTlsConfig(trustStorePath = "/tmp/trust.p12", trustStorePassword = "tls-store-secret"),
        )
        val rendered = config.toString()
        for (secret in listOf("alice", "secret-pass", "query-secret", "acl-user", "explicit-password", "tls-store-secret")) {
            assertFalse(secret in rendered)
        }
    }
}

val redisTurnStoreIntegrationTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    val redis = testFixture { RedisFixture.open() } closeWith { close() }
    val contract = TurnStoreContractTests

    test("active lease snapshot uses one EVAL for a thousand candidates and excludes expired or missing leases") {
        val clock = AtomicLong(1_000_000L)
        val keys = uniqueKeys()
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val redis = connection.async()
                suspend fun scriptCalls(section: String): Long =
                    Regex("""(?m)^cmdstat_$section:calls=(\d+)""")
                        .find(redis.info("commandstats").awaitRedisCancellable())?.groupValues?.get(1)?.toLong() ?: 0

                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = clock::get).use { store ->
                    val ids = (1..1_000).map(::AgentId)
                    val (expired, running, missingKey) = ids
                    val lease = TurnLeaseId("catalog")
                    val deadline = store.startTurn(expired, lease).deadlineEpochMs
                    clock.incrementAndGet()
                    store.startTurn(running, lease)
                    store.startTurn(missingKey, lease)
                    store.signalCancel(running, lease)
                    redis.del(keys.turnKey(missingKey)).awaitRedisCancellable()
                    clock.set(deadline)

                    val eval = scriptCalls("eval")
                    val evalsha = scriptCalls("evalsha")
                    assertEquals(setOf(running), store.listActiveAgents(ids))
                    assertEquals(1L, scriptCalls("eval") - eval)
                    assertEquals(0L, scriptCalls("evalsha") - evalsha)
                    assertEquals(ids.filter { store.getTurnState(it) is TurnState.Active }.toSet(), store.listActiveAgents())
                    assertEquals(emptySet(), store.listActiveAgents(listOf(expired, missingKey)))
                }
            }
        }
    }

    test("admission fingerprint ignores observations and survives dequeue") {
        redis().withStore(block = contract::testAdmissionFingerprint)
    }
    test("AwaitTimeout deduplicates by commandId before and after dequeue") {
        redis().withStore { store ->
            val agent = AgentId(1)
            val timeout = TurnControl.AwaitTimeout("await-timeout:1:call", RevertClock(1), "call")
            val retry = timeout.copy(traceparent = "retry-trace", enqueuedAtEpochMs = 2L)
            val other = timeout.copy(commandId = "other-command-id")

            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, timeout))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, timeout.copy(callId = "other-call")))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, timeout.copy(targetEpoch = RevertClock(2))))
            assertEquals(ControlsSnapshot(1L, listOf(timeout)), store.listControlsWithVersion(agent))

            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, other))
            assertEquals(ControlsSnapshot(2L, listOf(timeout, other)), store.listControlsWithVersion(agent))
            val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
            val claim = assertNotNull(store.claimHead(agent, lease))
            assertEquals(timeout, claim.control)
            assertTrue(store.dequeueHead(agent, lease, claim))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
            assertEquals(ControlsSnapshot(3L, listOf(other)), store.listControlsWithVersion(agent))
        }
    }
    test("Redis expires the admission fingerprint") {
        val ttlMs = 1_000L
        redis().withStore(dedupTtlMs = ttlMs) { contract.testDeduplicationExpires(it, ttlMs) { ms -> delay(ms) } }
    }
    test("dequeue checks lease, version and command") {
        redis().withStore(block = contract::testDequeueCas)
    }
    test("Resume bypasses a leading Steer prefix but not a Compact") {
        redis().withStore(block = contract::testResumeBehindSteers)
    }
    val timeout = TurnControl.AwaitTimeout("await-timeout:1:call", RevertClock(1), "call")
    val steer = TurnControl.Steer("steer", events = listOf(StableUserMessage(listOf(ContentItem.InputText("input")))))
    val resume = TurnControl.Resume("resume")
    for ((name, prefix) in listOf(
        "AwaitTimeout, Steer" to listOf(timeout, steer),
        "Steer, AwaitTimeout" to listOf(steer, timeout),
    )) {
        test("ToolPending: ResumeBehindSteers claims Resume after [$name] without reordering them") {
            redis().withStore { store ->
                val agent = AgentId(1)
                val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
                val queued = prefix + resume
                for (control in queued) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))

                // The runtime chooses ResumeBehindSteers in ToolPending; Redis doesn't store that durable state.
                val claim = assertNotNull(store.claimHead(agent, lease, ControlSelection.ResumeBehindSteers))
                assertEquals(resume, claim.control)
                assertEquals(queued, store.listControlsWithVersion(agent).commands)
                assertTrue(store.dequeueHead(agent, lease, claim))
                assertEquals(prefix, store.listControlsWithVersion(agent).commands)
            }
        }
    }
    test("AwaitPending: Head claims AwaitTimeout in FIFO order") {
        redis().withStore { store ->
            val agent = AgentId(1)
            val laterTimeout = timeout.copy(commandId = "await-timeout:1:later", callId = "later")
            val queued = listOf(steer, timeout, laterTimeout, resume)
            for (control in queued) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))
            val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId

            // AwaitPending uses Head; neither a timeout nor a Resume may jump ahead.
            for (control in queued) {
                val claim = assertNotNull(store.claimHead(agent, lease, ControlSelection.Head))
                assertEquals(control, claim.control)
                assertTrue(store.dequeueHead(agent, lease, claim))
            }
            assertNull(store.claimHead(agent, lease))
            assertTrue(store.finishTurnIfIdle(agent, lease))
        }
    }
    test("Stop parks the FIFO without moving commands") {
        redis().withStore(block = contract::testPureStop)
    }
    test("controls version survives an observation gap") {
        redis().withStore(block = contract::testVersionedControls)
    }
    test("prune is one versioned mutation and keeps fingerprints") {
        redis().withStore(block = contract::testPruneControls)
    }
    test("TurnState CAS fences lease, phase and durable clock") {
        redis().withStore(block = contract::testTurnStateCas)
    }
    test("head merges monotonically by revert clock and index") {
        redis().withStore(block = contract::testHeadMerge)
    }
    test("TurnError delivers live without replay") {
        redis().withStore(block = contract::testLiveTurnErrors)
    }
    test("lease is exclusive and heartbeat renews it") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testStartTurnAndHeartbeat(it) { ms -> now.addAndGet(ms) } }
    }
    test("Watchdog fences and reclaims expired recovery work") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testWatchdogRecovery(it) { ms -> now.addAndGet(ms) } }
    }
    test("Watchdog preserves stopped work unless admission supersedes the claim") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testStoppedWatchdogAndReadmission(it) { ms -> now.addAndGet(ms) } }
    }

    test("empty live and expired lease records are corrupt, not absent") {
        val now = AtomicLong(1_000_000L)
        val leaseTtlMs = 5_000L
        val keys = uniqueKeys()
        val agent = AgentId(96)
        val lease = TurnLeaseId("owner")
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                val turnKey = keys.turnKey(agent)
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                    try {
                        assertEquals(TurnState.NotActive, store.getTurnState(agent))
                        store.startTurn(agent, lease)
                        commands.set(turnKey, "").awaitRedisCancellable()
                        assertStoredDecodeFailure(agent, turnKey) { store.getTurnState(agent) }
                        assertStoredDecodeFailure(agent, turnKey) { store.signalCancel(agent, lease) }
                        assertEquals("", commands.get(turnKey).awaitRedisCancellable())

                        commands.hset(keys.watchdogStatesKey, agent.value.toString(), "").awaitRedisCancellable()
                        now.addAndGet(leaseTtlMs)
                        assertStoredDecodeFailure(agent, keys.watchdogStatesKey) { store.claimExpiredWatchdog() }
                        assertEquals("", commands.hget(keys.watchdogStatesKey, agent.value.toString()).awaitRedisCancellable())
                    } finally {
                        commands.del(turnKey, keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey)
                            .awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("malformed controls fail reads and pruning without dropping a queue record") {
        val keys = uniqueKeys()
        val agent = AgentId(97)
        val lease = TurnLeaseId("owner")
        val valid = TurnControl.Resume("valid", RevertClock(1))
        val malformed = """{"type":"compact","targetEpoch":"1"}"""
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                val controlsKey = keys.controlsKey(agent)
                val versionKey = keys.controlsVersionKey(agent)
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    try {
                        store.startTurn(agent, lease)
                        assertNull(store.claimHead(agent, lease))
                        val rawQueue = listOf(malformed, encodeControl(valid))
                        commands.rpush(controlsKey, *rawQueue.toTypedArray()).awaitRedisCancellable()
                        assertStoredDecodeFailure(agent, controlsKey) { store.listControlsWithVersion(agent) }
                        assertStoredDecodeFailure(agent, controlsKey) { store.claimHead(agent, lease) }
                        assertStoredDecodeFailure(agent, controlsKey) {
                            store.claimHead(agent, lease, ControlSelection.ResumeBehindSteers)
                        }
                        assertStoredDecodeFailure(agent, controlsKey) { store.pruneControls(agent, RevertClock(1)) }
                        assertEquals(rawQueue, commands.lrange(controlsKey, 0, -1).awaitRedisCancellable())
                        assertNull(commands.get(versionKey).awaitRedisCancellable())
                    } finally {
                        commands.del(
                            keys.turnKey(agent), controlsKey, versionKey,
                            keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey,
                        ).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("concurrent admission, compensating wakeups, finish and dequeue share one FIFO") {
        val keys = uniqueKeys()
        val agent = AgentId(78)
        val command = TurnControl.Resume("same")
        val conflict = command.copy(targetEpoch = RevertClock(1))
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { peer ->
                        val initialAdmissions = contend { (if (it % 2 == 0) store else peer).enqueueControl(agent, command) }
                        assertEquals(1, initialAdmissions.count { it == ControlAdmission.Accepted })
                        assertEquals(initialAdmissions.size - 1, initialAdmissions.count { it == ControlAdmission.AlreadyAccepted })
                        assertEquals(listOf(command), store.listControlsWithVersion(agent).commands)
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        store.clearPendingWakeup(agent)
                        assertNull(commands.get(keys.wakeupQueuedKey(agent)).awaitRedisCancellable())
                        assertEquals(listOf(ControlAdmission.PayloadConflict), contend { peer.enqueueControl(agent, conflict) }.distinct())
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        assertEquals(listOf(ControlAdmission.AlreadyAccepted), contend { peer.enqueueControl(agent, command) }.distinct())
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        assertEquals(1L, store.listControlsWithVersion(agent).version)

                        val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
                        assertNull(commands.get(keys.wakeupQueuedKey(agent)).awaitRedisCancellable())
                        assertTrue(contend { peer.finishTurnIfIdle(agent, lease) }.none { it })
                        val claim = assertNotNull(store.claimHead(agent, lease))
                        assertEquals(1, contend { (if (it % 2 == 0) store else peer).dequeueHead(agent, lease, claim) }.count { it })
                        assertEquals(2L, store.listControlsWithVersion(agent).version)
                        assertTrue(store.finishTurnIfIdle(agent, lease))
                        assertEquals(ControlAdmission.AlreadyAccepted, peer.enqueueControl(agent, command))
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    }
                }
            }
        }
    }

    test("only one Watchdog claim wins and a renewed or replacement lease is not evicted") {
        val keys = uniqueKeys()
        val now = AtomicLong(1_000_000L)
        val due = AgentId(91)
        val renewed = AgentId(92)
        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { store ->
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { peer ->
                    val oldLease = store.startTurn(due, TurnLeaseId("old")).leaseId
                    val live = store.startTurn(renewed, TurnLeaseId("renewed")).leaseId
                    now.addAndGet(4_000L)
                    peer.heartbeatTurn(renewed, live)
                    now.addAndGet(1_000L)
                    val winner = contend { (if (it % 2 == 0) store else peer).claimExpiredWatchdog() }.flatten().single()
                    assertEquals(due, winner.agentId)
                    assertEquals(TurnState.Active(oldLease), winner.expiredTurn)
                    assertEquals(TurnState.Active(live), store.getTurnState(renewed))
                    assertFailsWith<TurnInvalidException> { peer.heartbeatTurn(due, oldLease) }
                    val owners = contend {
                        try {
                            (if (it % 2 == 0) store else peer).startTurn(due, TurnLeaseId("replacement-$it"))
                        } catch (_: TurnAlreadyActiveException) {
                            null
                        }
                    }
                    assertEquals(TurnState.Active(owners.filterNotNull().single().leaseId), peer.getTurnState(due))
                    assertFalse(peer.discardWatchdogWorkIfClaimed(winner))
                }
            }
        }
    }

    test("Stop and phase CAS keep the physical lease TTL and exact durable clock") {
        val keys = uniqueKeys()
        val agent = AgentId(93)
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = 600L).use { store ->
                    val lease = store.startTurn(agent, TurnLeaseId("ttl")).leaseId
                    val agentKey = keys.turnKey(agent)
                    val expiresAt = commands.pexpiretime(agentKey).awaitRedisCancellable()
                    assertTrue(expiresAt > 0L)
                    val state = TurnState.Active(lease, TurnClock(9_007_199_254_740_993L), TurnPhase.Compacting)
                    assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
                    assertEquals(expiresAt, commands.pexpiretime(agentKey).awaitRedisCancellable())
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
                    assertEquals(expiresAt, commands.pexpiretime(agentKey).awaitRedisCancellable())
                    val cancelled = state.copy(phase = TurnPhase.Cancelling)
                    assertEquals(cancelled, store.getTurnState(agent))
                    withTimeout(5_000L) {
                        while (commands.exists(agentKey).awaitRedisCancellable() != 0L) delay(10L)
                    }
                    assertEquals(cancelled, store.claimExpiredWatchdog().single().expiredTurn)
                }
            }
        }
    }

    test("Watchdog recovers a lost wakeup after marker TTL; Stop release wakes remaining queued controls") {
        val keys = uniqueKeys()
        val agent = AgentId(94)
        val ttlMs = 600L
        val now = AtomicLong(1_000_000L)
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, claimTtlMs = ttlMs, nowMs = now::get).use { store ->
                    val command = TurnControl.Resume("waiting")
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
                    now.addAndGet(ttlMs)
                    val entry = store.claimExpiredWatchdog().single()
                    assertTrue(store.wakeWatchdogWorkIfClaimed(entry))
                    assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    withTimeout(5_000L) {
                        while (commands.exists(keys.wakeupQueuedKey(agent)).awaitRedisCancellable() != 0L) delay(10L)
                    }
                    assertTrue(store.wakeWatchdogWorkIfClaimed(entry))
                    assertEquals(2L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    val running = store.startTurn(agent, TurnLeaseId("run")).leaseId
                    store.releaseAndWake(agent, running)
                    assertEquals(3L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    val stopping = store.startTurn(agent, TurnLeaseId("stop")).leaseId
                    assertEquals(StopResult.Requested, store.signalCancel(agent, stopping))
                    store.releaseAndWake(agent, stopping)
                    assertEquals(4L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    now.addAndGet(ttlMs)
                    assertEquals(1, store.claimExpiredWatchdog().size)
                    assertEquals(listOf(command), store.listControlsWithVersion(agent).commands)
                }
            }
        }
    }

    test("Watchdog writes a stream wakeup only for tools-only ClearPending recovery after Stop") {
        val keys = uniqueKeys()
        val now = AtomicLong(1_000_000L)
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { store ->
                    contract.testStoppedWatchdogClearPending(store, { now.addAndGet(it) }) {
                        connection.async().xlen(keys.wakeupStreamKey).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("a store wakeup reclaimed by its own worker is dispatched only once") {
        val keys = uniqueKeys()
        val agent = AgentId(95)
        redis().openClient().use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    RedisTurnWakeups(
                        client, keys.wakeupStreamKey, blockTimeoutMs = 20L,
                        minIdleTimeForClaimMs = 50L, autoclaimIntervalMs = 10L,
                    ).use { wakeups ->
                        val entered = CompletableDeferred<String>()
                        val finish = CompletableDeferred<Unit>()
                        val dispatches = AtomicInteger()
                        val job = launch {
                            wakeups.runConsumer(prefetch = 2) {
                                dispatches.incrementAndGet()
                                store.clearPendingWakeup(agent)
                                entered.complete(it)
                                finish.await()
                                true
                            }
                        }
                        try {
                            withTimeout(5_000L) {
                                while (!wakeups.isReady) delay(10L)
                                store.enqueueControl(agent, TurnControl.Resume("queued"))
                                assertEquals(agent.value.toString(), entered.await())
                                val msg = commands.xrange(keys.wakeupStreamKey, Range.unbounded())
                                    .awaitRedisCancellable().single()
                                val range = Range.create(msg.id, msg.id)
                                while (commands.xpending(keys.wakeupStreamKey, wakeups.consumerGroup, range, Limit.from(1))
                                        .awaitRedisCancellable().single().redeliveryCount < 3L
                                ) delay(10L)
                                assertEquals(1, dispatches.get())
                                finish.complete(Unit)
                                while (commands.xpending(keys.wakeupStreamKey, wakeups.consumerGroup)
                                        .awaitRedisCancellable().count != 0L
                                ) delay(10L)
                            }
                        } finally {
                            job.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    test("state subscriptions multiplex and closing the store leaves a borrowed client open") {
        val keys = uniqueKeys()
        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                val first = CompletableDeferred<Unit>()
                val second = CompletableDeferred<Unit>()
                coroutineScope {
                    val a = launch { store.subscribeTurnState(AgentId(96)).collect { first.complete(Unit) } }
                    val b = launch { store.subscribeTurnState(AgentId(97)).collect { second.complete(Unit) } }
                    withTimeout(5_000L) {
                        first.await()
                        second.await()
                        val multiplexed = store as MultiplexedRedisTurnStore
                        assertEquals(1, multiplexed.activePubSubConnectionCount)
                        assertEquals(2, multiplexed.activeSubscribedChannelCount)
                        assertEquals(2, multiplexed.activeLocalSubscriberCount)
                        store.close()
                        a.join()
                        b.join()
                    }
                }
                assertTrue(client.ping())
                assertFailsWith<IllegalStateException> { store.subscribeTurnState(AgentId(96)).first() }
            }
        }
    }
}

private inline fun assertStoredDecodeFailure(agentId: AgentId, key: String, block: () -> Unit) {
    val failure = assertFailsWith<IllegalStateException>(block = block)
    assertTrue("agentId=${agentId.value}" in failure.message.orEmpty(), failure.message)
    assertTrue(key in failure.message.orEmpty(), failure.message)
    assertNotNull(failure.cause)
}
