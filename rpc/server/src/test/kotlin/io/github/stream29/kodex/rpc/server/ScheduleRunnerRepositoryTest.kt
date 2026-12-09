package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.inmemory.InMemoryScheduleRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val scheduleRunnerRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("managed ACP-runner schedules use unified session metadata and cascade on session delete") {
        testKodexAgentDependencies(mockOpenAiClient { }, Clock.System).use { dependencies ->
            val backend = InMemoryBackendPersistence(this, dependencies)
            try {
                val sessions = backend.sessions
                val agentId = sessions.create(FixtureDaemonId)
                val session = sessions.open(agentId)
                session.runtime.modify {
                    it.initialize(
                        KodexAgentSettings(
                            environmentId = FixtureDaemonId,
                            cwd = "/acp/work",
                            name = "ACP workspace",
                            runner = AgentRunnerSettings.Acp(clientConfigId = "acp-1"),
                        ),
                    )
                }
                val schedules = backend.scheduleRepository
                val original = schedules.create(agentId, Clock.System.now() + 60.seconds, null, "before", Clock.System.now())
                val updated = schedules.update(original.scheduleId) { it.copy(description = "after") }
                assertEquals(original.copy(description = "after"), updated)
                assertEquals(
                    ManagedScheduleEntry(
                        checkNotNull(updated),
                        sessionName = "ACP workspace",
                        cwd = "/acp/work",
                        environmentId = FixtureDaemonId,
                        environmentOnline = true,
                    ),
                    backend.listManagedSchedules().single(),
                )
                assertTrue(schedules.delete(original.scheduleId))
                assertTrue(backend.listManagedSchedules().isEmpty())
                schedules.create(agentId, original.triggerAt, null, "delete with session", Clock.System.now())
                val beforeCascade = schedules.changesNonce.value
                sessions.delete(agentId)
                assertTrue(schedules.changesNonce.value > beforeCascade)
                assertTrue(backend.listManagedSchedules().isEmpty())
            } finally {
                backend.closeAndDrain()
            }
        }
    }

    test("managed catalog observes session rename and cascade without repeating unchanged snapshots") {
        lateinit var persistence: InMemoryBackendPersistence
        withServices(onPersistenceCreated = { persistence = it }) { services, _ ->
            val global = services.global
            val root = global.createSession(".", FixtureDaemonId)
            val storage = services.sessionRepository.open(root).storage
            val initialSettings = storage.getSettingsAt(storage.latestIndex())
            val updates = Channel<List<ManagedScheduleEntry>>(Channel.UNLIMITED)
            val observer = launch { global.getSchedulesFlow().collect { updates.send(it) } }
            try {
                assertTrue(updates.receive().isEmpty())
                val saved = global.createSchedule(root, ScheduleTriggerSpec.DelaySeconds(3_600), "fixture")
                assertEquals(
                    ManagedScheduleEntry(
                        saved, sessionName = initialSettings.name, cwd = initialSettings.cwd,
                        environmentId = FixtureDaemonId, environmentOnline = true,
                    ),
                    updates.receive().single(),
                )
                global.createSession(".", FixtureDaemonId)
                assertNull(withTimeoutOrNull(200.milliseconds) { updates.receive() })
                assertTrue(services.runtime.compareAndSetSettings(root, initialSettings, initialSettings.copy(name = "renamed")))
                val renamed = updates.receive().single()
                assertEquals("renamed", renamed.sessionName)
                assertEquals(saved, renamed.record)
                assertTrue(global.deleteSession(root))
                assertTrue(updates.receive().isEmpty())
                assertTrue(global.listAllSchedules().isEmpty())
            } finally {
                observer.cancelAndJoin()
            }
        }
    }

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
                val schedules = InMemoryScheduleRepository(
                    beforeListDue = {
                        if (brokenRow.value) error("malformed fixture timestamp")
                    },
                )
                val backend = InMemoryBackendPersistence(
                    owner = this,
                    dependencies = dependencies,
                    scheduleRepository = schedules,
                )
                try {
                    val sessions = backend.sessions
                    val agentId = sessions.create()
                    val session = sessions.open(agentId)
                    session.runtime.modify {
                        it.initialize(
                            KodexAgentSettings(
                                environmentId = FixtureDaemonId,
                                runner = AgentRunnerSettings.Responses(model = OpenAiModelId("test-model")),
                            ),
                        )
                    }
                    schedules.create(agentId, due, null, "retry fixture", due)
                    observeAttempts.value = true
                    backend.startScheduleRunner(AgentEventBus(backend.sessionRepository))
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
