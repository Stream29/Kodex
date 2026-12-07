package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AcpV1BridgeSystemPromptTest {
    @Test
    fun standardAppendTakesPrecedenceOverAntigravity() = runTest {
        val wire = PromptTransport(parse("""
            {"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"modes":["append"]}}},
             "_meta":{"antigravity":{"systemPrompt":{"append":true}}}}
        """))
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            bridge.newSession("/repo", "Kodex guide")
            repeat(2) { bridge.resumeSession("ext", "/repo", "Kodex guide") }
        }
        val append = """"systemPrompt":{"mode":"append","content":[{"type":"text","text":"Kodex guide"}]}"""
        assertEquals(listOf(
            "initialize", "session/new", "session/resume", "session/resume",
        ), wire.calls.map { it.first })
        assertEquals(parse("""{"cwd":"/repo","mcpServers":[],$append}"""), wire.calls[1].second)
        repeat(2) { index ->
            assertEquals(parse("""{"sessionId":"ext","cwd":"/repo","mcpServers":[],$append}"""), wire.calls[index + 2].second)
        }
    }

    @Test
    fun antigravityAppendIsSentAsMetaOnNewAndResume() = runTest {
        val wire = PromptTransport(parse("""{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}"""))
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            bridge.newSession("/repo", "Kodex guide")
            bridge.resumeSession("ext", "/repo", "Kodex guide")
        }
        val append = """"_meta":{"antigravity":{"systemPrompt":{"append":"Kodex guide"}}}"""
        assertEquals(parse("""{"cwd":"/repo","mcpServers":[],$append}"""), wire.calls[1].second)
        assertEquals(parse("""{"sessionId":"ext","cwd":"/repo","mcpServers":[],$append}"""), wire.calls[2].second)
    }

    @Test
    fun unsupportedOrOmittedPromptSendsOnlyBaseParams() = runTest {
        for ((capabilities, text) in listOf(
            """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"modes":["replace"]}}},
                "_meta":{"antigravity":{"systemPrompt":{"append":false}}}}""" to "Kodex guide",
            """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""" to null,
        )) {
            val wire = PromptTransport(parse(capabilities))
            AcpV1Bridge(backgroundScope, wire).use { bridge ->
                bridge.newSession("/repo", text)
                bridge.resumeSession("ext", "/repo", text)
            }
            assertEquals(parse("""{"cwd":"/repo","mcpServers":[]}"""), wire.calls[1].second)
            assertEquals(parse("""{"sessionId":"ext","cwd":"/repo","mcpServers":[]}"""), wire.calls[2].second)
        }
    }

    @Test
    fun retriesRejectedAppendOnceOnResumeOrLoad() = runTest {
        for (restoreMethod in listOf("session/resume", "session/load")) {
            val wire = PromptTransport(parse("""{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""")) { method, params ->
                when {
                    method == "session/resume" && restoreMethod == "session/load" -> -32601
                    method == restoreMethod && "systemPrompt" in params -> -32602
                    else -> null
                }
            }
            AcpV1Bridge(backgroundScope, wire).use { bridge ->
                assertEquals("ext", bridge.resumeSession("ext", "/repo", "Kodex guide").externalSessionId)
            }
            val expected = if (restoreMethod == "session/load") {
                listOf("session/resume", "session/load", "session/load")
            } else {
                listOf("session/resume", "session/resume")
            }
            assertEquals(listOf("initialize") + expected, wire.calls.map { it.first })
            assertEquals(listOf(true, false), wire.calls.takeLast(2).map { "systemPrompt" in it.second })
        }
    }

    @Test
    fun doesNotReintroduceRejectedAppendWhenFallingBackToLoad() = runTest {
        val wire = PromptTransport(parse("""{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}""")) { method, params ->
            when {
                method != "session/resume" -> null
                "_meta" in params -> -32602
                else -> -32601
            }
        }
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            bridge.resumeSession("ext", "/repo", "Kodex guide")
        }
        assertEquals(listOf("initialize", "session/resume", "session/resume", "session/load"), wire.calls.map { it.first })
        assertEquals(listOf(true, false, false), wire.calls.drop(1).map { "_meta" in it.second })
    }

    @Test
    fun renderedAcpPromptSharesCliButNeverAdvertisesBuiltInTools() {
        val prompt = renderAcpSystemPromptAppend()
        assertEquals(renderSharedKodexCliInstructions() + "\n\n" + renderAcpSessionRuntimeInstructions(), prompt)
        val runtime = prompt.substringAfter("<acp_session_runtime_instructions>", "").substringBefore("</acp_session_runtime_instructions>")
        for (text in listOf(
            "local CLI login", "KODEX_ACP_SESSION_ID", "KODEX_BACKEND_URL",
            "Environments & terminals:", "kodex environment list", "kodex terminal spawn --env",
            "MCP & cloud tools:", "kodex tool list", "kodex search", "kodex image",
            "Session, ask & schedules:", "kodex acp", "kodex ask create --wait", "kodex schedule",
            "Multi-session & events:", "kodex session", "kodex agent", "kodex event await",
        )) {
            assertContains(runtime, text)
        }
        for (text in listOf("Kodex-managed environment", "session-scoped credentials", "KODEX_BACKEND_TOKEN")) {
            assertFalse(text in runtime, text)
        }
        for (text in listOf("await_event", "set_cwd", "read_media", "exec_command", "KODEX_AGENT_ID", "kodex agent complete", "kodex agent spawn", "kodex terminal await")) {
            assertFalse(text in prompt, text)
        }
    }
}

private fun parse(json: String): JsonObject = AcpContractJson.parseToJsonElement(json).jsonObject

private class PromptTransport(
    private val initializeResult: JsonObject,
    private val errorCode: (String, JsonObject) -> Int? = { _, _ -> null },
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val calls = mutableListOf<Pair<String, JsonObject>>()
    override val bridgeId = "prompt-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = parse(jsonRpcLine)
        val method = message.getValue("method").jsonPrimitive.content
        val params = message.getValue("params").jsonObject
        calls += method to params
        val code = errorCode(method, params)
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", message.getValue("id"))
            if (code != null) {
                put("error", buildJsonObject { put("code", code); put("message", "Rejected") })
            } else {
                put("result", if (method == "initialize") initializeResult else parse("""{"sessionId":"ext"}"""))
            }
        }.toString())
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
