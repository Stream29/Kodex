package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ThreadGoal
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val agentContextProjectionTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("projects daemon context and tool CLI instructions without persisting them") {
            val fixture = contextFixture("projection")
            run {
                fixture.writeUserAgentsMd("user instructions")
                fixture.writeKodexAgentsMd("kodex instructions")
                fixture.writeProjectAgentsMd("project instructions")
                val storage = InMemoryKodexAgentStorage(settings(cwd = fixture.project), AgentId(1))
                val requests = mutableListOf<ResponsesApiRequest>()
                val execution = testResponsesExecution(
                    client = recordingClient(requests),
                    storage = storage,
                )
                val user = userMessage("hello")

                val inputIndex = execution.state.appendUserMessage(user.content)
                execution.request(prefix = fixture.prefix())

                val input = requests.single().input
                assertTrue(input.developerText().contains("<tool_cli_instructions>"))
                assertTrue(input.developerText().contains("kodex ask (create | list | get)"))
                assertTrue(
                    input.contextText().contains(
                        "user instructions\n\nkodex instructions\n\n--- project-doc ---\n\nproject instructions",
                    ),
                )
                assertEquals(user, input.last())
                assertEquals(
                    listOf(StableUserMessage(user.content)),
                    storage.getCommitExact(inputIndex).map { it.commit },
                )
                assertEquals(
                    listOf(AgentCommitType.UserMessage, AgentCommitType.Continuation),
                    storage.getCommitsIn(inputIndex..storage.latestIndex(), AgentCommitType.entries.toSet()).map { it.commit.commitType },
                )
            }
        }

        test("samples current context and RequestUserInputMode for every response request while keeping static 5 tools") {
            val fixture = contextFixture("live-state")
            run {
                fixture.writeUserAgentsMd("first instructions")
                val initialSettings = settings(cwd = fixture.project)
                val updatedProject = Path(fixture.root, "updated")
                fixture.writeProjectAgentsMd("updated project instructions", updatedProject)
                val storage = InMemoryKodexAgentStorage(initialSettings, AgentId(1))
                val requests = mutableListOf<ResponsesApiRequest>()
                val execution = testResponsesExecution(
                    client = recordingClient(requests),
                    storage = storage,
                )
                val user = userMessage("continue")
                val prefix = fixture.prefix()

                execution.state.appendUserMessage(user.content)
                execution.request(prefix = prefix)
                fixture.writeUserAgentsMd("second instructions")
                fixture.settings.value = ProjectionContextSettings(
                    agentsHome = fixture.agentsHome,
                    kodexHome = fixture.kodexHome,
                    shell = Shell(ShellType.Zsh, Path("/bin/zsh")),
                )
                val current = storage.getSettingsAt(storage.latestIndex())
                assertTrue(execution.state.compareAndSetSettings(current, current.copy(requestUserInputMode = RequestUserInputMode.NoQuestion)))
                assertIs<SwitchLlmResult.Applied>(
                    execution.state.switchLlm(
                        SwitchLlmRequest(current.cwd.copy(path = updatedProject.toString()), current.runner.providerConfig),
                        execution.provider.switchCodec,
                    ),
                )
                execution.request(prefix = prefix)

                assertEquals(listOf(null, null), requests.map { it.previousResponseId })
                assertTrue(requests[0].input.contextText().contains("first instructions"))
                assertTrue(requests[0].input.contextText().contains("<shell>bash</shell>"))
                assertTrue(requests[0].input.developerText().contains("kodex ask (create | list | get)"))
                assertTrue(requests[1].input.contextText().contains("second instructions"))
                assertTrue(requests[1].input.contextText().contains("updated project instructions"))
                assertTrue(requests[1].input.contextText().contains("<shell>zsh</shell>"))
                assertFalse(requests[1].input.developerText().contains("kodex ask (create | list | get)"))
                assertEquals(visibleToolSpecs(), requests[0].tools)
                assertEquals(visibleToolSpecs(), requests[1].tools)
            }
        }

        test("remote compaction excludes transient context and uses static 5 tools") {
            val fixture = contextFixture("compaction")
            run {
                fixture.writeUserAgentsMd("must not be compacted")
                val storage = InMemoryKodexAgentStorage(
                    settings(cwd = fixture.project).copy(
                        requestUserInputMode = RequestUserInputMode.NoQuestion,
                    ),
                    AgentId(1),
                )
                val compactionRequests = mutableListOf<ResponsesApiRequest>()
                val execution = testResponsesExecution(
                    client = mockOpenAiClient {
                        createRemoteCompactionV2Response { request ->
                            compactionRequests += request
                            RemoteCompactionV2Response(
                                compactionOutput = ResponseItem.Compaction(
                                    encryptedContent = "compacted",
                                ),
                                completedResponse = null,
                            )
                        }
                    },
                    storage = storage,
                )
                val user = userMessage("compact this")

                val inputIndex = execution.state.appendUserMessage(user.content)
                val compactIndex = execution.state.compact(
                    trigger = CompactionTrigger.Auto,
                    reason = CompactionReason.ContextLimit,
                    phase = CompactionPhase.PreTurn,
                )

                assertEquals(
                    listOf(user, ResponseItem.CompactionTrigger),
                    compactionRequests.single().input,
                )
                assertEquals(visibleToolSpecs(), compactionRequests.single().tools)
                assertEquals(inputIndex + 1, compactIndex)
                assertEquals(listOf(StableUserMessage(user.content)), storage.getCommitExact(inputIndex).map { it.commit })
                assertEquals(
                    StableContextCompaction(
                        encryptedContent = "compacted",
                        retainedItems = listOf(StableUserMessage(user.content)),
                    ),
                    storage.getCommitExact(compactIndex).map { it.commit }.filterIsInstance<StableContextCompaction>().single(),
                )
            }
        }
    }
}

private fun recordingClient(
    requests: MutableList<ResponsesApiRequest>,
) = mockOpenAiClient {
    createResponse { request ->
        requests += request
        flowOf(ResponsesStreamEvent.Completed(Response(id = "response_${requests.size}")))
    }
}

private fun settings(
    cwd: Path,
    plan: UpdatePlanArgs = UpdatePlanArgs(plan = emptyList()),
    goal: ThreadGoal? = null,
): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", cwd.toString()),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
        plan = plan,
        goal = goal,
    )

private fun userMessage(text: String): ResponseItem.Message =
    message(MessageRole.User, text)

private fun message(role: MessageRole, vararg sections: String): ResponseItem.Message =
    ResponseItem.Message(
        role = role,
        content = sections.map(ContentItem::InputText),
    )

private fun List<ResponseItem>.developerText(): String =
    filterIsInstance<ResponseItem.Message>()
        .filter { message -> message.role == MessageRole.Developer }
        .flatMap(ResponseItem.Message::content)
        .filterIsInstance<ContentItem.InputText>()
        .joinToString(separator = "\n", transform = ContentItem.InputText::text)

private fun List<ResponseItem>.contextText(): String =
    filterIsInstance<ResponseItem.Message>()
        .first { message ->
            message.role == MessageRole.User &&
                message.content.filterIsInstance<ContentItem.InputText>()
                    .any { content -> "<environment_context>" in content.text }
        }
        .content
        .filterIsInstance<ContentItem.InputText>()
        .joinToString(separator = "\n", transform = ContentItem.InputText::text)

private class ContextFixture(
    val root: Path,
    val agentsHome: Path,
    val kodexHome: Path,
    val project: Path,
    val settings: MutableStateFlow<AgentContextSettings>,
) {
    private val docs = linkedMapOf<String, RemoteContextDocument>()

    fun writeUserAgentsMd(text: String) = write(agentsHome, "user", text)
    fun writeProjectAgentsMd(text: String, cwd: Path = project) = write(cwd, "project", text)
    fun writeKodexAgentsMd(text: String) = write(kodexHome, "user", text)

    private fun write(directory: Path, scope: String, text: String) {
        val path = "$directory/AGENTS.md"
        docs[path] = RemoteContextDocument(path, scope, "agents_md", text)
    }

    fun prefix(): suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem> {
        val resolver = AgentContextPrefixResolver(settings, ::scan)
        return { resolver.resolve(it, AgentId(1)).render() }
    }

    private fun scan(agentId: AgentId?, cwd: String, sources: AgentContextSourceSettings): RemoteContextScan.Available {
        assertEquals(AgentId(1), agentId)
        assertEquals(settings.value.sources, sources)
        return RemoteContextScan.Available(docs.values.filter { it.scope != "project" || it.path == "$cwd/AGENTS.md" })
    }
}

private fun contextFixture(name: String): ContextFixture {
    val root = Path("/daemon-fixtures/$name")
    val agentsHome = Path(root, "agents-home")
    val kodexHome = Path(root, "kodex-home")
    val project = Path(root, "project")
    return ContextFixture(
        root = root,
        agentsHome = agentsHome,
        kodexHome = kodexHome,
        project = project,
        settings = MutableStateFlow(
            ProjectionContextSettings(
                agentsHome = agentsHome,
                kodexHome = kodexHome,
                shell = Shell(ShellType.Bash, Path("/bin/bash")),
            ),
        ),
    )
}

private data class ProjectionContextSettings(
    override val agentsHome: Path,
    override val kodexHome: Path,
    override val shell: Shell,
    override val codexHome: Path = Path(kodexHome, "codex-home"),
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
