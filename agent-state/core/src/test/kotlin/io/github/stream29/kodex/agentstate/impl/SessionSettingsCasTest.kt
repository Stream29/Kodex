package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

val sessionSettingsCasTest by testSuite {
    test("equal distinct expect appends settings and timestamp without replacing history") {
        val storage = casStorage()
        val writtenAt = Instant.fromEpochSeconds(123)
        val agent = settingsAgent(storage, object : Clock {
            override fun now(): Instant = writtenAt
        })
        val original = storage.getCommitExact(0, AgentCommitType.SettingsTypes).single()
        val old = storage.getSettingsAt(0)
        val expect = old.copy()
        assertNotSame(old, expect)
        val update = old.copy(name = "renamed")

        assertTrue(agent.compareAndSetSettings(expect, update))

        val written = storage.getCommitExact(1, AgentCommitType.SettingsTypes).single()
        assertEquals(update, written.commit)
        assertEquals(writtenAt, written.createdAt)
        val retained = storage.getCommitExact(0, AgentCommitType.SettingsTypes).single()
        assertEquals(old, retained.commit)
        assertEquals(original.createdAt, retained.createdAt)
        assertEquals(listOf(0, 1), storage.getCommitsIn(0..2, AgentCommitType.SettingsTypes).map { it.index })
        assertEquals(1, storage.latestIndex())
        assertEquals(AgentState.Empty, storage.testState())
    }

    test("mismatch compares the complete value and performs no append") {
        val storage = casStorage()
        val agent = settingsAgent(storage)
        val current = storage.getSettingsAt(0)
        val before = storage.currentHead()

        assertFalse(agent.compareAndSetSettings(
            current.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("stale"))) },
            current,
        ))
        assertFalse(agent.compareAndSetSettings(current.copy(name = "stale"), current))
        assertFalse(agent.compareAndSetSettings(current.copy(instructions = "stale"), current))

        assertEquals(listOf(current), storage.getCommitsIn(0..10, AgentCommitType.SettingsTypes).map { it.commit })
        assertEquals(before, storage.currentHead())
    }

    test("equal update succeeds without settings or timestamp writes") {
        val backing = casStorage()
        val guarded = interceptSettingsWrites(backing) { error("Unexpected settings write") }
        val agent = settingsAgent(guarded)
        val before = backing.getCommitExact(0, AgentCommitType.SettingsTypes).single()
        val current = backing.getSettingsAt(0)

        assertTrue(agent.compareAndSetSettings(current.copy(), current.copy()))
        val retained = backing.getCommitsIn(0..10, AgentCommitType.SettingsTypes).single()
        assertEquals(before, retained)
        assertEquals(before.createdAt, retained.createdAt)
        assertEquals(0, backing.latestIndex())
    }

    test("competing CAS calls compare the same value but only one appends at that frontier") {
        val backing = casStorage()
        val gates = (1..8).associate { "name-$it" to CompletableDeferred<Unit>() }
        val reached = mutableListOf<String>()
        val storage = interceptSettingsWrites(backing) { update ->
            reached += update.name
            gates.getValue(update.name).await()
        }
        val agent = settingsAgent(storage)
        val current = backing.getSettingsAt(0)
        coroutineScope {
            val calls = gates.keys.map { name ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    agent.compareAndSetSettings(current, current.copy(name = name))
                }
            }
            try {
                assertEquals(gates.keys.toList(), reached)
                assertTrue(calls.none { it.isCompleted })
                assertEquals(0, backing.latestIndex())

                gates.getValue("name-1").complete(Unit)
                assertTrue(calls.first().await())
                gates.values.forEach { it.complete(Unit) }

                assertEquals(listOf(true) + List(7) { false }, calls.awaitAll())
                assertEquals("name-1", backing.getSettingsAt(1).name)
                assertEquals(1, backing.latestIndex())
            } finally {
                calls.forEach { it.cancel() }
            }
        }
    }

    for (casFirst in listOf(false, true)) {
        test("CAS and a direct settings writer share the durable append fence, CAS wins=$casFirst") {
            val backing = casStorage()
            val release = CompletableDeferred<Unit>()
            val storage = interceptSettingsWrites(backing) { release.await() }
            val agent = settingsAgent(storage)
            val current = backing.getSettingsAt(0)
            val frontier = backing.currentMainTrackFrontier()
            val update = current.copy(name = "cas")
            val direct = current.copy(name = "direct")

            coroutineScope {
                val cas = async(start = CoroutineStart.UNDISPATCHED) {
                    agent.compareAndSetSettings(current, update)
                }
                try {
                    assertFalse(cas.isCompleted)
                    assertEquals(frontier, backing.currentMainTrackFrontier())
                    suspend fun writeDirect() = backing.commitIfAt(
                        frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(direct),
                    )
                    if (casFirst) {
                        release.complete(Unit)
                        assertTrue(cas.await())
                        assertFailsWith<MainTrackFrontierMismatchException> { writeDirect() }
                        assertEquals(update, backing.getSettingsAt(1))
                        assertEquals(1, backing.latestIndex())
                        assertEquals(2, backing.appendTestCommits(direct))
                        assertEquals(listOf(update), backing.getCommitExact(1).map { it.commit })
                        assertEquals(direct, backing.getSettingsAt(2))
                    } else {
                        assertEquals(1, writeDirect())
                        release.complete(Unit)
                        assertFalse(cas.await())
                        assertEquals(direct, backing.getSettingsAt(1))
                        assertEquals(1, backing.latestIndex())
                    }
                } finally {
                    cas.cancelAndJoin()
                }
            }
        }
    }

    for (revert in listOf(false, true)) {
        test("${if (revert) "revert" else "new turn"} invalidates a CAS before append even when settings are unchanged") {
            val backing = casStorage()
            val release = CompletableDeferred<Unit>()
            val storage = interceptSettingsWrites(backing) { release.await() }
            val agent = settingsAgent(storage)
            val current = backing.getSettingsAt(0)
            val frontier = backing.currentMainTrackFrontier()
            coroutineScope {
                val cas = async(start = CoroutineStart.UNDISPATCHED) {
                    agent.compareAndSetSettings(current, current.copy(name = "stale"))
                }
                try {
                    assertFalse(cas.isCompleted)
                    if (revert) backing.revertTo(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex)
                    else backing.beginTurn()
                    release.complete(Unit)
                    assertFalse(cas.await())
                    assertEquals(0, backing.latestIndex())
                    assertEquals(current, backing.getSettingsAt(0))
                    assertTrue(agent.compareAndSetSettings(current, current.copy(name = "fresh")))
                } finally {
                    cas.cancelAndJoin()
                }
            }
        }
    }

    test("cancellation before the comparison read finishes never appends") {
        val backing = casStorage()
        val entered = CompletableDeferred<Unit>()
        var blockRead = true
        val storage = interceptSettingsReads(backing) {
            if (blockRead) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val agent = settingsAgent(storage)
        val current = backing.getSettingsAt(0)
        coroutineScope {
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                agent.compareAndSetSettings(current, current.copy(name = "cancelled"))
            }
            try {
                entered.await()
                assertFalse(call.isCompleted)
                call.cancelAndJoin()
                assertFailsWith<CancellationException> { call.await() }
            } finally {
                call.cancelAndJoin()
            }
        }
        assertEquals(0, backing.latestIndex())
        assertEquals(current, backing.getSettingsAt(0))
        blockRead = false
        assertTrue(agent.compareAndSetSettings(current, current.copy(name = "next")))
    }

    test("write failure propagates and does not poison subsequent CAS") {
        val backing = casStorage()
        val failure = IllegalStateException("injected storage failure")
        var fail = true
        val storage = interceptSettingsWrites(backing) { if (fail) throw failure }
        val agent = settingsAgent(storage)
        val current = backing.getSettingsAt(0)
        val update = current.copy(name = "new")

        assertSame(failure, assertFailsWith<IllegalStateException> {
            agent.compareAndSetSettings(current, update)
        })
        assertEquals(0, backing.latestIndex())
        assertEquals(current, backing.getSettingsAt(0))
        assertEquals(AgentState.Empty, backing.testState())
        fail = false
        assertTrue(agent.compareAndSetSettings(current, update))
    }

    test("cancellation during the settings append propagates without a false result") {
        val backing = casStorage()
        val entered = CompletableDeferred<Unit>()
        var suspendWrite = true
        val storage = interceptSettingsWrites(backing) {
            if (suspendWrite) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val agent = settingsAgent(storage)
        val current = backing.getSettingsAt(0)
        coroutineScope {
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                agent.compareAndSetSettings(current, current.copy(name = "cancelled"))
            }
            try {
                entered.await()
                call.cancelAndJoin()
                assertFailsWith<CancellationException> { call.await() }
            } finally {
                call.cancelAndJoin()
            }
        }
        assertEquals(0, backing.latestIndex())
        assertEquals(current, backing.getSettingsAt(0))
        suspendWrite = false
        assertTrue(agent.compareAndSetSettings(current, current.copy(name = "next")))
    }

    test("comparison read errors propagate rather than reporting mismatch") {
        val backing = casStorage()
        val failure = IllegalStateException("injected read failure")
        var fail = true
        val storage = interceptSettingsReads(backing) { if (fail) throw failure }
        val agent = settingsAgent(storage)
        val current = backing.getSettingsAt(0)

        assertSame(failure, assertFailsWith<IllegalStateException> {
            agent.compareAndSetSettings(current, current)
        })
        fail = false
        assertTrue(agent.compareAndSetSettings(current, current))
        assertEquals(0, backing.latestIndex())
    }

    test("CAS rejects changes to environmentId, cwd, or runner") {
        val storage = casStorage()
        val agent = settingsAgent(storage)
        val current = storage.getSettingsAt(0)

        val updates = listOf(
            current.copy(cwd = current.cwd.copy(environmentId = "other-env")),
            current.copy(cwd = current.cwd.copy(path = "/other")),
            current.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("other"))) },
        )
        for (update in updates) {
            assertFailsWith<IllegalArgumentException> { agent.compareAndSetSettings(current, update) }
        }
        assertEquals(0, storage.latestIndex())
    }

    for ((headersFirst, cancelled) in listOf(true to false, false to false, true to true, false to true)) {
        test("response headers stay attempt-local across a settings CAS, headersFirst=$headersFirst, cancelled=$cancelled") {
            val storage = casStorage()
            val ready = CompletableDeferred<Unit>()
            val deliverHeaders = CompletableDeferred<Unit>()
            val headersSeen = CompletableDeferred<Unit>()
            val completeResponse = CompletableDeferred<Unit>()
            val requests = mutableListOf<ResponsesApiRequest>()
            mockOpenAiClient {
                createResponse { request, onHeaders ->
                    requests += request
                    val attempt = requests.size
                    flow {
                        ready.complete(Unit)
                        deliverHeaders.await()
                        onHeaders(OpenAiResponseHeaders("turn-state-$attempt", "request-$attempt"))
                        headersSeen.complete(Unit)
                        completeResponse.await()
                        emit(ResponsesStreamEvent.Completed(Response(
                            id = "response-$attempt",
                            endTurn = true,
                            output = listOf(ResponseItem.Message(
                                role = MessageRole.Assistant,
                                content = listOf(ContentItem.OutputText("answer")),
                                phase = MessagePhase.FinalAnswer,
                            )),
                        )))
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val agent = execution.state
                agent.appendUserMessage(listOf(ContentItem.InputText("Test settings editing.")))
                val before = storage.currentHead()
                val settingsRecord = requireNotNull(storage.getCommitAtOrBefore(before.headIndex, AgentCommitType.SettingsTypes))
                val current = storage.getSettingsAt(before.headIndex)
                val update = current.copy(name = "updated-session-title", instructions = "next request only")
                coroutineScope {
                    val running = async(start = CoroutineStart.UNDISPATCHED) { runCatching { execution.request() } }
                    try {
                        ready.await()
                        assertEquals(AgentState.UserMessage, storage.testState())
                        if (headersFirst) {
                            deliverHeaders.complete(Unit)
                            headersSeen.await()
                            assertEquals(before, storage.currentHead())
                        }
                        assertTrue(agent.compareAndSetSettings(current, update))
                        val accepted = storage.currentHead()
                        if (!headersFirst) {
                            deliverHeaders.complete(Unit)
                            headersSeen.await()
                        }
                        assertEquals(accepted, storage.currentHead())
                        assertNull(storage.latestActiveContinuation(accepted.revertClock.value, accepted.headIndex))

                        if (cancelled) {
                            running.cancelAndJoin()
                            assertFailsWith<CancellationException> { running.await() }
                            completeResponse.complete(Unit)
                        } else {
                            completeResponse.complete(Unit)
                            assertIs<MainTrackFrontierMismatchException>(running.await().exceptionOrNull())
                        }
                        assertEquals(accepted, storage.currentHead())
                        assertEquals(AgentState.UserMessage, storage.testState())
                        assertEquals(current.responsesRunner.providerConfig.model, requests.single().model)
                        assertEquals(current.instructions, requests.single().instructions)

                        assertEquals(RequestFinish.Finish, execution.request())
                        val written = storage.currentHead()
                        assertEquals(accepted.headIndex + 1, written.headIndex)
                        assertEquals(AgentState.AssistantFinal, storage.testState())
                        assertEquals(2, requests.size)
                        assertEquals(update.instructions, requests.last().instructions)
                        assertNull(requests.last().previousResponseId)
                        val continuation = storage.latestActiveContinuation(written.revertClock.value, written.headIndex)
                        val cursor = assertIs<ContinuationCursor.Responses>(continuation?.cursor)
                        assertEquals("turn-state-2", cursor.turnState)
                        assertEquals("response-2", cursor.previousResponseId)
                        assertEquals(update, storage.getSettingsAt(written.headIndex))

                        val after = update.copy(name = "title after response")
                        assertTrue(agent.compareAndSetSettings(update, after))
                        val finalHead = storage.currentHead()
                        assertEquals(after, storage.getSettingsAt(finalHead.headIndex))
                        assertEquals(continuation, storage.latestActiveContinuation(finalHead.revertClock.value, finalHead.headIndex))
                        assertEquals(settingsRecord, storage.getCommitExact(settingsRecord.index, AgentCommitType.SettingsTypes).single())
                    } finally {
                        running.cancelAndJoin()
                    }
                }
            }
        }
    }
}

private fun casStorage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))

private fun settingsAgent(storage: MutableKodexAgentStorage, clock: Clock = Clock.System) =
    KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unexpected answer") }, clock = clock)

private fun interceptSettingsWrites(
    backing: MutableKodexAgentStorage,
    beforeWrite: suspend (KodexAgentSettings) -> Unit,
): MutableKodexAgentStorage = object : MutableKodexAgentStorage by backing {
    override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int {
        commits.filterIsInstance<KodexAgentSettings>().singleOrNull()?.let { beforeWrite(it) }
        return backing.commitIfAt(revertClock, turnClock, mainTrackIndex, commits, timestamp)
    }
}

private fun interceptSettingsReads(
    backing: MutableKodexAgentStorage,
    beforeRead: suspend () -> Unit,
): MutableKodexAgentStorage = object : MutableKodexAgentStorage by backing {
    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (types == AgentCommitType.SettingsTypes) beforeRead()
        return backing.getLastCommitsIn(range, types, limit, expectedRevertClock)
    }
}
