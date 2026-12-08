package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpHotStateBackingControlTest {
    @Test
    fun inMemoryControlsAndWatchdog() = runTest { exercise(InMemoryAcpHotStateBacking()) }

    @Test
    fun recentIdsExpireIndependentlyOfLaterCommands() = runTest {
        var now = 0L
        val backing = InMemoryAcpHotStateBacking { now }
        val sid = AcpSessionId(1)
        val first = AcpControl.Resume("one", 0)
        val second = AcpControl.Resume("two", 0)
        val day = 86_400_000L
        assertFalse(backing.enqueueControl(sid, first))
        assertTrue(backing.claimControlForSend(sid, backing.peekControl(sid)!!.raw, "turn", "bridge"))
        now = 2 * day
        assertTrue(backing.enqueueControl(sid, first)) // A live fence does not expire.
        assertTrue(backing.clearInflightControl(sid, first.commandId))
        now += day - 1
        assertTrue(backing.enqueueControl(sid, first))
        assertFalse(backing.enqueueControl(sid, second))
        assertEquals(1, backing.clearControls(sid))
        now++
        assertFalse(backing.enqueueControl(sid, first))
        assertTrue(backing.enqueueControl(sid, second))
    }

    @Test
    fun redisControlsAndWatchdog() = runTest {
        val uri = System.getenv("KODEX_TEST_REDIS_URI")
            ?: error("KODEX_TEST_REDIS_URI must point to an isolated Redis for ACP integration tests.")
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            val prefix = "test:acp:${UUID.randomUUID()}"
            try {
                RedisAcpHotStateBacking(client, prefix).use { exercise(it) }
                client.connectStrings().use { connection ->
                    val commands = connection.async()
                    val recent = "$prefix:{1}:recent_commands"
                    assertTrue(commands.pttl(recent).await() in 1..86_400_000L)
                    assertEquals(setOf("one", "two", "three"), commands.zrange(recent, 0, -1).await().toSet())
                }
            } finally {
                client.connectStrings().use { connection ->
                    connection.async().del(
                        "$prefix:{1}:controls", "$prefix:{1}:schedule-receipts", "$prefix:{1}:recent_commands",
                        "$prefix:{1}:inflight_control", "$prefix:{1}:state-v2", "$prefix:watchdog:sessions",
                    ).await()
                }
            }
        }
    }

    private suspend fun exercise(backing: AcpHotStateBacking) {
        val sid = AcpSessionId(1)
        val prompt = AcpControl.Prompt("one", listOf(AcpPromptPart.Text("hello")), 1)
        val scheduled = AcpControl.SchedulePrompt("two", "receipt", 42, listOf(AcpPromptPart.Text("timer")), 2)
        val resume = AcpControl.Resume("three", 3)
        backing.commitState(sid, AcpHotSnapshot(latestSeq = 42))
        assertFalse(backing.enqueueControl(sid, prompt))
        assertTrue(backing.enqueueControl(sid, prompt.copy(createdAtMs = 99)))
        assertFalse(backing.enqueueScheduleControl(sid, "receipt", scheduled))
        assertTrue(backing.enqueueScheduleControl(sid, "receipt", scheduled.copy(commandId = "another")))
        assertFalse(backing.enqueueControl(sid, resume))
        assertEquals(listOf(prompt, scheduled, resume), backing.listControls(sid).map { it.control })
        val head = backing.peekControl(sid)!!
        assertFalse(backing.claimControlForSend(sid, head.raw + " ", "turn", "bridge"))
        assertFalse(backing.claimControlForSend(sid, backing.listControls(sid)[1].raw, "turn", "bridge"))
        assertTrue(backing.claimControlForSend(sid, head.raw, "turn", "bridge"))
        assertEquals(AcpInflightControl(head, "turn", "bridge", afterSeq = 42), backing.getInflightControl(sid))
        val catalog = backing.readCatalogHotStates(listOf(sid)).getValue(sid)
        assertEquals(1, catalog.queueSize)
        assertEquals(listOf("one", "two"), catalog.pendingInputs.map { it.messageId })
        assertTrue(backing.enqueueControl(sid, prompt.copy(createdAtMs = 99)))
        assertFalse(backing.claimControlForSend(sid, backing.peekControl(sid)!!.raw, "later-turn", "bridge"))
        assertFalse(backing.clearInflightControl(sid, "wrong-command"))
        assertEquals(2, backing.clearControls(sid))
        assertEquals(AcpInflightControl(head, "turn", "bridge", afterSeq = 42), backing.getInflightControl(sid))
        assertTrue(backing.clearInflightControl(sid, prompt.commandId))
        assertNull(backing.peekControl(sid))
        assertNull(backing.getInflightControl(sid))
        assertTrue(backing.enqueueScheduleControl(sid, "receipt", scheduled))
        assertTrue(backing.enqueueControl(sid, prompt)) // The acked ID survives the queue and fence.
        assertFalse(backing.enqueueControl(sid, prompt.copy(commandId = "fresh")))
        val state = backing.readCatalogHotStates(listOf(sid)).getValue(sid)
        assertEquals(1, state.queueSize)
        assertEquals("fresh", state.pendingInputs.single().messageId)
        coroutineScope {
            val results = List(50) { async { backing.enqueueControl(sid, resume.copy(commandId = "new-resume")) } }.awaitAll()
            assertEquals(1, results.count { !it })
        }
        val resumeState = backing.readCatalogHotStates(listOf(sid)).getValue(sid)
        assertEquals(1, resumeState.queueSize)
        assertEquals(listOf("fresh"), resumeState.pendingInputs.map { it.messageId })

        val ids = listOf(AcpSessionId(2), AcpSessionId(10), AcpSessionId(3))
        backing.scheduleWatchdog(ids[0], 100)
        backing.scheduleWatchdog(ids[1], 100)
        backing.scheduleWatchdog(ids[2], 200)
        assertEquals(listOf(ids[1]), backing.claimDueWatchdog(100, 1))
        backing.rescheduleWatchdogBatch(listOf(ids[0], ids[2]), 150)
        backing.scheduleWatchdog(ids[0], 100, onlyIfAbsent = true)
        assertTrue(backing.claimDueWatchdog(149, 10).isEmpty())
        backing.removeWatchdog(ids[2])
        assertEquals(listOf(ids[0]), backing.claimDueWatchdog(150, 10))
        assertTrue(backing.claimDueWatchdog(1000, 10).isEmpty())
    }

}
