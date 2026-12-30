package io.github.stream29.kodex.provider.llm.gemini

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*
import kotlin.time.Instant

val geminiLlmProviderCompactionFallbackTest by testSuite {
    fun geminiObservation(id: String, outcome: String, reason: String? = null) =
        StableResponsesObservation(
            TokenCountDiagnostics(
                responses = ResponsesRequestDiagnostics(
                    logicalRequestId = id,
                    providerId = "gemini",
                    startedAt = "2026-12-20T00:00:00Z",
                    durationNs = 1L,
                    outcome = "Gemini:$outcome",
                    attempts = emptyList(),
                    reason = reason,
                ),
            ),
        )

    fun geminiSteps(scope: String = "scope") =
        StableGeminiModelSteps(scope = scope, steps = emptyList(), callIds = emptyList(), readableMessageCount = 0)

    test("single-window compaction splits only proven delivered history and respects legacy format gate") {
        suspend fun runCase(writeNewFormat: Boolean, drift: Boolean) {
            val settings = testGeminiSettings()
            val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(602))
            val previousInput = testUserMessage("previous input")
            val previousTool = testCompletedTool(testFunctionCall("pic", "c1"), "AAAA".repeat(2048))
            val previousAnswer = testAssistantMessage("previous answer".repeat(100))
            val unanswered = testUserMessage("short")
            storage.appendTestCommits(previousInput, previousTool)
            storage.appendTestCommits(geminiObservation("req-1", "DispatchPending", GEMINI_PURE_DISPATCH))
            storage.appendTestCommits(geminiSteps(), previousAnswer, geminiObservation("req-1", "Success"))
            storage.appendTestCommits(unanswered)
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            val stamp = Instant.parse("2026-12-20T02:00:00Z")
            suspend fun note(message: String, source: String) =
                storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, message, source, stamp)
            note("progress", "control:note")
            val head = storage.currentHead().headIndex
            val modelWindow = storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
            val before = assertNotNull(safeProjection(modelWindow.geminiWindowRows(storage.agentId, frontier.revertClock), null))
            val window = recoveryWindow(owner, settings, modelWindow, writeNewFormat = writeNewFormat, budget = 1L)
            window.rejected(before)
            assertFailsWith<IllegalStateException> { window.checkRetry(before) }
            val extra = if (drift) {
                val index = note("next", "control:next")
                storage.getFirstCommitsIn(index..index).single()
            } else null
            if (!writeNewFormat) {
                assertFalse(window.forced(frontier, settings))
                assertEquals(frontier, storage.currentMainTrackFrontier())
                return
            }
            assertTrue(window.forced(frontier, settings))
            val afterWindow = storage.modelWindowAt(
                TimelineHead(frontier.revertClock, storage.currentHead().headIndex),
                GeminiWindowTypes,
            )
            val after = assertNotNull(safeProjection(afterWindow.geminiWindowRows(storage.agentId, frontier.revertClock), null))
            window.checkRetry(after)
            assertTrue(after.sumOf { it.toString().length } < before.sumOf { it.toString().length })
            val point = assertIs<CompactionPoint.Pruned>(
                storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single(),
            )
            val inner = assertIs<CompactionPoint.Handoff>(point.items.first())
            if (extra != null) {
                assertEquals(extra.commitIndex, inner.throughCommitIndex)
                assertEquals(extra.partIndex, inner.throughPartIndex)
            }
            val expectedActive = listOfNotNull<AgentCommit>(
                unanswered,
                IndexEvent.NoSteer.ProgressNote("progress"),
                extra?.let { IndexEvent.NoSteer.ProgressNote("next") },
            )
            assertEquals(expectedActive, point.items.drop(1))
            val state = assertNotNull(point.windowState)
            assertEquals(1, state.v)
            assertEquals(listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)), state.groups)
            // Because unanswered is an active inbound in W', old/closed anchors are suppressed.
            assertNull(state.anchor)
            assertTrue(previousInput in inner.retainedItems)
            // Active unanswered input must never be duplicated into retained history.
            assertEquals(0, inner.retainedItems.count { it == unanswered })
            // Second rejection retreats optional retained history while keeping every active item intact.
            val nextWindow = recoveryWindow(
                owner, settings, afterWindow, writeNewFormat = true,
                budget = after.sumOf { it.toString().length }.let { (it + 2) / 3 } - 1L,
            )
            nextWindow.rejected(after)
            assertTrue(nextWindow.forced(storage.currentMainTrackFrontier(), settings))
            val secondPoint = assertIs<CompactionPoint.Pruned>(
                storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single(),
            )
            assertEquals(expectedActive, secondPoint.items.drop(1))
            val secondAfter = assertNotNull(
                safeProjection(
                    storage.modelWindowAt(
                        TimelineHead(frontier.revertClock, storage.currentHead().headIndex),
                        GeminiWindowTypes,
                    ).geminiWindowRows(storage.agentId, frontier.revertClock),
                    null,
                ),
            )
            nextWindow.checkRetry(secondAfter)
        }
        runCase(writeNewFormat = false, drift = false)
        runCase(writeNewFormat = true, drift = false)
        runCase(writeNewFormat = true, drift = true)
    }

    test("unproven stored dispatch never marks prior input delivered and opaque Native replays portably") {
        val settings = testGeminiSettings()
        val kept = testUserMessage("kept text")
        val largeOld = testAssistantMessage("older answer ".repeat(80))
        val deliveredTool = testCompletedTool(testFunctionCall("read", "c1"), "img")
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(603))
        storage.appendTestCommits(
            CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(kept, largeOld)),
            deliveredTool,
        )
        storage.appendTestCommits(geminiObservation("stored-1", "DispatchPending", GEMINI_STORED_DISPATCH))
        storage.appendTestCommits(geminiSteps(), geminiObservation("stored-1", "Success"))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val head = storage.currentHead().headIndex
        val modelWindow = storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
        val rows = modelWindow.geminiWindowRows(storage.agentId, frontier.revertClock)
        val projected = assertNotNull(safeProjection(rows, null))
        assertEquals(1, projected.count { step ->
            step["content"]?.jsonArray?.any { it.jsonObject["text"]?.jsonPrimitive?.content == "kept text" } == true
        })
        assertTrue(projected.any { step ->
            step["type"]?.jsonPrimitive?.content == "user_input" &&
                step["content"]?.jsonArray?.any {
                    it.jsonObject["text"]?.jsonPrimitive?.content?.contains("compacted") == true
                } == true
        })
        assertTrue(projected.none { it.toString().contains("opaque") })
        // Derive contextWindow from the rendered prefix + projection so T < fullCost == E
        // regardless of CLI/instruction copy length; switch preparation evaluates E, not T.
        val prefixSource = testPrefix()
        val systemText = listOf(settings.instructions, prefixSource.resolve(settings).renderBuiltIn())
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val fullCost = (systemText.length.toLong() + projected.sumOf { it.toString().length.toLong() } + 2L) / 3L
        val fitWindow = (fullCost * 100L + 94L) / 95L
        val slug = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model
        val fitModel = ModelInfo(slug = slug, displayName = "model", contextWindow = fitWindow)
        assertTrue(checkNotNull(fitModel.compactionThreshold()) < fullCost)
        assertEquals(fullCost, fitModel.effectiveContextWindow())
        val activeRows = buildList {
            modelWindow.checkpoint?.let(::add)
            addAll(modelWindow.suffix.filter { it.commit.commitType in CommitType.IndexCommitTypes + CommitType.WorkCommitTypes })
        }
        val through = modelWindow.suffix.lastOrNull()?.position ?: checkNotNull(modelWindow.checkpoint).position
        val continuation = modelWindow.suffix.lastOrNull { it.commit is Continuation }?.let { row ->
            row.activeContinuationAfter(modelWindow.checkpoint?.position)?.let { IndexedContinuation(row.commitIndex, row.partIndex, it) }
        }
        val frozen = FrozenSwitchWindow(storage, frontier, head, through, activeRows, continuation, emptyList(), prefixSource, true, modelWindow)
        suspend fun preparePlan(model: ModelInfo): SwitchWindowPlan {
            val target = GeminiExecutionTarget(
                "gemini", "test-key", false,
                baseModels = listOf(model),
                catalogIdentity = Any(),
            )
            val recovery = GeminiRecovery({ target }, emptyList(), writeNewFormat = false)
            return assertNotNull(recovery.replay.prepare(settings, settings, frozen).preparedPlanOrNull())
        }
        val plan = preparePlan(fitModel)
        assertEquals(SwitchWindowKind.ReplayWindow, plan.kind)
        assertNull(plan.checkpoint)
        val overModel = fitModel.copy(contextWindow = fitWindow - 1L)
        assertEquals(fullCost - 1L, overModel.effectiveContextWindow())
        val overPlan = preparePlan(overModel)
        val overKind = assertIs<SwitchWindowKind.FreshWindow>(overPlan.kind)
        val overPoint = assertIs<CompactionPoint.Pruned>(overPlan.checkpoint)
        assertEquals(overPoint, overKind.checkpoint)
        assertNull(overPoint.windowState)
        assertEquals(listOf<AgentCommit>(deliveredTool), overPoint.items.drop(1))
        val overInner = assertIs<CompactionPoint.Handoff>(overPoint.items.first())
        assertEquals(listOf<CompactionRetainedItem>(kept), overInner.retainedItems)
        // Without a prior step in the window, store=true cannot prove delivery of deliveredTool; active work stays protected.
        val window = recoveryWindow(owner, settings, modelWindow, writeNewFormat = true, budget = 1L)
        assertTrue(window.forced(frontier, settings))
        val point = assertIs<CompactionPoint.Pruned>(
            storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single(),
        )
        assertEquals(listOf<AgentCommit>(deliveredTool), point.items.drop(1))
        val inner = assertIs<CompactionPoint.Handoff>(point.items.first())
        assertEquals(1, inner.retainedItems.count { it == kept })
        assertTrue(largeOld !in inner.retainedItems)
    }

    test("unconfirmed dispatches and active retries block lossy compaction and switch replacement") {
        val settings = testGeminiSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(604))
        storage.appendTestCommits(testUserMessage("input"), testCompletedTool(testFunctionCall("pic", "c1"), "AAAA".repeat(256)))
        storage.appendTestCommits(geminiObservation("pending-1", "DispatchPending", GEMINI_PURE_DISPATCH))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val head = storage.currentHead().headIndex
        val modelWindow = storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
        assertTrue(modelWindow.samplingEvidence().blocksCompaction)
        val window = recoveryWindow(owner, settings, modelWindow, writeNewFormat = true, budget = 1L)
        assertFailsWith<IllegalStateException> { window.primary(CompactionTrigger.Manual) }
        assertFalse(window.preCompact(frontier))
        assertFalse(window.forced(frontier, settings))
        assertEquals(frontier, storage.currentMainTrackFrontier())

        val target = GeminiExecutionTarget(
            "gemini", "test-key", false,
            baseModels = listOf(ModelInfo(slug = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model, displayName = "model", contextWindow = 100L)),
            catalogIdentity = Any(),
        )
        val recovery = GeminiRecovery({ target }, emptyList(), writeNewFormat = true)
        val activeRows = modelWindow.suffix.filter { it.commit.commitType in CommitType.IndexCommitTypes + CommitType.WorkCommitTypes }
        val frozen = FrozenSwitchWindow(
            storage, frontier, head, modelWindow.suffix.last().position, activeRows, null, emptyList(), testPrefix(), true, modelWindow,
        )
        val plan = assertNotNull(recovery.replay.prepare(settings, settings, frozen).preparedPlanOrNull())
        assertEquals(SwitchWindowKind.ReplayWindow, plan.kind)
        assertNull(plan.checkpoint)
        assertIs<SwitchProgressability.Blocked>(plan.progressability)
    }

    test("pre-checkpoint Final rows never leak into current-window reduction") {
        val settings = testGeminiSettings()
        val prefixUser = testUserMessage("old final context")
        val prefixFinal = testAssistantMessage("old final answer")
        val currentUser = testUserMessage("current question")
        suspend fun reduceWithPrefix(includeOld: Boolean): List<JsonObject> {
            val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(605))
            if (includeOld) {
                storage.appendTestCommits(prefixUser)
                storage.appendTestCommits(prefixFinal)
            }
            storage.appendTestCommits(CompactionPoint.Handoff(1L, 0, listOf(testUserMessage("retained"))))
            storage.appendTestCommits(currentUser)
            val head = storage.currentHead()
            val window = storage.modelWindowAt(TimelineHead(head.revertClock, head.headIndex), GeminiWindowTypes)
            return assertNotNull(safeProjection(window.geminiWindowRows(storage.agentId, head.revertClock), null))
        }
        assertEquals(reduceWithPrefix(includeOld = false), reduceWithPrefix(includeOld = true))
    }

    test("direct terminal settlement removes the pending record and publishes the completed tool together") {
        val storage = testStateStorage()
        storage.appendTestCommits(testUserMessage("input"))
        val frontier = storage.beginTurn().second
        val args = SpawnTerminalArguments(cmd = "echo hi", name = "hi", timeout = 30L)
        val now = Instant.parse("2026-12-20T03:00:00Z")
        val pending = PendingSpawnTerminalAwait(
            callId = "call-term-1", arguments = args, terminalId = ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA"),
            startedAt = now, timeoutAt = Instant.parse("2026-12-20T03:00:30Z"),
        )
        storage.addPendingIfAt(frontier.revertClock, frontier.turnClock, pending, now)
        val completed = StableSpawnTerminal(callId = "call-term-1", arguments = args,
            result = StableSpawnTerminalResult.Failure("done"))
        val index = storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, pending, completed, now)
        assertEquals(listOf<AgentCommit>(Snapshot.PendingTools(emptyList()), completed), storage.groupAt(index))
        assertEquals(AgentState.ToolCompleted, storage.testState())
    }
}

private suspend fun recoveryWindow(
    owner: TestTurnOwner,
    settings: KodexAgentSettings,
    modelWindow: ModelWindow,
    writeNewFormat: Boolean = false,
    budget: Long? = 1L,
    contextWindow: Long = 4096L,
): GeminiRecoveryWindow {
    val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
    val target = GeminiExecutionTarget(
        config.providerId, "test-key", false,
        baseModels = listOf(ModelInfo(slug = config.model, displayName = "model", contextWindow = contextWindow)),
        catalogIdentity = Any(),
    )
    val recovery = GeminiRecovery({ target }, emptyList(), writeNewFormat = writeNewFormat)
    val host = owner.modelRequest()
    val context = RequestContext("", JsonObject(emptyMap()), emptyList(), budget)
    return GeminiRecoveryWindow(recovery, host).apply {
        prepare(host.currentFrontier(), settings, recovery.binding(settings), context, host.storage.currentHead().headIndex, modelWindow)
    }
}
