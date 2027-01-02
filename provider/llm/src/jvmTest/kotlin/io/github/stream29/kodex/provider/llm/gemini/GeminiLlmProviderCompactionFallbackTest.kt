package io.github.stream29.kodex.provider.llm.gemini

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.Dispatchers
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

private fun AgentCommit.geminiReceiptDiagnosticsOrNull(): TokenCountDiagnostics? = when (this) {
    is LlmRequestMeta.Response -> diagnostics
    is StableResponsesObservation -> diagnostics
    else -> null
}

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

    fun plannerFor(gemini: GeminiExecutionTarget): LlmWindowPlanner = createWindowPlanner(
        toolSpecs = emptyList(),
        providerResolver = { null },
        geminiProviderResolver = { id -> gemini.takeIf { it.providerId == id } },
    )

    suspend fun systemTextFor(settings: KodexAgentSettings): String =
        listOf(settings.instructions, testPrefix().resolve(settings).renderBuiltIn())
            .filter(String::isNotBlank)
            .joinToString("\n\n")

    test("2878 ACP history projects as readable events and switches into a sendable Gemini window") {
        val source = settingsA.copy(runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap())))
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(2878))
        storage.appendAcp2878History()
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val head = storage.currentHead()
        val old = storage.modelWindowAt(head, GeminiProjectionWindowTypes)
        val before = assertNotNull(projectGeminiWindowOrNull(old, storage.agentId, head.revertClock.value, null))
        val provider = target()
        val system = systemTextFor(settingsA)
        val capacity = assertNotNull(provider.baseModels!!.single().effectiveContextWindow())
        assertTrue(estimateGeminiInputTokens(system, emptyList(), before) > capacity)
        val planner = plannerFor(provider)
        val switchPlan = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(AgentId(2878), source, settingsA, owner.modelInput(source)),
        )
        val switchPoint = assertNotNull(switchPlan.checkpoint)
        val switchIndex = owner.commit(frontier, listOf(switchPlan.nextSettings, switchPoint, Resume()))
        val batch = storage.groupAt(switchIndex)
        assertTrue(batch.none { it is ArchivedLog })
        val point = batch.filterIsInstance<CompactionPoint>().single()
        val handoff = assertIs<CompactionPoint.Handoff>(point.artifact)
        assertEquals(head.headIndex, handoff.throughCommitIndex)
        assertEquals(listOf<AgentCommit>(testUserMessage("continue")), point.active)
        val after = storage.modelWindowAt(storage.currentHead(), GeminiProjectionWindowTypes)
        val input = assertNotNull(projectGeminiWindowOrNull(after, storage.agentId, frontier.revertClock.value, null))
        assertTrue(input.isNotEmpty() && estimateGeminiInputTokens(system, emptyList(), input) < capacity)
        assertEquals(
            LocalCompactionPlan.Unchanged,
            planner.planLocalCompaction(AgentId(2878), owner.modelInput(), LocalCompactionCause.SoftAuto),
        )
        val manualAfter = planner.planLocalCompaction(AgentId(2878), owner.modelInput(), LocalCompactionCause.Manual)
        if (manualAfter is LocalCompactionPlan.Selected) {
            owner.commit(owner.currentFrontier(), listOf(manualAfter.checkpoint))
        }
        val resumed = storage.modelWindowAt(storage.currentHead(), GeminiProjectionWindowTypes)
        val replay = assertNotNull(projectGeminiWindowOrNull(resumed, storage.agentId, frontier.revertClock.value, null))
        assertTrue(replay.isNotEmpty() && estimateGeminiInputTokens(system, emptyList(), replay) < capacity)

        val beforeSampling = storage.currentHead()
        val events = mutableListOf<AgentStreamEvent>()
        val protocol = GeminiLlmProvider(
            agentId = AgentId(2878),
            toolSpecs = emptyList(),
            authority = testProviderAuthority(),
            resolveTarget = { provider },
            client = GeminiInteractionsClient { request ->
                assertEquals("POST", request.method())
                assertEquals("text/event-stream", request.headers().firstValue("Accept").orElseThrow())
                assertTrue(request.bodyPublisher().orElseThrow().contentLength() > 0L)
                gemini2878Response(request)
            },
        )
        // The wire reader runs on IO. Keep its enclosing deadline on the same real
        // clock instead of letting the test scheduler skip it while IO is running.
        val sampled = withContext(Dispatchers.Default) {
            protocol.sampleOnce(owner.modelInput(), ProviderStreamSink { events.add(it) })
        }
        assertTrue(sampled.tools.isEmpty())
        owner.commit(owner.currentFrontier(), sampled.parts)
        assertEquals("resumed-2878", events.filterIsInstance<AgentStreamEvent.TextDelta>().joinToString("") { it.delta })
        val end = storage.currentMainTrackFrontier()
        assertTrue(end.mainTrackIndex > beforeSampling.headIndex)
        val written = storage.getCommitsIn(
            (beforeSampling.headIndex + 1L)..end.mainTrackIndex, expectedRevertClock = frontier.revertClock,
        )
        val receipt = written.mapNotNull { it.commit.geminiReceiptDiagnosticsOrNull()?.responses }.single()
        assertEquals("Gemini:Success", receipt.outcome)
        assertEquals(200, receipt.attempts.single().httpStatus)
        val final = written.single { it.commit is AssistantMessage.Final }
        assertEquals(end.mainTrackIndex, final.commitIndex)
        assertEquals(testAssistantMessage("resumed-2878"), final.commit)
        assertTrue(written.any { it.commit is Continuation.Gemini })
        assertTrue(written.none { it.commit is ArchivedLog })
    }

    test("cross-binding Gemini checkpoint preserves the complete active tool group without Responses ciphertext") {
        val source = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(611))
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "old-cipher"))
        val pending = testUserMessage("unanswered")
        val tool = testCompletedTool(testFunctionCall("pic", "c1"), "AAAA")
        storage.appendTestCommits(testCompactionPoint(CompactionPoint.Summary("old ".repeat(24_000))))
        storage.appendTestCommits(pending, secret, tool)
        val owner = TestTurnOwner(storage)
        owner.acquire()
        val provider = target()
        val plan = assertIs<SwitchWindowPlan.Apply>(
            plannerFor(provider).planSwitch(AgentId(611), source, settingsA, owner.modelInput(source)),
        )
        val point = assertNotNull(plan.checkpoint)
        assertFalse(point.containsPrivateContent())
        assertNull(point.windowState.privateBinding)
        assertEquals(
            listOf(pending, secret.copy(item = secret.item.copy(encryptedContent = null)), tool),
            point.active,
        )
    }

    test("one oversized active input yields a bounded handoff for switch, automatic, manual and forced recovery") {
        val provider = target()
        val planner = plannerFor(provider)
        val system = systemTextFor(settingsA)
        val capacity = assertNotNull(provider.baseModels!!.single().effectiveContextWindow())
        for (mode in listOf("switch", "auto", "manual", "rejected")) {
            val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(612))
            storage.appendTestCommits(testUserMessage("long ".repeat(24_000)))
            val owner = TestTurnOwner(storage)
            owner.acquire()
            val head = storage.currentHead()
            val model = storage.modelWindowAt(head, GeminiProjectionWindowTypes)
            val position = model.suffix.last().position
            val input = owner.modelInput()
            val point = when (mode) {
                "switch" -> {
                    val plan = assertIs<SwitchWindowPlan.Apply>(
                        planner.planSwitch(AgentId(612), settingsA, settingsA, input),
                    )
                    assertNotNull(plan.checkpoint)
                }
                "manual" -> {
                    val selected = assertIs<LocalCompactionPlan.Selected>(
                        planner.planLocalCompaction(AgentId(612), input, LocalCompactionCause.Manual),
                    )
                    owner.commit(owner.currentFrontier(), listOf(selected.checkpoint))
                    assertEquals(
                        LocalCompactionPlan.Unchanged,
                        planner.planLocalCompaction(AgentId(612), owner.modelInput(), LocalCompactionCause.Manual),
                    )
                    selected.checkpoint
                }
                "rejected" -> {
                    val full = assertNotNull(projectGeminiWindowOrNull(model, storage.agentId, head.revertClock.value, null))
                    val sentCost = estimateGeminiInputTokens(system, emptyList(), full)
                    assertIs<LocalCompactionPlan.Selected>(
                        planner.planFailureDowngrade(
                            AgentId(612),
                            input,
                            SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = IllegalStateException("overflow")),
                            sentCost = sentCost,
                        ),
                    ).checkpoint
                }
                else -> assertIs<LocalCompactionPlan.Selected>(
                    planner.planLocalCompaction(AgentId(612), input, LocalCompactionCause.SoftAuto),
                ).checkpoint
            }
            val handoff = assertIs<CompactionPoint.Handoff>(point.artifact)
            assertEquals(position, HistoryPosition(handoff.throughCommitIndex, handoff.throughPartIndex))
            val replacement = ModelWindow(IndexedAgentCommit(head.headIndex + 1L, point), emptyList())
            val projected = assertNotNull(projectGeminiWindowOrNull(replacement, storage.agentId, head.revertClock.value, null))
            assertTrue(projected.isNotEmpty() && estimateGeminiInputTokens(system, emptyList(), projected) < capacity)
        }
    }

    test("Gemini native steps and interaction cursor require a continuous nonempty binding generation") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(613))
        val frontier = TestTurnOwner(storage).acquire()
        val identity = Any()
        val provider = target(identity = identity)
        val system = systemTextFor(settingsA)
        val blank = ModelWindow(null, emptyList())
        val digest = computeGeminiProjectionScope(
            storage.agentId, frontier.revertClock.value, settingsA, provider, system, emptyList(), blank,
        ).digest
        val privateStep = buildJsonObject { put("type", "thought"); put("signature", "private-step") }
        val steps = StableGeminiModelSteps(digest, listOf(privateStep), emptyList(), 0)
        val cursor = Continuation.Gemini("cursor", digest, computeGeminiCommitsDigest(listOf(steps)))
        val rows = listOf(IndexedAgentCommit(2L, steps), IndexedAgentCommit(2L, cursor, partIndex = 1))
        val followup = IndexedAgentCommit(10L, testUserMessage("follow-up"))
        fun checkScope(
            expected: Boolean,
            suffix: List<IndexedAgentCommit> = rows,
            settings: KodexAgentSettings = settingsA,
            current: GeminiExecutionTarget = provider,
        ) {
            val window = ModelWindow(null, suffix + followup)
            val scope = computeGeminiProjectionScope(
                storage.agentId, frontier.revertClock.value, settings, current, system, emptyList(), window,
            )
            assertEquals(
                expected,
                privateStep in assertNotNull(projectGeminiWindowOrNull(window, storage.agentId, frontier.revertClock.value, scope)),
            )
            assertEquals(
                expected,
                resolveGeminiContinuation(window, storage.agentId, frontier.revertClock.value, scope) != null,
            )
        }
        checkScope(true)
        checkScope(true, rows + IndexedAgentCommit(3L, settingsA))
        checkScope(false, rows + IndexedAgentCommit(3L, testResponsesSettings()) + IndexedAgentCommit(4L, settingsA))
        checkScope(false, rows + IndexedAgentCommit(3L, settingsA.copy(cwd = AgentCwd("test-env", "/b"))))
        checkScope(false, settings = settingsA.copy(privateInvalidThrough = HistoryPosition(2L, 0)))
        for (generation in listOf(null, "", "generation-2")) {
            val changed = target(generation, identity = identity)
            checkScope(false, current = changed)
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
            IndexedAgentCommit(2L, cursor.copy(historyDigest = computeGeminiCommitsDigest(listOf(incomplete))), partIndex = 1),
        ))
    }

    test("manual Gemini compaction keeps empty and infeasible windows, and carries an interrupted result once") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(614))
        val owner = TestTurnOwner(storage)
        val start = owner.acquire()
        val provider = target()
        val planner = plannerFor(provider)
        assertEquals(
            LocalCompactionPlan.Unchanged,
            planner.planLocalCompaction(AgentId(614), owner.modelInput(), LocalCompactionCause.Manual),
        )
        assertEquals(start, storage.currentMainTrackFrontier())
        val head = storage.appendTestCommits(testCompactionPoint(CompactionPoint.Summary("old ".repeat(30_000))))
        val settled = StableAcpToolCall("interrupted", "inspect", status = "failed")
        val fixed = target(window = 100L)
        val minimalRefused = assertIs<LocalCompactionPlan.Refused>(
            plannerFor(fixed).planLocalCompaction(
                AgentId(614), owner.modelInput(), LocalCompactionCause.Manual,
                settled = listOf(settled), interruptedPending = true,
            ),
        )
        assertTrue(minimalRefused.minimumCapacityExceeded)
        assertEquals(head, storage.currentHead().headIndex)
        val selected = assertIs<LocalCompactionPlan.Selected>(
            planner.planLocalCompaction(
                AgentId(614), owner.modelInput(), LocalCompactionCause.Manual,
                settled = listOf(settled), interruptedPending = true,
            ),
        )
        val commitIndex = owner.commit(
            owner.currentFrontier(),
            listOf(Snapshot.PendingTools(emptyList()), settled, selected.checkpoint),
        )
        val batch = storage.groupAt(commitIndex)
        assertEquals(listOf<AgentCommit>(Snapshot.PendingTools(emptyList()), settled), batch.take(2))
        val point = batch.filterIsInstance<CompactionPoint>().single()
        assertEquals(listOf<AgentCommit>(settled), point.active)
        val artifact = assertIs<CompactionPoint.Handoff>(point.artifact)
        assertEquals(HistoryPosition(commitIndex, 1), HistoryPosition(artifact.throughCommitIndex, artifact.throughPartIndex))
    }

    test("Gemini failure downgrade honors priorRejectedCost and rejects bare handoff once already exhausted") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(616))
        val owner = TestTurnOwner(storage)
        owner.acquire()
        storage.appendTestCommits(testUserMessage("payload ".repeat(200)))
        val planner = plannerFor(target("a"))
        val input = owner.modelInput()
        val system = systemTextFor(settingsA)
        val projected = assertNotNull(projectGeminiWindowOrNull(input.window, AgentId(616), input.boundary.frontier.revertClock.value, null))
        val fullCost = estimateGeminiInputTokens(system, emptyList(), projected)
        val overflow = SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = IllegalStateException("overflow"))
        val first = assertIs<LocalCompactionPlan.Selected>(
            planner.planFailureDowngrade(AgentId(616), input, overflow, sentCost = fullCost, priorRejectedCost = null, usedBareHandoff = false),
        )
        assertTrue(first.projectedCost < fullCost)
        assertIs<LocalCompactionPlan.Refused>(
            planner.planFailureDowngrade(AgentId(616), input, overflow, sentCost = fullCost, priorRejectedCost = 1L, usedBareHandoff = false),
        )
        assertIs<LocalCompactionPlan.Refused>(
            planner.planFailureDowngrade(AgentId(616), input, overflow, sentCost = fullCost, priorRejectedCost = null, usedBareHandoff = true),
        )
    }

    test("an unprojectable active record and an exhausted fixed budget have different switch outcomes") {
        val storage = InMemoryKodexAgentStorage(settingsA, agentId = AgentId(615))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        storage.appendTestCommits(UnknownWork(JsonObject(emptyMap())))
        val input = owner.modelInput()
        val head = assertNotNull(input.boundary.head)
        val provider = target()
        val applied = assertIs<SwitchWindowPlan.Apply>(
            plannerFor(provider).planSwitch(AgentId(615), settingsA, settingsA, input),
        )
        assertEquals(testCompactionPoint(CompactionPoint.Handoff(head.commitIndex, head.partIndex)), applied.checkpoint)
        val fixed = target(window = 100L)
        val rejected = assertIs<SwitchWindowPlan.Rejected>(
            plannerFor(fixed).planSwitch(AgentId(615), settingsA, settingsA, input),
        )
        assertEquals(SwitchLlmRejection.MinimumCapacityExceeded.name, rejected.code)
        assertEquals(frontier.turnClock, storage.currentMainTrackFrontier().turnClock)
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
            storage.appendTestCommits(geminiSteps(), previousAnswer, geminiObservation("req-1", "Success"))
            storage.appendTestCommits(unanswered)
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            val stamp = Instant.parse("2026-12-20T02:00:00Z")
            suspend fun note(message: String, source: String) =
                storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, message, source, stamp)
            note("progress", "control:note")
            val extra = if (drift) {
                val index = note("next", "control:next")
                storage.getFirstCommitsIn(index..index).single()
            } else null
            val input = owner.modelInput()
            val system = systemTextFor(settings)
            val before = assertNotNull(projectGeminiWindowOrNull(input.window, storage.agentId, frontier.revertClock.value, null))
            val beforeCost = estimateGeminiInputTokens(system, emptyList(), before)
            val planner = plannerFor(target(window = 65_536L))
            val overflow = SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = IllegalStateException("overflow"))
            val firstPlan = assertIs<LocalCompactionPlan.Selected>(
                planner.planFailureDowngrade(AgentId(602), input, overflow, sentCost = beforeCost),
            )
            owner.commit(owner.currentFrontier(), listOf(firstPlan.checkpoint))
            val afterInput = owner.modelInput()
            val after = assertNotNull(projectGeminiWindowOrNull(afterInput.window, storage.agentId, frontier.revertClock.value, null))
            val afterCost = estimateGeminiInputTokens(system, emptyList(), after)
            assertTrue(afterCost < beforeCost)
            assertTrue(after.sumOf { it.toString().length } < before.sumOf { it.toString().length })
            val point = storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single()
            val inner = assertIs<CompactionPoint.Handoff>(point.artifact)
            if (extra != null) {
                assertEquals(extra.commitIndex, inner.throughCommitIndex)
                assertEquals(extra.partIndex, inner.throughPartIndex)
            }
            val expectedActive = listOfNotNull<AgentCommit>(
                unanswered,
                IndexEvent.NoSteer.ProgressNote("progress"),
                extra?.let { IndexEvent.NoSteer.ProgressNote("next") },
            )
            assertEquals(expectedActive, point.active)
            val state = point.windowState
            assertEquals(1, state.v)
            val group = state.groups.single()
            assertEquals(0, group.first)
            assertEquals(1, group.end)
            assertEquals(CompactionRole.Inbound, group.role)
            assertEquals(CompactionDelivery.Pending, group.status)
            // Because unanswered is an active inbound in W', old/closed anchors are suppressed.
            assertNull(state.anchor)
            assertTrue(previousInput in point.retainedItems)
            // Active unanswered input must never be duplicated into retained history.
            assertEquals(0, point.retainedItems.count { it == unanswered })
            // Second rejection retreats optional retained history while keeping every active item intact.
            val secondPlan = assertIs<LocalCompactionPlan.Selected>(
                planner.planFailureDowngrade(AgentId(602), afterInput, overflow, sentCost = afterCost),
            )
            owner.commit(owner.currentFrontier(), listOf(secondPlan.checkpoint))
            val secondPoint = storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single()
            assertEquals(expectedActive, secondPoint.active)
            val secondAfter = assertNotNull(projectGeminiWindowOrNull(owner.modelInput().window, storage.agentId, frontier.revertClock.value, null))
            assertTrue(estimateGeminiInputTokens(system, emptyList(), secondAfter) < afterCost)
        }
        runCase(drift = false)
        runCase(drift = true)
    }

    test("unproven Gemini output never marks prior input delivered and opaque Native replays portably") {
        val settings = testGeminiSettings()
        val kept = testUserMessage("kept text")
        val largeOld = testAssistantMessage("older answer ".repeat(80))
        val deliveredTool = testCompletedTool(testFunctionCall("read", "c1"), "img")
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(603))
        storage.appendTestCommits(
            testCompactionPoint(CompactionPoint.Native(encryptedContent = "opaque"), retainedItems = listOf(kept, largeOld)),
            deliveredTool,
        )
        storage.appendTestCommits(geminiSteps(), geminiObservation("stored-1", "DispatchPending"))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val head = storage.currentHead().headIndex
        val modelWindow = storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiProjectionWindowTypes)
        val projected = assertNotNull(projectGeminiWindowOrNull(modelWindow, storage.agentId, frontier.revertClock.value, null))
        assertEquals(1, projected.count { step ->
            step["content"]?.jsonArray?.any { it.jsonObject["text"]?.jsonPrimitive?.content == "kept text" } == true
        })
        assertTrue(projected.any { step ->
            step["type"]?.jsonPrimitive?.content == "user_input" &&
                step["content"]?.jsonArray?.any {
                    it.jsonObject["text"]?.jsonPrimitive?.content?.contains("compacted", ignoreCase = true) == true
                } == true
        })
        assertTrue(projected.none { it.toString().contains("opaque") })
        // Derive contextWindow from rendered prefix + projection so T < fullCost < E_fit and fullCost == E_over;
        // switch planning checks strict `< effectiveWindow` (not compaction threshold T).
        val systemText = systemTextFor(settings)
        val fullCost = estimateGeminiInputTokens(systemText, emptyList(), projected)
        val fitWindow = ((fullCost + 1L) * 100L + 94L) / 95L
        val slug = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.model
        val fitModel = ModelInfo(slug = slug, displayName = "model", contextWindow = fitWindow)
        assertTrue(checkNotNull(fitModel.compactionThreshold()) < fullCost)
        assertEquals(fullCost + 1L, fitModel.effectiveContextWindow())
        val input = owner.modelInput()
        suspend fun preparePlan(model: ModelInfo): SwitchWindowPlan.Apply {
            val target = GeminiExecutionTarget(
                "gemini", "test-key", false,
                baseModels = listOf(model),
                catalogIdentity = Any(),
            )
            return assertIs<SwitchWindowPlan.Apply>(plannerFor(target).planSwitch(AgentId(603), settings, settings, input))
        }
        val plan = preparePlan(fitModel)
        assertNull(plan.checkpoint)
        val overWindow = (fullCost * 100L + 94L) / 95L
        val overModel = fitModel.copy(contextWindow = overWindow)
        assertEquals(fullCost, overModel.effectiveContextWindow())
        val overPlan = preparePlan(overModel)
        val overPoint = assertNotNull(overPlan.checkpoint)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = emptyList()), overPoint.windowState)
        assertEquals(listOf<AgentCommit>(deliveredTool), overPoint.active)
        assertIs<CompactionPoint.Handoff>(overPoint.artifact)
        assertEquals(listOf<CompactionRetainedItem>(kept), overPoint.retainedItems)
        // Without a closing success receipt, deliveredTool remains active while largeOld retreats.
        val forced = assertIs<LocalCompactionPlan.Selected>(
            plannerFor(target(window = 65_536L)).planFailureDowngrade(
                AgentId(603),
                input,
                SamplingFailure(SamplingFailure.Kind.ContextLengthExceeded, exposed = false, retryAfterMs = null, cause = IllegalStateException("overflow")),
                sentCost = fullCost,
            ),
        )
        assertEquals(listOf<AgentCommit>(deliveredTool), forced.checkpoint.active)
        assertIs<CompactionPoint.Handoff>(forced.checkpoint.artifact)
        assertEquals(1, forced.checkpoint.retainedItems.count { it == kept })
        assertTrue(largeOld !in forced.checkpoint.retainedItems)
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
            storage.appendTestCommits(testCompactionPoint(CompactionPoint.Handoff(1L, 0), retainedItems = listOf(testUserMessage("retained"))))
            storage.appendTestCommits(currentUser)
            val head = storage.currentHead()
            val window = storage.modelWindowAt(TimelineHead(head.revertClock, head.headIndex), GeminiProjectionWindowTypes)
            return assertNotNull(projectGeminiWindowOrNull(window, storage.agentId, head.revertClock.value, null))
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
