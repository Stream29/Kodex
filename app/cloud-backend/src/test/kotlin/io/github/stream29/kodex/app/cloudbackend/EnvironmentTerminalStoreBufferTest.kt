package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.truncateUnifiedExecOutputToTokenBudget
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val bufferTestRedis = System.getenv("KODEX_TEST_CLOUD_REDIS_URI") ?: System.getenv("KODEX_TEST_REDIS_URI")

val environmentTerminalStoreBufferTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (bufferTestRedis == null) TestConfig.disable() else TestConfig,
) {
    for ((maxOutputTokens, retainedBytesPerEnd, omittedBytes) in listOf(
        Triple(100_000L, 104_857, 1_290_304uL),
        Triple(UnifiedExecDefaultMaxOutputTokens, 20_000, 1_460_018uL),
    )) {
        test("running terminal registration preserves pre-yield head and tail with a $maxOutputTokens-token budget") {
            val source = ("T21C_HEAD" + "x".repeat(1_500_000) + "T21C_TAIL").encodeToByteArray()
            val totalBytes = source.size.toULong()
            val out = initialYieldReply(source, maxOutputTokens)

            SharedRedisClient.open(RedisConnectionConfig(uri = checkNotNull(bufferTestRedis))).use { redis ->
                EnvironmentTerminalStore(redis, keyPrefix = "terminal-buffer:${UUID.randomUUID()}").use { store ->
                    val summary = store.registerInitialYield(out)
                    assertEquals(EnvironmentTerminalStatus.Running, summary.status)
                    assertEquals(totalBytes, summary.totalByteCount)
                    val slice = store.slice(summary.ref)
                    assertEquals(retainedBytesPerEnd, slice.head.size)
                    assertEquals(retainedBytesPerEnd, slice.tail.size)
                    assertContentEquals(source.copyOfRange(0, retainedBytesPerEnd), slice.head)
                    assertContentEquals(source.copyOfRange(source.size - retainedBytesPerEnd, source.size), slice.tail)
                    assertEquals(omittedBytes, slice.omittedByteCount)
                    assertEquals(0uL, slice.offset)
                    assertEquals(totalBytes, slice.totalByteCount)
                    assertEquals(totalBytes, slice.nextOffset)
                    assertEquals(slice.nextOffset - slice.offset, slice.retainedByteCount + slice.omittedByteCount)
                }
            }
        }
    }

    test("pre-yield retention counts split UTF-8 bytes as omitted, not replacement characters") {
        val source = ("T21C_HEAD" + "x".repeat(1_500_000) + "T21C_TAIL").encodeToByteArray()
        val rune = "界".encodeToByteArray()
        rune.copyInto(source, 104_856)
        rune.copyInto(source, source.size - 104_858)
        val out = initialYieldReply(source, maxOutputTokens = 100_000L)

        SharedRedisClient.open(RedisConnectionConfig(uri = checkNotNull(bufferTestRedis))).use { redis ->
            EnvironmentTerminalStore(redis, keyPrefix = "terminal-buffer:${UUID.randomUUID()}").use { store ->
                val slice = store.slice(store.registerInitialYield(out).ref)
                assertContentEquals(source.copyOfRange(0, 104_856), slice.head)
                assertContentEquals(source.copyOfRange(source.size - 104_855, source.size), slice.tail)
                assertEquals(1_290_307uL, slice.omittedByteCount)
                assertEquals(out.totalBytes, slice.nextOffset)
                assertEquals(slice.nextOffset - slice.offset, slice.retainedByteCount + slice.omittedByteCount)
            }
        }
    }

    test("Redis retains a UTF-8-aligned head and tail and paginates the exact omission") {
        SharedRedisClient.open(RedisConnectionConfig(uri = checkNotNull(bufferTestRedis))).use { redis ->
            EnvironmentTerminalStore(redis, keyPrefix = "terminal-buffer:${UUID.randomUUID()}").use { store ->
                val env = EnvironmentId("buffer-device")
                val generation = ConnectionGeneration(1)
                val ref = store.register(registration(env, generation, 1)).ref
                val capacity = EnvironmentTerminalMaxRetainedBytes
                val budget = capacity / 10
                val source = ByteArray(capacity + 32_000) { 'x'.code.toByte() }
                val rune = "界".encodeToByteArray()
                rune.copyInto(source, budget - 1)
                rune.copyInto(source, source.size - budget - 1)

                // Also split a wire frame inside the first rune.
                store.recordOutputPush(env, generation, 1, "nonce-1", 0u, source.copyOfRange(0, budget + 1))
                val before = store.slice(ref)
                assertEquals((budget - 1).toULong(), before.nextOffset)
                assertEquals((budget + 1).toULong(), before.totalByteCount)
                store.recordOutputPush(env, generation, 1, "nonce-1", (budget + 1).toULong(), source.copyOfRange(budget + 1, capacity))
                assertEquals(capacity.toULong(), store.slice(ref).head.size.toULong())
                store.recordOutputPush(env, generation, 1, "nonce-1", capacity.toULong(), source.copyOfRange(capacity, source.size))

                val headEnd = budget - 1
                val tailStart = source.size - budget + 2
                val slice = store.slice(ref)
                assertContentEquals(source.copyOfRange(0, headEnd), slice.head)
                assertContentEquals(source.copyOfRange(tailStart, source.size), slice.tail)
                assertEquals((tailStart - headEnd).toULong(), slice.omittedByteCount)
                assertEquals(source.size.toULong(), slice.nextOffset)
                assertEquals(slice, store.slice(ref))
                assertEquals(0uL, store.slice(ref, 0u, headEnd.toUInt()).omittedByteCount)
                val gapPage = store.slice(ref, (headEnd + 7).toULong(), 4u)
                assertEquals((tailStart - headEnd - 7).toULong(), gapPage.omittedByteCount)
                assertEquals((tailStart + 4).toULong(), gapPage.nextOffset)
                assertEquals("xxxx", gapPage.tail.decodeToString(throwOnInvalidSequence = true))
                store.markExitedByRef(ref, 7)
                val followed = withTimeout(5.seconds) { store.followOutput(ref, 0u).toList() }
                assertEquals(source.size.toULong(), followed.last().nextOffset)
                assertEquals(7, followed.last().exitCode)
                val text = followed.joinToString("") { it.text }
                assertTrue("${slice.omittedByteCount} bytes omitted" in text)
                assertFalse('\uFFFD' in text)
            }
        }
    }

    test("terminal outbox retries first asynchronous outcomes after TTL, but omits synchronous and opted-out terminals") {
        SharedRedisClient.open(RedisConnectionConfig(uri = checkNotNull(bufferTestRedis))).use { redis ->
            val keyPrefix = "terminal-outbox:${UUID.randomUUID()}"
            val env = EnvironmentId("disconnect-device")
            val old = ConnectionGeneration(1)
            val next = ConnectionGeneration(2)
            val agent = AgentId(7)
            val refs: List<EnvironmentTerminalRef>
            val exited: EnvironmentTerminalRef
            val late: EnvironmentTerminalRef
            val asyncExit: EnvironmentTerminalRef
            EnvironmentTerminalStore(redis, keyPrefix, postTerminalRetention = 1.seconds).use { store ->
                refs = (1..48).map { store.register(registration(env, old, it, agent)).ref }
                store.markExited(env, old, 49, "nonce-49", 13)
                exited = store.register(registration(env, old, 49, agent)).ref
                assertEquals(13, store.get(exited)?.exitCode)
                val unrelated = store.register(registration(env, next, 1, agent)).ref
                asyncExit = store.register(registration(env, next, 2, agent)).ref
                val silent = store.register(registration(env, next, 3, agent).copy(notifyOnExit = false)).ref
                val missing = store.register(registration(env, next, 4, AgentId(404))).ref
                val completed = store.register(registration(env, next, 5, AgentId(8))).ref
                for (ref in listOf(asyncExit, silent, missing, completed)) store.markExitedByRef(ref, 13)
                store.register(registration(env, next, 0, agent).copy(alreadyExited = true, exitCode = 0))
                assertTrue(store.hasLiveTerminalForHost(agent, env, old))
                assertFalse(store.hasLiveTerminalForHost(AgentId(8), env, old))
                store.onConnectionDisconnected(env, old, DisconnectReason.SocketClosed)
                assertFalse(store.hasLiveTerminalForHost(agent, env, old))
                assertTrue(store.hasLiveTerminalForHost(agent, env, next))
                store.recordOutputPush(env, old, 1, "nonce-1", 0u, "stale".encodeToByteArray())
                store.markExited(env, old, 1, "nonce-1", 55)
                store.markExitedByRef(refs.first(), 56)
                for (ref in refs) {
                    val summary = assertNotNull(store.get(ref))
                    assertEquals(EnvironmentTerminalStatus.Disconnected, summary.status)
                    assertNull(summary.exitCode)
                    assertEquals(0uL, summary.totalByteCount)
                }
                assertEquals(EnvironmentTerminalStatus.Running, store.get(unrelated)?.status)
                late = store.register(registration(env, old, 50, agent)).ref
                assertEquals(EnvironmentTerminalStatus.Disconnected, store.get(late)?.status)
                withTimeout(5.seconds) {
                    while (store.get(late) != null) delay(20.milliseconds)
                }
                assertNull(store.markExitedByRef(late, 57))
                assertNull(store.markStdinClosed(late))
            }
            EnvironmentTerminalStore(redis, keyPrefix).use { reopened ->
                val mailbox = InMemoryTurnStore()
                var failOnce = true
                val turns = object : TurnStore by mailbox {
                    override suspend fun enqueueControl(agentId: AgentId, control: TurnControl): io.github.stream29.kodex.agentturn.contract.ControlAdmission {
                        val result = mailbox.enqueueControl(agentId, control)
                        if (control.commandId == "terminal-exit:${asyncExit.value}" && failOnce) {
                            failOnce = false
                            error("Simulated loss of acknowledgement after mailbox admission")
                        }
                        return result
                    }
                }
                val agents = object : AgentReadService {
                    override suspend fun getAgentRecord(agentId: AgentId) = when (agentId.value) {
                        7 -> StoredAgent(agent, agent, null, completed = false)
                        8 -> StoredAgent(agentId, agent, agent, completed = true)
                        else -> null
                    }
                    override suspend fun getAgentCwd(agentId: AgentId) = null
                    override suspend fun getAgentStorage(agentId: AgentId) = null
                }
                val submission = AgentControlSubmission(agents, turns)
                assertEquals(50, reopened.deliverPendingTerminalEvents(submission))
                assertEquals(1, reopened.deliverPendingTerminalEvents(submission))
                assertEquals(0, reopened.deliverPendingTerminalEvents(submission))
                val commands = mailbox.listControlsWithVersion(agent).commands
                val received = commands.map { queued ->
                    val control = assertIs<TurnControl.Steer>(queued)
                    val event = assertIs<StableTerminalExitedEvent>(control.events.single())
                    assertEquals("terminal-exit:${event.terminalId?.value}", control.commandId)
                    event
                }
                assertEquals(49, received.size)
                assertEquals((refs + asyncExit).toSet(), received.map { it.terminalId }.toSet())
                val exit = received.single { it.terminalId == asyncExit }
                assertEquals(StableTerminalExitedEvent.Status.Exited, exit.status)
                assertEquals(13, exit.exitCode)
                assertTrue(received.filter { it.terminalId != asyncExit }.all {
                    it.status == StableTerminalExitedEvent.Status.Disconnected && it.exitCode == null
                })
            }
        }
    }
}

private fun initialYieldReply(source: ByteArray, maxOutputTokens: Long): EnvironmentOperationResult.ShellOutput {
    val total = source.size.toULong()
    val daemonBytesPerEnd = EnvironmentTerminalMaxRetainedBytes / 10
    val daemonSlice = StdoutSlice(
        head = source.copyOfRange(0, daemonBytesPerEnd),
        tail = source.copyOfRange(source.size - daemonBytesPerEnd, source.size),
        omittedByteCount = total - (2 * daemonBytesPerEnd).toULong(),
        offset = 0uL,
        nextOffset = total,
        totalByteCount = total,
    )
    val truncated = daemonSlice.renderedBytes().decodeToString().truncateUnifiedExecOutputToTokenBudget(maxOutputTokens)
    return EnvironmentOperationResult.ShellOutput(
        sessionId = 1,
        registrationNonce = "nonce-1",
        output = truncated.text,
        exitCode = null,
        running = true,
        totalBytes = total,
        originalTokenCount = truncated.originalTokenCount,
    )
}

private suspend fun EnvironmentTerminalStore.registerInitialYield(out: EnvironmentOperationResult.ShellOutput) =
    register(
        registration(EnvironmentId("pre-yield-device"), ConnectionGeneration(1), checkNotNull(out.sessionId)).copy(
            registrationNonce = checkNotNull(out.registrationNonce),
            initialBytes = out.initialTerminalSourceBytes(),
            initialTotalByteCount = out.totalBytes,
        ),
    )

private fun registration(env: EnvironmentId, generation: ConnectionGeneration, id: Int, agent: AgentId? = null) =
    EnvironmentTerminalRegistration(env, "Device", generation, agent, id, "nonce-$id", command = "build", cwd = "/work")

private suspend fun EnvironmentTerminalStore.slice(ref: EnvironmentTerminalRef, offset: ULong = 0u, limit: UInt = UInt.MAX_VALUE) =
    assertIs<ReadTerminalResult.Chunk>(readOutput(ref, offset, limit)).slice
