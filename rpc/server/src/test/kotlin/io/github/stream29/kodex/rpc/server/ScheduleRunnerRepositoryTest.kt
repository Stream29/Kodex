@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val scheduleRunnerRepositoryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("managed ACP-runner schedules use unified session metadata and cascade on session delete") {
        withTestDependencies(Clock.System) { dependencies ->
            val backend = InMemoryBackendPersistence(this, dependencies)
            try {
                val sessions = backend.sessions
                val cwd = AgentCwd(FixtureDaemonId, "/acp/work")
                val provider = AgentProviderConfig.Acp("acp-1")
                val agentId = sessions.create(cwd, provider)
                val storage = checkNotNull(sessions.getAgentStorage(agentId))
                storage.initialize(
                    KodexAgentSettings(
                        cwd = cwd,
                        runner = AgentRunnerSettings.fresh(provider),
                    ),
                )
                sessions.renameSession(agentId, "ACP workspace")
                val schedules = backend.scheduleRepository
                val original = schedules.create(
                    agentId,
                    ScheduleTriggerSpec.At(Clock.System.now() + 60.seconds),
                    "before",
                )
                val updated = schedules.update(original.scheduleId, description = "after")
                assertEquals(original.copy(description = "after"), updated)
                val actual = backend.listManagedSchedules().single()
                assertNotNull(actual.createdAt)
                assertNotNull(actual.updatedAt)
                assertEquals(
                    ManagedScheduleEntry(
                        checkNotNull(updated),
                        sessionName = "ACP workspace",
                        cwd = "/acp/work",
                        environmentId = FixtureDaemonId,
                        environmentOnline = true,
                        createdAt = actual.createdAt,
                        updatedAt = actual.updatedAt,
                    ),
                    actual,
                )
                assertTrue(schedules.delete(original.scheduleId))
                assertTrue(backend.listManagedSchedules().isEmpty())
                schedules.create(agentId, ScheduleTriggerSpec.At(original.triggerAt), "delete with session")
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
        withServices { services, _ ->
            val global = services.global
            val root = global.spawnTestSession()
            val storage = checkNotNull(services.sessionRepository.getAgentStorage(root))
            val initialSettings = storage.getSettingsAt(storage.latestIndex())
            val updates = Channel<List<ManagedScheduleEntry>>(Channel.UNLIMITED)
            val observer = launch { global.getSchedulesFlow().collect { updates.send(it) } }
            try {
                assertTrue(updates.receive().isEmpty())
                val saved = global.createSchedule(root, ScheduleTriggerSpec.DelaySeconds(3_600), "fixture")
                val firstSchedule = updates.receive().single()
                assertNotNull(firstSchedule.createdAt)
                assertNotNull(firstSchedule.updatedAt)
                assertEquals(
                    ManagedScheduleEntry(
                        saved,
                        sessionName = null,
                        cwd = initialSettings.cwd.path,
                        environmentId = FixtureDaemonId,
                        environmentOnline = true,
                        createdAt = firstSchedule.createdAt,
                        updatedAt = firstSchedule.updatedAt,
                    ),
                    firstSchedule,
                )
                global.spawnTestSession()
                assertNull(withTimeoutOrNull(200.milliseconds) { updates.receive() })
                services.agent.renameSession(root, "renamed")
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
            withTestDependencies(clock) { dependencies ->
                val backend = InMemoryBackendPersistence(
                    owner = this,
                    dependencies = dependencies,
                    scheduleRepositoryFactory = { isChild ->
                        TestScheduleRepository(
                            beforeListDue = {
                                if (brokenRow.value) error("malformed fixture timestamp")
                            },
                            isChildAgent = isChild,
                            clock = dependencies.clock,
                        )
                    },
                )
                try {
                    val sessions = backend.sessions
                    val schedules = backend.scheduleRepository
                    val agentId = sessions.create(FixtureCwd, FixtureProvider)
                    checkNotNull(sessions.getAgentStorage(agentId)).initialize(FixtureAgentSettings)
                    schedules.create(agentId, ScheduleTriggerSpec.At(due), "retry fixture")
                    observeAttempts.value = true
                    backend.startScheduleRunner(
                        AgentEventBus(
                            agents = backend.sessionRepository,
                            turnStore = backend.sessionRepository.turnStore,
                            answerTransaction = backend.answerTransaction,
                            checkAdmission = backend::ensureAdmission,
                        ),
                    )
                    // Each attempt reads the clock to wake and select due rows.
                    // The third read is already a second attempt, before we repair the row.
                    dueReads.first { it >= 3 }
                    assertFalse(backend.runnerFailure.isCompleted)
                    observeAttempts.value = false
                    brokenRow.value = false
                    while (schedules.list(agentId).isNotEmpty()) delay(20)
                    val controls = backend.sessionRepository.turnStore.listControlsWithVersion(agentId)
                    val steer = assertIs<TurnControl.Steer>(controls.commands.single())
                    val event = assertIs<StableScheduleEvent>(steer.events.single())
                    assertEquals("retry fixture", event.description)
                    assertFalse(backend.runnerFailure.isCompleted)
                } finally {
                    backend.closeAndDrain()
                }
            }
        }
    }
}

private suspend fun CoroutineScope.withTestDependencies(
    clock: Clock,
    block: suspend CoroutineScope.(KodexAgentDependencies) -> Unit,
) {
    val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } }
    val catalog = ownedProviderModelCatalog(
        client = client,
        config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")),
    )
    val contextSettings = MutableStateFlow<AgentContextSettings>(
        object : AgentContextSettings {
            override val agentsHome: Path = Path("/agents")
            override val kodexHome: Path = Path("/kodex")
            override val codexHome: Path = Path("/codex")
            override val sources: AgentContextSourceSettings = AgentContextSourceSettings()
        },
    )
    KodexAgentDependencies(
        providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
        client = client,
        modelCatalog = catalog,
        contextSettings = contextSettings,
        clock = clock,
    ).use { dependencies ->
        block(dependencies)
    }
}
