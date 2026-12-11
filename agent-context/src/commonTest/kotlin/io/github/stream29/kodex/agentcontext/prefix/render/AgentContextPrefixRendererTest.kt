package io.github.stream29.kodex.agentcontext.prefix.render

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.io.files.Path

val agentContextPrefixRendererTest by testSuite {
    test("renders every injection source with Tool-CLI developer instructions") {
        val skills = listOf(testSkill(1))
        val rendered = contextPrefix(
            agentMd = AgentsMdInstructions(
                globalInstructions = listOf(
                    AgentsMdInstruction(
                        source = Path("/home/stream/.agents/AGENTS.md"),
                        text = "agent instructions",
                    ),
                ),
            ),
            availableSkills = skills,
        ).render()

        assertEquals(
            listOf(
                message(
                    MessageRole.Developer,
                    renderToolCliInstructions(RequestUserInputMode.AskUser),
                    availableSkills(skills),
                ),
                message(
                    MessageRole.User,
                    agentMd("agent instructions"),
                    environmentContext(),
                ),
            ),
            rendered,
        )
        assertContains(renderToolCliInstructions(RequestUserInputMode.AskUser), "kodex ask")
        assertContains(renderToolCliInstructions(RequestUserInputMode.AskUser), "kodex ask create --wait")
        assertContains(renderToolCliInstructions(RequestUserInputMode.AskUser), "kodex agent complete [--agent ID]")
    }

    test("NoQuestion mode omits kodex ask and instructs autonomous execution") {
        val noQuestionText = renderToolCliInstructions(RequestUserInputMode.NoQuestion)
        assertFalse(renderBuiltInSessionRuntimeInstructions(RequestUserInputMode.NoQuestion).contains("kodex ask"))
        assertFalse("kodex ask" in noQuestionText)
        assertFalse(noQuestionText.contains("ask_user_answered"))
        assertContains(noQuestionText, "NoQuestion")
        assertContains(noQuestionText, "kodex agent complete [--agent ID]")

        val rendered = contextPrefix(requestUserInputMode = RequestUserInputMode.NoQuestion).render()
        assertEquals(
            listOf(
                message(MessageRole.Developer, noQuestionText),
                message(MessageRole.User, environmentContext()),
            ),
            rendered,
        )
    }

    test("both question modes require explicit user authorization for persistent cwd changes") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val instructions = renderToolCliInstructions(mode)
            assertContains(instructions, "Use `set_cwd` only when the user explicitly requests or approves")
            assertContains(instructions, "nested repository is not permission to change the persistent cwd")
            assertContains(instructions, "Use `exec_command` with `workdir`, or use explicit paths")
        }
    }

    test("both question modes distinguish delegation and explain how to archive temporary Sessions") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val instructions = contextPrefix(requestUserInputMode = mode).render()
                .filterIsInstance<ResponseItem.Message>()
                .single { it.role == MessageRole.Developer }
                .content.filterIsInstance<ContentItem.InputText>().single().text
            val spawn = instructions.lineSequence().single { it.startsWith("- `kodex agent spawn ") }
            assertContains(spawn, "`kodex agent spawn --name NAME (--message TEXT | --stdin)`")
            assertContains(spawn, "The only way to delegate a task to a direct child of the calling Agent in the current Session.")
            assertContains(spawn, "`--cwd <env_name>:<path>` with an absolute path or `~`")
            assertContains(spawn, "Omit `--request-user-input-mode` to inherit the parent's mode")
            assertContains(instructions, "`kodex agent complete [--agent ID]`")
            val sessionSpawn = instructions.lineSequence().single { it.startsWith("- `kodex session spawn ") }
            assertContains(sessionSpawn, "Create an independent Session only when the user explicitly requests")
            assertContains(sessionSpawn, "Never use this command to delegate a subtask.")
            assertContains(sessionSpawn, "archive it after accepting its result.")
            assertContains(
                instructions,
                "`kodex session (rename | archive | unarchive | delete) --agent <root_agent_id>`",
                message = mode.toString(),
            )
            assertFalse(
                instructions.lineSequence().any { it.startsWith("- `kodex session ") && "--session" in it },
                message = mode.toString(),
            )
            assertContains(
                instructions,
                "If `agent spawn` is unavailable or rejected, report the error or blocker directly. Never fall back to `kodex session spawn`.",
                message = mode.toString(),
            )
            assertContains(
                instructions,
                "Never unset or strip `KODEX_AGENT_ID` or `KODEX_INVOCATION_ID` (for example, with `env -u`) to bypass invocation context.",
            )
        }
    }

    test("documents ACP profiles and waits on unified Agent IDs in both question modes") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val instructions = renderToolCliInstructions(mode)
            assertContains(instructions, "kodex acp (envs | client list|add|probe|delete)")
            assertContains(instructions, "client add --default KEY=VALUE")
            for (retired in listOf("kodex acp spawn", "kodex acp list", "kodex acp (envs | list", "acp config --set",
                "--acp-session", "KODEX_ACP_SESSION_ID", "acp_session_stopped")) {
                assertFalse(retired in instructions, retired)
            }
            assertContains(instructions, """{"name":"Wait for the Agent turn to stop","events":[{"type":"agent_stopped","agent_id":123}]}""")
        }
    }

    test("documents terminal IDs and prefers the model wait over the shell wait in both question modes") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val instructions = renderToolCliInstructions(mode)
            assertContains(instructions, "`kodex terminal (spawn | list | details | read | write | kill)`")
            assertContains(instructions, "`kodex event await (--json JSON | --stdin)`")
            assertContains(instructions, """{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"}""")
            assertContains(instructions, "prefer the model tool `await_event`")
            assertContains(instructions, "releases the running turn")
            assertFalse("kodex terminal await" in instructions)
        }
    }

    test("shares environment discovery, cross-environment terminal syntax, and unified event await") {
        val shared = renderSharedKodexCliInstructions()
        assertContains(shared, "<tool_cli_instructions>")
        assertContains(shared, "`kodex environment (list | connect | rename | remove)`")
        assertContains(shared, "`kodex environment list`")
        assertContains(shared, "kodex terminal (spawn | list | details | read | write | kill)")
        assertContains(shared, "`spawn --env <env> [--cwd <dir>] <command>`")
        assertContains(shared, "`list [--env <env>]`")
        assertContains(shared, "kodex terminal read --follow <terminal-id>")
        assertContains(shared, "kodex event await (--json JSON | --stdin)")
        assertContains(shared, "List each event target at most once and specify at most one `timeout`")
        assertFalse("shortest" in shared)
        assertFalse("kodex ask" in shared)
        assertFalse("kodex terminal await" in shared)
        for (mode in RequestUserInputMode.entries) {
            val instructions = renderToolCliInstructions(mode)
            assertEquals(shared + "\n\n" + renderBuiltInSessionRuntimeInstructions(mode), instructions)
            assertContains(instructions, "use the opaque `terminal_id` from `exec_command` or `ref` from `kodex terminal spawn`")
            val runtime = renderBuiltInSessionRuntimeInstructions(mode)
            assertContains(runtime, "List each event target at most once. Specify at most one `timeout`")
            assertContains(runtime, "include it when waiting only for one terminal to exit")
            assertFalse("shortest" in runtime)
            assertFalse(instructions.contains("\"session_id\":123"))
        }
    }

    test("documents fork as an Agent command, not a Session command") {
        val instructions = renderToolCliInstructions(RequestUserInputMode.AskUser)
        assertContains(instructions, "`kodex agent fork --agent ID`")
        assertFalse(instructions.lineSequence().any { it.startsWith("- `kodex session ") && "fork" in it })
    }

    test("shared CLI guidance explains server dispatch, reconnect, and local image files") {
        val shared = renderSharedKodexCliInstructions()
        assertContains(shared, "commands and help to the Backend via `POST /cli`")
        assertContains(shared, "caller identity from the invocation credential")
        assertContains(shared, "automatically resumes supported long-running commands")
        assertContains(shared, "inspect the original operation before retrying")
        assertContains(shared, "uploads those local files and saves the returned image locally")
        assertContains(shared, "`compact`, and `clear-pending` receipts mean accepted, not completed")
    }

    test("renders global and project AGENTS.md sources in discovery order") {
        val rendered = contextPrefix(
            agentMd = AgentsMdInstructions(
                globalInstructions = listOf(
                    AgentsMdInstruction(
                        Path("/home/stream/.agents/AGENTS.md"),
                        "Agents instructions",
                    ),
                    AgentsMdInstruction(
                        Path("/home/stream/.kodex/AGENTS.md"),
                        "Kodex instructions",
                    ),
                ),
                projectInstructions = listOf(
                    AgentsMdInstruction(
                        Path("/workspace/AGENTS.md"),
                        "workspace instructions",
                    ),
                    AgentsMdInstruction(
                        Path("/workspace/nested/AGENTS.md"),
                        "nested workspace instructions",
                    ),
                ),
            ),
        ).render()

        assertEquals(
            listOf(
                message(MessageRole.Developer, renderToolCliInstructions(RequestUserInputMode.AskUser)),
                message(
                    MessageRole.User,
                    agentMdForDirectory(
                        """
                        Agents instructions

                        Kodex instructions

                        --- project-doc ---

                        workspace instructions

                        nested workspace instructions
                        """.trimIndent(),
                        directory = "local:/workspace",
                    ),
                    environmentContext(),
                ),
            ),
            rendered,
        )
    }

    test("renders the explicitly supplied catalog without shared provider state") {
        assertEquals(
            listOf(
                message(
                    MessageRole.Developer,
                    renderToolCliInstructions(RequestUserInputMode.AskUser),
                    availableSkills(listOf(testSkill(2))),
                ),
                message(MessageRole.User, environmentContext()),
            ),
            contextPrefix(availableSkills = listOf(testSkill(2))).render(),
        )
    }

    test("omits raw cwd when qualified environment name is unavailable") {
        val rendered = contextPrefix(qualifiedCwd = null).render().toString()
        assertContains(rendered, "Current cwd is unavailable: its registered environment name or directory is unavailable.")
        assertFalse("<cwd>" in rendered)
        assertFalse("/workspace" in rendered)
    }
}

private val testSkillSource = SkillSource(
    authorityId = "test",
    scope = SkillScope.User,
    root = Path("/skills"),
)

private fun testSkill(revision: Int): AvailableSkill = AvailableSkill(
    name = "skill-$revision",
    description = "description $revision",
    path = Path("/skills/$revision/SKILL.md"),
    source = testSkillSource,
)

private fun contextPrefix(
    agentMd: AgentsMdInstructions = AgentsMdInstructions(),
    availableSkills: List<AvailableSkill> = emptyList(),
    requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
    sessionMeta: AgentSessionMeta = AgentSessionMeta(
        agentId = io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(7),
        name = "Test session",
    ),
    qualifiedCwd: QualifiedCwd? = QualifiedCwd("local", "/workspace"),
): AgentContextPrefix = AgentContextPrefix(
    cwd = "/workspace",
    shell = Shell(ShellType.Bash, Path("/bin/bash")),
    agentMd = agentMd,
    availableSkills = availableSkills,
    sessionMeta = sessionMeta,
    requestUserInputMode = requestUserInputMode,
    qualifiedCwd = qualifiedCwd,
)

private fun message(role: MessageRole, vararg sections: String): ResponseItem.Message =
    ResponseItem.Message(role = role, content = sections.map(ContentItem::InputText))

private fun agentMd(contents: String): String =
    "# AGENTS.md instructions\n\n<INSTRUCTIONS>\n$contents\n</INSTRUCTIONS>"

private fun agentMdForDirectory(contents: String, directory: String): String =
    "# AGENTS.md instructions for $directory\n\n<INSTRUCTIONS>\n$contents\n</INSTRUCTIONS>"

private fun availableSkills(skills: List<AvailableSkill>): String = buildString {
    append("<skills_instructions>\n")
    append("## Skills\n")
    append("A skill is a set of local instructions stored in a `SKILL.md` file. Below is the list of skills available to the agent. Each entry includes a name, description, and path.\n")
    append("### Available skills\n")
    skills.forEach { skill ->
        append("- name: ${skill.name}\n")
        append("  description: ${skill.description}\n")
        append("  path: ${skill.path}\n")
    }
    append("</skills_instructions>")
}

private fun environmentContext(): String {
    val timeZone = TimeZone.currentSystemDefault()
    val currentDate = Clock.System.now().toLocalDateTime(timeZone).date
    return """
    <environment_context>
      <cwd>local:/workspace</cwd>
      <shell>bash</shell>
      <current_date>$currentDate</current_date>
      <timezone>$timeZone</timezone>
      <current_session>
        <agent_id>7</agent_id>
        <name>Test session</name>
      </current_session>
    </environment_context>
    """.trimIndent()
}
