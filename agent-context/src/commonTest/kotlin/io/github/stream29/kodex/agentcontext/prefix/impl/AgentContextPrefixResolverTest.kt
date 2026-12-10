package io.github.stream29.kodex.agentcontext.prefix.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val agentContextPrefixResolverTest by testSuite {
    test("renders only daemon-returned documents for the current cwd and source settings") {
        val sourceSettings = AgentContextSourceSettings(workingDirectoryEnabled = false)
        val context = MutableStateFlow(TestContext(sources = sourceSettings))
        val agent = AgentId(8)
        val resolver = AgentContextPrefixResolver(context) { id, cwd, sources ->
            assertEquals(agent, id)
            assertEquals(sourceSettings, sources)
            RemoteContextScan.Available(listOf(
                RemoteContextDocument("/daemon/home/AGENTS.md", "user", "agents_md", "user rules"),
                RemoteContextDocument("$cwd/AGENTS.override.md", "project", "agents_override_md", "rules for $cwd"),
                RemoteContextDocument("/daemon/home/skill/SKILL.md", "user", "skill", "---\nname: tools\ndescription: User.\n---"),
                RemoteContextDocument("$cwd/skill/SKILL.md", "project", "skill", "---\nname: tools\ndescription: >\n  Project\n  tools.\n---"),
                RemoteContextDocument("$cwd/invalid/SKILL.md", "project", "skill", "not frontmatter"),
            ))
        }

        for (cwd in listOf("/daemon/repo-a", "/daemon/repo-b")) {
            val prefix = resolver.resolve(settings(cwd), agent)
            assertEquals(cwd, prefix.cwd)
            assertEquals(listOf("user rules"), prefix.agentMd.globalInstructions.map(AgentsMdInstruction::text))
            assertEquals(listOf("rules for $cwd"), prefix.agentMd.projectInstructions.map(AgentsMdInstruction::text))
            assertEquals("Project tools.", prefix.availableSkills.single().description)
            assertEquals(Path("$cwd/skill/SKILL.md"), prefix.availableSkills.single().path)
        }
    }

    test("offline scans emit a transient system notice without reusing the previous daemon files") {
        val settings = settings("/daemon/project")
        var scan: RemoteContextScan = RemoteContextScan.Available(
            listOf(RemoteContextDocument("/daemon/project/AGENTS.md", "project", "agents_md", "stale project rules")),
        )
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext())) { _, _, _ -> scan }
        assertEquals("stale project rules", resolver.resolve(settings, AgentId(8)).agentMd.projectInstructions.single().text)

        scan = RemoteContextScan.Offline(QualifiedCwd("old-daemon", "/daemon/project"), listOf("spare&ready"))
        val prefix = resolver.resolve(settings, AgentId(8))
        assertTrue(prefix.agentMd.projectInstructions.isEmpty())
        assertTrue(prefix.agentMd.globalInstructions.isEmpty())
        assertTrue(prefix.availableSkills.isEmpty())
        val message = prefix.render().filterIsInstance<ResponseItem.Message>().first()
        assertEquals(MessageRole.Developer, message.role)
        val notice = message.content.filterIsInstance<ContentItem.InputText>().first().text
        assertTrue("<degraded_context>" in notice)
        assertTrue("<online_environment_names>" in notice)
        assertTrue("<environment_name>spare&amp;ready</environment_name>" in notice)
        assertFalse("<bound_environment_id>" in notice)
        assertFalse("old-daemon" in notice)
        assertTrue("Do not switch daemons just because the bound daemon is offline." in notice)
        assertTrue("may use set_cwd" in notice)
        assertTrue("only if the user explicitly requests or approves that switch" in notice)
        assertTrue("&lt;env_name&gt;:&lt;path&gt;" in notice)
        assertTrue("Without approval, keep the current binding" in notice)
        assertFalse("stale project rules" in prefix.render().toString())
    }

    test("propagates non-connectivity daemon scan failures without a local fallback") {
        for (message in listOf("Invalid context root", "Context scan exceeds the 2 MiB cap")) {
            val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext())) { _, _, _ -> error(message) }
            val error = assertFailsWith<IllegalStateException> {
                resolver.resolve(settings(), AgentId(8))
            }
            assertEquals(message, error.message)
        }
    }

    test("no provider supplies no files even for the build working directory") {
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()))
        val prefix = resolver.resolve(settings(), null)
        assertTrue(prefix.agentMd.globalInstructions.isEmpty())
        assertTrue(prefix.agentMd.projectInstructions.isEmpty())
        assertTrue(prefix.availableSkills.isEmpty())
    }
}

private data class TestContext(
    override val agentsHome: Path = Path("/backend/agents"),
    override val kodexHome: Path = Path("/backend/kodex"),
    override val codexHome: Path = Path("/backend/codex"),
    override val shell: Shell = Shell(ShellType.Bash, Path("/bin/bash")),
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
private fun settings(path: String = ".") = KodexAgentSettings(
    cwd = AgentCwd("test-env", path),
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("model"))),
)
