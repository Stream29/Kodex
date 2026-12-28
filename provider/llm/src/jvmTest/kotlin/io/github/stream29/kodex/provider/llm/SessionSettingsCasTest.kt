package io.github.stream29.kodex.provider.llm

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
            update.withResponses { withModel(OpenAiModelId("stale")) },
            update.copy(name = "stale"),
            update.copy(instructions = "stale"),
        )) assertNull(storage.patchIfEqual(stale, update))
        for (illegal in listOf(
            update.copy(cwd = update.cwd.copy(environmentId = "other-env")),
            update.copy(cwd = update.cwd.copy(path = "/other")),
            update.withResponses { withModel(OpenAiModelId("other")) },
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
        test("${if (revert) "revert" else "new turn"} fences a CAS when settings are unchanged") {
            withTimeout(5_000) {
                val backing = casStorage()
                val release = CompletableDeferred<Unit>()
                val gated = GatedSettingsStorage(backing, beforeWrite = { release.await() })
                val current = backing.getSettingsAt(1L)
                val frontier = backing.currentMainTrackFrontier()
                val trailing = listOf(IndexEvent.NoSteer.ProgressNote("trailing"))
                var transformed = false
                supervisorScope {
                    val cas = async(start = CoroutineStart.UNDISPATCHED) {
                        gated.patchIfEqual(
                            current,
                            current.copy(name = "stale"),
                            trailingCommits = trailing,
                            onTransform = { transformed = true },
                        )
                    }
                    try {
                        if (revert) backing.revertTo(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, resume = false) else backing.beginTurn()
                        release.complete(Unit)
                        if (revert) {
                            assertFailsWith<RevertClockMismatchException> { cas.await() }
                        } else {
                            val failure = assertFailsWith<MainTrackFrontierMismatchException> { cas.await() }
                            assertFalse(failure.stopped)
                            assertEquals(frontier.turnClock, failure.expectedTurnClock)
                            assertNull(failure.expectedMainTrackIndex)
                        }
                        assertFalse(transformed)
                        assertEquals(1L, backing.latestIndex())
                        assertEquals(listOf(current), backing.groupAt(1L))
                        assertEquals(current, backing.getSettingsAt(1L))
                    } finally {
                        release.complete(Unit)
                        cas.cancelAndJoin()
                    }
                }
            }
        }
    }

    test("stopped turn rejects fenced settings patch with non-null lease id without appending trailing commits") {
        val storage = casStorage()
        val old = storage.getSettingsAt(1L)
        val (_, frontier) = storage.beginTurn()
        assertTrue(frontier.turnClock.value > 0L)
        assertTrue(storage.stopTurn(frontier.turnClock))
        val headBefore = storage.currentHead()
        val trailing = listOf(IndexEvent.NoSteer.ProgressNote("after-stop"))
        var transformed = false
        val failure = assertFailsWith<MainTrackFrontierMismatchException> {
            storage.patchSettingsIfAt(
                expectedRevertClock = frontier.revertClock,
                expectedTurnClock = frontier.turnClock,
                trailingCommits = trailing,
                timestamp = Instant.fromEpochSeconds(124),
                expectedLeaseId = "lease-1",
            ) {
                transformed = true
                it.copy(name = "stopped")
            }
        }
        assertTrue(failure.stopped)
        assertEquals(frontier.turnClock, failure.expectedTurnClock)
        assertNull(failure.expectedMainTrackIndex)
        assertEquals(frontier, failure.actual)
        assertFalse(transformed)
        assertEquals(headBefore, storage.currentHead())
        assertEquals(listOf(old), storage.groupAt(1L))
        assertEquals(old, storage.getSettingsAt(1L))
    }

    test("settings patch groups changed settings with trailing commits and keeps trailing commits on empty patch") {
        val storage = casStorage()
        val writtenAt = Instant.fromEpochSeconds(125)
        val initial = storage.getSettingsAt(1L)
        val updated = initial.copy(name = "with-trailing")

        val withUpdate = IndexEvent.NoSteer.ProgressNote("with-update")
        assertEquals(2L, storage.patchIfEqual(initial, updated, writtenAt, trailingCommits = listOf(withUpdate)))
        assertEquals(listOf(updated, withUpdate), storage.groupAt(2L))
        assertEquals(updated, storage.getSettingsAt(2L))

        val withNullPatch = IndexEvent.NoSteer.ProgressNote("null-patch")
        assertEquals(3L, storage.patchIfEqual(initial, updated.copy(name = "ignored"), writtenAt, trailingCommits = listOf(withNullPatch)))
        assertEquals(listOf(withNullPatch), storage.groupAt(3L))
        assertEquals(updated, storage.getSettingsAt(3L))

        val withEqualPatch = IndexEvent.NoSteer.ProgressNote("equal-patch")
        assertEquals(4L, storage.patchIfEqual(updated.copy(), updated.copy(), writtenAt, trailingCommits = listOf(withEqualPatch)))
        assertEquals(listOf(withEqualPatch), storage.groupAt(4L))
        assertEquals(updated, storage.getSettingsAt(4L))
    }
}

private fun AgentRunnerSettings.Responses.withModel(model: OpenAiModelId): AgentRunnerSettings.Responses =
    copy(
        providerConfig = when (val recorded = providerConfig) {
            is Recorded.Current -> Recorded.Current(
                when (val config = recorded.value) {
                    is LlmConfig.Codex -> config.copy(model = model)
                    is LlmConfig.DeepSeek -> config.copy(model = model)
                },
            )
            is Recorded.Legacy -> Recorded.Legacy(recorded.value.copy(model = model))
        },
    )

private fun casStorage() = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))
private suspend fun MutableKodexAgentStorage.patchIfEqual(
    expect: KodexAgentSettings,
    update: KodexAgentSettings,
    timestamp: Instant = Clock.System.now(),
    trailingCommits: List<AgentCommit> = emptyList(),
    expectedLeaseId: String? = null,
    onTransform: () -> Unit = {},
): Long? {
    val frontier = currentMainTrackFrontier()
    return patchSettingsIfAt(
        expectedRevertClock = frontier.revertClock,
        expectedTurnClock = frontier.turnClock,
        trailingCommits = trailingCommits,
        timestamp = timestamp,
        expectedLeaseId = expectedLeaseId,
    ) {
        onTransform()
        if (it == expect) update else null
    }
}

private class GatedSettingsStorage(
    private val backing: MutableKodexAgentStorage,
    private val beforeWrite: suspend () -> Unit,
) : MutableKodexAgentStorage by backing {

    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long? {
        beforeWrite()
        return backing.patchSettingsIfAt(expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, expectedLeaseId, transform)
    }
}
