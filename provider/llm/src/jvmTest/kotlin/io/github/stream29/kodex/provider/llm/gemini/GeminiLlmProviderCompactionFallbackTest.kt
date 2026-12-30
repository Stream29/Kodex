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
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.responses.responsesReceipt
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import javax.net.ssl.SSLSession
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

    val settingsA = testGeminiSettings()
    fun target(generation: String? = "generation-1", window: Long = 16_384L, identity: Any = Any()) =
        GeminiExecutionTarget(
            "gemini", "test-key", true,
            baseModels = listOf(ModelInfo(
                slug = (settingsA.runner as AgentRunnerSettings.Gemini).providerConfig.value.model,
                displayName = "model", contextWindow = window,
            )),
            catalogIdentity = identity,
            privateBindingGeneration = generation,
        )

    test("2878 ACP history projects as readable events and switches into a sendable Gemini window") {
        val source = settingsA.copy(runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap())))
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(2878))
        storage.appendAcp2878History()
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val head = storage.currentHead()
        val old = storage.modelWindowAt(head, GeminiWindowTypes)
        val before = assertNotNull(safeProjection(old.geminiWindowRows(storage.agentId, head.revertClock), null))
        val provider = target()
        val protocol = GeminiLlmProvider({ provider }, emptyList(), client = GeminiInteractionsClient { request ->
            assertEquals("POST", request.method())
            assertEquals("text/event-stream", request.headers().firstValue("Accept").orElseThrow())
            assertTrue(request.bodyPublisher().orElseThrow().contentLength() > 0L)
            gemini2878Response(request)
        })
        val recovery = GeminiRecovery({ provider }, emptyList())
        val binding = recovery.binding(settingsA)
        val context = recovery.requestContext(settingsA, testPrefix(), binding)
        val capacity = assertNotNull(binding.effectiveWindow)
        assertTrue(context.cost(before) > capacity)
        val result = assertIs<SwitchLlmResult.Applied>(protocol.reconfigure(
            owner.modelRequest(), frontier, source, settingsA, testPrefix(),
            emptyList(), emptyList(), resume = true, commandId = "switch-to-gemini",
        ))
        val batch = storage.groupAt(result.commitIndex)
        assertTrue(batch.none { it is ArchivedLog })
        val expanded = batch.filterIsInstance<CompactionPoint>().single().expandWindow()
        val handoff = assertIs<CompactionPoint.Handoff>(expanded.artifact)
        assertEquals(head.headIndex, handoff.throughCommitIndex)
        assertEquals(listOf<AgentCommit>(testUserMessage("continue")), expanded.active)
        val after = storage.modelWindowAt(storage.currentHead(), GeminiWindowTypes)
        val input = assertNotNull(safeProjection(after.geminiWindowRows(storage.agentId, frontier.revertClock), null))
        assertTrue(input.isNotEmpty() && context.cost(input) < capacity)
        val budget = AutoMaintenanceBudget()
        protocol.maintainContext(owner.modelRequest(), testPrefix(), AutoMaintenancePoint.BeforeConsumeSteer, budget)
        protocol.compactManual(owner.modelRequest(), testPrefix())
        val resumed = storage.modelWindowAt(storage.currentHead(), GeminiWindowTypes)
        val replay = assertNotNull(safeProjection(resumed.geminiWindowRows(storage.agentId, frontier.revertClock), null))
        assertTrue(replay.isNotEmpty() && context.cost(replay) < capacity)

        val beforeSampling = storage.currentHead()
        val events = mutableListOf<AgentStreamEvent>()
        val control = object : RequestControl by owner {
            override fun observePreemptingControl() = MutableSharedFlow<Unit>()
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                val pending = storage.groupAt(storage.currentHead().headIndex).mapNotNull { it.responsesReceipt()?.responses }
                assertEquals("Gemini:DispatchPending", pending.single().outcome)
                return block(ProviderStreamSink { events.add(it) })
            }
        }
        // The wire reader runs on IO. Keep its enclosing deadline on the same real
        // clock instead of letting the test scheduler skip it while IO is running.
        val outcome = withContext(Dispatchers.Default) {
            protocol.requestLlmStep(
                ModelRequest(owner, control, owner), ProviderTurn(resumeRequested = true), testPrefix(),
                continuation = null, budget = budget,
            )
        }
        assertEquals(RequestFinish.Finish, assertIs<SamplingOutcome.Finished>(outcome).response.finish)
        assertEquals("resumed-2878", events.filterIsInstance<AgentStreamEvent.TextDelta>().joinToString("") { it.delta })
        val end = storage.currentMainTrackFrontier()
        assertTrue(end.mainTrackIndex > beforeSampling.headIndex)
        val written = storage.getCommitsIn(
            (beforeSampling.headIndex + 1L)..end.mainTrackIndex, expectedRevertClock = frontier.revertClock,
        )
        val receipts = written.mapNotNull { it.commit.responsesReceipt()?.responses }
        assertEquals(listOf("Gemini:DispatchPending", "Gemini:Success"), receipts.map { it.outcome })
        assertEquals(receipts.first().logicalRequestId, receipts.last().logicalRequestId)
        assertEquals(200, receipts.last().attempts.single().httpStatus)
        val final = written.single { it.commit is AssistantMessage.Final }
        assertEquals(end.mainTrackIndex, final.commitIndex)
        assertEquals(testAssistantMessage("resumed-2878"), final.commit)
        assertTrue(written.none { it.commit is ArchivedLog })
    }

    test("cross-binding Gemini checkpoint preserves the complete active tool group without Responses ciphertext") {
        val source = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(611))
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "old-cipher"))
        val pending = testUserMessage("unanswered")
        val tool = testCompletedTool(testFunctionCall("pic", "c1"), "AAAA")
        storage.appendTestCommits(CompactionPoint.Summary("old ".repeat(24_000)))
        storage.appendTestCommits(pending, secret, tool)
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val provider = target()
        val protocol = GeminiLlmProvider({ provider }, emptyList())
        val result = assertIs<SwitchLlmResult.Applied>(protocol.reconfigure(
            owner.modelRequest(), frontier, source, settingsA, testPrefix(), emptyList(), emptyList(),
            resume = true, commandId = "clean-active",
        ))
        val point = storage.groupAt(result.commitIndex).filterIsInstance<CompactionPoint>().single()
        assertFalse(point.containsPrivateContent())
        assertNull(point.windowState?.privateBinding)
        assertEquals(
            listOf(pending, secret.copy(item = secret.item.copy(encryptedContent = null)), tool),
            point.expandWindow().active,
        )
    }

    test("one oversized active input yields a bounded handoff for switch, automatic, manual and forced recovery") {
        val provider = target()
        val recovery = GeminiRecovery({ provider }, emptyList())
        val binding = recovery.binding(settingsA)
        val context = recovery.requestContext(settingsA, testPrefix(), binding)
        val capacity = assertNotNull(binding.effectiveWindow)
        for (mode in listOf("switch", "auto", "manual", "rejected")) {
            val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(612))
            storage.appendTestCommits(testUserMessage("long ".repeat(24_000)))
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            val head = storage.currentHead()
            val model = storage.modelWindowAt(head, GeminiWindowTypes)
            val position = model.suffix.last().position
            val host = owner.modelRequest()
            val budget = AutoMaintenanceBudget()
            val point = when (mode) {
                "switch" -> {
                    val frozen = FrozenSwitchWindow(
                        storage, frontier, head.headIndex, position, model.suffix, null, emptyList(), testPrefix(), true, model,
                    )
                    val codec = recovery.replay.prepare(settingsA, settingsA, frozen)
                    assertNotNull(codec.preparedPlanOrNull()?.checkpoint)
                }
                "manual" -> {
                    val result = assertIs<ManualCompactionStepResult.Compacted>(recovery.compactManual(host, testPrefix()))
                    assertIs<ManualCompactionStepResult.Unchanged>(recovery.compactManual(host, testPrefix()))
                    storage.groupAt(result.commitIndex).filterIsInstance<CompactionPoint>().single()
                }
                else -> {
                    val window = GeminiRecoveryWindow(recovery, host, budget)
                    window.prepare(frontier, settingsA, binding, context, head.headIndex, model)
                    if (mode == "rejected") {
                        val full = assertNotNull(safeProjection(model.geminiWindowRows(storage.agentId, head.revertClock), null))
                        window.rejected(full)
                        assertEquals(context.cost(full), budget.rejectedCosts[binding.costDomain])
                        assertTrue(window.forced(frontier, settingsA))
                    } else assertTrue(window.preCompact(frontier))
                    assertEquals(1, budget.handoffWrites)
                    storage.groupAt(assertNotNull(budget.lastHandoffIndex)).filterIsInstance<CompactionPoint>().single()
                }
            }
            val handoff = assertIs<CompactionPoint.Handoff>(point)
            assertEquals(position, HistoryPosition(handoff.throughCommitIndex, handoff.throughPartIndex))
            val replacement = ModelWindow(IndexedAgentCommit(head.headIndex + 1L, handoff), emptyList())
            val input = assertNotNull(safeProjection(replacement.geminiWindowRows(storage.agentId, head.revertClock), null))
            assertTrue(input.isNotEmpty() && context.cost(input) < capacity)
        }
    }

    test("Gemini native steps and interaction cursor require a continuous nonempty binding generation") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(613))
        val frontier = TestTurnOwner(storage).acquire()
        val identity = Any()
        val provider = target(identity = identity)
        val recovery = GeminiRecovery({ provider }, emptyList())
        val binding = recovery.binding(settingsA)
        val context = recovery.requestContext(settingsA, testPrefix(), binding)
        val blank = ModelWindow(null, emptyList())
        val digest = context.scope(storage, frontier, settingsA, binding, blank).digest
        val privateStep = buildJsonObject { put("type", "thought"); put("signature", "private-step") }
        val steps = StableGeminiModelSteps(digest, listOf(privateStep), emptyList(), 0)
        val cursor = Continuation.Gemini("cursor", digest, geminiHistoryDigest(listOf(steps)))
        val rows = listOf(IndexedAgentCommit(2L, steps), IndexedAgentCommit(2L, cursor, partIndex = 1))
        fun checkScope(
            expected: Boolean,
            suffix: List<IndexedAgentCommit> = rows,
            settings: KodexAgentSettings = settingsA,
            current: Binding = binding,
        ) {
            val window = ModelWindow(null, suffix)
            val scope = context.scope(storage, frontier, settings, current, window)
            val readable = window.geminiWindowRows(storage.agentId, frontier.revertClock)
            assertEquals(expected, privateStep in assertNotNull(safeProjection(readable, scope)))
            assertEquals(expected, window.geminiCursor(scope, readable) != null)
        }
        checkScope(true)
        checkScope(true, rows + IndexedAgentCommit(3L, settingsA))
        checkScope(false, rows + IndexedAgentCommit(3L, testResponsesSettings()) + IndexedAgentCommit(4L, settingsA))
        checkScope(false, rows + IndexedAgentCommit(3L, settingsA.copy(cwd = AgentCwd("test-env", "/b"))))
        checkScope(false, settings = settingsA.copy(privateInvalidThrough = HistoryPosition(2L, 0)))
        for (generation in listOf(null, "", "generation-2")) {
            val changed = recovery.binding(settingsA, target(generation, identity = identity))
            checkScope(false, current = changed)
            assertFailsWith<ProviderUnavailableException> { binding.requireSame(changed) }
        }
        val call = buildJsonObject {
            put("type", "function_call")
            put("id", "call-1")
            put("name", "read_media")
            put("arguments", JsonObject(emptyMap()))
        }
        val incomplete = steps.copy(steps = listOf(privateStep, call), callIds = listOf("call-1"))
        checkScope(false, listOf(
            IndexedAgentCommit(2L, incomplete),
            IndexedAgentCommit(2L, cursor.copy(historyDigest = geminiHistoryDigest(listOf(incomplete))), partIndex = 1),
        ))
    }

    test("manual Gemini compaction keeps empty and infeasible windows, and carries an interrupted result once") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(614))
        val owner = TestTurnOwner(storage)
        val start = owner.acquire()
        val provider = target()
        val recovery = GeminiRecovery({ provider }, emptyList())
        assertIs<ManualCompactionStepResult.Unchanged>(recovery.compactManual(owner.modelRequest(), testPrefix()))
        assertEquals(start, storage.currentMainTrackFrontier())
        val head = storage.appendTestCommits(CompactionPoint.Summary("old ".repeat(30_000)))
        val settled = StableAcpToolCall("interrupted", "inspect", status = "failed")
        val request = ModelRequest(
            owner, owner, owner, compactionCommandId = "manual-interrupt",
            checkpoint = { expected, batch, through, pending ->
                owner.commit(expected, listOf(Snapshot.PendingTools(emptyList()), settled) + batch, through, pending)
            },
            interruptedPending = true, settledPendingCommits = listOf(settled),
        )
        val fixed = target(window = 100L)
        val minimal = GeminiRecovery({ fixed }, emptyList())
        assertIs<ManualCompactionStepResult.Unchanged>(minimal.compactManual(request, testPrefix()))
        assertEquals(head, storage.currentHead().headIndex)
        val result = assertIs<ManualCompactionStepResult.Compacted>(recovery.compactManual(request, testPrefix()))
        val batch = storage.groupAt(result.commitIndex)
        assertEquals(listOf<AgentCommit>(Snapshot.PendingTools(emptyList()), settled), batch.take(2))
        val point = batch.filterIsInstance<CompactionPoint>().single().expandWindow()
        assertEquals(listOf<AgentCommit>(settled), point.active)
        val artifact = assertIs<CompactionPoint.Handoff>(point.artifact)
        assertEquals(HistoryPosition(result.commitIndex, 1), HistoryPosition(artifact.throughCommitIndex, artifact.throughPartIndex))
    }

    test("a Gemini refusal survives refreeze but does not cap a different generation or estimator") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(616))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val budget = AutoMaintenanceBudget()
        val context = RequestContext("", JsonObject(emptyMap()), emptyList(), null)
        val small = listOf(buildJsonObject { put("value", "x".repeat(100)) })
        val large = listOf(buildJsonObject { put("value", "y".repeat(200)) })
        fun window(generation: String): GeminiRecoveryWindow {
            val provider = target(generation)
            val recovery = GeminiRecovery({ provider }, emptyList())
            val binding = recovery.binding(settingsA, provider)
            budget.rejectedCosts[binding.costDomain.copy(estimator = "responses-tokens")] = 1L
            return GeminiRecoveryWindow(recovery, owner.modelRequest(), budget).apply {
                prepare(frontier, settingsA, binding, context, frontier.mainTrackIndex, ModelWindow(null, emptyList()))
            }
        }
        window("a").run {
            assertTrue(sendable(large))
            rejected(small)
            rejected(large)
        }
        assertTrue(window("b").sendable(large))
        assertFalse(window("a").sendable(small))
        assertTrue(window("a").sendable(emptyList()))
    }

    test("an unprojectable active record and an exhausted fixed budget have different switch outcomes") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(615))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val unsupported = IndexedAgentCommit(2L, UnknownWork(JsonObject(emptyMap())))
        val model = ModelWindow(null, listOf(unsupported))
        val frozen = FrozenSwitchWindow(
            storage, frontier, 2L, unsupported.position, model.suffix, null, emptyList(), testPrefix(), true, model,
        )
        val provider = target()
        val codec = GeminiRecovery({ provider }, emptyList()).replay.prepare(settingsA, settingsA, frozen)
        assertEquals(CompactionPoint.Handoff(2L, 0), codec.preparedPlanOrNull()?.checkpoint)
        val fixed = target(window = 100L)
        assertFailsWith<SwitchContextUnavailable> {
            GeminiRecovery({ fixed }, emptyList()).replay.prepare(settingsA, settingsA, frozen)
        }
        assertEquals(frontier, storage.currentMainTrackFrontier())
    }

    test("single-window compaction splits only proven delivered history and preserves active group state") {
        suspend fun runCase(drift: Boolean) {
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
            val window = recoveryWindow(owner, settings, modelWindow, budget = 1L)
            window.rejected(before)
            assertFailsWith<IllegalStateException> { window.checkRetry(before) }
            val extra = if (drift) {
                val index = note("next", "control:next")
                storage.getFirstCommitsIn(index..index).single()
            } else null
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
                owner, settings, afterWindow,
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
        runCase(drift = false)
        runCase(drift = true)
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
            val recovery = GeminiRecovery({ target }, emptyList())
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
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = emptyList()), overPoint.windowState)
        assertEquals(listOf<AgentCommit>(deliveredTool), overPoint.items.drop(1))
        val overInner = assertIs<CompactionPoint.Handoff>(overPoint.items.first())
        assertEquals(listOf<CompactionRetainedItem>(kept), overInner.retainedItems)
        // Without a prior step in the window, store=true cannot prove delivery of deliveredTool; active work stays protected.
        val window = recoveryWindow(owner, settings, modelWindow, budget = 1L)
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
        val window = recoveryWindow(owner, settings, modelWindow, budget = 1L)
        assertFailsWith<IllegalStateException> { window.primary(CompactionTrigger.Manual) }
        assertFalse(window.preCompact(frontier))
        assertFalse(window.forced(frontier, settings))
        assertEquals(frontier, storage.currentMainTrackFrontier())

        val target = GeminiExecutionTarget(
            "gemini", "test-key", false,
            baseModels = listOf(ModelInfo(slug = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model, displayName = "model", contextWindow = 100L)),
            catalogIdentity = Any(),
        )
        val recovery = GeminiRecovery({ target }, emptyList())
        val activeRows = modelWindow.suffix.filter { it.commit.commitType in CommitType.IndexCommitTypes + CommitType.WorkCommitTypes }
        val frozen = FrozenSwitchWindow(
            storage, frontier, head, modelWindow.suffix.last().position, activeRows, null, emptyList(), testPrefix(), true, modelWindow,
        )
        assertFailsWith<SwitchContextUnavailable> { recovery.replay.prepare(settings, settings, frozen) }
        assertIs<ManualCompactionStepResult.Unchanged>(recovery.compactManual(owner.modelRequest(), testPrefix()))
        assertEquals(frontier, storage.currentMainTrackFrontier())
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

private fun gemini2878Response(request: HttpRequest): HttpResponse<InputStream> = object : HttpResponse<InputStream> {
    private val stream = listOf(
        """{"event_type":"step.start","index":0,"step":{"type":"model_output","content":[{"type":"text","text":"resumed-2878"}]}}""",
        """{"event_type":"step.stop","index":0}""",
        """{"event_type":"interaction.completed","interaction":{"id":"ix-2878","status":"completed"}}""",
    ).joinToString("") { "data: $it\n\n" }.byteInputStream()

    override fun request() = request
    override fun statusCode() = 200
    override fun headers(): HttpHeaders = HttpHeaders.of(mapOf("Content-Type" to listOf("text/event-stream"))) { _, _ -> true }
    override fun body(): InputStream = stream
    override fun uri() = request.uri()
    override fun version() = HttpClient.Version.HTTP_2
    override fun previousResponse() = Optional.empty<HttpResponse<InputStream>>()
    override fun sslSession() = Optional.empty<SSLSession>()
}

private suspend fun recoveryWindow(
    owner: TestTurnOwner,
    settings: KodexAgentSettings,
    modelWindow: ModelWindow,
    budget: Long? = 1L,
    contextWindow: Long = 4096L,
): GeminiRecoveryWindow {
    val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
    val target = GeminiExecutionTarget(
        config.providerId, "test-key", false,
        baseModels = listOf(ModelInfo(slug = config.model, displayName = "model", contextWindow = contextWindow)),
        catalogIdentity = Any(),
    )
    val recovery = GeminiRecovery({ target }, emptyList())
    val host = owner.modelRequest()
    val context = RequestContext("", JsonObject(emptyMap()), emptyList(), budget)
    return GeminiRecoveryWindow(recovery, host).apply {
        prepare(host.currentFrontier(), settings, recovery.binding(settings), context, host.storage.currentHead().headIndex, modelWindow)
    }
}
