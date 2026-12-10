package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerMismatchException
import io.github.stream29.kodex.agentstorage.contract.withOwnerFence
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun storage(
    initialSettings: KodexAgentSettings = settings("initial-model"),
): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(initialSettings)

private fun settings(model: String): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun timestamp(seconds: Long): Instant =
    Instant.fromEpochSeconds(seconds)

private fun userMessage(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

val inMemoryControlCommandStorageTest by testSuite {
    test("fenced effects, stale-epoch rejection and receipts survive revert but do not copy to fork") {
        val storage = storage()
        val initial = storage.currentFrontier()
        val unowned = storage.currentOwnerFence()
        val old = assertNotNull(storage.compareAndSetOwnerFence(unowned, TurnLeaseId("old")))
        val next = assertNotNull(storage.compareAndSetOwnerFence(old, TurnLeaseId("new")))
        assertNull(storage.compareAndSetOwnerFence(old, null))
        val command = TurnControl.Steer("input", initial.epoch, listOf(userMessage("one"), userMessage("two")))
        val batches = command.events.map { listOf(it) }
        assertFailsWith<StorageOwnerMismatchException> { storage.commitIfAt(initial, old, command, batches) }
        assertFailsWith<StorageOwnerMismatchException> { storage.withOwnerFence(old) { storage.commit(userMessage("late")) } }
        assertEquals(initial, storage.currentFrontier())
        val applied = ControlResult.Applied(initial.epoch, initial.latestIndex + 2)
        assertEquals(ControlSettlementWrite.Recorded(applied), storage.commitIfAt(initial, next, command, batches))
        assertEquals(ControlSettlementWrite.Existing(applied), storage.commitIfAt(initial, next, command, batches))
        assertEquals(ControlAdmission.PayloadConflict, storage.getControlAdmission(command.copy(events = batches.first())))
        val revert = TurnControl.Revert("revert", initial.epoch, initial.latestIndex + 1)
        val beforeRevert = storage.currentFrontier()
        val reverted = ControlResult.Applied(initial.epoch + 1, initial.latestIndex)
        assertEquals(ControlSettlementWrite.Recorded(reverted), storage.revertIfAt(beforeRevert, next, revert))
        assertEquals(ControlSettlementWrite.Existing(reverted), storage.revertIfAt(beforeRevert, next, revert))
        assertEquals(applied, storage.getControlResult(command.commandId))
        val stale = TurnControl.Compact("stale", initial.epoch)
        val current = storage.currentFrontier()
        assertFailsWith<StorageFrontierMismatchException> { storage.commitIfAt(current, next, stale, emptyList()) }
        val rejected = ControlResult.Rejected(ControlRejection.StaleEpoch)
        assertEquals(ControlSettlementWrite.Recorded(rejected), storage.settleControl(current, next, stale, rejected))
        val fork = InMemoryKodexAgentStorage.importCommits(AgentId(55), storage.getCommitsIn(0..current.latestIndex))
        assertNull(fork.getControlResult(command.commandId))
        assertNull(fork.currentOwnerFence().leaseId)
    }
}

private fun assistantMessage(text: String): StableAssistantMessage =
    StableAssistantMessage(listOf(ContentItem.OutputText(text)))

private fun workEvent(status: String): StableWebSearchCall =
    StableWebSearchCall(ResponseItem.WebSearchCall(status = status))

private fun pendingTool(callId: String): PendingToolCall =
    PendingSetCwd(
        callId = callId,
        rawCwd = "/work/$callId",
    )

val inMemoryKodexAgentStorageTest by testSuite {
    test("a persisted execution binding follows workspace CAS, provider changes, and revert") {
        val initial = settings("initial")
        val provider = initial.runner.providerConfig
        val storage = InMemoryKodexAgentStorage.empty(AgentId(14), initial.cwd, provider)
        val handle = storage.withAccess(requireAccess = {})
        assertEquals(-1, handle.latestIndex())
        assertEquals(initial.cwd to provider, handle.getExecutionBinding())
        handle.commit(initial)
        val other = AgentCwd("other-env", "/other")
        val timestamp = Instant.fromEpochSeconds(100)
        assertTrue(handle.compareAndSetWorkspace(initial.cwd, other, timestamp))
        assertEquals(other to provider, storage.getExecutionBinding())
        assertEquals(false, handle.compareAndSetWorkspace(initial.cwd, other, timestamp))
        val acp = AgentProviderConfig.Acp("acp-fixture")
        handle.commit(initial.copy(cwd = other, runner = AgentRunnerSettings.fresh(acp)))
        assertEquals(other to acp, storage.getExecutionBinding())
        handle.revert(2)
        assertEquals(other to provider, storage.getExecutionBinding())
        handle.revert(1)
        assertEquals(initial.cwd to provider, storage.getExecutionBinding())
    }

    test("guarded handles share the tail and nonce across opening and destructive reverts") {
        val root = InMemoryKodexAgentStorage.empty()
        var active = true
        val first = root.withAccess(requireAccess = { check(active) })
        assertEquals(1L, first.cacheNonce())
        assertEquals(-1, first.latestIndexFlow.value)
        first.commit(StableUserMessage(listOf(ContentItem.InputText("first"))))
        first.commit(StableUserMessage(listOf(ContentItem.InputText("second"))))
        assertEquals(1, first.latestIndexFlow.value)
        assertEquals(1L, first.cacheNonce())

        first.revert(2)
        assertEquals(1L, first.cacheNonce.value)
        assertEquals(1, first.latestIndexFlow.value)
        first.revert(1)
        assertEquals(2L, first.cacheNonce.value)
        assertEquals(0, first.latestIndexFlow.value)
        first.revert(1)
        assertEquals(2L, first.cacheNonce())
        active = false
        assertFailsWith<IllegalStateException> { first.cacheNonce() }
        assertFailsWith<IllegalStateException> { first.revert(0) }

        val reopened = root.withAccess(requireAccess = {})
        assertEquals(2L, reopened.cacheNonce())
        assertEquals(0, reopened.latestIndex())
        reopened.revert(0)
        assertEquals(3L, reopened.cacheNonce.value)
        assertEquals(-1, reopened.latestIndexFlow.value)
    }

    test("construction publishes an initial snapshot without a compaction point") {
        val first = storage()

        assertNull(first.agentId)
        assertEquals(0, first.latestIndex())
        assertEquals(OpenAiModelId("initial-model"), (first.getSettingsAt(0).runner as AgentRunnerSettings.Responses).providerConfig.model)
        assertTrue(first.getSettingsAt(0).turnId.isNotEmpty())
        assertNull(first.getCommitAtOrBefore(0, AgentCommitType.IndexTypes))
        assertNull(first.getCommitExact(0, AgentCommitType.IndexTypes))
        assertEquals(0L, first.getSettingsAt(0).windowNumber)
        assertNull(first.getCommitAtOrBefore(0, AgentCommitType.WorkTypes))
        assertNull(first.getCommitAtOrBefore(0, AgentCommitType.UnstableTypes))
        assertEquals(0, first.countCommitsIn(0..0, AgentCommitType.IndexTypes))
        assertEquals(1, first.countCommitsIn(0..0, AgentCommitType.SettingsTypes))
    }

    test("work commits are sparse and reject duplicate family in a single batch") {
        val storage = storage()
        val first = workEvent("first")
        val second = workEvent("second")

        val idx1 = storage.commit(first)
        val idx2 = storage.commit(userMessage("gap"), timestamp(2))
        val idx3 = storage.commit(second)

        assertEquals(1, idx1)
        assertEquals(2, idx2)
        assertEquals(3, idx3)
        assertEquals(3, storage.getCommitAtOrBefore(3, AgentCommitType.WorkTypes)?.index)
        assertEquals(first, storage.getCommitAtOrBefore(2, AgentCommitType.WorkTypes)?.commit)
        assertEquals(first, storage.getCommitExact(1, AgentCommitType.WorkTypes)?.commit)
        assertNull(storage.getCommitExact(2, AgentCommitType.WorkTypes))
        assertEquals(second, storage.getCommitAtOrBefore(3, AgentCommitType.WorkTypes)?.commit)
        assertNull(storage.getCommitAtOrBefore(0, AgentCommitType.WorkTypes))
        assertEquals(1, storage.getCommitAtOrBefore(2, AgentCommitType.WorkTypes)?.index)
        assertEquals(3, storage.getCommitAtOrAfter(2, AgentCommitType.WorkTypes)?.index)
        assertEquals(2, storage.countCommitsIn(0..3, AgentCommitType.WorkTypes))
        assertEquals(
            listOf(IndexedAgentCommit(1, first)),
            storage.getCommitsIn(0..2, AgentCommitType.WorkTypes),
        )
        assertEquals(
            listOf(IndexedAgentCommit(1, first), IndexedAgentCommit(3, second)),
            storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.WorkTypes),
        )
        assertFailsWith<IllegalArgumentException> {
            storage.commit(listOf(first, second))
        }
    }

    test("unstable snapshots preserve pending order and allow out-of-order completion") {
        val storage = storage()
        val first = pendingTool("first")
        val second = pendingTool("second")

        storage.commit(UnstableSnapshot(listOf(first)))
        storage.commit(UnstableSnapshot(listOf(first, second)))
        storage.commit(listOf(assistantMessage("second completed"), UnstableSnapshot(listOf(first))))
        storage.commit(listOf(assistantMessage("first completed"), UnstableSnapshot(emptyList())))

        assertEquals(listOf(first, second), storage.getUnstableAtOrNull(2))
        assertEquals(listOf(first), storage.getUnstableAtOrNull(3))
        assertEquals(emptyList(), storage.getUnstableAtOrNull(4))
    }

    test("revert removes suffix and permits replacement") {
        val storage = storage()
        val first = workEvent("first")

        storage.commit(first) // 1
        storage.commit(userMessage("gap"), timestamp(2)) // 2
        storage.commit(workEvent("third")) // 3
        storage.revert(3)

        assertEquals(
            listOf(1),
            storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.WorkTypes).map { it.index },
        )
        assertEquals(first, storage.getCommitAtOrBefore(8, AgentCommitType.WorkTypes)?.commit)
        val replacement = workEvent("replacement")
        storage.commit(replacement) // 3
        assertEquals(
            listOf(1, 3),
            storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.WorkTypes).map { it.index },
        )
    }

    test("storage revert removes every commit family at or after boundary") {
        val storage = storage()
        storage.commit(settings("mid"), timestamp(1)) // 1
        storage.commit(listOf(userMessage("first"), workEvent("work"))) // 2
        storage.commit(UnstableSnapshot(listOf(pendingTool("call")))) // 3
        storage.commit(LlmRequestMeta.Response(40L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), timestamp(3)) // 4
        storage.commit(settings("later")) // 5

        storage.revert(3)

        assertEquals(2, storage.latestIndex())
        assertEquals(listOf(2), storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.IndexTypes).map { it.index })
        assertEquals(listOf(2), storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.WorkTypes).map { it.index })
        assertNull(storage.getCommitAtOrBefore(2, AgentCommitType.UnstableTypes))
        assertEquals(timestamp(1), storage.getCommitExact(1)?.createdAt)
        assertEquals(0, storage.getCommitAtOrBefore(2, AgentCommitType.LlmRequestMetaTypes)?.index)
        assertEquals(1, storage.getCommitAtOrBefore(2, AgentCommitType.SettingsTypes)?.index)
    }

    test("append compaction stores output and settings at a single atomic index") {
        val storage = storage()
        val previousSettings = storage.getSettingsAt(0)
        val output = StableContextCompaction(encryptedContent = "encrypted")
        storage.commit(LlmRequestMeta.Response(99L, elapsedNanoseconds = 1_000_000L, outputTokens = 0)) // 1

        val compactionIndex = storage.appendCompaction(
            output = output,
            timestamp = timestamp(10),
            nextWindowId = "window-1",
            previousSettings = previousSettings,
        )

        assertEquals(2, compactionIndex)
        assertEquals(output, storage.getCommitExact(compactionIndex, AgentCommitType.IndexTypes)?.commit)
        assertEquals(
            previousSettings.copy(
                windowNumber = 1,
                previousWindowId = previousSettings.windowId,
                windowId = "window-1",
            ),
            storage.getSettingsAt(compactionIndex),
        )
        assertEquals(0L, storage.getLlmRequestMetaAtOrNull(compactionIndex)?.totalTokens)
        assertEquals(compactionIndex, storage.getCommitAtOrBefore(compactionIndex, AgentCommitType.LlmRequestMetaTypes)?.index)
        assertEquals(timestamp(10), storage.getCommitExact(compactionIndex)?.createdAt)
        assertEquals(compactionIndex, storage.latestIndex())
    }

    test("createAskUser and answerAskUser update AskUserSnapshot and StableAskUserEvent retains across compaction") {
        val storage = storage()
        val questions = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion(
                    id = "q1",
                    header = "Confirm",
                    question = "Ship?",
                ),
            ),
        )
        val created = storage.createAskUser(questions, timestamp(1))
        assertEquals(AskId(1), created.askId)
        assertNull(created.answer)
        assertEquals(listOf(created), storage.getAskUsersAt(storage.latestIndex()))

        val response = RequestUserInputResponse(
            answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
        )
        val indexBeforeAnswer = storage.latestIndex()
        val answered = storage.answerAskUser(created.askId, response, timestamp(2))
        assertEquals(indexBeforeAnswer + 1, storage.latestIndex())
        assertEquals(response, answered.answer?.response)
        assertEquals(listOf(answered), storage.getAskUsersAt(storage.latestIndex()))

        assertFailsWith<IllegalStateException> {
            storage.answerAskUser(created.askId, response, timestamp(3))
        }
        assertFailsWith<IllegalArgumentException> {
            storage.answerAskUser(AskId(999), response, timestamp(3))
        }

        val askEvent = StableAskUserEvent(
            askId = AskId(1),
            arguments = questions,
            response = response,
        )
        storage.commit(askEvent, timestamp(4))
        val retained = storage.buildCompactionRetainedItems(storage.latestIndex())
        assertEquals<List<Any>>(listOf(askEvent), retained)
    }

    test("commitIfAt and revertIfAt enforce optimistic concurrency frontiers and serialize concurrent writers") {
        val storage = storage()
        val f0 = storage.currentFrontier()
        assertEquals(StorageFrontier(epoch = 1L, latestIndex = 0), f0)

        // Matching frontier succeeds.
        val idx1 = storage.commitIfAt(f0, listOf(userMessage("first")))
        assertEquals(1, idx1)
        val f1 = storage.currentFrontier()
        assertEquals(StorageFrontier(epoch = 1L, latestIndex = 1), f1)

        // Stale latestIndex fails without modifying storage.
        val staleIndexFailure = assertFailsWith<StorageFrontierMismatchException> {
            storage.commitIfAt(f0, listOf(userMessage("stale-index")))
        }
        assertEquals(f0, staleIndexFailure.expected)
        assertEquals(f1, staleIndexFailure.actual)
        assertEquals(1, storage.latestIndex())

        // Concurrent writers racing at the same frontier: exactly one succeeds.
        val outcomes = coroutineScope {
            (0 until 8).map { worker ->
                async(Dispatchers.Default) {
                    runCatching {
                        storage.commitIfAt(f1, listOf(userMessage("racer-$worker")))
                    }
                }
            }.awaitAll()
        }
        assertEquals(1, outcomes.count { it.isSuccess })
        assertEquals(7, outcomes.count { it.exceptionOrNull() is StorageFrontierMismatchException })
        assertEquals(2, storage.latestIndex())

        // revertIfAt succeeds on matching epoch and returns incremented epoch.
        val epoch2 = storage.revertIfAt(expectedEpoch = 1L, untilExclusive = 2)
        assertEquals(2L, epoch2)
        assertEquals(StorageFrontier(epoch = 2L, latestIndex = 1), storage.currentFrontier())

        // Stale epoch (even with matching latestIndex == 1!) is rejected by commitIfAt.
        val staleEpochFailure = assertFailsWith<StorageFrontierMismatchException> {
            storage.commitIfAt(f1, listOf(userMessage("zombie-turn")))
        }
        assertEquals(f1, staleEpochFailure.expected)
        assertEquals(StorageFrontier(epoch = 2L, latestIndex = 1), staleEpochFailure.actual)
        assertEquals(1, storage.latestIndex())

        // Stale expectedEpoch is rejected by revertIfAt without mutating storage.
        val staleRevert = assertFailsWith<StorageFrontierMismatchException> {
            storage.revertIfAt(expectedEpoch = 1L, untilExclusive = 0)
        }
        assertEquals(StorageFrontier(epoch = 1L, latestIndex = 1), staleRevert.expected)
        assertEquals(StorageFrontier(epoch = 2L, latestIndex = 1), staleRevert.actual)
        assertEquals(StorageFrontier(epoch = 2L, latestIndex = 1), storage.currentFrontier())

        // Fresh frontier after revert succeeds.
        val idx2 = storage.commitIfAt(StorageFrontier(epoch = 2L, latestIndex = 1), listOf(userMessage("fresh")))
        assertEquals(2, idx2)
    }
}
