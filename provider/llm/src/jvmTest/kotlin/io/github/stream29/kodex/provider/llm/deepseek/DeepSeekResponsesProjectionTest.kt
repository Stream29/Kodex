package io.github.stream29.kodex.provider.llm.deepseek

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.responses.*

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

private val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
private val flash = OpenAiModelId("deepseek-flash")
private val pro = OpenAiModelId("deepseek-v4-pro")
private val flashConfig = LlmConfig.DeepSeek("ds", flash, ReasoningEffort.High)
private val flashSettings = testResponsesSettings(runner = AgentRunnerSettings.Responses(Recorded.Current(flashConfig)))
private val deepSeekTarget = ProviderExecutionTarget(
    "ds", ProviderTarget("https://gateway.invalid", "fixture", protocol = deepSeek),
    ResponsesCompactionMode.LocalSummary(pro), baseModels = deepSeek.builtInCatalog,
    catalogIdentity = Any(),
)
private val reasoning = ResponseItem.Reasoning(
    id = ResponseItemId("r"), encryptedContent = "opaque-placeholder",
    summary = listOf(ReasoningItemReasoningSummary.SummaryText("summary")),
    content = listOf(ReasoningItemContent.Text("first"), ReasoningItemContent.ReasoningText("second")),
)

private fun assertMediaPair(call: ResponseItem, output: ResponseItem, id: String, path: String, image: String = "x") {
    val request = assertIs<ResponseItem.FunctionCall>(call)
    assertNull(request.id)
    assertEquals(id, request.callId)
    assertEquals("read_media", request.name)
    assertEquals(JsonPrimitive(path), OpenAiJsonCodec.parseToJsonElement(request.arguments).jsonObject["path"])
    val result = assertIs<ResponseItem.FunctionCallOutput>(output)
    assertEquals(id, result.callId)
    val body = assertIs<FunctionCallOutputBody.ContentItems>(result.output.body)
    val content = assertIs<FunctionCallOutputContentItem.InputImage>(body.items.single())
    assertEquals("data:image/png;base64,$image", content.imageUrl)
}

val deepSeekResponsesProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("normalization keeps source text but never replays a DeepSeek placeholder as OpenAI ciphertext") {
        val (stable, pending) = responseCommits(listOf(reasoning), deepSeek, emptyList(), endsTurn = false)
        assertTrue(pending.isEmpty())
        assertEquals(StableReasoning(reasoning.copy(encryptedContent = null)), stable.single())
        assertEquals(
            listOf(StableReasoning(reasoning.copy(encryptedContent = null)), Completed.Success),
            responseCommits(listOf(reasoning), deepSeek, emptyList()).first,
        )
        assertTrue(ModelHistoryProjection().project(stable).isEmpty())
        val projected = projectDeepSeekHistory(stable, pro)
        assertEquals(projectDeepSeekHistory(listOf(StableReasoning(reasoning)), flash), projected)
        assertEquals(ResponseItem.Reasoning(content = listOf(
            ReasoningItemContent.ReasoningText("first"), ReasoningItemContent.ReasoningText("second"),
        )), projected.single())
        val (native, _) = responseCommits(
            listOf(reasoning, reasoning.copy(encryptedContent = " ")), OpenAiResponsesProtocol.CodexApi, emptyList(), endsTurn = false,
        )
        assertEquals(listOf(reasoning), ModelHistoryProjection().project(native))
        assertNull(assertIs<StableReasoning>(native.last()).item.encryptedContent)
    }

    test("settlement order, side notices, images and failed custom calls survive replay") {
        val media = testCompletedTool(testFunctionCall("frame", "3"), "x".repeat(8192))
        val patch = StableInvalidToolCall("1", invocation = InvalidToolInvocation.Custom("apply_patch", input = "bad"), message = "invalid")
        val note = IndexEvent.NoSteer.SubagentCreated(AgentId(4), "private-name", "private-prompt")
        val commits = listOf(StableReasoning(reasoning), note, media, note, patch, testAssistantMessage("next"), media)
        val replay = projectDeepSeekHistory(commits, pro)
        assertEquals(10, replay.size)
        assertMediaPair(replay[1], replay[3], "3", "frame.png", "x".repeat(8192))
        val failed = assertIs<ResponseItem.CustomToolCall>(replay[2])
        assertEquals("1", failed.callId)
        assertEquals("apply_patch", failed.name)
        assertEquals("bad", failed.input)
        val result = assertIs<ResponseItem.CustomToolCallOutput>(replay[4])
        assertEquals("1", result.callId)
        assertEquals(false, result.output.success)
        for (event in replay.subList(5, 7)) {
            val notice = assertIs<ResponseItem.Message>(event)
            assertEquals(MessageRole.User, notice.role)
            val text = assertIs<ContentItem.InputText>(notice.content.single()).text
            assertTrue("4" in text)
            assertFalse("private-name" in text || "private-prompt" in text)
        }
        assertNull(assertIs<ResponseItem.Message>(replay[7]).phase)
        val pair = replay.takeLast(2)
        assertEquals(listOf(replay[1], replay[3]), pair)
        assertTrue(estimateHistoryItemsTokens(pair) < 500)
        assertTrue(estimateResponsesSuffixTokens(listOf(StableReasoning(reasoning)), deepSeek) > 0)
        assertFailsWith<ReplayProjectionFailure> { projectDeepSeekHistory(listOf(media, note, media), flash) }
    }

    test("active rounds cannot lose a known boundary; older rounds stay paired") {
        val media = testCompletedTool(testFunctionCall("image", "1"), "x")
        val window = ResponsesWindow(flashSettings, flashConfig, deepSeek, "", emptyList(), null, 0L)
        fun evidenceOf(slots: List<ReplaySlot>) = ResponsesEvidence(emptyList(), null, slots, emptyList(), null)
        val first = ReplaySlot(media, generation = 1L, group = ReplayToolGroup(setOf(media.callId), null, null))
        val second = first.copy(generation = 2L)
        val plain = StableReasoning(reasoning.copy(encryptedContent = null))
        fun checkBoundary(separator: AgentCommit) {
            val active = listOf(
                ReplaySlot(plain, generation = 1L), first,
                ReplaySlot(separator, generation = 2L), second,
            )
            // Generation 2 starts at slot 2 without plaintext reasoning or ET; project rejects that group at its start index.
            assertEquals(2, assertFailsWith<ReplayProjectionFailure> { window.project(evidenceOf(active)) }.position)
        }
        val emptyReasoning = plain.copy(item = plain.item.copy(content = null))
        checkBoundary(emptyReasoning)
        checkBoundary(AssistantMessage.Final(emptyList()))

        val validActive = listOf(
            ReplaySlot(plain, generation = 1L), first,
            ReplaySlot(plain, generation = 2L), second,
        )
        val paired = window.project(evidenceOf(validActive)).input
        assertEquals(6, paired.size)
        assertIs<ResponseItem.Reasoning>(paired[0])
        assertMediaPair(paired[1], paired[2], "1", "image.png")
        assertIs<ResponseItem.Reasoning>(paired[3])
        assertMediaPair(paired[4], paired[5], "1", "image.png")

        val user = testUserMessage("new")
        val older = listOf(first, ReplaySlot(emptyReasoning, generation = 2L), second, ReplaySlot(user, inbound = true))
        val input = window.project(evidenceOf(older)).input
        assertEquals(5, input.size)
        assertMediaPair(input[0], input[1], "1", "image.png")
        assertMediaPair(input[2], input[3], "1", "image.png")
        assertEquals(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("new"))), input.last())
        val event = StableSubagentCompletedEvent(AgentId(3))
        val split = projectDeepSeekHistory(listOf(media, event, media), flash)
        assertEquals(5, split.size)
        assertMediaPair(split[0], split[1], "1", "image.png")
        val notice = assertIs<ResponseItem.Message>(split[2])
        assertEquals(MessageRole.User, notice.role)
        assertTrue("3" in assertIs<ContentItem.InputText>(notice.content.single()).text)
        assertMediaPair(split[3], split[4], "1", "image.png")
    }

    test("switch validation checks the target and cuts hosted tools and unsupported developer records while degrading native checkpoints portably") {
        val settings = flashSettings.withResponses { copy(providerConfig = Recorded.Current(flashConfig.copy(model = pro))) }
        val codec = ResponsesSwitchCodec(emptyList()) { id -> deepSeekTarget.takeIf { it.providerId == id } }
        val through = HistoryPosition(2L, 0)
        suspend fun prepareWindow(window: ModelWindow) = codec.prepare(
            source = settings,
            target = settings,
            input = ResponsesSwitchInput(
                agentId = AgentId(600),
                revertClock = RevertClock(0L),
                handoffThrough = through,
                window = window,
            ),
        )

        assertFalse(DeepSeekResponses.nativeCompaction)
        val nativeCp = testCompactionPoint(CompactionPoint.Native(encryptedContent = "native"))
        val nativeWindow = ModelWindow(IndexedAgentCommit(2L, nativeCp), emptyList())
        val nativePlan = prepareWindow(nativeWindow)
        assertEquals(ResponsesSwitchDecision.ReplayWindow, nativePlan.decision)
        val nativeProjected = ResponsesWindow(settings, flashConfig.copy(model = pro), deepSeek, "", emptyList(), AgentId(600), 0L, checkpointPosition = through)
            .project(nativeWindow.responsesSlots())
        assertTrue(nativeProjected.input.none { it is ResponseItem.Compaction })

        val hostedPlan = prepareWindow(
            ModelWindow(null, listOf(IndexedAgentCommit(2L, StableServerToolSearch(testSearchCall(), testSearchOutput())))),
        )
        assertIs<ResponsesSwitchDecision.FreshWindow>(hostedPlan.decision)
        val developer = IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("history")))
        val devPlan = prepareWindow(ModelWindow(null, listOf(IndexedAgentCommit(2L, developer))))
        assertIs<ResponsesSwitchDecision.FreshWindow>(devPlan.decision)
        val projected = assertIs<ResponseItem.Message>(projectDeepSeekHistory(listOf(developer), flash).single())
        assertEquals(MessageRole.Developer, projected.role)
        assertEquals(developer.content, projected.content)
        val summaryPlan = prepareWindow(
            ModelWindow(IndexedAgentCommit(2L, testCompactionPoint(CompactionPoint.Summary("handoff"))), emptyList()),
        )
        assertEquals(ResponsesSwitchDecision.ReplayWindow, summaryPlan.decision)
    }

    test("DeepSeek ET marker requires fixed call_<digits>_ET_<id> position") {
        listOf("call_00_ET_a", "call_02_ET_b", "call_12_ET_9a_z", "call_0_ET_x").forEach { id ->
            assertTrue(id.isDeepSeekEmptyThinkingCallId(), "expected ET match for $id")
        }
        listOf(
            "call_00_abc_ET", "call_00_ET", "call_00_ET_", "call_00_ET_ ",
            "call_00_ab_ET_cd", "call_ET_00_abc", "ET_00_call_abc",
            "foo_00_ET_abc", "call_00_fooETbar_abc", "call_00_et_abc",
            "call_0a_ET_abc", "call_00_RESET_abc", "call_00_ET_a\n",
        ).forEach { id ->
            assertFalse(id.isDeepSeekEmptyThinkingCallId(), "expected ET rejection for $id")
        }
    }

    test("DeepSeek replay requires closed groups and checks plaintext or ET only for imports") {
        var reqSeq = 1
        fun receipt(provider: String = "ds", model: String? = flash.value) = StableResponsesObservation(TokenCountDiagnostics(
            requestedModel = model,
            responses = ResponsesRequestDiagnostics("r-${reqSeq++}", provider, "2026-12-25T00:00:00Z", 1L, "Success", emptyList()),
        ))
        fun mediaOf(id: String, image: String = "x"): Pair<PendingReadMedia, StableReadMedia> {
            val call = testFunctionCall(id, id)
            val tool = testCompletedTool(call, image)
            return PendingReadMedia(tool.callId, tool.itemId, tool.arguments) to tool
        }
        fun evidenceOf(slots: List<ReplaySlot>) =
            ResponsesEvidence(emptyList(), null, slots, emptyList(), null)
        suspend fun eval(
            storage: InMemoryKodexAgentStorage,
            settings: KodexAgentSettings = flashSettings,
            protocol: OpenAiResponsesProtocol = deepSeek,
            settled: List<AgentCommit.CompletedTool> = emptyList(),
            cause: HandoffCause = HandoffCause.Unreadable,
        ): Pair<Result<ResponsesRequestInput>, Result<CompactionPoint?>> {
            val head = storage.currentHead()
            val through = HistoryPosition(head.headIndex, Int.MAX_VALUE)
            val evidence = storage.responsesSlots(TimelineHead(head.revertClock, head.headIndex), settled)
            val config = ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value
            val window = ResponsesWindow(settings, config, protocol, "", emptyList(), storage.agentId, head.revertClock.value)
            val pointer = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
            return Pair(
                runCatching { window.project(evidence) },
                runCatching { window.select(evidence, pointer, limit = null, cause = cause, capacity = null) },
            )
        }
        fun callIds(input: ResponsesRequestInput): List<String> =
            input.input.filterIsInstance<ResponseItem.FunctionCall>().map { it.callId }

        run {
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(601))
            val (p0, t0) = mediaOf("call_00_ET_first")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p0)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t0)
            val (proj, sel) = eval(s, cause = HandoffCause.Soft)
            assertEquals(listOf("call_00_ET_first"), callIds(proj.getOrThrow()))
            assertNull(sel.getOrThrow())
        }
        run {
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(602))
            val (p1, t1) = mediaOf("call_00_plain")
            val (p2, t2) = mediaOf("call_02_ET_next")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(
                StableReasoning(reasoning.copy(encryptedContent = null)), receipt(model = pro.value), Snapshot.PendingTools(listOf(p1)),
            )
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t1)
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p2)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t2)
            val (proj, sel) = eval(s, cause = HandoffCause.Soft)
            assertEquals(listOf("call_00_plain", "call_02_ET_next"), callIds(proj.getOrThrow()))
            assertNull(sel.getOrThrow())
        }
        run {
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(603))
            val user = testUserMessage("u")
            val summary = StableReasoning(reasoning.copy(content = null, encryptedContent = null))
            val (p0, t0) = mediaOf("summary-only", "YQ==")
            val (p1, t1) = mediaOf("parallel-1", "Yg==")
            val (p2, t2) = mediaOf("parallel-2", "Yw==")
            s.appendTestCommits(user)
            s.appendTestCommits(summary, receipt(), Snapshot.PendingTools(listOf(p0)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t0)
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p1, p2)))
            s.appendTestCommits(Snapshot.PendingTools(listOf(p2)), t1)
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t2)
            val (proj, sel) = eval(s, cause = HandoffCause.Soft)
            val input = proj.getOrThrow().input
            assertEquals(7, input.size)
            assertMediaPair(input[1], input[2], "summary-only", "summary-only.png", "YQ==")
            assertMediaPair(input[3], input[5], "parallel-1", "parallel-1.png", "Yg==")
            assertMediaPair(input[4], input[6], "parallel-2", "parallel-2.png", "Yw==")
            assertNull(sel.getOrThrow())
            val retained = testCompactionPoint(active = listOf(user, summary, t0, t1, t2))
            s.appendTestCommits(retained)
            val head = s.currentHead()
            val evidence = s.responsesSlots(TimelineHead(head.revertClock, head.headIndex))
            assertTrue(evidence.history.isEmpty())
            assertNull(evidence.artifact)
            assertTrue(evidence.groups.isEmpty())
            assertEquals(listOf<AgentCommit>(user, summary, t0, t1, t2), evidence.work.map { it.item })
            assertTrue(evidence.work.all { it.origin == null && !it.delivered && !it.inbound && it.generation == null && it.group == null })
        }
        run {
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(604))
            val (p, t) = mediaOf("settled")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p)))
            val (projDs, selDs) = eval(s, settled = listOf(t), cause = HandoffCause.Soft)
            assertEquals(listOf("settled"), callIds(projDs.getOrThrow()))
            assertNull(selDs.getOrThrow())
            val (projGpt, _) = eval(
                s, settings = testResponsesSettings(), protocol = OpenAiResponsesProtocol.CodexApi,
                settled = listOf(t), cause = HandoffCause.Soft,
            )
            assertTrue(projGpt.isSuccess)
        }

        for (source in listOf(receipt(model = null), receipt(model = pro.value), receipt(provider = "other"))) {
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(610))
            val (p, t) = mediaOf("foo_00_ET_fake")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(source, Snapshot.PendingTools(listOf(p)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t)
            val (proj, sel) = eval(s)
            assertIs<ReplayProjectionFailure>(proj.exceptionOrNull())
            assertIs<CompactionPoint.Handoff>(assertNotNull(sel.getOrThrow()).artifact)
        }
        run {
            // Missing Snapshot.PendingTools evidence.
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(611))
            val (_, t) = mediaOf("call_00_ET_noev")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt())
            s.appendTestCommits(t)
            val (proj, sel) = eval(s)
            assertIs<ReplayProjectionFailure>(proj.exceptionOrNull())
            assertIs<CompactionPoint.Handoff>(assertNotNull(sel.getOrThrow()).artifact)
        }
        run {
            // Adjacent groups must not borrow ET marker.
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(612))
            val (p1, t1) = mediaOf("call_00_ET_adj")
            val (p2, t2) = mediaOf("call_01_plain_adj")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt(model = pro.value), Snapshot.PendingTools(listOf(p1)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t1)
            s.appendTestCommits(receipt(model = pro.value), Snapshot.PendingTools(listOf(p2)))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t2)
            val (proj, sel) = eval(s)
            assertIs<ReplayProjectionFailure>(proj.exceptionOrNull())
            assertIs<CompactionPoint.Handoff>(assertNotNull(sel.getOrThrow()).artifact)
        }
        run {
            // Mismatched arguments vs pending snapshot.
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(613))
            val (p, t) = mediaOf("call_00_ET_mismatch")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p.copy(arguments = ReadMediaToolArguments("other.png")))))
            s.appendTestCommits(Snapshot.PendingTools(emptyList()), t)
            val (proj, sel) = eval(s)
            assertIs<ReplayProjectionFailure>(proj.exceptionOrNull())
            assertIs<CompactionPoint.Handoff>(assertNotNull(sel.getOrThrow()).artifact)
        }
        run {
            // Missing sibling item from parallel ET group.
            val s = InMemoryKodexAgentStorage(flashSettings, AgentId(614))
            val (p1, t1) = mediaOf("call_00_ET_miss1")
            val (p2, _) = mediaOf("call_01_ET_miss2")
            s.appendTestCommits(testUserMessage("u"))
            s.appendTestCommits(receipt(), Snapshot.PendingTools(listOf(p1, p2)))
            s.appendTestCommits(Snapshot.PendingTools(listOf(p2)), t1)
            val (proj, sel) = eval(s)
            assertIs<ReplayProjectionFailure>(proj.exceptionOrNull())
            assertIs<CompactionPoint.Handoff>(assertNotNull(sel.getOrThrow()).artifact)
        }
        run {
            // Direct slot guards: cross-generation and duplicate call_id cannot pass under ET.
            val window = ResponsesWindow(flashSettings, flashConfig, deepSeek, "", emptyList(), AgentId(615), 0L)
            val pointer = CompactionPoint.Handoff(3L, Int.MAX_VALUE)
            val bare = testCompactionPoint(pointer)
            val (p1, t1) = mediaOf("call_00_ET_g1")
            val (p2, t2) = mediaOf("call_01_ET_g2")
            val group = ReplayToolGroup(setOf(p1.callId, p2.callId), "ds", flash.value)
            val user = ReplaySlot(testUserMessage("u"), origin = HistoryPosition(1L, 0), inbound = true)
            val crossGen = evidenceOf(listOf(
                user,
                ReplaySlot(t1, origin = HistoryPosition(2L, 0), generation = 2L, group = group),
                ReplaySlot(t2, origin = HistoryPosition(3L, 0), generation = null, group = group),
            ))
            assertIs<ReplayProjectionFailure>(runCatching { window.project(crossGen) }.exceptionOrNull())
            assertEquals(bare, window.select(crossGen, pointer, null, HandoffCause.Unreadable, null))

            val duplicate = evidenceOf(listOf(
                user,
                ReplaySlot(t1, origin = HistoryPosition(2L, 0), generation = 2L, group = group),
                ReplaySlot(t1, origin = HistoryPosition(3L, 0), generation = 2L, group = group),
            ))
            assertIs<ReplayProjectionFailure>(runCatching { window.project(duplicate) }.exceptionOrNull())
            assertEquals(bare, window.select(duplicate, pointer, null, HandoffCause.Unreadable, null))
        }
    }
}
