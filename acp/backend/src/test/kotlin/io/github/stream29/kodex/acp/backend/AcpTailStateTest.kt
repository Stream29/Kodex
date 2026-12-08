package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpTailStateTest {
    @Test
    fun boundariesAndPendingAskAreDerivedAtRequestedSequence() = runTest {
        val store = InMemoryAcpStore()
        val client = store.upsertClientConfig("client", "Client", "env", "cmd", emptyList(), emptyMap())
        val id = store.createSession(client, "external", "/", "test").sessionId
        assertEquals(AcpTailState(), store.deriveTailState(id))
        store.appendCommit(id, AcpCommitType.UserMessage, """{"submit_command_id":"old"}""")
        repeat(40) { store.appendCommit(id, AcpCommitType.Error, """{"interrupted":true}""") }
        assertTrue(store.deriveTailState(id).interrupted)
        store.appendCommit(id, AcpCommitType.Stopped, """{"reason":"user_stop"}""")
        assertTrue(store.deriveTailState(id).stopped)
        assertTrue(store.deriveTailStatesBatch(mapOf(id to 40)).getValue(id).interrupted)
        for (view in AcpReadView.entries) {
            assertTrue(store.readEvents(id, view = view).records.any { it.type == AcpCommitType.Stopped })
        }
        val ask = AcpAskUserEntry(
            1, AcpAskUserArgs(listOf(AcpAskUserQuestion("choice", "Choice", "Continue?"))),
            source = AcpAskUserSource.KodexAsk, createdAt = Instant.fromEpochMilliseconds(0),
        )
        store.appendCommit(id, AcpCommitType.AskUserSnapshot,
            AcpContractJson.encodeToString(AcpAskLedger.serializer(), AcpAskLedger(listOf(ask))))
        assertEquals(AcpTailState(pendingAsk = ask), store.deriveTailState(id))
        store.appendCommit(id, AcpCommitType.AskUserSnapshot,
            AcpContractJson.encodeToString(AcpAskLedger.serializer(), AcpAskLedger(emptyList())))
        assertTrue(store.deriveTailState(id).stopped)
        store.appendCommit(id, AcpCommitType.UserMessage, "{}")
        store.appendCommit(id, AcpCommitType.Error, """{"schedule_id":"s"}""")
        assertTrue(store.deriveTailState(id).interrupted)
        store.appendCommit(id, AcpCommitType.TurnFinished, "{}")
        assertEquals(AcpTailState(), store.deriveTailState(id))
    }
}
