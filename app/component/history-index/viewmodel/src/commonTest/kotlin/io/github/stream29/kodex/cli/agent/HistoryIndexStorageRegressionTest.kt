@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val historyIndexViewModelTest by testSuite {
    test("a failed older page recovers at the same head and resumes paging") {
        val backing = HistoryTestStorage(testIndexSettings("retry"))
        repeat(201) { backing.commit(StableUserMessage(listOf(ContentItem.InputText("row $it")))) }
        val outage = IllegalStateException("history proxy returned 503")
        val ready = MutableStateFlow(true)
        val epoch = MutableStateFlow(0L)
        val readStorage = object : KodexAgentStorage by backing {
            override suspend fun getLastCommitsIn(
                range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                if (!ready.value) throw outage
                return backing.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = createHistoryIndexViewModel(object : HistoryIndexDependencies {
            override val storage = readStorage
            override val latestIndex = backing.latestIndexFlow
            override val cacheNonce = null
            override val externalWrite = MutableStateFlow(false)
            override val recoverySignal = epoch
            override val coreReady = ready
            override val isRetryableFailure: (Throwable) -> Boolean = { it.message == outage.message }
            override fun requestScrollToStorageIndex(index: Int) = Unit
        }, scope)
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    val initial = model.window.first { it.indexes.isNotEmpty() }
                    ready.value = false
                    model.onRowVisible(initial.generation, initial.indexes.first())
                    assertTrue(model.loadFailure.first { it != null }?.isOlderPage == true)
                    ready.value = true
                    epoch.value++
                    val recovered = model.window.first { it.indexes.size > initial.indexes.size }
                    assertNull(model.loadFailure.value)
                    model.onRowVisible(recovered.generation, recovered.indexes.first())
                    model.window.first { it.indexes.size > recovered.indexes.size }
                }
            }
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("message commits advance the head but are not index entries or checkout targets") {
        val storage = HistoryTestStorage(testIndexSettings("commit-notes"))
        val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("prompt"))))
        val main = storage.currentMainTrackFrontier()
        val note = storage.appendMessageCommit("progress\nnote", expectedRevertClock = RevertClock(0))
        assertEquals(prompt + 1, note.index)
        assertEquals(0, note.ordinal)
        assertEquals(note.index, storage.currentHead().headIndex)
        assertEquals(main, storage.currentMainTrackFrontier())
        assertFailsWith<RevertClockMismatchException> {
            storage.appendMessageCommit("stale", expectedRevertClock = RevertClock(1))
        }
        val terminal = storage.commit(StableTerminalExitedEvent(
            sessionId = 18, name = "Detached work", command = "./fixture",
            status = StableTerminalExitedEvent.Status.Disconnected,
        ))
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = storageIndex(storage, storage.latestIndexFlow, MutableStateFlow(false), scope, requestScroll = { error("Unexpected checkout") })
        try {
            val window = model.awaitIndexes(listOf(prompt))
            assertNull(window.entryAtOrNull(note.index))
            assertNull(window.entryAtOrNull(terminal))
            assertFalse(model.checkOut(window.generation, note.index))
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("index pages retain every ordinal and Go to forwards the selected storage row") {
        val storage = HistoryTestStorage(testIndexSettings("grouped"))
        repeat(70) { storage.commit(StableUserMessage(listOf(ContentItem.InputText("row $it")))) }
        val group = storage.commit(List(70) { StableUserMessage(listOf(ContentItem.InputText("part $it"))) })
        val requests = mutableListOf<Pair<Int, Int>>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = createHistoryIndexViewModel(object : HistoryIndexDependencies {
            override val storage = storage
            override val head = storage.head
            override val latestIndex = storage.latestIndexFlow
            override val cacheNonce = null
            override val externalWrite = MutableStateFlow(false)
            override fun requestScrollToStorageIndex(index: Int) = error("Expected an exact row request")
            override fun requestScrollToStorageRow(index: Int, ordinal: Int) { requests += index to ordinal }
        }, scope)
        try {
            val first = withContext(Dispatchers.Default) {
                withTimeout(5_000) { model.window.first { it.indexes.size == HistoryIndexPageSize } }
            }
            assertEquals((0..69).toList(), first.entriesAt(group).map { it.ordinal })
            assertTrue(model.checkOut(first.generation, group, 69))
            assertFalse(model.checkOut(first.generation, group, 70))
            assertEquals(listOf(group to 69), requests)
            model.onRowVisible(first.generation, first.indexes.first())
            val full = withContext(Dispatchers.Default) { withTimeout(5_000) { model.window.first { it.indexes.size == 71 } } }
            assertEquals(70, full.entriesAt(group).size)
            storage.revert(group + 1)
            val replacement = withContext(Dispatchers.Default) { withTimeout(5_000) { model.window.first { it.generation == 1L } } }
            assertFalse(model.checkOut(first.generation, group, 69))
            assertEquals(70, replacement.entriesAt(group).size)
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("completion is independently locatable in the parent index without making other Work a boundary") {
        val storage = HistoryTestStorage(testIndexSettings("fixture"))
        val entered = storage.commit(StableSubagentCreatedEvent(AgentId(90), "Reviewer", "inspect the output"))
        val legacy = storage.commit(StableSubagentCreatedEvent(AgentId(91)))
        storage.commit(StableTerminalExitedEvent(18, name = "Run index fixture", command = "./fixture", exitCode = 0))
        val acpTool = storage.commit(StableAcpToolCall(toolCallId = "tc-1", title = "Run external check"))
        val completed = storage.commit(StableSubagentCompletedEvent(AgentId(90)))
        val scrolled = mutableListOf<Int>()
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = storageIndex(
            storage, MutableStateFlow(completed), MutableStateFlow(false), scope,
            requestScroll = { scrolled.add(it) },
        )
        try {
            val window = model.awaitIndexes(listOf(entered, legacy, completed))
            assertNull(window.entryAtOrNull(acpTool))
            assertFalse(model.checkOut(window.generation, acpTool))
            val spawn = assertNotNull(window.entryAtOrNull(entered))
            assertEquals(AgentId(90), spawn.createdChildAgentId)
            assertEquals("Subagent Reviewer (#90) created", spawn.summary)
            assertEquals("Subagent created", spawn.detail.titleOverride)
            val legacySpawn = assertNotNull(window.entryAtOrNull(legacy))
            assertEquals(AgentId(91), legacySpawn.createdChildAgentId)
            assertEquals("Subagent #91 created", legacySpawn.summary)
            assertEquals("Subagent created", legacySpawn.detail.titleOverride)
            assertTrue(window.entries.none { '\u00B7' in it.summary || '\u00B7' in it.detail.content })
            assertFalse("inspect the output" in spawn.detail.content)
            val notice = assertNotNull(window.entryAtOrNull(completed))
            assertNull(notice.createdChildAgentId)
            assertEquals(HistoryIndexEntryKind.AgentMessage, notice.kind)
            assertEquals("Subagent completed", notice.detail.titleOverride)
            assertEquals("Subagent #90 completed (success)", notice.detail.content)
            assertTrue(model.checkOut(window.generation, completed))
            assertEquals(listOf(completed), scrolled)
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("exact entry timestamps replace missing values after invalidation") {
        val storage = HistoryTestStorage(testIndexSettings("test"))
        val time = kotlin.time.Instant.parse("2026-09-08T01:02:03Z")
        storage.commit(StableUserMessage(listOf(ContentItem.InputText("message"))), kotlin.time.Instant.DISTANT_PAST)
        storage.commit(StableContextCompaction(encryptedContent = "enc"), kotlin.time.Instant.DISTANT_PAST)
        val latest = MutableStateFlow(2)
        val state = MutableStateFlow<Boolean>(false)
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = storageIndex(storage, latest, state, scope)
        try {
            val initialWindow = model.awaitIndexes(listOf(1, 2))
            assertNull(assertNotNull(initialWindow.entryAtOrNull(1)).timestamp)
            assertNull(assertNotNull(initialWindow.entryAtOrNull(2)).timestamp)
            state.value = true
            storage.revert(1)
            storage.commit(
                StableUserMessage(listOf(ContentItem.InputText("message"))),
                time + 1.seconds,
            )
            storage.commit(
                StableContextCompaction(encryptedContent = "enc"),
                time + 2.seconds,
            )
            state.value = false
            val refreshed = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5.seconds) {
                    model.window.first { it.revision > initialWindow.revision }
                }
            }
            assertEquals(time + 1.seconds, assertNotNull(refreshed.entryAtOrNull(1)).timestamp)
            assertEquals(time + 2.seconds, assertNotNull(refreshed.entryAtOrNull(2)).timestamp)
            storage.revert(1)
            latest.value = 0
            model.awaitIndexes(emptyList())
            assertFalse(model.contains(refreshed.generation, 1))
        } finally {
            scope.cancelAndJoin()
        }
    }

    test("an Index user message with an image does not offer editable text") {
        val storage = HistoryTestStorage(testIndexSettings("test"))
        storage.commit(StableUserMessage(listOf(ContentItem.InputText("  line\n"), ContentItem.OutputText(" next "))))
        storage.commit(StableUserMessage(listOf(ContentItem.InputText("caption"), ContentItem.InputImage("https://example.invalid/image"))))
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val model = storageIndex(
                storage, MutableStateFlow(2), MutableStateFlow<Boolean>(false), scope,
            )
            val window = model.awaitIndexes(listOf(1, 2))
            assertEquals("  line\n next ", window.entryAtOrNull(1)?.editableUserText)
            val image = assertNotNull(window.entryAtOrNull(2))
            assertEquals("caption[image]", image.summary)
            assertNull(image.editableUserText)
        } finally {
            scope.cancelAndJoin()
        }
    }

    test("tracks sparse index entries incrementally and invalidates on revert") {
        coroutineScope {
            val storage = HistoryTestStorage(
                testIndexSettings("test"),
            )
            val latestIndex = MutableStateFlow(0)
            val agentState = MutableStateFlow<Boolean>(false)
            val cacheNonce = MutableStateFlow(11L)
            val childScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val viewModel = storageIndex(
                storage = storage,
                latestIndex = latestIndex,
                agentState = agentState,
                scope = childScope,
                cacheNonce = cacheNonce,
            )
            try {
                assertEquals(emptyList(), viewModel.awaitIndexes(emptyList()).indexes)

                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                storage.commit(
                    StableUserMessage(
                        content = listOf(ContentItem.InputText("question\nwith   spaces")),
                    ),
                )
                storage.commit(StableTerminalExitedEvent(37, name = "Run pagination fixture", command = "./fixture", exitCode = 0))
                latestIndex.value = 3
                val firstWindow = viewModel.awaitIndexes(listOf(2))
                assertNull(firstWindow.entryAtOrNull(3))
                assertEquals(
                    "question with spaces",
                    assertNotNull(firstWindow.entryAtOrNull(2)).summary,
                )
                assertEquals("question\nwith   spaces", firstWindow.entryAtOrNull(2)?.editableUserText)

                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("answer")),
                        phase = MessagePhase.FinalAnswer,
                    ),
                )
                latestIndex.value = 5
                val appended = viewModel.awaitIndexes(listOf(2, 5))
                assertEquals(
                    HistoryIndexEntryKind.UserMessage,
                    assertNotNull(appended.entryAtOrNull(2)).kind,
                )
                assertEquals(
                    HistoryIndexEntryKind.AssistantFinal,
                    assertNotNull(appended.entryAtOrNull(5)).kind,
                )
                assertNull(appended.entryAtOrNull(5)?.editableUserText)

                storage.revert(4)
                latestIndex.value = 3
                cacheNonce.value = 12L
                val reverted = viewModel.awaitGenerationAtLeast(12)
                assertEquals(12L, reverted.generation)
                assertEquals(listOf(2), reverted.indexes)

                storage.revert(2)
                storage.commit(
                    StableUserMessage(
                        content = listOf(ContentItem.InputText("rewritten")),
                    ),
                )
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                cacheNonce.value = 13L
                val refreshed = viewModel.awaitGenerationAtLeast(13)
                assertEquals(
                    "rewritten",
                    assertNotNull(refreshed.entryAtOrNull(2)).summary,
                )
            } finally {
                childScope.cancelAndJoin()
            }
        }
    }

    test("projects summaries and complete hover details") {
        coroutineScope {
            val storage = HistoryTestStorage(
                testIndexSettings("test"),
            )
            val latestIndex = MutableStateFlow(8)
            val agentState = MutableStateFlow<Boolean>(false)
            storage.commit(StableContextCompaction(encryptedContent = "enc"))
            storage.commit(
                StableDeveloperMessage(
                    content = listOf(
                        ContentItem.InputText("developer"),
                        ContentItem.InputImage("image"),
                    ),
                ),
            )
            storage.commit(
                StableAgentMessage(
                    author = "one",
                    recipient = "two",
                    content = listOf(
                        AgentMessageInputContent.InputText("private"),
                        AgentMessageInputContent.EncryptedContent("ciphertext"),
                    ),
                ),
            )
            storage.commit(
                StableAskUserEvent(
                    askId = AskId(1),
                    arguments = RequestUserInputArgs(
                        questions = listOf(
                            RequestUserInputQuestion(
                                id = "secret",
                                header = "Credential",
                                question = "Enter token",
                                isSecret = true,
                                options = listOf(
                                    RequestUserInputQuestionOption(
                                        label = "Saved",
                                        description = "Use saved token",
                                    ),
                                ),
                            ),
                        ),
                    ),
                    response = RequestUserInputResponse(
                        answers = mapOf(
                            "secret" to RequestUserInputAnswer(listOf("do-not-render")),
                        ),
                    ),
                ),
            )
            storage.commit(
                StablePlanUpdate(
                    callId = "plan",
                    arguments = UpdatePlanArgs(
                        explanation = "Updated",
                        plan = listOf(
                            PlanItemArg("done", StepStatus.Completed),
                            PlanItemArg("current", StepStatus.InProgress),
                            PlanItemArg("later", StepStatus.Pending),
                        ),
                    ),
                ),
            )
            storage.commit(
                StablePlanUpdate(
                    callId = "pending-plan",
                    arguments = UpdatePlanArgs(
                        plan = listOf(
                            PlanItemArg("first", StepStatus.Pending),
                            PlanItemArg("second", StepStatus.Pending),
                        ),
                    ),
                ),
            )
            storage.commit(StableUserMessage(content = emptyList()))
            storage.commit(
                StableAssistantMessage(
                    content = listOf(ContentItem.OutputText("plain")),
                ),
            )

            val childScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val viewModel = storageIndex(
                storage = storage,
                latestIndex = latestIndex,
                agentState = agentState,
                scope = childScope,
            )
            try {
                val window = viewModel.awaitIndexes((1..8).toList())
                assertEquals("Context compacted", assertNotNull(window.entryAtOrNull(1)).summary)
                assertEquals("developer[image]", assertNotNull(window.entryAtOrNull(2)).summary)
                assertEquals(
                    "private[encrypted content]",
                    assertNotNull(window.entryAtOrNull(3)).summary,
                )
                assertEquals("Enter token", assertNotNull(window.entryAtOrNull(4)).summary)
                assertEquals("current", assertNotNull(window.entryAtOrNull(5)).summary)
                assertEquals("first", assertNotNull(window.entryAtOrNull(6)).summary)
                assertEquals("[empty]", assertNotNull(window.entryAtOrNull(7)).summary)
                assertEquals(
                    HistoryIndexEntryKind.AssistantFinal,
                    assertNotNull(window.entryAtOrNull(8)).kind,
                )

                val agentDetail = assertNotNull(window.entryAtOrNull(3)).detail.content
                assertEquals(
                    "Author: one\nRecipient: two\n\nprivate[encrypted content]",
                    agentDetail,
                )
                val requestDetail = assertNotNull(window.entryAtOrNull(4)).detail.content
                assertEquals(true, requestDetail.contains("Enter token"))
                assertEquals(true, requestDetail.contains("[hidden]"))
                assertEquals(false, requestDetail.contains("do-not-render"))
                assertEquals(
                    "Updated\n\n[x] done\n[>] current\n[ ] later",
                    assertNotNull(window.entryAtOrNull(5)).detail.content,
                )
            } finally {
                childScope.cancelAndJoin()
            }
        }
    }

    test("hidden HistoryIndex performs zero reads until observed and preserves active menu reference syncing") {
        val backing = HistoryTestStorage(testIndexSettings("hidden-index"))
        val first = backing.commit(StableUserMessage(listOf(ContentItem.InputText("first"))))
        var reads = 0
        val countingStorage = object : KodexAgentStorage by backing {
            override suspend fun getLastCommitsIn(
                range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                reads++
                return backing.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = createHistoryIndexViewModel(object : HistoryIndexDependencies {
            override val storage = countingStorage
            override val head = backing.head
            override val latestIndex = backing.latestIndexFlow
            override val cacheNonce = null
            override val externalWrite = MutableStateFlow(false)
            override fun requestScrollToStorageIndex(index: Int) = Unit
        }, scope)
        try {
            // While sidebar is hidden and no menu observes window/loadFailure, head updates trigger 0 storage reads.
            val second = backing.commit(StableUserMessage(listOf(ContentItem.InputText("second"))))
            withContext(Dispatchers.Default) { delay(100) }
            assertEquals(0, reads, "Hidden HistoryIndex must perform zero reads without active consumers")

            // Sidebar mounts -> catches up immediately.
            coroutineScope {
                val sidebar = launch(Dispatchers.Default) { model.window.collect {} }
                val synced = withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { model.window.first { it.indexes == listOf(first, second) } }
                }
                assertTrue(reads > 0)

                // Active menu references window while sidebar hides -> stays synced on commits & reverts.
                val menu = launch(Dispatchers.Default) { model.window.collect {} }
                sidebar.cancelAndJoin()
                val third = backing.commit(StableUserMessage(listOf(ContentItem.InputText("third"))))
                val withMenu = withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { model.window.first { it.indexes == listOf(first, second, third) } }
                }
                assertEquals(synced.generation, withMenu.generation)

                // Menu dismisses too -> returns to 0 consumers, further head changes perform 0 reads.
                menu.cancelAndJoin()
                withContext(Dispatchers.Default) { delay(50) }
                val readsWhileHidden = reads
                backing.commit(StableUserMessage(listOf(ContentItem.InputText("fourth"))))
                backing.revert(third)
                withContext(Dispatchers.Default) { delay(100) }
                assertEquals(readsWhileHidden, reads, "Unobserved HistoryIndex must stop syncing after sidebar and menu close")
            }
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }
}

private suspend fun HistoryIndexViewModel.awaitIndexes(
    expected: List<Int>,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    withTimeout(5.seconds) {
        window.first { state -> state.indexes == expected }
    }
}

private suspend fun HistoryIndexViewModel.awaitGenerationAtLeast(
    expected: Long,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    withTimeout(5.seconds) {
        window.first { state -> state.generation >= expected }
    }
}

/** Real in-memory storage with the old local-generation and production-nonce regression modes. */
private fun storageIndex(
    storage: KodexAgentStorage,
    latestIndex: StateFlow<Int>,
    agentState: StateFlow<Boolean>,
    scope: CoroutineScope,
    cacheNonce: StateFlow<Long>? = null,
    requestScroll: (Int) -> Unit = {},
): HistoryIndexViewModel = createHistoryIndexViewModel(object : HistoryIndexDependencies {
    override val storage = storage
    override val latestIndex = latestIndex
    override val cacheNonce = cacheNonce
    override val externalWrite = agentState
    override fun requestScrollToStorageIndex(index: Int) = requestScroll(index)
}, scope)

private fun testIndexSettings(model: String): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("env-test", "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
)
