package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.RedisURI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val redisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }

private suspend fun withRedisTurns(block: suspend (RedisTurnStoreHandle, (Long) -> Unit, String) -> Unit) {
    val prefix = "test:active-turns:${UUID.randomUUID()}"
    var now = 1_000_000L
    SharedRedisClient.open(RedisConnectionConfig(checkNotNull(redisUrl))).use { client ->
        val commands = client.connectStrings().async()
        try {
            RedisTurnStore(client, prefix, "$prefix:wakeups", nowMs = { now }).use { store ->
                block(store, { now += it }, prefix)
            }
        } finally {
            val keys = commands.keys("$prefix:*").awaitRedisCancellable()
            if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
        }
    }
}

private suspend fun withRedisTurnsAndWakeups(
    block: suspend (RedisTurnStoreHandle, (Long) -> Unit, suspend () -> List<AgentId>) -> Unit,
) {
    val prefix = "test:active-turns:${UUID.randomUUID()}"
    val wakeupStreamKey = "$prefix:wakeups"
    var now = 1_000_000L
    var seenWakeups = 0
    SharedRedisClient.open(RedisConnectionConfig(checkNotNull(redisUrl))).use { client ->
        val commands = client.connectStrings().async()
        try {
            RedisTurnStore(client, prefix, wakeupStreamKey, nowMs = { now }).use { store ->
                block(store, { now += it }) {
                    val all = commands.xrange(wakeupStreamKey, Range.unbounded(), Limit.from(128)).awaitRedisCancellable()
                    val fresh = all.drop(seenWakeups).map { AgentId(it.body.getValue("agent_id").toInt()) }
                    seenWakeups = all.size
                    fresh
                }
            }
        } finally {
            val keys = commands.keys("$prefix:*").awaitRedisCancellable()
            if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
        }
    }
}

val redisActiveAgentInvalidationsTest by testSuite(
    testConfig = if (redisUrl == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("cancellation survives expiry and worker takeover") {
        withRedisTurns { store, advance, _ -> TurnStoreContractTests.testStoppedWatchdogAndReadmission(store, advance) }
    }

    test("parked stop lease validates prefix and rejects contention from active lease, queue, retained state or claim") {
        withRedisTurns { store, advance, _ ->
            TurnStoreContractTests.testParkedStopLeaseAcquisitionAndContention(store, advance)
        }
    }

    test("parked stop lease rejects concurrent signalCancel and wakes queued controls on release") {
        withRedisTurnsAndWakeups { store, advance, consumeWakeups ->
            TurnStoreContractTests.testParkedStopLeaseRejectsSignalCancelAndReleases(store, advance, consumeWakeups)
        }
    }

    test("expired parked stop lease disarms when idle and wakes queued work without Cancelling") {
        withRedisTurnsAndWakeups { store, advance, consumeWakeups ->
            TurnStoreContractTests.testParkedStopLeaseExpiryWatchdogCleanup(store, advance, consumeWakeups)
        }
    }

    test("head ordering preserves adjacent Long values") {
        withRedisTurns { store, _, _ -> TurnStoreContractTests.testHeadMerge(store) }
    }

    test("active set invalidates on acquisition and release, not phase changes") {
        withRedisTurns { store, _, _ -> TurnStoreContractTests.testActiveAgentInvalidations(store) }
    }

    test("first Watchdog eviction invalidates the active set once per batch") {
        withRedisTurns { store, advance, _ -> TurnStoreContractTests.testActiveAgentEviction(store, advance) }
    }

    test("a slow active set collector receives the trailing invalidation") {
        withRedisTurns { store, _, _ -> TurnStoreContractTests.testSlowActiveAgentCollector(store) }
    }

    test("deleted live and expired turns are disarmed; only a live deletion invalidates") {
        withRedisTurns { store, advance, _ ->
            withTimeout(5_000L) {
                val updates = store.activeAgentInvalidations().produceIn(this)
                val agent = AgentId(101)
                try {
                    updates.receive()
                    store.startTurn(agent, TurnLeaseId("live"))
                    updates.receive()
                    store.clearDeletedAgentWork(agent)
                    updates.receive()
                    assertTrue(store.listActiveAgents().isEmpty())
                    advance(10_000L)
                    assertTrue(store.claimExpiredWatchdog().isEmpty())
                    store.clearDeletedAgentWork(agent)
                    assertNull(withTimeoutOrNull(150L) { updates.receive() })

                    store.startTurn(agent, TurnLeaseId("expired"))
                    updates.receive()
                    advance(5_000L)
                    assertTrue(store.listActiveAgents().isEmpty())
                    store.clearDeletedAgentWork(agent)
                    assertTrue(store.claimExpiredWatchdog().isEmpty())
                    assertNull(withTimeoutOrNull(150L) { updates.receive() })
                } finally {
                    updates.cancel()
                }
            }
        }
    }

    test("a stalled first handshake retries and an established subscription recovers after disconnect") {
        withRedisTurns { writer, _, prefix ->
            withContext(Dispatchers.IO) {
                val target = RedisURI.create(checkNotNull(redisUrl))
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                    listener.soTimeout = 12_000
                    val upstream = target.host to target.port
                    target.host = "127.0.0.1"
                    target.port = listener.localPort
                    RedisTurnStore(RedisTurnStoreConfig(target.toURI().toString(), prefix)).use { reader ->
                        withTimeout(20_000L) {
                            val updates = reader.activeAgentInvalidations().produceIn(this)
                            try {
                                // Keep the first socket silent past the bus handshake timeout. Only retryWhen
                                // can establish a new subscription before the first baseline exists.
                                listener.accept().use {
                                    listener.forwardSubscription(upstream) {
                                        updates.receive()
                                    }
                                }
                                val agent = AgentId(102)
                                writer.startTurn(agent, TurnLeaseId("missed"))
                                listener.forwardSubscription(upstream) {
                                    updates.receive() // Reconnected, with no post-reconnect write.
                                    assertEquals(setOf(agent), writer.listActiveAgents())
                                    writer.releaseAndWake(agent, TurnLeaseId("missed"))
                                    updates.receive()
                                    reader.close()
                                    assertTrue(updates.receiveCatching().isClosed)
                                }
                            } finally {
                                updates.cancel()
                            }
                        }
                    }
                }
            }
        }
    }
}

// Interrupt only this test's subscriber; other Redis clients keep their connections.
private suspend fun ServerSocket.forwardSubscription(upstream: Pair<String, Int>, block: suspend () -> Unit) =
    coroutineScope {
        accept().use { local ->
            Socket(upstream.first, upstream.second).use { remote ->
                fun pipe(from: Socket, to: Socket) = launch(Dispatchers.IO) {
                    try {
                        from.getInputStream().copyTo(to.getOutputStream())
                    } catch (failure: SocketException) {
                        if (!from.isClosed && !to.isClosed) throw failure
                    }
                }
                pipe(local, remote)
                pipe(remote, local)
                block()
            }
        }
    }
