package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.test.deleteTestDirectory
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
                            home, home, Path(home, "codex"), Path(home, "agents"),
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
                    home, home, Path(home, "missing-codex"), Path(home, "missing-agents"),
                    createClient = { applicationClient() }, createLoginClient = { ApplicationLoginClient },
                ) {
                    assertFalse(Fs.exists(Path(home, "missing-agents")))
                    assertEquals(Fs.resolve(home).toString(), it.viewModel.newSession.settings.value.cwd?.path)
                    "rendered"
                }
                assertEquals("rendered", value)
            } finally { deleteTestDirectory(home) }
        }
    }
    test("custom Home reads current settings and creates a Session") {
        coroutineScope {
            val home = Path(SystemTemporaryDirectory, "kodex-cutover-upgrade-${Random.nextLong()}")
            try {
                Fs.createDirectories(home)
                Fs.writeString(Path(home, "settings.yml"), """
                    backend:
                      new_session: {model: configured-model}
                      session_title: {enabled: false}
                    frontend:
                      new_line_key: enter
                      sidebars: {active_left: null, active_right: history_index}
                """.trimIndent())
                withKodexApplication(
                    home, home, Path(home, "codex"), Path(home, "agents"), applicationWidth = 120,
                    createClient = { applicationClient() }, createLoginClient = { ApplicationLoginClient },
                ) {
                    assertTrue(Fs.exists(Path(home, "settings.yml")))
                    assertFalse(Fs.exists(Path(home, "settings.backend.yml")))
                    assertFalse(Fs.exists(Path(home, "settings.frontend.cli.yml")))
                    assertEquals(
                        "configured-model",
                        assertIs<AgentProviderSelection.Responses>(
                            it.viewModel.newSession.settings.value.providerConfig).model.value,
                    )
                    assertEquals(NewLineKey.Enter, it.newLineKey.value)
                    assertEquals(null, it.sidebarSettings.state.value.activeLeft)
                    assertEquals(ToolWindowId.HistoryIndex, it.sidebarSettings.state.value.activeRight)
                    assertEquals(30, it.sidebarSettings.state.value.leftWidth)
                    // Select the mock catalog's model before starting the first real backend turn.
                    it.viewModel.newSession.updateModel(OpenAiModelId("test-model"))
                    it.viewModel.newSession.settings.first { value ->
                        (value.providerConfig as? AgentProviderSelection.Responses)?.model == OpenAiModelId("test-model")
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
                            home, home, Path(home, "codex"), Path(home, "agents"),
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
                            home, home, Path(home, "codex"), Path(home, "agents"),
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
