package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.shellclient.renderedBytes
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

val environmentTerminalStoreBufferTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Redis retains a 256 KiB UTF-8-aligned head and tail, paginates exact omission, and enforces idempotency/409/403/410") {
        SharedRedisClient.open(RedisConnectionConfig(uri = requireCloudTestRedis())).use { redis ->
            EnvironmentTerminalStore(redis, keyPrefix = "terminal-buffer:${UUID.randomUUID()}").use { store ->
                val env = EnvironmentId("buffer-device")
                val wrongEnv = EnvironmentId("other-device")
                val ref = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    command = "build",
                    cwd = "/work",
                    shell = "bash",
                ).ref
                val capacity = EnvironmentTerminalMaxRetainedBytes
                assertEquals(256 * 1024, capacity)
                val budget = capacity / 10
                val source = ByteArray(capacity + 32_000) { 'x'.code.toByte() }
                val rune = "界".encodeToByteArray()
                rune.copyInto(source, budget - 1)
                rune.copyInto(source, source.size - budget - 1)

                // Ownership check: wrong environment is forbidden (403).
                assertEquals(
                    TerminalHttpReportResult.Forbidden,
                    store.acceptHttpReport(ref, wrongEnv, 0uL, byteArrayOf(1), null),
                )

                // Offset ahead of current byte count returns 409 Conflict with expectedOffset.
                assertEquals(
                    TerminalHttpReportResult.Conflict(0uL),
                    store.acceptHttpReport(ref, env, 5uL, byteArrayOf(1), null),
                )

                // Split an HTTP report inside the first rune.
                val firstAcc = assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, 0uL, source.copyOfRange(0, budget + 1), null),
                )
                assertEquals((budget + 1).toULong(), firstAcc.acceptedOffset)
                // Idempotent duplicate retry at offset 0 does not double-append.
                val dupAcc = assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, 0uL, source.copyOfRange(0, budget + 1), null),
                )
                assertEquals((budget + 1).toULong(), dupAcc.acceptedOffset)

                val before = store.slice(ref)
                assertEquals((budget - 1).toULong(), before.nextOffset)
                assertEquals((budget + 1).toULong(), before.totalByteCount)

                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, (budget + 1).toULong(), source.copyOfRange(budget + 1, capacity), null),
                )
                assertEquals(capacity.toULong(), store.slice(ref).head.size.toULong())
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, capacity.toULong(), source.copyOfRange(capacity, source.size), null),
                )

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

                // Final exit report seals Exited; retrying with exitCode is idempotent 200; heartbeat without exitCode gets 410.
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = 7),
                )
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = 7),
                )
                assertEquals(
                    TerminalHttpReportResult.Gone,
                    store.acceptHttpReport(ref, env, source.size.toULong(), ByteArray(0), exitCode = null),
                )

                val followed = withTimeout(5.seconds) { store.followOutput(ref, 0u).toList() }
                assertEquals(source.size.toULong(), followed.last().slice.nextOffset)
                assertEquals(TerminalLifecycle.Exited(7), followed.last().lifecycle)
                val text = followed.joinToString("") { it.slice.renderedBytes().decodeToString() }
                assertTrue("${slice.omittedByteCount} bytes omitted" in text)
                assertFalse('\uFFFD' in text)
            }
        }
    }

    test("terminal outbox delivers exited and killed events across TTL, omits opted-out and rolled-back terminals, and enforces ZSET O(n) indexes") {
        SharedRedisClient.open(RedisConnectionConfig(uri = requireCloudTestRedis())).use { redis ->
            val keyPrefix = "terminal-outbox:${UUID.randomUUID()}"
            val env = EnvironmentId("kill-device")
            val agent = AgentId(7)
            val killedRefs: List<EnvironmentTerminalRef>
            val asyncExit: EnvironmentTerminalRef
            val rolledBack: EnvironmentTerminalRef
            val disabledNotify: EnvironmentTerminalRef
            val expiredAfterKill: EnvironmentTerminalRef
            val completed: EnvironmentTerminalRef

            EnvironmentTerminalStore(redis, keyPrefix, postTerminalRetention = 1.seconds).use { store ->
                killedRefs = (1..10).map {
                    store.createPendingRunning(
                        environmentId = env,
                        environmentName = "Device",
                        agentId = agent,
                        command = "job-$it",
                        cwd = "/work",
                    ).ref
                }
                asyncExit = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = agent,
                    command = "exit-job",
                    cwd = "/work",
                ).ref
                val silent = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = agent,
                    command = "silent",
                    cwd = "/work",
                    notifyOnExit = false,
                ).ref
                disabledNotify = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = agent,
                    command = "disabled-later",
                    cwd = "/work",
                    notifyOnExit = true,
                ).ref
                store.disableExitNotification(disabledNotify)

                rolledBack = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = agent,
                    command = "rollback",
                    cwd = "/work",
                ).ref
                store.rollbackSpawn(rolledBack, env, agent)
                assertNull(store.get(rolledBack))

                val missing = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = AgentId(404),
                    command = "missing-agent",
                    cwd = "/work",
                ).ref
                completed = store.createPendingRunning(
                    environmentId = env,
                    environmentName = "Device",
                    agentId = AgentId(8),
                    command = "completed-agent",
                    cwd = "/work",
                ).ref

                assertTrue(store.isTerminalRunning(asyncExit, env, agent))
                assertFalse(store.isTerminalRunning(asyncExit, env, AgentId(8)))

                for (ref in listOf(asyncExit, silent, disabledNotify, missing, completed)) {
                    assertIs<TerminalHttpReportResult.Accepted>(
                        store.acceptHttpReport(ref, env, 0uL, ByteArray(0), exitCode = 13),
                    )
                }
                assertFalse(store.isTerminalRunning(asyncExit, env, agent))

                for (ref in killedRefs) {
                    val killed = assertNotNull(store.markKilled(ref))
                    assertEquals(TerminalLifecycle.Killed, killed.lifecycle)
                    // Subsequent HTTP report receives 410 Gone immediately.
                    assertEquals(
                        TerminalHttpReportResult.Gone,
                        store.acceptHttpReport(ref, env, 0uL, "stale".encodeToByteArray(), null),
                    )
                }
                // ZSET listing by session returns only agent 7's non-rolled-back terminals.
                val listed = store.list(agentId = agent)
                assertFalse(listed.any { it.ref == rolledBack })
                assertTrue(listed.all { it.agentId == agent })

                expiredAfterKill = killedRefs.first()
                withTimeout(5.seconds) {
                    while (store.get(expiredAfterKill) != null) delay(20.milliseconds)
                }
                assertNull(store.markKilled(expiredAfterKill))
                assertFalse(store.markStdinClosed(expiredAfterKill))
            }

            EnvironmentTerminalStore(redis, keyPrefix).use { reopened ->
                val mailbox = InMemoryTurnStore()
                var failOnce = true
                val turns = object : TurnStore by mailbox {
                    override suspend fun enqueueControl(
                        agentId: AgentId,
                        control: TurnControl,
                        deduplicationScope: io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope,
                    ): io.github.stream29.kodex.agentturn.contract.ControlAdmission {
                        val result = mailbox.enqueueControl(agentId, control, deduplicationScope)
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
                // 10 killed + 1 asyncExit + 1 missing + 1 completed = 13 outbox entries; 1 fails first try -> 12 delivered first pass, 1 second pass.
                assertEquals(12, reopened.deliverPendingTerminalEvents(submission))
                assertEquals(1, reopened.deliverPendingTerminalEvents(submission))
                assertEquals(0, reopened.deliverPendingTerminalEvents(submission))
                val commands = mailbox.listControlsWithVersion(agent).commands
                val received = commands.map { queued ->
                    val control = assertIs<TurnControl.Steer>(queued)
                    val event = assertIs<StableTerminalExitedEvent>(control.events.single())
                    assertEquals("terminal-exit:${event.terminalId?.value}", control.commandId)
                    event
                }
                assertEquals(11, received.size)
                assertEquals((killedRefs + asyncExit).toSet(), received.map { it.terminalId }.toSet())
                val exit = received.single { it.terminalId == asyncExit }
                assertEquals(StableTerminalExitedEvent.Status.Exited, exit.status)
                assertEquals(13, exit.exitCode)
                assertTrue(received.filter { it.terminalId != asyncExit }.all {
                    it.status == StableTerminalExitedEvent.Status.Killed && it.exitCode == null
                })
                // Completed subagent still receives terminal exit notices; missing owners do not.
                val completedControl = assertIs<TurnControl.Steer>(mailbox.listControlsWithVersion(AgentId(8)).commands.single())
                assertEquals("terminal-exit:${completed.value}", completedControl.commandId)
                val completedEvent = assertIs<StableTerminalExitedEvent>(completedControl.events.single())
                assertEquals(completed, completedEvent.terminalId)
                assertEquals(StableTerminalExitedEvent.Status.Exited, completedEvent.status)
                assertEquals(13, completedEvent.exitCode)
                assertTrue(mailbox.listControlsWithVersion(AgentId(404)).commands.isEmpty())
            }
        }
    }
}

private suspend fun EnvironmentTerminalStore.slice(ref: EnvironmentTerminalRef, offset: ULong = 0u, limit: UInt = UInt.MAX_VALUE) =
    assertIs<ReadTerminalResult.Chunk>(readOutput(ref, offset, limit)).slice
