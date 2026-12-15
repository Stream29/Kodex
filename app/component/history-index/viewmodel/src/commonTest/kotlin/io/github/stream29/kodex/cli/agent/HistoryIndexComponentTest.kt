package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestCompartment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Instant

val historyIndexComponentTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("local sparse scan appends incrementally oldest first and invalidates on revert") {
        val deps = IndexPorts(production = false)
        deps.timeline.values[2] = message("question\nwith   spaces")
        deps.latestIndex.value = 3
        withIndex(deps) { vm ->
            val initial = vm.awaitWindow { it.indexes == listOf(2) }
            assertEquals(0L, initial.generation)
            assertEquals("question with spaces", assertNotNull(initial.entryAtOrNull(2)).summary)
            deps.timeline.values[5] = StableContextCompaction(encryptedContent = "enc")
            deps.latestIndex.value = 5
            val append = vm.awaitWindow { it.indexes == listOf(2, 5) }
            assertEquals(initial.generation, append.generation)
            assertEquals("Context compacted", assertNotNull(append.entryAtOrNull(5)).summary)
            assertEquals(listOf(0..3, 4..5), deps.timeline.ranges.value)
            deps.timeline.values.remove(5)
            deps.latestIndex.value = 3
            val reverted = vm.awaitWindow { it.generation == 1L }
            assertEquals(listOf(2), reverted.indexes)
            assertFalse(vm.contains(initial.generation, 2))
        }
    }

    test("summaries strip common Markdown without changing detail text") {
        val cases = listOf(
            "**bold** __strong__ *italic* _emphasis_ ***both***" to "bold strong italic emphasis both",
            "Use **`agent_commits`** and `` `literal` ``." to "Use agent_commits and `literal`.",
            "Read [**the guide**](https://example.com/Guide_(API))." to "Read the guide.",
            "## Heading\r\n\r\n> Quote\r\n> - Nested   item\r\n* Bullet\r\n1. Numbered" to
                "Heading Quote Nested item Bullet Numbered",
            """
                ```kotlin
                # literal comment
                println("**agent_commits**")
                ```
                **Done**
            """.trimIndent() to """# literal comment println("**agent_commits**") Done""",
            "```\n```" to "[empty]",
            "agent_commits foo_bar_baz value__with__underscores _private" to
                "agent_commits foo_bar_baz value__with__underscores _private",
            "Keep #42, 3.14, -5, a * b, x > y, [image], \\*escaped\\*, and *unclosed." to
                "Keep #42, 3.14, -5, a * b, x > y, [image], \\*escaped\\*, and *unclosed.",
            "Use `*literal*` and `[x](y)`." to "Use *literal* and [x](y).",
        )
        val deps = IndexPorts(production = false)
        cases.forEachIndexed { index, (source, _) -> deps.timeline.values[index + 1] = message(source) }
        deps.latestIndex.value = cases.size
        withIndex(deps) { vm ->
            val window = vm.awaitWindow { it.indexes == (1..cases.size).toList() }
            cases.forEachIndexed { index, (source, expected) ->
                val entry = assertNotNull(window.entryAtOrNull(index + 1))
                assertEquals(expected, entry.summary, source)
                assertEquals(source, entry.detail.content)
            }
        }
    }

    test("external equal boundary rescans local fallback and production without inventing nonce") {
        for (production in listOf(false, true)) {
            val deps = IndexPorts(production)
            deps.timeline.values[2] = message("before")
            deps.latestIndex.value = 2
            withIndex(deps) { vm ->
                val initial = vm.awaitInitial(production)
                assertEquals("before", assertNotNull(initial.entryAtOrNull(2)).summary)
                deps.externalWrite.value = true
                deps.timeline.values[2] = message("after")
                deps.externalWrite.value = false
                val refreshed = vm.awaitWindow { it.revision > initial.revision }
                assertEquals(if (production) 11L else initial.generation + 1, refreshed.generation)
                assertEquals("after", assertNotNull(refreshed.entryAtOrNull(2)).summary)
            }
        }
    }

    test("nonce replacement keeps exact production nonce even when it decreases and indexes match") {
        val deps = IndexPorts()
        deps.timeline.values[2] = message("before")
        deps.latestIndex.value = 2
        withIndex(deps) { vm ->
            val old = vm.awaitInitial(true)
            deps.timeline.values[2] = message("replaced")
            deps.cacheNonce!!.value = -75
            assertFalse(vm.checkOut(old.generation, 2))
            // An overlapping initial scan can publish this nonce before its collector invalidates
            // that revision. Wait for the action to accept the new window, not just its first emission.
            val next = vm.awaitWindow { it.generation == -75L && vm.checkOut(it.generation, 2) }
            assertEquals(listOf(2), next.indexes)
            assertEquals("replaced", assertNotNull(next.entryAtOrNull(2)).summary)
            assertEquals(listOf(2), deps.scrolled)
        }
    }

    test("delayed scan cannot publish results captured under an old nonce") {
        val deps = IndexPorts()
        deps.timeline.values[2] = message("base")
        deps.latestIndex.value = 2
        withIndex(deps) { vm ->
            coroutineScope {
                val observing = launch(Dispatchers.Unconfined) { vm.window.collect {} }
                try {
                    vm.awaitInitial(true)
                    val started = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    deps.timeline.rangeRead = { range ->
                        if (range.first == 3) {
                            started.complete(Unit)
                            finish.await()
                            throw CacheNonceMismatch()
                        }
                        deps.timeline.values.keys.filter { it in range }.sorted()
                    }
                    deps.latestIndex.value = 5
                    withTimeout(5_000) { started.await() }
                    deps.timeline.values.clear()
                    deps.timeline.values[4] = message("replacement")
                    deps.cacheNonce!!.value = 99
                    finish.complete(Unit)
                    val replaced = vm.awaitWindow { it.generation == 99L }
                    assertEquals(listOf(4), replaced.indexes)
                    assertFalse(vm.contains(11, 2))
                } finally {
                    observing.cancel()
                }
            }
        }
    }

    test("closing view model deactivates checkOut") {
        val deps = IndexPorts(production = false)
        deps.timeline.values[2] = message("shared")
        deps.latestIndex.value = 2
        withIndex(deps) { vm ->
            val window = vm.awaitInitial(false)
            assertEquals("shared", assertNotNull(window.entryAtOrNull(2)).summary)
            vm.close()
            assertFalse(vm.isActive)
            assertFalse(vm.checkOut(window.generation, 2))
        }
    }

    test("timestamp is taken from each index entry without a sparse floor fallback") {
        val deps = IndexPorts(production = false)
        val time = Instant.parse("2026-10-03T01:02:03Z")
        deps.timeline.values.putAll(mapOf(
            2 to message("message"),
            4 to message("no exact timestamp"),
            5 to StableContextCompaction(encryptedContent = "enc"),
        ))
        deps.timestamp.values.putAll(mapOf(2 to time, 5 to time))
        deps.latestIndex.value = 5
        withIndex(deps) { vm ->
            val window = vm.awaitWindow { it.indexes == listOf(2, 4, 5) }
            assertEquals(time, assertNotNull(window.entryAtOrNull(2)).timestamp)
            assertNull(assertNotNull(window.entryAtOrNull(4)).timestamp)
            assertEquals(time, assertNotNull(window.entryAtOrNull(5)).timestamp)
        }
    }

    test("scan failure publishes recoverable loadFailure, preserves live subscription, and recovers on retry") {
        val deps = IndexPorts(production = false)
        val failure = IllegalStateException("scan failed")
        deps.timeline.values[3] = message("recovered")
        deps.latestIndex.value = 3
        deps.timeline.rangeRead = { throw failure }
        val uncaught = mutableListOf<Throwable>()
        val owner = SupervisorJob()
        val ownerScope = CoroutineScope(
            Dispatchers.Unconfined + owner + CoroutineExceptionHandler { _, error -> uncaught += error },
        )
        val vm = createHistoryIndexViewModel(deps, ownerScope)
        try {
            // Keep the same live scan active between the one-shot failure and window observations.
            ownerScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.window.collect {} }
            val initialFailure = withTimeout(5_000) { checkNotNull(vm.loadFailure.first { it != null }) }
            assertEquals("scan failed", initialFailure.message)
            assertIs<IllegalStateException>(initialFailure.cause)
            assertEquals("scan failed", initialFailure.cause.message)
            assertFalse(initialFailure.isOlderPage)
            assertTrue(uncaught.isEmpty())
            assertEquals(emptyList(), vm.window.value.indexes)
            assertFalse(vm.contains(vm.window.value.generation, 3))

            // Retry recovers cleanly once storage is readable again.
            deps.timeline.rangeRead = null
            vm.retry()
            val recovered = vm.awaitWindow { it.indexes == listOf(3) }
            assertEquals("recovered", assertNotNull(recovered.entryAtOrNull(3)).summary)
            assertNull(vm.loadFailure.value)

            // Live subscription stays alive after a failure when new commits arrive.
            deps.timeline.values[5] = message("after live update")
            deps.timeline.rangeRead = { throw IllegalStateException("transient append error") }
            deps.latestIndex.value = 5
            val appendFailure = withTimeout(5_000) { checkNotNull(vm.loadFailure.first { it != null }) }
            assertEquals("transient append error", appendFailure.message)
            deps.timeline.rangeRead = null
            deps.timeline.values[6] = message("latest")
            deps.latestIndex.value = 6
            val live = vm.awaitWindow { it.indexes == listOf(3, 5, 6) }
            assertEquals("latest", assertNotNull(live.entryAtOrNull(6)).summary)
            assertNull(vm.loadFailure.value)
        } finally { vm.close(); owner.cancelAndJoin() }
    }

    test("older-page scan failure stops visibility spam and recovers on retry") {
        val deps = IndexPorts(production = false)
        for (i in 1..100) {
            deps.timeline.values[i] = message("msg $i")
        }
        deps.latestIndex.value = 100
        withIndex(deps, dispatcher = Dispatchers.Default) { vm ->
            val firstPage = vm.awaitWindow { it.indexes == (37..100).toList() }
            val olderFailure = IllegalStateException("older page unavailable")
            var olderAttempts = 0
            deps.timeline.rangeRead = { range ->
                if (range.last < 37) {
                    olderAttempts++
                    throw olderFailure
                }
                deps.timeline.values.keys.filter { it in range }.sorted()
            }
            vm.onRowVisible(firstPage.generation, 37)
            val failure = withTimeout(5_000) { checkNotNull(vm.loadFailure.first { it != null }) }
            assertTrue(failure.isOlderPage)
            assertIs<IllegalStateException>(failure.cause)
            assertEquals("older page unavailable", failure.cause.message)
            assertEquals(1, olderAttempts)

            // Repeated visibility notifications do not spam reads while failed.
            vm.onRowVisible(firstPage.generation, 37)
            assertEquals(1, olderAttempts)

            deps.timeline.rangeRead = null
            vm.retry()
            val full = vm.awaitWindow { it.indexes == (1..100).toList() }
            assertEquals("msg 1", assertNotNull(full.entryAtOrNull(1)).summary)
            assertNull(vm.loadFailure.value)
        }
    }

    test("detail mapping keeps image encrypted placeholders complete plans and hidden secrets") {
        val deps = IndexPorts(production = false)
        deps.timeline.values.putAll(mapOf(
            1 to StableDeveloperMessage(listOf(ContentItem.InputText("developer"), ContentItem.InputImage("image"))),
            2 to StableAgentMessage("one", "two", listOf(
                AgentMessageInputContent.InputText("private"), AgentMessageInputContent.EncryptedContent("cipher"),
            )),
            3 to StableAskUserEvent(
                askId = io.github.stream29.kodex.agentstorage.cleanmodels.AskId(1),
                arguments = RequestUserInputArgs(listOf(RequestUserInputQuestion(
                    "secret", "Credential", "Enter token", isSecret = true,
                ))),
                response = RequestUserInputResponse(mapOf(
                    "secret" to RequestUserInputAnswer(listOf("never-display-secret")),
                )),
            ),
            4 to StablePlanUpdate(callId = "plan", arguments = UpdatePlanArgs("Updated", listOf(
                PlanItemArg("done", StepStatus.Completed),
                PlanItemArg("current", StepStatus.InProgress),
                PlanItemArg("later", StepStatus.Pending),
            ))),
            5 to message(" \n "),
        ))
        deps.latestIndex.value = 5
        withIndex(deps) { vm ->
            val window = vm.awaitWindow { it.indexes == (1..5).toList() }
            assertEquals("developer[image]", assertNotNull(window.entryAtOrNull(1)).summary)
            assertEquals("Author: one\nRecipient: two\n\nprivate[encrypted content]", assertNotNull(window.entryAtOrNull(2)).detail.content)
            val secret = assertNotNull(window.entryAtOrNull(3)).detail.content
            assertTrue("[hidden]" in secret)
            assertFalse("never-display-secret" in secret)
            val plan = assertNotNull(window.entryAtOrNull(4)).detail
            assertEquals("Updated\n\n[x] done\n[>] current\n[ ] later", plan.content)
            assertEquals(listOf("done", "current", "later"), assertNotNull(plan.plan).arguments.plan.map { it.step })
            assertEquals("[empty]", assertNotNull(window.entryAtOrNull(5)).summary)
        }
    }

    test("initial scan loads only latest page and lazily prepends older pages on top row visibility") {
        val deps = IndexPorts(production = false)
        for (i in 1..150) {
            deps.timeline.values[i] = message("msg $i")
        }
        deps.latestIndex.value = 150
        withIndex(deps, dispatcher = Dispatchers.Default) { vm ->
            val firstPage = vm.awaitWindow { it.indexes == (87..150).toList() }
            assertEquals(listOf(0..150), deps.timeline.ranges.value)
            assertEquals("msg 90", assertNotNull(firstPage.entryAtOrNull(90)).summary)
            val fullWindow = coroutineScope {
                // Subscribe before triggering the scan. Resume inline on the publishing dispatcher
                // so the next visibility hint arrives before the previous scan can finish.
                val paging = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    val secondPage = vm.awaitWindow { it.indexes == (23..150).toList() }
                    assertEquals(firstPage.generation, secondPage.generation)
                    assertEquals(firstPage.revision, secondPage.revision)
                    assertEquals("msg 25", assertNotNull(secondPage.entryAtOrNull(25)).summary)
                    vm.onRowVisible(secondPage.generation, 25)
                    vm.awaitWindow { it.indexes == (1..150).toList() }
                }
                vm.onRowVisible(firstPage.generation, 90)
                paging.await()
            }
            assertEquals(listOf(0..150, 0..86, 0..22), deps.timeline.ranges.value)
            assertEquals("msg 1", assertNotNull(fullWindow.entryAtOrNull(1)).summary)
        }
    }

    test("silent final is not a row but still advances the older-page boundary") {
        val deps = IndexPorts(production = false)
        for (i in 1..150) deps.timeline.values[i] = message("msg $i")
        val seal = 87
        deps.timeline.values[seal] = StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)
        deps.latestIndex.value = 150
        withIndex(deps, dispatcher = Dispatchers.Default) { vm ->
            val first = vm.awaitWindow { it.indexes == (88..150).toList() }
            assertNull(first.entryAtOrNull(seal))
            vm.onRowVisible(first.generation, 88)
            val older = vm.awaitWindow { it.indexes == (23..150).filter { index -> index != seal } }
            assertNull(older.entryAtOrNull(seal))
            assertEquals("msg 86", assertNotNull(older.entryAtOrNull(86)).summary)
            assertEquals(listOf(0..150, 0..86), deps.timeline.ranges.value)
        }
    }

    test("unified index commits project summary compaction, ACP plan update, turn aborted, and runner gating") {
        val deps = IndexPorts(production = false, canRevertAndFork = MutableStateFlow(false))
        deps.timeline.values.putAll(mapOf(
            1 to StableSummaryCompaction(summary = "Handoff summary for next window."),
            2 to StableAcpPlanUpdate(arguments = UpdatePlanArgs(
                explanation = "ACP plan",
                plan = listOf(
                    PlanItemArg("inspect", StepStatus.Completed),
                    PlanItemArg("patch", StepStatus.InProgress),
                ),
            )),
            3 to StableTurnAborted(reason = TurnAbortReason.Failed, message = "Upstream timeout"),
        ))
        deps.latestIndex.value = 3
        withIndex(deps) { vm ->
            assertFalse(vm.canRevertAndFork.value)
            val window = vm.awaitWindow { it.indexes == listOf(1, 2, 3) }
            val compaction = assertNotNull(window.entryAtOrNull(1))
            assertEquals(HistoryIndexEntryKind.CompactionPoint, compaction.kind)
            assertEquals("Context compacted", compaction.summary)
            assertEquals("Handoff summary for next window.", compaction.detail.content)

            val plan = assertNotNull(window.entryAtOrNull(2))
            assertEquals(HistoryIndexEntryKind.PlanUpdate, plan.kind)
            assertEquals("patch", plan.summary)
            assertEquals("ACP plan\n\n[x] inspect\n[>] patch", plan.detail.content)
            assertIs<StableAcpPlanUpdate>(plan.detail.plan)

            val aborted = assertNotNull(window.entryAtOrNull(3))
            assertEquals(HistoryIndexEntryKind.TurnAborted, aborted.kind)
            assertEquals("Turn failed: Upstream timeout", aborted.summary)
            assertEquals("Turn failed", aborted.detail.titleOverride)
            assertEquals("Turn failed\n\nUpstream timeout", aborted.detail.content)
        }
    }

    test("schedule events, subagent-authored messages, and cancelled turns project aligned index metadata") {
        val deps = IndexPorts(production = false)
        deps.timeline.values.putAll(mapOf(
            1 to StableScheduleEvent(scheduleId = 7L, description = "Run nightly verification"),
            2 to StableUserMessage(
                content = listOf(ContentItem.InputText("Forwarded update")),
                authorAgentId = AgentId(42),
                authorName = "Worker",
            ),
            3 to StableTurnAborted(reason = TurnAbortReason.Failed, message = "Job was cancelled."),
            4 to StableTurnAborted(reason = TurnAbortReason.Cancelled, message = "ACP turn cancelled"),
        ))
        deps.latestIndex.value = 4
        withIndex(deps) { vm ->
            val window = vm.awaitWindow { it.indexes == listOf(1, 2, 3, 4) }
            val schedule = assertNotNull(window.entryAtOrNull(1))
            assertEquals(HistoryIndexEntryKind.ScheduleEvent, schedule.kind)
            assertEquals("Schedule #7: Run nightly verification", schedule.summary)
            assertEquals("Schedule #7\n\nRun nightly verification", schedule.detail.content)

            val subagentMessage = assertNotNull(window.entryAtOrNull(2))
            assertEquals(HistoryIndexEntryKind.UserMessage, subagentMessage.kind)
            assertEquals("Subagent Worker (#42)", subagentMessage.detail.titleOverride)

            val jobCancelled = assertNotNull(window.entryAtOrNull(3))
            assertEquals("Turn cancelled", jobCancelled.summary)
            assertEquals("Turn cancelled", jobCancelled.detail.titleOverride)
            assertEquals("Turn cancelled", jobCancelled.detail.content)

            val acpCancelled = assertNotNull(window.entryAtOrNull(4))
            assertEquals("Turn cancelled", acpCancelled.summary)
            assertEquals("Turn cancelled", acpCancelled.detail.content)
        }
    }
}

private fun message(text: String): IndexCommit = StableUserMessage(listOf(ContentItem.InputText(text)))

private class IndexPorts(
    production: Boolean = true,
    override val canRevertAndFork: MutableStateFlow<Boolean> = MutableStateFlow(true),
) : HistoryIndexDependencies {
    val timeline = FakeTimeline<IndexCommit>()
    val timestamp = FakeTimeline<Instant>()
    override val storage: KodexAgentStorage = object : KodexAgentStorage {
        override suspend fun currentHead() = TimelineHead(RevertClock(cacheNonce()), latestIndex())
        override suspend fun currentMainTrackFrontier() = MainTrackFrontier(RevertClock(cacheNonce()), TurnClock(0), latestIndex())
        override suspend fun latestIndex(): Int = latestIndex.value
        override suspend fun cacheNonce(): Long = 1L
        override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int = 0
        override suspend fun getFirstCommitsIn(
            range: IntRange,
            types: Set<AgentCommitType>,
            limit: Int,
            expectedRevertClock: RevertClock?,
        ): List<IndexedAgentCommit> = emptyList()
        override suspend fun getLastCommitsIn(
            range: IntRange,
            types: Set<AgentCommitType>,
            limit: Int,
            expectedRevertClock: RevertClock?,
        ): List<IndexedAgentCommit> =
            when (types) {
                AgentCommitType.IndexTypes -> timeline.indexesIn(range).mapNotNull { idx ->
                    timeline.values[idx]?.let { entry ->
                        val createdAt = timestamp.values[idx] ?: Instant.DISTANT_PAST
                        IndexedAgentCommit(idx, entry, createdAt)
                    }
                }.takeLast(limit)
                else -> emptyList()
            }
    }
    override val latestIndex = MutableStateFlow(-1)
    override val cacheNonce = if (production) MutableStateFlow(11L) else null
    override val externalWrite = MutableStateFlow(false)
    val scrolled = mutableListOf<Int>()
    override fun requestScrollToStorageIndex(index: Int) { scrolled += index }
}

private class FakeTimeline<T> {
    val values = mutableMapOf<Int, T>()
    val ranges = MutableStateFlow<List<IntRange>>(emptyList())
    var rangeRead: (suspend (IntRange) -> List<Int>)? = null
    suspend fun indexesIn(range: IntRange): List<Int> {
        ranges.update { it + listOf(range) }
        return rangeRead?.invoke(range) ?: values.keys.filter { it in range }.sorted()
    }
}

private suspend fun withIndex(
    deps: IndexPorts,
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    block: suspend (HistoryIndexViewModel) -> Unit,
) {
    val owner = SupervisorJob()
    val vm = createHistoryIndexViewModel(deps, CoroutineScope(dispatcher + owner))
    try { block(vm) } finally { vm.close(); withTimeout(5_000) { owner.cancelAndJoin() } }
}

private suspend fun HistoryIndexViewModel.awaitWindow(
    predicate: (io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow) -> Boolean,
) = withTimeout(5_000) { window.first(predicate) }

private suspend fun HistoryIndexViewModel.awaitInitial(production: Boolean) =
    awaitWindow { it.indexes == listOf(2) && (!production || it.revision > 0) }
