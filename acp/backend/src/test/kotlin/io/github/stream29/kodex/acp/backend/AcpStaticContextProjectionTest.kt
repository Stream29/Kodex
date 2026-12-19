package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AcpStaticContextProjectionTest {
    @Test
    fun staticCoreProjectionIgnoresHostLoadedDocsAndDynamicRuntimeFields() {
        val base = AgentContextPrefix(
            cwd = "/repo",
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
    fun historyReadInstructionUsesAgentSqlQueryWithoutStdin() {
        val instruction = renderAcpHistoryReadInstruction(
            agentId = AgentId(42),
            upperBoundIndex = 9,
            expectedRevertClock = RevertClock(3L),
        )
        assertTrue("kodex agent sql --query \"" in instruction)
        assertFalse("--stdin" in instruction)
        assertTrue("c.agent_id = 42 AND a.revert_clock = 3" in instruction)
        assertTrue("c.commit_index <= 9" in instruction)
        assertTrue("message_commit.payload_json.todo" in instruction)
        assertTrue("`[]` clears it" in instruction)
    }

    @Test
    fun systemPromptAppendUsesCliFileAndSqlQueryWithoutStdin() {
        val rendered = renderAcpSystemPromptAppend(listOf(1))
        assertFalse("--stdin" in rendered)
        assertTrue("--file [<env>:]<path>" in rendered)
        assertTrue("[--todo JSON | --file PATH]" in rendered)
        assertTrue("Do not use native planning or todo tools such as `update_steps`, `TodoWrite`, or `update_plan`" in rendered)
        assertTrue("kodex agent sql (--schema | --query <SQL> | --file [<env>:]<path>)" in rendered)
    }

    @Test
    fun systemPromptAppendGuidesStructuredKodexAskAndDisablesNativeQuestionTools() {
        val rendered = renderAcpSystemPromptAppend(listOf(1))
        assertTrue("use `kodex ask create` instead of asking only in plain text" in rendered)
        assertTrue("Do not use the ACP host's native question tools (such as `ask_question`)" in rendered)
        assertTrue("`/artifact`" in rendered)
        assertTrue("Use `--wait` when you need the answer directly in the shell call." in rendered)
        assertTrue("omit `--wait` and use `kodex event await`" in rendered)
        assertTrue("`kodex ask wait` only observes an existing question." in rendered)
        assertFalse("--stdin" in rendered)
    }

    @Test
    fun runtimeStateDeltaOnlyRendersShellsWithoutAskGuidance() {
        val delta = renderAcpRuntimeStateDelta(
            AgentContextPrefix(
                cwd = "/repo",
                agentPath = listOf(1),
                availableShells = listOf("bash", "python"),
            ),
        )
        assertTrue("<acp_runtime_state>" in delta)
        assertTrue("<shells>" in delta)
        assertTrue("<shell>bash</shell>" in delta)
        assertFalse("kodex ask" in delta)
    }
}
