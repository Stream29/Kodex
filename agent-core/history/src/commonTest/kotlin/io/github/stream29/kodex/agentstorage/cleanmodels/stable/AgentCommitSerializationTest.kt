@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.TokenUsageInputDetails
import io.github.stream29.kodex.openai.TokenUsageOutputDetails
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val agentCommitSerializationTest by testSuite {
    test("retained progress distinguishes absent, cleared and replaced todos without changing the observation track") {
        val items = listOf(PlanItemArg("Review", StepStatus.InProgress))
        val plain = StableMessageCommit("Note")
        val clear = plain.copy(todo = emptyList())
        val native = plain.copy(todo = items, acpNative = true)
        val system = plain.copy(systemNotice = true)
        val receipt = plain.copy(compaction = ManualCompactionResult("compact", ManualCompactionResult.Status.Committed))
        assertEquals("""{"message":"Note"}""", plain.encodePayloadJson())
        assertEquals("""{"message":"Note","todo":[]}""", clear.encodePayloadJson())
        assertEquals("[Progress Note] Note", plain.formatRetainedProgressNote())
        assertEquals("[Progress Note] Note\n[Todo] Cleared", clear.formatRetainedProgressNote())
        assertEquals("[Progress Note] Note\n[Todo]\n- [in_progress] Review", native.formatRetainedProgressNote())
        for (note in listOf(plain, clear, native, system, receipt)) {
            assertEquals(note, note.commitType.decodePayloadJson(note.encodePayloadJson()))
            val serialized = OpenAiJsonCodec.encodeToString(CompactionRetainedItem.serializer(), note)
            assertEquals(note, OpenAiJsonCodec.decodeFromString(CompactionRetainedItem.serializer(), serialized))
            assertEquals(note, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), serialized))
            assertEquals(if (note.isSystemNotice) 0 else 1, note.toCompactionRetainedResponseHistoryItems().size)
        }
        assertTrue(system.isSystemNotice && receipt.isSystemNotice)
        assertFalse(native.isSystemNotice)
    }

    test("legacy AskUser snapshots round-trip without a cancelled field") {
        val payload = """
            [
              {"ask_id":1,"questions":{"questions":[]},"created_at":"2026-11-15T10:00:00Z","delivery_mode":"steer_turn"},
              {"ask_id":2,"questions":{"questions":[]},"created_at":"2026-11-15T10:00:00Z","delivery_mode":"synchronous_cli",
               "answer":{"response":{"answers":{}},"answered_at":"2026-11-15T10:01:00Z"}}
            ]
        """.trimIndent()
        val snapshot = assertIs<AskUserSnapshot>(AgentCommitType.AskUserSnapshot.decodePayloadJson(payload))
        assertTrue(snapshot.entries.first().isPending)
        assertFalse(snapshot.entries.last().isPending)
        assertEquals(Json.parseToJsonElement(payload), Json.parseToJsonElement(snapshot.encodePayloadJson()))

        val encodeDefaultsWithNulls = Json { encodeDefaults = true }
        for (entry in snapshot.entries) {
            val encoded = encodeDefaultsWithNulls.encodeToJsonElement(AskUserEntry.serializer(), entry).jsonObject
            assertFalse("cancelled" in encoded)
            assertFalse("source" in encoded)
            assertFalse("isPending" in encoded)
        }
        val source = AskUserSource.AcpNative("acp-session", "call\u0000raw")
        val sourced = AskUserSnapshot(listOf(snapshot.entries.first().copy(source = source)))
        val encoded = sourced.encodePayloadJson()
        assertEquals(sourced, AgentCommitType.AskUserSnapshot.decodePayloadJson(encoded))
    }

    test("AskUser cancellation uses stable wire names and excludes an answer") {
        val createdAt = Instant.parse("2026-11-15T10:00:00Z")
        val cancelledAt = Instant.parse("2026-11-15T10:01:00Z")
        val pending = AskUserEntry(AskId(1), RequestUserInputArgs(emptyList()), createdAt = createdAt)
        for ((reason, wireName) in listOf(
            AskUserCancellationReason.AgentCompleted to "agent_completed",
            AskUserCancellationReason.WaiterDisconnected to "waiter_disconnected",
        )) {
            val cancelled = pending.copy(cancelled = AskUserCancellation(reason, cancelledAt))
            val snapshot = AskUserSnapshot(listOf(cancelled))
            val encoded = snapshot.encodePayloadJson()
            val entry = assertIs<AskUserSnapshot>(AgentCommitType.AskUserSnapshot.decodePayloadJson(encoded)).entries.single()
            assertEquals(cancelled, entry)
            assertFalse(entry.isPending)
            val wireEntry = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), entry).jsonObject
            assertEquals(
                buildJsonObject {
                    put("reason", wireName)
                    put("cancelled_at", cancelledAt.toString())
                },
                wireEntry["cancelled"],
            )
            assertFalse("answer" in wireEntry)
            val answer = AskUserAnswer(RequestUserInputResponse(emptyMap()), cancelledAt)
            assertFailsWith<IllegalArgumentException> { cancelled.copy(answer = answer) }
            val invalid = buildJsonObject {
                wireEntry.forEach { (key, value) -> put(key, value) }
                put("answer", OpenAiJsonCodec.encodeToJsonElement(AskUserAnswer.serializer(), answer))
            }
            assertFailsWith<IllegalArgumentException> { OpenAiJsonCodec.decodeFromJsonElement(AskUserEntry.serializer(), invalid) }
        }
    }

    test("all commit types round-trip wireName and SerialName") {
        val expected = mapOf(
            AgentCommitType.UserMessage to "user_message",
            AgentCommitType.AssistantMessageCommentary to "assistant_message_commentary",
            AgentCommitType.AssistantMessageFinal to "assistant_message_final",
            AgentCommitType.DeveloperMessage to "developer_message",
            AgentCommitType.AgentMessage to "agent_message",
            AgentCommitType.EventAskUser to "event_ask_user",
            AgentCommitType.EventSchedule to "event_schedule",
            AgentCommitType.EventTerminalExited to "event_terminal_exited",
            AgentCommitType.EventSubagentCreated to "event_subagent_created",
            AgentCommitType.EventSubagentCompleted to "event_subagent_completed",
            AgentCommitType.EventSubagentAsk to "event_subagent_ask",
            AgentCommitType.ToolSpawnTerminal to "tool_spawn_terminal",
            AgentCommitType.ToolAwaitEvent to "tool_await_event",
            AgentCommitType.ToolPatch to "tool_patch",
            AgentCommitType.ToolReadMedia to "tool_read_media",
            AgentCommitType.FallbackJsonTool to "fallback_json_tool",
            AgentCommitType.AcpToolCall to "acp_tool_call",
            AgentCommitType.ToolInvalidCall to "tool_invalid_call",
            AgentCommitType.ToolServerSearch to "tool_server_search",
            AgentCommitType.ToolHostedWebSearch to "tool_hosted_web_search",
            AgentCommitType.ToolHostedImageGeneration to "tool_hosted_image_generation",
            AgentCommitType.Reasoning to "reasoning",
            AgentCommitType.PlanUpdate to "plan_update",
            AgentCommitType.AcpPlanUpdate to "acp_plan_update",
            AgentCommitType.CompactionReplay to "compaction_replay",
            AgentCommitType.SummaryCompaction to "summary_compaction",
            AgentCommitType.SwitchBoundary to "switch_boundary",
            AgentCommitType.SwitchHandoff to "switch_handoff",
            AgentCommitType.LlmRequestMetaUsage to "llm_request_meta_usage",
            AgentCommitType.LlmRequestMetaInitialization to "llm_request_meta_initialization",
            AgentCommitType.LlmRequestMetaCompaction to "llm_request_meta_compaction",
            AgentCommitType.LlmRequestMetaResponse to "llm_request_meta_response",
            AgentCommitType.SettingsSnapshot to "settings_snapshot",
            AgentCommitType.UnstableSnapshot to "unstable_snapshot",
            AgentCommitType.AskUserSnapshot to "ask_user_snapshot",
            AgentCommitType.Continuation to "continuation",
            AgentCommitType.ContinuationInvalid to "continuation_invalid",
            AgentCommitType.Retry to "retry",
            AgentCommitType.ResponsesObservation to "responses_observation",
            AgentCommitType.GeminiModelSteps to "gemini_model_steps",
            AgentCommitType.AgentCompleted to "agent_completed",
            AgentCommitType.Resume to "resume",
            AgentCommitType.Error to "error",
            AgentCommitType.MessageCommit to "message_commit",
        )
        assertEquals(AgentCommitType.entries.toSet(), expected.keys)
        for ((type, wireName) in expected) {
            assertEquals(wireName, type.wireName)
            assertEquals(type, AgentCommitType.fromWireName(wireName))
            assertEquals("\"$wireName\"", OpenAiJsonCodec.encodeToString(AgentCommitType.serializer(), type))
            assertEquals(type, OpenAiJsonCodec.decodeFromString(AgentCommitType.serializer(), "\"$wireName\""))
        }
        assertFailsWith<IllegalArgumentException> { AgentCommitType.fromWireName("assistant_message") }
        val unphasedAssistant = StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = null)
        assertEquals(AgentCommitType.AssistantMessageFinal, unphasedAssistant.commitType)
        assertEquals(null, (AgentCommitType.AssistantMessageFinal.decodePayloadJson(unphasedAssistant.encodePayloadJson()) as StableAssistantMessage).phase)
    }

    test("switch progress and logical coverage survive the durable codec without changing execution phase") {
        val cutoff = HistoryPosition(17, 4)
        val records = listOf(
            StableSwitchHandoff(SwitchMode.Clip, 4, through = cutoff, clipped = listOf(HistoryPosition(2, 1))),
            StableSummaryCompaction("read history", handoff = SwitchBoundary(cutoff, readHistory = true)),
            StableContextCompaction(encryptedContent = "opaque", handoff = SwitchBoundary(cutoff)),
        )
        for (record in records) {
            assertEquals(record, record.commitType.decodePayloadJson(record.encodePayloadJson()))
            assertFalse(record.commitType in AgentCommitType.StateHistoryTypes)
            assertTrue(record.commitType in AgentCommitType.MainTrackTypes)
        }
    }

    test("message commits are observational work span boundaries, not replay or main-track records") {
        val note = StableMessageCommit("Check storage\nRun the tests")
        val type = note.commitType
        assertEquals(AgentCommitType.MessageCommit, type)
        assertTrue(type in AgentCommitType.CompactionRetainedTypes)
        assertFalse(type in AgentCommitType.IndexTypes)
        assertFalse(type in AgentCommitType.StateHistoryTypes)
        assertFalse(type in AgentCommitType.DisplayStreamInvalidatingTypes)
        assertEquals(setOf(type), AgentCommitType.MessageCommitTypes)
        assertEquals(AgentCommitType.WorkTypes + type, AgentCommitType.WorkSpanTypes)
        assertEquals(
            AgentCommitType.AskUserTypes + type + AgentCommitType.EventSubagentCreated + AgentCommitType.ResponsesObservation,
            AgentCommitType.NonMainTrackTypes,
        )
        assertEquals(AgentCommitType.All - AgentCommitType.NonMainTrackTypes, AgentCommitType.MainTrackTypes)
        assertFalse(type in AgentCommitType.WorkTypes)
        assertFalse(type in AgentCommitType.CleanEventTypes)
        assertFalse(type in AgentCommitType.ContinuationInvalidatingTypes)
        assertFalse(type in AgentCommitType.ExecutionEvidenceTypes)
        assertFailsWith<IllegalArgumentException> { note.toResponseHistoryItems() }
        assertEquals(
            buildJsonObject { put("message", note.message) },
            OpenAiJsonCodec.parseToJsonElement(note.encodePayloadJson()),
        )
        assertEquals(
            JsonPrimitive("message_commit"),
            OpenAiJsonCodec.encodeToJsonElement(AgentCommit.serializer(), note).jsonObject["type"],
        )
    }

    test("ExecutionEvidenceTypes captures execution outputs while excluding inbound, checkpoints, non-main-track, and management metadata") {
        val expected = (AgentCommitType.CleanEventTypes -
            AgentCommitType.InboundSteerTypes -
            AgentCommitType.CompactionCheckpointTypes -
            AgentCommitType.NonMainTrackTypes - AgentCommitType.Resume) +
            AgentCommitType.UnstableTypes +
            setOf(AgentCommitType.LlmRequestMetaResponse, AgentCommitType.LlmRequestMetaUsage)
        assertEquals(expected, AgentCommitType.ExecutionEvidenceTypes)
        for (included in listOf(
            AgentCommitType.AssistantMessageCommentary,
            AgentCommitType.AssistantMessageFinal,
            AgentCommitType.AcpToolCall,
            AgentCommitType.Reasoning,
            AgentCommitType.PlanUpdate,
            AgentCommitType.AcpPlanUpdate,
            AgentCommitType.Error,
            AgentCommitType.UnstableSnapshot,
            AgentCommitType.LlmRequestMetaResponse,
            AgentCommitType.LlmRequestMetaUsage,
        )) {
            assertTrue(included in AgentCommitType.ExecutionEvidenceTypes, "Expected $included in ExecutionEvidenceTypes")
        }
        for (excluded in AgentCommitType.InboundSteerTypes +
            AgentCommitType.CompactionCheckpointTypes +
            AgentCommitType.NonMainTrackTypes +
            setOf(
                AgentCommitType.SettingsSnapshot,
                AgentCommitType.Continuation,
                AgentCommitType.ContinuationInvalid,
                AgentCommitType.LlmRequestMetaInitialization,
                AgentCommitType.LlmRequestMetaCompaction,
                AgentCommitType.Retry,
            )
        ) {
            assertFalse(excluded in AgentCommitType.ExecutionEvidenceTypes, "Expected $excluded outside ExecutionEvidenceTypes")
        }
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
        assertEquals(false, type in AgentCommitType.IndexTypes)
        assertEquals(true, type in AgentCommitType.WorkTypes)
        assertEquals(emptySet(), AgentCommitType.IndexTypes.intersect(AgentCommitType.WorkTypes))
        assertEquals(true, AgentCommitType.EventSchedule in AgentCommitType.CompactionRetainedTypes)
        assertEquals(true, AgentCommitType.AcpPlanUpdate in AgentCommitType.CompactionRetainedTypes)
        assertEquals(false, type in AgentCommitType.CompactionRetainedTypes)
    }

    test("agent settings serialize cwd and provider configuration separately from runner state") {
        for (rawCwd in listOf("/workspace/project", "C:\\", "\\\\server\\share\\repo", "//server/share/repo", "/dir with spaces/a")) {
            val settings = KodexAgentSettings(
                cwd = AgentCwd("env-local", rawCwd),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
            )
            val encoded = OpenAiJsonCodec
                .encodeToJsonElement(KodexAgentSettings.serializer(), settings)
                .jsonObject
            assertEquals(
                JsonObject(mapOf("environmentId" to JsonPrimitive("env-local"), "path" to JsonPrimitive(rawCwd))),
                encoded["cwd"],
            )
            assertTrue("environmentId" !in encoded)
            assertEquals(
                settings,
                OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), encoded),
            )
        }

        val acpSettings = KodexAgentSettings(
            cwd = AgentCwd("env-mac", "/repo"),
            name = "ACP Task",
            runner = AgentRunnerSettings.Acp(
                providerConfig = AgentProviderConfig.Acp("agy-mac", mapOf("model" to "claude")),
            ),
        )
        val encodedAcp = OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), acpSettings)
        val acpRunner = encodedAcp.jsonObject.getValue("runner").jsonObject
        val acpProvider = acpRunner.getValue("providerConfig").jsonObject
        assertEquals(JsonPrimitive("agy-mac"), acpProvider["clientConfigId"])
        assertTrue("externalSessionId" !in acpRunner)
        assertTrue("externalSessionId" !in acpProvider)
        assertEquals(acpSettings, OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), encodedAcp))

        // Legacy settings snapshots with embedded cursor fields remain decodable (ignored).
        val legacyAcp = OpenAiJsonCodec.decodeFromString(
            KodexAgentSettings.serializer(),
            """{"cwd":{"environmentId":"env-mac","path":"/repo"},"name":"ACP Task","runner":{"type":"acp","providerConfig":{"clientConfigId":"agy-mac","configOverrides":{"model":"claude"}},"externalSessionId":"ext-123"}}""",
        )
        assertEquals(acpSettings, legacyAcp)
        val legacyResponses = OpenAiJsonCodec.decodeFromString(
            KodexAgentSettings.serializer(),
            """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"},"turnState":"ts-1","previousResponseId":"resp_1"}}""",
        )
        assertEquals(AgentCwd("env-1", "."), legacyResponses.cwd)

        val decoded = OpenAiJsonCodec.decodeFromString(
            KodexAgentSettings.serializer(),
            """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}},"requestUserInputMode":"no_question"}""",
        )
        assertEquals(AgentCwd("env-1", "."), decoded.cwd)
        for (cwd in listOf("""{"environmentId":"","path":"."}""", """{"environmentId":"env-1","path":" "}""")) {
            assertFailsWith<IllegalArgumentException> {
                OpenAiJsonCodec.decodeFromString<KodexAgentSettings>(
                    """{"cwd":$cwd,"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}}}""",
                )
            }
        }
    }

    test("responses runner retains reasoning medium defaults and serializes service tiers") {
        for ((effortField, expectedEffort) in listOf(
            "" to ReasoningEffort.Medium,
            ""","reasoningEffort":"low"""" to ReasoningEffort.Low,
        )) {
            val source = """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"$effortField}}}"""
            val settings = OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), source)
            val encoded = OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), settings)
            val runnerObj = encoded.jsonObject["runner"]!!.jsonObject
            val runner = assertIs<AgentRunnerSettings.Responses>(settings.runner)
            assertEquals(expectedEffort, runner.reasoning.effort)
            assertEquals(
                JsonPrimitive(if (expectedEffort == ReasoningEffort.Low) "low" else "medium"),
                runnerObj["providerConfig"]!!.jsonObject["reasoningEffort"],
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
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("env-1", "."),
                    runner = AgentRunnerSettings.Responses(
                        AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("original"), serviceTier = tier),
                    ),
                )
                val encoded = codec.encodeToJsonElement(KodexAgentSettings.serializer(), settings)
                if (tier != ServiceTier.Default) {
                    val provider = encoded.jsonObject.getValue("runner").jsonObject.getValue("providerConfig").jsonObject
                    assertEquals(JsonPrimitive(wireValue), provider["serviceTier"])
                }
                assertEquals(settings, codec.decodeFromJsonElement(KodexAgentSettings.serializer(), encoded))
            }
            val decoded = codec.decodeFromString<KodexAgentSettings>(
                """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"fixture"}}}""",
            )
            assertEquals(ServiceTier.Default, assertIs<AgentRunnerSettings.Responses>(decoded.runner).providerConfig.serviceTier)
        }
    }

    test("stored settings use only the canonical name") {
        val oldJson = """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}},"threadName":"old"}"""
        val legacy = AgentCommitType.SettingsSnapshot.decodePayloadJson(oldJson) as KodexAgentSettings
        assertEquals("", legacy.name)
        assertEquals(
            "new",
            (AgentCommitType.SettingsSnapshot.decodePayloadJson(
                """{"cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}},"name":"new","threadName":"old"}""",
            ) as KodexAgentSettings).name,
        )
        val named = legacy.copy(name = "canonical")
        val old = named.copy(plan = UpdatePlanArgs(plan = listOf(PlanItemArg("Old", StepStatus.Pending))))
        val oldJsonWithPlan = OpenAiJsonCodec.encodeToString(KodexAgentSettings.serializer(), old)
        assertEquals(old, AgentCommitType.SettingsSnapshot.decodePayloadJson(oldJsonWithPlan))
        assertFalse("plan" in OpenAiJsonCodec.parseToJsonElement(old.encodePayloadJson()).jsonObject)
        val encoded = OpenAiJsonCodec.parseToJsonElement(named.encodePayloadJson()).jsonObject
        assertTrue("name" !in encoded)
        assertTrue("threadName" !in encoded)
        assertEquals(JsonPrimitive("canonical"), OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), named).jsonObject["name"])
        assertEquals("", OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), oldJson).name)
    }

    test("llm request meta snapshots round-trip across all four subtypes and enforce contextWindowTokens") {
        val response = LlmRequestMeta.Response(
            totalTokens = 9_007_199_254_740_993L,
            elapsedNanoseconds = 200_000_000L,
            outputTokens = 20,
            ttftNanoseconds = 50_000_000L,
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
                reasoningRemovals = mapOf("other" to 1L, "prefix_mismatch" to 2L),
            ),
        )
        val snapshots = listOf<LlmRequestMeta>(
            LlmRequestMeta.Usage(totalTokens = 1200, contextWindowTokens = 200_000),
            LlmRequestMeta.Usage(totalTokens = 0, contextWindowTokens = null),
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
        val responsePayload = OpenAiJsonCodec.parseToJsonElement(response.encodePayloadJson()).jsonObject
        assertEquals(JsonPrimitive(50_000_000L), responsePayload["ttft_ns"])
        assertEquals(
            JsonObject(mapOf("other" to JsonPrimitive(1L), "prefix_mismatch" to JsonPrimitive(2L))),
            responsePayload["diagnostics"]?.jsonObject?.get("reasoning_removals"),
        )
        assertFailsWith<IllegalArgumentException> { response.copy(ttftNanoseconds = 0L) }
        assertFailsWith<IllegalArgumentException> { response.copy(ttftNanoseconds = -1L) }
        assertFailsWith<IllegalArgumentException> { LlmRequestMeta.Usage(totalTokens = 10, contextWindowTokens = 0) }
        assertFailsWith<IllegalArgumentException> { LlmRequestMeta.Usage(totalTokens = 10, contextWindowTokens = -5) }

        val missing = Json.decodeFromString<LlmRequestMeta>(
            """{"type":"llm_request_meta_response","total_tokens":0,"elapsed_ns":1000000,"output_tokens":0}""",
        )
        val reported = (missing as LlmRequestMeta.Response).copy(
            usage = TokenUsage(0, 0, 0, TokenUsageInputDetails(0), TokenUsageOutputDetails(0)),
            diagnostics = TokenCountDiagnostics(turnStateSent = false),
        )
        assertEquals(null, missing.ttftNanoseconds)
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

    test("schedule history projects the exact message or the legacy description") {
        val legacy = """{"type":"event_schedule","schedule_id":9,"description":"nightly check"}"""
        val current = """{"type":"event_schedule","schedule_id":9,"description":"nightly check","message":"  run\nnow  "}"""
        for ((raw, prompt) in listOf(legacy to "nightly check", current to "  run\nnow  ")) {
            val event = assertIs<StableScheduleEvent>(AgentCommitType.EventSchedule.decodePayloadJson(raw))
            assertEquals(prompt, event.promptText)
            assertEquals(event, event.commitType.decodePayloadJson(event.encodePayloadJson()))
            val projected = assertIs<ResponseItem.Message>(event.toResponseHistoryItems().single())
            assertEquals(MessageRole.User, projected.role)
            assertEquals(ContentItem.InputText(prompt), projected.content.single())
        }
    }

    test("agent commit payloads and indexed ordinals round-trip cleanly") {
        val sampleArgs = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion(id = "q1", header = "H", question = "Continue?", isMultiSelect = true),
            ),
        )
        val sampleResponse = RequestUserInputResponse(
            answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
        )
        val samplePlan = UpdatePlanArgs("step", listOf(PlanItemArg("Do work", StepStatus.InProgress)))
        val commits: List<AgentCommit> = listOf(
            StableUserMessage(listOf(ContentItem.InputText("hi"))),
            StableAskUserEvent(askId = AskId(1), arguments = sampleArgs, response = sampleResponse),
            StableScheduleEvent(scheduleId = 9L, description = "nightly check"),
            StableScheduleEvent(scheduleId = 10L, description = "daily", message = "read inbox"),
            StableSubagentCreatedEvent(AgentId(17), "Reviewer", "Check history"),
            StableTerminalExitedEvent(sessionId = 4, name = "server", command = "./run.sh", exitCode = 0),
            StableAssistantMessage(listOf(ContentItem.OutputText("plan")), phase = MessagePhase.Commentary),
            StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
            StableAssistantMessage(listOf(ContentItem.OutputText("legacy")), phase = null),
            StableContextCompaction(encryptedContent = "compacted"),
            StableSummaryCompaction(summary = "Handed off summary", retainedItems = listOf(StableAcpPlanUpdate(samplePlan))),
            StablePlanUpdate(callId = "p1", arguments = samplePlan, result = StablePlanUpdateResult.Failure("interrupted")),
            StableAcpPlanUpdate(arguments = samplePlan),
            StableResume(),
            StableError(message = "connection lost", abortReason = TurnAbortReason.Interrupted, rawStopReason = "disconnected", modelVisible = true),
            StableReasoning(ResponseItem.Reasoning(ResponseItemId("r1"), emptyList())),
            StableAcpToolCall(
                toolCallId = "acp-1",
                title = "Read file",
                kind = "read",
                status = "completed",
                summary = "Read README.md",
                rawInput = buildJsonObject { put("path", "README.md") },
            ),
            StableFallbackJsonTool(
                callId = "fb-1",
                name = "legacy_tool",
                arguments = buildJsonObject { put("k", "v") },
                result = buildJsonObject { put("ok", true) },
                success = true,
            ),
            StableAwait(
                callId = "call_await",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(4)), name = "Wait for server exit"),
                result = StableAwaitEventResult.Output(AwaitEventOutput(Instant.parse("2026-11-15T10:00:00Z"))),
            ),
            KodexAgentSettings(
                cwd = AgentCwd("env-1", "."),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-5"))),
            ),
            LlmRequestMeta.Initialization(0),
            LlmRequestMeta.Usage(42, contextWindowTokens = 128_000),
            LlmRequestMeta.Response(42, elapsedNanoseconds = 10_000_000L, outputTokens = 6),
            UnstableSnapshot(
                listOf(
                    PendingPlanUpdate("c1", null, samplePlan),
                    PendingAcpToolCall("acp-2", "Run tests", status = "in_progress"),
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
                        deliveryMode = AskUserDeliveryMode.SynchronousCli,
                    ),
                ),
            ),
            StableContinuation(
                cursor = ContinuationCursor.Responses(
                    providerId = "test-provider",
                    model = OpenAiModelId("gpt-5"),
                    cwd = AgentCwd("env-1", "."),
                    turnState = "ts-1",
                    previousResponseId = "resp_1",
                ),
                revertClock = 1L,
            ),
            StableContinuation(
                cursor = ContinuationCursor.Acp(
                    clientConfigId = "acp-1",
                    cwd = AgentCwd("env-1", "."),
                    externalSessionId = "ext-1",
                ),
                revertClock = 2L,
            ),
            StableContinuationInvalid(reason = "switch_llm"),
            StableRetry(attempt = 2, message = "provider temporarily unavailable"),
            StableResponsesObservation(TokenCountDiagnostics(responses = ResponsesRequestDiagnostics(
                "sample", "example", "2026-12-16T00:00:00Z", 100, "Cancelled", emptyList(),
            ))),
            StableError(message = "retry budget exhausted"),
            StableMessageCommit(message = "Check storage\nRun the tests"),
        )
        for ((idx, commit) in commits.withIndex()) {
            val payload = commit.encodePayloadJson()
            assertEquals(commit, commit.commitType.decodePayloadJson(payload))
            val polymorphic = OpenAiJsonCodec.encodeToString(AgentCommit.serializer(), commit)
            assertEquals(commit, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), polymorphic))
            val indexed = IndexedAgentCommit(idx / 2, commit, ordinal = idx % 2)
            val wire = OpenAiJsonCodec.encodeToString(IndexedAgentCommit.serializer(), indexed)
            assertEquals(indexed, OpenAiJsonCodec.decodeFromString(IndexedAgentCommit.serializer(), wire))
        }
    }

    test("parseCommitTodo strictly rejects non-arrays, type coercion, unknown keys, NUL and multiple in_progress") {
        assertEquals(emptyList(), parseCommitTodo("[]"))
        val valid = parseCommitTodo("""[{"step":"Check","status":"completed"},{"step":"Check","status":"in_progress"}]""")
        assertEquals(
            listOf(PlanItemArg("Check", StepStatus.Completed), PlanItemArg("Check", StepStatus.InProgress)),
            valid,
        )
        for (bad in listOf(
            "",
            "   ",
            "null",
            """{"step":"a","status":"pending"}""",
            """["a"]""",
            """[{"step":123,"status":"pending"}]""",
            """[{"step":true,"status":"pending"}]""",
            """[{"step":"a","status":1}]""",
            """[{"step":"a","status":"done"}]""",
            """[{"step":"a","status":"pending","extra":"x"}]""",
            """[{"step":" ","status":"pending"}]""",
            """[{"step":"a\u0000b","status":"pending"}]""",
            """[{"step":"a","status":"in_progress"},{"step":"b","status":"in_progress"}]""",
        )) {
            assertFailsWith<IllegalArgumentException>("Expected failure for: $bad") { parseCommitTodo(bad) }
        }
    }
}
