package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AcpStaticContextProjectionTest {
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
}
