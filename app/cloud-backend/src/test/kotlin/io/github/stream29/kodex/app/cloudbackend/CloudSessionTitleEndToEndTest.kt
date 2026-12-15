package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

val cloudSessionTitleEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one title authority across active Responses and ACP turns and across backend nodes") {
        val peer = ControlledAcpPeer()
        val titleGates = Channel<CompletableDeferred<String>>(Channel.UNLIMITED)
        val releaseResponses = CompletableDeferred<Unit>()
        val responseStarted = CompletableDeferred<Unit>()
        val titleRequests = AtomicInteger()
        val catalog = ModelsResponse(BuiltInModelCatalog + BuiltInModelCatalog.first().copy(slug = OpenAiModelId("test-model")))
        withTimeout(60.seconds) {
            withDualCloudBackend(
                ManagedTwoPieceStack.fromEnvironment(),
                enableSessionTitles = true,
                acpPeer = peer,
                clientA = {
                    mockOpenAiClient {
                        fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(catalog) }
                        createResponse { request ->
                            assertEquals(DefaultSessionTitleModel, request.model)
                            flow {
                                titleRequests.incrementAndGet()
                                val title = CompletableDeferred<String>()
                                titleGates.send(title)
                                emit(ResponsesStreamEvent.Completed(Response(id = "title", outputText = title.await())))
                            }
                        }
                    }
                },
                clientB = {
                    mockOpenAiClient {
                        fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(catalog) }
                        createResponse {
                            flow {
                                responseStarted.complete(Unit)
                                releaseResponses.await()
                                emitAll(assistantFinalFlow("Responses done"))
                            }
                        }
                    }
                },
            ) { ctx ->
                val write = ctx.nodeA.services.agent
                val read = ctx.nodeB.services.agent
                val turns = ctx.nodeB.turnStore
                val repo = ctx.nodeA.services.sessionRepository as PostgresKodexSessionRepository
                val responses = createInitializedUnopenedRootAgent(ctx)
                val acp = ctx.createAcpRoot()
                val changes = ctx.nodeB.services.global.unifiedSessionCatalogNonce().produceIn(this)
                try {
                    changes.receive()
                    suspend fun awaitName(id: AgentId, title: String) {
                        withTimeout(8.seconds) {
                            do {
                                changes.receive()
                            } while (read.getSessionName(id) != title)
                        }
                    }
                    HttpClient(CIO).use { http ->
                        http.submitToA15(ctx, responses, "Name the Responses session")
                        val responsesTitle = titleGates.receive()
                        responseStarted.await()
                        assertIs<TurnState.Active>(turns.getTurnState(responses))
                        responsesTitle.complete("Responses session title")
                        awaitName(responses, "Responses session title")
                        assertIs<TurnState.Active>(turns.getTurnState(responses))
                        write.renameSession(responses, "Session 42")
                        awaitName(responses, "Session 42")
                        releaseResponses.complete(Unit)
                        turns.subscribeTurnState(responses).first { it == TurnState.NotActive }
                        val storage = repo.getAgentStorage(responses) as MutableKodexAgentStorage
                        val revertLease = "test-title-revert"
                        val (_, frontier) = storage.beginTurn(revertLease)
                        storage.revertTo(frontier.revertClock, frontier.turnClock, 0, expectedLeaseId = revertLease)
                        storage.stopTurn(frontier.turnClock, revertLease)
                        assertEquals("Session 42", read.getSessionName(responses))

                        http.submitToA15(ctx, acp, "Name the ACP session")
                        val acpTitle = titleGates.receive()
                        val prompt = peer.nextPrompt("Name the ACP session")
                        peer.update(prompt, buildJsonObject {
                            put("sessionUpdate", "session_info_update")
                            put("title", "Ignored remote title")
                        })
                        assertNull(read.getSessionName(acp))
                        acpTitle.complete("Native title for ACP")
                        awaitName(acp, "Native title for ACP")
                        assertIs<TurnState.Active>(turns.getTurnState(acp))
                        peer.message(prompt, "ACP done")
                        peer.finish(prompt)
                        turns.subscribeTurnState(acp).first { it == TurnState.NotActive }
                        assertEquals("Native title for ACP", read.getSessionName(acp))

                        val rootSettings = storage.getSettingsAt(0)
                        val child = repo.createChild(responses, rootSettings.cwd, rootSettings.runner.providerConfig).agentId
                        checkNotNull(repo.openAgentStorage(child) {}).initialize(
                            KodexAgentSettings(cwd = rootSettings.cwd, runner = rootSettings.runner, name = "Child name"),
                        )
                        http.submitToA15(ctx, child, "Child input must not start a title request")
                        withTimeout(8.seconds) {
                            while (checkNotNull(repo.getAgentStorage(child)).currentHead().headIndex == 0) delay(10)
                        }
                        assertEquals(2, titleRequests.get())
                    }
                } finally {
                    releaseResponses.complete(Unit)
                    changes.cancel()
                }
            }
        }
    }
}
