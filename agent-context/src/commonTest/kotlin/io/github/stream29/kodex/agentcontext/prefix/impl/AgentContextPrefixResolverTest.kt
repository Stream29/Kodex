package io.github.stream29.kodex.agentcontext.prefix.impl

import de.infix.testBalloon.framework.core.TestCompartment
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
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentContextPrefixResolverTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("renders only daemon-returned documents for the current cwd and source settings") {
        val sourceSettings = AgentContextSourceSettings(workingDirectoryEnabled = false)
        val context = MutableStateFlow(TestContext(sources = sourceSettings))
        val agent = AgentId(8)
        val resolver = AgentContextPrefixResolver(context, remoteContextProvider = { id, cwd, sources ->
            assertEquals(agent, id)
            assertEquals("test-env", cwd.environmentId)
            assertEquals(sourceSettings, sources)
            val path = cwd.path
            RemoteContextScan.Available(listOf(
                RemoteContextDocument("/daemon/home/AGENTS.md", "user", "agents_md", "user rules"),
                RemoteContextDocument("$path/AGENTS.override.md", "project", "agents_override_md", "rules for $path"),
                RemoteContextDocument("/daemon/home/skill/SKILL.md", "user", "skill", "---\nname: tools\ndescription: User.\n---"),
                RemoteContextDocument("$path/skill/SKILL.md", "project", "skill", "---\nname: tools\ndescription: >\n  Project\n  tools.\n---"),
                RemoteContextDocument("$path/invalid/SKILL.md", "project", "skill", "not frontmatter"),
            ))
        })

        for (cwd in listOf("/daemon/repo-a", "/daemon/repo-b")) {
            val prefix = resolver.resolve(settings(cwd), agent)
            assertEquals(cwd, prefix.cwd)
            assertEquals(listOf("user rules"), prefix.agentMd.globalInstructions.map(AgentsMdInstruction::text))
            assertEquals(listOf("rules for $cwd"), prefix.agentMd.projectInstructions.map(AgentsMdInstruction::text))
            assertEquals("Project tools.", prefix.availableSkills.single().description)
            assertEquals(Path("$cwd/skill/SKILL.md"), prefix.availableSkills.single().path)
        }
    }

    test("offline scans report the blocker without switching daemons or reusing stale files") {
        val settings = settings("/daemon/project")
        var scan: RemoteContextScan = RemoteContextScan.Available(
            listOf(RemoteContextDocument("/daemon/project/AGENTS.md", "project", "agents_md", "stale project rules")),
        )
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()), { _, _, _ -> scan })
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
        assertTrue("Report the blocker; do not try to switch daemons yourself." in notice)
        assertTrue("The user can change the binding in the UI or from their local Operator CLI." in notice)
        assertFalse("set_cwd" in notice)
        assertFalse("stale project rules" in prefix.render().toString())
    }

    test("missing cwd keeps user context and excludes current and stale project documents") {
        val settings = settings("/daemon/project")
        val configuredCwd = QualifiedCwd("daemon&ready", settings.cwd.path)
        val userDocuments = listOf(
            RemoteContextDocument("/daemon/home/AGENTS.md", "user", "agents_md", "user rules"),
            RemoteContextDocument(
                "/daemon/home/tools/SKILL.md", "user", "skill", "---\nname: tools\ndescription: User tools.\n---",
            ),
        )
        val projectDocuments = listOf(
            RemoteContextDocument("/daemon/project/AGENTS.md", "project", "agents_md", "project rules"),
            RemoteContextDocument(
                "/daemon/project/tools/SKILL.md", "project", "skill", "---\nname: tools\ndescription: Project tools.\n---",
            ),
        )
        var scan: RemoteContextScan = RemoteContextScan.Available(userDocuments + projectDocuments, configuredCwd)
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()), { _, _, _ -> scan })

        val available = resolver.resolve(settings, AgentId(8))
        assertEquals("project rules", available.agentMd.projectInstructions.single().text)
        assertEquals("Project tools.", available.availableSkills.single().description)

        // Ignore project documents even if the provider accidentally includes them in this result.
        scan = RemoteContextScan.WorkingDirectoryMissing(userDocuments + projectDocuments, configuredCwd)
        val missing = resolver.resolve(settings, AgentId(8))
        assertTrue(missing.workingDirectoryMissing)
        assertNull(missing.offlineContext)
        assertEquals(configuredCwd, missing.qualifiedCwd)
        assertEquals("user rules", missing.agentMd.globalInstructions.single().text)
        assertTrue(missing.agentMd.projectInstructions.isEmpty())
        assertEquals("User tools.", missing.availableSkills.single().description)

        val rendered = missing.render().filterIsInstance<ResponseItem.Message>()
        val notice = rendered.single { it.role == MessageRole.Developer }
            .content.filterIsInstance<ContentItem.InputText>().first().text
        assertContains(notice, "<degraded_context>")
        assertContains(notice, "Project context was not loaded")
        assertContains(notice, "the configured working directory does not exist or is not a directory")
        assertContains(notice, "only with explicit user authorization")
        assertContains(notice, "`kodex agent config set --cwd &lt;env_name&gt;:&lt;path&gt;`")
        assertFalse("offline or disconnected" in notice)
        assertContains(rendered.toString(), "<configured_cwd>daemon&amp;ready:/daemon/project</configured_cwd>")
        assertFalse("<cwd>" in rendered.toString())
        assertFalse("test-env" in rendered.toString())
        assertFalse("project rules" in rendered.toString())
        assertFalse("Project tools." in rendered.toString())

        scan = RemoteContextScan.Available(userDocuments + projectDocuments, configuredCwd)
        assertEquals(available, resolver.resolve(settings, AgentId(8)))
    }

    test("missing cwd without a qualified name reports the reason without rendering the raw path") {
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()), remoteContextProvider = { _, _, _ ->
            RemoteContextScan.WorkingDirectoryMissing(emptyList(), qualifiedCwd = null)
        })
        val rendered = resolver.resolve(settings("/daemon/unnamed-project"), AgentId(8)).render().toString()
        assertContains(rendered, "Project context was not loaded")
        assertContains(rendered, "Current cwd is unavailable.")
        assertFalse("<configured_cwd>" in rendered)
        assertFalse("<cwd>" in rendered)
        assertFalse("/daemon/unnamed-project" in rendered)
        assertFalse("test-env" in rendered)
    }

    test("propagates non-connectivity daemon scan failures without a local fallback") {
        for (message in listOf("Invalid context root", "Context scan exceeds the 2 MiB cap")) {
            val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()), { _, _, _ -> error(message) })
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

    test("resolves stored ancestry only when an Agent ID is present") {
        val root = AgentId(2)
        val child = AgentId(8)
        val requested = mutableListOf<AgentId>()
        val resolver = AgentContextPrefixResolver(
            MutableStateFlow(TestContext()),
            agentPathProvider = { id ->
                requested += id
                if (id == root) listOf(root.value) else listOf(root.value, 5, child.value)
            },
        )
        assertEquals(emptyList(), resolver.resolve(settings(), null).agentPath)
        assertEquals(listOf(2), resolver.resolve(settings(), root).agentPath)
        assertEquals(listOf(2, 5, 8), resolver.resolve(settings(), child).agentPath)
        assertEquals(listOf(root, child), requested)
        assertEquals(emptyList(), AgentContextPrefixResolver(MutableStateFlow(TestContext())).resolve(settings(), child).agentPath)
    }

    test("cache routing changes do not change the resolved context") {
        val resolver = AgentContextPrefixResolver(MutableStateFlow(TestContext()))
        val before = settings("/daemon/project").copy(
            name = "project-agent",
            requestUserInputMode = RequestUserInputMode.NoQuestion,
        )
        val agentId = AgentId(8)
        val prefix = resolver.resolve(before, agentId)
        val after = before.copy(threadId = "cache-thread", windowNumber = 7)

        assertEquals(prefix, resolver.resolve(after, agentId))
        assertEquals("project-agent", prefix.sessionMeta.name)
        assertEquals(RequestUserInputMode.NoQuestion, prefix.requestUserInputMode)
    }

    test("includeWorkspaceDocs=false skips remoteContextProvider while still resolving agentPath and availableShells") {
        var scanCalls = 0
        val shellQueries = mutableListOf<String>()
        val resolver = AgentContextPrefixResolver(
            MutableStateFlow(TestContext()),
            remoteContextProvider = { _, _, _ ->
                scanCalls++
                error("remoteContextProvider must not be called when includeWorkspaceDocs is false")
            },
            agentPathProvider = { id -> listOf(1, id.value) },
            availableShellsProvider = { envId ->
                shellQueries += envId
                listOf("bash", "python")
            },
        )
        val targetSettings = KodexAgentSettings(
            cwd = AgentCwd("remote-env", "/srv/app"),
            name = "acp-agent",
            requestUserInputMode = RequestUserInputMode.NoQuestion,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("model"))),
        )

        val prefix = resolver.resolve(targetSettings, AgentId(9), includeWorkspaceDocs = false)

        assertEquals(0, scanCalls)
        assertEquals(listOf("remote-env"), shellQueries)
        assertEquals("/srv/app", prefix.cwd)
        assertEquals(listOf(1, 9), prefix.agentPath)
        assertEquals(listOf("bash", "python"), prefix.availableShells)
        assertTrue(prefix.agentMd.globalInstructions.isEmpty())
        assertTrue(prefix.agentMd.projectInstructions.isEmpty())
        assertTrue(prefix.availableSkills.isEmpty())
        assertNull(prefix.offlineContext)
        assertFalse(prefix.workingDirectoryMissing)
        assertEquals(RequestUserInputMode.NoQuestion, prefix.requestUserInputMode)
    }

    test("offline scan clears availableShells even when availableShellsProvider returns cached shells") {
        val resolver = AgentContextPrefixResolver(
            MutableStateFlow(TestContext()),
            remoteContextProvider = { _, _, _ ->
                RemoteContextScan.Offline(QualifiedCwd("old-daemon", "/daemon/project"), listOf("spare"))
            },
            availableShellsProvider = { listOf("bash", "zsh") },
        )

        val prefix = resolver.resolve(settings("/daemon/project"), AgentId(8), includeWorkspaceDocs = true)

        assertTrue(prefix.offlineContext != null)
        assertEquals(emptyList(), prefix.availableShells)
    }

    test("passes full target AgentCwd to remoteContextProvider and environmentId to availableShellsProvider") {
        val observedCwds = mutableListOf<AgentCwd>()
        val observedEnvs = mutableListOf<String>()
        val resolver = AgentContextPrefixResolver(
            MutableStateFlow(TestContext()),
            remoteContextProvider = { _, cwd, _ ->
                observedCwds += cwd
                RemoteContextScan.Available(emptyList(), QualifiedCwd(cwd.environmentId, cwd.path))
            },
            availableShellsProvider = { envId ->
                observedEnvs += envId
                listOf("$envId-shell")
            },
        )
        val envACwd = AgentCwd("env-a", "/work/a")
        val envBCwd = AgentCwd("env-b", "/work/b")
        val runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("model")))

        val prefixA = resolver.resolve(KodexAgentSettings(cwd = envACwd, runner = runner), AgentId(4))
        val prefixB = resolver.resolve(KodexAgentSettings(cwd = envBCwd, runner = runner), AgentId(4))

        assertEquals(listOf(envACwd, envBCwd), observedCwds)
        assertEquals(listOf("env-a", "env-b"), observedEnvs)
        assertEquals(listOf("env-a-shell"), prefixA.availableShells)
        assertEquals(listOf("env-b-shell"), prefixB.availableShells)
    }

    propertySuite(
        name = "project UTF-8 budget with independent global instructions",
        edgeCases = buildMap {
            for (width in 1..4) for (delta in -1..1) {
                put("B${if (delta >= 0) "+" else ""}$delta, $width-byte final glyph", BudgetCase(width, delta, width.toLong()))
            }
            put("four-byte glyph does not fit in one remaining byte", BudgetCase(4, 3, 18L, addTrailingDocument = true))
            put("four-byte glyph does not fit in two remaining bytes", BudgetCase(4, 2, 19L))
        },
        generate = { random ->
            val width = random.nextInt(1, 5)
            BudgetCase(width, random.nextInt(-1, maxOf(2, width)), random.nextLong())
        },
        shrink = { case ->
            sequence {
                if (case.addTrailingDocument) yield(case.copy(addTrailingDocument = false))
                if (case.layoutSeed != 0L) yield(case.copy(layoutSeed = 0L))
                if (case.delta !in -1..1) yield(case.copy(delta = 1))
            }
        },
    ) { case ->
        val documents = budgetDocuments(case)
        val result = resolveDocuments(documents.map { it.document })
        val project = result.agentMd.projectInstructions
        assertTrue(project.sumOf { it.text.encodeToByteArray(throwOnInvalidSequence = true).size } <= ProjectBudget)
        assertInstructions(projectBudgetOracle(documents), project)
        assertInstructions(
            documents.filter { it.document.scope == "user" }.map {
                AgentsMdInstruction(source = Path(it.document.path), text = it.document.content)
            },
            result.agentMd.globalInstructions,
        )
    }

    propertySuite(
        name = "repository skills win across scopes and last definition wins within each scope",
        edgeCases = mapOf(
            "later user cannot hide repository" to listOf(
                SkillDoc("tools", "project"), SkillDoc("tools", "project"), SkillDoc("tools", "user"),
                SkillDoc("user-only", "user"), SkillDoc("user-only", "user"),
            ),
        ),
        generate = { random ->
            (List(random.nextInt(2, 13)) {
                SkillDoc(listOf("tools", "search", "review").random(random), listOf("user", "project").random(random))
            } + listOf(
                SkillDoc("tools", "project"), SkillDoc("tools", "project"), SkillDoc("tools", "user"),
                SkillDoc("user-only", "user"), SkillDoc("user-only", "user"),
            )).shuffled(random)
        },
        shrink = { skills -> skills.indices.asSequence().map { skills.take(it) + skills.drop(it + 1) } },
    ) { skills ->
        val documents = skills.mapIndexed { index, skill ->
            RemoteContextDocument(
                "/root/$index/${skill.name}/SKILL.md", skill.scope, "skill",
                "---\nname: ${skill.name}\ndescription: definition $index\n---",
            )
        }
        val winners = skills.map { it.name }.distinct().associateWith { name ->
            val indices = skills.indices.filter { skills[it].name == name }
            indices.lastOrNull { skills[it].scope == "project" } ?: indices.last()
        }
        val resolved = resolveDocuments(documents).availableSkills
        assertEquals(winners.size, resolved.size)
        assertEquals(winners.mapValues { Path(documents[it.value].path) }, resolved.associate { it.name to it.path })
        assertEquals(winners.mapValues { "definition ${it.value}" }, resolved.associate { it.name to it.description })
    }
}

private const val ProjectBudget = 32 * 1024

private data class BudgetCase(val finalWidth: Int, val delta: Int, val layoutSeed: Long, val addTrailingDocument: Boolean = false)
private data class Glyph(val text: String, val bytes: Int)
private data class BudgetDocument(val document: RemoteContextDocument, val glyphs: List<Glyph>)
private data class SkillDoc(val name: String, val scope: String)

private val glyphsByWidth = listOf(
    listOf(Glyph("x", 1), Glyph("Z", 1)),
    listOf(Glyph("é", 2), Glyph("¢", 2)),
    listOf(Glyph("界", 3), Glyph("€", 3)),
    listOf(Glyph("🦊", 4), Glyph("🙂", 4)),
)

private fun budgetDocuments(case: BudgetCase): List<BudgetDocument> = buildList {
    val random = Random(case.layoutSeed)
    fun glyphs(bytes: Int) = buildList {
        var remaining = bytes
        while (remaining > 0) {
            val width = random.nextInt(1, minOf(remaining, 4) + 1)
            add(glyphsByWidth[width - 1].random(random))
            remaining -= width
        }
    }
    fun addDocument(scope: String, text: List<Glyph>) {
        val kind = if (size % 2 == 0) "agents_md" else "agents_override_md"
        add(BudgetDocument(RemoteContextDocument("/root/$scope/$size/AGENTS.md", scope, kind, text.joinToString("") { it.text }), text))
    }

    addDocument("user", glyphs(ProjectBudget + random.nextInt(1, 17)))
    var remaining = ProjectBudget + case.delta - case.finalWidth
    repeat(random.nextInt(2, 6)) {
        val bytes = random.nextInt(1, remaining / 2)
        addDocument("project", glyphs(bytes))
        remaining -= bytes
    }
    addDocument("user", glyphs(random.nextInt(4, 40)))
    addDocument("project", glyphs(remaining) + glyphsByWidth[case.finalWidth - 1].random(random))
    if (case.addTrailingDocument) addDocument("project", listOf(Glyph("a", 1)))
    addDocument("user", glyphs(19))
}

// Walk known whole glyphs, not UTF-8 continuation bytes. Stop at the first glyph that does not fit.
private fun projectBudgetOracle(documents: List<BudgetDocument>): List<AgentsMdInstruction> = buildList {
    var bytes = 0
    for ((document, glyphs) in documents) {
        if (document.scope == "user") continue
        val accepted = glyphs.takeWhile { glyph ->
            bytes += glyph.bytes
            bytes <= ProjectBudget
        }
        if (accepted.isNotEmpty()) {
            add(AgentsMdInstruction(source = Path(document.path), text = accepted.joinToString("") { it.text }))
        }
        if (accepted.size != glyphs.size) break
    }
}

private fun assertInstructions(expected: List<AgentsMdInstruction>, actual: List<AgentsMdInstruction>) {
    assertEquals(expected.map { it.source }, actual.map { it.source })
    for ((expectedDoc, actualDoc) in expected.zip(actual)) {
        if (expectedDoc.text == actualDoc.text) continue
        val shared = minOf(expectedDoc.text.length, actualDoc.text.length)
        val firstDifference = (0 until shared).firstOrNull { expectedDoc.text[it] != actualDoc.text[it] } ?: shared
        throw AssertionError(
            "${expectedDoc.source}: first difference at UTF-16 offset $firstDifference; " +
                "expected ${expectedDoc.text.length} code units, got ${actualDoc.text.length}",
        )
    }
}

private suspend fun resolveDocuments(documents: List<RemoteContextDocument>) =
    AgentContextPrefixResolver(MutableStateFlow(TestContext()), { _, _, _ -> RemoteContextScan.Available(documents) })
        .resolve(settings("/root/project"), AgentId(8))

private data class TestContext(
    override val agentsHome: Path = Path("/backend/agents"),
    override val kodexHome: Path = Path("/backend/kodex"),
    override val codexHome: Path = Path("/backend/codex"),
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
private fun settings(path: String = ".") = KodexAgentSettings(
    cwd = AgentCwd("test-env", path),
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("model"))),
)
