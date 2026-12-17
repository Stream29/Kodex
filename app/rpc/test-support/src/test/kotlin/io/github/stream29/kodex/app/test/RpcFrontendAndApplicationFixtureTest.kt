package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.cli.app.ApplicationStartupPhase
import io.github.stream29.kodex.cli.app.withKodexApplication
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val rpcFrontendAndApplicationFixtureTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("withRpcFrontend drives draft creation, real stateless backend Turn, and history read over InMemoryBusinessHttpTransport") {
        withRpcFrontend(additionalDaemons = listOf("remote-linux")) {
            val draft = draft()
            try {
                assertSame(global.models, draft.models)
                draft.composer.update("hello from frontend fixture")
                val rev = draft.composer.state.value.revision
                val persisted = assertNotNull(draft.submit(rev))
                val agent = persisted.agent.filterNotNull().first()
                assertEquals(AgentTabRole.Root, persisted.role.value)
                agent.state.first { it.value == AgentStateValue.Completed.Success }
                agent.turnState.first { it == TurnState.NotActive }

                val head = services.agent.observeHead(persisted.agentId).first()
                val page = assertIs<AgentHistoryResult.IndexPage>(
                    services.agent.history(persisted.agentId, AgentHistoryQuery.IndexPage(head, Span(0, head.headIndex), null)),
                )
                val firstUser = page.commits.single { it.commit is StableUserMessage }
                assertEquals(
                    StableUserMessage(listOf(ContentItem.InputText("hello from frontend fixture"))),
                    firstUser.commit,
                )

                draft.selectEnvironment("remote-linux")
                draft.settings.first { it.cwd?.path == "/home/remote-linux" }
            } finally {
                draft.close()
            }
        }
    }

    test("startRpcFrontendFixture supports stateless seedTestHistory without opening resident sessions") {
        withTimeout(30.seconds) {
            var seededId: io.github.stream29.kodex.agentstorage.cleanmodels.AgentId? = null
            val fixture = startRpcFrontendFixture(
                scope = this,
                seed = { repository, root ->
                    seededId = seedTestHistory(
                        repository,
                        root,
                        "Seeded Session",
                        mapOf(1 to StableUserMessage(listOf(ContentItem.InputText("seeded prompt")))),
                    )
                },
            )
            try {
                val id = assertNotNull(seededId)
                val session = fixture.sessions.open(id)
                assertEquals("Seeded Session", session.name.first { it == "Seeded Session" })
            } finally {
                fixture.closeAndJoin()
            }
        }
    }

    test("withKodexApplication executes all startup phases, real submission, and T16e backend+frontend notification hooks") {
        withTimeout(30.seconds) {
            val home = Path(SystemTemporaryDirectory, "kodex-t18c-app-${Random.nextLong()}")
            try {
                Fs.createDirectories(home)
                val persistence = InMemorySettingsPersistence()
                val store = UnifiedSettingsStore.open(persistence, defaultBackendSettings())
                val stopHook = NotificationHook(
                    name = "capture-stop",
                    types = setOf(NotificationHookType.StopAssistantMessage),
                    command = "cat > stop-hook.json",
                    environmentId = "test-daemon",
                )
                store.backendStore.update {
                    it.copy(
                        sessionTitle = it.sessionTitle.copy(providerId = null),
                        newSession = it.newSession.copy(
                            providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses)
                                .copy(model = OpenAiModelId("test-model")),
                        ),
                        hooks = listOf(stopHook),
                    )
                }
                val errorHook = NotificationHook(
                    name = "capture-error",
                    types = setOf(NotificationHookType.StopUnhandledError),
                    command = "cat > error-hook.json",
                    environmentId = "test-daemon",
                )
                val beforeFrontend = store.current.frontend
                assertTrue(store.compareAndSetFrontend(beforeFrontend, beforeFrontend.copy(hooks = listOf(errorHook))))

                val phases = mutableListOf<ApplicationStartupPhase>()
                val recordedHooks = MutableStateFlow<List<Pair<NotificationHook, String>>>(emptyList())
                val mockClient = mockOpenAiClient {
                    fetchModelCatalog {
                        OpenAiModelCatalogFetchResult.Success(
                            ModelsResponse(
                                listOf(
                                    ModelInfo(
                                        OpenAiModelId("test-model"),
                                        "Test Model",
                                        contextWindow = 100_000,
                                        maxContextWindow = 100_000,
                                    ),
                                ),
                            ),
                        )
                    }
                    createResponse { flow { testAnswer() } }
                }
                withKodexApplication(
                    home = home,
                    workingDirectory = home,
                    applicationWidth = 100,
                    settingsPersistence = persistence,
                    createClient = { mockClient },
                    onPhase = { phases += it },
                    onNotificationHook = { hook, payloadJson -> recordedHooks.update { it + (hook to payloadJson) } },
                ) { app ->
                    assertEquals(ApplicationStartupPhase.entries.toList(), phases)
                    val vm = app.viewModel
                    vm.newSession.composer.update("run full app turn")
                    val tab = assertIs<ApplicationTab.BuiltInAgent>(
                        vm.submitNewSession(vm.newSession.composer.state.value.revision),
                    ).tab
                    val agent = tab.agent.filterNotNull().first()
                    agent.state.first { it.value == AgentStateValue.Completed.Success }
                    agent.turnState.first { it == TurnState.NotActive }

                    val (recordedStopHook, stopPayloadJson) = recordedHooks
                        .first { entries -> entries.any { it.first.name == stopHook.name } }
                        .first { it.first.name == stopHook.name }
                    assertEquals(stopHook, recordedStopHook)
                    val stopPayload = Json.parseToJsonElement(stopPayloadJson).jsonObject
                    assertTrue(stopPayload.isNotEmpty())

                    app.reportUnhandledError(IOException("frontend-boom"))
                    val (recordedErrorHook, errPayloadJson) = recordedHooks
                        .first { entries -> entries.any { it.first.name == errorHook.name } }
                        .first { it.first.name == errorHook.name }
                    assertEquals(errorHook, recordedErrorHook)
                    val errPayload = Json.parseToJsonElement(errPayloadJson).jsonObject
                    assertEquals("unhandled_error", errPayload.getValue("type").jsonPrimitive.content)
                    assertEquals("frontend-boom", errPayload.getValue("message").jsonPrimitive.content)
                }
            } finally {
                deleteTestDirectory(home)
            }
        }
    }
}
