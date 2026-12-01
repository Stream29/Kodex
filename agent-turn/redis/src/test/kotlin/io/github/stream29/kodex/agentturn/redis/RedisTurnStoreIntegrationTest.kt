package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.stream.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamService
import io.github.stream29.kodex.utils.stream.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
import io.lettuce.core.RedisClient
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
import kotlin.test.assertNotNull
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

            // Ensure no stale container with the same name exists before starting.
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

                // Wait until Redis responds to PING.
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
            runCatching {
                execCommand("docker", "rm", "-f", name)
            }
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
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", streamTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", replyTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = "redis://127.0.0.1:6379", streamReadBlockMs = 0L) }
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
        assertTrue(rendered.contains("redis://***@127.0.0.1:6379/0?password=***&client=kodex"), rendered)
    }
}

val redisTurnStoreIntegrationTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    testFixture {
        ManagedRedisContainer.start()
    } closeWith {
        stop()
    } asParameterForEach {
        test("contract: startTurn uniqueness and heartbeatTurn renewal") { redis ->
            val clock = AtomicLong(2_000_000L)
            val store = RedisTurnStore(
                RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix(), leaseTtlMs = 5_000L, claimTtlMs = 10_000L),
                nowMs = clock::get,
            )
            try {
                TurnStoreContractTests.testStartTurnAndHeartbeat(store) { delta -> clock.addAndGet(delta) }
            } finally {
                store.close()
            }
        }

        test("contract: transitionTurnState CAS semantics") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testTransitionTurnStateCas(store)
            } finally {
                store.close()
            }
        }

        test("contract: openStreaming, appendStreamChunk, subscribeStreamChunks replay and invalidation") { redis ->
            val store = RedisTurnStore(
                RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix(), streamReadBlockMs = 150L),
            )
            try {
                TurnStoreContractTests.testStreamingReplayAndInvalidation(store)
            } finally {
                store.close()
            }
        }

        test("contract: enqueueControl interrupt modes and control/steer subscriptions") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testEnqueueControlInterruptModesAndSubscriptions(store)
            } finally {
                store.close()
            }
        }

        test("contract: enqueueControlIfIdle only enqueues when no active turn") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testEnqueueControlIfIdle(store)
            } finally {
                store.close()
            }
        }

        test("contract: signalCancel transitions every active non-cancelling state and is no-op when idle") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testSignalCancelAcrossStates(store)
            } finally {
                store.close()
            }
        }

        test("contract: finishTurn pending-controls guard and force release") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testFinishTurnAndPendingControlsGuard(store)
            } finally {
                store.close()
            }
        }

        test("contract: ackControlHead, removeControlMatching, removeControlsBatch, pruneControls, clearControls") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testControlQueueAckRemoveBatchPruneClear(store)
            } finally {
                store.close()
            }
        }

        test("contract: claimExpiredWatchdog eviction and removeWatchdogIfClaimed conditional cleanup") { redis ->
            val clock = AtomicLong(3_000_000L)
            val store = RedisTurnStore(
                RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix(), leaseTtlMs = 5_000L, claimTtlMs = 10_000L),
                nowMs = clock::get,
            )
            try {
                TurnStoreContractTests.testWatchdogClaimAndConditionalRemove(store) { delta -> clock.addAndGet(delta) }
            } finally {
                store.close()
            }
        }

        test("contract: publishCommandReply and awaitCommandReply before/after/timeout") { redis ->
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix()))
            try {
                TurnStoreContractTests.testCommandReplyBeforeAndAfterAwait(store)
            } finally {
                store.close()
            }
        }

        test("contract: listActiveAgentIds and multi-agent isolation") { redis ->
            val clock = AtomicLong(4_000_000L)
            val store = RedisTurnStore(
                RedisTurnStoreConfig(uri = redis.uri, keyPrefix = uniquePrefix(), leaseTtlMs = 5_000L, claimTtlMs = 10_000L),
                nowMs = clock::get,
            )
            try {
                TurnStoreContractTests.testListActiveAgentIdsAndMultiAgentIsolation(store) { delta -> clock.addAndGet(delta) }
            } finally {
                store.close()
            }
        }

        test("redis-specific: TurnState round-trip after Lua cjson mutations and exact cluster hash-tag key layout") { redis ->
            val prefix = uniquePrefix()
            val agent = AgentId(77)
            val turnId = "turn-lua-roundtrip"
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = prefix))
            val rawClient = RedisClient.create(redis.uri)
            val rawConn = rawClient.connect()
            try {
                val sync = rawConn.sync()
                store.startTurn(agent, turnId, TurnState.RequestLlm.Streaming(epoch = 11L, latestIndex = 42))

                // Verify key layout matches specification
                assertEquals(1L, sync.exists("$prefix:{77}:turn"))
                assertNotNull(sync.zscore("$prefix:watchdog:active_turns", "77"))

                // 1. luaOpenStreaming mutates state_json via cjson
                val flowId = store.openStreaming(agent, turnId, epoch = 12L, latestIndex = 43, TurnStreamingType.Reasoning)
                store.appendStreamChunk(agent, turnId, flowId, "chunk-1")
                assertEquals(1L, sync.exists("$prefix:{77}:stream:$flowId"))
                val afterOpen = store.getTurnState(agent)
                assertEquals(
                    TurnState.RequestLlm.Streaming(
                        epoch = 12L,
                        latestIndex = 43,
                        streamingType = TurnStreamingType.Reasoning,
                        flowId = flowId,
                    ),
                    afterOpen,
                )
                assertEquals(afterOpen, store.checkTurn(agent, turnId))

                // 2. luaEnqueueControl (steer) mutates state_json via cjson & deletes old stream key
                store.enqueueControl(
                    agent,
                    TurnControl.Steer(
                        commandId = "cmd-steer-lua",
                        targetEpoch = 12L,
                        events = listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))),
                    ),
                    TurnControlInterruptMode.Steer,
                )
                assertEquals(1L, sync.exists("$prefix:{77}:controls"))
                assertEquals(0L, sync.exists("$prefix:{77}:stream:$flowId"))
                assertEquals(TurnState.RequestLlm.Steered(epoch = 12L, latestIndex = 43), store.getTurnState(agent))

                // 3. luaEnqueueControl (cancel) mutates state_json via cjson
                store.enqueueControl(agent, TurnControl.ClearPending("cmd-cancel-lua"), TurnControlInterruptMode.Cancel)
                assertEquals(TurnState.RequestLlm.Cancelling(epoch = 12L, latestIndex = 43), store.getTurnState(agent))

                store.finishTurn(agent, turnId, force = true)
                store.clearControls(agent)

                // 4. luaSignalCancel from ExecuteTool.Executing and Compacting.Running
                store.startTurn(agent, "turn-exec", TurnState.ExecuteTool.Executing(epoch = 13L, latestIndex = 44))
                assertTrue(store.signalCancel(agent))
                assertEquals(TurnState.ExecuteTool.Cancelling(epoch = 13L, latestIndex = 44), store.getTurnState(agent))
                store.finishTurn(agent, "turn-exec", force = false)

                store.startTurn(agent, "turn-compact", TurnState.Compacting.Running(epoch = 14L, latestIndex = 45))
                assertTrue(store.signalCancel(agent))
                assertEquals(TurnState.Compacting.Cancelling(epoch = 14L, latestIndex = 45), store.getTurnState(agent))
                store.finishTurn(agent, "turn-compact", force = false)

                // 5. Command reply key layout
                store.publishCommandReply("cmd-key-check", TurnControlReply(ok = true, newEpoch = 14L, latestIndex = 45))
                assertEquals(1L, sync.exists("$prefix:cmd_reply_val:cmd-key-check"))
            } finally {
                rawConn.close()
                rawClient.shutdown()
                store.close()
            }
        }

        test("redis-specific: EVALSHA transparently recovers after SCRIPT FLUSH (NOSCRIPT)") { redis ->
            val prefix = uniquePrefix()
            val agent = AgentId(88)
            val store = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = prefix))
            val rawClient = RedisClient.create(redis.uri)
            val rawConn = rawClient.connect()
            try {
                store.startTurn(agent, "turn-noscript", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))

                // Flush Redis script cache to force NOSCRIPT on every subsequent EVALSHA
                rawConn.sync().scriptFlush()

                store.heartbeatTurn(agent, "turn-noscript")
                val flowId = store.openStreaming(agent, "turn-noscript", epoch = 1L, latestIndex = 1, TurnStreamingType.AssistantMessage)
                rawConn.sync().scriptFlush()

                store.appendStreamChunk(agent, "turn-noscript", flowId, "after-flush")
                store.enqueueControl(agent, TurnControl.Resume("r-1", targetEpoch = 1L), TurnControlInterruptMode.None)
                rawConn.sync().scriptFlush()

                val pruned = store.pruneControls(agent, maxEpoch = 1L)
                assertEquals(1, pruned.size)
                store.finishTurn(agent, "turn-noscript", force = false)
                assertEquals(TurnState.NotActive, store.getTurnState(agent))
            } finally {
                rawConn.close()
                rawClient.shutdown()
                store.close()
            }
        }

        test("redis-specific: cross-instance Pub/Sub reactivity and closed store rejects calls") { redis ->
            val prefix = uniquePrefix()
            val agent = AgentId(99)
            val writer = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = prefix, streamReadBlockMs = 150L))
            val observer = RedisTurnStore(RedisTurnStoreConfig(uri = redis.uri, keyPrefix = prefix, streamReadBlockMs = 150L))
            try {
                coroutineScope {
                    val sawInitialIdle = CompletableDeferred<Unit>()
                    val sawStreaming = CompletableDeferred<String>()
                    val sawNotActive = CompletableDeferred<Unit>()
                    val stateJob = launch {
                        observer.subscribeTurnState(agent).collect { state ->
                            when {
                                state == TurnState.NotActive && !sawInitialIdle.isCompleted -> sawInitialIdle.complete(Unit)
                                state is TurnState.RequestLlm.Streaming && state.flowId != null -> sawStreaming.complete(state.flowId!!)
                                state == TurnState.NotActive && sawStreaming.isCompleted -> sawNotActive.complete(Unit)
                            }
                        }
                    }

                    try {
                        withTimeout(5.seconds) { sawInitialIdle.await() }
                        writer.startTurn(agent, "turn-x", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
                        val flowId = writer.openStreaming(agent, "turn-x", epoch = 1L, latestIndex = 0, TurnStreamingType.AssistantMessage)
                        assertEquals(flowId, withTimeout(5.seconds) { sawStreaming.await() })

                        writer.appendStreamChunk(agent, "turn-x", flowId, "cross-")
                        val gotFirstChunk = CompletableDeferred<Unit>()
                        val chunkCollector = async {
                            val chunks = mutableListOf<String>()
                            observer.subscribeStreamChunks(agent, flowId).collect { chunk ->
                                chunks.add(chunk)
                                gotFirstChunk.complete(Unit)
                            }
                            chunks
                        }
                        withTimeout(5.seconds) { gotFirstChunk.await() }
                        writer.appendStreamChunk(agent, "turn-x", flowId, "instance")
                        delay(50L)

                        writer.finishTurn(agent, "turn-x", force = false)
                        withTimeout(5.seconds) { sawNotActive.await() }
                        val collected = withTimeout(5.seconds) { chunkCollector.await() }
                        assertEquals(listOf("cross-", "instance"), collected)

                        // Cross-instance command reply
                        val replyWaiter = async { observer.awaitCommandReply("cmd-x", timeoutMs = 5_000L) }
                        delay(50L)
                        val expectedReply = TurnControlReply(ok = true, newEpoch = 2L, latestIndex = 7)
                        writer.publishCommandReply("cmd-x", expectedReply)
                        assertEquals(expectedReply, withTimeout(5.seconds) { replyWaiter.await() })
                    } finally {
                        stateJob.cancel()
                    }
                }
            } finally {
                observer.close()
                writer.close()
            }

            // Idempotent close & rejection after close
            writer.close()
            assertFailsWith<IllegalStateException> { writer.getTurnState(agent) }
            assertFailsWith<IllegalStateException> { writer.listActiveAgentIds() }
        }

        test("redis-specific: borrowed SharedRedisClient is shared across RedisStreamService and RedisTurnStore without premature shutdown") { redis ->
            val streamPrefix = "kodex:shared-stream:${UUID.randomUUID()}:"
            val turnPrefix = uniquePrefix()
            val agent = AgentId(101)
            val sharedClient = SharedRedisClient.open(RedisConnectionConfig(uri = redis.uri))
            try {
                val streamService = RedisStreamService(client = sharedClient, keyPrefix = streamPrefix)
                val turnStore = RedisTurnStore(client = sharedClient, keyPrefix = turnPrefix)
                try {
                    val entryId = streamService.append("shared-key", "hello".encodeToByteArray())
                    assertEquals("hello", streamService.latest("shared-key")?.payload?.decodeToString())
                    assertTrue(entryId.isNotBlank())

                    turnStore.startTurn(agent, "turn-shared", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
                    assertTrue(turnStore.getTurnState(agent).isActive)
                    turnStore.finishTurn(agent, "turn-shared", force = false)
                } finally {
                    turnStore.close()
                }

                // Closing borrowed TurnStore must NOT shut down the shared client or break RedisStreamService.
                assertFalse(sharedClient.isClosed)
                assertTrue(streamService.exists("shared-key"))
                streamService.close()
                assertFalse(sharedClient.isClosed)
            } finally {
                sharedClient.close()
            }
            assertTrue(sharedClient.isClosed)
        }

        test("redis-specific: concurrent Pub/Sub subscriptions multiplex over a single connection and ref-count unsubscribe cleanly") { redis ->
            val prefix = uniquePrefix()
            val sharedClient = SharedRedisClient.open(RedisConnectionConfig(uri = redis.uri))
            try {
                val store = RedisTurnStore(client = sharedClient, keyPrefix = prefix)
                val multiplexed = store as MultiplexedRedisTurnStore
                try {
                    val agentA = AgentId(301)
                    val agentB = AgentId(302)
                    store.startTurn(agentA, "turn-mux", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
                    val flowId = store.openStreaming(agentA, "turn-mux", epoch = 1L, latestIndex = 0, TurnStreamingType.AssistantMessage)

                    coroutineScope {
                        val readyBarriers = (0 until 12).map { CompletableDeferred<Unit>() }
                        val stateJobs = (0 until 6).map { idx ->
                            val target = if (idx < 4) agentA else agentB
                            launch {
                                store.subscribeTurnState(target).collect {
                                    readyBarriers[idx].complete(Unit)
                                }
                            }
                        }
                        val controlJobs = (0 until 4).map { idx ->
                            val target = if (idx < 2) agentA else agentB
                            launch {
                                store.subscribeControls(target).collect {
                                    readyBarriers[6 + idx].complete(Unit)
                                }
                            }
                        }
                        val streamJobs = (0 until 2).map { idx ->
                            launch {
                                readyBarriers[10 + idx].complete(Unit)
                                store.subscribeStreamChunks(agentA, flowId).collect {}
                            }
                        }
                        val replyWaiter1 = async { store.awaitCommandReply("mux-cmd-1", timeoutMs = 10_000L) }
                        val replyWaiter2 = async { store.awaitCommandReply("mux-cmd-1", timeoutMs = 10_000L) }

                        withTimeout(5.seconds) {
                            readyBarriers.forEach { it.await() }
                        }
                        delay(50L)

                        // All concurrent subscriptions share ONE single Pub/Sub connection!
                        assertEquals(1, multiplexed.activePubSubConnectionCount)
                        assertTrue(multiplexed.activeSubscribedChannelCount >= 5)
                        assertTrue(multiplexed.activeLocalSubscriberCount >= 12)

                        // Verify via Redis CLIENT LIST TYPE pubsub that only 1 pubsub connection exists on this client!
                        sharedClient.connectStrings().use { inspectConn ->
                            val clientList = inspectConn.sync().clientList()
                            val pubSubSockets = clientList.lineSequence()
                                .filter { it.isNotBlank() && it.contains("sub=") }
                                .count { line ->
                                    val subCount = line.substringAfter("sub=", "0").substringBefore(' ').toIntOrNull() ?: 0
                                    subCount > 0
                                }
                            assertEquals(1, pubSubSockets, "Expected exactly 1 Redis Pub/Sub socket, saw:\n$clientList")
                        }

                        // Cancel 2 of the 4 state subscribers on agentA: remaining 2 must STILL receive updates!
                        stateJobs[0].cancel()
                        stateJobs[1].cancel()
                        delay(30L)
                        assertEquals(1, multiplexed.activePubSubConnectionCount)

                        // Both reply waiters sharing mux-cmd-1 receive the single published reply!
                        val reply = TurnControlReply(ok = true, newEpoch = 3L, latestIndex = 9)
                        store.publishCommandReply("mux-cmd-1", reply)
                        assertEquals(reply, withTimeout(5.seconds) { replyWaiter1.await() })
                        assertEquals(reply, withTimeout(5.seconds) { replyWaiter2.await() })

                        // Finish turn -> streamJobs finish naturally
                        store.finishTurn(agentA, "turn-mux", force = false)
                        withTimeout(5.seconds) {
                            streamJobs.forEach { it.join() }
                        }

                        // Cancel remaining subscribers -> all Redis channels must be cleanly UNSUBSCRIBED!
                        stateJobs.forEach { it.cancel() }
                        controlJobs.forEach { it.cancel() }
                        withTimeout(5.seconds) {
                            stateJobs.forEach { it.join() }
                            controlJobs.forEach { it.join() }
                        }
                    }

                    assertEquals(0, multiplexed.activeSubscribedChannelCount)
                    assertEquals(0, multiplexed.activeLocalSubscriberCount)
                    assertEquals(1, multiplexed.activePubSubConnectionCount)
                } finally {
                    store.close()
                }
                assertEquals(0, multiplexed.activePubSubConnectionCount)
            } finally {
                sharedClient.close()
            }
        }
    }
}
