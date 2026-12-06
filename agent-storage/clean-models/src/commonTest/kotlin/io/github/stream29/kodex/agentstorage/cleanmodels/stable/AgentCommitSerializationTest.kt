@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.TokenUsageInputDetails
import io.github.stream29.kodex.openai.TokenUsageOutputDetails
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val agentCommitSerializationTest by testSuite {
    test("all commit types round-trip wireName, SerialName, and AgentCommitFamily") {
        val expected = mapOf(
            AgentCommitType.UserMessage to ("user_message" to AgentCommitFamily.Index),
            AgentCommitType.AssistantMessageCommentary to ("assistant_message_commentary" to AgentCommitFamily.Index),
            AgentCommitType.AssistantMessageFinal to ("assistant_message_final" to AgentCommitFamily.Index),
            AgentCommitType.DeveloperMessage to ("developer_message" to AgentCommitFamily.Index),
            AgentCommitType.AgentMessage to ("agent_message" to AgentCommitFamily.Index),
            AgentCommitType.EventAskUser to ("event_ask_user" to AgentCommitFamily.Index),
            AgentCommitType.EventSchedule to ("event_schedule" to AgentCommitFamily.Index),
            AgentCommitType.EventTerminalExited to ("event_terminal_exited" to AgentCommitFamily.Work),
            AgentCommitType.EventAcpSessionStopped to ("event_acp_session_stopped" to AgentCommitFamily.Work),
            AgentCommitType.EventSubagentCreated to ("event_subagent_created" to AgentCommitFamily.Index),
            AgentCommitType.EventSubagentCompleted to ("event_subagent_completed" to AgentCommitFamily.Index),
            AgentCommitType.ToolCommandExecution to ("tool_command_execution" to AgentCommitFamily.Work),
            AgentCommitType.ToolAwaitEvent to ("tool_await_event" to AgentCommitFamily.Work),
            AgentCommitType.ToolPatch to ("tool_patch" to AgentCommitFamily.Work),
            AgentCommitType.ToolReadMedia to ("tool_read_media" to AgentCommitFamily.Work),
            AgentCommitType.ToolJson to ("tool_json" to AgentCommitFamily.Work),
            AgentCommitType.ToolText to ("tool_text" to AgentCommitFamily.Work),
            AgentCommitType.ToolCustom to ("tool_custom" to AgentCommitFamily.Work),
            AgentCommitType.ToolInvalidCall to ("tool_invalid_call" to AgentCommitFamily.Work),
            AgentCommitType.ToolServerSearch to ("tool_server_search" to AgentCommitFamily.Work),
            AgentCommitType.ToolHostedWebSearch to ("tool_hosted_web_search" to AgentCommitFamily.Work),
            AgentCommitType.ToolHostedImageGeneration to ("tool_hosted_image_generation" to AgentCommitFamily.Work),
            AgentCommitType.Reasoning to ("reasoning" to AgentCommitFamily.Work),
            AgentCommitType.PlanUpdate to ("plan_update" to AgentCommitFamily.Index),
            AgentCommitType.CompactionReplay to ("compaction_replay" to AgentCommitFamily.Index),
            AgentCommitType.LlmRequestMetaLegacy to ("llm_request_meta_legacy" to AgentCommitFamily.LlmRequestMeta),
            AgentCommitType.LlmRequestMetaInitialization to ("llm_request_meta_initialization" to AgentCommitFamily.LlmRequestMeta),
            AgentCommitType.LlmRequestMetaCompaction to ("llm_request_meta_compaction" to AgentCommitFamily.LlmRequestMeta),
            AgentCommitType.LlmRequestMetaResponse to ("llm_request_meta_response" to AgentCommitFamily.LlmRequestMeta),
            AgentCommitType.SettingsSnapshot to ("settings_snapshot" to AgentCommitFamily.Settings),
            AgentCommitType.UnstableSnapshot to ("unstable_snapshot" to AgentCommitFamily.Unstable),
            AgentCommitType.AskUserSnapshot to ("ask_user_snapshot" to AgentCommitFamily.AskUser),
        )
        assertEquals(AgentCommitType.entries.toSet(), expected.keys)
        for ((type, spec) in expected) {
            val (wireName, family) = spec
            assertEquals(wireName, type.wireName)
            assertEquals(family, type.family)
            assertEquals(type, AgentCommitType.fromWireName(wireName))
            assertEquals("\"$wireName\"", OpenAiJsonCodec.encodeToString(AgentCommitType.serializer(), type))
            assertEquals(type, OpenAiJsonCodec.decodeFromString(AgentCommitType.serializer(), "\"$wireName\""))
        }
        assertFailsWith<IllegalArgumentException> { AgentCommitType.fromWireName("assistant_message") }
        val unphasedAssistant = StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = null)
        assertEquals(AgentCommitType.AssistantMessageFinal, unphasedAssistant.commitType)
        assertEquals(null, (AgentCommitType.AssistantMessageFinal.decodePayloadJson(unphasedAssistant.encodePayloadJson()) as StableAssistantMessage).phase)
    }

    test("ACP stop round-trips as a work commit and steerable with a model-readable notice") {
        val event = StableAcpSessionStoppedEvent(
            acpSessionId = 5,
            turnId = "turn-1",
            stopReason = "end_turn",
            timestamp = Instant.parse("2026-12-06T00:00:00Z"),
        )
        val wire = """{"type":"event_acp_session_stopped","acp_session_id":5,"turn_id":"turn-1","stop_reason":"end_turn","timestamp":"2026-12-06T00:00:00Z"}"""
        val type = AgentCommitType.EventAcpSessionStopped
        assertEquals(type, event.commitType)
        assertTrue(type in AgentCommitType.TurnStartBoundaryTypes)
        assertEquals(event, type.decodePayloadJson(wire))
        assertEquals(event, Json.decodeFromString(AgentCommit.Steerable.serializer(), wire))
        val withSummary = event.copy(summary = "Done.")
        assertEquals(withSummary, type.decodePayloadJson(withSummary.encodePayloadJson()))
        val steer = Json.encodeToString(AgentCommit.Steerable.serializer(), withSummary)
        assertEquals(withSummary, Json.decodeFromString(AgentCommit.Steerable.serializer(), steer))
        assertEquals(
            listOf(ResponseItem.Message(
                role = MessageRole.User,
                content = listOf(ContentItem.InputText("ACP session #5 stopped turn turn-1: end_turn\nDone.")),
            )),
            withSummary.toResponseHistoryItems(),
        )
    }

    test("terminal work and steerable payloads require a nonblank single-line name") {
        val type = AgentCommitType.EventTerminalExited
        val old = """{"type":"event_terminal_exited","session_id":37,"command":"fixture","exit_code":0"""
        for (suffix in listOf("}", ""","name":null}""")) {
            assertFailsWith<SerializationException> { type.decodePayloadJson(old + suffix) }
            assertFailsWith<SerializationException> { OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), old + suffix) }
        }
        for (name in listOf("", "  ", "Run\nfixture")) {
            val invalid = old + ""","name":${JsonPrimitive(name)}}"""
            assertFailsWith<IllegalArgumentException> { type.decodePayloadJson(invalid) }
            assertFailsWith<IllegalArgumentException> { OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), invalid) }
        }
        val input = old + ""","name":"Run fixture"}"""
        val terminal = StableTerminalExitedEvent(37, name = "Run fixture", command = "fixture", exitCode = 0)
        assertEquals(terminal, type.decodePayloadJson(input))
        assertEquals(terminal, OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), input))
        assertEquals(terminal, type.decodePayloadJson(terminal.encodePayloadJson()))
        assertEquals(terminal, OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), OpenAiJsonCodec.encodeToString(AgentCommit.Steerable.serializer(), terminal)))
        assertEquals(AgentCommitFamily.Work, type.family)
        assertEquals(false, type in AgentCommitType.IndexTypes)
        assertEquals(true, type in AgentCommitType.WorkTypes)
        assertEquals(emptySet(), AgentCommitType.IndexTypes.intersect(AgentCommitType.WorkTypes))
        assertEquals(true, AgentCommitType.EventSchedule in AgentCommitType.CompactionRetainedTypes)
        assertEquals(false, type in AgentCommitType.CompactionRetainedTypes)
    }

    test("agent settings serialize cwd as a string and use their declared defaults") {
        for (rawCwd in listOf("/workspace/project", "C:\\", "\\\\server\\share\\repo", "//server/share/repo", "/dir with spaces/a")) {
            val settings = KodexAgentSettings(
                model = OpenAiModelId("test-model"),
                cwd = rawCwd,
            )
            val encoded = OpenAiJsonCodec
                .encodeToJsonElement(KodexAgentSettings.serializer(), settings)
                .jsonObject
            assertEquals(JsonPrimitive(rawCwd), encoded["cwd"])
            assertEquals(
                settings,
                OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), encoded),
            )
        }

        val decoded = OpenAiJsonCodec.decodeFromJsonElement(
            KodexAgentSettings.serializer(),
            JsonObject(mapOf("model" to JsonPrimitive("test-model"))),
        )
        assertEquals(".", decoded.cwd)
        assertEquals(RequestUserInputMode.AskUser, decoded.requestUserInputMode)
    }

    test("settings without reasoning or effort retain medium defaults and serialize service tiers") {
        for (source in listOf(
            """{"model":"test-model"}""",
            """{"model":"test-model","reasoning":{}}""",
            """{"model":"test-model","reasoning":{"effort":"low"}}""",
        )) {
            val settings = OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), source)
            val encoded = OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), settings)
            assertEquals(
                JsonPrimitive(if ("low" in source) "low" else "medium"),
                encoded.jsonObject["reasoning"]!!.jsonObject["effort"],
            )
            assertEquals(settings, OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), encoded))
        }

        val codecs = listOf(OpenAiJsonCodec, Json(OpenAiJsonCodec) { encodeDefaults = false })
        for (codec in codecs) {
            for ((tier, wireValue) in listOf(
                ServiceTier.Default to "default",
                ServiceTier.Fast to "priority",
                ServiceTier.Flex to "flex",
                ServiceTier.Ultrafast to "ultrafast",
            )) {
                val settings = KodexAgentSettings(OpenAiModelId("original"), serviceTier = tier)
                val encoded = codec.encodeToJsonElement(KodexAgentSettings.serializer(), settings)
                if (tier != ServiceTier.Default) {
                    assertEquals(JsonPrimitive(wireValue), encoded.jsonObject["serviceTier"])
                }
                assertEquals(settings, codec.decodeFromJsonElement(KodexAgentSettings.serializer(), encoded))
            }
            assertEquals(
                ServiceTier.Default,
                codec.decodeFromString<KodexAgentSettings>("""{"model":"fixture"}""").serviceTier,
            )
        }
    }

    test("stored settings use only the canonical name") {
        val oldJson = """{"model":"test-model","threadName":"old"}"""
        val legacy = AgentCommitType.SettingsSnapshot.decodePayloadJson(oldJson) as KodexAgentSettings
        assertEquals("", legacy.name)
        assertEquals(
            "new",
            (AgentCommitType.SettingsSnapshot.decodePayloadJson(
                """{"model":"test-model","name":"new","threadName":"old"}""",
            ) as KodexAgentSettings).name,
        )
        val named = legacy.copy(name = "canonical")
        val encoded = OpenAiJsonCodec.parseToJsonElement(named.encodePayloadJson()).jsonObject
        assertEquals(JsonPrimitive("canonical"), encoded["name"])
        assertTrue("threadName" !in encoded)
        assertEquals("", OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), oldJson).name)
    }

    test("llm request meta snapshots round-trip across all four subtypes and preserve type discriminator") {
        val response = LlmRequestMeta.Response(
            totalTokens = 9_007_199_254_740_993L,
            elapsedNanoseconds = 200_000_000L,
            outputTokens = 20,
            usage = TokenUsage(
                inputTokens = 100,
                outputTokens = 20,
                totalTokens = 120,
                inputTokensDetails = TokenUsageInputDetails(cachedTokens = 0, cacheWriteTokens = 12),
                outputTokensDetails = TokenUsageOutputDetails(reasoningTokens = 5),
            ),
            diagnostics = TokenCountDiagnostics(
                turnId = "turn",
                windowId = "window",
                requestedModel = "requested",
                requestedReasoningEffort = "high",
                requestedServiceTier = "priority",
                responseId = "response",
                requestId = "request",
                model = "actual",
                serviceTier = "default",
                turnStateSent = false,
                turnStateReceived = true,
                turnStateAdopted = true,
            ),
        )
        val snapshots = listOf<LlmRequestMeta>(
            LlmRequestMeta.Legacy(0),
            LlmRequestMeta.Initialization(0),
            LlmRequestMeta.Compaction(10),
            response,
        )
        for (snapshot in snapshots) {
            val payload = snapshot.encodePayloadJson()
            assertEquals(snapshot, snapshot.commitType.decodePayloadJson(payload))
            assertEquals(snapshot, OpenAiJsonCodec.decodeFromString(LlmRequestMeta.serializer(), payload))
            assertEquals(snapshot, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), payload))
        }

        val missing = Json.decodeFromString<LlmRequestMeta>(
            """{"type":"llm_request_meta_response","total_tokens":0,"elapsed_ns":1000000,"output_tokens":0}""",
        )
        val reported = (missing as LlmRequestMeta.Response).copy(
            usage = TokenUsage(0, 0, 0, TokenUsageInputDetails(0), TokenUsageOutputDetails(0)),
            diagnostics = TokenCountDiagnostics(turnStateSent = false),
        )
        assertEquals(LlmRequestMeta.Response(0, elapsedNanoseconds = 1_000_000L, outputTokens = 0), missing)
        assertNotEquals<LlmRequestMeta>(missing, reported)
    }

    test("measured response payloads cannot omit any required measurement field") {
        val measurements = mapOf("total_tokens" to JsonPrimitive(20), "elapsed_ns" to JsonPrimitive(1_000_000), "output_tokens" to JsonPrimitive(1))
        for (field in measurements.keys) {
            val payload = JsonObject(measurements - field).toString()
            assertFailsWith<SerializationException> { AgentCommitType.LlmRequestMetaResponse.decodePayloadJson(payload) }
        }
    }

    test("all agent commit families round-trip through native AgentCommit polymorphism and payload helpers") {
        val sampleArgs = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion(id = "q1", header = "H", question = "Continue?"),
            ),
        )
        val sampleResponse = RequestUserInputResponse(
            answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
        )
        val commits: List<AgentCommit> = listOf(
            StableUserMessage(listOf(ContentItem.InputText("hi"))),
            StableAskUserEvent(askId = AskId(1), arguments = sampleArgs, response = sampleResponse),
            StableScheduleEvent(scheduleId = 9L, description = "nightly check"),
            StableTerminalExitedEvent(sessionId = 4, name = "server", command = "./run.sh", exitCode = 0),
            StableAssistantMessage(listOf(ContentItem.OutputText("plan")), phase = MessagePhase.Commentary),
            StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
            StableAssistantMessage(listOf(ContentItem.OutputText("legacy")), phase = null),
            StableContextCompaction(encryptedContent = "compacted"),
            StableReasoning(ResponseItem.Reasoning(ResponseItemId("r1"), emptyList())),
            StableAwait(
                callId = "call_await",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(4)), name = "Wait for server exit"),
                result = StableAwaitEventResult.Output(AwaitEventOutput(Instant.parse("2026-11-15T10:00:00Z"))),
            ),
            KodexAgentSettings(model = OpenAiModelId("gpt-5")),
            LlmRequestMeta.Initialization(0),
            LlmRequestMeta.Response(42, elapsedNanoseconds = 10_000_000L, outputTokens = 6),
            UnstableSnapshot(
                listOf(
                    PendingPlanUpdate("c1", null, UpdatePlanArgs("plan", emptyList())),
                    PendingAwait("c2", null, AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(4)), name = "Wait for server exit")),
                ),
            ),
            AskUserSnapshot(
                listOf(
                    AskUserEntry(
                        askId = AskId(1),
                        questions = sampleArgs,
                        answer = AskUserAnswer(sampleResponse, Instant.parse("2026-11-15T10:01:00Z")),
                        createdAt = Instant.parse("2026-11-15T10:00:00Z"),
                    ),
                ),
            ),
        )
        for ((idx, commit) in commits.withIndex()) {
            val payload = commit.encodePayloadJson()
            assertEquals(commit, commit.commitType.decodePayloadJson(payload))
            val polymorphic = OpenAiJsonCodec.encodeToString(AgentCommit.serializer(), commit)
            assertEquals(commit, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), polymorphic))
            val indexed = IndexedAgentCommit(idx, commit)
            val wire = OpenAiJsonCodec.encodeToString(IndexedAgentCommit.serializer(), indexed)
            assertEquals(indexed, OpenAiJsonCodec.decodeFromString(IndexedAgentCommit.serializer(), wire))
        }
    }
}
