package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.responses.*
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

val switchLlmLocalWindowFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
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

    test("ResponsesWindow.select returns null when nothing shrinks, soft compaction has no limit, or active work is unreplayable") {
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
        assertNull(window.select(withUnknown, pointer, null, HandoffCause.Manual, null))
    }

    test("unprepared switchCommits fails closed and prepared replacement deduplicates stale Handoffs without dropping active work") {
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
        assertEquals(SwitchWindowKind.ReplayWindow, unpreparedNoResumePlan.kind)
        assertNull(unpreparedNoResumePlan.checkpoint)
        assertIs<SwitchProgressability.Blocked>(unpreparedNoResumePlan.progressability)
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
        assertEquals(listOf(settings), unpreparedNoResume.commits)

        val oversizedUser = testUserMessage("z".repeat(8096))
        val unpreparedResumePlan = baseCodec.switchPlan(
            source = settings,
            target = settings,
            window = listOf(oversizedUser),
            through = through,
            continuation = null,
            retainedItems = essential,
        )
        assertEquals(SwitchWindowKind.ReplayWindow, unpreparedResumePlan.kind)
        assertNull(unpreparedResumePlan.checkpoint)
        assertIs<SwitchProgressability.Blocked>(unpreparedResumePlan.progressability)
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
        assertEquals(listOf(settings, Resume()), unpreparedResume.commits)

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
        assertIs<SwitchProgressability.Progressable>(deliveredPlan.progressability)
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
        assertEquals(SwitchWindowKind.ReplayWindow, undeliveredPlan.kind)
        assertNull(undeliveredPlan.checkpoint)
        assertIs<SwitchProgressability.Blocked>(undeliveredPlan.progressability)
        val undeliveredCommits = undeliveredPrepared.switchCommits(
            source = settings,
            target = settings,
            window = undeliveredRows.map { it.commit },
            through = undeliveredThrough,
            continuation = null,
            resume = true,
        )
        assertFalse(undeliveredCommits.continuationReused)
        assertEquals(listOf(settings, Resume()), undeliveredCommits.commits)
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
        val evidence = ResponsesEvidence(
            history = listOf(user, title),
            artifact = CompactionPoint.Native(encryptedContent = "opaque-artifact"),
            work = listOf(
                ReplaySlot(secret, origin = HistoryPosition(2L, 0)),
                ReplaySlot(newerSecret, origin = HistoryPosition(3L, 0)),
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
            allowSuffixOpaque = true,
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
        assertNull(window.select(blockedAmbiguous, pointer, null, HandoffCause.Rejected, null))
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

    test("ResponsesSwitchCodec prepare rejects Legacy target, skips soft-threshold re-cuts, and returns Blocked without empty Handoff") {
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

        // Pure-text target with active image work: switch stays legal, writes no empty Handoff, and reports Blocked.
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
        val blockedPlan = assertNotNull(textOnlyCodec.prepare(source, source, imgFrozen).preparedPlanOrNull())
        assertEquals(SwitchWindowKind.ReplayWindow, blockedPlan.kind)
        assertNull(blockedPlan.checkpoint)
        assertIs<SwitchProgressability.Blocked>(blockedPlan.progressability)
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
