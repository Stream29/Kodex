@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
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
    test("local window slots survive encoding without equating identical occurrences or bindings") {
        val user = StableUserMessage(listOf(ContentItem.InputText("x")), AgentId(1), "A")
        val ask = StableSubagentAskEvent(AgentId(2), AskId(3), RevertClock(0))
        val cwd = AgentCwd("env", "/")
        val prefix = listOf<CompactionRetainedItem>(
            user, AssistantMessage.Commentary(emptyList()), AssistantMessage.Final(emptyList()),
            ToolIntentTitle("sample"), ask, StableSubagentCompletedEvent(AgentId(2)), user,
        )
        val boundary = CompactionPoint.Handoff(9, 7)
        val active = listOf<AgentCommit>(user, ask, StableAcpToolCall("b", "x"), StableAcpToolCall("a", "y"))
        val state = CompactionWindowState(
            v = 1, anchor = 0,
            groups = listOf(
                CompactionGroup(0, 1, CompactionRole.Inbound, CompactionDelivery.Pending),
                CompactionGroup(2, 4, CompactionRole.Generation, CompactionDelivery.Unknown,
                    callIds = listOf("b", "a"), providerId = "original", requestedModel = "m"),
            ),
            privateBinding = CompactionPrivateBinding(
                protocol = "responses",
                providerId = "current",
                model = "n",
                cwd = cwd,
                generation = "epoch",
                agentId = AgentId(1),
                revertClock = 0L,
            ),
        )
        val point = CompactionPoint(prefix, boundary, active, state)
        val decoded = assertIs<CompactionPoint>(CommitType.CompactionPoint.decodePayloadJson(point.encodePayloadJson()))
        assertEquals(point, decoded)
        assertEquals(prefix, decoded.retainedItems)
        assertEquals(boundary, decoded.artifact)
        assertEquals(active, decoded.active)
        assertEquals(state, decoded.windowState)
        assertEquals(CompactionCut.Handoff(9, 7), decoded.cut)
        val historicalAsk = assertIs<ResponseItem.Message>(ask.toCompactionRetainedResponseHistoryItems().single())
        assertFalse(ask.askAddress in assertIs<ContentItem.InputText>(historicalAsk.content.single()).text)

        val artifactless = CompactionPoint(prefix, null, active, state)
        val decodedArtifactless = assertIs<CompactionPoint>(
            CommitType.CompactionPoint.decodePayloadJson(artifactless.encodePayloadJson()),
        )
        assertEquals(artifactless, decodedArtifactless)
        assertEquals(CompactionCut.None, decodedArtifactless.cut)
        assertFalse("artifact" in artifactless.encodePayloadJsonElement().jsonObject)

        assertFailsWith<IllegalArgumentException> {
            CompactionPoint(prefix, boundary, active, state.copy(anchor = 1))
        }
        assertFailsWith<IllegalArgumentException> {
            CompactionPoint(prefix, boundary, active, state.copy(anchor = prefix.size))
        }
    }

    test("window versions and slot coordinates reject malformed values rather than falling back to legacy") {
        val user = """{"type":"IndexEvent.Steer.UserMessage","content":[]}"""
        fun group(end: Int) = """{"first":0,"end":$end,"role":"inbound","status":"pending"}"""
        for (state in listOf(
            """{}""", """{"v":2}""", """{"v":1,"anchor":-1}""", """{"v":1,"anchor":0}""",
            """{"v":1,"groups":[${group(1)},${group(1)}]}""",
            """{"v":1,"groups":[${group(2)}]}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                CommitType.CompactionPoint.decodePayloadJson(
                    """{"type":"CompactionPoint.Window","retained_items":[],"active":[$user],"window_state":$state}""",
                )
            }
        }
        assertFailsWith<SerializationException> {
            CommitType.CompactionPoint.decodePayloadJson(
                """{"type":"CompactionPoint.Window","retained_items":[],"active":[$user]}""",
            )
        }
        for (retired in listOf(
            """{"type":"CompactionPoint.Native","encrypted_content":"opaque"}""",
            """{"type":"CompactionPoint.Summary","summary":"x"}""",
            """{"type":"CompactionPoint.Handoff","through_commit_index":3,"through_part_index":1}""",
            """{"type":"CompactionPoint.Pruned","items":[$user],"window_state":{"v":1}}""",
            """{"type":"CompactionPoint.Repaired","items":[$user]}""",
        )) {
            assertFailsWith<SerializationException> {
                CommitType.CompactionPoint.decodePayloadJson(retired)
            }
        }
        val nested = CompactionPoint(emptyList(), CompactionPoint.Summary("x"), emptyList(), CompactionWindowState(v = 1))
        assertFailsWith<IllegalArgumentException> {
            CompactionPoint(emptyList(), null, listOf(nested), CompactionWindowState(v = 1))
        }
    }

    test("retained progress distinguishes plain notes from system notices without changing the observation track") {
        val plain = IndexEvent.NoSteer.ProgressNote("Note")
        val system = plain.copy(systemNotice = true)
        assertEquals(Json.parseToJsonElement("""{"type":"IndexEvent.NoSteer.ProgressNote","message":"Note"}"""), plain.encodePayloadJsonElement())
        assertEquals(
            Json.parseToJsonElement("""{"type":"IndexEvent.NoSteer.ProgressNote","message":"Note","system_notice":true}"""),
            system.encodePayloadJsonElement(),
        )
        assertTrue(plain.formatRetainedProgressNote() != null)
        assertEquals(null, system.formatRetainedProgressNote())
        for (note in listOf(plain, system)) {
            assertEquals(note, note.commitType.decodePayloadJson(note.encodePayloadJson()))
            val serialized = OpenAiJsonCodec.encodeToString(CompactionRetainedItem.serializer(), note)
            assertEquals(note, OpenAiJsonCodec.decodeFromString(CompactionRetainedItem.serializer(), serialized))
            assertEquals(note, OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), serialized))
            assertEquals(if (note.systemNotice) 0 else 1, note.toCompactionRetainedResponseHistoryItems().size)
        }
    }

    test("commit families and payloads agree, including snapshots and lifecycle records") {
        assertEquals(
            CommitType.IndexCommitTypes - CommitType.NonMainTrackCommitTypes - CommitType.CompactionPoint +
                CommitType.WorkCommitTypes + CommitType.entries.filter { it.isLifecycleDecision },
            CommitType.StateHistoryCommitTypes,
        )
        assertFalse(CommitType.CompactionPoint in CommitType.StateHistoryCommitTypes)
        assertTrue(CommitType.CompactionPoint in CommitType.IndexCommitTypes)
        assertTrue(CommitType.CompactionPoint in CommitType.DisplayStreamInvalidatingTypes)
        assertEquals(CommitType.entries.toSet(), CommitType.DisplayStreamInvalidatingTypes + CommitType.NonMainTrackCommitTypes)
        assertTrue(CommitType.DisplayStreamInvalidatingTypes.intersect(CommitType.NonMainTrackCommitTypes).isEmpty())
        for (type in CommitType.entries) {
            assertEquals(type, CommitType.fromWireName(type.wireName))
            assertEquals(JsonPrimitive(type.wireName), Json.encodeToJsonElement(CommitType.serializer(), type))
        }
        val records = listOf(
            StableUserMessage(emptyList()), IndexEvent.NoSteer.ProgressNote("note"),
            AssistantMessage.Commentary(emptyList()), AssistantMessage.Final(listOf(ContentItem.OutputText("ok"))),
            CompactionPoint(emptyList(), CompactionPoint.Summary("summary"), emptyList(), CompactionWindowState(v = 1)),
            Continuation.Invalid("revert"), Completed.Success,
            Completed.Failure("failure"), Resume(ResumeReason.Handoff), StableAcpToolCall("id", "title"),
            StableScriptRunExitedEvent(37, "Run fixture", "fixture", 7), StableReasoning(ResponseItem.Reasoning()),
            UnknownWork(JsonObject(emptyMap())), KodexAgentSettings(cwd = AgentCwd("env", "/"),
                runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", emptyMap()))),
            Snapshot.PendingTools(emptyList()), Snapshot.AskUser(emptyList()), LlmRequestMeta.Usage(2L), StableRetry(1, "retry"),
        )
        for (record in records) {
            val payload = record.encodePayloadJson()
            val family = record.commitType.wireName
            val type = assertIs<JsonPrimitive>(Json.parseToJsonElement(payload).jsonObject["type"]).content
            assertTrue(type == family || type.startsWith("$family."))
            assertEquals(record, record.commitType.decodePayloadJson(payload))
        }
        assertEquals(Json.parseToJsonElement("""{"type":"Snapshot.PendingTools","items":[]}"""), Snapshot.PendingTools(emptyList()).encodePayloadJsonElement())
        assertEquals(Json.parseToJsonElement("""{"type":"Snapshot.AskUser","entries":[]}"""), Snapshot.AskUser(emptyList()).encodePayloadJsonElement())
        val unscopedRetry = StableRetry(1, "retry")
        val legacyRetry = """{"type":"Log.Other.Retry","attempt":1,"message":"retry"}"""
        assertEquals(Json.parseToJsonElement(legacyRetry), unscopedRetry.encodePayloadJsonElement())
        assertEquals(unscopedRetry, CommitType.LogOther.decodePayloadJson(legacyRetry))
        val scopedRetry = StableRetry(2, "interrupted", recoveryScope = "acp-prompt:7")
        assertEquals(
            Json.parseToJsonElement("""{"type":"Log.Other.Retry","attempt":2,"message":"interrupted","recovery_scope":"acp-prompt:7"}"""),
            scopedRetry.encodePayloadJsonElement(),
        )
        assertEquals(scopedRetry, CommitType.LogOther.decodePayloadJson(scopedRetry.encodePayloadJson()))
    }

    test("coordinates and explicit continuation compare both parts, including past Int capacity") {
        val head = Int.MAX_VALUE + 1L
        val cp = IndexedAgentCommit(
            head,
            CompactionPoint(emptyList(), CompactionPoint.Summary("summary"), emptyList(), CompactionWindowState(v = 1)),
        )
        val cursor = Continuation.Gemini("interaction-1", "provider-1:gemini-2.5-pro", "sha256:digest")
        val row = IndexedAgentCommit(head, cursor, partIndex = 1)
        assertEquals(cursor, row.activeContinuationAfter(null))
        assertEquals(cursor, row.activeContinuationAfter(cp.position))
        assertEquals(null, row.activeContinuationAfter(row.position))
        assertEquals(null, row.activeContinuationAfter(HistoryPosition(head, 2)))
        assertEquals(null, row.copy(commit = Continuation.Invalid()).activeContinuationAfter(cp.position))
        assertFailsWith<IllegalArgumentException> { row.copy(commitIndex = 0) }
        assertFailsWith<IllegalArgumentException> { row.copy(partIndex = -1) }
    }

    test("only real NUL is replaced, including nested fields") {
        val text = "a\u0000b\\u0000"
        assertEquals("a\uFFFDb\\u0000", text.sanitizePostgresText())
        val record = StableUserMessage(listOf(ContentItem.InputText(text)))
        assertEquals(StableUserMessage(listOf(ContentItem.InputText("a\uFFFDb\\u0000"))),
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
        val terminal = StableScriptRunExitedEvent(37, name = "Run fixture", command = "fixture", exitCode = 0)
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
                runner = AgentRunnerSettings.fresh(LlmConfig.Codex("test-provider", OpenAiModelId("test-model"), ReasoningEffort.Medium)),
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
            runner = AgentRunnerSettings.fresh(LlmConfig.Acp("agy-mac", mapOf("model" to "claude"))),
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
                providerConfig = Recorded.Current(LlmConfig.Acp("agy-mac", emptyMap())),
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

    test("old columns and untagged inner configs agree without resolving the provider or reviving a session limit") {
        val model = OpenAiModelId("fixture-model")
        val id = "deleted-provider"
        val compact = """"providerId":"$id","model":"fixture-model""""
        val medium = Recorded.Legacy(FixedLegacyResponses(id, model, ReasoningEffort.Medium, null))
        val cases = listOf<Triple<String, String, RecordedLlmConfig>>(
            Triple("responses", compact, medium),
            Triple("responses", """$compact,"reasoningEffort":"medium","serviceTier":"default"""", medium),
            Triple(
                "responses", """$compact,"reasoningEffort":"high","serviceTier":"priority"""",
                Recorded.Legacy(FixedLegacyResponses(id, model, ReasoningEffort.High, ServiceTier.Fast)),
            ),
            Triple(
                "responses", """$compact,"reasoningEffort":"custom","serviceTier":"flex"""",
                Recorded.Legacy(FixedLegacyResponses(id, model, ReasoningEffort.Custom("custom"), ServiceTier.Flex)),
            ),
            Triple(
                "gemini_interactions", """$compact,"reasoningEffort":"low"""",
                Recorded.Current(LlmConfig.Gemini(id, model, ReasoningEffort.Low)),
            ),
            Triple("acp", """"clientConfigId":"client"""", Recorded.Current(LlmConfig.Acp("client", emptyMap()))),
            Triple(
                "acp", """"clientConfigId":"client","configOverrides":{"mode":"plan"}""",
                Recorded.Current(LlmConfig.Acp("client", mapOf("mode" to "plan"))),
            ),
        )
        for ((kind, fields, expected) in cases) {
            val column = OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, """{"type":"$kind",$fields}""")
            assertEquals(expected, column)
            val written = OpenAiJsonCodec.encodeToJsonElement(RecordedLlmConfigSerializer, column)
            assertEquals(column, Json.decodeFromJsonElement(RecordedLlmConfigSerializer, written))
            val settingsByLimit = listOf("", "null", "50000", "300000").map { limit ->
                val extra = when (limit) {
                    "" -> ""
                    "null" -> ""","autoCompactionTokenLimit":null,"previousWindowId":null,"goal":null"""
                    else -> ""","autoCompactionTokenLimit":$limit"""
                }
                val source = """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env","path":"."},"runner":{"type":"$kind","providerConfig":{$fields}}$extra}"""
                val settings = assertIs<KodexAgentSettings>(CommitType.SnapshotLlmSettings.decodePayloadJson(source, Json))
                assertEquals(expected, settings.runner.providerConfig)
                if (expected is Recorded.Legacy) {
                    assertEquals(expected.value.effort, assertIs<AgentRunnerSettings.Responses>(settings.runner).reasoning.effort)
                }
                val encoded = settings.encodePayloadJsonElement().jsonObject
                assertFalse("autoCompactionTokenLimit" in encoded)
                val inner = encoded.getValue("runner").jsonObject.getValue("providerConfig").jsonObject
                assertEquals(written.jsonObject - "type", inner)
                assertFalse("family" in inner)
                assertEquals(settings, CommitType.SnapshotLlmSettings.decodePayloadJson(encoded.toString()))
                settings
            }
            assertEquals(1, settingsByLimit.distinct().size)
        }
        val nullFields = """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env","path":"."},"runner":{"type":"responses","providerConfig":{$compact,"reasoningEffort":"medium","serviceTier":"default"},"text":{"format":null},"promptCacheKey":null,"installationId":null,"sessionId":null},"previousWindowId":null,"autoCompactionTokenLimit":null,"goal":null}"""
        val baseline = """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env","path":"."},"runner":{"type":"responses","providerConfig":{$compact,"reasoningEffort":"medium","serviceTier":"default"}}}"""
        assertEquals(
            CommitType.SnapshotLlmSettings.decodePayloadJson(baseline, Json),
            CommitType.SnapshotLlmSettings.decodePayloadJson(nullFields, Json),
        )
        val compactColumn = OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, """{"type":"responses",$compact}""")
        assertEquals(compactColumn, Json.decodeFromString(RecordedLlmConfigSerializer, Json.encodeToString(RecordedLlmConfigSerializer, compactColumn)))
    }

    test("current selections round trip through their exact runner and column family") {
        val model = OpenAiModelId("fixture")
        val codex = LlmConfig.Codex("p", model, ReasoningEffort.High)
        val configs = listOf(
            Triple(codex, "responses", "codex"),
            Triple(codex.copy(tier = ServiceTier.Fast), "responses", "codex"),
            Triple(codex.copy(tier = ServiceTier.Flex), "responses", "codex"),
            Triple(codex.copy(tier = ServiceTier.Ultrafast), "responses", "codex"),
            Triple(LlmConfig.DeepSeek("p", model, ReasoningEffort.Low), "responses", "deepseek"),
            Triple(LlmConfig.Gemini("p", model), "gemini_interactions", null),
            Triple(LlmConfig.Acp("client", mapOf("mode" to "plan")), "acp", null),
        )
        for ((config, kind, family) in configs) {
            val settings = KodexAgentSettings(cwd = AgentCwd("env", "."), runner = AgentRunnerSettings.fresh(config))
            val recorded = settings.runner.providerConfig
            assertEquals(Recorded.Current(config), recorded)
            assertEquals(kind, settings.runner.wireKind)
            if (config is LlmConfig.Responses) {
                assertEquals(config.effort, assertIs<AgentRunnerSettings.Responses>(settings.runner).reasoning.effort)
            }
            for (codec in listOf(OpenAiJsonCodec, Json(OpenAiJsonCodec) { encodeDefaults = false })) {
                val column = codec.encodeToJsonElement(RecordedLlmConfigSerializer, recorded).jsonObject
                assertEquals(JsonPrimitive(kind), column["type"])
                assertEquals(family?.let { JsonPrimitive(it) }, column["family"])
                if (config is LlmConfig.Structured) assertEquals(JsonPrimitive("p"), column["providerId"])
                if (config is LlmConfig.Acp) assertEquals(JsonPrimitive("client"), column["clientConfigId"])
                val tier = when ((config as? LlmConfig.Codex)?.tier) {
                    null -> null
                    ServiceTier.Fast -> "priority"
                    ServiceTier.Flex -> "flex"
                    ServiceTier.Ultrafast -> "ultrafast"
                }
                assertEquals(tier?.let { JsonPrimitive(it) }, column["tier"])
                assertEquals(recorded, codec.decodeFromJsonElement(RecordedLlmConfigSerializer, column))
                val snapshot = settings.encodePayloadJsonElement(codec).jsonObject
                assertEquals(column - "type", snapshot.getValue("runner").jsonObject.getValue("providerConfig").jsonObject)
                assertEquals(settings, CommitType.SnapshotLlmSettings.decodePayloadJson(snapshot.toString(), codec))
            }
        }
    }

    test("recorded projections preserve the current or fixed historical branch") {
        val model = OpenAiModelId("model")
        val serializer = Recorded.serializer(LlmConfig.serializer(), FixedLegacyResponses.serializer())
        for (record in listOf<RecordedLlmConfig>(
            Recorded.Current(LlmConfig.DeepSeek("p", model, ReasoningEffort.High)),
            Recorded.Legacy(FixedLegacyResponses("p", model, ReasoningEffort.High, null)),
        )) {
            assertEquals(record, Json.decodeFromString(serializer, Json.encodeToString(serializer, record)))
        }
    }

    test("invalid current tags and setting choices cannot fall back to fixed history") {
        val base = """"providerId":"p","model":"m""""
        for (invalid in listOf(
            """"family":null""",
            """"family":"unknown"""",
            """"family":"codex"""",
            """"family":"codex","effort":"custom"""",
            """"family":"codex","effort":"high","tier":"default"""",
            """"family":"codex","effort":"high","reasoningEffort":"high"""",
            """"family":"deepseek","effort":"high","tier":"priority"""",
            """"family":"deepseek","effort":"high","tier":null""",
            """"family":"gemini_interactions"""",
            """"family":"acp"""",
            """"effort":"high"""",
            """"tier":"priority"""",
            """"serviceTier":"unknown"""",
            """"reasoningEffort":{"type":"default"}""",
            """"serviceTier":{"type":"unset"}""",
        )) {
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, """{"type":"responses",$base,$invalid}""")
            }
        }
        for (invalidColumn in listOf(
            """{$base}""",
            """"responses"""",
            """[]""",
            """null""",
            """{"type":"current","value":{"type":"codex",$base,"effort":"high"}}""",
            """{"type":"legacy","value":{$base}}""",
            """{"type":"codex",$base,"effort":"high"}""",
            """{"type":"gemini_interactions",$base,"reasoningEffort":"custom"}""",
            """{"type":"gemini_interactions",$base,"reasoningEffort":"low","thinkingLevel":"high"}""",
            """{"type":"gemini_interactions",$base,"family":"gemini_interactions"}""",
            """{"type":"acp","clientConfigId":"a","configOverrides":{"k":"v"},"overrides":{}}""",
            """{"type":"acp","clientConfigId":"a","overrides":null}""",
        )) {
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, invalidColumn)
            }
        }
        assertFailsWith<SerializationException> {
            OpenAiJsonCodec.decodeFromString(AgentRunnerSettings.serializer(), """{"type":"responses","providerConfig":{"type":"gemini_interactions",$base}}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(LlmConfig.Structured.serializer(), """{"type":"acp","clientConfigId":"a","overrides":{}}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(LlmConfig.serializer(), """{"type":"responses",$base}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(LlmConfig.serializer(), """{"type":"codex",$base,"effort":"high","tier":"default"}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(LlmConfig.serializer(), """{"type":"acp","clientConfigId":"a"}""")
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
            runner = AgentRunnerSettings.fresh(LlmConfig.Codex("provider-a", OpenAiModelId("gpt-5"), ReasoningEffort.Medium)),
            previousWindowId = null,
            goal = null,
        )
        val records = listOf(
            StableUserMessage(listOf(ContentItem.InputText("hello"))),
            IndexEvent.NoSteer.ProgressNote("note"),
            AssistantMessage.Commentary(listOf(ContentItem.OutputText("thinking"))),
            AssistantMessage.Final(listOf(ContentItem.OutputText("done"))),
            CompactionPoint(emptyList(), CompactionPoint.Summary("summary"), emptyList(), CompactionWindowState(v = 1)),
            Continuation.Invalid("revert"),
            Completed.Success,
            Completed.Failure("failure"),
            Resume(ResumeReason.Handoff),
            StableAcpToolCall("id", "title"),
            StableScriptRunExitedEvent(37, "Run fixture", "fixture", 7),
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
        assertFalse("privateInvalidThrough" in settingsObj)
        val bounded = settings.copy(name = "", privateInvalidThrough = HistoryPosition(3, 1))
        assertEquals(bounded, CommitType.SnapshotLlmSettings.decodePayloadJson(bounded.encodePayloadJson()))
        assertFalse("goal" in settingsObj)
        assertEquals(JsonPrimitive(0L), settingsObj["windowNumber"])
        assertEquals(JsonPrimitive(""), settingsObj["instructions"])
        assertEquals(JsonPrimitive("auto_approve"), settingsObj["subagentCreationMode"])
        val runnerObj = settingsObj.getValue("runner").jsonObject
        assertFalse("promptCacheKey" in runnerObj)
        assertFalse("installationId" in runnerObj)
        assertFalse("sessionId" in runnerObj)
        assertFalse("parallelToolCalls" in runnerObj)
        assertEquals(JsonPrimitive(true), runnerObj["allowParallelToolCalls"])
        val providerObj = runnerObj.getValue("providerConfig").jsonObject
        assertEquals(JsonPrimitive("codex"), providerObj["family"])
        assertEquals(JsonPrimitive("medium"), providerObj["effort"])
        assertFalse("tier" in providerObj)
        assertFalse(containsJsonNull(settingsObj))
    }

    test("encodePayloadJsonElement sanitizes real NUL, preserves literal escape, and keeps key collision overwrite semantics") {
        val user = StableUserMessage(listOf(ContentItem.InputText("real\u0000nul and literal\\u0000")))
        val userElement = assertIs<JsonObject>(user.encodePayloadJsonElement())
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
        assertEquals(
            JsonObject(mapOf("a\uFFFD" to JsonPrimitive("second"))),
            replacementFirstElement.getValue("data").jsonObject,
        )

        val settingsWithNul = KodexAgentSettings(
            cwd = AgentCwd("env\u00001", "/repo/path\\u0000"),
            name = "ignored\u0000name",
            runner = AgentRunnerSettings.fresh(LlmConfig.Acp("client", mapOf("k\u0000" to "v\u0000"))),
            instructions = "inst\u0000\\u0000",
        )
        val settingsWithNulElement = assertIs<JsonObject>(settingsWithNul.encodePayloadJsonElement())
        assertFalse("name" in settingsWithNulElement)
        assertEquals(JsonPrimitive("inst\uFFFD\\u0000"), settingsWithNulElement["instructions"])
        assertEquals(JsonPrimitive("env\uFFFD1"), settingsWithNulElement.getValue("cwd").jsonObject["environmentId"])
        assertEquals(JsonPrimitive("/repo/path\\u0000"), settingsWithNulElement.getValue("cwd").jsonObject["path"])
        val overrides = settingsWithNulElement.getValue("runner").jsonObject
            .getValue("providerConfig").jsonObject
            .getValue("overrides").jsonObject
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

    test("responses settings decode missing and legacy parallelToolCalls as true while writing only allowParallelToolCalls") {
        val model = OpenAiModelId("gpt-5")
        val samples = listOf<Pair<String, Recorded<LlmConfig.Responses, FixedLegacyResponses>>>(
            """{"family":"codex","providerId":"p-codex","model":"gpt-5","effort":"medium"}""" to
                Recorded.Current(LlmConfig.Codex("p-codex", model, ReasoningEffort.Medium)),
            """{"family":"deepseek","providerId":"p-ds","model":"deepseek-flash","effort":"high"}""" to
                Recorded.Current(LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)),
            """{"providerId":"p-legacy","model":"gpt-5","reasoningEffort":"high","serviceTier":"priority"}""" to
                Recorded.Legacy(FixedLegacyResponses("p-legacy", model, ReasoningEffort.High, ServiceTier.Fast)),
        )
        for ((providerJson, expectedProvider) in samples) {
            for ((extraRunnerField, expectedParallel) in listOf(
                "" to true,
                ""","parallelToolCalls":false""" to true,
                ""","parallelToolCalls":true""" to true,
                ""","allowParallelToolCalls":true""" to true,
                ""","allowParallelToolCalls":false""" to false,
            )) {
                val raw = """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"/repo"},"runner":{"type":"responses","providerConfig":$providerJson$extraRunnerField}}"""
                val fromCommit = assertIs<KodexAgentSettings>(CommitType.SnapshotLlmSettings.decodePayloadJson(raw))
                val fromDirect = OpenAiJsonCodec.decodeFromString(KodexAgentSettings.serializer(), raw)
                assertEquals(fromCommit, fromDirect)
                val runner = assertIs<AgentRunnerSettings.Responses>(fromCommit.runner)
                assertEquals(expectedProvider, runner.providerConfig)
                assertEquals(expectedParallel, runner.parallelToolCalls)

                val payloadObj = fromCommit.encodePayloadJsonElement().jsonObject
                val payloadRunner = payloadObj.getValue("runner").jsonObject
                assertFalse("parallelToolCalls" in payloadRunner)
                assertEquals(JsonPrimitive(expectedParallel), payloadRunner["allowParallelToolCalls"])
                assertEquals(fromCommit, CommitType.SnapshotLlmSettings.decodePayloadJson(fromCommit.encodePayloadJson()))

                val directObj = OpenAiJsonCodec.encodeToJsonElement(KodexAgentSettings.serializer(), fromDirect).jsonObject
                val directRunner = directObj.getValue("runner").jsonObject
                assertFalse("parallelToolCalls" in directRunner)
                assertEquals(JsonPrimitive(expectedParallel), directRunner["allowParallelToolCalls"])
                assertEquals(fromDirect, OpenAiJsonCodec.decodeFromJsonElement(KodexAgentSettings.serializer(), directObj))
            }
        }
        val freshCodex = assertIs<AgentRunnerSettings.Responses>(
            AgentRunnerSettings.fresh(LlmConfig.Codex("p-codex", model, ReasoningEffort.Medium)),
        )
        val freshDeepSeek = assertIs<AgentRunnerSettings.Responses>(
            AgentRunnerSettings.fresh(LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)),
        )
        assertTrue(freshCodex.parallelToolCalls)
        assertTrue(freshDeepSeek.parallelToolCalls)
    }
}
