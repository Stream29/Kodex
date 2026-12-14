package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.*
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlin.test.*

val agentContextProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("projects daemon context and tool CLI instructions without persisting them") {
        val fixture = contextFixture("projection")
        fixture.writeUserAgentsMd("user instructions")
        fixture.writeKodexAgentsMd("kodex instructions")
        fixture.writeProjectAgentsMd("project instructions")
        val storage = InMemoryKodexAgentStorage(contextSettings(fixture.project), AgentId(1))
        val requests = mutableListOf<ResponsesApiRequest>()
        withTestExecution(storage, mock = {
            createResponse { req -> requests += req; flowOf(ResponsesStreamEvent.Completed(Response(id = "r_${requests.size}"))) }
        }) {
            val user = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("hello")))
            val inputIndex = state.appendUserMessage(user.content)
            request(prefix = fixture.prefix())

            val input = requests.single().input
            assertTrue(input.developerText().contains("<tool_cli_instructions>"))
            assertTrue(input.developerText().contains("kodex ask (create | list | get)"))
            assertTrue(input.contextText().contains("user instructions\n\nkodex instructions\n\n--- project-doc ---\n\nproject instructions"))
            assertEquals(user, input.last())
            assertEquals(listOf(StableUserMessage(user.content)), storage.groupAt(inputIndex))
            assertEquals(listOf(AgentCommitType.UserMessage), storage.getCommitsIn(inputIndex..storage.latestIndex(), AgentCommitType.entries.toSet()).map { it.commit.commitType })
        }
    }

    test("samples current context and RequestUserInputMode for every response request while keeping static 5 tools") {
        val fixture = contextFixture("live-state")
        fixture.writeUserAgentsMd("first instructions")
        val updatedProject = Path(fixture.root, "updated")
        fixture.writeProjectAgentsMd("updated project instructions", updatedProject)
        val storage = InMemoryKodexAgentStorage(contextSettings(fixture.project), AgentId(1))
        val requests = mutableListOf<ResponsesApiRequest>()
        withTestExecution(storage, mock = {
            createResponse { req -> requests += req; flowOf(ResponsesStreamEvent.Completed(Response(id = "r_${requests.size}"))) }
        }) {
            val prefix = fixture.prefix()
            state.appendUserMessage(listOf(ContentItem.InputText("continue")))
            request(prefix = prefix)

            fixture.writeUserAgentsMd("second instructions")
            fixture.settings.value = ProjectionContextSettings(fixture.agentsHome, fixture.kodexHome)
            val current = storage.getSettingsAt(storage.latestIndex())
            assertTrue(state.compareAndSetSettings(current, current.copy(requestUserInputMode = RequestUserInputMode.NoQuestion)))
            assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(current.cwd.copy(path = updatedProject.toString()), current.runner.providerConfig), provider.switchCodec))
            request(prefix = prefix)

            assertEquals(listOf(null, null), requests.map { it.previousResponseId })
            assertTrue(requests[0].input.contextText().contains("first instructions"))
            assertFalse(requests[0].input.contextText().contains("<shell>"))
            assertTrue(requests[0].input.developerText().contains("kodex ask (create | list | get)"))
            assertTrue(requests[1].input.contextText().contains("second instructions"))
            assertTrue(requests[1].input.contextText().contains("updated project instructions"))
            assertFalse(requests[1].input.contextText().contains("<shell>"))
            assertFalse(requests[1].input.developerText().contains("kodex ask (create | list | get)"))
            assertEquals(visibleToolSpecs(), requests[0].tools)
            assertEquals(visibleToolSpecs(), requests[1].tools)
        }
    }

    test("remote compaction excludes transient context and uses static 5 tools") {
        val fixture = contextFixture("compaction")
        fixture.writeUserAgentsMd("must not be compacted")
        val storage = InMemoryKodexAgentStorage(contextSettings(fixture.project).copy(requestUserInputMode = RequestUserInputMode.NoQuestion), AgentId(1))
        val compactionRequests = mutableListOf<ResponsesApiRequest>()
        withTestExecution(storage, prefixSource = fixture.prefix(), mock = {
            createRemoteCompactionV2Response { req -> compactionRequests += req; RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compacted"), null) }
        }) {
            val user = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("compact this")))
            val inputIndex = state.appendUserMessage(user.content)
            val compactIndex = state.compact(CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.PreTurn)
            assertEquals(listOf(user, ResponseItem.CompactionTrigger), compactionRequests.single().input)
            assertEquals(visibleToolSpecs(), compactionRequests.single().tools)
            assertEquals(inputIndex + 1, compactIndex)
            assertEquals(listOf(StableUserMessage(user.content)), storage.groupAt(inputIndex))
            assertEquals(
                StableContextCompaction(encryptedContent = "compacted", retainedItems = listOf(StableUserMessage(user.content))),
                storage.groupAt(compactIndex).filterIsInstance<StableContextCompaction>().single(),
            )
        }
    }

    test("reflects updated availableShells on the next sample and omits empty top-level instructions") {
        val fixture = contextFixture("shells-live")
        val storage = InMemoryKodexAgentStorage(contextSettings(fixture.project), AgentId(1))
        val requests = mutableListOf<ResponsesApiRequest>()
        withTestExecution(storage, prefixSource = fixture.prefix(), mock = {
            createResponse { req -> requests += req; flowOf(ResponsesStreamEvent.Completed(Response(id = "r_${requests.size}"))) }
        }) {
            state.appendUserMessage(listOf(ContentItem.InputText("turn 1")))
            request()

            fixture.shellsByEnv["test-env"] = listOf("bash", "python")
            state.appendUserMessage(listOf(ContentItem.InputText("turn 2")))
            request()
        }
        assertEquals(2, requests.size)
        assertEquals("", requests[0].instructions)
        assertEquals("", requests[1].instructions)
        assertFalse("<shells>" in requests[0].input.contextText())
        assertTrue("<shells>" in requests[1].input.contextText())
        assertTrue("<shell>bash</shell>" in requests[1].input.contextText())
        assertTrue("<shell>python</shell>" in requests[1].input.contextText())
    }
}

private fun contextSettings(cwd: Path): KodexAgentSettings = testResponsesSettings(cwd = AgentCwd("test-env", cwd.toString()))

private fun List<ResponseItem>.developerText(): String = filterIsInstance<ResponseItem.Message>()
    .filter { it.role == MessageRole.Developer }.flatMap(ResponseItem.Message::content).filterIsInstance<ContentItem.InputText>()
    .joinToString("\n", transform = ContentItem.InputText::text)

private fun List<ResponseItem>.contextText(): String = filterIsInstance<ResponseItem.Message>()
    .first { msg -> msg.role == MessageRole.User && msg.content.filterIsInstance<ContentItem.InputText>().any { "<environment_context>" in it.text } }
    .content.filterIsInstance<ContentItem.InputText>().joinToString("\n", transform = ContentItem.InputText::text)

private class ContextFixture(
    val root: Path, val agentsHome: Path, val kodexHome: Path, val project: Path, val settings: MutableStateFlow<AgentContextSettings>,
) {
    private val docs = linkedMapOf<String, RemoteContextDocument>()
    val shellsByEnv = linkedMapOf<String, List<String>>()
    fun writeUserAgentsMd(text: String) = write(agentsHome, "user", text)
    fun writeProjectAgentsMd(text: String, cwd: Path = project) = write(cwd, "project", text)
    fun writeKodexAgentsMd(text: String) = write(kodexHome, "user", text)
    private fun write(directory: Path, scope: String, text: String) { docs["$directory/AGENTS.md"] = RemoteContextDocument("$directory/AGENTS.md", scope, "agents_md", text) }
    fun prefix(): AgentContextPrefixSource {
        val resolver = AgentContextPrefixResolver(
            settings,
            remoteContextProvider = ::scan,
            availableShellsProvider = { envId -> shellsByEnv[envId].orEmpty() },
        )
        return AgentContextPrefixSource { agentSettings, includeWorkspaceDocs ->
            resolver.resolve(agentSettings, AgentId(1), includeWorkspaceDocs)
        }
    }
    private fun scan(agentId: AgentId?, cwd: AgentCwd, sources: AgentContextSourceSettings): RemoteContextScan.Available {
        assertEquals(AgentId(1), agentId)
        assertEquals(settings.value.sources, sources)
        return RemoteContextScan.Available(docs.values.filter { it.scope != "project" || it.path == "${cwd.path}/AGENTS.md" })
    }
}

private fun contextFixture(name: String): ContextFixture {
    val root = Path("/daemon-fixtures/$name")
    val agentsHome = Path(root, "agents-home")
    val kodexHome = Path(root, "kodex-home")
    return ContextFixture(root, agentsHome, kodexHome, Path(root, "project"), MutableStateFlow(ProjectionContextSettings(agentsHome, kodexHome)))
}

private data class ProjectionContextSettings(
    override val agentsHome: Path, override val kodexHome: Path,
    override val codexHome: Path = Path(kodexHome, "codex-home"),
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
