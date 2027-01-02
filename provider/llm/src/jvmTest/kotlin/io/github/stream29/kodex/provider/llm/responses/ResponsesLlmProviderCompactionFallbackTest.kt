package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CancellationException
import kotlin.test.*
import kotlin.time.Instant

val responsesLlmProviderCompactionFallbackTest by testSuite {
    test("delivery ends before the response group; each rejection removes cost without splitting protected work") {
        val settings = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(503))
        val history = testUserMessage("history".repeat(2000))
        val previous = testAssistantMessage("answer".repeat(1000))
        val user = testUserMessage("u".repeat(1200))
        val call = testFunctionCall("scan", "call-1")
        val image = "t".repeat(400)
        val tool = testCompletedTool(call, image)
        storage.appendTestCommits(history)
        storage.appendTestCommits(previous, StableResponsesObservation(TokenCountDiagnostics(
            responses = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList()),
        )))
        storage.appendTestCommits(user, tool)
        val frontier = storage.currentMainTrackFrontier()
        val epoch = frontier.revertClock
        val head = storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, "ordinary",
            "control:ordinary", Instant.parse("2026-12-20T01:00:00Z"))
        val through = HistoryPosition(head, Int.MAX_VALUE)
        val evidence = storage.responsesSlots(TimelineHead(epoch, head))
        val progress = IndexEvent.NoSteer.ProgressNote("ordinary")
        assertEquals(listOf(history, previous, user, tool, progress), evidence.work.map { it.item })
        assertEquals(listOf(true, false, false, false, false), evidence.work.map { it.delivered })
        assertEquals(listOf(true, false, true, false, false), evidence.work.map { it.inbound })
        assertTrue(evidence.work.all { it.origin != null })
        assertTrue(evidence.history.isEmpty())
        assertNull(evidence.artifact)
        var current = evidence
        val protocol = OpenAiResponsesProtocol.CodexApi
        val config = ((settings.runner as AgentRunnerSettings.Responses).providerConfig as Recorded.Current).value
        val window = ResponsesWindow(settings, config, protocol, "", emptyList(), storage.agentId, epoch.value)
        val pointer = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        val protected = listOf(
            ResponseItem.Message(role = MessageRole.User, content = user.content),
            call,
            ResponseItem.FunctionCallOutput(callId = call.callId, output = FunctionCallOutputPayload(
                body = FunctionCallOutputBody.ContentItems(listOf(
                    FunctionCallOutputContentItem.InputImage("data:image/png;base64,$image", ImageDetail.High),
                )),
                success = true,
            )),
        )
        fun projectedCost(): Long {
            val request = window.project(current)
            assertEquals(protected, request.input.takeLast(protected.size))
            return request.cost(protocol)
        }
        val cost = projectedCost()
        // R6 invariants: each rejection strictly reduces cost while keeping active work and group metadata intact.
        val firstPoint = assertNotNull(window.select(current, pointer, null, HandoffCause.Rejected, null))
        assertEquals(pointer, firstPoint.artifact)
        assertEquals(listOf<AgentCommit>(previous, user, tool, progress), firstPoint.active)
        val firstGroup = CompactionGroup(1, 2, CompactionRole.Inbound, CompactionDelivery.Pending)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(firstGroup)), firstPoint.windowState)
        current = ModelWindow(IndexedAgentCommit(head + 1L, firstPoint), emptyList()).responsesSlots()
        assertEquals(listOf(previous, user, tool, progress), current.work.map { it.item })
        assertEquals(listOf(false, true, false, false), current.work.map { it.inbound })
        assertTrue(current.work.none { it.delivered })
        assertEquals(listOf(firstGroup), current.groups)
        val firstCost = projectedCost()
        assertTrue(firstCost < cost)

        val secondPoint = assertNotNull(window.select(current, pointer, null, HandoffCause.Rejected, null))
        assertEquals(pointer, secondPoint.artifact)
        assertEquals(listOf<AgentCommit>(user, tool, progress), secondPoint.active)
        val secondGroup = CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending)
        assertEquals(CompactionWindowState(v = 1, anchor = null, groups = listOf(secondGroup)), secondPoint.windowState)
        current = ModelWindow(IndexedAgentCommit(head + 2L, secondPoint), emptyList()).responsesSlots()
        assertEquals(listOf(user, tool, progress), current.work.map { it.item })
        assertEquals(listOf(true, false, false), current.work.map { it.inbound })
        assertTrue(current.work.none { it.delivered })
        assertEquals(listOf(secondGroup), current.groups)
        assertTrue(projectedCost() < firstCost)

        assertNull(window.select(current, pointer, null, HandoffCause.Rejected, null))
    }

    test("remote compaction classifies rejections, cipher failures, and control escapes without mutating storage") {
        val agentId = AgentId(504)
        val modelId = OpenAiModelId("gpt-5")
        val config = LlmConfig.Codex("codex", modelId, ReasoningEffort.Medium)
        val settings = testResponsesSettings(
            model = modelId,
            runner = AgentRunnerSettings.Responses(Recorded.Current(config)),
        )
        val target = ProviderExecutionTarget(
            providerId = "codex",
            target = ProviderTarget("https://gateway.invalid", "fixture", protocol = OpenAiResponsesProtocol.CodexApi),
            compactionMode = ResponsesCompactionMode.RemoteV2,
            baseModels = listOf(
                ModelInfo(
                    slug = modelId,
                    displayName = "GPT-5",
                    contextWindow = 16_384L,
                    supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "medium")),
                ),
            ),
            catalogIdentity = Any(),
            privateBindingGeneration = "gen-1",
        )

        assertFalse(IllegalStateException("rejected").isNonSwallowableCompactionControlFailure())
        val cipherRejected = ResponsesAttemptFailure(
            OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 400, errorCode = "invalid_encrypted_content"),
        )
        assertFalse(cipherRejected.isNonSwallowableCompactionControlFailure())
        for (control in listOf<Throwable>(
            CancellationException("cancelled"),
            ProviderUnavailableException("codex"),
            PositionChanged(),
            AgentWriteDenied(),
            TurnAgentDeletedException(),
            MainTrackFrontierMismatchException(TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(2), 2L)),
            RevertClockMismatchException(RevertClock(0), RevertClock(1)),
            TurnInvalidException("evicted"),
            TurnCancellingException("cancelling"),
            TurnStoreException("store"),
            TurnErrorAlreadyCommittedException(),
        )) {
            assertTrue(control.isNonSwallowableCompactionControlFailure(), "Expected control escape for ${control::class.simpleName}")
        }

        suspend fun seedStorage(withPrivate: Boolean, withClosedTool: Boolean = true): Pair<InMemoryKodexAgentStorage, ModelInput> {
            val storage = InMemoryKodexAgentStorage(settings, agentId)
            val owner = TestTurnOwner(storage, OracleClock)
            owner.acquire()
            val epoch = storage.currentHead().revertClock.value
            val binding = CompactionPrivateBinding(
                OpenAiResponsesProtocol.CodexApi.name, config.providerId, config.model.value, settings.cwd,
                "gen-1", agentId, epoch,
            )
            storage.appendTestCommits(testUserMessage("history ".repeat(400)))
            if (withClosedTool) {
                storage.appendTestCommits(
                    StableSpawnTerminal(
                        callId = "call-closed-1",
                        arguments = SpawnTerminalArguments(cmd = "cat report.log", name = "Inspect report", timeout = 5),
                        result = StableSpawnTerminalResult.Failure("trace ".repeat(300)),
                    ),
                )
            }
            if (withPrivate) {
                val diag = TokenCountDiagnostics(
                    requestedModel = config.model.value,
                    responses = ResponsesRequestDiagnostics("r-1", config.providerId, "2026-12-20T00:00:00Z", 1L, "Success", emptyList()),
                )
                storage.appendTestCommits(
                    StableReasoning(ResponseItem.Reasoning(encryptedContent = "cipher-blob")),
                    testAssistantMessage("answer ".repeat(200)),
                    LlmRequestMeta.Response(100L, 1L, 10L, diagnostics = diag, privateBinding = binding),
                )
            } else {
                storage.appendTestCommits(
                    testAssistantMessage("answer ".repeat(200)),
                    StableResponsesObservation(
                        TokenCountDiagnostics(
                            requestedModel = config.model.value,
                            responses = ResponsesRequestDiagnostics("r-1", config.providerId, "2026-12-20T00:00:00Z", 1L, "Success", emptyList()),
                        ),
                    ),
                )
            }
            storage.appendTestCommits(testUserMessage("active follow-up"))
            return storage to owner.modelInput()
        }

        val (plainStorage, plainInput) = seedStorage(withPrivate = false)
        val plainHeadBefore = plainStorage.currentHead()
        for (err in listOf<Exception>(OpenAiHttpStreamException(400), cipherRejected)) {
            val provider = ResponsesLlmProvider(
                client = testOpenAiClient(
                    onRemoteCompaction = { _, _, _, beforeSend ->
                        beforeSend?.invoke()
                        throw err
                    },
                ),
                providerResolver = { id -> target.takeIf { it.providerId == id } },
                clock = OracleClock,
                agentId = agentId,
                authority = testProviderAuthority(),
            )
            val failure = assertFailsWith<SamplingFailure> { provider.compactWindowOnce(plainInput, "cmd-1") }
            assertEquals(SamplingFailure.Kind.Rejected, failure.kind)
            assertFalse(failure.exposed)
            provider.close()
        }
        assertEquals(plainHeadBefore, plainStorage.currentHead())

        val (_, privateInput) = seedStorage(withPrivate = true)
        val cipherProvider = ResponsesLlmProvider(
            client = testOpenAiClient(
                onRemoteCompaction = { _, _, _, beforeSend ->
                    beforeSend?.invoke()
                    throw cipherRejected
                },
            ),
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            clock = OracleClock,
            agentId = agentId,
            authority = testProviderAuthority(),
        )
        val cipherSampling = assertFailsWith<SamplingFailure> { cipherProvider.compactWindowOnce(privateInput, "cmd-2") }
        cipherProvider.close()
        assertEquals(SamplingFailure.Kind.PrivateDataRejected, cipherSampling.kind)
        assertFalse(cipherSampling.exposed)

        val head = assertNotNull(privateInput.boundary.head)
        val branch = WindowBranch(agentId, privateInput.boundary.frontier.revertClock)
        val downgrade = assertIs<ResponsesHandoffPlan.RevokeOnly>(
            planResponsesFailureDowngrade(
                failure = cipherSampling,
                window = privateInput.window,
                sentThrough = head,
                sentCost = 500L,
                branch = branch,
                settings = settings,
                config = config,
                protocol = OpenAiResponsesProtocol.CodexApi,
                prefix = "",
                tools = emptyList(),
                privateBindingGeneration = "gen-1",
                carriedPrivateContent = true,
            ),
        )
        assertEquals(head, downgrade.nextPrivateInvalidThrough)
        assertIs<ResponsesHandoffPlan.Refused>(
            planResponsesFailureDowngrade(
                failure = cipherSampling,
                window = privateInput.window,
                sentThrough = head,
                sentCost = 500L,
                branch = branch,
                settings = settings,
                config = config,
                protocol = OpenAiResponsesProtocol.CodexApi,
                prefix = "",
                tools = emptyList(),
                privateBindingGeneration = "gen-1",
                carriedPrivateContent = true,
                revokedOnce = true,
            ),
        )

        for (escape in listOf<Throwable>(
            CancellationException("cancelled"),
            TurnInvalidException("evicted"),
            TurnCancellingException("cancelling"),
            MainTrackFrontierMismatchException(TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(2), 2L)),
            RevertClockMismatchException(RevertClock(0), RevertClock(1)),
        )) {
            val escapingProvider = ResponsesLlmProvider(
                client = testOpenAiClient(onRemoteCompaction = { _, _, _, _ -> fail("should not dispatch") }),
                providerResolver = { id -> target.takeIf { it.providerId == id } },
                clock = OracleClock,
                agentId = agentId,
                authority = testProviderAuthority(onRequireSend = { throw escape }),
            )
            assertSame(escape, assertFails { escapingProvider.compactWindowOnce(plainInput, "cmd-escape") })
            escapingProvider.close()
        }

        val successProvider = ResponsesLlmProvider(
            client = testOpenAiClient(
                onRemoteCompaction = { _, _, _, beforeSend ->
                    beforeSend?.invoke()
                    RemoteCompactionV2Response(
                        compactionOutput = ResponseItem.Compaction(encryptedContent = "remote-native-cipher"),
                        completedResponse = Response(id = "resp-compact"),
                    )
                },
            ),
            providerResolver = { id -> target.takeIf { it.providerId == id } },
            clock = OracleClock,
            agentId = agentId,
            authority = testProviderAuthority(),
        )
        val compacted = assertNotNull(successProvider.compactWindowOnce(plainInput, "cmd-ok"))
        assertEquals(CompactionPoint.Native(encryptedContent = "remote-native-cipher"), compacted.artifact)
        assertEquals(listOf<AgentCommit>(testUserMessage("active follow-up")), compacted.active)
        assertNotNull(compacted.windowState.privateBinding)
        assertEquals("gen-1", compacted.windowState.privateBinding?.generation)

        // RL33: when closed history is already retained verbatim under budget, RemoteV2 rejects non-shrinking output.
        val (unshrinkableStorage, unshrinkableInput) = seedStorage(withPrivate = false, withClosedTool = false)
        val unshrinkableHeadBefore = unshrinkableStorage.currentHead()
        assertFailsWith<ReplayProjectionFailure> {
            successProvider.compactWindowOnce(unshrinkableInput, "cmd-no-shrink")
        }
        assertEquals(unshrinkableHeadBefore, unshrinkableStorage.currentHead())
        successProvider.close()
    }
}
