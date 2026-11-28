package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val scheduleRunnerRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("a failed due-row read retries the repository and delivers once after repair") {
        withTimeout(15.seconds) {
            val due = Instant.parse("2026-11-18T00:00:00Z")
            val observeAttempts = MutableStateFlow(false)
            val dueReads = MutableStateFlow(0)
            val brokenRow = MutableStateFlow(true)
            val clock = object : Clock {
                override fun now(): Instant {
                    if (observeAttempts.value) dueReads.update { it + 1 }
                    return due
                }
            }
            val client = mockOpenAiClient {
                createResponse {
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("done")),
                        )),
                        ResponsesStreamEvent.Completed(Response(id = "schedule-delivered", endTurn = true)),
                    )
                }
            }
            testKodexAgentDependencies(client, clock).use { dependencies ->
                val broker = InMemoryMqBroker()
                val schedules = InMemoryScheduleRepository(
                    beforeListDue = {
                        if (brokenRow.value) error("malformed fixture timestamp")
                    },
                )
                val backend = InMemoryBackendPersistence(
                    owner = this,
                    dependencies = dependencies,
                    broker = broker,
                    scheduleRepository = schedules,
                )
                try {
                    val sessions = backend.sessions
                    val agentId = sessions.create()
                    val session = sessions.open(agentId)
                    session.runtime.modify { it.initialize(KodexAgentSettings(OpenAiModelId("test-model"))) }
                    schedules.create(agentId, due, null, "retry fixture", due)
                    observeAttempts.value = true
                    backend.startScheduleRunner(AgentEventBus(backend.sessionRepository, broker))
                    // Each attempt reads the clock to wake and select due rows.
                    // The third read is already a second attempt, before we repair the row.
                    dueReads.first { it >= 3 }
                    assertFalse(backend.runnerFailure.isCompleted)
                    observeAttempts.value = false
                    brokenRow.value = false
                    while (schedules.list(agentId).isNotEmpty()) delay(20)
                    session.runtime.state.first { it == KodexAgentStateValue.AssistantMessage }
                    val persisted = session.storage.countCommitsIn(
                        0..session.storage.latestIndex(),
                        setOf(AgentCommitType.EventSchedule),
                    )
                    assertEquals(1, persisted)
                    assertFalse(backend.runnerFailure.isCompleted)
                } finally {
                    backend.closeAndDrain()
                }
            }
        }
    }
}
