package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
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
import io.github.stream29.kodex.provider.llm.responses.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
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

private fun localPlanner(target: ProviderExecutionTarget): LlmWindowPlanner = createWindowPlanner(
    toolSpecs = emptyList(),
    providerResolver = { id -> target.takeIf { it.providerId == id } },
    geminiProviderResolver = { null },
)

private fun AgentCommit.receiptDiagnosticsOrNull(): TokenCountDiagnostics? = when (this) {
    is LlmRequestMeta.Response -> diagnostics
    is StableResponsesObservation -> diagnostics
    else -> null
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
            val head = storage.currentHead()
            val history = storage.modelWindowAt(TimelineHead(head.revertClock, head.headIndex), ResponsesWindowTypes)
            assertTrue(history.suffix.none { it.commit is StableResponsesObservation })
            assertEquals(1, history.suffix.count { it.commit is ArchivedLog })
            val evidence = history.responsesSlots()
            assertEquals(listOf<AgentCommit>(testUserMessage("continue")), evidence.split().active)
            assertTrue(evidence.split().closed.size > 2000)
            val output = ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("resumed-${config.model.value}")),
            )
            val upstream = testOpenAiClient(
                onCreateResponse = { _, beforeSend ->
                    flow {
                        beforeSend?.invoke()
                        emit(ResponsesStreamEvent.Completed(Response("r-2878", output = listOf(output), endTurn = true)))
                    }
                },
            )
            val planner = localPlanner(target)
            val switchPlan = assertIs<SwitchWindowPlan.Apply>(
                planner.planSwitch(AgentId(2878), source, settings, owner.modelInput(source)),
            )
            val switchPoint = assertNotNull(switchPlan.checkpoint)
            val switchIdx = owner.commit(frontier, listOf(switchPlan.nextSettings, switchPoint, Resume()))
            val group = storage.groupAt(switchIdx)
            assertTrue(group.none { it is ArchivedLog })
            val point = group.filterIsInstance<CompactionPoint>().single()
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
            val softPlan = assertIs<LocalCompactionPlan.Selected>(
                planner.planLocalCompaction(AgentId(2878), owner.modelInput(), LocalCompactionCause.SoftAuto),
            )
            owner.commit(owner.currentFrontier(), listOf(softPlan.checkpoint))
            assertSendable()
            assertEquals(
                LocalCompactionPlan.Unchanged,
                planner.planLocalCompaction(AgentId(2878), owner.modelInput(), LocalCompactionCause.Manual),
            )
            storage.appendTestCommits(testUserMessage("y".repeat(100_000)))
            val manualPlan = assertIs<LocalCompactionPlan.Selected>(
                planner.planLocalCompaction(AgentId(2878), owner.modelInput(), LocalCompactionCause.Manual),
            )
            owner.commit(owner.currentFrontier(), listOf(manualPlan.checkpoint))
            assertSendable()
            val before = storage.currentHead()
            val provider = ResponsesLlmProvider(
                client = upstream,
                providerResolver = { id -> target.takeIf { it.providerId == id } },
                agentId = AgentId(2878),
                authority = testProviderAuthority(),
            )
            val sampled = provider.sampleOnce(owner.modelInput(), ProviderStreamSink {})
            assertTrue(sampled.tools.isEmpty())
            owner.commit(owner.currentFrontier(), sampled.parts)
            val after = owner.currentFrontier()
            assertTrue(after.mainTrackIndex > before.headIndex)
            val written = storage.getCommitsIn(
                (head.headIndex + 1L)..storage.currentHead().headIndex, expectedRevertClock = head.revertClock,
            )
            assertTrue(written.none { it.commit is ArchivedLog })
            val finalGroup = written.filter { it.commitIndex == after.mainTrackIndex }.map { it.commit }
            assertEquals(output.content, finalGroup.filterIsInstance<AssistantMessage.Final>().single().content)
            val receipt = finalGroup.mapNotNull { it.receiptDiagnosticsOrNull() }.single()
            assertEquals(config.model.value, receipt.requestedModel)
            val success = assertNotNull(receipt.responses)
            assertEquals("Success", success.outcome)
            provider.close()
        }
    }

    test("manual compaction keeps an empty or minimal window without dispatch") {
        val settings = codexSettings()
        val target = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        ))).copy(compactionMode = ResponsesCompactionMode.LocalSummary())
        val planner = localPlanner(target)
        val storage = InMemoryKodexAgentStorage(settings, AgentId(501))
        val owner = TestTurnOwner(storage)
        owner.acquire()
        suspend fun unchanged(interruptedPending: Boolean = false) {
            val head = storage.currentHead()
            assertEquals(
                LocalCompactionPlan.Unchanged,
                planner.planLocalCompaction(AgentId(501), owner.modelInput(), LocalCompactionCause.Manual, interruptedPending = interruptedPending),
            )
            assertEquals(head.headIndex, storage.currentHead().headIndex)
        }
        unchanged()
        storage.appendTestCommits(testUserMessage("short"))
        unchanged(interruptedPending = true)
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
        val changed = resolveResponsesBinding(initial, a.copy(privateBindingGeneration = "other"))
        assertFailsWith<ProviderUnavailableException> { binding.requireSame(changed) }
        assertNotEquals(binding.costDomain, changed.costDomain)
        assertEquals(600L, binding.handoffCapacity(rejectedCost = 600L))
        assertEquals(changed.effectiveWindow, changed.handoffCapacity(rejectedCost = null))
        var current = initial
        for (target in listOf(b, a)) {
            val next = current.copy(runner = codexSettings(target.providerId).runner)
            val plan = assertIs<SwitchWindowPlan.Apply>(
                localPlanner(target).planSwitch(id, current, next, owner.modelInput(current)),
            )
            val commitIndex = owner.commit(
                owner.currentFrontier(),
                listOfNotNull<AgentCommit>(plan.nextSettings, plan.checkpoint, Resume()),
            )
            current = storage.groupAt(commitIndex).filterIsInstance<KodexAgentSettings>().single()
            assertTrue(assertNotNull(current.privateInvalidThrough) >= HistoryPosition(old, 1))
            val actual = resolveResponsesBinding(current, target)
            assertEquals(if (target == a) 600L else actual.effectiveWindow, actual.handoffCapacity(if (target == a) 600L else null))
            val head = storage.currentHead()
            val slots = storage.responsesSlots(TimelineHead(head.revertClock, head.headIndex))
            assertEquals(source, slots.work.single().privateBinding)
            val replay = ResponsesWindow(current, actual.config, protocol, "", emptyList(), id, epoch, privateBindingGeneration = "generation")
            assertFalse(replay.project(slots).input.containsPrivateInput())
        }
    }

    test("active overflow fits a bare boundary in all recovery modes; fixed cost and disabled bare handoff preserve the old window") {
        val settings = codexSettings()
        val config = (settings.responsesRunner.providerConfig as Recorded.Current).value
        val protocol = OpenAiResponsesProtocol.CodexApi
        val window = ResponsesWindow(settings, config, protocol, "", emptyList(), AgentId(503), 0L)
        val huge = testUserMessage("z".repeat(100_000))
        val evidence = ModelWindow(null, listOf(IndexedAgentCommit(1L, huge))).responsesSlots()
        val pointer = CompactionPoint.Handoff(1L, 0)
        val bare = testCompactionPoint(pointer)
        for (cause in listOf(HandoffCause.Soft, HandoffCause.Manual, HandoffCause.Rejected, HandoffCause.Unreadable)) {
            val selected = window.select(evidence, pointer, null, cause, 4096L)
            assertEquals(bare, selected)
            val after = ModelWindow(IndexedAgentCommit(2L, assertNotNull(selected)), emptyList()).responsesSlots()
            assertTrue(window.project(after).cost(protocol) < 4096L)
            assertNull(window.select(evidence, pointer, null, cause, 1L))
            assertNull(window.select(evidence, pointer, null, cause, 4096L, allowBareHandoff = false))
        }
    }

    test("fixed request overflow and unavailable target both reject before invalidating the source cursor") {
        val source = testResponsesSettings().copy(runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap())))
        val target = codexSettings()
        val model = ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
        )
        val planner = localPlanner(executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(model)))
        for (unavailable in listOf(false, true)) {
            val storage = InMemoryKodexAgentStorage(source, AgentId(507))
            val input = storage.appendTestCommits(testUserMessage("u".repeat(100_000)))
            val owner = TestTurnOwner(storage)
            val frontier = owner.acquire()
            val head = storage.currentHead()
            val cursor = AcpSessionCursor("client", source.cwd, "session", HistoryPosition(input, 0))
            val next = if (unavailable) codexSettings(providerId = "missing") else target.copy(instructions = "x".repeat(100_000))
            val rejected = assertIs<SwitchWindowPlan.Rejected>(
                planner.planSwitch(AgentId(507), source, next, owner.modelInput(source, acpCursor = cursor)),
            )
            assertEquals(
                if (unavailable) SwitchLlmRejection.TargetUnavailable.name else SwitchLlmRejection.MinimumCapacityExceeded.name,
                rejected.code,
            )
            assertEquals(frontier, owner.currentFrontier())
            assertEquals(head.headIndex, storage.currentHead().headIndex)
        }
    }

    test("legacy equivalence preserves the original runner; dependent intent cannot mix catalog frames") {
        val cwd = AgentCwd("env", "/project")
        val config = LlmConfig.Codex("provider", OpenAiModelId("model"), ReasoningEffort.Medium)
        val source = testResponsesSettings(cwd = cwd, runner = AgentRunnerSettings.Responses(
            Recorded.Legacy(FixedLegacyResponses(config.providerId, config.model)),
            parallelToolCalls = false, installationId = "installation", sessionId = "session",
        ))
        var paired: LlmConfig.Responses? = config
        val admission = ExecutionAdmission(
            resolveResponses = { if (it is Recorded.Current) it.value else config },
            resolveGemini = { null }, acpDefaultModel = { _, _ -> null },
            guardDirectory = { _, _ -> fail("same workspace") },
            captureCatalogPair = { _, _ -> CatalogPairBasis(paired) {} },
        )
        val target = ExecutionConfigurationIntent.Target(config = config)
        val prefs = ExecutionConfigurationIntent.ResponsesPreferences(parallelToolCalls = false)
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
        assertTrue(independent.settings.responsesRunner.parallelToolCalls)
    }

    test("retained projection strips SubagentCreated prompts without mutating originals and rejects nested checkpoints") {
        val original = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker", "private task")
        val projected = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker")
        val legacy = IndexEvent.NoSteer.SubagentCreated(AgentId(82))
        val user = testUserMessage("keep")
        assertEquals(projected, original.toCompactionRetainedItemOrNull())
        assertEquals(legacy, legacy.toCompactionRetainedItemOrNull())
        assertEquals(projected, original.checkpointItem())
        val point = CompactionPoint(
            retainedItems = listOf(user, original),
            artifact = CompactionPoint.Summary("prior"),
            active = listOf(legacy),
            windowState = CompactionWindowState(v = 1),
        )
        val items = point.toResponseHistoryItems()
        val text = items.filterIsInstance<ResponseItem.Message>().joinToString("\n") { msg ->
            msg.content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
        }
        assertTrue("keep" in text)
        assertFalse("private task" in text)
        assertFailsWith<IllegalArgumentException> {
            CompactionPoint(emptyList(), CompactionPoint.Handoff(12L, 4), listOf(point), CompactionWindowState(v = 1))
        }
        assertEquals("private task", original.prompt)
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
        val handoff = assertNotNull(window.select(evidence, CompactionPoint.Handoff(through.commitIndex, through.partIndex), null, HandoffCause.Manual, null))
        assertEquals(
            CompactionPoint(
                retainedItems = listOf(user1, nativeRetained, ToolIntentTitle("read_media"), assistant),
                artifact = CompactionPoint.Handoff(through.commitIndex, through.partIndex),
                active = emptyList(),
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
        )
        val pureHandoff = ResponsesEvidence(
            history = emptyList(),
            artifact = CompactionPoint.Handoff(10L, 0),
            work = emptyList(),
            groups = emptyList(),
            windowState = null,
        )
        val withUnknown = ResponsesEvidence(
            history = emptyList(),
            artifact = null,
            work = listOf(ReplaySlot(unknown)),
            groups = emptyList(),
            windowState = null,
        )

        assertNull(window.select(userOnly, pointer, null, HandoffCause.Manual, null))
        assertNull(window.select(userOnly, pointer, null, HandoffCause.Soft, null))
        assertNull(window.select(pureHandoff, pointer, null, HandoffCause.Manual, null))
        assertEquals(testCompactionPoint(pointer), window.select(withUnknown, pointer, null, HandoffCause.Manual, null))
    }

    test("switches replace unreplayable windows and drop protected work only on hard overflow") {
        val settings = codexSettings()
        val user = testUserMessage("keep me")
        val oldHandoff = CompactionPoint.Handoff(12L, 0)
        val progress = IndexEvent.NoSteer.ProgressNote("step 2")
        val systemNote = IndexEvent.NoSteer.ProgressNote("system", systemNotice = true)

        val essential = listOf<CompactionRetainedItem>(user, progress, systemNote).essentialHandoffRetainedItems()
        assertEquals(listOf<CompactionRetainedItem>(progress), essential)

        val oversizedUser = testUserMessage("z".repeat(8096))
        val codexModel = ModelInfo(
            slug = OpenAiModelId("gpt-5"),
            displayName = "GPT-5",
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "m")),
            contextWindow = 1_000L,
        )
        val target = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(codexModel))
        val codec = ResponsesSwitchCodec(emptyList()) { id -> target.takeIf { it.providerId == id } }

        val deliveredStorage = InMemoryKodexAgentStorage(settings, agentId = AgentId(1))
        deliveredStorage.appendTestCommits(testCompactionPoint(oldHandoff, retainedItems = listOf(user)))
        deliveredStorage.appendTestCommits(testAssistantMessage("a".repeat(4000)))
        val deliveredHead = deliveredStorage.appendTestCommits(
            StableResponsesObservation(
                TokenCountDiagnostics(
                    responses = ResponsesRequestDiagnostics("r1", "codex", "2026-12-27T00:00:00Z", 1L, "Success", emptyList()),
                ),
            ),
        )
        val deliveredFrontier = deliveredStorage.currentMainTrackFrontier()
        val deliveredWindow = deliveredStorage.modelWindowAt(
            TimelineHead(deliveredFrontier.revertClock, deliveredHead),
            ResponsesWindowTypes,
        )
        val deliveredThrough = deliveredWindow.suffix.last().position
        val deliveredPlan = codec.prepare(
            settings,
            settings,
            ResponsesSwitchInput(
                agentId = AgentId(1),
                revertClock = deliveredFrontier.revertClock,
                handoffThrough = deliveredThrough,
                window = deliveredWindow,
                storage = deliveredStorage,
            ),
        )
        val deliveredFresh = assertIs<ResponsesSwitchDecision.FreshWindow>(deliveredPlan.decision)
        // Oversized fresh assistant forces two-generation eviction of older user before itself, leaving a fitting Handoff.
        assertEquals(
            CompactionPoint(
                retainedItems = emptyList(),
                artifact = CompactionPoint.Handoff(deliveredThrough.commitIndex, deliveredThrough.partIndex),
                active = emptyList(),
                windowState = CompactionWindowState(v = 1, anchor = null, groups = emptyList()),
            ),
            deliveredFresh.checkpoint,
        )

        val undeliveredStorage = InMemoryKodexAgentStorage(settings, agentId = AgentId(1))
        val undeliveredHead = undeliveredStorage.appendTestCommits(oversizedUser)
        val undeliveredFrontier = undeliveredStorage.currentMainTrackFrontier()
        val undeliveredWindow = undeliveredStorage.modelWindowAt(
            TimelineHead(undeliveredFrontier.revertClock, undeliveredHead),
            ResponsesWindowTypes,
        )
        val undeliveredThrough = undeliveredWindow.suffix.last().position
        val undeliveredPlan = codec.prepare(
            settings,
            settings,
            ResponsesSwitchInput(
                agentId = AgentId(1),
                revertClock = undeliveredFrontier.revertClock,
                handoffThrough = undeliveredThrough,
                window = undeliveredWindow,
                storage = undeliveredStorage,
            ),
        )
        val undeliveredFresh = assertIs<ResponsesSwitchDecision.FreshWindow>(undeliveredPlan.decision)
        assertEquals(ResponsesProjectionTier.BareHandoff, undeliveredFresh.tier)
        assertEquals(
            testCompactionPoint(CompactionPoint.Handoff(undeliveredThrough.commitIndex, undeliveredThrough.partIndex)),
            undeliveredFresh.checkpoint,
        )
    }

    test("ResponsesSwitchCodec validates target LlmConfig, strips foreign private content, and rejects legacy targets") {
        val user = testUserMessage("short message")
        val progress = IndexEvent.NoSteer.ProgressNote("progress")
        val handoffCp = testCompactionPoint(CompactionPoint.Handoff(50L, 1), retainedItems = listOf(user, progress))
        val nativeCp = testCompactionPoint(CompactionPoint.Native(encryptedContent = "opaque"), active = listOf(user))
        val encryptedCp = testCompactionPoint(active = listOf(StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret")), user))

        val openAiSettings = codexSettings()
        val codexModel = ModelInfo(
            slug = OpenAiModelId("gpt-5"), displayName = "gpt-5", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "m")),
        )
        val openAiTarget = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(codexModel))
        val openAiCodec = ResponsesSwitchCodec(emptyList()) { id -> openAiTarget.takeIf { it.providerId == id } }

        val deepSeekSettings = deepSeekSettings()
        val dsModel = ModelInfo(
            slug = OpenAiModelId("deepseek-v4-pro"), displayName = "ds", contextWindow = 4096L,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.High, "h")),
        )
        val deepSeekTarget = executionTarget("ds", OpenAiResponsesProtocol.DeepSeekResponses, listOf(dsModel))
        val deepSeekCodec = ResponsesSwitchCodec(emptyList()) { id -> deepSeekTarget.takeIf { it.providerId == id } }

        val through = HistoryPosition(2L, 0)
        for (cp in listOf(handoffCp, nativeCp, encryptedCp)) {
            val input = ResponsesSwitchInput(AgentId(1), RevertClock(0L), through, ModelWindow(IndexedAgentCommit(2L, cp), emptyList()))
            val codexPlan = openAiCodec.prepare(deepSeekSettings, openAiSettings, input)
            assertEquals(ResponsesSwitchDecision.ReplayWindow, codexPlan.decision)
            if (cp.containsPrivateContent()) assertEquals(through, codexPlan.effectivePrivateInvalidThrough)
            val dsPlan = deepSeekCodec.prepare(openAiSettings, deepSeekSettings, input)
            assertEquals(ResponsesSwitchDecision.ReplayWindow, dsPlan.decision)
            if (cp.containsPrivateContent()) assertEquals(through, dsPlan.effectivePrivateInvalidThrough)
        }

        val legacySettings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(FixedLegacyResponses("codex", OpenAiModelId("gpt-5")))),
        )
        assertFailsWith<SwitchTargetUnsupportedException> {
            openAiCodec.prepare(
                openAiSettings,
                legacySettings,
                ResponsesSwitchInput(AgentId(1), RevertClock(0L), through, ModelWindow(null, listOf(IndexedAgentCommit(2L, user)))),
            )
        }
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
        val replacedState = assertNotNull(window.select(existingState, pointer, null, HandoffCause.Rejected, null))
        assertEquals(pointer, replacedState.artifact)
        assertEquals(listOf<CompactionRetainedItem>(user, title), replacedState.retainedItems)
        assertTrue(replacedState.active.isEmpty())
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = emptyList()), replacedState.windowState)
        val activeGroup = CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)
        val withActiveGroup = evidence.copy(
            work = listOf(ReplaySlot(user, origin = HistoryPosition(3L, 0), inbound = true)),
            groups = listOf(activeGroup),
        )
        val prunedGroup = assertNotNull(window.select(withActiveGroup, pointer, null, HandoffCause.Rejected, null))
        assertEquals(pointer, prunedGroup.artifact)
        assertEquals(listOf<AgentCommit>(user), prunedGroup.active)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(activeGroup)), prunedGroup.windowState)

        val newFormatLeafWindow = evidence.copy(
            history = listOf(testUserMessage("history ".repeat(100)), title),
            artifact = null,
            work = listOf(ReplaySlot(user, origin = HistoryPosition(3L, 0), delivered = true, inbound = true)),
        )
        val selected = assertNotNull(window.select(newFormatLeafWindow, pointer, null, HandoffCause.Manual, null))
        assertEquals(pointer, selected.artifact)
        assertTrue(selected.active.isEmpty())
        assertEquals(CompactionWindowState(v = 1, anchor = 0, groups = emptyList()), selected.windowState)
        // Shrinking retreats lower-priority ToolIntentTitle and older history while preserving the fresh inbound anchor.
        assertEquals(listOf<CompactionRetainedItem>(user), selected.retainedItems)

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
        val switchInput = ResponsesSwitchInput(
            agentId = AgentId(9),
            revertClock = frontier.revertClock,
            handoffThrough = rows.last().position,
            window = modelWindow,
            prefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix },
            storage = storage,
        )
        val codec = ResponsesSwitchCodec(emptyList()) { id -> target.takeIf { it.providerId == id } }

        val legacyTarget = KodexAgentSettings(
            cwd = source.cwd,
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(FixedLegacyResponses("codex", model))),
        )
        assertFailsWith<SwitchTargetUnsupportedException> {
            codec.prepare(source, legacyTarget, switchInput)
        }

        // Cost exceeds soft threshold (50) yet stays within effectiveWindow (9_500): must replay without cutting.
        val plan = codec.prepare(source, source, switchInput)
        assertEquals(ResponsesSwitchDecision.ReplayWindow, plan.decision)
        assertNull(plan.checkpoint)

        // A text-only target cannot project the image group even with no retained history.
        val textOnlyModel = codexModel.copy(inputModalities = listOf("text"))
        val textOnlyTarget = executionTarget("codex", OpenAiResponsesProtocol.CodexApi, listOf(textOnlyModel))
        val imgStorage = InMemoryKodexAgentStorage(source, agentId = AgentId(10))
        val imgHead = imgStorage.appendTestCommits(testCompletedTool(testFunctionCall("img", "c1"), "abc"))
        val imgFrontier = imgStorage.currentMainTrackFrontier()
        val imgRows = imgStorage.modelWindowAt(imgHead, imgFrontier.revertClock)
        val imgInput = ResponsesSwitchInput(
            agentId = AgentId(10),
            revertClock = imgFrontier.revertClock,
            handoffThrough = imgRows.last().position,
            window = ModelWindow(null, imgRows),
            prefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix },
            storage = imgStorage,
        )
        val textOnlyCodec = ResponsesSwitchCodec(emptyList()) { id -> textOnlyTarget.takeIf { it.providerId == id } }
        val textPlan = textOnlyCodec.prepare(source, source, imgInput)
        assertEquals(
            testCompactionPoint(CompactionPoint.Handoff(imgHead, imgRows.last().partIndex)),
            textPlan.checkpoint,
        )
    }

    test("CompactionPoint JSON encoding round-trips Handoff, Summary, Native, retained items, and active work") {
        val progressNote = IndexEvent.NoSteer.ProgressNote("Saved state")
        val user = testUserMessage("active follow-up")
        val cases = listOf(
            testCompactionPoint(CompactionPoint.Handoff(27L, 0)),
            CompactionPoint(
                retainedItems = listOf(progressNote),
                artifact = CompactionPoint.Handoff(27L, 1),
                active = listOf(user),
                windowState = CompactionWindowState(
                    v = 1,
                    groups = listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)),
                ),
            ),
            testCompactionPoint(CompactionPoint.Summary("summary text"), retainedItems = listOf(progressNote)),
            testCompactionPoint(CompactionPoint.Native(encryptedContent = "opaque-cipher")),
        )
        for (point in cases) {
            val roundTripped = assertIs<CompactionPoint>(
                CommitType.CompactionPoint.decodePayloadJson(point.encodePayloadJson()),
            )
            assertEquals(point, roundTripped)
        }
    }
}
