package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.stream.InMemoryStreamService

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val backendStartupTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (firstAccess in listOf("catalog", "create")) {
        test("settings auth model and global startup leave kodex.db absent until $firstAccess and never create sessions directory") {
            withTimeout(30.seconds) {
                val home = Path(SystemTemporaryDirectory, "kodex-backend-startup-${Random.nextLong()}")
                val database = Path(home, "kodex.db")
                val sessions = Path(home, "sessions")
                try {
                    withBackendServices(
                        home, Path(home, "codex"), Path(home, "agents"),
                        defaults = defaultBackendSettings().copy(
                            newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                        ),
                        createLoginClient = { ServicesTestLogin() },
                        createClient = {
                            mockOpenAiClient {
                                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                            }
                        },
                        broker = InMemoryMqBroker(),
                        streamService = InMemoryStreamService(),
                    ) { services ->
                        services.global.getSettings()
                        services.global.getAuthentication()
                        services.global.getModels()
                        services.global.getMcpServers()
                        assertNull(SystemCoroutineFileSystem.metadataOrNull(database))
                        assertNull(SystemCoroutineFileSystem.metadataOrNull(sessions))
                        var createdId: AgentId? = null
                        if (firstAccess == "catalog") {
                            assertEquals(emptyList(), services.global.getSessionCatalog(false))
                        } else {
                            createdId = services.global.createSession(home)
                            assertEquals(AgentId(1), createdId)
                        }
                        assertTrue(SystemCoroutineFileSystem.metadataOrNull(database)?.isRegularFile == true)
                    }
                    assertNull(SystemCoroutineFileSystem.metadataOrNull(sessions))
                    if (firstAccess == "create") {
                        // Reopening the same persisted entry uses the new host's
                        // one on-demand repository, not a per-tab root.
                        withBackendServices(
                            home, Path(home, "codex"), Path(home, "agents"),
                            createLoginClient = { ServicesTestLogin() },
                            createClient = {
                                mockOpenAiClient {
                                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                                }
                            },
                            broker = InMemoryMqBroker(),
                            streamService = InMemoryStreamService(),
                        ) { services ->
                            val agentId = AgentId(1)
                            services.runtime.keepAgentAlive(agentId)
                            assertEquals(0, services.runtime.getLatestIndex(agentId))
                            assertTrue(services.global.getSessionCatalog(false).single().isActive)
                        }
                    }
                } finally {
                    removeStartupTree(home)
                }
            }
        }
    }
}

private suspend fun removeStartupTree(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeStartupTree(it) }
    SystemCoroutineFileSystem.delete(path)
}
