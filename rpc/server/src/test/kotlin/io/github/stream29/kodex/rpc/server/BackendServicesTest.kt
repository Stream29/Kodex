@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionStore
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.*
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.*
import io.ktor.http.URLBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.withService
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val backendServicesTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("single-instance settings reload, groups and in-process notifications work without MQ broker") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            val old = services.global.getSettings()
            val updated = old.copy(sessionTitle = SessionTitleSettings(enabled = !old.sessionTitle.enabled))
            assertTrue(services.global.compareAndSetSettings(old, old))
            assertTrue(services.global.compareAndSetSettings(old, updated))
            assertFalse(services.global.compareAndSetSettings(old, old))
            services.global.getSettingsFlow().first { it == updated }

            val frontend = services.global.getFrontendSettings()
            val nextFrontend = frontend.copy(newLineKey = NewLineKey.Enter)
            assertTrue(services.global.compareAndSetFrontendSettings(frontend, nextFrontend))
            services.global.getFrontendSettingsFlow().first { it == nextFrontend }

            val disk = UnifiedSettingsStore.open(home, old)
            val reloaded = disk.backendStore.update { it.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-reloaded")) }
            assertTrue(disk.compareAndSetFrontend(nextFrontend, frontend))
            services.settings.reloadSettings()
            services.global.getSettingsFlow().first { it == reloaded }
            services.global.getFrontendSettingsFlow().first { it == frontend }

            val groupNonce = services.global.getSessionGroupsNonceFlow().first()
            val groupChanged = async(start = CoroutineStart.UNDISPATCHED) {
                services.global.getSessionGroupsNonceFlow().first { it != groupNonce }
            }
            val agentId = services.global.spawnTestSession(home.toString())
            groupChanged.await()
            assertEquals(agentId, services.global.getSessionCatalog(false).single().rootAgentId)

            val stop = async(start = CoroutineStart.UNDISPATCHED) {
                services.notifications.filterIsInstance<Notification.Stop.AssistantMessage>().first()
            }
            assertEquals(1, services.notificationSubscriptionCount.value)
            services.runtime.submit(agentId, listOf(ContentItem.InputText("question")))
            assertEquals(agentId, stop.await().agentId)
            assertEquals(0, services.notificationSubscriptionCount.value)
        }
    }

    test("AgentId RPC resolves root and child owners and rejects child AgentId on session operations") {
        var persistenceRef: InMemoryBackendPersistence? = null
        withServices(onPersistenceCreated = { persistence ->
            persistenceRef = persistence
            for ((id, title) in listOf(AgentId(90) to "Root 90", AgentId(12) to "Unrelated root")) {
                persistence.sessions.seedAgent(
                    agentId = id,
                    rootAgentId = id,
                    parentAgentId = null,
                    initialSettings = FixtureAgentSettings.copy(
                        name = title,
                        requestUserInputMode = RequestUserInputMode.AskUser,
                    ),
                )
            }
            persistence.sessions.seedAgent(
                agentId = AgentId(91),
                rootAgentId = AgentId(90),
                parentAgentId = AgentId(90),
                initialSettings = FixtureAgentSettings.copy(
                    name = "The child",
                    requestUserInputMode = RequestUserInputMode.AskUser,
                ),
            )
        }) { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                assertFailsWith<AgentNotFound> { runtime.keepAgentAlive(AgentId(999)) }
                assertFailsWith<AgentNotActive> { runtime.getLatestIndex(AgentId(90)) }
                assertEquals(
                    mapOf(AgentId(90) to "Root 90", AgentId(12) to "Unrelated root"),
                    global.getSessionCatalog(true).associate { it.rootAgentId to it.name },
                )
                assertFalse(global.getSessionCatalog(true).any { it.isActive })
                runtime.keepAgentAlive(AgentId(91))
                assertFalse(global.getSessionCatalog(true).any { it.isActive })
                runtime.keepAgentAlive(AgentId(90))
                assertEquals(AgentId(90), global.getSessionCatalog(true).single { it.isActive }.rootAgentId)
                assertFailsWith<AgentNotActive> { runtime.getLatestIndex(AgentId(12)) }
                assertFailsWith<SessionNotFound> { global.archiveSession(AgentId(91)) }
                assertFailsWith<SessionNotFound> { global.unarchiveSession(AgentId(91)) }
                assertFailsWith<SessionNotFound> { global.deleteSession(AgentId(91)) }
                runtime.completeAgent(AgentId(90))
                assertEquals(listOf(AgentId(90)), global.getSessionCatalog(true).filter { it.archived }.map { it.rootAgentId })
                assertEquals(listOf(AgentId(12)), global.getSessionCatalog(false).map { it.rootAgentId })
                global.unarchiveSession(AgentId(90))
                global.archiveSession(AgentId(90))
                assertEquals(listOf(AgentId(90)), global.getSessionCatalog(true).filter { it.archived }.map { it.rootAgentId })
                global.unarchiveSession(AgentId(90))
                assertFalse(checkNotNull(persistenceRef).sessions.getAgentRecord(AgentId(90))!!.completed)
                val delivered = async(start = CoroutineStart.UNDISPATCHED) {
                    services.notifications.filterIsInstance<Notification.AskUserCreated>().first()
                }
                runtime.createAskUser(AgentId(91), RequestUserInputArgs(listOf(RequestUserInputQuestion(
                    id = "choice", header = "Choice", question = "Choose a value",
                ))))
                val ask = withTimeout(5.seconds) { delivered.await() }
                assertEquals(AgentId(90), ask.rootAgentId)
                assertEquals(AgentId(91), ask.agentId)
                val trigger = ScheduleTriggerSpec.At(Instant.parse("2031-01-01T00:00:00Z"))
                val invalid = assertFailsWith<IllegalArgumentException> {
                    services.global.createSchedule(AgentId(91), trigger, "child schedule")
                }
                val rejection = generateSequence<Throwable>(invalid) { it.cause }.filterIsInstance<GlobalOperationRejected>().single()
                assertEquals(BusinessErrorCode.INVALID_SCHEDULE, rejection.code)
                val wireRejection = assertFailsWith<IllegalArgumentException> {
                    global.listSchedules(AgentId(91))
                }
                assertContains(wireRejection.message.orEmpty(), "Schedules require a root Session")
                val owned = global.createSchedule(AgentId(90), trigger, "root schedule")
                val unrelated = global.createSchedule(AgentId(12), trigger, "unrelated schedule")
                assertEquals(listOf(owned), global.listSchedules(AgentId(90)))
                assertTrue(global.deleteSession(AgentId(90)))
                assertTrue(global.listSchedules(AgentId(91)).isEmpty())
                assertTrue(global.listSchedules(AgentId(90)).isEmpty())
                assertEquals(listOf(unrelated), global.listSchedules(AgentId(12)))
                assertFailsWith<AgentNotFound> { runtime.getLatestIndex(AgentId(91)) }
                assertEquals(listOf(AgentId(12)), global.getSessionCatalog(true).map { it.rootAgentId })
            }
        }
    }
    test("real JSON path RPCs require a daemon and keep config paths lexical without acquiring a Session") {
        withServices { services, _ ->
            val roots = services.settings.contextSettings.value
            val base = Path(roots.kodexHome, "captured-base")
            SystemCoroutineFileSystem.createDirectories(Path(base, "B"))
            SystemCoroutineFileSystem.createDirectories(Path(base, "a"))
            SystemCoroutineFileSystem.writeString(Path(base, "not-a-directory"), "private fixture contents")
            val database = Path(roots.kodexHome, "kodex.db")
            assertNull(SystemCoroutineFileSystem.metadataOrNull(database))
            val repository = Path(roots.kodexHome, "sessions")
            assertNull(SystemCoroutineFileSystem.metadataOrNull(repository))
            withInMemoryRpc(services::register) { raw ->
                val global = RestoringRpcClient(raw).withService<GlobalRpc>()
                assertEquals(
                    DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired),
                    global.validateDirectory(DirectoryQuery(".", base.toString())),
                )
                assertEquals(
                    DirectoryListResult.Failure(DirectoryQueryFailure.UnknownEnvironment),
                    global.listDirectories(DirectoryQuery(".", base.toString(), "unknown-daemon")),
                )
                val selected = assertIs<DirectoryValidationResult.Directory>(
                    global.validateDirectory(DirectoryQuery(".", base.toString(), FixtureDaemonId)),
                )
                val resolved = base.toString()
                assertEquals(resolved, selected.path)
                val listing = assertIs<DirectoryListResult.Directories>(
                    global.listDirectories(DirectoryQuery(".", base.toString(), FixtureDaemonId)),
                )
                assertEquals(resolved, listing.directory)
                assertTrue(listing.children.isEmpty(), "The daemon listing must not include backend disk entries.")
                val failure = assertIs<DirectoryValidationResult.Failure>(
                    global.validateDirectory(DirectoryQuery("not-a-directory", base.toString(), FixtureDaemonId)),
                )
                assertEquals(DirectoryQueryFailure.NotDirectory, failure.reason)
                val invalidBase = assertIs<DirectoryListResult.Failure>(
                    global.listDirectories(DirectoryQuery(".", "relative-base", FixtureDaemonId)),
                )
                assertEquals(DirectoryQueryFailure.InvalidLaunchBase, invalidBase.reason)
                val evaluation = assertIs<ContextPathEvaluation.Evaluated>(
                    global.evaluateContextPaths(ContextPathQuery(
                        roots.agentsHome.toString(), listOf(roots.agentsHome.toString(), "relative", "\$HOME"),
                        base.toString(),
                    )),
                )
                assertTrue(evaluation.candidate.matchesBuiltIn)
                assertEquals(roots.agentsHome.toString(), evaluation.candidate.lexicalKey)
                assertEquals(listOf(roots.agentsHome.toString(), null, null),
                    evaluation.originalPaths.map { it.lexicalKey })
                assertNull(SystemCoroutineFileSystem.metadataOrNull(database))
                assertNull(SystemCoroutineFileSystem.metadataOrNull(repository),
                    "Read-only paths must not open the Session repository.")
            }
        }
    }
    test("creation binds a default once and rejects unavailable explicit or inherited bindings without allocating") {
        withServices(seedDefaultProvider = false) { services, _ ->
            val cwd = AgentCwd(FixtureDaemonId, "/daemon/workspace")
            val unavailable = SessionSpawnResult.Rejected(SessionSpawnRejection.ProviderUnavailable)
            assertEquals(unavailable, services.global.spawnSession(SessionSpawnRequest(cwd)))
            assertTrue(services.global.getSessionCatalog(includeArchived = true).isEmpty())

            suspend fun register(label: String) = services.providerStore.upsertCodexApiProvider(
                UpsertCodexApiProviderRequest(label = label, baseUrl = "https://fixture.invalid/v1",
                    apiKey = "sk-fixture-0000", capabilities = setOf(ProviderCapability.Llm)),
            )
            val bound = register("bound")
            val created = assertIs<SessionSpawnResult.Created>(services.global.spawnSession(SessionSpawnRequest(cwd)))
            val session = services.sessionRepository.openSessions.value.getValue(created.rootAgentId)
            val settings = session.storage.getSettingsAtOrNull(0)!!
            assertEquals(bound.id, assertIs<AgentProviderConfig.Responses>(settings.runner.providerConfig).providerId)
            register("replacement")
            assertTrue(services.providerStore.deleteProvider(bound.id))

            val request = SessionSpawnRequest(cwd, AgentProviderSelection.Responses(bound.id, OpenAiModelId("test-model")))
            assertEquals(unavailable, services.global.spawnSession(request))
            val source = SessionSpawnSource(created.rootAgentId, created.invocationId)
            assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.ProviderUnavailable),
                services.runtime.spawnSubagent(SubagentSpawnRequest(source, "child", "fixture")))
            assertEquals(listOf(created.rootAgentId), services.global.getSessionCatalog(includeArchived = true).map { it.rootAgentId })
            assertEquals(settings, session.storage.getSettingsAtOrNull(0))
            assertNull(services.providerStore.resolveLlmExecutionTarget(bound.id))
        }
    }

    test("real JSON GlobalRpc creation uses backend defaults despite an intentionally stale frontend snapshot") {
        withServices { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val staleFrontend = global.getSettings()
                val firstCwd = "/daemon/workspace/旧目录 with spaces"
                val first = global.spawnTestSession(firstCwd)
                val firstNonce = runtime.getCacheNonce(first)
                val original = runtime.getLastCommitsIn(first, firstNonce, 0, 0, AgentCommitType.SettingsTypes, 1).single().commit as KodexAgentSettings
                val defaults = KodexNewSessionSettings(
                    providerConfig = AgentProviderSelection.Responses(
                        providerId = original.runner.providerConfig.let { assertIs<AgentProviderConfig.Responses>(it).providerId },
                        model = OpenAiModelId("backend-only-model"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Ultrafast,
                    ),
                    requestUserInputMode = RequestUserInputMode.NoQuestion,
                )
                // Another backend-side edit has arrived. Deliberately do not subscribe or
                // refresh the frontend snapshot before sending the cwd-only wire request.
                assertTrue(services.global.compareAndSetSettings(
                    staleFrontend, staleFrontend.copy(newSession = defaults),
                ))
                assertNotEquals(defaults, staleFrontend.newSession)
                val cwd = "/daemon/workspace/新目录 with spaces"
                val second = global.spawnTestSession(cwd)
                val current = runtime.getLastCommitsIn(second, runtime.getCacheNonce(second), 0, 0, AgentCommitType.SettingsTypes, 1).single().commit as KodexAgentSettings
                val currentRunner = assertIs<AgentRunnerSettings.Responses>(current.runner)
                val originalRunner = assertIs<AgentRunnerSettings.Responses>(original.runner)
                assertEquals(defaults.providerConfig, currentRunner.providerConfig.toSelection())
                assertEquals(defaults.requestUserInputMode, current.requestUserInputMode)
                assertEquals(AgentCwd(FixtureDaemonId, cwd), current.cwd)
                assertEquals("Session $second", current.name)
                assertNotEquals(original.turnId, current.turnId)
                assertNotEquals(original.windowId, current.windowId)
                assertEquals(0, services.runtime.getLatestIndex(second))
                assertFalse(services.runtime.getRunningTurn(second))
                assertEquals(AgentCwd(FixtureDaemonId, firstCwd), original.cwd)
                assertEquals(staleFrontend.newSession.providerConfig, originalRunner.providerConfig.toSelection().copy(
                    providerId = (staleFrontend.newSession.providerConfig as AgentProviderSelection.Responses).providerId,
                ))
                assertEquals(original, runtime.getLastCommitsIn(first, firstNonce, 0, 0, AgentCommitType.SettingsTypes, 1).single().commit as KodexAgentSettings)
            }
        }
    }

    test("an existing RPC connection cannot create or write after business admission closes") {
        var admitted = true
        var rejected = 0
        withServices(checkAdmission = {
            if (!admitted) { rejected++; error("Backend is stopping.") }
        }) { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val global = RestoringRpcClient(raw).withService<GlobalRpc>()
                val before = global.getSettings()
                val front = global.getFrontendSettings()
                val index = global.spawnTestSession()
                admitted = false // The graph/transport are deliberately still alive.
                assertTrue(coroutineContext[Job]!!.isActive)
                // Unknown RPC failures do not promise a concrete Exception type on Native.
                assertTrue(runCatching { global.spawnTestSession() }.isFailure)
                assertTrue(runCatching { global.archiveSession(index) }.isFailure)
                assertTrue(runCatching { global.compareAndSetSettings(before, before.copy(sessionTitle = SessionTitleSettings(enabled = !before.sessionTitle.enabled))) }.isFailure)
                assertTrue(runCatching { global.compareAndSetFrontendSettings(front, front.copy(newLineKey = io.github.stream29.kodex.cli.settings.NewLineKey.Enter)) }.isFailure)
                assertTrue(runCatching { global.validateDirectory(DirectoryQuery(".", ".")) }.isFailure)
                assertTrue(runCatching { global.listDirectories(DirectoryQuery(".", ".")) }.isFailure)
                assertTrue(runCatching { global.evaluateContextPaths(ContextPathQuery("/", emptyList(), ".")) }.isFailure)
                assertTrue(runCatching { global.startOAuthLogin(OAuthTarget.OpenAi()).first() }.isFailure)
                assertEquals(8, rejected)
                assertEquals(before, services.settings.unified.current.backend)
                assertEquals(front, services.settings.unified.current.frontend)
            }
        }
    }
    test("the complete backend registers both real services and retains independent views") {
        withServices { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val settings = global.getSettings()
                assertTrue(global.compareAndSetSettings(settings, settings))
                assertTrue(global.compareAndSetSettings(settings, settings.copy(sessionTitle = SessionTitleSettings(true))))
                assertFalse(global.compareAndSetSettings(settings, settings))
                assertEquals(emptyList(), global.getSessionCatalog(false))
                val agentId = global.spawnTestSession()
                runtime.keepAgentAlive(agentId)
                assertEquals(0, runtime.getLatestIndex(agentId))
                assertTrue(global.getSessionCatalog(false).single().isActive)
                val nonce = runtime.getCacheNonce(agentId)
                assertEquals(nonce, runtime.getCacheNonceFlow(agentId).first())
                for (types in listOf(
                    AgentCommitType.IndexTypes,
                    AgentCommitType.WorkTypes,
                    AgentCommitType.SettingsTypes,
                    AgentCommitType.LlmRequestMetaTypes,
                    AgentCommitType.UnstableTypes,
                )) {
                    runtime.getFirstCommitsIn(agentId, nonce, 0, 1, types)
                }
                global.archiveSession(agentId)
                assertTrue(global.getSessionCatalog(false).isEmpty())
                assertTrue(global.getSessionCatalog(true).single().archived)
                global.unarchiveSession(agentId)
                val copy = global.forkAgent(agentId)
                assertNotEquals(agentId, copy)
                assertTrue(global.deleteSession(copy))
                assertTrue(global.deleteSession(agentId))
                assertFalse(global.deleteSession(agentId))
                assertFailsWith<SessionNotFound> { global.archiveSession(agentId) }
                assertFailsWith<AgentNotFound> { runtime.getLatestIndex(agentId) }
            }
        }
    }

    test("session RPC mutations persist through BackendPersistence without creating sessions directory while settings stay in settings.yml") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            val fs = SystemCoroutineFileSystem
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val before = global.getSettings()
                val updatedSettings = before.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-updated"))
                assertTrue(global.compareAndSetSettings(before, updatedSettings))
                val settingsFile = Path(home, "settings.yml")
                assertTrue(fs.readString(settingsFile).contains("cred-updated"))
                val agentId = global.spawnTestSession()
                runtime.submit(agentId, listOf(ContentItem.InputText("Persistence mutation")))
                runtime.getRunningTurnFlow(agentId).first { !it }
                assertNull(fs.metadataOrNull(Path(home, "sessions")))
                global.archiveSession(agentId)
                assertTrue(global.getSessionCatalog(true).single { it.rootAgentId == agentId }.archived)
                global.unarchiveSession(agentId)
                assertFalse(global.getSessionCatalog(true).single { it.rootAgentId == agentId }.archived)
                val forkAgentId = global.forkAgent(agentId)
                assertEquals(2, global.getSessionCatalog(true).size)
                assertNull(fs.metadataOrNull(Path(home, "sessions")))
                assertTrue(global.deleteSession(forkAgentId))
                assertTrue(global.deleteSession(agentId))
                assertTrue(global.getSessionCatalog(true).isEmpty())
                assertNull(fs.metadataOrNull(Path(home, "sessions")))
                assertEquals("cred-updated", global.getSettings().toolRouting.webSearchProviderId)
                assertTrue(fs.readString(settingsFile).contains("cred-updated"))
            }
        }
    }

    test("full-service MCP observes value updates") {
        withServices { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val global = RestoringRpcClient(raw).withService<GlobalRpc>()
                val old = global.getSettings()
                val update = old.copy(mcpServers = mapOf(
                    "disabled" to McpServerConfiguration.StreamableHttp("https://example.invalid/mcp", enabled = false),
                ))
                assertTrue(global.compareAndSetSettings(old, update))
                val snapshot = global.getMcpServersFlow().first { it.isNotEmpty() }
                assertEquals(1, snapshot.size)
                assertTrue(global.compareAndSetSettings(update, update))
                assertFailsWith<Throwable> { global.reconnectMcpServer("missing") }
                assertFailsWith<Throwable> { global.logoutMcpServer("missing") }
            }
        }
    }

    test("accepted Agent output produces a global notification independently of tab observations") {
        withServices { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val agentId = global.spawnTestSession()
                val event = async(start = CoroutineStart.UNDISPATCHED) { services.notifications.first() }
                services.notificationSubscriptionCount.first { it > 0 }
                runtime.submit(agentId, listOf(ContentItem.InputText("question")))
                val stop = assertIs<Notification.Stop.AssistantMessage>(event.await())
                assertEquals(agentId, stop.rootAgentId)
                assertEquals(agentId, stop.agentId)
                assertEquals("answer", stop.message.content.filterIsInstance<ContentItem.OutputText>().single().text)
                runtime.getRunningTurnFlow(agentId).first { !it }
            }
        }
    }

    test("shared SQLite schedule repository fires due schedule through AgentEventBus and cleans one-shot row") {
        withServices { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val index = global.spawnTestSession()
                val event = async(start = CoroutineStart.UNDISPATCHED) { services.notifications.first() }
                services.notificationSubscriptionCount.first { it > 0 }

                val now = kotlin.time.Clock.System.now()
                val created = services.schedules.create(
                    agentId = index,
                    triggerAt = now,
                    cron = null,
                    description = "daily check-in",
                    createdAt = now,
                )
                val stop = assertIs<Notification.Stop.AssistantMessage>(event.await())
                assertEquals(index, stop.rootAgentId)
                assertEquals(index, stop.agentId)
                runtime.getRunningTurnFlow(index).first { !it }
                withTimeout(5.seconds) {
                    while (services.schedules.list(index).isNotEmpty()) delay(10)
                }
                val nonce = runtime.getCacheNonce(index)
                val scheduleCommits = runtime.getFirstCommitsIn(
                    index,
                    nonce,
                    0,
                    runtime.getLatestIndex(index),
                    setOf(AgentCommitType.EventSchedule),
                    10,
                )
                assertEquals(1, scheduleCommits.size)
                val committed = assertIs<io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent>(
                    scheduleCommits.single().commit,
                )
                assertEquals(created.scheduleId, committed.scheduleId)
                assertEquals("daily check-in", committed.description)
            }
        }
    }

    test("schedule runner retains due schedule on transient delivery failure and drops orphan schedule for missing agent") {
        var failDeliveryCallsRemaining = 0
        var injectedFailures = 0
        var gateArmed = false
        var callsSinceArmed = 0
        withServices(checkAdmission = {
            if (gateArmed && failDeliveryCallsRemaining > 0) {
                callsSinceArmed++
                // Allow the runner's batch pre-check (1) and per-record pre-check (2),
                // then fail inside submitScheduleTrigger -> sessionRepository.open (3).
                if (callsSinceArmed >= 3) {
                    failDeliveryCallsRemaining--
                    injectedFailures++
                    error("Transient delivery failure")
                }
            }
        }) { services, _ ->
            withInMemoryRpc(services::register) { raw ->
                val client = RestoringRpcClient(raw)
                val global = client.withService<GlobalRpc>()
                val runtime = client.withService<AgentRuntimeRpc>()
                val index = global.spawnTestSession()
                val event = async(start = CoroutineStart.UNDISPATCHED) { services.notifications.first() }
                services.notificationSubscriptionCount.first { it > 0 }

                val now = kotlin.time.Clock.System.now()
                // Orphan schedule for nonexistent agent should be cleaned up instead of spinning forever.
                services.schedules.create(
                    agentId = AgentId(index.value + 9999),
                    triggerAt = now,
                    cron = null,
                    description = "orphan",
                    createdAt = now,
                )
                withTimeout(5.seconds) {
                    while (services.schedules.list(AgentId(index.value + 9999)).isNotEmpty()) delay(10)
                }

                // Arm transient failure for the first delivery attempt of a valid due schedule,
                // and schedule a second due entry + concurrent timer update to ensure nextTriggerAt
                // changes never cancel acknowledgement or duplicate delivery.
                val firstDueAt = kotlin.time.Clock.System.now() + 80.milliseconds
                val firstCreated = services.schedules.create(
                    agentId = index,
                    triggerAt = firstDueAt,
                    cron = null,
                    description = "retained-on-transient-failure",
                    createdAt = now,
                )
                val secondCreated = services.schedules.create(
                    agentId = index,
                    triggerAt = firstDueAt + 5.milliseconds,
                    cron = null,
                    description = "second-due-without-duplicate",
                    createdAt = now,
                )
                callsSinceArmed = 0
                failDeliveryCallsRemaining = 1
                gateArmed = true

                val stop = assertIs<Notification.Stop.AssistantMessage>(event.await())
                assertEquals(index, stop.rootAgentId)
                assertEquals(index, stop.agentId)
                assertEquals(1, injectedFailures)
                withTimeout(5.seconds) {
                    while (services.schedules.list(index).isNotEmpty()) delay(10)
                }
                withTimeout(5.seconds) {
                    while (true) {
                        val currentNonce = runtime.getCacheNonce(index)
                        val count = runtime.getFirstCommitsIn(
                            index,
                            currentNonce,
                            0,
                            runtime.getLatestIndex(index),
                            setOf(AgentCommitType.EventSchedule),
                            10,
                        ).size
                        if (count >= 2 && !runtime.getRunningTurn(index)) break
                        delay(10)
                    }
                }
                delay(50)
                val nonce = runtime.getCacheNonce(index)
                val scheduleCommits = runtime.getFirstCommitsIn(
                    index,
                    nonce,
                    0,
                    runtime.getLatestIndex(index),
                    setOf(AgentCommitType.EventSchedule),
                    10,
                )
                assertEquals(2, scheduleCommits.size)
                val descriptions = scheduleCommits.map {
                    assertIs<io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent>(it.commit)
                }
                // The second entry may be delivered before the failed entry is retried.
                assertEquals(
                    setOf(firstCreated.scheduleId to "retained-on-transient-failure", secondCreated.scheduleId to "second-due-without-duplicate"),
                    descriptions.map { it.scheduleId to it.description }.toSet(),
                )
            }
        }
    }
}

internal suspend fun withServices(
    titleGenerator: SessionTitleGenerator? = null,
    checkAdmission: () -> Unit = {},
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener = { _, _, _ ->
        error("OAuth listener not configured in test.")
    },
    store: InMemorySessionStore = InMemorySessionStore(),
    seedDefaultProvider: Boolean = true,
    onPersistenceCreated: suspend (InMemoryBackendPersistence) -> Unit = {},
    block: suspend CoroutineScope.(BackendServices, ServicesTestLogin) -> Unit,
) = withTimeout(30.seconds) {
    val tempDir = if (SystemTemporaryDirectory.isAbsolute) {
        SystemTemporaryDirectory
    } else {
        val fallback = if (Path("C:\\").isAbsolute) Path("C:\\Temp") else Path("/tmp")
        Path(fallback, SystemTemporaryDirectory.toString())
    }
    val root = Path(tempDir, "kodex-rpc-services-${Random.nextLong()}")
    val login = ServicesTestLogin()
    var clientClosed = false
    val mock = mockOpenAiClient {
        listModels { OpenAiResult.Success(ModelsResponse(listOf(ModelInfo(
            OpenAiModelId("test-model"), "Test Model", contextWindow = 100_000, maxContextWindow = 100_000,
        )))) }
        getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
        listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
        getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
        consumeCodexRateLimitResetCredit { request, _ ->
            assertEquals("specific", request.creditId)
            OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.NoCredit))
        }
        createResponse { flow {
            emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                id = ResponseItemId("message"), role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("answer")),
            )))
            emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
        } }
    }
    val client = object : io.github.stream29.kodex.openai.client.contract.OpenAiClient by mock {
        override fun close() { clientClosed = true; mock.close() }
    }
    val providerRepo = io.github.stream29.kodex.cli.auth.InMemoryProviderRepository().apply {
        if (seedDefaultProvider) {
            upsertCodexApi(
                io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest(
                    label = "Test Fixture Provider",
                    baseUrl = "https://fixture.invalid/v1",
                    apiKey = "sk-fixture-0000",
                    capabilities = setOf(io.github.stream29.kodex.app.settings.contract.ProviderCapability.Llm),
                ),
                now = kotlin.time.Clock.System.now(),
            )
        }
    }
    try {
        withInMemoryBackendServices(
            home = root, codexHome = Path(root, "codex"), agentsHome = Path(root, "agents"),
            defaults = defaultBackendSettings().copy(
                newSession = KodexNewSessionSettings(providerConfig = FixtureProvider.toSelection().copy(providerId = null)),
                sessionTitle = SessionTitleSettings(titleGenerator != null),
            ),
            createLoginClient = { login }, createClient = { client },
            createTitleGenerator = { titleGenerator ?: OpenAiSessionTitleGenerator(it) },
            checkAdmission = checkAdmission,
            providerRepository = providerRepo,
            openOAuthListener = openOAuthListener,
            store = store,
            onPersistenceCreated = onPersistenceCreated,
        ) { services ->
            block(services, login)
        }
        assertTrue(login.closed)
        assertTrue(clientClosed)
    } finally {
        suspend fun remove(path: Path) {
            val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
            if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { remove(it) }
            SystemCoroutineFileSystem.delete(path)
        }
        remove(root)
    }
}

internal class ServicesTestLogin : OpenAiLoginClient {
    var exchanges = 0
    var closed = false
    var devicePollGate: (suspend () -> Unit)? = null
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        URLBuilder("https://auth.example.test/authorize").apply {
            parameters.append("state", request.state)
            parameters.append("redirect_uri", request.redirectUri)
        }.buildString()
    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        OpenAiResult.Success(
            OpenAiDeviceCodeChallenge(
                deviceAuthId = "dev-fixture",
                userCode = "ABCD-1234",
                verificationUrl = "https://auth.openai.com/codex/device",
                callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                intervalSeconds = 1L,
            ),
        )
    override suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> {
        devicePollGate?.invoke()
        return OpenAiResult.Success(
            OpenAiDeviceCodePoll.Authorized(
                OpenAiDeviceCodeAuthorization(
                    authorizationCode = "device-code",
                    codeChallenge = "challenge",
                    codeVerifier = "verifier",
                ),
            ),
        )
    }
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
        exchanges++
        return OpenAiResult.Success(
            OpenAiSubscriptionTokens("opaque-id", "access", "refresh", "account"),
        )
    }
    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Fresh fixture tokens")
    override fun close() { closed = true }
}
