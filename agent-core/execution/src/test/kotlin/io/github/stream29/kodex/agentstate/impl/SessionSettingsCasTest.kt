package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val sessionSettingsCasTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("conditional settings patch: equal distinct append, full-value mismatch, no-op, and binding rejection") {
        val storage = casStorage()
        val writtenAt = Instant.fromEpochSeconds(123)
        val original = storage.getCommitExact(1L, setOf(CommitType.SnapshotLlmSettings)).single()
        val old = storage.getSettingsAt(1L)
        val expect = old.copy()
        assertNotSame(old, expect)
        val update = old.copy(name = "renamed")
        assertEquals(2L, storage.patchIfEqual(expect, update, writtenAt))
        val written = storage.getCommitExact(2L, setOf(CommitType.SnapshotLlmSettings)).single()
        assertEquals(update, written.commit)
        assertEquals(writtenAt, written.createdAt)
        assertEquals(original, storage.getCommitExact(1L, setOf(CommitType.SnapshotLlmSettings)).single())
        assertEquals(listOf(1L, 2L), storage.getCommitsIn(1L..2L, setOf(CommitType.SnapshotLlmSettings)).map { it.commitIndex })
        assertEquals(AgentState.Empty, storage.testState())

        val beforeNoOp = storage.getCommitExact(2L, setOf(CommitType.SnapshotLlmSettings)).single()
        assertNull(storage.patchIfEqual(update.copy(), update.copy()))
        assertEquals(beforeNoOp, storage.getCommitExact(2L, setOf(CommitType.SnapshotLlmSettings)).single())
        assertEquals(2L, storage.latestIndex())

        val headBefore = storage.currentHead()
        for (stale in listOf(
            update.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("stale"))) },
            update.copy(name = "stale"),
            update.copy(instructions = "stale"),
        )) assertNull(storage.patchIfEqual(stale, update))
        for (illegal in listOf(
            update.copy(cwd = update.cwd.copy(environmentId = "other-env")),
            update.copy(cwd = update.cwd.copy(path = "/other")),
            update.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("other"))) },
        )) assertFailsWith<IllegalArgumentException> { storage.patchIfEqual(update, illegal) }
        assertEquals(headBefore, storage.currentHead())
    }

    test("competing CAS calls compare under the write lock and only one appends") {
        withTimeout(5_000) {
            val backing = casStorage()
            val gates = (1..8).associate { "name-$it" to CompletableDeferred<Unit>() }
            val current = backing.getSettingsAt(1L)
            coroutineScope {
                val calls = gates.keys.map { name ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        GatedSettingsStorage(backing, beforeWrite = { gates.getValue(name).await() })
                            .patchIfEqual(current, current.copy(name = name))
                    }
                }
                try {
                    assertTrue(calls.none { it.isCompleted })
                    assertEquals(1L, backing.latestIndex())
                    gates.getValue("name-1").complete(Unit)
                    assertEquals(2L, calls.first().await())
                    gates.values.forEach { it.complete(Unit) }
                    assertEquals(listOf<Long?>(2L) + List(7) { null }, calls.awaitAll())
                    assertEquals("name-1", backing.getSettingsAt(2L).name)
                    assertEquals(2L, backing.latestIndex())
                } finally {
                    gates.values.forEach { it.complete(Unit) }
                    calls.forEach { it.cancel() }
                }
            }
        }
    }

    for (casFirst in listOf(false, true)) {
        test("CAS and a direct settings writer share the durable append fence, CAS wins=$casFirst") {
            withTimeout(5_000) {
                val backing = casStorage()
                val release = CompletableDeferred<Unit>()
                val gated = GatedSettingsStorage(backing, beforeWrite = { release.await() })
                val current = backing.getSettingsAt(1L)
                val frontier = backing.currentMainTrackFrontier()
                val update = current.copy(name = "cas")
                val direct = current.copy(name = "direct")
                coroutineScope {
                    val cas = async(start = CoroutineStart.UNDISPATCHED) { gated.patchIfEqual(current, update) }
                    try {
                        assertFalse(cas.isCompleted)
                        suspend fun writeDirect() = backing.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(direct))
                        if (casFirst) {
                            release.complete(Unit)
                            assertEquals(2L, cas.await())
                            assertFailsWith<MainTrackFrontierMismatchException> { writeDirect() }
                            assertEquals(update, backing.getSettingsAt(2L))
                            assertEquals(3L, backing.appendTestCommits(direct))
                            assertEquals(listOf(update), backing.groupAt(2L))
                            assertEquals(direct, backing.getSettingsAt(3L))
                        } else {
                            assertEquals(2L, writeDirect())
                            release.complete(Unit)
                            assertNull(cas.await())
                            assertEquals(direct, backing.getSettingsAt(2L))
                            assertEquals(2L, backing.latestIndex())
                        }
                    } finally {
                        release.complete(Unit)
                        cas.cancelAndJoin()
                    }
                }
            }
        }
    }

    for (revert in listOf(false, true)) {
        test("${if (revert) "revert fences" else "new turn preserves"} a CAS when settings are unchanged") {
            withTimeout(5_000) {
                val backing = casStorage()
                val release = CompletableDeferred<Unit>()
                val gated = GatedSettingsStorage(backing, beforeWrite = { release.await() })
                val current = backing.getSettingsAt(1L)
                val frontier = backing.currentMainTrackFrontier()
                supervisorScope {
                    val cas = async(start = CoroutineStart.UNDISPATCHED) { gated.patchIfEqual(current, current.copy(name = "stale")) }
                    try {
                        assertFalse(cas.isCompleted)
                        if (revert) backing.revertTo(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, resume = false) else backing.beginTurn()
                        release.complete(Unit)
                        if (revert) assertFailsWith<RevertClockMismatchException> { cas.await() }
                        else assertEquals(2L, cas.await())
                        assertEquals(if (revert) 1L else 2L, backing.latestIndex())
                        assertEquals(if (revert) current else current.copy(name = "stale"), backing.getSettingsAt(backing.latestIndex()))
                    } finally {
                        release.complete(Unit)
                        cas.cancelAndJoin()
                    }
                }
            }
        }
    }

    for (cancelAtWrite in listOf(false, true)) {
        test("cancellation during CAS ${if (cancelAtWrite) "append" else "comparison read"} propagates without writing or poisoning") {
            withTimeout(5_000) {
                val backing = casStorage()
                val entered = CompletableDeferred<Unit>()
                var block = true
                val gated = GatedSettingsStorage(
                    backing,
                    beforeRead = { if (!cancelAtWrite && block) { entered.complete(Unit); awaitCancellation() } },
                    beforeWrite = { if (cancelAtWrite && block) { entered.complete(Unit); awaitCancellation() } },
                )
                val current = backing.getSettingsAt(1L)
                coroutineScope {
                    val call = async(start = CoroutineStart.UNDISPATCHED) { gated.patchIfEqual(current, current.copy(name = "cancelled")) }
                    try {
                        entered.await()
                        assertFalse(call.isCompleted)
                        call.cancelAndJoin()
                        assertFailsWith<CancellationException> { call.await() }
                    } finally {
                        call.cancelAndJoin()
                    }
                }
                assertEquals(1L, backing.latestIndex())
                block = false
                assertEquals(2L, gated.patchIfEqual(current, current.copy(name = "next")))
            }
        }
    }
}

private fun casStorage() = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))
private suspend fun MutableKodexAgentStorage.patchIfEqual(
    expect: KodexAgentSettings, update: KodexAgentSettings, timestamp: Instant = Clock.System.now(),
): Long? = patchSettingsIfAt(currentHead().revertClock, timestamp = timestamp) { if (it == expect) update else null }

private class GatedSettingsStorage(
    private val backing: MutableKodexAgentStorage,
    private val beforeRead: suspend () -> Unit = {},
    private val beforeWrite: suspend () -> Unit = {},
) : MutableKodexAgentStorage by backing {

    override suspend fun currentHead(): TimelineHead { beforeRead(); return backing.currentHead() }

    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock, expectedTurnClock: TurnClock?, trailingCommits: List<AgentCommit>,
        timestamp: Instant, expectedLeaseId: String?, transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long? {
        beforeWrite()
        return backing.patchSettingsIfAt(expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, expectedLeaseId, transform)
    }
}
