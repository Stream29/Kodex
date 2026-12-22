@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val agentCommitSerializationTest by testSuite {
    test("retained progress distinguishes plain notes from system notices without changing the observation track") {
        val plain = IndexEvent.NoSteer.ProgressNote("Note")
        val system = plain.copy(systemNotice = true)
        assertEquals("""{"type":"IndexEvent.NoSteer.ProgressNote","message":"Note"}""", plain.encodePayloadJson())
        assertEquals(
            """{"type":"IndexEvent.NoSteer.ProgressNote","message":"Note","system_notice":true}""",
            system.encodePayloadJson(),
        )
        assertEquals("[Progress Note] Note", plain.formatRetainedProgressNote())
        assertEquals(null, system.formatRetainedProgressNote())
        for (note in listOf(plain, system)) {
            assertEquals(note, note.commitType.decodePayloadJson(note.encodePayloadJson()))
            val serialized = OpenAiJsonCodec.encodeToString(CompactionRetainedItem.serializer(), note)
            assertEquals(note, OpenAiJsonCodec.decodeFromString(CompactionRetainedItem.serializer(), serialized))
            assertEquals(note, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), serialized))
            assertEquals(if (note.systemNotice) 0 else 1, note.toCompactionRetainedResponseHistoryItems().size)
        }
        assertTrue(system.systemNotice)
        assertFalse(plain.systemNotice)
    }

    test("v18 families and payloads agree, including snapshots and lifecycle records") {
        assertEquals(18, CommitType.entries.size)
        assertEquals(5, CommitType.IndexCommitTypes.size)
        assertEquals(4, CommitType.WorkCommitTypes.size)
        assertEquals(11, CommitType.StateHistoryCommitTypes.size)
        assertEquals(4, CommitType.NonMainTrackCommitTypes.size)
        assertEquals(14, CommitType.DisplayStreamInvalidatingTypes.size)
        for (type in CommitType.entries) {
            assertEquals(type, CommitType.fromWireName(type.wireName))
            assertEquals(JsonPrimitive(type.wireName), Json.encodeToJsonElement(CommitType.serializer(), type))
        }
        val records = listOf(
            StableUserMessage(emptyList()), IndexEvent.NoSteer.ProgressNote("note"),
            AssistantMessage.Commentary(emptyList()), AssistantMessage.Final(listOf(ContentItem.OutputText("ok"))),
            CompactionPoint.Summary("summary"), Continuation.Invalid("revert", 0L), Completed.Success,
            Completed.Failure("failure"), Resume(ResumeReason.Handoff), StableAcpToolCall("id", "title"),
            StableTerminalExitedEvent(37, "Run fixture", "fixture", 7), StableReasoning(ResponseItem.Reasoning()),
            UnknownWork(JsonObject(emptyMap())), KodexAgentSettings(cwd = AgentCwd("env", "/"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("client"))),
            Snapshot.PendingTools(emptyList()), Snapshot.AskUser(emptyList()), LlmRequestMeta.Usage(2L), StableRetry(1, "retry"),
        )
        assertEquals(CommitType.entries.toSet(), records.map { it.commitType }.toSet())
        for (record in records) {
            val payload = record.encodePayloadJson()
            val family = record.commitType.wireName
            val type = assertIs<JsonPrimitive>(Json.parseToJsonElement(payload).jsonObject["type"]).content
            assertTrue(type == family || type.startsWith("$family."))
            assertEquals(record, record.commitType.decodePayloadJson(payload))
        }
        assertEquals("""{"type":"Snapshot.PendingTools","items":[]}""", Snapshot.PendingTools(emptyList()).encodePayloadJson())
        assertEquals("""{"type":"Snapshot.AskUser","entries":[]}""", Snapshot.AskUser(emptyList()).encodePayloadJson())
        val unscopedRetry = StableRetry(1, "retry")
        assertEquals("""{"type":"Log.Other.Retry","attempt":1,"message":"retry"}""", unscopedRetry.encodePayloadJson())
        assertEquals(unscopedRetry, CommitType.LogOther.decodePayloadJson("""{"type":"Log.Other.Retry","attempt":1,"message":"retry"}"""))
        val scopedRetry = StableRetry(2, "interrupted", recoveryScope = "acp-prompt:7")
        assertEquals(
            """{"type":"Log.Other.Retry","attempt":2,"message":"interrupted","recovery_scope":"acp-prompt:7"}""",
            scopedRetry.encodePayloadJson(),
        )
        assertEquals(scopedRetry, CommitType.LogOther.decodePayloadJson(scopedRetry.encodePayloadJson()))
    }

    test("coordinates and explicit continuation compare both parts, including past Int capacity") {
        val head = Int.MAX_VALUE + 1L
        val cp = IndexedAgentCommit(head, CompactionPoint.Summary("summary"))
        val cursor = Continuation.Acp("client", AgentCwd("env", "/"), "session", head)
        val row = IndexedAgentCommit(head, cursor, partIndex = 1)
        assertEquals(cursor, row.activeContinuationAfter(cp.position))
        assertEquals(null, row.activeContinuationAfter(HistoryPosition(head, 2)))
        assertEquals(null, row.copy(commit = Continuation.Invalid()).activeContinuationAfter(cp.position))
        assertFailsWith<IllegalArgumentException> { row.copy(commitIndex = 0) }
        assertFailsWith<IllegalArgumentException> { row.copy(partIndex = -1) }
        val handoff = CompactionPoint.Handoff(head, 1)
        assertTrue(handoff.render(AgentId(2), 0).contains("--agent 2"))
        assertTrue(handoff.render(AgentId(3), 1).contains("--agent 3"))
    }

    test("only real NUL is replaced, including nested fields") {
        val text = "a\u0000b\\u0000"
        assertEquals("a\uFFFDb\\u0000", text.sanitizePostgresText())
        val record = StableUserMessage(listOf(ContentItem.InputText(text)))
        assertEquals(StableUserMessage(listOf(ContentItem.InputText(text.sanitizePostgresText()))),
            record.commitType.decodePayloadJson(record.encodePayloadJson()))
    }

    test("terminal work and steerable payloads require a nonblank single-line name") {
        val type = CommitType.WorkEvent
        val old = """{"type":"Work.Event.TerminalExited","session_id":37,"command":"fixture","exit_code":0"""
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
        assertEquals(false, type in CommitType.IndexCommitTypes)
        assertEquals(true, type in CommitType.WorkCommitTypes)
        assertEquals(emptySet(), CommitType.IndexCommitTypes.intersect(CommitType.WorkCommitTypes))
        assertEquals(true, CommitType.IndexEventSteer in CommitType.StateHistoryCommitTypes)
        assertEquals(true, CommitType.IndexEventNoSteer in CommitType.NonMainTrackCommitTypes)
        assertEquals(false, type in CommitType.NonMainTrackCommitTypes)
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
        assertEquals(null, assertIs<AgentRunnerSettings.Acp>(legacyAcp.runner).frozenDefaultModel)

        val frozenAcpSettings = KodexAgentSettings(
            cwd = AgentCwd("env-mac", "/repo"),
            runner = AgentRunnerSettings.Acp(
                providerConfig = AgentProviderConfig.Acp("agy-mac"),
                frozenDefaultModel = "gemini-4-neon",
            ),
        )
        val encodedFrozen = OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), frozenAcpSettings)
        assertEquals(
            JsonPrimitive("gemini-4-neon"),
            encodedFrozen.jsonObject.getValue("runner").jsonObject["frozenDefaultModel"],
        )
        assertEquals(frozenAcpSettings, OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), encodedFrozen))
        assertEquals(frozenAcpSettings, CommitType.SnapshotLlmSettings.decodePayloadJson(frozenAcpSettings.encodePayloadJson()))
        assertFalse("frozenDefaultModel" in acpRunner)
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
        val oldJson = """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}},"threadName":"old"}"""
        val legacy = CommitType.SnapshotLlmSettings.decodePayloadJson(oldJson) as KodexAgentSettings
        assertEquals("", legacy.name)
        assertEquals(
            "new",
            (CommitType.SnapshotLlmSettings.decodePayloadJson(
                """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"test-model"}},"name":"new","threadName":"old"}""",
            ) as KodexAgentSettings).name,
        )
        val named = legacy.copy(name = "canonical")
        val encoded = OpenAiJsonCodec.parseToJsonElement(named.encodePayloadJson()).jsonObject
        assertTrue("name" !in encoded)
        assertTrue("threadName" !in encoded)
        assertEquals(JsonPrimitive("canonical"), OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), named).jsonObject["name"])
        assertEquals("", OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), oldJson).name)
    }

    test("encodePayloadJsonElement matches encodePayloadJson and preserves settings codec rules") {
        fun containsJsonNull(element: JsonElement): Boolean = when (element) {
            JsonNull -> true
            is JsonPrimitive -> false
            is JsonArray -> element.any(::containsJsonNull)
            is JsonObject -> element.values.any(::containsJsonNull)
        }

        val settings = KodexAgentSettings(
            cwd = AgentCwd("env-mac", "/repo"),
            name = "Visible Title",
            runner = AgentRunnerSettings.Responses(
                providerConfig = AgentProviderConfig.Responses(
                    providerId = "provider-a",
                    model = OpenAiModelId("gpt-5"),
                ),
            ),
            previousWindowId = null,
            autoCompactionTokenLimit = null,
            goal = null,
        )
        val records = listOf(
            StableUserMessage(listOf(ContentItem.InputText("hello"))),
            IndexEvent.NoSteer.ProgressNote("note"),
            AssistantMessage.Commentary(listOf(ContentItem.OutputText("thinking"))),
            AssistantMessage.Final(listOf(ContentItem.OutputText("done"))),
            CompactionPoint.Summary("summary"),
            Continuation.Invalid("revert", 0L),
            Completed.Success,
            Completed.Failure("failure"),
            Resume(ResumeReason.Handoff),
            StableAcpToolCall("id", "title"),
            StableTerminalExitedEvent(37, "Run fixture", "fixture", 7),
            StableReasoning(ResponseItem.Reasoning()),
            UnknownWork(buildJsonObject { put("flag", true); put("count", 3) }),
            settings,
            Snapshot.PendingTools(emptyList()),
            Snapshot.AskUser(emptyList()),
            LlmRequestMeta.Usage(2L),
            StableRetry(1, "retry"),
        )
        for (record in records) {
            assertEquals(Json.parseToJsonElement(record.encodePayloadJson()), record.encodePayloadJsonElement())
        }

        val settingsObj = assertIs<JsonObject>(settings.encodePayloadJsonElement())
        assertEquals(JsonPrimitive("Snapshot.LlmSettings"), settingsObj["type"])
        assertFalse("name" in settingsObj)
        assertFalse("previousWindowId" in settingsObj)
        assertFalse("autoCompactionTokenLimit" in settingsObj)
        assertFalse("goal" in settingsObj)
        assertEquals(JsonPrimitive(0L), settingsObj["windowNumber"])
        assertEquals(JsonPrimitive(""), settingsObj["instructions"])
        assertEquals(JsonPrimitive("auto_approve"), settingsObj["subagentCreationMode"])
        val runnerObj = settingsObj.getValue("runner").jsonObject
        assertFalse("promptCacheKey" in runnerObj)
        assertFalse("installationId" in runnerObj)
        assertFalse("sessionId" in runnerObj)
        assertEquals(JsonPrimitive(false), runnerObj["parallelToolCalls"])
        val providerObj = runnerObj.getValue("providerConfig").jsonObject
        assertEquals(JsonPrimitive("medium"), providerObj["reasoningEffort"])
        assertEquals(JsonPrimitive("default"), providerObj["serviceTier"])
        assertFalse(containsJsonNull(settingsObj))
    }

    test("encodePayloadJsonElement sanitizes real NUL, preserves literal escape, and keeps key collision overwrite semantics") {
        val user = StableUserMessage(listOf(ContentItem.InputText("real\u0000nul and literal\\u0000")))
        val userElement = assertIs<JsonObject>(user.encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement(user.encodePayloadJson()), userElement)
        assertEquals(
            JsonPrimitive("real\uFFFDnul and literal\\u0000"),
            userElement.getValue("content").jsonArray.single().jsonObject["text"],
        )

        val nestedWork = UnknownWork(
            buildJsonObject {
                put("key\u0000real", "val\u0000real")
                put("key\\u0000literal", "val\\u0000literal")
                put(
                    "nested",
                    buildJsonObject {
                        put(
                            "inner\u0000k",
                            JsonArray(
                                listOf(
                                    JsonPrimitive("item\u0000a"),
                                    JsonPrimitive("item\\u0000b"),
                                    JsonPrimitive(42),
                                    JsonPrimitive(true),
                                ),
                            ),
                        )
                    },
                )
            },
        )
        val nestedElement = assertIs<JsonObject>(nestedWork.encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement(nestedWork.encodePayloadJson()), nestedElement)
        val nestedData = nestedElement.getValue("data").jsonObject
        assertFalse("key\u0000real" in nestedData)
        assertEquals(JsonPrimitive("val\uFFFDreal"), nestedData["key\uFFFDreal"])
        assertEquals(JsonPrimitive("val\\u0000literal"), nestedData["key\\u0000literal"])
        assertEquals(
            JsonArray(
                listOf(
                    JsonPrimitive("item\uFFFDa"),
                    JsonPrimitive("item\\u0000b"),
                    JsonPrimitive(42),
                    JsonPrimitive(true),
                ),
            ),
            nestedData.getValue("nested").jsonObject["inner\uFFFDk"],
        )

        val nulFirst = UnknownWork(
            buildJsonObject {
                put("a\u0000", "first")
                put("a\uFFFD", "second")
            },
        )
        val nulFirstElement = assertIs<JsonObject>(nulFirst.encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement(nulFirst.encodePayloadJson()), nulFirstElement)
        assertEquals(
            JsonObject(mapOf("a\uFFFD" to JsonPrimitive("second"))),
            nulFirstElement.getValue("data").jsonObject,
        )

        val replacementFirst = UnknownWork(
            buildJsonObject {
                put("a\uFFFD", "first")
                put("a\u0000", "second")
            },
        )
        val replacementFirstElement = assertIs<JsonObject>(replacementFirst.encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement(replacementFirst.encodePayloadJson()), replacementFirstElement)
        assertEquals(
            JsonObject(mapOf("a\uFFFD" to JsonPrimitive("second"))),
            replacementFirstElement.getValue("data").jsonObject,
        )

        val settingsWithNul = KodexAgentSettings(
            cwd = AgentCwd("env\u00001", "/repo/path\\u0000"),
            name = "ignored\u0000name",
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("client", mapOf("k\u0000" to "v\u0000"))),
            instructions = "inst\u0000\\u0000",
        )
        val settingsWithNulElement = assertIs<JsonObject>(settingsWithNul.encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement(settingsWithNul.encodePayloadJson()), settingsWithNulElement)
        assertFalse("name" in settingsWithNulElement)
        assertEquals(JsonPrimitive("inst\uFFFD\\u0000"), settingsWithNulElement["instructions"])
        assertEquals(JsonPrimitive("env\uFFFD1"), settingsWithNulElement.getValue("cwd").jsonObject["environmentId"])
        assertEquals(JsonPrimitive("/repo/path\\u0000"), settingsWithNulElement.getValue("cwd").jsonObject["path"])
        val overrides = settingsWithNulElement.getValue("runner").jsonObject
            .getValue("providerConfig").jsonObject
            .getValue("configOverrides").jsonObject
        assertEquals(JsonPrimitive("v\uFFFD"), overrides["k\uFFFD"])
    }

    test("schedule history projects the exact message or the legacy description") {
        val legacy = """{"type":"IndexEvent.Steer.Schedule","schedule_id":9,"description":"nightly check"}"""
        val current = """{"type":"IndexEvent.Steer.Schedule","schedule_id":9,"description":"nightly check","message":"  run\nnow  "}"""
        for ((raw, prompt) in listOf(legacy to "nightly check", current to "  run\nnow  ")) {
            val event = assertIs<StableScheduleEvent>(CommitType.IndexEventSteer.decodePayloadJson(raw))
            assertEquals(prompt, event.promptText)
            assertEquals(event, event.commitType.decodePayloadJson(event.encodePayloadJson()))
            val projected = assertIs<ResponseItem.Message>(event.toResponseHistoryItems().single())
            assertEquals(MessageRole.User, projected.role)
            assertEquals(ContentItem.InputText(prompt), projected.content.single())
        }
    }

    test("progressNoteProblem rejects blank, NUL and oversized messages") {
        assertEquals(null, progressNoteProblem("Note"))
        assertEquals(null, progressNoteProblem("a".repeat(64 * 1024)))
        assertTrue(progressNoteProblem("") != null)
        assertTrue(progressNoteProblem("   \t\n ") != null)
        assertTrue(progressNoteProblem("a\u0000b") != null)
        assertTrue(progressNoteProblem("a".repeat(64 * 1024 + 1)) != null)
    }
}
