package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.FrozenSwitchWindow
import io.github.stream29.kodex.provider.llm.SwitchContextUnavailable
import io.github.stream29.kodex.provider.llm.appendAcp2878History
import io.github.stream29.kodex.provider.llm.containsPrivateContent
import io.github.stream29.kodex.provider.llm.testResponsesSettings
import io.github.stream29.kodex.provider.llm.SwitchWindowKind
import io.github.stream29.kodex.provider.llm.commitRetainedView
import io.github.stream29.kodex.provider.llm.switchCommits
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
    fun creationSlotsAreSpentNewestFirstAcrossCheckpointsAndDirectRows() {
        val key = IndexEvent.NoSteer.SubagentCreated(AgentId(3101), "worker-X")
        val first = key.copy(prompt = "private-first")
        val second = key.copy(prompt = "private-second")
        val third = key.copy(prompt = "private-third")
        val otherId = key.copy(childAgentId = AgentId(3102))
        val renamed = key.copy(childName = "worker-Y")
        val left = user("left")
        val right = user("right")
        val prior = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(first, left, second))
        val window = listOf(prior, right, third, otherId, renamed)
        fun remaining(vararg retained: CompactionRetainedItem) = AcpSwitchCodec.transcriptItems(window, retained.toList())
        assertEquals(listOf(first, left, second, right, third, otherId, renamed), remaining())
        assertEquals(listOf(first, left, right, otherId, renamed), remaining(key, key))
        assertEquals(listOf(left, right, otherId, renamed), remaining(key, key, key))
        assertEquals(listOf(first, right, otherId, renamed), remaining(first, key, left))

        val hidden = CompactionPoint.Summary("hidden-body", listOf(left, second))
        val nested = CompactionPoint.Pruned(listOf(CompactionPoint.Repaired(listOf(first, hidden, right))))
        val history = listOf(nested, right, third)
        // R6 expandWindow strips private prompts from SubagentCreated inside checkpoint history,
        // while keeping direct rows intact and excluding items after the inner boundary (active).
        assertEquals(listOf(key, key, right, third), AcpSwitchCodec.transcriptItems(history, emptyList()))
        assertEquals(listOf(key, key, right), AcpSwitchCodec.transcriptItems(history, listOf(key)))
        assertEquals(listOf(key, right), AcpSwitchCodec.transcriptItems(history, listOf(key, key)))
        assertEquals(listOf(right), AcpSwitchCodec.transcriptItems(history, listOf(key, key, key)))
        val point = AcpSwitchCodec.summaryCheckpoint(history, listOf(key, key))
        assertEquals(listOf(key, key), point.retainedItems)
        assertEquals(1, Regex("3101").findAll(point.summary).count())
        assertTrue("right" in point.summary)
        assertFalse(listOf(first.prompt, second.prompt, third.prompt, "left", hidden.summary).any { it in point.summary })

        val slotA = IndexEvent.NoSteer.SubagentCreated(AgentId(3103), "worker-A", "private-a")
        val slotB = IndexEvent.NoSteer.SubagentCreated(AgentId(3104), "worker-B", "private-b")
        val activeC = IndexEvent.NoSteer.SubagentCreated(AgentId(3105), "worker-C", "private-c")
        val directB = slotB.copy(prompt = "private-direct-b")
        val keyA = slotA.copy(prompt = "")
        val keyB = slotB.copy(prompt = "")
        val nestedWithActive = CompactionPoint.Pruned(
            listOf(CompactionPoint.Repaired(listOf(slotA, CompactionPoint.Summary("hidden-body", listOf(left, slotB)), activeC))),
        )
        val windowWithActive = listOf(nestedWithActive, right, directB)
        assertEquals(listOf(keyA, keyB, right, directB), AcpSwitchCodec.transcriptItems(windowWithActive, emptyList()))
        assertEquals(listOf(keyA, keyB, right), AcpSwitchCodec.transcriptItems(windowWithActive, listOf(keyB)))
        assertEquals(listOf(keyA, right), AcpSwitchCodec.transcriptItems(windowWithActive, listOf(keyB, keyB)))
        val activePoint = AcpSwitchCodec.summaryCheckpoint(windowWithActive, listOf(keyB, keyB))
        assertEquals(listOf(keyB, keyB), activePoint.retainedItems)
        assertEquals(1, Regex("3103").findAll(activePoint.summary).count())
        assertEquals(0, Regex("3104").findAll(activePoint.summary).count())
        assertEquals(0, Regex("3105").findAll(activePoint.summary).count())
        assertFalse(listOf(slotA.prompt, slotB.prompt, activeC.prompt, directB.prompt, "left", "hidden-body").any { it in activePoint.summary })
    }

    @Test
    fun summaryUsesFourTierPriorityAndRebuildsOnForwardDrift() = runTest {
        val a = IndexEvent.NoSteer.SubagentCreated(AgentId(7101), "worker", "task-A")
        val b = IndexEvent.NoSteer.SubagentCreated(AgentId(7102), "worker", "task-B")
        val c = IndexEvent.NoSteer.SubagentCreated(AgentId(7103), "worker", "task-C")
        fun cost(item: CompactionRetainedItem) = estimateHistoryItemsTokens(item.toCompactionRetainedResponseHistoryItems())
        val notes = List(4) { IndexEvent.NoSteer.ProgressNote(it.toString().repeat(53_000)) }
        val inboundBudget = 64_000L - notes.sumOf(::cost) - cost(a)
        // One text message costs 8 + ceil(3 * bytes / 10). Leave room for all notes plus one creation.
        val inbound = user("u".repeat(((inboundBudget - 8) * 10 / 3).toInt()))
        assertEquals(inboundBudget, cost(inbound))
        for (drift in listOf(emptyList(), listOf(b), listOf(b, c))) {
            val settings = acpSettings()
            val storage = InMemoryKodexAgentStorage(settings)
            val (_, turn) = storage.beginTurn()
            val epoch = turn.revertClock
            val main = storage.commitIfAt(epoch, turn.turnClock, turn.mainTrackIndex, listOf(inbound))
            storage.commitIfAt(epoch, turn.turnClock, main, listOf(a))
            val through = storage.commitIfAt(epoch, turn.turnClock, main, notes)
            val initial = storage.acpSummaryAt(through, epoch)
            assertEquals(listOf(inbound, a.copy(prompt = "")) + notes, initial.retainedItems)
            assertTrue(initial.summary.isEmpty())
            val tail = listOf(settings.copy(windowNumber = 1L), LlmRequestMeta.Usage(123L, 1000L),
                Continuation.Acp("acp", settings.cwd, "session", main), Resume())
            val arrivals = drift.iterator()
            val end = storage.commitAcpSummary(initial, tail, through, epoch) { batch, head ->
                if (arrivals.hasNext()) storage.commitIfAt(epoch, turn.turnClock, main, listOf(arrivals.next()))
                storage.commitIfAt(epoch, turn.turnClock, main, batch, replayThrough = head)
            }
            val saved = storage.getFirstCommitsIn(end..end).map { it.commit }
            val point = assertIs<CompactionPoint.Summary>(saved.first())
            assertEquals(tail, saved.drop(1))
            // Under R6 four-tier priority, ProgressNote outranks SubagentCreated, and newest wins within a tier.
            val expected = when (drift.size) {
                0 -> listOf(inbound, a.copy(prompt = "")) + notes
                1 -> listOf(inbound) + notes + listOf(b.copy(prompt = ""))
                else -> listOf(inbound) + notes + listOf(c.copy(prompt = ""))
            }
            assertEquals(expected, point.retainedItems)
            assertEquals(if (drift.isEmpty()) 0 else 1, Regex("7101").findAll(point.summary).count())
            assertEquals(if (drift.size == 2) 1 else 0, Regex("7102").findAll(point.summary).count())
            assertEquals(0, Regex("7103").findAll(point.summary).count())
            assertFalse(listOf(a.prompt, b.prompt, c.prompt).any { it in point.summary })
            assertEquals(listOf(a) + drift, storage.getFirstCommitsIn(main + 1 until end)
                .map { it.commit }.filterIsInstance<IndexEvent.NoSteer.SubagentCreated>())
        }
    }

    @Test
    fun summaryRejectsDriftOutsideTheCurrentForwardReplayBoundary() = runTest {
        val emptyStorage = InMemoryKodexAgentStorage(acpSettings())
        val (_, emptyTurn) = emptyStorage.beginTurn()
        val emptyHead = emptyStorage.currentHead().headIndex
        assertFailsWith<IllegalStateException>("empty-prefix") {
            emptyStorage.acpSummaryAt(emptyHead, emptyTurn.revertClock)
        }
        assertEquals(emptyHead, emptyStorage.currentHead().headIndex)

        val activeCp = IndexedAgentCommit(
            15L,
            CompactionPoint.Pruned(
                listOf(CompactionPoint.Handoff(14L, 0, retainedItems = listOf(user("old-history"))), user("active-work")),
            ),
        )
        val activeReduction = reduceAcpWindow(ModelWindow(activeCp, emptyList()), throughIndex = 15L)
        assertFalse(activeReduction.activeWorkClosed)
        assertFailsWith<IllegalStateException>("unclosed-active") {
            planAcpCompaction(activeReduction, headIndex = 15L, allowUnclosedInbound = true)
        }

        for (case in listOf("conflict", "epoch", "expected", "equal", "backward", "missing")) {
            val storage = InMemoryKodexAgentStorage(acpSettings())
            val (_, turn) = storage.beginTurn()
            val through = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                turn.mainTrackIndex,
                listOf(IndexEvent.NoSteer.ProgressNote("seed")),
            )
            val initial = storage.acpSummaryAt(through, turn.revertClock)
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
    fun summaryKeepsRetainedProgressNoteSeparateFromTranscript() {
        val note = IndexEvent.NoSteer.ProgressNote("checkpoint note")
        val summary = AcpSwitchCodec.summaryCheckpoint(listOf(
            CompactionPoint.Native(encryptedContent = "native", retainedItems = listOf(note)), note, user("keep"),
        ), listOf(note))
        assertTrue("keep" in summary.summary)
        assertFalse(note.message in summary.summary)
        assertEquals(listOf(note), summary.retainedItems)
    }

    @Test
    fun switchCodecRequiresMatchingBindingAndRecoverableOptionKeys() = runTest {
        val source = acpSettings(overrides = mapOf("a" to "x", "b" to "y"))
        val id = (source.runner as AgentRunnerSettings.Acp).providerConfig.value.clientConfigId
        val cursor = Continuation.Acp(id, source.cwd, "external", 8L)
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, source))
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, acpSettings(overrides = mapOf("a" to "z", "b" to "y"))))
        assertEquals(
            mapOf("a" to "x", "b" to "y", "model" to "m1"),
            (acpSettings(overrides = mapOf("a" to "x", "b" to "y"), frozenDefaultModel = "m1").runner as AgentRunnerSettings.Acp).recoverableOptions(),
        )
        assertTrue(
            AcpSwitchCodec.canReuseContinuation(
                acpSettings(overrides = emptyMap(), frozenDefaultModel = "m1"),
                cursor,
                acpSettings(overrides = mapOf("model" to "m2"), frozenDefaultModel = null),
            ),
        )
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, acpSettings(overrides = mapOf("a" to "z"))))
        assertFalse(
            AcpSwitchCodec.canReuseContinuation(
                acpSettings(overrides = emptyMap()),
                cursor,
                acpSettings(overrides = mapOf("b" to "y")),
            ),
        )
        assertFalse(
            AcpSwitchCodec.canReuseContinuation(
                acpSettings(overrides = mapOf("model" to "m1")),
                cursor,
                acpSettings(overrides = emptyMap()),
            ),
        )
        val target = source.copy(cwd = source.cwd.copy(path = "/elsewhere"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        val plan = AcpSwitchCodec.switchCommits(source, target, emptyList(), HistoryPosition(10L, 1), cursor, true)
        assertFalse(plan.continuationReused)
        assertEquals(listOf(target, Continuation.Invalid("switch_llm", 8L), Resume()), plan.commits)

        val storage = InMemoryKodexAgentStorage(source)
        val (_, frontier) = storage.beginTurn()
        val head = storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(StableRetry(1, "pending")))
        val window = storage.modelWindowAt(TimelineHead(frontier.revertClock, head), AcpWindowTypes)
        val frozen = FrozenSwitchWindow(
            storage = storage,
            frontier = frontier.copy(mainTrackIndex = head),
            replayThrough = head,
            through = HistoryPosition(head, 0),
            rows = window.suffix,
            continuation = IndexedContinuation(head, 0, cursor),
            settled = emptyList(),
            prefixSource = null,
            window = window,
        )
        val prepared = AcpSwitchCodec.prepare(source, acpSettings(overrides = mapOf("a" to "z")), frozen)
        val preparedPlan = prepared.preparedPlanOrNull()
        assertEquals(SwitchWindowKind.ReplayWindow, preparedPlan?.kind)
        assertNull(preparedPlan?.checkpoint)
        assertFailsWith<SwitchContextUnavailable> {
            AcpSwitchCodec.prepareWindow(
                source, target, frozen, AcpWindowBudget(AgentId(610), frontier.revertClock) { false },
            )
        }
    }

    @Test
    fun coldSwitchRetainsOnlyTheOwedTailOf2878AndPreservesItsOrder() = runTest {
        val source = acpSettings()
        val storage = InMemoryKodexAgentStorage(source, agentId = AgentId(2878))
        storage.appendAcp2878History()
        val frontier = storage.currentMainTrackFrontier()
        val head = storage.currentHead()
        val window = storage.modelWindowAt(head, AcpWindowTypes)
        val boundary = window.suffix.last().position
        val frozen = FrozenSwitchWindow(
            storage, frontier, head.headIndex, boundary, window.suffix, null, emptyList(), null, true, window,
        )
        val prepared = AcpSwitchCodec.prepare(source, source.copy(cwd = AgentCwd("env-1", "/new")), frozen)
        val handoff = assertIs<CompactionPoint.Pruned>(prepared.preparedPlanOrNull()?.checkpoint)
        val expanded = handoff.expandWindow()
        val pointer = assertIs<CompactionPoint.Handoff>(expanded.artifact)
        assertEquals(boundary, HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex))
        assertEquals(listOf<AgentCommit>(user("continue")), expanded.active)
        val restored = reduceAcpWindow(
            ModelWindow(IndexedAgentCommit(head.headIndex + 1L, handoff), emptyList()), head.headIndex + 1L,
        )
        assertEquals(expanded.active, restored.activeWorkOwed)
        assertEquals(formatSteerAsPromptParts(listOf(user("continue"))), renderAcpActiveWorkParts(restored.activeWorkOwed))
    }

    @Test
    fun aDispatchCursorAloneCannotAuthorizeAColdHandoff() = runTest {
        val source = acpSettings()
        val target = source.copy(cwd = AgentCwd("env-1", "/new"))
        val storage = InMemoryKodexAgentStorage(source)
        val frontier = storage.beginTurn().second
        val cursor = Continuation.Acp("acp", source.cwd, "external", 2L, emptySet())
        val input = IndexedAgentCommit(2L, user("pending"))
        val dispatch = IndexedAgentCommit(3L, cursor)
        fun frozen(vararg tail: IndexedAgentCommit): FrozenSwitchWindow {
            val window = ModelWindow(null, listOf(input, dispatch) + tail)
            val through = window.suffix.last().position
            return FrozenSwitchWindow(
                storage, frontier, through.commitIndex, through, listOf(input), IndexedContinuation(3L, 0, cursor),
                emptyList(), null, true, window,
            )
        }
        assertFailsWith<SwitchContextUnavailable> { AcpSwitchCodec.prepare(source, target, frozen()) }
        val response = LlmRequestMeta.Response(
            elapsedNanoseconds = 1L, outputTokens = 1L, timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
        )
        for (terminal in listOf<AgentCommit>(response, assistant("done"), Completed.Success)) {
            val closed = frozen(IndexedAgentCommit(4L, terminal))
            val plan = AcpSwitchCodec.prepare(source, target, closed).preparedPlanOrNull()
            val point = assertIs<CompactionPoint.Handoff>(plan?.checkpoint)
            assertEquals(4L, point.throughCommitIndex)
            assertTrue(point.expandWindow().active.isEmpty())
        }
    }

    @Test
    fun acpRetreatsTheClosedPrefixBeforeFallingBackToTheFrozenPointer() = runTest {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(610))
        val old = "old".repeat(5_000)
        val active = "new".repeat(4_000)
        val checkpoint = CompactionPoint.Handoff(1L, 0, listOf(user(old)))
        val window = ModelWindow(
            IndexedAgentCommit(2L, checkpoint),
            listOf(
                IndexedAgentCommit(3L, user(active)),
                IndexedAgentCommit(4L, StableReasoning(ResponseItem.Reasoning(encryptedContent = "private"))),
                IndexedAgentCommit(4L, StableAcpToolCall("external", "inspect"), partIndex = 1),
            ),
        )
        val through = HistoryPosition(4L, 1)
        val clock = storage.currentHead().revertClock
        fun budget(reject: String) = AcpWindowBudget(AgentId(610), clock) { parts ->
            parts.none { it is AcpPromptPart.Text && reject in it.text }
        }
        val reduced = window.acpHandoff(through, emptyList(), budget(old))
        assertFalse(reduced.containsPrivateContent())
        assertTrue(reduced.expandWindow().history.isEmpty())
        assertEquals(user(active), reduced.expandWindow().active.first())
        assertIs<StableAcpToolCall>(reduced.expandWindow().active.last())
        val bare = CompactionPoint.Handoff(4L, 1)
        assertEquals(bare, window.acpHandoff(through, emptyList(), budget(active)))
        val oversized = reduceAcpWindow(ModelWindow(null, listOf(IndexedAgentCommit(3L, user(active)))), 3L)
        val manual = planAcpCompaction(oversized, 3L, budget = budget(active))
        assertEquals(CompactionPoint.Handoff(3L, 0), manual.checkpoint)
        assertFailsWith<SwitchContextUnavailable> {
            window.acpHandoff(through, emptyList(), AcpWindowBudget(AgentId(610), clock) { false })
        }
    }

    @Test
    fun coldStartWatermarkUsesSingleWindowAndNeverSkipsSameGroupParts() = runTest {
        val storage = InMemoryKodexAgentStorage(acpSettings())
        val (_, start) = storage.beginTurn()
        val index = storage.commitIfAt(start.revertClock, start.turnClock, start.mainTrackIndex,
            listOf(assistant("answer"), Continuation.Invalid("switch_llm", 1L)))
        val inbound = listOf(Work.Event.DynamicEventObserved("signal", "observed"), Work.Event.AwaitTimedOut())
        val end = storage.commitIfAt(start.revertClock, start.turnClock, index, inbound)
        assertEquals(HistoryPosition(index, 0), storage.acpHistoryUpperBound(storage.currentMainTrackFrontier()))
        assertEquals(2, formatSteerAsPromptParts(inbound).size)

        // Same-stream last Invalid(0) overrides earlier Acp(5); Handoff.through never participates.
        val zeroed = reduceAcpWindow(
            ModelWindow(
                checkpoint = IndexedAgentCommit(10L, CompactionPoint.Handoff(9L, 0), partIndex = 0),
                suffix = listOf(
                    IndexedAgentCommit(10L, user("same-group"), partIndex = 1),
                    IndexedAgentCommit(11L, Continuation.Acp("acp", AgentCwd("env-1", "/repo"), "s", 10L), partIndex = 0),
                ),
            ),
            throughIndex = 11L,
        )
        assertEquals(HistoryPosition(10L, 0), zeroed.watermark)
        assertTrue(zeroed.watermarkUncertain)
        assertEquals(1, zeroed.directInbound.size)
        assertEquals(9L, zeroed.watermark.toPersistedGroupWatermark())

        val invalidZero = reduceAcpWindow(
            ModelWindow(
                checkpoint = null,
                suffix = listOf(
                    IndexedAgentCommit(2L, user("u"), partIndex = 0),
                    IndexedAgentCommit(3L, Continuation.Acp("acp", AgentCwd("env-1", "/repo"), "s", 2L), partIndex = 0),
                    IndexedAgentCommit(4L, Continuation.Invalid("reset", 0L), partIndex = 0),
                ),
            ),
            throughIndex = 4L,
        )
        assertNull(invalidZero.watermark)
        assertEquals(0L, invalidZero.watermark.toPersistedGroupWatermark())
        assertEquals(1, invalidZero.directInbound.size)

        // Active work in checkpoint 15 is closed by matching [C@16, Final@17] even if Invalid follows at 18,
        // but NOT by an orphan Final, non-empty pending tools, or a real retry.
        val settings = acpSettings()
        val cp15 = IndexedAgentCommit(15L, CompactionPoint.Pruned(listOf(CompactionPoint.Handoff(14L, 0), user("active-work"))))
        val c16 = IndexedAgentCommit(16L, Continuation.Acp("acp", settings.cwd, "ext", lastDispatchedCommitIndex = 15L, waitingForAskIds = emptySet()))
        val closed = reduceAcpWindow(
            ModelWindow(cp15, listOf(
                c16,
                IndexedAgentCommit(17L, StableRetry(0, "progress", acpPromptRecoveryScope(15L))),
                IndexedAgentCommit(17L, assistant("done"), partIndex = 1),
                IndexedAgentCommit(18L, Continuation.Invalid("external_session_missing", 17L)),
            )),
            throughIndex = 18L,
            settingsBeforeWindow = settings,
            pendingEmptyAtGroup = { true },
        )
        assertTrue(closed.activeWorkClosed)
        assertTrue(closed.activeWorkOwed.isEmpty())

        val orphanFinal = reduceAcpWindow(
            ModelWindow(cp15, listOf(IndexedAgentCommit(16L, assistant("done")))),
            throughIndex = 16L,
            settingsBeforeWindow = settings,
        )
        assertFalse(orphanFinal.activeWorkClosed)
        assertEquals(1, orphanFinal.activeWorkOwed.size)

        val pendingTools = reduceAcpWindow(
            ModelWindow(cp15, listOf(c16, IndexedAgentCommit(17L, assistant("done")))),
            throughIndex = 17L,
            settingsBeforeWindow = settings,
            pendingEmptyAtGroup = { false },
        )
        assertFalse(pendingTools.activeWorkClosed)

        val retried = reduceAcpWindow(
            ModelWindow(cp15, listOf(
                c16,
                IndexedAgentCommit(17L, StableRetry(1, "retry", acpPromptRecoveryScope(15L))),
                IndexedAgentCommit(18L, assistant("done")),
            )),
            throughIndex = 18L,
            settingsBeforeWindow = settings,
        )
        assertFalse(retried.activeWorkClosed)
        assertEquals(
            listOf(HistoryPosition(end, 0), HistoryPosition(end, 1)),
            storage.readAcpWindow(storage.currentMainTrackFrontier()).directInbound.map { it.position },
        )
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
        val rendered = formatSteerAsPromptParts(events).mapIndexed { index, part ->
            val text = assertIs<AcpPromptPart.Text>(part).text
            assertFalse('\u0000' in text)
            val payload = AcpSwitchCodec.askPayload(events[index])
            assertEquals(args, OpenAiJsonCodec.decodeFromString(RequestUserInputArgs.serializer(), payload.questions))
            assertEquals(responses[index], OpenAiJsonCodec.decodeFromString(RequestUserInputResponse.serializer(), payload.answers))
            assertTrue(payload.questions in text && payload.answers in text)
            text
        }
        assertEquals(responses.size, rendered.toSet().size)
        val other = events.first().copy(askId = AskId(43L))
        val pair = formatSteerAsPromptParts(listOf(events.first(), other))
        assertEquals(AcpPromptPart.Text(rendered.first()), pair.first())
        assertEquals(formatSteerAsPromptParts(listOf(other)), pair.drop(1))
        assertTrue(pair.first() != pair.last())
    }

    @Test
    fun askUserSummaryPrioritizesAnswersUnderBudgetAndEviction() {
        val response = RequestUserInputResponse(
            mapOf("q1: a" to RequestUserInputAnswer(listOf("A, B", "line1\nline2\u0000tail"))),
        )
        val hugeAsk = StableAskUserEvent(
            AskId(7L),
            RequestUserInputArgs(
                listOf(RequestUserInputQuestion("q1: a", "Long", "Q".repeat(9_000), isMultiSelect = true)),
            ),
            response,
        )
        val hugeSummary = AcpSwitchCodec.summaryCheckpoint(listOf(hugeAsk))
        assertTrue(hugeSummary.summary.length <= 8_000)
        assertFalse('\u0000' in hugeSummary.summary)
        val payload = AcpSwitchCodec.askPayload(hugeAsk)
        assertTrue(payload.answers in hugeSummary.summary)
        assertFalse(payload.questions in hugeSummary.summary)
        val old = CompactionPoint.Summary(summary = "old", retainedItems = listOf(hugeAsk, hugeAsk))
        val newer = user("N".repeat(4_000))
        val window = listOf(old, newer, hugeAsk)
        val retained = listOf(hugeAsk, hugeAsk)
        assertEquals(listOf<AgentCommit>(hugeAsk, old, newer), AcpSwitchCodec.transcriptItems(window, retained))
        val evicted = AcpSwitchCodec.summaryCheckpoint(window, retained)
        assertEquals(retained, evicted.retainedItems)
        assertEquals(8_000, evicted.summary.length)
        assertFalse('\u0000' in evicted.summary)
        assertTrue(payload.answers in evicted.summary)
        assertTrue("N".repeat(4_000) in evicted.summary)
        val lines = listOf("aaa", "bbbbbb", "cc")
        assertEquals(
            listOf("bbbbbb" to 3, "cc" to 2),
            AcpSwitchCodec.boundedTranscript(lines, budget = 8, separatorLength = 3),
        )
        assertEquals(
            listOf("cc" to 2),
            AcpSwitchCodec.boundedTranscript(lines, budget = 6, separatorLength = 3),
        )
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
