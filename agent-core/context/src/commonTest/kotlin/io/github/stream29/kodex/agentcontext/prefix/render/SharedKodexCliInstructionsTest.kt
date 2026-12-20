package io.github.stream29.kodex.agentcontext.prefix.render

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sharedKodexCliInstructionsTest by testSuite {
    test("shared CLI separates waits from user schedules without naming native tools") {
        val shared = renderSharedKodexCliInstructions()
        assertTrue("Wait for any one event (ANY) or a timeout" in shared)
        assertTrue("always requires `--timeout <sec>`" in shared)
        assertTrue("Pass `--event <id>` for known targets" in shared)
        assertTrue("Omit `--event` only for a pure timed delay/recheck" in shared)
        assertTrue("External CLI waits only: a `Retired` result" in shared)
        assertTrue("`kodex terminal read --follow` and OAuth login" in shared)
        assertTrue("do not create a `kodex schedule` to wait or delay a follow-up check" in shared)
        assertTrue("Use only when the user wants a scheduled task or timed reminder" in shared)
        assertTrue("not for waiting, retry backoff, or agent-initiated delayed triggers" in shared)
        assertFalse("await_event" in shared)
    }

    test("built-in waits require timeout, pass known event_ids, and document actual inherited env vars") {
        val runtime = renderBuiltInSessionRuntimeInstructions()
        assertTrue("both `message` and `timeout` are always required" in runtime)
        assertTrue("Always pass `event_ids` for known targets" in runtime)
        assertTrue("do not block mailbox notifications" in runtime)
        assertTrue("Omit `event_ids` only for a pure timed delay/recheck" in runtime)
        assertTrue("do not use `kodex schedule` or `sleep` for waiting or delayed follow-up checks" in runtime)
        assertTrue("`KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, `KODEX_BACKEND_URL`, `KODEX_BACKEND_ID`, and `KODEX_BACKEND_TOKEN`" in runtime)
        assertFalse("KODEX_HOME" in runtime)
        assertFalse("or schedule trigger" in runtime)
    }

    test("turn instructions render as one ordered text with workspace context last") {
        val prefix = AgentContextPrefix(
            cwd = ".",
            contextScanTruncated = true,
            agentPath = listOf(1, 2),
            availableSkills = listOf(AvailableSkill("build", "Build locally", Path("SKILL.md"),
                SkillSource("local", SkillScope.Repo, Path(".")))),
            agentMd = AgentsMdInstructions(projectInstructions = listOf(AgentsMdInstruction(Path("AGENTS.md"), "Use <local>"))),
            availableShells = listOf("bash"),
        )
        val text: String = prefix.render()
        assertEquals(
            listOf(
                "<degraded_context>The daemon reached a context scan limit. Some instructions or skills may be missing.</degraded_context>",
                renderSharedKodexCliInstructions(),
                renderBuiltInSessionRuntimeInstructions(),
                renderSharedPersistentInstructions(),
                subagentHierarchyInstructions(prefix.agentPath),
                prefix.availableSkills.render(),
                "# AGENTS.md instructions\n\n<INSTRUCTIONS>\nUse <local>\n</INSTRUCTIONS>",
            ).joinToString("\n\n"),
            text.substringBefore("\n\n<environment_context>"),
        )
        assertTrue("<shell>bash</shell>" in text)
        assertTrue(text.endsWith("</environment_context>"))
    }

    test("shared CLI instructions advertise --file and agent sql --query without --stdin") {
        val text = renderSharedKodexCliInstructions()
        assertFalse("--stdin" in text)
        assertTrue("--file [<env>:]<path>" in text)
        assertTrue("/dev/fd" in text)
        assertTrue("kodex agent sql (--schema | --query <SQL> | --file [<env>:]<path>)" in text)
        assertTrue("kodex agent spawn [--root] [--name NAME] [--message TEXT | --file PATH]" in text)
        assertTrue("kodex agent throw (--message TEXT | --file PATH)" in text)
        assertTrue("kodex agent commit (--message TEXT | -m TEXT) [--todo JSON | --file PATH] [--agent ID]" in text)
        val managed = text.substringAfter("Managed ACP:").substringBefore("External scripts")
        assertTrue("unexpected disconnect" in managed)
        assertTrue("same `--event` targets" in managed)
        assertTrue("idempotent" in managed && "24-hour retention window" in managed)
        assertTrue("ASK_UNAVAILABLE" in text)
        assertTrue("commit_index, part_index" in text)
        assertTrue("payload->>'type'" in text)
        assertTrue("use `[]` to clear it" in text)
        assertTrue("`--file` reads only the todo array" in text)
        assertTrue("kodex <server> <tool> [--json <JSON> | --file <path>]" in text)
        assertTrue("The Backend reads reference images from the Daemon and saves the returned image on the target Daemon environment." in text)
        assertFalse("The CLI uploads those local files" in text)
        assertFalse("Stop targets a live lease" in text)
        assertTrue("cancels an active turn (live lease) or settles a parked `AwaitPending` wait" in text)
    }

    test("shared CLI instructions document self config set preemption and --resume semantics without native tool names") {
        val text = renderSharedKodexCliInstructions()
        assertTrue("Targeting the calling Agent preempts and interrupts its active turn at the next safepoint" in text)
        assertTrue("Pass `--resume true` whenever the current turn still needs to continue working or reply to the user" in text)
        assertTrue("pass `--resume false` only when the turn should stop immediately without further inference" in text)
        assertTrue("When authorized to switch `--cwd` or runner, run it early in the turn before long work." in text)
        assertFalse("await_event" in text)
    }

    test("missing working directory hint recommends --resume true instead of --resume false as default example") {
        val rendered = AgentContextPrefix(cwd = "/missing", workingDirectoryMissing = true).render()
        assertTrue("kodex agent config set --cwd &lt;env_name&gt;:&lt;path&gt; --resume true" in rendered)
        assertTrue("use `--resume false` only if the turn should stop immediately" in rendered)
        assertFalse("use `kodex agent config set --cwd &lt;env_name&gt;:&lt;path&gt; --resume false`" in rendered)
    }
}
