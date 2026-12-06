package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val CONTAINER_NAME = "kodex-test-redis-502"

private class ManagedRedisContainer(
    val uri: String,
    private val containerName: String?,
) {
    private val shutdownHook: Thread? = containerName?.let { name ->
        Thread { removeContainerQuietly(name) }.also {
            Runtime.getRuntime().addShutdownHook(it)
        }
    }

    fun stop() {
        val name = containerName ?: return
        shutdownHook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        removeContainerQuietly(name)
    }

    companion object {
        fun start(): ManagedRedisContainer {
            val externalUri = System.getProperty("kodex.test.redis.uri")?.takeIf { it.isNotBlank() }
                ?: System.getenv("KODEX_TEST_REDIS_URI")?.takeIf { it.isNotBlank() }
            if (externalUri != null) {
                return ManagedRedisContainer(uri = externalUri, containerName = null)
            }

            removeContainerQuietly(CONTAINER_NAME)

            val runResult = execCommand(
                "docker", "run", "-d",
                "--name", CONTAINER_NAME,
                "-p", "127.0.0.1:0:6379",
                "redis:7-alpine",
                "redis-server", "--appendonly", "yes",
            )
            check(runResult.exitCode == 0) {
                "Failed to start Redis 7 Docker container: ${runResult.output}"
            }

            try {
                val portResult = execCommand("docker", "port", CONTAINER_NAME, "6379/tcp")
                check(portResult.exitCode == 0) {
                    "Failed to inspect Redis port mapping: ${portResult.output}"
                }
                val hostPort = portResult.output.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() }
                    ?.substringAfterLast(':')
                    ?.toIntOrNull()
                    ?: error("Unexpected docker port output: ${portResult.output}")

                var ready = false
                for (attempt in 1..50) {
                    val ping = execCommand("docker", "exec", CONTAINER_NAME, "redis-cli", "ping")
                    if (ping.exitCode == 0 && ping.output.trim() == "PONG") {
                        ready = true
                        break
                    }
                    Thread.sleep(100L)
                }
                check(ready) { "Redis container $CONTAINER_NAME did not become ready in time" }

                return ManagedRedisContainer(
                    uri = "redis://127.0.0.1:$hostPort",
                    containerName = CONTAINER_NAME,
                )
            } catch (e: Throwable) {
                removeContainerQuietly(CONTAINER_NAME)
                throw e
            }
        }

        private fun removeContainerQuietly(name: String) {
            runCatching { execCommand("docker", "rm", "-f", name) }
        }

        private data class CmdOutput(val exitCode: Int, val output: String)

        private fun execCommand(vararg cmd: String): CmdOutput {
            val process = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(30, TimeUnit.SECONDS)) {
                "Command timed out: ${cmd.joinToString(" ")}"
            }
            return CmdOutput(process.exitValue(), output)
        }
    }
}

private fun uniquePrefix(): String = "kodex:turn:test:${UUID.randomUUID()}"

val redisTurnStoreConfigTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("config validates URI, keyPrefix, and positive durations") {
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "  ") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", keyPrefix = ":::") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", leaseTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", claimTtlMs = -1L) }
    }

    test("toString redacts URI credentials, query password, explicit username/password, and TLS truststore password") {
        val cfg = RedisTurnStoreConfig(
            uri = "redis://alice:secret-pass@127.0.0.1:6379/0?password=query-secret&client=kodex",
            username = "acl-user",
            password = "explicit-password",
            tls = RedisTlsConfig(
                caCertificatePath = "/tmp/ca.pem",
                trustStorePath = "/tmp/trust.p12",
                trustStorePassword = "tls-store-secret",
            ),
        )
        val rendered = cfg.toString()
        assertFalse(rendered.contains("alice"), rendered)
        assertFalse(rendered.contains("secret-pass"), rendered)
        assertFalse(rendered.contains("query-secret"), rendered)
        assertFalse(rendered.contains("acl-user"), rendered)
        assertFalse(rendered.contains("explicit-password"), rendered)
        assertFalse(rendered.contains("tls-store-secret"), rendered)
    }
}

val redisTurnStoreIntegrationTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    val redisFixture = testFixture {
        ManagedRedisContainer.start()
    } closeWith {
        stop()
    }

    test("startTurn uniqueness and heartbeatTurn renewal") {
        val redis = redisFixture()
        val now = AtomicLong(1_000_000L)
        val store = RedisTurnStore(
            RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()),
            nowMs = now::get,
        )
        try {
            TurnStoreContractTests.testStartTurnAndHeartbeat(store) { delta -> now.addAndGet(delta) }
        } finally {
            store.close()
        }
    }

    test("enqueueControl idempotency and control/steer subscriptions") {
        val redis = redisFixture()
        val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
        try {
            TurnStoreContractTests.testEnqueueControlIdempotencyAndSubscriptions(store)
        } finally {
            store.close()
        }
    }

    test("enqueueControlIfIdle only enqueues when idle") {
        val redis = redisFixture()
        val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
        try {
            TurnStoreContractTests.testEnqueueControlIfIdle(store)
        } finally {
            store.close()
        }
    }

    test("signalCancel checks exact turnId and finishTurn(false) rejects cancelling") {
        val redis = redisFixture()
        val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
        try {
            TurnStoreContractTests.testSignalCancelWithExactTurnId(store)
        } finally {
            store.close()
        }
    }

    test("finishTurn pending-controls guard and force re-arm") {
        val redis = redisFixture()
        val now = AtomicLong(1_000_000L)
        val store = RedisTurnStore(
            RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()),
            nowMs = now::get,
        )
        try {
            TurnStoreContractTests.testFinishTurnPendingControlsAndForceRearm(store) { delta -> now.addAndGet(delta) }
        } finally {
            store.close()
        }
    }

    test("recovery handoff is immediately claimable and respects explicit Stop") {
        val redis = redisFixture()
        val now = AtomicLong(1_000_000L)
        RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()), nowMs = now::get).use { store ->
            TurnStoreContractTests.testReleaseTurnForRecovery(store) { now.addAndGet(it) }
        }
    }

    test("ackControlHead, removeControlMatching, removeControlsBatch, lossless 64-bit pruneControls, clearControls") {
        val redis = redisFixture()
        val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
        try {
            TurnStoreContractTests.testControlQueueAckRemoveBatchPruneClear(store)
        } finally {
            store.close()
        }
    }

    test("claimExpiredWatchdog eviction and removeWatchdogIfClaimed conditional cleanup") {
        val redis = redisFixture()
        val now = AtomicLong(1_000_000L)
        val store = RedisTurnStore(
            RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()),
            nowMs = now::get,
        )
        try {
            TurnStoreContractTests.testWatchdogClaimAndConditionalRemove(store) { delta -> now.addAndGet(delta) }
        } finally {
            store.close()
        }
    }

    test("subscribeActiveTurnAgents, cancelling stays active, queued-only stays idle, deleteAgentState") {
        val redis = redisFixture()
        val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
        try {
            TurnStoreContractTests.testActiveTurnAgentsSubscriptionAndDelete(store)
        } finally {
            store.close()
        }
    }

    test("single Pub/Sub connection multiplexes many subscribers and atomic enqueue wakes RedisTurnWakeups") {
        val redis = redisFixture()
        val prefix = uniquePrefix()
        val streamKey = "$prefix:wakeups"
        val sharedClient = SharedRedisClient.open(RedisConnectionConfig(uri = redis.uri))
        val store = RedisTurnStore(client = sharedClient, keyPrefix = prefix, wakeupStreamKey = streamKey)
        val wakeups = RedisTurnWakeups(sharedClient = sharedClient, streamKey = streamKey, blockTimeoutMs = 200L)
        try {
            assertTrue(sharedClient.ping())
            val multiplexed = store as MultiplexedRedisTurnStore
            coroutineScope {
                val receivedWakeup = CompletableDeferred<String>()
                val consumerJob = launch {
                    wakeups.runConsumer(prefetch = 2) { agentIdValue ->
                        receivedWakeup.complete(agentIdValue)
                        true
                    }
                }
                val sub1Ready = CompletableDeferred<Unit>()
                val sub2Ready = CompletableDeferred<Unit>()
                val sub1 = launch {
                    store.subscribeTurnState(AgentId(201)).collect {
                        sub1Ready.complete(Unit)
                    }
                }
                val sub2 = launch {
                    store.subscribeTurnState(AgentId(202)).collect {
                        sub2Ready.complete(Unit)
                    }
                }
                try {
                    withTimeout(5.seconds) {
                        sub1Ready.await()
                        sub2Ready.await()
                        while (!wakeups.isReady) delay(10L)
                    }
                    assertEquals(1, multiplexed.activePubSubConnectionCount)
                    assertEquals(2, multiplexed.activeSubscribedChannelCount)
                    assertEquals(2, multiplexed.activeLocalSubscriberCount)

                    store.enqueueControl(
                        AgentId(201),
                        TurnControl.Steer(
                            commandId = "cmd-wake",
                            events = listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))),
                        ),
                    )
                    assertEquals("201", withTimeout(5.seconds) { receivedWakeup.await() })
                } finally {
                    sub1.cancel()
                    sub2.cancel()
                    consumerJob.cancel()
                }
            }
        } finally {
            wakeups.close()
            store.close()
            sharedClient.close()
        }
    }
}
