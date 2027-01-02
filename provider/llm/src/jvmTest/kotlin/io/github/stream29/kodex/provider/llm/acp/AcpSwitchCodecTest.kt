package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.LocalCompactionCause
import io.github.stream29.kodex.provider.llm.LocalCompactionPlan
import io.github.stream29.kodex.provider.llm.SwitchWindowPlan
import io.github.stream29.kodex.provider.llm.TestTurnOwner
import io.github.stream29.kodex.provider.llm.WindowBranch
import io.github.stream29.kodex.provider.llm.appendAcp2878History
import io.github.stream29.kodex.provider.llm.appendTestCommits
import io.github.stream29.kodex.provider.llm.buildDeterministicPlaintextSummary
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.commitRetainedView
import io.github.stream29.kodex.provider.llm.containsPrivateContent
import io.github.stream29.kodex.provider.llm.createWindowPlanner
import io.github.stream29.kodex.provider.llm.estimateAcpDirectBytes
import io.github.stream29.kodex.provider.llm.estimateAcpPointBytes
import io.github.stream29.kodex.provider.llm.responses.responsesSlots
import io.github.stream29.kodex.provider.llm.selectCompactionPrefix
import io.github.stream29.kodex.provider.llm.selectPortableHandoff
import io.github.stream29.kodex.provider.llm.testCompactionPoint
import io.github.stream29.kodex.provider.llm.withoutStructuredProgress
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpSwitchCodecTest {
    @Test
    fun retainedPrefixStripsSubagentPromptsAndUsesFourTierPriority() {
        val key = IndexEvent.NoSteer.SubagentCreated(AgentId(3101), "worker-X")
        val first = key.copy(prompt = "private-first")
        val second = key.copy(prompt = "private-second")
        assertEquals(key, first.checkpointItem())
        assertEquals(key, second.toCompactionRetainedItemOrNull())
        assertEquals("private-first", first.prompt)

        val a = IndexEvent.NoSteer.SubagentCreated(AgentId(7101), "worker", "task-A")
        val b = IndexEvent.NoSteer.SubagentCreated(AgentId(7102), "worker", "task-B")
        fun cost(item: CompactionRetainedItem) = estimateHistoryItemsTokens(item.toCompactionRetainedResponseHistoryItems())
        val notes = List(4) { IndexEvent.NoSteer.ProgressNote(it.toString().repeat(53_000)) }
        val inboundBudget = 64_000L - notes.sumOf(::cost) - cost(a)
        // One text message costs 8 + ceil(3 * bytes / 10). Leave room for all notes plus one creation.
        val inbound = user("u".repeat(((inboundBudget - 8) * 10 / 3).toInt()))
        assertEquals(inboundBudget, cost(inbound))

        // Under R6 four-tier priority, ProgressNote outranks SubagentCreated, and newest wins within a tier.
        val initial = selectCompactionPrefix(emptyList(), null, listOf(inbound, a) + notes, latestInbound = 0)
        assertEquals(listOf(inbound, a.copy(prompt = "")) + notes, initial.retainedItems)
        val withNewer = selectCompactionPrefix(emptyList(), null, listOf(inbound, a) + notes + listOf(b), latestInbound = 0)
        assertEquals(listOf(inbound) + notes + listOf(b.copy(prompt = "")), withNewer.retainedItems)
        assertTrue(withNewer.retainedItems.none { it is IndexEvent.NoSteer.SubagentCreated && it.prompt.isNotEmpty() })
    }

    @Test
    fun commitRetainedViewRejectsDriftOutsideTheCurrentForwardReplayBoundary() = runTest {
        for (case in listOf("conflict", "epoch", "expected", "equal", "backward", "missing")) {
            val storage = InMemoryKodexAgentStorage(acpSettings())
            val (_, turn) = storage.beginTurn()
            val through = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                turn.mainTrackIndex,
                listOf(IndexEvent.NoSteer.ProgressNote("seed")),
            )
            val initial = testCompactionPoint(CompactionPoint.Summary("summary"))
            val failure = MainTrackFrontierMismatchException(
                turn.turnClock, turn.mainTrackIndex,
                if (case == "epoch") turn.copy(revertClock = RevertClock(turn.revertClock.value + 1)) else turn,
                expectedReplayThrough = if (case == "expected") through - 1 else through,
                actualHeadIndex = when (case) {
                    "equal" -> through
                    "backward" -> through - 1
                    "missing" -> null
                    else -> through + 1
                },
                progressDrift = case != "conflict",
            )
            assertFailsWith<MainTrackFrontierMismatchException>(case) {
                storage.commitRetainedView(listOf(initial), through, turn.revertClock,
                    rebuild = { error("Unexpected rebuild: $case") },
                ) { _, _ -> throw failure }
            }
            assertEquals(through, storage.currentHead().headIndex)
        }
    }

    private fun frame(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun planToolFramesProjectAsOrdinaryAcpToolCallsWithoutTerminalOrPatchCoercion() {
        for (name in listOf("update_plan", "update_steps")) {
            val call = frame(
                """{"name":"$name","title":"Update steps","rawInput":{"explanation":"Step 1","steps":[{"step":"Verify","status":"in_progress"}]},
                    "rawOutput":{"ok":true}}""",
            )
            val tool = AcpToolProjection("call-$name", call)
            val pending = assertIs<PendingAcpToolCall>(tool.pending("in_progress"))
            assertEquals("call-$name", pending.toolCallId)
            assertEquals("Update steps", pending.title)
            val completed = assertIs<StableAcpToolCall>(tool.completed("completed"))
            assertEquals("completed", completed.status)
            assertEquals(call["rawInput"], completed.rawInput)
            val failed = assertIs<StableAcpToolCall>(tool.completed("failed"))
            assertEquals("failed", failed.status)
        }
        // Raw call IDs and summaries must never leak into projected titles or spawn_terminal names.
        val opaque = AcpToolProjection("call-opaque-99", frame("""{"kind":"execute","summary":"stderr: boom","rawInput":{"command":"echo hi"}}"""))
        val spawn = assertIs<StableSpawnTerminal>(opaque.completed("failed"))
        val args: SpawnTerminalArguments = spawn.arguments
        assertFalse(args.name == "call-opaque-99" || args.name == "stderr: boom" || args.name == "echo hi")
    }

    @Test
    fun deterministicSummaryKeepsProgressNotesSeparateFromPlaintextTranscript() {
        val note = IndexEvent.NoSteer.ProgressNote("checkpoint note")
        val nativeCp = testCompactionPoint(CompactionPoint.Native(encryptedContent = "native"), retainedItems = listOf(note))
        val commits = listOf<AgentCommit>(nativeCp, note, user("keep"))
        val summaryText = buildDeterministicPlaintextSummary(commits.withoutStructuredProgress())
        assertTrue("keep" in summaryText)
        assertFalse(note.message in summaryText)
        assertFalse("native" in summaryText)
    }

    @Test
    fun switchPlannerRequiresMatchingBindingAndRecoverableOptionKeys() = runTest {
        val planner = createWindowPlanner(emptyList(), { null }, { null })
        val source = acpSettings(overrides = mapOf("a" to "x", "b" to "y"))
        suspend fun canReuse(
            src: KodexAgentSettings,
            dst: KodexAgentSettings,
            withCursor: Boolean = true,
            settled: List<AgentCommit.CompletedTool> = emptyList(),
        ): SwitchWindowPlan.Apply {
            val storage = InMemoryKodexAgentStorage(src, agentId = AgentId(610))
            storage.appendTestCommits(user("prompt"))
            val owner = TestTurnOwner(storage).also { it.acquire() }
            val head = storage.executionBoundary().head!!
            val id = (src.runner as AgentRunnerSettings.Acp).providerConfig.value.clientConfigId
            val cursor = if (withCursor) AcpSessionCursor(id, src.cwd, "external", head) else null
            return assertIs<SwitchWindowPlan.Apply>(
                planner.planSwitch(AgentId(610), src, dst, owner.modelInput(src, acpCursor = cursor), settled = settled),
            )
        }

        assertTrue(canReuse(source, source).continuationReused)
        assertTrue(canReuse(source, acpSettings(overrides = mapOf("a" to "z", "b" to "y"))).continuationReused)
        assertTrue(
            canReuse(
                acpSettings(overrides = emptyMap(), frozenDefaultModel = "m1"),
                acpSettings(overrides = mapOf("model" to "m2"), frozenDefaultModel = null),
            ).continuationReused,
        )
        assertFalse(canReuse(source, acpSettings(overrides = mapOf("a" to "z"))).continuationReused)
        assertFalse(canReuse(acpSettings(overrides = emptyMap()), acpSettings(overrides = mapOf("b" to "y"))).continuationReused)
        assertFalse(canReuse(acpSettings(overrides = mapOf("model" to "m1")), acpSettings(overrides = emptyMap())).continuationReused)
        val target = source.copy(cwd = source.cwd.copy(path = "/elsewhere"))
        val cwdSwitch = canReuse(source, target)
        assertFalse(cwdSwitch.continuationReused)
        assertNull(cwdSwitch.checkpoint)
        assertFalse(canReuse(source, source, withCursor = false).continuationReused)
        assertFalse(
            canReuse(source, source, settled = listOf(StableAcpToolCall("c1", "inspect", status = "completed"))).continuationReused,
        )
    }

    @Test
    fun coldSwitchRetainsOnlyTheOwedTailOf2878AndPreservesItsOrder() = runTest {
        val planner = createWindowPlanner(emptyList(), { null }, { null })
        val source = acpSettings()
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(2878))
        storage.appendAcp2878History()
        val owner = TestTurnOwner(storage).also { it.acquire() }
        val input = owner.modelInput(source)
        val boundary = input.boundary.head!!
        val target = source.copy(cwd = AgentCwd("env-1", "/new"))
        val maxBytes = minOf(AcpStreamMaxLineBytes, MaxAcpLocalStagePayloadBytes).toLong()
        val revertClock = input.boundary.frontier.revertClock
        val evidence = input.window.responsesSlots(branch = WindowBranch(AgentId(2878), revertClock))
        assertEquals(listOf<AgentCommit>(user("continue")), evidence.split().active)
        assertTrue(estimateAcpDirectBytes("", AgentId(2878), revertClock.value, input.window, emptyList()) <= maxBytes)

        // RL33 §6: ACP cold switch prefers direct replay without rewriting history when within the transport limit.
        val plan = assertIs<SwitchWindowPlan.Apply>(
            planner.planSwitch(AgentId(2878), source, target, input),
        )
        assertFalse(plan.continuationReused)
        assertNull(plan.checkpoint)
        assertEquals(target.cwd, plan.nextSettings.cwd)

        // Explicit compaction over the same 2878 window produces a portable handoff retaining only the owed tail.
        val compacted = assertIs<LocalCompactionPlan.Selected>(
            planner.planLocalCompaction(AgentId(2878), input, LocalCompactionCause.Manual),
        )
        val checkpoint = compacted.checkpoint
        val pointer = assertIs<CompactionPoint.Handoff>(checkpoint.artifact)
        assertEquals(boundary, HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex))
        assertEquals(listOf<AgentCommit>(user("continue")), checkpoint.active)
        assertTrue(estimateAcpPointBytes("", AgentId(2878), revertClock.value, checkpoint) <= maxBytes)
        assertEquals(listOf(AcpPromptPart.Text("continue")), formatSteerAsPromptParts(listOf(user("continue"))))
    }

    @Test
    fun acpRetreatsTheClosedPrefixBeforeFallingBackToTheFrozenPointer() = runTest {
        val old = "old".repeat(5_000)
        val active = "new".repeat(4_000)
        val checkpoint = testCompactionPoint(CompactionPoint.Handoff(1L, 0), retainedItems = listOf(user(old)))
        val window = ModelWindow(
            IndexedAgentCommit(2L, checkpoint),
            listOf(
                IndexedAgentCommit(3L, user(active)),
                IndexedAgentCommit(4L, StableReasoning(ResponseItem.Reasoning(encryptedContent = "private"))),
                IndexedAgentCommit(4L, StableAcpToolCall("external", "inspect"), partIndex = 1),
            ),
        )
        val pointer = CompactionPoint.Handoff(4L, 1)
        val evidence = window.responsesSlots(branch = WindowBranch(AgentId(610), RevertClock(0L)))
        val activeCost = estimateAcpPointBytes(
            "", AgentId(610), 0L,
            testCompactionPoint(pointer, active = listOf(user(active), StableReasoning(ResponseItem.Reasoning()), StableAcpToolCall("external", "inspect"))),
        )
        val reduced = assertIs<LocalCompactionPlan.Selected>(
            selectPortableHandoff(
                ev = evidence,
                pointer = pointer,
                cause = LocalCompactionCause.HardOverflow,
                effectiveCap = activeCost + 1L,
                softLimit = null,
                currentCost = null,
                requireShrink = false,
                allowBareHandoff = true,
                nextInvalid = null,
            ) { estimateAcpPointBytes("", AgentId(610), 0L, it) },
        ).checkpoint
        assertFalse(reduced.containsPrivateContent())
        assertTrue(reduced.retainedItems.isEmpty())
        assertEquals(user(active), reduced.active.first())
        assertIs<StableAcpToolCall>(reduced.active.last())

        val bareCost = estimateAcpPointBytes("", AgentId(610), 0L, testCompactionPoint(pointer))
        val bareSelected = assertIs<LocalCompactionPlan.Selected>(
            selectPortableHandoff(
                ev = evidence,
                pointer = pointer,
                cause = LocalCompactionCause.HardOverflow,
                effectiveCap = bareCost + 1L,
                softLimit = null,
                currentCost = null,
                requireShrink = false,
                allowBareHandoff = true,
                nextInvalid = null,
            ) { estimateAcpPointBytes("", AgentId(610), 0L, it) },
        ).checkpoint
        assertEquals(testCompactionPoint(pointer), bareSelected)

        val refused = assertIs<LocalCompactionPlan.Refused>(
            selectPortableHandoff(
                ev = evidence,
                pointer = pointer,
                cause = LocalCompactionCause.HardOverflow,
                effectiveCap = 1L,
                softLimit = null,
                currentCost = null,
                requireShrink = false,
                allowBareHandoff = true,
                nextInvalid = null,
            ) { estimateAcpPointBytes("", AgentId(610), 0L, it) },
        )
        assertTrue(refused.minimumCapacityExceeded)
    }

    @Test
    fun askUserDirectProjectionPreservesBoundariesAndOrder() {
        val askId = AskId(42L)
        val qid = "q1: a"
        val args = RequestUserInputArgs(
            listOf(RequestUserInputQuestion(id = qid, header = "Scope", question = "Pick?", isMultiSelect = true)),
        )
        val responses = listOf(
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("A, B")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("A", "B")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("B", "A")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(emptyList()))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("")))),
            RequestUserInputResponse(emptyMap()),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("line1\nline2", "cr\r\nend\u0000tail")))),
        )
        val events = responses.map { StableAskUserEvent(askId, args, it) }
        val encodedQuestions = OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), args)
        val rendered = formatSteerAsPromptParts(events).mapIndexed { index, part ->
            val text = assertIs<AcpPromptPart.Text>(part).text
            assertFalse('\u0000' in text)
            val encodedAnswers = OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), responses[index])
            assertTrue(encodedQuestions in text && encodedAnswers in text)
            text
        }
        assertEquals(responses.size, rendered.toSet().size)
        val other = events.first().copy(askId = AskId(43L))
        val pair = formatSteerAsPromptParts(listOf(events.first(), other))
        assertEquals(AcpPromptPart.Text(rendered.first()), pair.first())
        assertEquals(formatSteerAsPromptParts(listOf(other)), pair.drop(1))
        assertTrue(pair.first() != pair.last())
    }
}

private fun acpSettings(
    overrides: Map<String, String> = emptyMap(),
    frozenDefaultModel: String? = null,
) = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(
        providerConfig = Recorded.Current(LlmConfig.Acp("acp", overrides)),
        frozenDefaultModel = frozenDefaultModel,
    ),
)

private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
