package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.provider.llm.CompactionSplit
import io.github.stream29.kodex.provider.llm.appendTestCommits
import io.github.stream29.kodex.provider.llm.testAssistantMessage
import io.github.stream29.kodex.provider.llm.testCompactionPoint
import io.github.stream29.kodex.provider.llm.testCompletedTool
import io.github.stream29.kodex.provider.llm.testFunctionCall
import io.github.stream29.kodex.provider.llm.testResponsesSettings
import io.github.stream29.kodex.provider.llm.testUserMessage
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.*

private fun successReceipt(
    id: String,
    provider: String = "p",
    model: String? = "m",
    outcome: String = "Success",
    startedAt: String = "2026-12-27T00:00:00Z",
    reason: String? = null,
) = StableResponsesObservation(
    TokenCountDiagnostics(
        requestedModel = model,
        responses = ResponsesRequestDiagnostics(id, provider, startedAt, 1L, outcome, emptyList(), reason),
    ),
)

private fun mediaPair(id: String): Pair<PendingReadMedia, StableReadMedia> {
    val call = testFunctionCall(id, id)
    val tool = testCompletedTool(call, "x")
    return PendingReadMedia(tool.callId, tool.itemId, tool.arguments) to tool
}

val responsesWindowEvidenceTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("closure covers only earlier groups; usage, invalidation, retries, and alert finals alone prove nothing") {
        val user = testUserMessage("old")
        val active = testUserMessage("same group")
        val checkpoint = IndexedAgentCommit(1L, testCompactionPoint(active = listOf(user)))
        fun slots(receipt: AgentCommit) = ModelWindow(checkpoint, listOf(
            IndexedAgentCommit(2L, StableAcpToolCall("external", "inspect")),
            IndexedAgentCommit(3L, active),
            IndexedAgentCommit(3L, receipt, partIndex = 1),
        )).responsesSlots(listOf(testCompletedTool(testFunctionCall("new", "new"), "a"))).work
        val alertFinal = AssistantMessage.Final(
            listOf(io.github.stream29.kodex.openai.ContentItem.OutputText("alert")),
            alertKind = "quota",
        )
        for (receipt in listOf<AgentCommit>(
            Continuation.Invalid("switch_llm"),
            StableRetry(1, "retry"),
            LlmRequestMeta.Usage(10),
            alertFinal,
        )) {
            assertTrue(slots(receipt).none { it.delivered })
        }
        for (receipt in listOf(
            LlmRequestMeta.Response(10L, 1L, 1L, timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn),
            testAssistantMessage("final"), Completed.Success,
        )) {
            val work = slots(receipt)
            assertEquals(listOf(true, true, false), work.take(3).map { it.delivered })
            assertFalse(work.last().delivered)
        }
    }

    test("only a unique later successful response authorizes the exact reasoning slot and new outer point") {
        val settings = testResponsesSettings()
        val config = ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value
        val protocol = OpenAiResponsesProtocol.CodexApi
        val id = AgentId(912)
        val source = CompactionPrivateBinding(protocol.name, config.providerId, config.model.value, settings.cwd, "g", id, 0L)
        val diagnostics = successReceipt("r", config.providerId, config.model.value).diagnostics.copy(model = "returned-snapshot")
        val receipt = LlmRequestMeta.Response(10L, 2L, 1L, diagnostics = diagnostics, privateBinding = source)
        val secret = StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret"))
        fun evidence(vararg group: AgentCommit): ResponsesEvidence = ModelWindow(null, group.mapIndexed { index, item ->
            IndexedAgentCommit(2L, item, partIndex = index)
        }).responsesSlots()
        fun replay(generation: String? = "g", through: HistoryPosition? = null) = ResponsesWindow(
            settings, config, protocol, "", emptyList(), id, 0L, privateInvalidThrough = through,
            privateBindingGeneration = generation,
        )
        val authorized = evidence(secret, receipt)
        assertTrue(replay().project(authorized).input.containsPrivateInput())
        assertFalse(replay("new").project(authorized).input.containsPrivateInput())
        assertFalse(replay(null).project(authorized).input.containsPrivateInput())
        assertFalse(replay(through = HistoryPosition(2L, 0)).project(authorized).input.containsPrivateInput())
        for (bad in listOf(
            evidence(secret), evidence(receipt, secret), evidence(secret, receipt, receipt),
            evidence(secret, receipt.copy(privateBinding = source.copy(agentId = null))),
            evidence(secret, receipt.copy(privateBinding = source.copy(revertClock = null))),
            evidence(secret, receipt.copy(diagnostics = diagnostics.copy(requestedModel = "other"))),
            evidence(secret, receipt.copy(diagnostics = diagnostics.copy(responses = diagnostics.responses?.copy(outcome = "Rejected")))),
            evidence(secret, StableResponsesObservation(diagnostics)),
        )) assertFalse(replay().project(bad).input.containsPrivateInput())

        val inbound = testUserMessage("input")
        val window = ModelWindow(
            IndexedAgentCommit(1L, testCompactionPoint(CompactionPoint.Summary("old ".repeat(1000)))),
            listOf(
                IndexedAgentCommit(2L, secret), IndexedAgentCommit(2L, receipt, partIndex = 1),
                IndexedAgentCommit(3L, inbound),
            ),
        ).responsesSlots()
        val active = window.copy(groups = listOf(CompactionGroup(0, 2, CompactionRole.Generation, CompactionDelivery.Pending)))
        val point = assertNotNull(replay(through = HistoryPosition(1L, 0)).select(
            active, CompactionPoint.Handoff(3L, 0), null, HandoffCause.Manual, null,
        ))
        assertEquals(source, point.windowState.privateBinding)
        val written = ModelWindow(IndexedAgentCommit(4L, point), emptyList()).responsesSlots()
        val actual = ResponsesWindow(
            settings, config, protocol, "", emptyList(), id, 0L, HistoryPosition(4L, 0),
            HistoryPosition(1L, 0), "g",
        )
        assertTrue(actual.project(written).input.containsPrivateInput())
    }

    test("single-window closure ignores arbitrary history before the checkpoint") {
        val u0 = testUserMessage("old-u")
        val u1 = testUserMessage("active-u")
        val d1 = testUserMessage("suffix-u")
        val note = IndexEvent.NoSteer.ProgressNote("step-1")
        val title = ToolIntentTitle("read_media")
        val state = CompactionWindowState(
            v = 1,
            anchor = 1,
            groups = listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)),
        )
        val checkpoint = CompactionPoint(
            retainedItems = listOf(title, u0),
            artifact = CompactionPoint.Handoff(100L, 0),
            active = listOf(u1),
            windowState = state,
        )

        suspend fun build(prefixPoints: Int): ResponsesEvidence {
            val s = InMemoryKodexAgentStorage(testResponsesSettings(), AgentId(701))
            repeat(prefixPoints) { i ->
                s.appendTestCommits(testUserMessage("noise-$i"))
                s.appendTestCommits(testCompactionPoint(CompactionPoint.Summary("old-$i")))
            }
            s.appendTestCommits(checkpoint)
            s.appendTestCommits(d1, note)
            val head = s.currentHead()
            return s.responsesSlots(TimelineHead(head.revertClock, head.headIndex))
        }

        val empty = build(0)
        val deep = build(225)
        assertEquals(empty.history, deep.history)
        assertEquals(empty.artifact, deep.artifact)
        assertEquals(empty.work.map { it.copy(origin = null) }, deep.work.map { it.copy(origin = null) })
        assertEquals(empty.groups, deep.groups)
        assertEquals(empty.windowState, deep.windowState)
        assertEquals(listOf<CompactionRetainedItem>(title, u0), empty.history)
        assertEquals(CompactionPoint.Handoff(100L, 0), empty.artifact)
        assertEquals(listOf<AgentCommit>(u1, d1, note), empty.work.map { it.item })
        assertNull(empty.work[0].origin)
        assertNotNull(empty.work[1].origin)
        assertNotNull(empty.work[2].origin)
        assertTrue(empty.work.none { it.item is CompactionPoint })
    }

    test("same-group checkpoint excludes parts before it and keeps parts after it") {
        val uActive = testUserMessage("active")
        val uAfter = testUserMessage("after")
        val checkpoint = CompactionPoint(
            retainedItems = emptyList(),
            artifact = CompactionPoint.Handoff(1L, 0),
            active = listOf(uActive),
            windowState = CompactionWindowState(
                v = 1,
                groups = listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)),
            ),
        )
        val s = InMemoryKodexAgentStorage(testResponsesSettings(), AgentId(702))
        val cGroup = s.appendTestCommits(
            successReceipt("before"),
            checkpoint,
            uAfter,
            successReceipt("same-group-after"),
        )
        val initial = s.responsesSlots(TimelineHead(RevertClock(0), cGroup))
        assertEquals(listOf<AgentCommit>(uActive, uAfter), initial.work.map { it.item })
        assertEquals(listOf<HistoryPosition?>(null, HistoryPosition(cGroup, 2)), initial.work.map { it.origin })
        assertEquals(listOf(false, false), initial.work.map { it.delivered })
        // A Success receipt strictly after checkpoint still marks its commit group as generated,
        // so a same-group StableUserMessage cannot be guessed as inbound or steal anchor K.
        assertEquals(listOf(true, false), initial.work.map { it.inbound })
        assertEquals(listOf<Long?>(null, cGroup), initial.work.map { it.generation })
        assertEquals(
            listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)),
            initial.groups,
        )

        s.appendTestCommits(successReceipt("later"))
        val head = s.currentHead()
        val covered = s.responsesSlots(TimelineHead(head.revertClock, head.headIndex))
        assertEquals(listOf(true, true), covered.work.map { it.delivered })
        assertEquals(listOf(true, false), covered.work.map { it.inbound })
        assertEquals(
            listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Covered)),
            covered.groups,
        )
        val split = covered.split()
        assertEquals(listOf<AgentCommit>(uActive, uAfter), split.closed)
        assertTrue(split.active.isEmpty())
        val prefix = covered.prefix(split)
        assertEquals(listOf<CompactionRetainedItem>(uActive, uAfter), prefix.retainedItems)
        assertEquals(0, prefix.anchor)

        // When only the part before checkpoint has a receipt, it is excluded from generated/modelGroups
        // and the same-group inbound user message after checkpoint keeps inbound=true and becomes anchor K.
        val sInbound = InMemoryKodexAgentStorage(testResponsesSettings(), AgentId(703))
        val cInbound = sInbound.appendTestCommits(
            successReceipt("before"),
            checkpoint,
            uAfter,
        )
        val inboundInitial = sInbound.responsesSlots(TimelineHead(RevertClock(0), cInbound))
        assertEquals(listOf<AgentCommit>(uActive, uAfter), inboundInitial.work.map { it.item })
        assertEquals(listOf<HistoryPosition?>(null, HistoryPosition(cInbound, 2)), inboundInitial.work.map { it.origin })
        assertEquals(listOf(false, false), inboundInitial.work.map { it.delivered })
        assertEquals(listOf(true, true), inboundInitial.work.map { it.inbound })
        assertEquals(listOf<Long?>(null, null), inboundInitial.work.map { it.generation })
        assertEquals(
            listOf(
                CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending),
                CompactionGroup(1, 2, CompactionRole.Inbound, CompactionDelivery.Pending),
            ),
            inboundInitial.groups,
        )

        sInbound.appendTestCommits(successReceipt("later"))
        val inboundHead = sInbound.currentHead()
        val inboundCovered = sInbound.responsesSlots(TimelineHead(inboundHead.revertClock, inboundHead.headIndex))
        assertEquals(listOf(true, true), inboundCovered.work.map { it.delivered })
        assertEquals(
            listOf(CompactionDelivery.Covered, CompactionDelivery.Covered),
            inboundCovered.groups.map { it.status },
        )
        val inboundSplit = inboundCovered.split()
        assertEquals(listOf<AgentCommit>(uActive, uAfter), inboundSplit.closed)
        assertTrue(inboundSplit.active.isEmpty())
        val inboundPrefix = inboundCovered.prefix(inboundSplit)
        assertEquals(listOf<CompactionRetainedItem>(uActive, uAfter), inboundPrefix.retainedItems)
        assertEquals(1, inboundPrefix.anchor)

        // A same-group Success receipt + PendingTools strictly after checkpoint remains visible to settlementOwners.
        val (p1, t1) = mediaPair("same-group-p1")
        val toolWindow = ModelWindow(
            IndexedAgentCommit(3L, checkpoint, partIndex = 1),
            listOf(
                IndexedAgentCommit(3L, successReceipt("same-group-after", provider = "ds", model = "ds-m"), partIndex = 2),
                IndexedAgentCommit(3L, Snapshot.PendingTools(listOf(p1)), partIndex = 3),
                IndexedAgentCommit(4L, Snapshot.PendingTools(emptyList()), partIndex = 0),
                IndexedAgentCommit(4L, t1, partIndex = 1),
            ),
        )
        val toolEvidence = toolWindow.responsesSlots()
        val expectedToolGroup = ReplayToolGroup(setOf("same-group-p1"), "ds", "ds-m")
        assertEquals(listOf<AgentCommit>(uActive, t1), toolEvidence.work.map { it.item })
        assertEquals(listOf<HistoryPosition?>(null, HistoryPosition(4L, 1)), toolEvidence.work.map { it.origin })
        assertEquals(listOf<Long?>(null, 3L), toolEvidence.work.map { it.generation })
        assertEquals(listOf(null, expectedToolGroup), toolEvidence.work.map { it.group })
        assertEquals(
            listOf(
                CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending),
                CompactionGroup(
                    1,
                    2,
                    CompactionRole.Generation,
                    CompactionDelivery.Pending,
                    callIds = listOf("same-group-p1"),
                    providerId = "ds",
                    requestedModel = "ds-m",
                ),
            ),
            toolEvidence.groups,
        )
    }

    test("equal user messages keep inbound role distinct from model-generated User output") {
        val same = testUserMessage("same")
        val suffix = listOf(
            IndexedAgentCommit(2L, same, partIndex = 0),
            IndexedAgentCommit(3L, same, partIndex = 0),
            IndexedAgentCommit(3L, successReceipt("r1"), partIndex = 1),
            IndexedAgentCommit(4L, successReceipt("r2"), partIndex = 0),
        )
        val evidence = ModelWindow(null, suffix).responsesSlots()
        assertEquals(listOf(true, false), evidence.work.map { it.inbound })
        assertEquals(listOf(true, true), evidence.work.map { it.delivered })
        assertEquals(listOf(HistoryPosition(2L, 0), HistoryPosition(3L, 0)), evidence.work.map { it.origin })
        val split = evidence.split()
        val prefix = evidence.prefix(split)
        assertEquals(listOf<CompactionRetainedItem>(same, same), prefix.retainedItems)
        assertEquals(0, prefix.anchor)

        // Without windowState annotation, a checkpoint-internal User is never guessed as inbound.
        val legacyCheckpoint = IndexedAgentCommit(
            1L,
            testCompactionPoint(CompactionPoint.Handoff(1L, 0), active = listOf(same)),
        )
        val legacyEvidence = ModelWindow(legacyCheckpoint, emptyList()).responsesSlots()
        assertEquals(listOf(false), legacyEvidence.work.map { it.inbound })
        assertEquals(listOf(false), legacyEvidence.work.map { it.delivered })
        assertEquals(listOf<HistoryPosition?>(null), legacyEvidence.work.map { it.origin })
    }

    test("checkpoint generation bindings stay distinct, Pending promotes on receipt, Unknown never does") {
        val r = StableReasoning(ResponseItem.Reasoning(id = ResponseItemId("r")))
        val (_, t1) = mediaPair("c1")
        val (_, t2) = mediaPair("c2")
        val unknown = UnknownWork(buildJsonObject {})
        val checkpoint = CompactionPoint(
            retainedItems = emptyList(),
            artifact = CompactionPoint.Handoff(1L, 0),
            active = listOf(r, t1, t2, unknown),
            windowState = CompactionWindowState(
                v = 1,
                groups = listOf(
                    CompactionGroup(0, 2, CompactionRole.Generation, CompactionDelivery.Covered,
                        callIds = listOf("c1"), providerId = "ds", requestedModel = "deepseek-flash"),
                    CompactionGroup(2, 3, CompactionRole.Generation, CompactionDelivery.Pending,
                        callIds = listOf("c2"), providerId = "other", requestedModel = "other-m"),
                    CompactionGroup(3, 4, CompactionRole.Result, CompactionDelivery.Unknown),
                ),
            ),
        )
        val suffix = listOf(IndexedAgentCommit(5L, successReceipt("after"), partIndex = 0))
        val evidence = ModelWindow(IndexedAgentCommit(2L, checkpoint), suffix).responsesSlots()
        assertNotEquals(evidence.work[1].generation, evidence.work[2].generation)
        assertEquals(evidence.work[0].generation, evidence.work[1].generation)
        assertTrue(evidence.work[0].generation!! < 0L)
        assertEquals(ReplayToolGroup(setOf("c1"), "ds", "deepseek-flash"), evidence.work[1].group)
        assertEquals(ReplayToolGroup(setOf("c2"), "other", "other-m"), evidence.work[2].group)
        assertEquals(listOf(true, true, true, false), evidence.work.map { it.delivered })
        assertEquals(
            listOf(CompactionDelivery.Covered, CompactionDelivery.Covered, CompactionDelivery.Unknown),
            evidence.groups.map { it.status },
        )
        val split = evidence.split()
        assertEquals(listOf<AgentCommit>(r, t1, t2), split.closed)
        assertEquals(listOf<AgentCommit>(unknown), split.active)
        assertEquals(
            listOf(CompactionGroup(0, 1, CompactionRole.Result, CompactionDelivery.Unknown)),
            split.groups,
        )
    }

    test("flat checkpoint rejects nested CompactionPoint and keeps UnknownWork protected without inferring delivery") {
        val inner = testCompactionPoint(CompactionPoint.Handoff(1L, 0))
        val u = testUserMessage("u")
        assertFailsWith<IllegalArgumentException> {
            CompactionPoint(emptyList(), CompactionPoint.Handoff(2L, 0), listOf(inner), CompactionWindowState(v = 1))
        }
        val unknown = UnknownWork(buildJsonObject {})
        val cp = testCompactionPoint(CompactionPoint.Handoff(2L, 0), active = listOf(u, unknown))
        val evidence = ModelWindow(
            IndexedAgentCommit(3L, cp),
            listOf(IndexedAgentCommit(4L, successReceipt("r1"))),
        ).responsesSlots()
        assertEquals(listOf(true, false), evidence.work.map { it.delivered })
        val split = evidence.split()
        assertEquals(listOf<AgentCommit>(u), split.closed)
        assertEquals(listOf<AgentCommit>(unknown), split.active)
    }

    test("Gemini delivery requires a clean model-step group closed by a later success receipt or Completed.Success") {
        val u1 = testUserMessage("u1")
        val step = StableGeminiModelSteps(scope = "gemini", steps = emptyList(), callIds = emptyList(), readableMessageCount = 0)
        val dispatchOnly = listOf(
            IndexedAgentCommit(2L, u1, partIndex = 0),
            IndexedAgentCommit(3L, successReceipt("g1", outcome = "Gemini:DispatchPending"), partIndex = 0),
            IndexedAgentCommit(4L, step, partIndex = 0),
        )
        assertEquals(listOf(false), ModelWindow(null, dispatchOnly).responsesSlots().work.map { it.delivered })

        val receiptBeforeSteps = listOf(
            IndexedAgentCommit(2L, u1, partIndex = 0),
            IndexedAgentCommit(4L, successReceipt("g1", outcome = "Gemini:Success"), partIndex = 0),
            IndexedAgentCommit(4L, step, partIndex = 1),
        )
        assertEquals(listOf(false), ModelWindow(null, receiptBeforeSteps).responsesSlots().work.map { it.delivered })

        val failedGroup = listOf(
            IndexedAgentCommit(2L, u1, partIndex = 0),
            IndexedAgentCommit(4L, step, partIndex = 0),
            IndexedAgentCommit(4L, successReceipt("g1", outcome = "Gemini:Success"), partIndex = 1),
            IndexedAgentCommit(4L, Completed.Failure("boom"), partIndex = 2),
        )
        assertEquals(listOf(false), ModelWindow(null, failedGroup).responsesSlots().work.map { it.delivered })

        val closedByReceipt = listOf(
            IndexedAgentCommit(2L, u1, partIndex = 0),
            IndexedAgentCommit(4L, step, partIndex = 0),
            IndexedAgentCommit(4L, successReceipt("g2", outcome = "Gemini:Success"), partIndex = 1),
        )
        assertEquals(listOf(true), ModelWindow(null, closedByReceipt).responsesSlots().work.map { it.delivered })

        val closedByCompleted = listOf(
            IndexedAgentCommit(2L, u1, partIndex = 0),
            IndexedAgentCommit(4L, step, partIndex = 0),
            IndexedAgentCommit(4L, Completed.Success, partIndex = 1),
        )
        assertEquals(listOf(true), ModelWindow(null, closedByCompleted).responsesSlots().work.map { it.delivered })
    }

    test("suffix settlement covers D and delta while keeping interrupted generation atomic without mislabeling steers") {
        val (p1, t1) = mediaPair("p1")
        val (p2, t2) = mediaPair("p2")
        val steer = testUserMessage("mid-steer")
        val r = StableReasoning(ResponseItem.Reasoning(id = ResponseItemId("r")))
        val suffix = listOf(
            IndexedAgentCommit(2L, r, partIndex = 0),
            IndexedAgentCommit(2L, successReceipt("gen", "ds", "deepseek-flash"), partIndex = 1),
            IndexedAgentCommit(2L, Snapshot.PendingTools(listOf(p1, p2)), partIndex = 2),
            IndexedAgentCommit(3L, Snapshot.PendingTools(listOf(p2)), partIndex = 0),
            IndexedAgentCommit(3L, t1, partIndex = 1),
            IndexedAgentCommit(4L, steer, partIndex = 0),
        )
        val evidence = ModelWindow(null, suffix).responsesSlots(settled = listOf(t2))
        val expectedGroup = ReplayToolGroup(setOf("p1", "p2"), "ds", "deepseek-flash")
        assertEquals(listOf<AgentCommit>(r, t1, steer, t2), evidence.work.map { it.item })
        assertEquals(listOf(2L, 2L, null, 2L), evidence.work.map { it.generation })
        assertEquals(listOf(null, expectedGroup, null, expectedGroup), evidence.work.map { it.group })
        assertEquals(listOf(HistoryPosition(2L, 0), HistoryPosition(3L, 1), HistoryPosition(4L, 0), null), evidence.work.map { it.origin })
        assertEquals(listOf(CompactionGroup(2, 3, CompactionRole.Inbound, CompactionDelivery.Pending)), evidence.groups)
        val split = evidence.split()
        assertTrue(split.closed.isEmpty())
        assertEquals(listOf<AgentCommit>(r, t1, steer, t2), split.active)
    }

    test("active inbound suppresses old anchor and verified spawn terminal promotes its display title") {
        val oldUser = testUserMessage("old")
        val activeUser = testUserMessage("new")
        val spawnArgs = SpawnTerminalArguments(cmd = "echo build", name = "Build runner", timeout = 30L)
        val spawnPending = PendingSpawnTerminal("spawn-1", null, spawnArgs)
        val spawnDone = StableSpawnTerminal("spawn-1", null, spawnArgs, StableSpawnTerminalResult.Failure("boom"))
        val checkpoint = CompactionPoint(
            retainedItems = listOf(oldUser),
            artifact = CompactionPoint.Handoff(1L, 0),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1, anchor = 0),
        )
        val suffix = listOf(
            IndexedAgentCommit(2L, successReceipt("g1", "ds", "deepseek-flash"), partIndex = 0),
            IndexedAgentCommit(2L, Snapshot.PendingTools(listOf(spawnPending)), partIndex = 1),
            IndexedAgentCommit(3L, Snapshot.PendingTools(emptyList()), partIndex = 0),
            IndexedAgentCommit(3L, spawnDone, partIndex = 1),
            IndexedAgentCommit(4L, successReceipt("g2"), partIndex = 0),
            IndexedAgentCommit(5L, activeUser, partIndex = 0),
        )
        val evidence = ModelWindow(IndexedAgentCommit(1L, checkpoint), suffix).responsesSlots()
        val split = evidence.split()
        assertEquals(listOf<AgentCommit>(spawnDone), split.closed)
        assertEquals(listOf<AgentCommit>(activeUser), split.active)
        val prefix = evidence.prefix(split)
        assertEquals(listOf<CompactionRetainedItem>(oldUser, ToolIntentTitle("Build runner")), prefix.retainedItems)
        assertNull(prefix.anchor)
        assertEquals(listOf(CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)), split.groups)
    }

    test("empty window and assistant-only suffix keep evidence strictly local") {
        val empty = ModelWindow(null, emptyList()).responsesSlots()
        assertTrue(empty.history.isEmpty() && empty.artifact == null && empty.work.isEmpty() && empty.groups.isEmpty())
        val split = empty.split()
        assertTrue(split.closed.isEmpty() && split.active.isEmpty() && split.groups.isEmpty())
        assertEquals(emptyList(), empty.prefix(split).retainedItems)

        val assistant = testAssistantMessage("done")
        val noReceipt = ModelWindow(null, listOf(IndexedAgentCommit(1L, assistant))).responsesSlots()
        assertEquals(listOf(false), noReceipt.work.map { it.inbound })
        assertEquals(listOf(false), noReceipt.work.map { it.delivered })
        assertEquals(listOf<AgentCommit>(assistant), noReceipt.split().closed)
        assertFailsWith<IllegalArgumentException> {
            noReceipt.prefix(CompactionSplit(emptyList(), emptyList(), emptyList()))
        }
        assertFailsWith<IllegalArgumentException> {
            ModelWindow(null, listOf(IndexedAgentCommit(1L, testCompactionPoint(CompactionPoint.Summary("bad"))))).responsesSlots()
        }
        assertFailsWith<IllegalArgumentException> {
            ModelWindow(IndexedAgentCommit(1L, assistant), emptyList()).responsesSlots()
        }
    }
}
