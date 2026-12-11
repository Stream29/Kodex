package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FakeRpcSupportTest {
    @Test
    fun commandAdmissionDeduplicatesAndExecutionFailureUsesTurnErrors() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Test", emptyMap())
            val agent = backend.agent
            val head = agent.getHead(id)
            assertEquals(head, agent.observeHead(id).first())
            assertEquals(TurnState.NotActive, agent.observeTurnState(id).first())
            assertTrue(agent.observeControlsSnapshot(id).first().commands.isEmpty())

            val liveErrors = async { agent.observeTurnErrors(id).first() }
            runCurrent()
            val request = TurnControlRequests.AtEpoch(Uuid.random().toString(), RevertClock(head.revertClock.value + 1))
            val receipt = agent.resume(id, request)
            assertEquals(request.commandId, receipt.commandId)
            assertEquals(request.commandId, liveErrors.await().commandId)
            assertEquals(receipt, agent.resume(id, request))
            val conflict = assertFailsWith<BusinessCallException> { agent.compact(id, request) }
            assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, conflict.reportedError?.code)
            assertEquals(head, agent.getHead(id))
        }
    }

    @Test
    fun newTurnErrorSubscriptionDoesNotReplayMissedFailures() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Test", emptyMap())
            val missed = TurnError("missed", "resume", "failed", "not replayed")
            val live = missed.copy(commandId = "live")
            backend.emitTurnError(id, missed)
            val errors = async { backend.agent.observeTurnErrors(id).first() }
            runCurrent()
            backend.emitTurnError(id, live)
            assertEquals(live, errors.await())
        }
    }

    @Test
    fun oneTypedContentStreamReplaysFromTheRequestedOffset() = runTest {
        val firstDelta = CompletableDeferred<Unit>()
        val finishResponse = CompletableDeferred<Unit>()
        withFakeBackendServices(
            Path("."),
            response = {
                val item = ResponseItem.Message(ResponseItemId("answer"), MessageRole.Assistant, emptyList())
                emit(ResponsesStreamEvent.OutputItemAdded(0, item))
                emit(ResponsesStreamEvent.OutputTextDelta("answer", 0, 0, "héllo"))
                firstDelta.complete(Unit)
                finishResponse.await()
                fakeTestAnswer()
            },
        ) { backend ->
            val id = backend.seedHistory(Path("."), "Test", emptyMap())
            val agent = backend.agent
            val start = agent.getHead(id)
            agent.submit(id, TurnControlRequests.Submit(Uuid.random().toString(), listOf(ContentItem.InputText("hello"))))
            val active = agent.observeTurnState(id).filterIsInstance<TurnState.Active>().first {
                (it.phase as? TurnPhase.RequestLlm)?.stream != null
            }
            val stream = checkNotNull(assertIs<TurnPhase.RequestLlm>(active.phase).stream)
            firstDelta.await()
            val frames = agent.observeStreamingContent(id, stream.streamingCursor()).take(3).toList()
            assertEquals(stream.streamingCursor(), assertIs<StreamingContentFrame.Snapshot>(frames[0]).cursor)
            assertIs<StreamingDelta.PartStarted>(assertIs<StreamingContentFrame.Delta>(frames[1]).delta)
            val text = assertIs<StreamingContentFrame.Delta>(frames[2])
            assertEquals("héllo", assertIs<StreamingDelta.MessageDelta>(text.delta).text)
            val resumed = agent.observeStreamingContent(id, text.cursor).take(2).toList()
            assertEquals(text.cursor, assertIs<StreamingContentFrame.Snapshot>(resumed[0]).cursor)
            assertEquals(text, resumed[1])
            finishResponse.complete(Unit)
            agent.observeTurnState(id).first { it == TurnState.NotActive }
            assertTrue(agent.getHead(id).headIndex > start.headIndex)
        }
    }

    @Test
    fun frontendFixtureUsesDecoratedClientAndClosesItsOwner() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(15.seconds) {
                val headRead = CompletableDeferred<AgentId>()
                val fixture = startFakeRpcFrontendFixture(this, decorate = { client ->
                    object : BusinessHttpClient by client {
                        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B) =
                            client.snapshots(route, parameters, body).onEach {
                                if (route == StatelessAgentRoutes.headChanges) {
                                    headRead.complete((parameters as BusinessParameters.Agent).agentId)
                                }
                            }
                    }
                })
                try {
                    val session = fixture.create("Renamed fixture")
                    assertEquals("Renamed fixture", session.settings.value.name)
                    assertEquals(session.agentId, headRead.await())
                    val index = fixture.backend.agent.getHead(session.agentId).headIndex
                    assertEquals(index, fixture.agentBusiness.getHead(session.agentId).headIndex)
                    val spawned = fixture.sessionBusiness.spawnSession(
                        SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, fixture.root.toString())),
                    )
                    assertIs<SessionSpawnResult.Created>(spawned)
                } finally {
                    fixture.closeAndJoin()
                }
                assertTrue(!SystemFileSystem.exists(fixture.root))
            }
        }
    }
}
