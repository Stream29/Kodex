package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedPersistentInstructions
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AcpV1BridgeSystemPromptTest {
    @Test
    fun standardAppendTakesPrecedenceOverAntigravity() = runTest {
        val wire = PromptTransport(parse("""
            {"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"modes":["append"]}}},
             "_meta":{"antigravity":{"systemPrompt":{"append":true}}}}
        """))
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            assertEquals(AcpSystemPromptDelivery.Applied, bridge.newSession("/repo", "Kodex guide").systemPromptDelivery)
            repeat(2) {
                assertEquals(AcpSystemPromptDelivery.Applied, bridge.resumeSession("ext", "/repo", "Kodex guide").systemPromptDelivery)
            }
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
            assertEquals(AcpSystemPromptDelivery.Applied, bridge.newSession("/repo", "Kodex guide").systemPromptDelivery)
            assertEquals(AcpSystemPromptDelivery.Applied, bridge.resumeSession("ext", "/repo", "Kodex guide").systemPromptDelivery)
        }
        val append = """"_meta":{"antigravity":{"systemPrompt":{"append":"Kodex guide"}}}"""
        assertEquals(parse("""{"cwd":"/repo","mcpServers":[],$append}"""), wire.calls[1].second)
        assertEquals(parse("""{"sessionId":"ext","cwd":"/repo","mcpServers":[],$append}"""), wire.calls[2].second)
    }

    @Test
    fun childPromptIsDeliveredOnNewResumeAndLoadFallback() = runTest {
        val prompt = renderAcpSystemPromptAppend(listOf(7, 11, 29))
        assertDelegationGuidance(prompt)
        for ((capabilities, appendField) in listOf(
            """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""" to "systemPrompt",
            """{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}""" to "_meta",
        )) {
            var supportsResume = true
            val wire = PromptTransport(parse(capabilities)) { method, _ ->
                if (method == "session/resume" && !supportsResume) -32601 else null
            }
            AcpV1Bridge(backgroundScope, wire).use { bridge ->
                bridge.newSession("/repo", prompt)
                bridge.resumeSession("ext", "/repo", prompt)
                supportsResume = false
                bridge.resumeSession("ext", "/repo", prompt)
            }
            assertEquals(
                listOf("initialize", "session/new", "session/resume", "session/resume", "session/load"),
                wire.calls.map { it.first },
            )
            val append = buildJsonObject {
                if (appendField == "systemPrompt") {
                    put(appendField, buildJsonObject {
                        put("mode", "append")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        })
                    })
                } else {
                    put(appendField, buildJsonObject {
                        put("antigravity", buildJsonObject {
                            put("systemPrompt", buildJsonObject { put("append", prompt) })
                        })
                    })
                }
            }
            for ((_, params) in wire.calls.drop(1)) {
                assertEquals(append.getValue(appendField), params[appendField])
            }
        }
    }

    @Test
    fun unsupportedOrOmittedPromptSendsOnlyBaseParams() = runTest {
        for ((capabilities, text, expectedDelivery) in listOf(
            Triple(
                """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"modes":["replace"]}}},
                    "_meta":{"antigravity":{"systemPrompt":{"append":false}}}}""",
                "Kodex guide",
                AcpSystemPromptDelivery.FallbackRequired,
            ),
            Triple(
                """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""",
                null,
                AcpSystemPromptDelivery.Disabled,
            ),
        )) {
            val wire = PromptTransport(parse(capabilities))
            AcpV1Bridge(backgroundScope, wire).use { bridge ->
                val created = bridge.newSession("/repo", text)
                val resumed = bridge.resumeSession("ext", "/repo", text)
                assertEquals(expectedDelivery, created.systemPromptDelivery)
                assertEquals(expectedDelivery, resumed.systemPromptDelivery)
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
                val result = bridge.resumeSession("ext", "/repo", "Kodex guide")
                assertEquals("ext", result.externalSessionId)
                assertEquals(AcpSystemPromptDelivery.FallbackRequired, result.systemPromptDelivery)
                assertFalse(result.systemPromptAppendApplied)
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
            val result = bridge.resumeSession("ext", "/repo", "Kodex guide")
            assertEquals(AcpSystemPromptDelivery.FallbackRequired, result.systemPromptDelivery)
        }
        assertEquals(listOf("initialize", "session/resume", "session/resume", "session/load"), wire.calls.map { it.first })
        assertEquals(listOf(true, false, false), wire.calls.drop(1).map { "_meta" in it.second })
    }

    @Test
    fun failedLoadRetainsTheResumeRejectionAndItsRejectedAppend() = runTest {
        val wire = PromptTransport(parse("""{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}""")) { method, params ->
            when (method) {
                "session/resume" -> if ("_meta" in params) -32602 else -32601
                "session/load" -> -32000
                else -> null
            }
        }
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            val load = assertFailsWith<AcpRpcException> { bridge.resumeSession("ext", "/repo", "Kodex guide") }
            assertEquals("-32000", load.code)
            val resume = assertIs<AcpRpcException>(load.suppressed.single())
            assertEquals("-32601", resume.code)
            assertEquals("-32602", assertIs<AcpRpcException>(resume.suppressed.single()).code)
        }
    }

    @Test
    fun closeOnlyIgnoresMethodNotFound() = runTest {
        var closeCode = -32601
        val wire = PromptTransport(parse("{}")) { method, _ -> closeCode.takeIf { method == "session/close" } }
        AcpV1Bridge(backgroundScope, wire).use { bridge ->
            bridge.closeSession("ext")
            closeCode = -32000
            assertEquals("-32000", assertFailsWith<AcpRpcException> { bridge.closeSession("ext") }.code)
            assertFailsWith<TimeoutCancellationException> { bridge.closeSession("ext", timeoutMs = 0) }
            bridge.close()
            assertFailsWith<AcpTransportClosedException> { bridge.closeSession("ext") }
        }
    }

    @Test
    fun historyInstructionReadsPaginatedSqlPreviews() {
        val instruction = renderAcpHistoryReadInstruction(AgentId(42), upperBoundIndex = 17, expectedRevertClock = RevertClock(3L))
        assertTrue("kodex agent sql --stdin" in instruction)
        assertTrue("FROM agent_commits c JOIN agents a USING (agent_id)" in instruction)
        assertTrue("WHERE c.agent_id = 42 AND a.cache_nonce = 3" in instruction)
        assertTrue("AND c.commit_index <= 17" in instruction)
        assertTrue("AND (c.commit_index, c.ordinal) > (-1, -1)" in instruction)
        assertTrue("ORDER BY c.commit_index, c.ordinal LIMIT 30;" in instruction)
        assertContains(instruction, "substr(payload_json, offset, len)")
        assertContains(instruction, "Continue from the recorded state in the conversation's language without rerunning completed work.")
        assertFalse("kodex agent history" in instruction)
        assertFalse("agent_timeline_preview_view" in instruction)
        val excluded = instruction.substringAfter("type NOT IN (").substringBefore(")")
        assertContains(excluded, "'reasoning'")
        assertFalse("'message_commit'" in excluded)
    }

    @Test
    fun renderedAcpPromptSharesCliButNeverAdvertisesBuiltInTools() {
        val prompt = renderAcpSystemPromptAppend(listOf(1))
        assertEquals(
            renderSharedKodexCliInstructions() + "\n\n" +
                renderAcpSessionRuntimeInstructions() + "\n\n" +
                renderSharedPersistentInstructions(),
            prompt,
        )
        assertFalse("<persistent_mode>" in prompt)
        assertContains(prompt, "keep going")
        assertDelegationGuidance(prompt)
        assertFalse("`kodex agent complete`" in prompt)
        val runtime = prompt.substringAfter("<acp_session_runtime_instructions>", "").substringBefore("</acp_session_runtime_instructions>")
        for (text in listOf(
            "KODEX_AGENT_ID", "KODEX_INVOCATION_ID", "KODEX_BACKEND_URL", "KODEX_BACKEND_TOKEN",
            "Do not use the ACP host's native subagent tools to delegate work",
            "Your shell tool runs on this host", "kodex terminal spawn --env <env> [--cwd <dir>] [--shell <shell>] <command>",
            "Backend MCP servers can also be hosted on other environments",
            "kodex schedule",
            "Do not send `end_turn` early or poll with `sleep`",
            "`kodex event await --timeout <sec> [--message <text>] [--event <id>]...`",
            "`kodex event await --timeout 60`",
            "cross-session event",
            "`completion_event_id`",
            "session/cancel",
            "stop and resume",
            "next prompt",
            "re-dispatch work already in flight",
            "`agent complete` and `agent reopen` apply only to subagents; root sessions use `kodex session archive` / `unarchive`.",
            "Before a new step or tool call, record a concise progress note in the conversation's language: " +
                """`kodex agent commit -m "<note>"`""",
            """`kodex agent commit -m "<note>" && <command>`""",
            "Match the user's conversation language in all user-visible text (replies, plans, notes), even after English notices.",
            "same parallel tool batch as fast local file tools such as `read_file` or `edit_file`",
            "Do not wrap `kodex agent commit` itself in another commit.",
        )) {
            assertContains(runtime, text)
        }
        for (text in listOf("kodex agent spawn", "kodex agent complete", "kodex session spawn", "kodex ask")) {
            assertFalse(text in runtime, text)
        }
        for (text in listOf(
            "await_event", "set_cwd", "read_media", "exec_command", "kodex terminal await",
            "event await --json", "event await (--json", "duration_ms", "agent_stopped",
            "KODEX_ACP_SESSION_ID", "--acp-session", "kodex ask", "not for suspending a model turn", "--script-stdin",
        )) {
            assertFalse(text in prompt, text)
        }
    }

    @Test
    fun staticCoreProjectionIgnoresHostLoadedDocsAndDynamicRuntimeFields() {
        val base = AgentContextPrefix(
            cwd = "/repo",
            requestUserInputMode = RequestUserInputMode.AskUser,
            agentPath = listOf(1, 5),
            availableShells = listOf("bash"),
        )
        val populated = base.copy(
            agentMd = AgentsMdInstructions(
                globalInstructions = listOf(AgentsMdInstruction(Path("/AGENTS.md"), "GLOBAL DOC")),
                projectInstructions = listOf(AgentsMdInstruction(Path("/repo/AGENTS.md"), "PROJECT DOC")),
            ),
            availableSkills = listOf(
                AvailableSkill(
                    name = "demo-skill",
                    description = "Demo skill",
                    path = Path("/skills/demo/SKILL.md"),
                    source = SkillSource("test", SkillScope.User, Path("/skills")),
                ),
            ),
            requestUserInputMode = RequestUserInputMode.NoQuestion,
            availableShells = listOf("bash", "python"),
        )
        val rendered = renderAcpSystemPromptAppend(populated)
        assertEquals(renderAcpSystemPromptAppend(base), rendered)
        assertFalse("GLOBAL DOC" in rendered)
        assertFalse("PROJECT DOC" in rendered)
        assertFalse("demo-skill" in rendered)
        assertFalse("<current_date>" in rendered)
        assertFalse("<shells>" in rendered)
    }

    @Test
    fun runtimeStateDeltaAndSubagentPromptEnforceAskUserNoQuestionAndShellRevocation() {
        val askDelta = renderAcpRuntimeStateDelta(
            AgentContextPrefix(
                cwd = "/repo",
                requestUserInputMode = RequestUserInputMode.AskUser,
                availableShells = listOf("bash", "conda&ml", "python"),
            ),
        )
        assertContains(askDelta, "<acp_runtime_state>")
        assertContains(askDelta, "`AskUser` mode")
        assertContains(askDelta, "`kodex ask create --wait`")
        assertContains(askDelta, "`kodex ask wait` only observes")
        assertContains(askDelta, "Without `--wait`, `kodex ask create`")
        assertContains(askDelta, "<shell>bash</shell>")
        assertContains(askDelta, "<shell>conda&amp;ml</shell>")
        assertContains(askDelta, "<shell>python</shell>")

        val noQuestionEmptyShells = renderAcpRuntimeStateDelta(
            AgentContextPrefix(
                cwd = "/repo",
                requestUserInputMode = RequestUserInputMode.NoQuestion,
                availableShells = emptyList(),
            ),
        )
        assertContains(noQuestionEmptyShells, "`NoQuestion` mode")
        assertContains(noQuestionEmptyShells, "do NOT ask the user questions")
        assertContains(noQuestionEmptyShells, "host-native question tool")
        assertContains(noQuestionEmptyShells, "<shells>(none)</shells>")
        assertFalse("kodex ask" in noQuestionEmptyShells)

        val askReminder = renderAcpSubagentCompletionRequiredPrompt(RequestUserInputMode.AskUser)
        assertContains(askReminder, "terminal, subagent, or user input")
        assertContains(askReminder, "`kodex event await --timeout <sec>`")
        assertContains(askReminder, "`kodex ask create --wait`")

        val noQuestionReminder = renderAcpSubagentCompletionRequiredPrompt(RequestUserInputMode.NoQuestion)
        assertContains(noQuestionReminder, "terminal or subagent")
        assertContains(noQuestionReminder, "`kodex event await --timeout <sec>`")
        assertFalse("or user input" in noQuestionReminder)
        assertFalse("kodex ask" in noQuestionReminder)
    }

    @Test
    fun childPromptAppendsSharedAncestryAndRequiresShellCompletionAfterTheFinalReply() {
        val agentPath = listOf(1, 2)
        val hierarchy = subagentHierarchyInstructions(agentPath)
        val root = renderAcpSystemPromptAppend(listOf(1))
        val child = renderAcpSystemPromptAppend(agentPath)
        assertEquals(
            "$root\n\n$hierarchy\n\n" +
                "Send your full final reply first. Then run `kodex agent complete --success` or " +
                "`kodex agent complete --failure --reason \"<reason>\"` in your shell tool. " +
                "Completion marks your delegated task and notifies your parent without stopping running work or closing the ACP session. " +
                "A text-only reply does not notify your parent. " +
                "Omit `--agent` so the command uses your own invocation.",
            child,
        )
        assertFalse("Before sending your final summary" in child)
        assertContains(hierarchy, "subagent #2, delegated by Agent #1")
        assertContains(hierarchy, "1 → 2")
        assertContains(hierarchy, "Work from the task you received and match its language; the parent conversation is not part of your history.")
        assertContains(hierarchy, "run `kodex agent complete --success`")
    }

    private fun assertDelegationGuidance(prompt: String) {
        for (text in listOf(
            "`kodex agent spawn --name NAME (--message TEXT | --stdin)`",
            "The only way to delegate a task to a direct child",
            "Supply a self-contained task in the conversation's language.",
            "`--cwd <env_name>:<path>`",
            "`kodex agent reopen [--agent ID]`",
            "`kodex session spawn [--message TEXT | --stdin]`: Create an independent Session only when the user explicitly requests",
            "`kodex session (archive | unarchive | rename | delete) --agent <root_agent_id>`",
            "Never use this command to delegate a subtask.",
            "archive it after accepting its result.",
            "If `agent spawn` is unavailable or rejected, report the error or blocker directly. Never fall back to `kodex session spawn`.",
            "Never unset or strip `KODEX_AGENT_ID` or `KODEX_INVOCATION_ID` (for example, with `env -u`) to bypass invocation context.",
            "kodex acp (envs | client list|add|probe|delete)",
        )) {
            assertContains(prompt, text)
        }
        for (text in listOf("kodex acp spawn", "kodex acp list", "kodex acp (envs | list", "acp config --set")) {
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
