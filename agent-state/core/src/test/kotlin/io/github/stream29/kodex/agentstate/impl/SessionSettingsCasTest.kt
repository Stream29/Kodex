package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val sessionSettingsCasTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("CAS value-domain truth table: equal distinct append, full-value mismatch, no-op, binding rejection, and error propagation") {
        val storage = casStorage()
        val writtenAt = Instant.fromEpochSeconds(123)
        val agent = settingsAgent(storage, object : Clock { override fun now(): Instant = writtenAt })
        val original = storage.getCommitExact(0, AgentCommitType.SettingsTypes).single()
        val old = storage.getSettingsAt(0)
        val expect = old.copy()
        assertNotSame(old, expect)
        val update = old.copy(name = "renamed")
        assertTrue(agent.compareAndSetSettings(expect, update))
        val written = storage.getCommitExact(1, AgentCommitType.SettingsTypes).single()
        assertEquals(update, written.commit)
        assertEquals(writtenAt, written.createdAt)
        assertEquals(original, storage.getCommitExact(0, AgentCommitType.SettingsTypes).single())
        assertEquals(listOf(0, 1), storage.getCommitsIn(0..2, AgentCommitType.SettingsTypes).map { it.index })
        assertEquals(AgentState.Empty, storage.testState())

        val beforeNoOp = storage.getCommitExact(1, AgentCommitType.SettingsTypes).single()
        assertTrue(agent.compareAndSetSettings(update.copy(), update.copy()))
        assertEquals(beforeNoOp, storage.getCommitExact(1, AgentCommitType.SettingsTypes).single())
        assertEquals(1, storage.latestIndex())

        val headBefore = storage.currentHead()
        for (stale in listOf(
            update.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("stale"))) },
            update.copy(name = "stale"),
            update.copy(instructions = "stale"),
        )) assertFalse(agent.compareAndSetSettings(stale, update))
        for (illegal in listOf(
            update.copy(cwd = update.cwd.copy(environmentId = "other-env")),
            update.copy(cwd = update.cwd.copy(path = "/other")),
            update.withResponses { copy(providerConfig = providerConfig.copy(model = OpenAiModelId("other"))) },
        )) assertFailsWith<IllegalArgumentException> { agent.compareAndSetSettings(update, illegal) }
        assertEquals(headBefore, storage.currentHead())

        val readBacking = casStorage()
        val readErr = IllegalStateException("injected read failure")
        var failRead = true
        val readAgent = settingsAgent(GatedSettingsStorage(readBacking, beforeRead = { if (failRead) throw readErr }))
        val rc = readBacking.getSettingsAt(0)
        assertSame(readErr, assertFailsWith<IllegalStateException> { readAgent.compareAndSetSettings(rc, rc) })
        failRead = false
        assertTrue(readAgent.compareAndSetSettings(rc, rc))

        val writeBacking = casStorage()
        val writeErr = IllegalStateException("injected storage failure")
        var failWrite = true
        val writeAgent = settingsAgent(GatedSettingsStorage(writeBacking, beforeWrite = { if (failWrite) throw writeErr }))
        val wc = writeBacking.getSettingsAt(0)
        assertSame(writeErr, assertFailsWith<IllegalStateException> { writeAgent.compareAndSetSettings(wc, wc.copy(name = "new")) })
        assertEquals(0, writeBacking.latestIndex())
        failWrite = false
        assertTrue(writeAgent.compareAndSetSettings(wc, wc.copy(name = "new")))
    }

    test("competing CAS calls compare under the write lock and only one appends") {
        withTimeout(5_000) {
            val backing = casStorage()
            val gates = (1..8).associate { "name-$it" to CompletableDeferred<Unit>() }
            val current = backing.getSettingsAt(0)
            coroutineScope {
                val calls = gates.keys.map { name ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        settingsAgent(GatedSettingsStorage(backing, beforeWrite = { gates.getValue(name).await() }))
                            .compareAndSetSettings(current, current.copy(name = name))
                    }
                }
                try {
                    assertTrue(calls.none { it.isCompleted })
                    assertEquals(0, backing.latestIndex())
                    gates.getValue("name-1").complete(Unit)
                    assertTrue(calls.first().await())
                    gates.values.forEach { it.complete(Unit) }
                    assertEquals(listOf(true) + List(7) { false }, calls.awaitAll())
                    assertEquals("name-1", backing.getSettingsAt(1).name)
                    assertEquals(1, backing.latestIndex())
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
                val agent = settingsAgent(GatedSettingsStorage(backing, beforeWrite = { release.await() }))
                val current = backing.getSettingsAt(0)
                val frontier = backing.currentMainTrackFrontier()
                val update = current.copy(name = "cas")
                val direct = current.copy(name = "direct")
                coroutineScope {
                    val cas = async(start = CoroutineStart.UNDISPATCHED) { agent.compareAndSetSettings(current, update) }
                    try {
                        assertFalse(cas.isCompleted)
                        suspend fun writeDirect() = backing.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(direct))
                        if (casFirst) {
                            release.complete(Unit)
                            assertTrue(cas.await())
                            assertFailsWith<MainTrackFrontierMismatchException> { writeDirect() }
                            assertEquals(update, backing.getSettingsAt(1))
                            assertEquals(2, backing.appendTestCommits(direct))
                            assertEquals(listOf(update), backing.groupAt(1))
                            assertEquals(direct, backing.getSettingsAt(2))
                        } else {
                            assertEquals(1, writeDirect())
                            release.complete(Unit)
                            assertFalse(cas.await())
                            assertEquals(direct, backing.getSettingsAt(1))
                            assertEquals(1, backing.latestIndex())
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
                val agent = settingsAgent(GatedSettingsStorage(backing, beforeWrite = { release.await() }))
                val current = backing.getSettingsAt(0)
                val frontier = backing.currentMainTrackFrontier()
                coroutineScope {
                    val cas = async(start = CoroutineStart.UNDISPATCHED) { agent.compareAndSetSettings(current, current.copy(name = "stale")) }
                    try {
                        assertFalse(cas.isCompleted)
                        if (revert) backing.revertTo(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex) else backing.beginTurn()
                        release.complete(Unit)
                        assertEquals(!revert, cas.await())
                        assertEquals(if (revert) 0 else 1, backing.latestIndex())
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
                val agent = settingsAgent(gated)
                val current = backing.getSettingsAt(0)
                coroutineScope {
                    val call = async(start = CoroutineStart.UNDISPATCHED) { agent.compareAndSetSettings(current, current.copy(name = "cancelled")) }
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
                block = false
                assertTrue(agent.compareAndSetSettings(current, current.copy(name = "next")))
            }
        }
    }

    for ((headersFirst, cancelled) in listOf(true to false, false to false, true to true, false to true)) {
        test("response headers stay attempt-local across a settings CAS, headersFirst=$headersFirst, cancelled=$cancelled") {
            withTimeout(5_000) {
                val storage = casStorage()
                val ready = CompletableDeferred<Unit>()
                val deliverHeaders = CompletableDeferred<Unit>()
                val headersSeen = CompletableDeferred<Unit>()
                val completeResponse = CompletableDeferred<Unit>()
                val requests = mutableListOf<ResponsesApiRequest>()
                withTestExecution(storage, mock = {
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
                                id = "response-$attempt", endTurn = true,
                                output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("answer")), phase = MessagePhase.FinalAnswer)),
                            )))
                        }
                    }
                }) {
                    state.appendUserMessage(listOf(ContentItem.InputText("Test settings editing.")))
                    val before = storage.currentHead()
                    val settingsRecord = requireNotNull(storage.getCommitAtOrBefore(before.headIndex, AgentCommitType.SettingsTypes))
                    val current = storage.getSettingsAt(before.headIndex)
                    val update = current.copy(name = "updated-session-title", instructions = "next request only")
                    coroutineScope {
                        val running = async(start = CoroutineStart.UNDISPATCHED) { runCatching { request() } }
                        try {
                            ready.await()
                            if (headersFirst) { deliverHeaders.complete(Unit); headersSeen.await(); assertEquals(before, storage.currentHead()) }
                            assertTrue(state.compareAndSetSettings(current, update))
                            val accepted = storage.currentHead()
                            if (!headersFirst) { deliverHeaders.complete(Unit); headersSeen.await() }
                            assertEquals(accepted, storage.currentHead())
                            assertNull(storage.latestActiveContinuation(accepted.revertClock.value, accepted.headIndex))
                            if (cancelled) {
                                running.cancelAndJoin()
                                assertFailsWith<CancellationException> { running.await() }
                                completeResponse.complete(Unit)
                            } else {
                                completeResponse.complete(Unit)
                                assertEquals(RequestFinish.Finish, running.await().getOrThrow())
                            }
                            assertEquals(accepted.headIndex + if (cancelled) 0 else 1, storage.latestIndex())
                            assertEquals(if (cancelled) AgentState.UserMessage else AgentState.AssistantFinal, storage.testState())
                            assertEquals(current.instructions, requests.single().instructions)

                            assertEquals(RequestFinish.Finish, request())
                            val written = storage.currentHead()
                            assertEquals(accepted.headIndex + if (cancelled) 1 else 2, written.headIndex)
                            assertEquals(update.instructions, requests.last().instructions)
                            assertNull(requests.last().previousResponseId)
                            val continuation = storage.latestActiveContinuation(written.revertClock.value, written.headIndex)
                            val cursor = assertIs<ContinuationCursor.Responses>(continuation?.cursor)
                            assertEquals(if (cancelled) "turn-state-2" else "turn-state-1", cursor.turnState)
                            assertNull(cursor.previousResponseId)
                            assertEquals(update, storage.getSettingsAt(written.headIndex))

                            val after = update.copy(name = "title after response")
                            assertTrue(state.compareAndSetSettings(update, after))
                            val finalHead = storage.currentHead()
                            assertEquals(after, storage.getSettingsAt(finalHead.headIndex))
                            assertEquals(continuation, storage.latestActiveContinuation(finalHead.revertClock.value, finalHead.headIndex))
                            assertEquals(settingsRecord, storage.getCommitExact(settingsRecord.index, AgentCommitType.SettingsTypes).single())
                        } finally {
                            deliverHeaders.complete(Unit)
                            completeResponse.complete(Unit)
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    for (cancelled in listOf(false, true)) {
        test("checkpoint cannot overwrite a durable settings CAS whose caller is still waiting (cancelled=$cancelled)") {
            withTimeout(5_000) {
                val backing = InMemoryKodexAgentStorage.empty()
                val storage = GatedSettingsStorage(backing)
                storage.initialize(testResponsesSettings(model = OpenAiModelId("initial")))
                val networkEntered = CompletableDeferred<Unit>()
                val networkRelease = CompletableDeferred<Unit>()
                val commitEntered = CompletableDeferred<Unit>()
                val commitRelease = CompletableDeferred<Unit>()
                withTestExecution(storage, mock = {
                    createRemoteCompactionV2Response {
                        networkEntered.complete(Unit)
                        networkRelease.await()
                        RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "result"), null)
                    }
                }) {
                    val inputIndex = state.appendUserMessage(listOf(ContentItem.InputText("compact")))
                    val before = storage.getSettingsAt(inputIndex)
                    coroutineScope {
                        val compacting = async(start = CoroutineStart.UNDISPATCHED) {
                            if (cancelled) manualCompact() else assertFailsWith<MainTrackFrontierMismatchException> { manualCompact() }
                        }
                        var writer: Deferred<Boolean>? = null
                        try {
                            networkEntered.await()
                            storage.postCommitGate = commitEntered to commitRelease
                            val latest = before.copy(name = "title", instructions = "selected")
                            val cas = async(start = CoroutineStart.UNDISPATCHED) { state.compareAndSetSettings(before, latest) }
                            writer = cas
                            commitEntered.await()
                            val settingsIndex = inputIndex + 1
                            assertEquals(latest, backing.getSettingsAt(settingsIndex))
                            assertEquals(settingsIndex, storage.currentMainTrackFrontier().mainTrackIndex)
                            assertFalse(cas.isCompleted)
                            if (cancelled) {
                                compacting.cancel()
                                assertFailsWith<CancellationException> { compacting.await() }
                            } else {
                                networkRelease.complete(Unit)
                                compacting.await()
                            }
                            commitRelease.complete(Unit)
                            assertTrue(cas.await())
                            assertEquals(settingsIndex, storage.latestIndex())
                            assertEquals(latest, storage.getSettingsAt(settingsIndex))
                            assertEquals(listOf(0, settingsIndex), storage.getCommitsIn(0..settingsIndex, AgentCommitType.SettingsTypes).map { it.index })
                            assertTrue(storage.getCommitsIn(0..settingsIndex, AgentCommitType.CompactionCheckpointTypes).isEmpty())
                        } finally {
                            commitRelease.complete(Unit)
                            networkRelease.complete(Unit)
                            writer?.cancelAndJoin()
                            compacting.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    for ((trigger, reason, phase) in listOf(
        Triple(CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.PreTurn),
        Triple(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn),
    )) {
        test("$trigger compaction keeps its request snapshot and cannot overwrite newer CAS/switch settings") {
            withTimeout(5_000) {
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(
                    name = "before",
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("initial"), serviceTier = ServiceTier.Ultrafast)),
                ))
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val requests = mutableListOf<ResponsesApiRequest>()
                withTestExecution(storage, mock = {
                    createRemoteCompactionV2Response { req ->
                        requests += req
                        entered.complete(Unit)
                        release.await()
                        RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "checkpoint"), null)
                    }
                }) {
                    val content = listOf(ContentItem.InputText("compact this"))
                    val snapshotIndex = state.consumeSteer(listOf(StableUserMessage(content)))
                    val initial = storage.getSettingsAt(snapshotIndex)
                    coroutineScope {
                        val running = async(start = CoroutineStart.UNDISPATCHED) { runCatching { state.compact(trigger, reason, phase) } }
                        try {
                            entered.await()
                            val renamed = initial.copy(name = "automatic title")
                            assertTrue(state.compareAndSetSettings(initial.copy(), renamed))
                            val cwd = renamed.cwd.copy(path = "different-cwd")
                            val cfg = renamed.responsesRunner.providerConfig.copy(model = OpenAiModelId("selected"), serviceTier = ServiceTier.Fast, reasoningEffort = ReasoningEffort.High)
                            val switched = assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(cwd, cfg), provider.switchCodec))
                            val selected = renamed.copy(cwd = cwd, runner = renamed.responsesRunner.copy(providerConfig = cfg))
                            val latest = selected.copy(name = "manual title", instructions = "manual instructions", requestUserInputMode = RequestUserInputMode.NoQuestion, autoCompactionTokenLimit = 321L)
                            assertTrue(state.compareAndSetSettings(selected, latest))
                            val acceptedIndex = storage.latestIndex()
                            assertTrue(state.compareAndSetSettings(latest.copy(), latest.copy()))
                            assertFalse(state.compareAndSetSettings(initial, initial.copy(name = "stale")))

                            release.complete(Unit)
                            assertIs<MainTrackFrontierMismatchException>(running.await().exceptionOrNull())
                            assertCompactionRequest(initial, content, requests.single())
                            assertEquals(acceptedIndex, storage.latestIndex())
                            assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))

                            val checkpoint = state.compact(trigger, reason, phase)
                            assertEquals(acceptedIndex + 1, checkpoint)
                            val committed = storage.getSettingsAt(checkpoint)
                            assertNotEquals(initial.windowId, committed.windowId)
                            assertEquals(latest.copy(windowNumber = latest.windowNumber + 1, previousWindowId = latest.windowId, windowId = committed.windowId), committed)
                            assertEquals(listOf(snapshotIndex + 1, switched.commitIndex, acceptedIndex, checkpoint), storage.getCommitsIn((snapshotIndex + 1)..checkpoint, AgentCommitType.SettingsTypes).map { it.index })
                            assertEquals(
                                listOf(StableContextCompaction(encryptedContent = "checkpoint", retainedItems = listOf(StableUserMessage(content))), committed, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction")),
                                storage.groupAt(checkpoint),
                            )
                            assertEquals(AgentState.Compacted, storage.testState())
                            assertCompactionRequest(latest, content, requests.last())

                            val after = committed.copy(name = "after")
                            assertTrue(state.compareAndSetSettings(committed, after))
                            assertEquals(listOf(after), storage.groupAt(checkpoint + 1))
                        } finally {
                            release.complete(Unit)
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    for (cancelled in listOf(false, true)) {
        test("remote compaction ${if (cancelled) "cancellation" else "failure"} preserves accepted settings without checkpoint") {
            withTimeout(5_000) {
                val storage = casStorage()
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val failure = IllegalStateException("remote failure")
                withTestExecution(storage, mock = {
                    createRemoteCompactionV2Response { entered.complete(Unit); release.await(); throw failure }
                }) {
                    state.consumeSteer(listOf(testUserMessage("compact")))
                    val before = storage.getSettingsAt(storage.latestIndex())
                    coroutineScope {
                        val running = async(start = CoroutineStart.UNDISPATCHED) { runCatching { manualCompact() }.exceptionOrNull() }
                        try {
                            entered.await()
                            val latest = before.copy(name = "accepted", instructions = "latest")
                            assertTrue(state.compareAndSetSettings(before, latest))
                            val accepted = storage.currentHead()
                            if (cancelled) {
                                running.cancel()
                                assertFailsWith<CancellationException> { running.await() }
                                running.join()
                            } else {
                                release.complete(Unit)
                                assertSame(failure, running.await())
                            }
                            assertEquals(accepted.headIndex, storage.latestIndex())
                            assertEquals(latest, storage.getSettingsAt(accepted.headIndex))
                            assertEquals(0, storage.countCommitsIn(0..accepted.headIndex, AgentCommitType.CompactionCheckpointTypes))
                            assertTrue(state.compareAndSetSettings(latest, latest.copy(name = "next")))
                        } finally {
                            release.complete(Unit)
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }
}

private fun casStorage() = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))
private fun settingsAgent(storage: MutableKodexAgentStorage, clock: Clock = Clock.System) =
    KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unexpected answer") }, clock = clock)

private class GatedSettingsStorage(
    private val backing: MutableKodexAgentStorage,
    private val beforeRead: suspend () -> Unit = {},
    private val beforeWrite: suspend () -> Unit = {},
) : MutableKodexAgentStorage by backing {
    @Volatile
    var postCommitGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null

    override suspend fun currentHead(): TimelineHead { beforeRead(); return backing.currentHead() }

    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock, expectedTurnClock: TurnClock?, trailingCommits: List<AgentCommit>,
        timestamp: Instant, expectedLeaseId: String?, transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? {
        beforeWrite()
        val index = backing.patchSettingsIfAt(expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, expectedLeaseId, transform)
        if (index != null) postCommitGate?.also { postCommitGate = null; it.first.complete(Unit); it.second.await() }
        return index
    }
}

private fun assertCompactionRequest(settings: KodexAgentSettings, content: List<ContentItem>, request: ResponsesApiRequest) {
    assertEquals(settings.responsesRunner.providerConfig.model, request.model)
    assertEquals(settings.responsesRunner.reasoning, request.reasoning)
    assertEquals(settings.responsesRunner.providerConfig.serviceTier, request.serviceTier)
    assertEquals(settings.instructions, request.instructions)
    assertEquals(visibleToolSpecs(), request.tools)
    val metadata = requireNotNull(request.clientMetadata)
    assertEquals(settings.codexRequestWindowId(requireNotNull(metadata.threadId)), metadata.windowId)
    assertEquals(settings.turnId, metadata.turnId)
    assertEquals(listOf(ResponseItem.Message(role = MessageRole.User, content = content), ResponseItem.CompactionTrigger), request.input)
}
