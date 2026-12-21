@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentsession.AgentCommitPage
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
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

class CliAgentReadCommandTest {
    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private fun context(vararg args: String): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        return CliContext(
            CallerIdentity.OperatorBearer(credential),
            CliInvocation.Command(args.toList(), cwd = "/repo"),
        )
    }

    private suspend fun CliEngine.runEnvelope(vararg args: String): JsonObject {
        val result = assertIs<CliResult.Text>(execute(context(*args)))
        assertEquals(0, result.exitCode, result.body)
        val envelope = Json.parseToJsonElement(result.body).jsonObject
        assertEquals(JsonPrimitive(true), envelope["ok"])
        return envelope.getValue("result").jsonObject
    }

    private fun containsJsonNull(element: JsonElement): Boolean = when (element) {
        JsonNull -> true
        is JsonPrimitive -> false
        is JsonArray -> element.any(::containsJsonNull)
        is JsonObject -> element.values.any(::containsJsonNull)
    }

    @Test
    fun agentReadPreservesEncodedPayloadSemanticsHeadersAndPaginationAcrossMultipleParts() = runBlocking {
        val settingsCommit = KodexAgentSettings(
            cwd = AgentCwd("env-mac", "/repo"),
            name = "Hidden Title",
            runner = AgentRunnerSettings.Responses(
                providerConfig = AgentProviderConfig.Responses(
                    providerId = "provider-1",
                    model = OpenAiModelId("gpt-5"),
                ),
            ),
            previousWindowId = null,
            autoCompactionTokenLimit = null,
            goal = null,
        )
        val userCommit = StableUserMessage(
            content = listOf(ContentItem.InputText("hello\u0000world\\u0000")),
            authorAgentId = null,
            authorName = null,
        )
        val unknownWorkCommit = UnknownWork(
            buildJsonObject {
                put("outer\u0000key", "outer\u0000val")
                put("literal\\u0000key", "literal\\u0000val")
                put(
                    "nested",
                    buildJsonObject {
                        put("dup\u0000", "first")
                        put("dup\uFFFD", "second")
                        put(
                            "items",
                            JsonArray(
                                listOf(
                                    JsonPrimitive("x\u0000y"),
                                    JsonPrimitive("x\\u0000y"),
                                ),
                            ),
                        )
                    },
                )
            },
        )

        val group1Timestamp = Instant.fromEpochSeconds(1_700_000_005L)
        val group2Timestamp = Instant.fromEpochSeconds(1_700_000_006L)
        val group1 = listOf(
            IndexedAgentCommit(commitIndex = 5L, commit = settingsCommit, createdAt = group1Timestamp, partIndex = 0),
            IndexedAgentCommit(commitIndex = 5L, commit = userCommit, createdAt = group1Timestamp, partIndex = 1),
            IndexedAgentCommit(commitIndex = 5L, commit = unknownWorkCommit, createdAt = group1Timestamp, partIndex = 2),
        )
        val group2 = listOf(
            IndexedAgentCommit(
                commitIndex = 6L,
                commit = AssistantMessage.Final(listOf(ContentItem.OutputText("ok"))),
                createdAt = group2Timestamp,
                partIndex = 0,
            ),
        )
        val page = AgentCommitPage(
            head = TimelineHead(revertClock = RevertClock(3L), headIndex = 10L),
            range = 5L..6L,
            groups = listOf(group1, group2),
            hasMore = true,
        )

        var capturedAgentId: AgentId? = null
        var capturedTypes: Set<CommitType>? = null
        var capturedFrom: Long? = null
        var capturedTo: Long? = null
        var capturedFirst: Int? = null
        var capturedLast: Int? = null
        var capturedEpoch: RevertClock? = null

        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun readAgentCommits(
                    agentId: AgentId,
                    types: Set<CommitType>,
                    from: Long,
                    to: Long?,
                    first: Int?,
                    last: Int?,
                    expectedEpoch: RevertClock?,
                ): AgentCommitPage {
                    capturedAgentId = agentId
                    capturedTypes = types
                    capturedFrom = from
                    capturedTo = to
                    capturedFirst = first
                    capturedLast = last
                    capturedEpoch = expectedEpoch
                    return page
                }
            })
        })

        val result = engine.runEnvelope("agent", "read", "--agent", "42")

        assertEquals(AgentId(42), capturedAgentId)
        assertEquals(CommitType.entries.toSet(), capturedTypes)
        assertEquals(1L, capturedFrom)
        assertEquals(null, capturedTo)
        assertEquals(null, capturedFirst)
        assertEquals(null, capturedLast)
        assertEquals(null, capturedEpoch)

        assertEquals(JsonPrimitive(42), result["agent_id"])
        assertEquals(JsonPrimitive(3L), result["revert_clock"])
        assertEquals(JsonPrimitive(10L), result["head_index"])
        assertEquals(JsonPrimitive(5L), result["from"])
        assertEquals(JsonPrimitive(6L), result["to"])
        assertEquals(JsonPrimitive(true), result["has_more"])

        val actualGroups = result.getValue("groups").jsonArray
        assertEquals(page.groups.size, actualGroups.size)

        for ((groupIdx, expectedGroup) in page.groups.withIndex()) {
            val actualGroup = actualGroups[groupIdx].jsonObject
            assertEquals(JsonPrimitive(expectedGroup.first().commitIndex), actualGroup["commit_index"])
            assertEquals(JsonPrimitive(expectedGroup.first().createdAt.toString()), actualGroup["created_at"])

            val actualCommits = actualGroup.getValue("commits").jsonArray
            assertEquals(expectedGroup.size, actualCommits.size)

            for ((partIdx, expectedRow) in expectedGroup.withIndex()) {
                val actualRow = actualCommits[partIdx].jsonObject
                assertEquals(JsonPrimitive(expectedRow.partIndex), actualRow["part_index"])
                assertEquals(JsonPrimitive(expectedRow.commit.commitType.wireName), actualRow["commit_type"])
                val expectedPayloadJson = expectedRow.commit.encodePayloadJson()
                assertEquals(
                    Json.parseToJsonElement(expectedPayloadJson),
                    actualRow.getValue("payload"),
                )
            }
        }

        // Explicitly confirm OpenAiJsonCodec semantics survive final CliJson envelope serialization.
        val firstGroupCommits = actualGroups[0].jsonObject.getValue("commits").jsonArray

        val settingsPayload = firstGroupCommits[0].jsonObject.getValue("payload").jsonObject
        assertEquals(JsonPrimitive("Snapshot.LlmSettings"), settingsPayload["type"])
        assertFalse("name" in settingsPayload)
        assertFalse("previousWindowId" in settingsPayload)
        assertFalse("autoCompactionTokenLimit" in settingsPayload)
        assertFalse("goal" in settingsPayload)
        assertEquals(JsonPrimitive(0L), settingsPayload["windowNumber"])
        assertEquals(JsonPrimitive(""), settingsPayload["instructions"])
        assertEquals(JsonPrimitive("auto_approve"), settingsPayload["subagentCreationMode"])
        val runnerPayload = settingsPayload.getValue("runner").jsonObject
        assertFalse("promptCacheKey" in runnerPayload)
        assertFalse("installationId" in runnerPayload)
        assertFalse("sessionId" in runnerPayload)
        assertEquals(JsonPrimitive(false), runnerPayload["parallelToolCalls"])
        val providerPayload = runnerPayload.getValue("providerConfig").jsonObject
        assertEquals(JsonPrimitive("medium"), providerPayload["reasoningEffort"])
        assertEquals(JsonPrimitive("default"), providerPayload["serviceTier"])
        assertFalse(containsJsonNull(settingsPayload))

        val userPayload = firstGroupCommits[1].jsonObject.getValue("payload").jsonObject
        assertEquals(JsonPrimitive("IndexEvent.Steer.UserMessage"), userPayload["type"])
        assertFalse("author_agent_id" in userPayload)
        assertFalse("author_name" in userPayload)
        assertEquals(
            JsonPrimitive("hello\uFFFDworld\\u0000"),
            userPayload.getValue("content").jsonArray.single().jsonObject["text"],
        )

        val unknownWorkPayload = firstGroupCommits[2].jsonObject.getValue("payload").jsonObject
        assertEquals(JsonPrimitive("Work.Unknown"), unknownWorkPayload["type"])
        val unknownData = unknownWorkPayload.getValue("data").jsonObject
        assertFalse("outer\u0000key" in unknownData)
        assertEquals(JsonPrimitive("outer\uFFFDval"), unknownData["outer\uFFFDkey"])
        assertEquals(JsonPrimitive("literal\\u0000val"), unknownData["literal\\u0000key"])
        val nested = unknownData.getValue("nested").jsonObject
        assertEquals(setOf("dup\uFFFD", "items"), nested.keys)
        assertEquals(JsonPrimitive("second"), nested["dup\uFFFD"])
        assertEquals(
            JsonArray(listOf(JsonPrimitive("x\uFFFDy"), JsonPrimitive("x\\u0000y"))),
            nested["items"],
        )
    }
}
