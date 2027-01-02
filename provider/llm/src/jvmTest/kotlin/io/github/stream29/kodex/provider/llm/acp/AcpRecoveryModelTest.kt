package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpV1PromptResult
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskFenceMismatchException
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.provider.llm.OracleTimestamp
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure mathematical model checks for ACP output projection, termination classification,
 * Agy alert framing, native ask handover/obligations, quarantine, and history read instructions.
 */
class AcpRecoveryModelTest {
    private val cwd = AgentCwd("env-1", "/repo")
    private val settings = KodexAgentSettings(
        cwd = cwd,
        runner = AgentRunnerSettings.Acp(Recorded.Current(LlmConfig.Acp("acp-1", emptyMap()))),
    )
    private val baseCursor = AcpSessionCursor("acp-1", cwd, "ext-1", HistoryPosition(5L, 0))
    private val fence = AcpNativeAskDispatchFence(
        revertClock = RevertClock(0L),
        turnClock = TurnClock(1L),
        externalSessionId = "ext-1",
        bridgeId = "bridge-1",
        callId = "call-1",
        attachmentGeneration = 1L,
    )

    private fun update(type: String, obj: JsonObject) = AcpV1SessionUpdate("ext-1", type, obj)

    private fun messageChunk(text: String) = update(
        "agent_message_chunk",
        buildJsonObject {
            put("content", buildJsonObject { put("text", text) })
        },
    )

    private fun thoughtChunk(text: String) = update(
        "agent_thought_chunk",
        buildJsonObject {
            put("content", buildJsonObject { put("text", text) })
        },
    )

    private fun projector(
        isAgy: Boolean = true,
        nativeAskPort: AcpNativeAskPort = noopNativeAskPort(),
        previewEvents: MutableList<AgentStreamEvent> = mutableListOf(),
        previousContextTokens: Long? = null,
        previousContextWindowTokens: Long? = null,
    ) = AcpOutputProjector(
        externalSessionId = "ext-1",
        fence = fence,
        isAgy = isAgy,
        nativeAskPort = nativeAskPort,
        preview = ProviderStreamSink { previewEvents += it },
        previousContextTokens = previousContextTokens,
        previousContextWindowTokens = previousContextWindowTokens,
        verifyAuthority = {},
        latestConfigOptions = { emptyList() },
    )

    private fun noopNativeAskPort(
        obligations: AcpQuestionObligations = AcpQuestionObligations(HistoryPosition(5L, 0), emptySet(), emptySet()),
        onCreate: suspend (RequestUserInputArgs, AskUserSource.AcpNative, AcpNativeAskDispatchFence) -> AskUserCreation = { args, src, _ ->
            AskUserCreation(
                entry = AskUserEntry(AskId(11L), args, createdAt = OracleTimestamp, source = src),
                created = true,
                revertClock = RevertClock(0L),
            )
        },
    ) = object : AcpNativeAskPort {
        override suspend fun inspectObligations(expected: ExecutionBoundary?, cursor: AcpSessionCursor) = obligations
        override suspend fun createNativeAsk(
            questions: RequestUserInputArgs,
            source: AskUserSource.AcpNative,
            fence: AcpNativeAskDispatchFence,
        ): AskUserCreation = onCreate(questions, source, fence)
        override suspend fun withdrawPendingNativeAsks(fence: AcpNativeAskDispatchFence): Boolean = false
    }

    @Test
    fun terminationClassificationTruthTable() = runTest {
        val stopReasons = listOf("end_turn", "cancelled", "refusal", "max_tokens", "max_turn_requests")
        val alerts = listOf(
            null,
            "\n⚠ NOT_FOUND (code 404): Requested entity was not found.\n",
            "⚠ Individual quota reached.",
        )
        for (stopReason in stopReasons) {
            for (cooperativeCancelled in listOf(false, true)) {
                for (cleanCompletion in listOf(false, true)) {
                    for (unfinishedTools in listOf(0, 1)) {
                        for (hasFinalText in listOf(false, true)) {
                            for (alertText in alerts) {
                                val proj = projector(isAgy = true)
                                repeat(unfinishedTools) { i ->
                                    proj.applyUpdate(
                                        update(
                                            "tool_call",
                                            buildJsonObject {
                                                put("toolCallId", "tc-$i")
                                                put("title", "Read file")
                                                put("status", "in_progress")
                                            },
                                        ),
                                    )
                                }
                                if (alertText != null) {
                                    proj.applyUpdate(messageChunk(alertText))
                                } else if (hasFinalText) {
                                    proj.applyUpdate(messageChunk("Done."))
                                }
                                val result = AcpV1PromptResult(stopReason, usage = null, rawResultJson = "{}")
                                val actual = proj.finalize(result, settings, baseCursor, cleanCompletion, cooperativeCancelled)
                                val shouldComplete = !cooperativeCancelled && cleanCompletion && alertText == null &&
                                    stopReason == "end_turn" && unfinishedTools == 0 && hasFinalText
                                if (shouldComplete) {
                                    val final = assertIs<AcpProjectedTurn.CompletedFinal>(actual)
                                    assertTrue(final.allowInstallCursor)
                                    assertEquals("Done.", final.commits.filterIsInstance<AssistantMessage.Final>().single().text)
                                } else {
                                    val failed = assertIs<AcpProjectedTurn.Failed>(actual)
                                    assertTrue(failed.retireAttachment)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun nativeAskHandoverAnsweredDeliveryInvalidAndQuarantineInvariants() = runTest {
        val validAskUpdate = update(
            "tool_call",
            buildJsonObject {
                put("toolCallId", "ask-call-1")
                put("name", "ask_question")
                put("status", "pending")
                put(
                    "args",
                    buildJsonObject {
                        put(
                            "questions",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", "q1")
                                        put("header", "Confirm")
                                        put("question", "Proceed?")
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
        val endTurn = AcpV1PromptResult("end_turn", usage = null, rawResultJson = "{}")

        val handoverPort = noopNativeAskPort(
            obligations = AcpQuestionObligations(HistoryPosition(8L, 0), unanswered = setOf(AskId(11L)), undelivered = emptySet()),
        )
        val handoverProj = projector(nativeAskPort = handoverPort)
        handoverProj.applyUpdate(messageChunk("Need your input"))
        handoverProj.applyUpdate(validAskUpdate)
        val handover = assertIs<AcpProjectedTurn.HandoverToNativeAsk>(
            handoverProj.finalize(endTurn, settings, baseCursor, cleanCompletion = true, cooperativeCancelled = false),
        )
        assertTrue(handoverProj.hasAttemptedNativeAsk)
        assertTrue(handoverProj.handoverConfirmed)
        assertEquals(9L, handover.pausedThrough)
        assertEquals(9L, handover.commits.filterIsInstance<KodexAgentSettings>().single().pausedThrough)
        assertEquals("Need your input", handover.commits.filterIsInstance<AssistantMessage.Commentary>().single().text)

        val undeliveredPort = noopNativeAskPort(
            obligations = AcpQuestionObligations(HistoryPosition(8L, 0), unanswered = emptySet(), undelivered = setOf(AskId(11L))),
        )
        val undeliveredProj = projector(nativeAskPort = undeliveredPort)
        undeliveredProj.applyUpdate(validAskUpdate)
        val needsDelivery = assertIs<AcpProjectedTurn.AnsweredAskNeedsDelivery>(
            undeliveredProj.finalize(endTurn, settings, baseCursor, cleanCompletion = true, cooperativeCancelled = false),
        )
        assertEquals(setOf(AskId(11L)), needsDelivery.askIds)

        val invalidProj = projector()
        invalidProj.applyUpdate(
            update(
                "tool_call",
                buildJsonObject {
                    put("toolCallId", "bad-ask")
                    put("name", "ask_question")
                    put("status", "failed")
                    put("args", buildJsonObject { put("questions", "not-an-array") })
                },
            ),
        )
        invalidProj.applyUpdate(messageChunk("Ignored final"))
        assertIs<AcpProjectedTurn.Failed>(
            invalidProj.finalize(endTurn, settings, baseCursor, cleanCompletion = true, cooperativeCancelled = false),
        )

        var createdCount = 0
        val mismatchPort = noopNativeAskPort(
            onCreate = { _, _, _ ->
                createdCount++
                throw AcpNativeAskFenceMismatchException("stale fence")
            },
        )
        val mismatchProj = projector(nativeAskPort = mismatchPort)
        mismatchProj.applyUpdate(validAskUpdate)
        assertEquals(1, createdCount)
        mismatchProj.markQuarantined()
        mismatchProj.applyUpdate(validAskUpdate)
        assertEquals(1, createdCount)
    }

    @Test
    fun usageAgyTpsMetadataPreviewOrderingAndHistoryReadInstructionInvariants() = runTest {
        val events = mutableListOf<AgentStreamEvent>()
        val agyProj = projector(isAgy = true, previewEvents = events)
        agyProj.applyUpdate(thoughtChunk("thinking"))
        agyProj.applyUpdate(
            update(
                "tool_call",
                buildJsonObject {
                    put("toolCallId", "t1")
                    put("title", "Inspect")
                    put("status", "in_progress")
                },
            ),
        )
        agyProj.applyUpdate(
            update(
                "tool_call_update",
                buildJsonObject {
                    put("toolCallId", "t1")
                    put("status", "completed")
                    put("summary", "ok")
                },
            ),
        )
        agyProj.applyUpdate(messageChunk("Final answer"))
        agyProj.applyUpdate(
            update("usage_update", buildJsonObject { put("used", 1200L); put("size", 8192L) }),
        )
        val completed = assertIs<AcpProjectedTurn.CompletedFinal>(
            agyProj.finalize(
                AcpV1PromptResult("end_turn", usage = null, rawResultJson = "{}", outputTokens = 42L, elapsedNanoseconds = 5_000_000L),
                settings,
                baseCursor,
                cleanCompletion = true,
                cooperativeCancelled = false,
            ),
        )
        assertEquals(1, completed.commits.filterIsInstance<StableReasoning>().size)
        assertEquals(1, completed.commits.filterIsInstance<StableAcpToolCall>().size)
        assertEquals("Final answer", completed.commits.filterIsInstance<AssistantMessage.Final>().single().text)
        val meta = completed.commits.filterIsInstance<LlmRequestMeta.Response>().single()
        assertEquals(1200L, meta.totalTokens)
        assertEquals(42L, meta.outputTokens)
        assertEquals(8192L, meta.contextWindowTokens)
        assertEquals(LlmRequestMeta.ResponseTimingScope.PromptTurn, meta.timingScope)
        assertTrue(events.any { it is AgentStreamEvent.ReasoningStarted })
        assertTrue(events.any { it is AgentStreamEvent.ToolCallStarted })
        assertTrue(events.any { it is AgentStreamEvent.MessageStarted })

        val nonAgy = projector(isAgy = false)
        nonAgy.applyUpdate(messageChunk("Answer"))
        val nonAgyDone = assertIs<AcpProjectedTurn.CompletedFinal>(
            nonAgy.finalize(
                AcpV1PromptResult("end_turn", usage = AcpContextUsage(300L, 4096L), rawResultJson = "{}", outputTokens = 10L, elapsedNanoseconds = 2_000L),
                settings,
                baseCursor,
                cleanCompletion = true,
                cooperativeCancelled = false,
            ),
        )
        assertEquals(LlmRequestMeta.Usage(300L, 4096L), nonAgyDone.commits.filterIsInstance<LlmRequestMeta>().single())

        val instruction = renderAcpHistoryReadInstruction(AgentId(42), upperBoundIndex = 17L, expectedRevertClock = RevertClock(3L))
        assertTrue("c.agent_id = 42" in instruction)
        assertTrue("a.revert_clock = 3" in instruction)
        assertTrue("c.commit_index <= 17" in instruction)
        assertFailsWith<IllegalArgumentException> {
            renderAcpHistoryReadInstruction(AgentId(42), upperBoundIndex = -1L, expectedRevertClock = RevertClock(0L))
        }
        assertTrue(AcpInterruptedWorkContinuationPrompt.isNotBlank())
        assertTrue(AcpSettledWorkContinuationPrompt.isNotBlank())
        assertFalse(AcpInterruptedWorkContinuationPrompt == AcpSettledWorkContinuationPrompt)
    }
}
