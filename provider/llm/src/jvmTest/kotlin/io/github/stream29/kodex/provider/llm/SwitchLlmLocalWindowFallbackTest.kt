package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.responses.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import java.lang.reflect.Proxy
import kotlin.test.*

private fun codexSettings(
    providerId: String = "codex",
    model: OpenAiModelId = OpenAiModelId("gpt-5"),
    effort: ReasoningEffort.Known = ReasoningEffort.Medium,
    tier: ServiceTier? = null,
    cwd: AgentCwd = AgentCwd("test-env", "."),
    privateInvalidThrough: HistoryPosition? = null,
): KodexAgentSettings = KodexAgentSettings(
    cwd = cwd,
    runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId, model, effort, tier)),
    privateInvalidThrough = privateInvalidThrough,
)

private fun deepSeekSettings(
    providerId: String = "ds",
    model: OpenAiModelId = OpenAiModelId("deepseek-v4-pro"),
    effort: ReasoningEffort.Known = ReasoningEffort.High,
    cwd: AgentCwd = AgentCwd("test-env", "."),
): KodexAgentSettings = KodexAgentSettings(
    cwd = cwd,
    runner = AgentRunnerSettings.fresh(LlmConfig.DeepSeek(providerId, model, effort)),
)

private fun executionTarget(
    providerId: String,
    protocol: OpenAiResponsesProtocol,
    models: List<ModelInfo>,
): ProviderExecutionTarget = ProviderExecutionTarget(
    providerId = providerId,
    target = ProviderTarget("https://gateway.invalid", "fixture", protocol = protocol),
    compactionMode = if (protocol.policy.nativeCompaction) ResponsesCompactionMode.RemoteV2 else ResponsesCompactionMode.LocalSummary(),
    baseModels = models,
    catalogIdentity = Any(),
)

private fun localProvider(target: ProviderExecutionTarget): ResponsesLlmProvider {
    val type = OpenAiClient::class.java
    val noWire = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        fail("Unexpected upstream operation: ${method.name}")
    } as OpenAiClient
    return ResponsesLlmProvider(noWire, providerResolver = { id -> target.takeIf { it.providerId == id } })
}

val switchLlmLocalWindowFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("2878: ACP history switches, recompacts and resumes on Codex and DeepSeek without writing an archive") {
        for ((settings, protocol) in listOf(
            codexSettings(model = OpenAiModelId("gemini-4-neon")) to OpenAiResponsesProtocol.CodexApi,
            deepSeekSettings(model = OpenAiModelId("deepseek-flash")) to OpenAiResponsesProtocol.DeepSeekResponses,
        )) {
            val config = (settings.responsesRunner.providerConfig as Recorded.Current).value
            val model = ModelInfo(
                slug = config.model, displayName = config.model.value, contextWindow = 8192L,
                supportedReasoningLevels = listOf(ReasoningEffortPreset(config.effort, "effort")),
            )
            val target = executionTarget(config.providerId, protocol, listOf(model))
                .copy(compactionMode = ResponsesCompactionMode.LocalSummary())
            val source = settings.copy(runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap())))
            val storage = InMemoryKodexAgentStorage(source, AgentId(2878))
            storage.appendAcp2878History()
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            // Keep the same turn and write fences. The storage-only fixture normally
            // closes the control stream immediately and rejects streaming output.
            val control = object : RequestControl by owner {
                override fun observePreemptingControl() = MutableSharedFlow<Unit>()
                override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
                    block(ProviderStreamSink { })
            }
            val host = ModelRequest(owner, control, owner)
            val head = storage.currentHead()
            val history = storage.modelWindowAt(TimelineHead(head.revertClock, head.headIndex), ResponsesWindowTypes + samplingEvidenceTypes)
            assertTrue(history.suffix.none { it.commit is StableResponsesObservation })
            assertEquals(1, history.suffix.count { it.commit is ArchivedLog })
            val evidence = history.responsesSlots()
            assertEquals(listOf<AgentCommit>(testUserMessage("continue")), evidence.split().active)
            assertTrue(evidence.split().closed.size > 2000)
            assertFalse(history.samplingEvidence().blocksCompaction)
            val output = ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("resumed-${config.model.value}")),
            )
            val type = OpenAiClient::class.java
            val upstream = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                // The JVM mangles the inline model ID and appends a continuation after beforeSend.
                if (method.name.substringBefore('-') != "createResponse") fail("Unexpected upstream operation: ${method.name}")
                val parameters = requireNotNull(args)
                @Suppress("UNCHECKED_CAST")
                val beforeSend = parameters[parameters.lastIndex - 1] as suspend () -> Unit
                flow<ResponsesStreamEvent> {
                    beforeSend()
                    emit(ResponsesStreamEvent.Completed(Response("r-2878", output = listOf(output), endTurn = true)))
                }
            } as OpenAiClient
            val provider = ResponsesLlmProvider(upstream, providerResolver = { id -> target.takeIf { it.providerId == id } })
            val result = provider.reconfigure(
                host, frontier, source, settings, testPrefix(), emptyList(), emptyList(), true, "switch-2878",
            )
            assertIs<SwitchLlmResult.Applied>(result)
            val group = storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex)
            assertTrue(group.none { it is ArchivedLog })
            val point = group.filterIsInstance<CompactionPoint>().single().expandWindow()
            val handoff = assertIs<CompactionPoint.Handoff>(point.artifact)
            assertEquals(head.headIndex, handoff.throughCommitIndex)
            assertEquals(history.suffix.last().partIndex, handoff.throughPartIndex)
            assertEquals(listOf<AgentCommit>(testUserMessage("continue")), point.active)
            val replay = ResponsesWindow(settings, config, protocol, "", emptyList(), storage.agentId, head.revertClock.value)
            suspend fun assertSendable() {
                val now = storage.currentHead()
                val slots = storage.responsesSlots(TimelineHead(now.revertClock, now.headIndex))
                assertTrue(replay.project(slots).cost(protocol) < 8192L)
            }
            assertSendable()
            storage.appendTestCommits(testUserMessage("x".repeat(100_000)))
            val budget = AutoMaintenanceBudget()
            assertEquals(AutoMaintenanceOutcome.Compacted, provider.maintainContext(
                host, testPrefix(), AutoMaintenancePoint.AfterWorkSettled, budget, emptyList(),
            ))
            assertEquals(1, budget.handoffWrites)
            assertSendable()
            assertIs<ManualCompactionStepResult.Unchanged>(provider.compactManual(host, testPrefix()))
            storage.appendTestCommits(testUserMessage("y".repeat(100_000)))
            assertIs<ManualCompactionStepResult.Compacted>(provider.compactManual(host, testPrefix()))
            assertSendable()
            val before = storage.currentHead()
            val outcome = provider.requestLlmStep(
                host, ProviderTurn(resumeRequested = true), testPrefix(), continuation = null, budget = budget,
            )
            val sampled = assertIs<SamplingOutcome.Finished>(outcome).response
            assertEquals(RequestFinish.Finish, sampled.finish)
            assertNull(sampled.batch)
            val after = owner.currentFrontier()
            assertTrue(after.mainTrackIndex > before.headIndex)
            val written = storage.getCommitsIn(
                (head.headIndex + 1L)..storage.currentHead().headIndex, expectedRevertClock = head.revertClock,
            )
            assertTrue(written.none { it.commit is ArchivedLog })
            val finalGroup = written.filter { it.commitIndex == after.mainTrackIndex }.map { it.commit }
            assertEquals(output.content, finalGroup.filterIsInstance<AssistantMessage.Final>().single().content)
            val receipt = finalGroup.mapNotNull { it.responsesReceipt() }.single()
            assertEquals(config.model.value, receipt.requestedModel)
            val success = assertNotNull(receipt.responses)
            assertEquals("Success", success.outcome)
            assertTrue(written.any { row ->
                val dispatch = row.commit.responsesReceipt()?.responses
                row.commitIndex > before.headIndex && row.commitIndex < after.mainTrackIndex &&
                    dispatch?.outcome == "DispatchPending" && dispatch.logicalRequestId == success.logicalRequestId
            })
            provider.close()
        }
    }

    test("manual compaction keeps an empty, minimal or unresolved window without dispatch") {
        val settings = codexSettings()
        val target = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        ))).copy(compactionMode = ResponsesCompactionMode.LocalSummary())
        val provider = localProvider(target)
        val storage = InMemoryKodexAgentStorage(settings, AgentId(501))
        val owner = TestTurnOwner(storage)
        owner.acquire()
        suspend fun unchanged(host: ModelRequest) {
            val head = storage.currentHead()
            assertIs<ManualCompactionStepResult.Unchanged>(provider.compactManual(host, testPrefix()))
            assertEquals(head.headIndex, storage.currentHead().headIndex)
        }
        unchanged(owner.modelRequest())
        storage.appendTestCommits(testUserMessage("short"))
        unchanged(ModelRequest(owner, owner, owner, interruptedPending = true))
        storage.appendTestCommits(testUserMessage("x".repeat(100_000)))
        storage.appendTestCommits(StableResponsesObservation(TokenCountDiagnostics(
            responses = ResponsesRequestDiagnostics("r", "codex", "2026-12-27T00:00:00Z", 1L, "OutcomeUnconfirmed", emptyList()),
        )))
        unchanged(owner.modelRequest())
    }

    test("A to B to A retains the invalidation frontier and separates rejection costs without reopening the budget") {
        val protocol = OpenAiResponsesProtocol.CodexApi
        val id = AgentId(502)
        val model = ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        )
        val a = executionTarget("a", protocol, listOf(model)).copy(privateBindingGeneration = "generation")
        val b = executionTarget("b", protocol, listOf(model)).copy(privateBindingGeneration = "generation")
        val initial = codexSettings("a")
        val binding = resolveResponsesBinding(initial, a)
        val storage = InMemoryKodexAgentStorage(initial, id)
        val epoch = storage.currentHead().revertClock.value
        val source = CompactionPrivateBinding(protocol.name, "a", model.slug.value, initial.cwd, "generation", id, epoch)
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "s"))
        val old = storage.appendTestCommits(secret, LlmRequestMeta.Response(
            elapsedNanoseconds = 1, outputTokens = 1, privateBinding = source,
            diagnostics = TokenCountDiagnostics(
                requestedModel = model.slug.value,
                responses = ResponsesRequestDiagnostics("r", "a", "2026-12-27T00:00:00Z", 1L, "Success", emptyList()),
            ),
        ))
        val owner = TestTurnOwner(storage)
        owner.acquire()
        val budget = AutoMaintenanceBudget()
        budget.rejectedCosts[binding.costDomain] = 600L
        val changed = resolveResponsesBinding(initial, a.copy(privateBindingGeneration = "other"))
        assertFailsWith<ProviderUnavailableException> { binding.requireSame(changed) }
        assertEquals(changed.effectiveWindow, changed.ceiling(budget))
        var current = initial
        for (target in listOf(b, a)) {
            val next = current.copy(runner = codexSettings(target.providerId).runner)
            val result = assertIs<SwitchLlmResult.Applied>(localProvider(target).reconfigure(
                owner.modelRequest(), owner.currentFrontier(), current, next, testPrefix(),
                emptyList(), emptyList(), true, "switch-${target.providerId}",
            ))
            current = storage.groupAt(result.commitIndex).filterIsInstance<KodexAgentSettings>().single()
            assertTrue(assertNotNull(current.privateInvalidThrough) >= HistoryPosition(old, 1))
            val actual = resolveResponsesBinding(current, target)
            assertEquals(if (target == a) 599L else actual.effectiveWindow, actual.ceiling(budget))
            val head = storage.currentHead()
            val slots = storage.responsesSlots(TimelineHead(head.revertClock, head.headIndex))
            assertEquals(source, slots.work.single().privateBinding)
            val replay = ResponsesWindow(current, actual.config, protocol, "", emptyList(), id, epoch, privateBindingGeneration = "generation")
            assertFalse(replay.project(slots).input.containsPrivateInput())
        }
    }

    test("active overflow fits a bare boundary in all recovery modes; fixed cost and real uncertainty preserve the old window") {
        val settings = codexSettings()
        val config = (settings.responsesRunner.providerConfig as Recorded.Current).value
        val protocol = OpenAiResponsesProtocol.CodexApi
        val window = ResponsesWindow(settings, config, protocol, "", emptyList(), AgentId(503), 0L)
        val huge = testUserMessage("z".repeat(100_000))
        val evidence = ModelWindow(null, listOf(IndexedAgentCommit(1L, huge))).responsesSlots()
        val pointer = CompactionPoint.Handoff(1L, 0)
        for (cause in listOf(HandoffCause.Soft, HandoffCause.Manual, HandoffCause.Rejected, HandoffCause.Unreadable)) {
            val selected = window.select(evidence, pointer, null, cause, 4096L)
            assertEquals(pointer, selected)
            val after = ModelWindow(IndexedAgentCommit(2L, assertNotNull(selected)), emptyList()).responsesSlots()
            assertTrue(window.project(after).cost(protocol) < 4096L)
            assertNull(window.select(evidence, pointer, null, cause, 1L))
            assertNull(window.select(evidence, pointer, null, cause, 4096L, blocksCompaction = true))
        }
    }

    test("fixed request overflow and unresolved dispatch both reject before invalidating the source cursor") {
        val source = testResponsesSettings().copy(runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap())))
        val target = codexSettings()
        val model = ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        )
        val provider = localProvider(executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(model)))
        for (pending in listOf(false, true)) {
            val storage = InMemoryKodexAgentStorage(source, AgentId(507))
            val input = storage.appendTestCommits(testUserMessage("u".repeat(100_000)))
            storage.appendTestCommits(Continuation.Acp("client", source.cwd, "session", input, emptySet()))
            if (pending) storage.appendTestCommits(StableResponsesObservation(TokenCountDiagnostics(
                responses = ResponsesRequestDiagnostics("r", "p", "2026-12-27T00:00:00Z", 1L, "DispatchPending", emptyList()),
            )))
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            val head = storage.currentHead()
            val next = if (pending) target else target.copy(instructions = "x".repeat(100_000))
            assertIs<SwitchLlmResult.Rejected>(provider.reconfigure(
                owner.modelRequest(), frontier, source, next, testPrefix(), emptyList(), emptyList(), true, "switch",
            ))
            assertEquals(frontier, owner.currentFrontier())
            assertEquals(head.headIndex, storage.currentHead().headIndex)
        }
    }

    test("legacy equivalence preserves the original runner; dependent intent cannot mix catalog frames") {
        val cwd = AgentCwd("env", "/project")
        val config = LlmConfig.Codex("provider", OpenAiModelId("model"), ReasoningEffort.Medium)
        val source = testResponsesSettings(cwd = cwd, runner = AgentRunnerSettings.Responses(
            Recorded.Legacy(FixedLegacyResponses(config.providerId, config.model)),
            parallelToolCalls = true, installationId = "installation", sessionId = "session",
        ))
        var paired: LlmConfig.Responses? = config
        val admission = ExecutionAdmission(
            resolveResponses = { if (it is Recorded.Current) it.value else config },
            resolveGemini = { null }, acpDefaultModel = { _, _ -> null },
            guardDirectory = { _, _ -> fail("same workspace") },
            captureCatalogPair = { _, _ -> CatalogPairBasis(paired) {} },
        )
        val target = ExecutionConfigurationIntent.Target(config = config)
        val prefs = ExecutionConfigurationIntent.ResponsesPreferences(parallelToolCalls = true)
        for (intent in listOf(target, prefs, ExecutionConfigurationIntent.Workspace(cwd))) {
            assertTrue(admission.isUnchangedForSampling(source, intent))
            val admitted = admission.resolve(source, intent)
            assertTrue(admitted.unchanged)
            assertEquals(source, admitted.settings)
            assertEquals(config, admitted.resolvedPrevious)
        }
        paired = null
        val rejected = assertFailsWith<RejectedControl> { admission.resolve(source, prefs) }
        assertEquals(SwitchLlmRejection.FrontierChanged.name, rejected.code)
        val independent = admission.resolve(source, target)
        assertFalse(independent.unchanged)
        assertNull(independent.settings.responsesRunner.sessionId)
    }

    test("expandWindow and retained projection strip SubagentCreated prompts without mutating containers") {
        val original = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker", "private task")
        val projected = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker")
        val legacy = IndexEvent.NoSteer.SubagentCreated(AgentId(82))
        val user = testUserMessage("keep")
        assertEquals(projected, original.toCompactionRetainedItemOrNull())
        assertEquals(legacy, legacy.toCompactionRetainedItemOrNull())
        val summary = CompactionPoint.Summary("prior", listOf(user, original), "summary-id")
        val singleBoundary = CompactionPoint.Repaired(listOf(CompactionPoint.Pruned(listOf(original, summary, legacy))))
        val expanded = singleBoundary.expandWindow()
        assertFalse(expanded.ambiguous)
        assertEquals(listOf<CompactionRetainedItem>(projected, user, projected), expanded.history)
        assertEquals(CompactionPoint.Summary("prior", emptyList(), "summary-id"), expanded.artifact)
        assertEquals(listOf<AgentCommit>(legacy), expanded.active)
        assertEquals(
            expanded.history,
            CompactionPoint.Pruned(listOf(CompactionPoint.Handoff(1L, 0, expanded.history))).expandWindow().history,
        )
        val multiBoundary = CompactionPoint.Repaired(
            listOf(CompactionPoint.Pruned(listOf(original, summary, CompactionPoint.Handoff(12L, 4, listOf(original, legacy))))),
        )
        val ambiguous = multiBoundary.expandWindow()
        assertTrue(ambiguous.ambiguous)
        assertTrue(ambiguous.history.isEmpty())
        assertNull(ambiguous.artifact)
        assertEquals("private task", original.prompt)
        assertEquals(listOf<AgentCommit>(original, summary, legacy), (singleBoundary.items.single() as CompactionPoint.Pruned).items)
    }

    test("ResponsesWindow strips untrusted private payloads, keeps readable history and work, and replaces closed work with one fresh Handoff") {
        val settings = codexSettings()
        val config = LlmConfig.Codex("codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium, null)
        val through = HistoryPosition(42L, 3)
        val user1 = testUserMessage("initial goal")
        val progress = IndexEvent.NoSteer.ProgressNote("checkpoint note")
        val nativeRetained = testUserMessage("kept from native")
        val secretOnly = StableReasoning(ResponseItem.Reasoning(encryptedContent = "cipher-only"))
        val plainWithCipher = StableReasoning(ResponseItem.Reasoning(
            encryptedContent = "cipher",
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("kept summary")),
        ))
        val tool = testCompletedTool(testFunctionCall("inspect", "call-1"), "payload")
        val assistant = testAssistantMessage("working on it")
        val window = ResponsesWindow(
            settings = settings,
            config = config,
            protocol = OpenAiResponsesProtocol.CodexApi,
            prefix = "",
            tools = emptyList(),
            agent = AgentId(1),
            epoch = 0L,
            checkpointPosition = HistoryPosition(1L, 0),
        )
        val evidence = ResponsesEvidence(
            history = listOf(user1, progress, nativeRetained),
            artifact = CompactionPoint.Native(encryptedContent = "opaque"),
            work = listOf(
                ReplaySlot(secretOnly, delivered = true),
                ReplaySlot(plainWithCipher, delivered = true),
                ReplaySlot(tool, delivered = true),
                ReplaySlot(assistant, delivered = true),
            ),
            groups = emptyList(),
            windowState = null,
            ambiguous = false,
        )
        val projected = window.project(evidence)
        assertTrue(projected.input.none { it is ResponseItem.Compaction })
        // ModelHistoryProjection omits keyless StableReasoning on Responses; untrusted ciphertext must not leak.
        assertTrue(projected.input.none { it is ResponseItem.Reasoning })
        assertEquals(1, projected.input.count { it is ResponseItem.Message && it.role == MessageRole.Developer })
        val handoffIndex = projected.input.indexOfFirst { it is ResponseItem.Message && it.role == MessageRole.Developer }
        val beforeHandoff = projected.input.subList(0, handoffIndex)
        assertEquals(3, beforeHandoff.size)
        assertEquals(ResponseItem.Message(role = MessageRole.User, content = user1.content), beforeHandoff[0])
        val progressMessage = assertIs<ResponseItem.Message>(beforeHandoff[1])
        assertEquals(MessageRole.User, progressMessage.role)
        assertTrue(progressMessage.content.any { it is ContentItem.InputText && "checkpoint note" in it.text })
        assertEquals(ResponseItem.Message(role = MessageRole.User, content = nativeRetained.content), beforeHandoff[2])
        val afterHandoff = projected.input.subList(handoffIndex + 1, projected.input.size)
        assertEquals(3, afterHandoff.size)
        assertEquals("call-1", assertIs<ResponseItem.FunctionCall>(afterHandoff[0]).callId)
        assertEquals("call-1", assertIs<ResponseItem.FunctionCallOutput>(afterHandoff[1]).callId)
        val assistantMessage = assertIs<ResponseItem.Message>(afterHandoff[2])
        assertEquals(MessageRole.Assistant, assistantMessage.role)
        assertEquals(assistant.content, assistantMessage.content)
        val handoff = assertIs<CompactionPoint.Handoff>(
            assertNotNull(window.select(evidence, CompactionPoint.Handoff(through.commitIndex, through.partIndex), null, HandoffCause.Manual, null)),
        )
        assertEquals(
            CompactionPoint.Handoff(
                through.commitIndex,
                through.partIndex,
                listOf(user1, nativeRetained, ToolIntentTitle("read_media"), assistant),
                windowState = CompactionWindowState(v = 1, anchor = null, groups = emptyList()),
            ),
            handoff,
        )
    }

    test("No needless replacement; unrepresentable active work requires a read-back boundary") {
        val settings = codexSettings()
        val config = LlmConfig.Codex("codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium, null)
        val window = ResponsesWindow(
            settings = settings,
            config = config,
            protocol = OpenAiResponsesProtocol.CodexApi,
            prefix = "",
            tools = emptyList(),
            agent = AgentId(1),
            epoch = 0L,
        )
        val pointer = CompactionPoint.Handoff(20L, 0)
        val user = testUserMessage("only text")
        val unknown = UnknownWork(JsonObject(emptyMap()))
        val userOnly = ResponsesEvidence(
            history = emptyList(),
            artifact = null,
            work = listOf(ReplaySlot(user, delivered = true)),
            groups = emptyList(),
            windowState = null,
            ambiguous = false,
        )
        val pureHandoff = ResponsesEvidence(
            history = emptyList(),
            artifact = CompactionPoint.Handoff(10L, 0),
            work = emptyList(),
            groups = emptyList(),
            windowState = null,
            ambiguous = false,
        )
        val withUnknown = ResponsesEvidence(
            history = emptyList(),
            artifact = null,
            work = listOf(ReplaySlot(unknown)),
            groups = emptyList(),
            windowState = null,
            ambiguous = false,
        )

        assertNull(window.select(userOnly, pointer, null, HandoffCause.Manual, null))
        assertNull(window.select(userOnly, pointer, null, HandoffCause.Soft, null))
        assertNull(window.select(pureHandoff, pointer, null, HandoffCause.Manual, null))
        assertEquals(pointer, window.select(withUnknown, pointer, null, HandoffCause.Manual, null))
    }

    test("switches replace unreplayable windows and drop protected work only on hard overflow") {
        val settings = codexSettings()
        val through = HistoryPosition(99L, 2)
        val user = testUserMessage("keep me")
        val oldHandoff = CompactionPoint.Handoff(12L, 0)
        val tool = testCompletedTool(testFunctionCall("lookup", "c1"), "huge")
        val progress = IndexEvent.NoSteer.ProgressNote("step 2")
        val systemNote = IndexEvent.NoSteer.ProgressNote("system", systemNotice = true)

        val essential = listOf<CompactionRetainedItem>(user, progress, systemNote).essentialHandoffRetainedItems()
        assertEquals(listOf<CompactionRetainedItem>(progress), essential)

        val baseCodec = ResponsesSwitchCodec({ 512L }, emptyList(), OpenAiResponsesProtocol.CodexApi, agentId = AgentId(1))
        val rejectToolCodec = object : SwitchCodec by baseCodec {
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean =
                tool !in window && baseCodec.canReplay(window, target)
        }

        val unpreparedNoResumePlan = rejectToolCodec.switchPlan(
            source = settings,
            target = settings,
            window = listOf(CompactionPoint.Pruned(listOf(user, oldHandoff)), tool),
            through = through,
            continuation = null,
            retainedItems = essential,
        )
        val pointer = CompactionPoint.Handoff(99L, 2)
        assertEquals(pointer, unpreparedNoResumePlan.checkpoint)
        val unpreparedNoResume = rejectToolCodec.switchCommits(
            source = settings,
            target = settings,
            window = listOf(CompactionPoint.Pruned(listOf(user, oldHandoff)), tool),
            through = through,
            continuation = null,
            resume = false,
            retainedItems = essential,
        )
        assertFalse(unpreparedNoResume.continuationReused)
        assertEquals(listOf(settings, pointer), unpreparedNoResume.commits)

        val oversizedUser = testUserMessage("z".repeat(8096))
        val unpreparedResumePlan = baseCodec.switchPlan(
            source = settings,
            target = settings,
            window = listOf(oversizedUser),
            through = through,
            continuation = null,
            retainedItems = essential,
        )
        assertEquals(pointer, unpreparedResumePlan.checkpoint)
        val unpreparedResume = baseCodec.switchCommits(
            source = settings,
            target = settings,
            window = listOf(oversizedUser),
            through = through,
            continuation = null,
            resume = true,
            retainedItems = essential,
        )
        assertFalse(unpreparedResume.continuationReused)
        assertEquals(listOf(settings, pointer, Resume()), unpreparedResume.commits)

        val codexModel = ModelInfo(
            slug = OpenAiModelId("gpt-5"),
            displayName = "GPT-5",
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "m")),
            contextWindow = 1_000L,
        )
        val target = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(codexModel))
        val deliveredStorage = InMemoryKodexAgentStorage(settings, agentId = AgentId(1))
        deliveredStorage.appendTestCommits(CompactionPoint.Pruned(listOf(user, oldHandoff)))
        deliveredStorage.appendTestCommits(testAssistantMessage("a".repeat(4000)))
        val deliveredHead = deliveredStorage.appendTestCommits(
            StableResponsesObservation(
                TokenCountDiagnostics(
                    responses = ResponsesRequestDiagnostics("r1", "codex", "2026-12-27T00:00:00Z", 1L, "Success", emptyList()),
                ),
            ),
        )
        val deliveredFrontier = deliveredStorage.currentMainTrackFrontier()
        val deliveredRows = deliveredStorage.modelWindowAt(deliveredHead, deliveredFrontier.revertClock)
        val deliveredWindow = deliveredStorage.modelWindowAt(
            TimelineHead(deliveredFrontier.revertClock, deliveredHead),
            ResponsesWindowTypes + samplingEvidenceTypes,
        )
        val deliveredThrough = deliveredWindow.suffix.last().position
        val deliveredPrepared = ResponsesSwitchCodec(
            tools = emptyList(),
            protocol = OpenAiResponsesProtocol.CodexApi,
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            agentId = AgentId(1),
        ).prepare(
            settings,
            settings,
            FrozenSwitchWindow(
                deliveredStorage, deliveredFrontier, deliveredHead, deliveredThrough, deliveredRows,
                continuation = null, settled = emptyList(), prefixSource = null, resume = false,
                window = deliveredWindow,
            ),
        )
        val deliveredPlan = assertNotNull(deliveredPrepared.preparedPlanOrNull())
        val deliveredKind = assertIs<SwitchWindowKind.FreshWindow>(deliveredPlan.kind)
        val freshHandoff = assertIs<CompactionPoint.Handoff>(deliveredPlan.checkpoint)
        assertEquals(freshHandoff, deliveredKind.checkpoint)
        // Oversized fresh assistant forces two-generation eviction of older user before itself, leaving a fitting Handoff.
        assertEquals(
            CompactionPoint.Handoff(
                deliveredThrough.commitIndex,
                deliveredThrough.partIndex,
                emptyList(),
                windowState = CompactionWindowState(v = 1, anchor = null, groups = emptyList()),
            ),
            freshHandoff,
        )
        val deliveredCommits = deliveredPrepared.switchCommits(
            source = settings,
            target = settings,
            window = deliveredRows.map { it.commit },
            through = deliveredThrough,
            continuation = null,
            resume = false,
        )
        assertFalse(deliveredCommits.continuationReused)
        assertEquals(listOf(settings, freshHandoff), deliveredCommits.commits)

        val undeliveredStorage = InMemoryKodexAgentStorage(settings, agentId = AgentId(1))
        val undeliveredHead = undeliveredStorage.appendTestCommits(oversizedUser)
        val undeliveredFrontier = undeliveredStorage.currentMainTrackFrontier()
        val undeliveredRows = undeliveredStorage.modelWindowAt(undeliveredHead, undeliveredFrontier.revertClock)
        val undeliveredWindow = undeliveredStorage.modelWindowAt(
            TimelineHead(undeliveredFrontier.revertClock, undeliveredHead),
            ResponsesWindowTypes + samplingEvidenceTypes,
        )
        val undeliveredThrough = undeliveredWindow.suffix.last().position
        val undeliveredPrepared = ResponsesSwitchCodec(
            tools = emptyList(),
            protocol = OpenAiResponsesProtocol.CodexApi,
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            agentId = AgentId(1),
        ).prepare(
            settings,
            settings,
            FrozenSwitchWindow(
                undeliveredStorage, undeliveredFrontier, undeliveredHead, undeliveredThrough, undeliveredRows,
                continuation = null, settled = emptyList(), prefixSource = null, resume = true,
                window = undeliveredWindow,
            ),
        )
        val undeliveredPlan = assertNotNull(undeliveredPrepared.preparedPlanOrNull())
        val activePointer = CompactionPoint.Handoff(undeliveredThrough.commitIndex, undeliveredThrough.partIndex)
        assertEquals(activePointer, undeliveredPlan.checkpoint)
        val undeliveredCommits = undeliveredPrepared.switchCommits(
            source = settings,
            target = settings,
            window = undeliveredRows.map { it.commit },
            through = undeliveredThrough,
            continuation = null,
            resume = true,
        )
        assertFalse(undeliveredCommits.continuationReused)
        assertEquals(listOf(settings, activePointer, Resume()), undeliveredCommits.commits)
    }

    test("ResponsesSwitchCodec canReplay uses LlmConfig and never enables opaque private replay by default") {
        val user = testUserMessage("short message")
        val progress = IndexEvent.NoSteer.ProgressNote("progress")
        val nestedPruned = CompactionPoint.Pruned(listOf(user, progress, CompactionPoint.Handoff(50L, 1)))
        val nestedRepaired = CompactionPoint.Repaired(listOf(user, CompactionPoint.Handoff(50L, 1)))
        val nestedNative = CompactionPoint.Pruned(listOf(CompactionPoint.Native(encryptedContent = "opaque"), user))
        val nestedEncrypted = CompactionPoint.Repaired(listOf(StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret")), user))

        val openAiSettings = codexSettings()
        val openAiCodec = ResponsesSwitchCodec({ 1024L }, emptyList(), OpenAiResponsesProtocol.CodexApi, agentId = AgentId(1))
        assertTrue(openAiCodec.canReplay(listOf(nestedPruned), openAiSettings))
        assertTrue(openAiCodec.canReplay(listOf(nestedRepaired), openAiSettings))
        assertFalse(openAiCodec.canReplay(listOf(nestedNative), openAiSettings))
        assertFalse(openAiCodec.canReplay(listOf(nestedEncrypted), openAiSettings))

        val deepSeekSettings = deepSeekSettings()
        val deepSeekCodec = ResponsesSwitchCodec({ 1024L }, emptyList(), OpenAiResponsesProtocol.DeepSeekResponses, agentId = AgentId(1))
        assertTrue(deepSeekCodec.canReplay(listOf(nestedPruned), deepSeekSettings))
        assertTrue(deepSeekCodec.canReplay(listOf(nestedRepaired), deepSeekSettings))
        assertFalse(deepSeekCodec.canReplay(listOf(nestedNative), deepSeekSettings))
        assertFalse(deepSeekCodec.canReplay(listOf(nestedEncrypted), deepSeekSettings))

        val legacySettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(FixedLegacyResponses("codex", OpenAiModelId("gpt-5")))),
        )
        assertFalse(openAiCodec.canReplay(listOf(user), legacySettings))
    }

    test("resolveResponsesBinding enforces exact protocol family, special tiers, and legacy DeepSeek tier rejection") {
        val model = OpenAiModelId("gpt-5")
        val codexModel = ModelInfo(
            slug = model,
            displayName = "GPT-5",
            supportedReasoningLevels = listOf(
                ReasoningEffortPreset(ReasoningEffort.Medium, "m"),
                ReasoningEffortPreset(ReasoningEffort.High, "h"),
            ),
            serviceTiers = listOf(ModelServiceTier("priority", "Fast", "fast")),
            contextWindow = 100_000L,
            autoCompactionTokenLimit = 80_000L,
        )
        val codexTarget = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(codexModel))
        val deepSeekModel = ModelInfo(
            slug = OpenAiModelId("deepseek-v4-pro"),
            displayName = "DeepSeek",
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.High, "h")),
            contextWindow = 100_000L,
        )
        val deepSeekTarget = executionTarget("ds", OpenAiResponsesProtocol.DeepSeekResponses, listOf(deepSeekModel))

        val standard = codexSettings(tier = null)
        val standardBinding = resolveResponsesBinding(standard, codexTarget)
        assertEquals(LlmConfig.Codex("codex", model, ReasoningEffort.Medium, null), standardBinding.config)
        assertEquals(80_000L, standardBinding.threshold)
        assertEquals(95_000L, standardBinding.effectiveWindow)

        val fast = codexSettings(tier = ServiceTier.Fast)
        assertEquals(ServiceTier.Fast, (resolveResponsesBinding(fast, codexTarget).config as LlmConfig.Codex).tier)
        assertFailsWith<ProviderUnavailableException> {
            resolveResponsesBinding(codexSettings(tier = ServiceTier.Flex), codexTarget)
        }
        assertFailsWith<ProviderUnavailableException> {
            resolveResponsesBinding(codexSettings(providerId = "ds", model = deepSeekModel.slug, effort = ReasoningEffort.High), deepSeekTarget)
        }
        assertFailsWith<ProviderUnavailableException> {
            resolveResponsesBinding(deepSeekSettings(providerId = "codex", model = model, effort = ReasoningEffort.High), codexTarget)
        }

        val legacyCodex = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.Responses(
                Recorded.Legacy(FixedLegacyResponses("codex", model, ReasoningEffort.High, ServiceTier.Fast)),
            ),
        )
        assertEquals(
            LlmConfig.Codex("codex", model, ReasoningEffort.High, ServiceTier.Fast),
            resolveResponsesBinding(legacyCodex, codexTarget).config,
        )

        val legacyCustom = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.Responses(
                Recorded.Legacy(FixedLegacyResponses("codex", model, ReasoningEffort.Custom("custom-effort"), null)),
            ),
        )
        assertNull(tryResolveResponsesBinding(legacyCustom, codexTarget))

        val legacyDsWithTier = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.Responses(
                Recorded.Legacy(FixedLegacyResponses("ds", deepSeekModel.slug, ReasoningEffort.High, ServiceTier.Fast)),
            ),
        )
        assertNull(tryResolveResponsesBinding(legacyDsWithTier, deepSeekTarget))
        assertFailsWith<ProviderUnavailableException> {
            resolveResponsesBinding(legacyDsWithTier, deepSeekTarget)
        }
    }

    test("ResponsesWindow keeps legacy Native portable, respects privateInvalidThrough, preserves active groups, and retains ToolIntentTitle") {
        val model = OpenAiModelId("gpt-5")
        val settings = codexSettings(privateInvalidThrough = HistoryPosition(2L, 0))
        val config = LlmConfig.Codex("codex", model, ReasoningEffort.Medium, null)
        val user = testUserMessage("keep me")
        val title = ToolIntentTitle("apply_patch")
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "cipher-1"))
        val newerSecret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "cipher-2"))
        val binding = CompactionPrivateBinding("CodexApi", "codex", "gpt-5", settings.cwd, "gen", AgentId(7), 0L)
        val evidence = ResponsesEvidence(
            history = listOf(user, title),
            artifact = CompactionPoint.Native(encryptedContent = "opaque-artifact"),
            work = listOf(
                ReplaySlot(secret, origin = HistoryPosition(2L, 0), privateBinding = binding),
                ReplaySlot(newerSecret, origin = HistoryPosition(3L, 0), privateBinding = binding),
            ),
            groups = emptyList(),
            windowState = null,
            ambiguous = false,
        )
        val window = ResponsesWindow(
            settings = settings,
            config = config,
            protocol = OpenAiResponsesProtocol.CodexApi,
            prefix = "",
            tools = emptyList(),
            agent = AgentId(7),
            epoch = 0L,
            checkpointPosition = HistoryPosition(1L, 0),
            privateBindingGeneration = "gen",
        )
        val projected = window.project(evidence)
        assertTrue(projected.input.none { it is ResponseItem.Compaction })
        assertEquals(1, projected.input.count { it is ResponseItem.Message && it.role == MessageRole.User })
        assertEquals(1, projected.input.count { it is ResponseItem.Message && it.role == MessageRole.Developer })
        assertEquals(listOf(newerSecret.item), projected.input.filterIsInstance<ResponseItem.Reasoning>())

        val deepSeekCfg = LlmConfig.DeepSeek("ds", OpenAiModelId("deepseek-v4-pro"), ReasoningEffort.High)
        val dsWindow = ResponsesWindow(
            settings = deepSeekSettings(),
            config = deepSeekCfg,
            protocol = OpenAiResponsesProtocol.DeepSeekResponses,
            prefix = "",
            tools = emptyList(),
            agent = AgentId(7),
            epoch = 0L,
            checkpointPosition = HistoryPosition(1L, 0),
        )
        val dsProjected = dsWindow.project(evidence)
        assertTrue(dsProjected.input.none { it is ResponseItem.Compaction })
        assertTrue(dsProjected.input.none { it is ResponseItem.Message && it.role == MessageRole.Developer })
        assertTrue(dsProjected.input.any { it is ResponseItem.Message && it.role == MessageRole.User })

        val pointer = CompactionPoint.Handoff(5L, 0)
        val existingState = evidence.copy(windowState = CompactionWindowState(v = 1))
        val replacedState = assertIs<CompactionPoint.Handoff>(
            assertNotNull(window.select(existingState, pointer, null, HandoffCause.Rejected, null)),
        )
        assertEquals(listOf<CompactionRetainedItem>(user, title), replacedState.retainedItems)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = emptyList()), replacedState.windowState)
        val blockedAmbiguous = evidence.copy(ambiguous = true)
        assertEquals(pointer, window.select(blockedAmbiguous, pointer, null, HandoffCause.Rejected, null))
        val activeGroup = CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)
        val withActiveGroup = evidence.copy(
            work = listOf(ReplaySlot(user, origin = HistoryPosition(3L, 0), inbound = true)),
            groups = listOf(activeGroup),
        )
        val prunedGroup = assertIs<CompactionPoint.Pruned>(
            assertNotNull(window.select(withActiveGroup, pointer, null, HandoffCause.Rejected, null)),
        )
        assertEquals(listOf<AgentCommit>(user), prunedGroup.items.drop(1))
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(activeGroup)), prunedGroup.windowState)
        assertNull(window.select(evidence, pointer, null, HandoffCause.Rejected, null, blocksCompaction = true))

        val newFormatLeafWindow = evidence.copy(
            history = listOf(testUserMessage("history ".repeat(100)), title),
            artifact = null,
            work = listOf(ReplaySlot(user, origin = HistoryPosition(3L, 0), delivered = true, inbound = true)),
        )
        val selected = assertNotNull(window.select(newFormatLeafWindow, pointer, null, HandoffCause.Manual, null))
        val handoff = assertIs<CompactionPoint.Handoff>(selected)
        assertEquals(CompactionWindowState(v = 1, anchor = 0, groups = emptyList()), handoff.windowState)
        // Shrinking retreats lower-priority ToolIntentTitle and older history while preserving the fresh inbound anchor.
        assertEquals(listOf<CompactionRetainedItem>(user), handoff.retainedItems)

        val nonShrinking = evidence.copy(
            history = listOf(user, title),
            artifact = null,
            work = emptyList(),
        )
        assertNull(window.select(nonShrinking, pointer, null, HandoffCause.Manual, null))
    }

    test("ResponsesSwitchCodec rejects Legacy targets, skips soft cuts and replaces unsupported images") {
        val model = OpenAiModelId("gpt-5")
        val codexModel = ModelInfo(
            slug = model,
            displayName = "GPT-5",
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "m")),
            contextWindow = 10_000L,
            autoCompactionTokenLimit = 50L,
        )
        val target = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(codexModel))
        val source = codexSettings()
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(9))
        val head = storage.appendTestCommits(testUserMessage("x".repeat(600)))
        val frontier = storage.currentMainTrackFrontier()
        val rows = storage.modelWindowAt(head, frontier.revertClock)
        val modelWindow = ModelWindow(null, rows)
        val frozen = FrozenSwitchWindow(
            storage, frontier, head, rows.last().position, rows,
            continuation = null, settled = emptyList(),
            prefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix },
            window = modelWindow,
        )
        val codec = ResponsesSwitchCodec(
            tools = emptyList(),
            protocol = OpenAiResponsesProtocol.CodexApi,
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            agentId = AgentId(9),
        )

        val legacyTarget = KodexAgentSettings(
            cwd = source.cwd,
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(FixedLegacyResponses("codex", model))),
        )
        assertFailsWith<SwitchTargetUnsupportedException> {
            codec.prepare(source, legacyTarget, frozen)
        }

        // Cost exceeds soft threshold (50) yet stays within effectiveWindow (9_500): must replay without cutting.
        val prepared = codec.prepare(source, source, frozen)
        val plan = assertNotNull(prepared.preparedPlanOrNull())
        assertEquals(SwitchWindowKind.ReplayWindow, plan.kind)
        assertNull(plan.checkpoint)

        // A text-only target cannot project the image group even with no retained history.
        val textOnlyModel = codexModel.copy(inputModalities = listOf("text"))
        val textOnlyTarget = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(textOnlyModel))
        val imgStorage = InMemoryKodexAgentStorage(source, agentId = AgentId(10))
        val imgHead = imgStorage.appendTestCommits(testCompletedTool(testFunctionCall("img", "c1"), "abc"))
        val imgFrontier = imgStorage.currentMainTrackFrontier()
        val imgRows = imgStorage.modelWindowAt(imgHead, imgFrontier.revertClock)
        val imgFrozen = FrozenSwitchWindow(
            imgStorage, imgFrontier, imgHead, imgRows.last().position, imgRows,
            continuation = null, settled = emptyList(),
            prefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix },
            window = ModelWindow(null, imgRows),
        )
        val textOnlyCodec = ResponsesSwitchCodec(
            tools = emptyList(),
            protocol = OpenAiResponsesProtocol.CodexApi,
            providerResolver = { id -> textOnlyTarget.takeIf { it.providerId == id } },
            agentId = AgentId(10),
        )
        val textPlan = assertNotNull(textOnlyCodec.prepare(source, source, imgFrozen).preparedPlanOrNull())
        assertEquals(CompactionPoint.Handoff(imgHead, imgRows.last().partIndex), textPlan.checkpoint)
    }

    test("CompactionPoint.Handoff keeps backward-compatible JSON encoding and round-trips retained items") {
        val legacyJson = """{"type":"CompactionPoint.Handoff","through_commit_index":27,"through_part_index":0}"""
        val decodedLegacy = assertIs<CompactionPoint.Handoff>(CommitType.CompactionPoint.decodePayloadJson(legacyJson))
        assertEquals(CompactionPoint.Handoff(27L, 0, emptyList()), decodedLegacy)

        val progressNote = IndexEvent.NoSteer.ProgressNote("Saved state")
        val withRetained = CompactionPoint.Handoff(27L, 1, listOf(progressNote))
        val roundTripped = assertIs<CompactionPoint.Handoff>(
            CommitType.CompactionPoint.decodePayloadJson(withRetained.encodePayloadJson()),
        )
        assertEquals(withRetained, roundTripped)
    }
}
