@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cloudNotificationHookDispatcherTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("turn completion reads the named ordinal in the exact commit group") {
        runTest {
            withDispatcher { fixture ->
                val commentary = StableAssistantMessage(listOf(ContentItem.OutputText("working")), phase = MessagePhase.Commentary)
                val final = StableAssistantMessage(listOf(ContentItem.OutputText("done")))
                val index = fixture.commit(commentary, final)
                fixture.commit(StableAssistantMessage(listOf(ContentItem.OutputText("unrelated later turn"))))
                val epoch = fixture.storage.currentHead().revertClock
                fixture.events.emit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, index, 99))
                fixture.events.emit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, index, 1))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopAssistantMessage,
                    Notification.Stop.AssistantMessage(fixture.rootId, final, fixture.agentId),
                )
            }
        }
    }

    test("only a still-unanswered AskUser creation dispatches from the latest A-track snapshot") {
        runTest {
            withDispatcher { fixture ->
                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope?")))
                val answered = fixture.storage.createAskUser(questions)
                val unanswered = fixture.storage.createAskUser(questions)
                fixture.storage.answerAskUser(
                    answered.askId,
                    RequestUserInputResponse(mapOf("scope" to RequestUserInputAnswer(listOf("local")))),
                )
                val epoch = fixture.storage.currentHead().revertClock
                fixture.events.emit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, answered.askId))
                fixture.events.emit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, unanswered.askId))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.AskUserCreated,
                    Notification.AskUserCreated(fixture.rootId, unanswered, fixture.agentId),
                )
            }
        }
    }

    test("a live TurnError reaches the error hook without an assistant commit") {
        runTest {
            withDispatcher { fixture ->
                val epoch = fixture.storage.currentHead().revertClock
                val error = TurnError("command-7", "resume", "FAILED", "Unable to resume")
                fixture.events.emit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, error))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopUnhandledError,
                    Notification.Stop.UnhandledError(fixture.rootId, error.message, fixture.agentId),
                )
            }
        }
    }

    test("events from a discarded generation are dropped even when their commit index is reused") {
        runTest {
            withDispatcher { fixture ->
                val old = StableAssistantMessage(listOf(ContentItem.OutputText("discarded")))
                val fresh = StableAssistantMessage(listOf(ContentItem.OutputText("replacement")))
                val original = fixture.storage.currentHead()
                val index = fixture.commit(old)
                assertTrue(fixture.events.tryEmit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, original.revertClock, index, 0)))
                val frontier = fixture.storage.currentMainTrackFrontier()
                val reverted = fixture.storage.revertTo(frontier.revertClock, frontier.turnClock, original.headIndex)
                assertEquals(index, fixture.commit(fresh))
                assertTrue(fixture.events.tryEmit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, reverted.revertClock, index, 0)))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopAssistantMessage,
                    Notification.Stop.AssistantMessage(fixture.rootId, fresh, fixture.agentId),
                )
            }
        }
    }

    test("a deleted Agent cannot dispatch hooks") {
        runTest {
            withDispatcher { fixture ->
                val epoch = fixture.storage.currentHead().revertClock
                fixture.deleted = true
                fixture.events.emit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, TurnError("command-8", "resume", "FAILED", "Gone")))
                runCurrent()
                assertTrue(fixture.delivered.isEmpty())
            }
        }
    }
}

private suspend fun CoroutineScope.withDispatcher(block: suspend (DispatcherFixture) -> Unit) {
    val fixture = DispatcherFixture(this)
    fixture.dispatcher.start()
    try {
        assertEquals(1, fixture.events.subscriptionCount.value)
        block(fixture)
    } finally {
        fixture.dispatcher.closeAndJoin()
    }
}

private class DispatcherFixture(scope: CoroutineScope) {
    val agentId = AgentId(17)
    val rootId = AgentId(2)
    private val settings = KodexAgentSettings(
        AgentCwd("test-env", "/work"),
        runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )
    val storage = InMemoryKodexAgentStorage(settings, agentId)
    var deleted = false
    private val agents = object : AgentReadService {
        override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
            if (agentId == this@DispatcherFixture.agentId && !deleted) StoredAgent(agentId, rootId, rootId, completed = false) else null

        override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? =
            getAgentRecord(agentId)?.let { settings.cwd }

        override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
            getAgentRecord(agentId)?.let { storage }
    }
    val events = MutableSharedFlow<CloudNotificationHookEvent>(extraBufferCapacity = 4)
    val delivered = mutableListOf<Pair<NotificationHookType, Notification>>()
    private val hooks = NotificationHookType.entries.map { NotificationHook(it.name, setOf(it), "capture", "test-env") }
    val dispatcher = CloudNotificationHookDispatcher(scope, events, { hooks }, agents) { hook, payload ->
        delivered += hook.types.single() to Json.decodeFromString<Notification>(payload)
    }

    fun assertDelivered(type: NotificationHookType, notification: Notification) {
        assertEquals(type to notification, delivered.single())
    }

    suspend fun commit(vararg commits: AgentCommit): Int {
        val (_, frontier) = storage.beginTurn()
        return storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
    }
}
