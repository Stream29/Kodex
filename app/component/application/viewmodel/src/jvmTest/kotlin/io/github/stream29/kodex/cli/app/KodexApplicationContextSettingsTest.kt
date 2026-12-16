package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.test.InMemorySettingsPersistence
import io.github.stream29.kodex.app.test.deleteTestDirectory
import io.github.stream29.kodex.app.test.testAnswer
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.CliSidebarSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*

val kodexApplicationContextSettingsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (phase in ApplicationStartupPhase.entries) {
        test("startup failure at $phase releases clients") {
            coroutineScope {
                val home = Path(SystemTemporaryDirectory, "kodex-cutover-failure-${Random.nextLong()}")
                val error = IllegalArgumentException("failed at $phase")
                var created = 0
                var closed = 0
                try {
                    Fs.createDirectories(home)
                    val caught = assertFailsWith<IllegalArgumentException> {
                        withKodexApplication(
                            home, home,
                            createClient = {
                                created++
                                object : OpenAiClient by applicationClient() {
                                    override fun close() { closed++ }
                                }
                            },
                            createLoginClient = { ApplicationLoginClient },
                            onPhase = { if (it == phase) throw error },
                        ) { error("Renderer must not start.") }
                    }
                    assertEquals(error.message, caught.message)
                    assertEquals(created, closed)
                } finally { withContext(NonCancellable) { deleteTestDirectory(home) } }
            }
        }
    }
    test("normal renderer return closes the real host and preserves the result") {
        coroutineScope {
            val home = Path(SystemTemporaryDirectory, "kodex-cutover-return-${Random.nextLong()}")
            try {
                Fs.createDirectories(home)
                val value = withKodexApplication(
                    home, home,
                    createClient = { applicationClient() }, createLoginClient = { ApplicationLoginClient },
                ) {
                    assertEquals(Fs.resolve(home).toString(), it.viewModel.newSession.settings.value.cwd?.path)
                    "rendered"
                }
                assertEquals("rendered", value)
            } finally { deleteTestDirectory(home) }
        }
    }
    test("startup reads persisted backend and frontend settings and creates a Session") {
        coroutineScope {
            val home = Path(SystemTemporaryDirectory, "kodex-cutover-upgrade-${Random.nextLong()}")
            try {
                Fs.createDirectories(home)
                val configuredModel = OpenAiModelId("gpt-6.2-astra")
                val stored = InMemorySettingsPersistence()
                // The backend fixture allocates a fresh provider ID before loading settings.
                val persistence = object : UnifiedSettingsPersistence by stored {
                    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings {
                        if (stored.current == null) {
                            val session = defaults.backend.newSession
                            val provider = assertIs<AgentProviderSelection.Responses>(session.providerConfig)
                            assertNotNull(provider.providerId)
                            assertNotEquals(configuredModel, provider.model)
                            val settings = defaults.copy(
                                backend = defaults.backend.copy(newSession = session.copy(
                                    providerConfig = provider.copy(model = configuredModel),
                                )),
                                frontend = CliFrontendSettings(
                                    newLineKey = NewLineKey.Enter,
                                    sidebars = CliSidebarSettings(activeRight = ToolWindowId.HistoryIndex),
                                ),
                            )
                            assertEquals(1L, stored.save(settings))
                        }
                        return stored.load(defaults)
                    }
                }
                withKodexApplication(
                    home, home, applicationWidth = 120,
                    settingsPersistence = persistence,
                    createClient = {
                        mockOpenAiClient {
                            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog)) }
                            createResponse { flow { testAnswer() } }
                        }
                    },
                    createLoginClient = { ApplicationLoginClient },
                ) {
                    assertEquals(
                        configuredModel,
                        assertIs<AgentProviderSelection.Responses>(
                            it.viewModel.newSession.settings.value.providerConfig).model,
                    )
                    assertEquals(NewLineKey.Enter, it.newLineKey.value)
                    assertEquals(null, it.sidebarSettings.state.value.activeLeft)
                    assertEquals(ToolWindowId.HistoryIndex, it.sidebarSettings.state.value.activeRight)
                    assertEquals(30, it.sidebarSettings.state.value.leftWidth)
                    val turnModel = OpenAiModelId("gpt-6.3-astra")
                    it.viewModel.newSession.updateModel(turnModel)
                    it.viewModel.newSession.settings.first { value ->
                        (value.providerConfig as? AgentProviderSelection.Responses)?.model == turnModel
                    }
                    val session = it.viewModel.submitTestSession()
                    assertTrue(session.rootAgentId.value >= 0)
                }
            } finally { withContext(NonCancellable) { deleteTestDirectory(home) } }
        }
    }
    test("cancelling the renderer finishes host cleanup cleanly") {
        repeat(8) {
            coroutineScope {
                val home = Path(SystemTemporaryDirectory, "kodex-cutover-cancel-${Random.nextLong()}")
                val entered = CompletableDeferred<Unit>()
                try {
                    Fs.createDirectories(home)
                    val work = launch {
                        withKodexApplication(
                            home, home,
                            createClient = { applicationClient() }, createLoginClient = { ApplicationLoginClient },
                        ) { entered.complete(Unit); awaitCancellation() }
                    }
                    entered.await()
                    work.cancelAndJoin()
                } finally { deleteTestDirectory(home) }
            }
        }
    }
    for (rendererFails in listOf(false, true)) {
        test("client cleanup failure preserves renderer failure=$rendererFails") {
            coroutineScope {
                val home = Path(SystemTemporaryDirectory, "kodex-cutover-cleanup-${Random.nextLong()}")
                var closed = false
                try {
                    Fs.createDirectories(home)
                    val caught = assertFailsWith<IllegalStateException> {
                        withKodexApplication(
                            home, home,
                            createClient = {
                                object : OpenAiClient by applicationClient() {
                                    override fun close() {
                                        closed = true
                                        error("cleanup failure")
                                    }
                                }
                            },
                            createLoginClient = { ApplicationLoginClient },
                        ) { if (rendererFails) throw RendererFailure(Unit) }
                    }
                    assertTrue(closed)
                    assertEquals(if (rendererFails) "renderer failure" else "cleanup failure", caught.message)
                    if (rendererFails) {
                        fun containsCleanup(error: Throwable): Boolean =
                            error.message == "cleanup failure" ||
                                error.suppressedExceptions.any(::containsCleanup) ||
                                error.cause?.takeIf { it !== error }?.let(::containsCleanup) == true
                        assertTrue(containsCleanup(caught))
                    }
                } finally { withContext(NonCancellable) { deleteTestDirectory(home) } }
            }
        }
    }
}

// Retain the actual Throwable for suppressed-failure assertions: debug stack-trace
// recovery may otherwise copy IllegalStateException at each coroutine boundary.
private class RendererFailure(val marker: Unit) : IllegalStateException("renderer failure")
