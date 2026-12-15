package io.github.stream29.kodex.agentcontext.prefix.render

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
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
                    renderSharedPersistentInstructions(),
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
        val runtime = renderBuiltInSessionRuntimeInstructions(RequestUserInputMode.AskUser)
        assertContains(runtime, "`kodex ask create`")
        assertContains(runtime, "`await_event` for the mailbox answer")
        assertContains(runtime, "`kodex ask wait` only observes")
        assertContains(runtime, "`kodex ask create --wait`")
        assertContains(runtime, "Match the user's conversation language in all user-visible text, even after English notices or tool outputs.")
        assertContains(renderToolCliInstructions(RequestUserInputMode.AskUser), "kodex agent complete (--success | --failure")
        assertContains(renderToolCliInstructions(RequestUserInputMode.AskUser), "Supply a self-contained task in the conversation's language.")
    }

    test("renders stored subagent instructions immediately after CLI guidance only in the Developer prefix") {
        val prefix = contextPrefix(availableSkills = listOf(testSkill(1)))
        val root = prefix.copy(agentPath = listOf(7)).render().filterIsInstance<ResponseItem.Message>()
        val childPath = listOf(2, 5, 7)
        val child = prefix.copy(agentPath = childPath).render().filterIsInstance<ResponseItem.Message>()
        val hierarchy = ContentItem.InputText(subagentHierarchyInstructions(childPath))

        val rootDeveloper = root.single { it.role == MessageRole.Developer }
        val childDeveloper = child.single { it.role == MessageRole.Developer }
        assertEquals(
            listOf(rootDeveloper.content[0], rootDeveloper.content[1], hierarchy, rootDeveloper.content[2]),
            childDeveloper.content,
        )
        assertEquals(3, rootDeveloper.content.size)
        assertEquals(root.single { it.role == MessageRole.User }, child.single { it.role == MessageRole.User })
    }

    test("NoQuestion mode omits kodex ask and instructs autonomous execution") {
        val noQuestionText = renderToolCliInstructions(RequestUserInputMode.NoQuestion)
        assertFalse(renderBuiltInSessionRuntimeInstructions(RequestUserInputMode.NoQuestion).contains("kodex ask"))
        assertFalse("kodex ask" in noQuestionText)
        assertFalse(noQuestionText.contains("ask_user_answered"))
        assertContains(noQuestionText, "NoQuestion")
        assertContains(noQuestionText, "kodex agent complete (--success | --failure")

        val rendered = contextPrefix(requestUserInputMode = RequestUserInputMode.NoQuestion).render()
        assertEquals(
            listOf(
                message(MessageRole.Developer, noQuestionText, renderSharedPersistentInstructions()),
                message(MessageRole.User, environmentContext()),
            ),
            rendered,
        )
        assertFalse("kodex ask" in renderSharedPersistentInstructions())
        assertFalse("ask_user_answered" in renderSharedPersistentInstructions())
    }

    test("shared agent config guidance requires explicit authorization for persistent changes") {
        val shared = renderSharedKodexCliInstructions()
        assertContains(shared, "`kodex agent config (get | set) [--agent ID]`")
        assertContains(shared, "Omit `--agent` to target the calling Agent")
        assertContains(shared, "`--cwd <env_name>:<path>`")
        assertContains(shared, "A successful `set` receipt means accepted, not applied")
        assertContains(shared, "workspace (directory or daemon), runner, or model configuration only with explicit user authorization")
        assertContains(shared, "nested repository is not permission to change the persistent workspace")
    }

    test("documents agent commit as a display-only note in shared CLI guidance") {
        val shared = renderSharedKodexCliInstructions()
        val commit = shared.lineSequence().single { it.startsWith("- `kodex agent commit ") }
        assertEquals(
            "- `kodex agent commit (--message TEXT | -m TEXT | --stdin)`: Append a display-only progress note to the " +
                "calling Agent's timeline (visible in the UI and via kodex agent sql, excluded from model context).",
            commit,
        )
    }

    test("both question modes distinguish delegation and explain how to archive temporary Sessions") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val developerParts = contextPrefix(requestUserInputMode = mode).render()
                .filterIsInstance<ResponseItem.Message>()
                .single { it.role == MessageRole.Developer }
                .content.filterIsInstance<ContentItem.InputText>()
            val instructions = developerParts[0].text
            assertEquals(renderSharedPersistentInstructions(), developerParts[1].text)
            assertFalse("<persistent_mode>" in developerParts[1].text)
            assertContains(developerParts[1].text, "keep going")
            val spawn = instructions.lineSequence().single { it.startsWith("- `kodex agent spawn ") }
            assertContains(spawn, "`kodex agent spawn --name NAME (--message TEXT | --stdin)`")
            assertContains(spawn, "The only way to delegate a task to a direct child of the calling Agent in the current Session.")
            assertContains(spawn, "`--cwd <env_name>:<path>` with an absolute path or `~`")
            assertContains(spawn, "Omit `--request-user-input-mode` to inherit the parent's mode")
            assertContains(instructions, "`kodex agent reopen [--agent ID]`")
            val complete = instructions.lineSequence().single { it.startsWith("- `kodex agent complete ") }
            assertContains(complete, "subagents only; for root Sessions, use `kodex session archive`")
            val reopen = instructions.lineSequence().single { it.startsWith("- `kodex agent reopen ") }
            assertContains(reopen, "subagents only; for root Sessions, use `kodex session unarchive`")
            val sessionSpawn = instructions.lineSequence().single { it.startsWith("- `kodex session spawn ") }
            assertContains(sessionSpawn, "Create an independent Session only when the user explicitly requests")
            assertContains(sessionSpawn, "Never use this command to delegate a subtask.")
            assertContains(sessionSpawn, "archive it after accepting its result.")
            assertContains(
                instructions,
                "`kodex session (archive | unarchive | rename | delete) --agent <root_agent_id>`",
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

    test("documents ACP profiles and omits retired ACP commands in both question modes") {
        for (mode in listOf(RequestUserInputMode.AskUser, RequestUserInputMode.NoQuestion)) {
            val instructions = renderToolCliInstructions(mode)
            assertContains(instructions, "kodex acp (envs | client list|add|probe|delete)")
            assertContains(instructions, "client add --default KEY=VALUE")
            for (retired in listOf("kodex acp spawn", "kodex acp list", "kodex acp (envs | list", "acp config --set",
                "--acp-session", "KODEX_ACP_SESSION_ID", "acp_session_stopped")) {
                assertFalse(retired in instructions, retired)
            }
        }
    }

    test("both question modes document terminal spawning and mailbox waits without legacy selectors") {
        for (mode in RequestUserInputMode.entries) {
            val instructions = renderToolCliInstructions(mode)
            assertFalse("set_cwd" in instructions)
            assertFalse("exec_command" in instructions)

            val runtime = renderBuiltInSessionRuntimeInstructions(mode)
            assertContains(runtime, "`spawn_terminal(cmd, name, timeout, notify_on_exit?, workdir?, shell?, max_output_tokens?)`")
            assertContains(runtime, "initial wait in non-negative integer seconds")
            assertContains(runtime, "With the default `notify_on_exit = true`, a background terminal's exit is delivered automatically")
            assertContains(runtime, "For daemons or long-running servers, use `timeout = 0, notify_on_exit = false`")
            assertContains(runtime, "Use `workdir` or explicit paths")
            assertContains(runtime, "`await_event(message, timeout, event_ids?)`")
            assertContains(runtime, "Omit `event_ids` for your own mailbox notifications")
            assertContains(runtime, "background terminal exit, subagent completion, asynchronous answer, or schedule trigger")
            assertContains(runtime, "cross-session events")
            assertContains(runtime, "a positive integer `timeout` in seconds")
            assertContains(runtime, "Never run `kodex event await` in `spawn_terminal`")
            assertContains(runtime, "Pass `shell` with an available shell name from `<environment_context>` (`<shells>`) or `kodex shell list`")
            assertContains(runtime, "only when work is complete and you are waiting for the user's next turn")
            for (retired in listOf("\"events\"", "`events`", "agent_stopped", "terminal_exited", "ask_user_answered", "duration_ms")) {
                assertFalse(retired in runtime, "Built-in guidance for $mode contains $retired")
            }
        }
    }

    test("shares terminal management and neutral CLI event waits across runners") {
        val shared = renderSharedKodexCliInstructions()
        assertContains(shared, "<tool_cli_instructions>")
        assertContains(shared, "`kodex environment (list | connect | rename | remove)`")
        assertContains(shared, "`kodex environment list`")
        assertContains(shared, "kodex terminal (spawn | list | details | read | write | kill)")
        assertContains(shared, "`spawn --env <env> [--cwd <dir>] [--shell <shell>] <command>`")
        assertContains(shared, "`list [--env <env>]`")
        assertContains(shared, "kodex terminal read --follow <terminal-id>")
        assertContains(shared, "`kodex terminal spawn --no-notify` to suppress exit notifications to the calling Agent")
        assertContains(shared, "kodex event await --timeout <sec> [--message <text>] [--event <id>]...")
        assertContains(shared, "kodex event await --event <id> [--event <id>]... [--timeout <sec>]")
        for (field in listOf("exited_event_id", "completion_event_id", "current_stop_event_id",
            "last_stop_event_id", "next_stop_event_id", "resolved_event_id", "next_fire_event_id")) {
            assertContains(shared, field)
        }
        for (retired in listOf("\"events\"", "terminal_exited", "agent_stopped", "duration_ms", "await_event")) {
            assertFalse(retired in shared, retired)
        }
        assertFalse("kodex ask" in shared)
        assertFalse("kodex terminal await" in shared)
        for (mode in RequestUserInputMode.entries) {
            val instructions = renderToolCliInstructions(mode)
            assertEquals(shared + "\n\n" + renderBuiltInSessionRuntimeInstructions(mode), instructions)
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
                message(
                    MessageRole.Developer,
                    renderToolCliInstructions(RequestUserInputMode.AskUser),
                    renderSharedPersistentInstructions(),
                ),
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
                    renderSharedPersistentInstructions(),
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

    test("environment context renders available shells only when non-empty and CLI uses --stdin") {
        val shared = renderSharedKodexCliInstructions()
        assertContains(shared, "`kodex shell (list | refresh | add | update | remove | set-default)`")
        assertContains(shared, "derived shells accept `--base` with `--script` or `--stdin`")
        assertFalse("--script-stdin" in shared)

        val emptyShellsRendered = contextPrefix(availableShells = emptyList()).render().filterIsInstance<ResponseItem.Message>()
        val emptyUserText = emptyShellsRendered.single { it.role == MessageRole.User }
            .content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
        assertFalse("<shell>" in emptyUserText)
        assertFalse("<shells>" in emptyUserText)
        assertFalse("<os>" in emptyUserText)

        val withShellsRendered = contextPrefix(availableShells = listOf("bash", "conda&ml", "python"))
            .render().filterIsInstance<ResponseItem.Message>()
        val shellsUserText = withShellsRendered.single { it.role == MessageRole.User }
            .content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
        assertContains(
            shellsUserText,
            """
            <shells>
              <shell>bash</shell>
              <shell>conda&amp;ml</shell>
              <shell>python</shell>
            </shells>
            """.trimIndent().prependIndent("  "),
        )

        // Developer message stays byte-identical across repeated renders (static KV-cache invariant).
        val firstDev = contextPrefix(availableShells = listOf("bash")).render().filterIsInstance<ResponseItem.Message>()
            .single { it.role == MessageRole.Developer }
        val secondDev = contextPrefix(availableShells = listOf("zsh")).render().filterIsInstance<ResponseItem.Message>()
            .single { it.role == MessageRole.Developer }
        assertEquals(firstDev, secondDev)
    }

    test("subagent completion prompt respects allowUserInput and waitingAction") {
        val withAsk = renderSubagentCompletionRequiredPrompt(waitingAction = "`await_event`", allowUserInput = true)
        assertContains(withAsk, "terminal, subagent, or user input")
        assertContains(withAsk, "use `await_event` instead.")
        assertContains(withAsk, "kodex agent complete --success")

        val noAsk = renderSubagentCompletionRequiredPrompt(
            waitingAction = "`kodex event await` (in your shell)",
            allowUserInput = false,
        )
        assertContains(noAsk, "terminal or subagent")
        assertContains(noAsk, "use `kodex event await` (in your shell) instead.")
        assertFalse("or user input" in noAsk)
        assertFalse("kodex ask" in noAsk)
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
    availableShells: List<String> = emptyList(),
): AgentContextPrefix = AgentContextPrefix(
    cwd = "/workspace",
    agentMd = agentMd,
    availableSkills = availableSkills,
    sessionMeta = sessionMeta,
    requestUserInputMode = requestUserInputMode,
    qualifiedCwd = qualifiedCwd,
    availableShells = availableShells,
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
      <current_date>$currentDate</current_date>
      <timezone>$timeZone</timezone>
      <current_session>
        <agent_id>7</agent_id>
        <name>Test session</name>
      </current_session>
    </environment_context>
    """.trimIndent()
}
