package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpBridgeTurnDriverTest {
    @Test
    fun contextUsageNormalizesZeroSizeToNull() {
        assertNull(AcpContextUsage(used = 120L, size = 0L).normalizedContextWindowTokens())
        assertEquals(200_000L, AcpContextUsage(used = 120L, size = 200_000L).normalizedContextWindowTokens())
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(used = -1L, size = 100L) }
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(used = 1L, size = -1L) }
    }

    @Test
    fun formatSteerAsPromptPartsCoversUserMediaAskScheduleSubagentAndTerminalEvents() {
        val parts = formatSteerAsPromptParts(
            listOf(
                StableUserMessage(
                    listOf(
                        ContentItem.InputText("Hello ACP"),
                        ContentItem.InputImage("data:image/png;base64,iVBORw0KGgo="),
                    ),
                ),
                StableAskUserEvent(
                    askId = AskId(3),
                    arguments = RequestUserInputArgs(
                        listOf(RequestUserInputQuestion("q1", "Ship", "Ship now?")),
                    ),
                    response = RequestUserInputResponse(
                        mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                    ),
                ),
                StableScheduleEvent(scheduleId = 9L, description = "Run nightly check"),
                StableSubagentCompletedEvent(childAgentId = AgentId(12)),
                StableTerminalExitedEvent(sessionId = 4, name = "build", command = "gradle test", exitCode = 0),
                StableAgentMessage(
                    author = "/root",
                    recipient = "/root/child",
                    content = listOf(AgentMessageInputContent.InputText("Peer message")),
                ),
            ),
        )

        assertEquals(AcpPromptPart.Text("Hello ACP"), parts[0])
        assertEquals(AcpPromptPart.Image("image/png", "iVBORw0KGgo="), parts[1])
        assertTrue((parts[2] as AcpPromptPart.Text).text.contains("[User answered ask #3]"))
        assertTrue((parts[3] as AcpPromptPart.Text).text.contains("[Scheduled event #9]"))
        assertTrue((parts[4] as AcpPromptPart.Text).text.contains("12"))
        assertTrue((parts[5] as AcpPromptPart.Text).text.contains("Terminal #4 (build) exited with code 0"))
        assertEquals(AcpPromptPart.Text("Peer message"), parts[6])
    }

    @Test
    fun parsesNativeAskAndPlanPayloads() {
        val askObj = AcpContractJson.parseToJsonElement(
            """
            {
              "name": "ask_question",
              "args": {
                "questions": [
                  {
                    "id": "deploy",
                    "header": "Deploy",
                    "question": "Deploy to prod?",
                    "options": ["Yes", {"label": "No", "description": "Wait"}],
                    "is_multi_select": false
                  }
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject
        val askArgs = assertNotNull(askObj.toNativeAskArgs())
        assertEquals(1, askArgs.questions.size)
        assertEquals("deploy", askArgs.questions.single().id)
        assertEquals(listOf("Yes", "No"), askArgs.questions.single().options?.map { it.label })

        val planObj = AcpContractJson.parseToJsonElement(
            """
            {
              "explanation": "Rolling out tests",
              "entries": [
                {"content": "Step A", "status": "completed"},
                {"content": "Step B", "status": "in_progress"},
                {"content": "Step C", "status": "pending"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val plan = assertNotNull(planObj.toUpdatePlanArgs())
        assertEquals("Rolling out tests", plan.explanation)
        assertEquals(
            listOf(
                PlanItemArg("Step A", StepStatus.Completed),
                PlanItemArg("Step B", StepStatus.InProgress),
                PlanItemArg("Step C", StepStatus.Pending),
            ),
            plan.plan,
        )
    }

    @Test
    fun bridgeHandleReusesResumesDetectsExternalMissingAndBlocksAgyModeChange() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var failResumeNotFound = false
        var openedTransports = 0
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
                listOf(AcpEnvironmentDescriptor("env-1", "Dev", online = true, agyAcp = true, generation = 7L))

            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> {
                openedTransports++
                return 7L to HandleTestTransport(failResumeNotFound = failResumeNotFound)
            }
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        val config = service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = AgentId(1),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            val created = assertIs<AcpAttachResult.Created>(
                handle.ensureAttached(config, "/repo", expectedExternalSessionId = null, configOverrides = emptyMap()),
            )
            assertEquals("ext-created", created.externalSessionId)
            assertTrue(handle.isAttached)
            assertEquals(1, openedTransports)

            // Same external session id reuses the open bridge without opening a new transport.
            val reused = assertIs<AcpAttachResult.Reused>(
                handle.ensureAttached(config, "/repo", expectedExternalSessionId = "ext-created", configOverrides = emptyMap()),
            )
            assertEquals("ext-created", reused.externalSessionId)
            assertEquals(1, openedTransports)

            // agy blocks mutating `mode`.
            assertFailsWith<IllegalArgumentException> {
                handle.setConfigOption(config, "/repo", "ext-created", emptyMap(), "mode", "plan")
            }

            // Environment disconnect closes the matching attachment.
            handle.onEnvironmentDisconnected("env-1", generation = 7L)
            assertFalse(handle.isAttached)

            // Missing remote session maps cleanly to ExternalMissing.
            failResumeNotFound = true
            val missing = handle.ensureAttached(config, "/repo", expectedExternalSessionId = "ext-gone", configOverrides = emptyMap())
            assertEquals(AcpAttachResult.ExternalMissing, missing)
            assertFalse(handle.isAttached)
        } finally {
            handle.close()
        }
    }
}

private class HandleTestTransport(
    private val failResumeNotFound: Boolean,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    override val bridgeId: String = "handle-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        val id = message["id"] ?: return
        if (failResumeNotFound && (method == "session/resume" || method == "session/load")) {
            incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", -32004)
                            put("message", "Session not found")
                        },
                    )
                }.toString(),
            )
            return
        }
        val result: JsonObject = when (method) {
            "initialize" -> AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}""").jsonObject
            "session/new" -> AcpContractJson.parseToJsonElement("""{"sessionId":"ext-created","configOptions":[]}""").jsonObject
            "session/resume", "session/load" -> AcpContractJson.parseToJsonElement("""{"sessionId":"ext-created","configOptions":[]}""").jsonObject
            else -> buildJsonObject {}
        }
        incoming.send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }.toString(),
        )
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
