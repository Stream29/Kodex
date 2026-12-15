@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.InMemoryAcpClientConfigStore
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.ktor.http.URLBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val backendServicesTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("workspace file operations forward the exact target and return daemon metadata") {
        val listQuery = WorkspaceEntriesQuery("dev-env", "../docs", "/repo/src", maxEntries = 10)
        val fileQuery = WorkspaceFileQuery("dev-env", "../docs/index.html", "/repo/src", maxBytes = 64L)
        val listing = WorkspaceEntriesResult("/repo/docs", "/repo", emptyList(), truncated = false, totalCount = 0)
        val preview = WorkspaceFileReadResult(
            "/repo/docs/index.html", "text/html", WorkspaceFileKind.Html, 6L,
            textContent = "<p>hi!", contentSha256 = "a".repeat(64),
        )
        val opened = WorkspaceFileOpenLocalResult(started = false, message = "No graphical desktop session.")

        withServices(onPersistenceCreated = { persistence ->
            persistence.workspaceFiles = object : BackendWorkspaceFiles {
                override suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult {
                    assertEquals(listQuery, query)
                    return listing
                }

                override suspend fun readWorkspaceFile(query: WorkspaceFileQuery): WorkspaceFileReadResult {
                    assertEquals(fileQuery, query)
                    return preview
                }

                override suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult {
                    assertEquals(fileQuery, query)
                    return opened
                }
            }
        }) { services, _ ->
            assertEquals(listing, services.global.listWorkspaceEntries(listQuery))
            assertEquals(preview, services.global.readWorkspaceFile(fileQuery))
            assertEquals(opened, services.global.openWorkspaceFileLocally(fileQuery))
        }
    }

    test("single-instance settings reload, groups and in-process notifications work without MQ broker") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            val old = services.global.getSettings()
            val updated = old.copy(sessionTitle = SessionTitleSettings(reasoningEffort = ReasoningEffort.High))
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

            val ready = CompletableDeferred<Long>()
            var initialToken: Long? = null
            val groupChanged = async {
                services.global.unifiedSessionCatalogNonce().first { token ->
                    if (initialToken == null) {
                        initialToken = token
                        ready.complete(token)
                        false
                    } else {
                        token != initialToken
                    }
                }
            }
            ready.await()
            val agentId = services.global.spawnTestSession(home.toString())
            groupChanged.await()
            assertEquals(agentId, services.global.getSessionCatalog(false).single().rootAgentId)

            val askEvent = async(start = CoroutineStart.UNDISPATCHED) {
                services.notifications.filterIsInstance<Notification.AskUserCreated>().first()
            }
            assertEquals(1, services.notificationSubscriptionCount.value)
            services.agent.createAskUser(
                agentId,
                BusinessRequests.CreateAsk(
                    RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Q", "Continue?"))),
                ),
            )
            assertEquals(agentId, askEvent.await().agentId)
            assertEquals(0, services.notificationSubscriptionCount.value)
        }
    }

    test("AgentId stateless services resolve root and child without resident openSessions and reject child AgentId on session operations") {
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
            val global = services.global
            val agent = services.agent
            assertFailsWith<AgentNotFound> { agent.getHead(AgentId(999)) }
            assertEquals(0, agent.getHead(AgentId(90)).headIndex)
            assertEquals(0, agent.getHead(AgentId(91)).headIndex)
            assertEquals(
                mapOf(AgentId(90) to "Root 90", AgentId(12) to "Unrelated root"),
                global.getSessionCatalog(true).associate { it.rootAgentId to it.name },
            )
            assertFalse(global.getSessionCatalog(true).any { it.isActive })
            assertFailsWith<SessionNotFound> { global.deleteSession(AgentId(91)) }
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    agent.completeAgent(AgentId(90), BusinessRequests.CompleteAgent())
                }.code,
            )
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    agent.reopenAgent(AgentId(90))
                }.code,
            )
            assertEquals(setOf(AgentId(90), AgentId(12)), global.getSessionCatalog(false).map { it.rootAgentId }.toSet())
            assertTrue(global.archiveSession(AgentId(90)).lifecycle.isArchived)
            assertEquals(listOf(AgentId(90)), global.getSessionCatalog(true).filter { it.lifecycle.isArchived }.map { it.rootAgentId })
            assertEquals(listOf(AgentId(12)), global.getSessionCatalog(false).map { it.rootAgentId })
            val completed = agent.completeAgent(AgentId(91), BusinessRequests.CompleteAgent())
            assertEquals(DynamicEventId.Completed(AgentId(91), 0L).encode(), completed.completionEventId)
            assertTrue(checkNotNull(persistenceRef).sessions.getAgentRecord(AgentId(91))!!.completed)
            val reopened = agent.reopenAgent(AgentId(91))
            assertTrue(reopened.reopened)
            assertEquals(DynamicEventId.Completed(AgentId(91), 1L).encode(), reopened.completionEventId)
            assertFalse(checkNotNull(persistenceRef).sessions.getAgentRecord(AgentId(91))!!.completed)
            assertTrue(global.getSessionCatalog(true).single { it.rootAgentId == AgentId(90) }.lifecycle.isArchived)
            assertFalse(global.unarchiveSession(AgentId(90)).lifecycle.isArchived)
            val delivered = async(start = CoroutineStart.UNDISPATCHED) {
                services.notifications.filterIsInstance<Notification.AskUserCreated>().first()
            }
            agent.createAskUser(
                AgentId(91),
                BusinessRequests.CreateAsk(
                    RequestUserInputArgs(
                        listOf(RequestUserInputQuestion(id = "choice", header = "Choice", question = "Choose a value")),
                    ),
                ),
            )
            val ask = withTimeout(5.seconds) { delivered.await() }
            assertEquals(AgentId(90), ask.rootAgentId)
            assertEquals(AgentId(91), ask.agentId)
            val trigger = ScheduleTriggerSpec.At(Instant.parse("2031-01-01T00:00:00Z"))
            val invalid = assertFailsWith<IllegalArgumentException> {
                global.createSchedule(AgentId(91), trigger, "child schedule")
            }
            val rejection = generateSequence<Throwable>(invalid) { it.cause }.filterIsInstance<GlobalOperationRejected>().single()
            assertEquals(BusinessErrorCode.INVALID_SCHEDULE, rejection.code)
            val listInvalid = assertFailsWith<IllegalArgumentException> {
                global.listSchedules(AgentId(91))
            }
            assertContains(listInvalid.message.orEmpty(), "Schedules require a root Session")
            val owned = global.createSchedule(AgentId(90), trigger, "root schedule")
            val unrelated = global.createSchedule(AgentId(12), trigger, "unrelated schedule")
            assertEquals(listOf(owned), global.listSchedules(AgentId(90)))
            assertTrue(global.deleteSession(AgentId(90)))
            assertTrue(global.listSchedules(AgentId(91)).isEmpty())
            assertTrue(global.listSchedules(AgentId(90)).isEmpty())
            assertEquals(listOf(unrelated), global.listSchedules(AgentId(12)))
            assertFailsWith<AgentNotFound> { agent.getHead(AgentId(91)) }
            assertEquals(listOf(AgentId(12)), global.getSessionCatalog(true).map { it.rootAgentId })
        }
    }

    test("directory queries require a daemon and keep config paths lexical without acquiring a Session") {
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
            val global = services.global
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
                global.evaluateContextPaths(
                    ContextPathQuery(
                        roots.agentsHome.toString(),
                        listOf(roots.agentsHome.toString(), "relative", "\$HOME"),
                        base.toString(),
                    ),
                ),
            )
            assertTrue(evaluation.candidate.matchesBuiltIn)
            assertEquals(roots.agentsHome.toString(), evaluation.candidate.lexicalKey)
            assertEquals(listOf(roots.agentsHome.toString(), null, null), evaluation.originalPaths.map { it.lexicalKey })
            assertNull(SystemCoroutineFileSystem.metadataOrNull(database))
            assertNull(
                SystemCoroutineFileSystem.metadataOrNull(repository),
                "Read-only paths must not open the Session repository.",
            )
        }
    }

    test("creation binds a default once and rejects unavailable explicit or inherited bindings without allocating") {
        withServices(seedDefaultProvider = false) { services, _ ->
            val cwd = AgentCwd(FixtureDaemonId, "/daemon/workspace")
            val unavailable = SessionSpawnResult.Rejected(SessionSpawnRejection.ProviderUnavailable)
            assertEquals(unavailable, services.global.spawnSession(SessionSpawnRequest(cwd)))
            assertTrue(services.global.getSessionCatalog(includeArchived = true).isEmpty())

            suspend fun register(label: String) = services.providerStore.upsertApiKeyProvider(
                UpsertApiKeyProviderRequest(
                    label = label,
                    baseUrl = "https://fixture.invalid/v1",
                    apiKey = "sk-fixture-0000",
                    capabilities = setOf(ProviderCapability.Llm),
                ),
            )
            val bound = register("bound")
            val created = assertIs<SessionSpawnResult.Created>(services.global.spawnSession(SessionSpawnRequest(cwd)))
            val storage = checkNotNull(services.sessionRepository.getAgentStorage(created.rootAgentId))
            val settings = storage.getSettingsAtOrNull(0)!!
            assertEquals(bound.id, assertIs<AgentProviderConfig.Responses>(settings.runner.providerConfig).providerId)
            register("replacement")
            assertTrue(services.providerStore.deleteProvider(bound.id))

            val request = SessionSpawnRequest(cwd, AgentProviderSelection.Responses(bound.id, OpenAiModelId("test-model")))
            assertEquals(unavailable, services.global.spawnSession(request))
            val source = SessionSpawnSource(created.rootAgentId, "live-invocation")
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.ProviderUnavailable),
                services.agent.spawnSubagent(SubagentSpawnRequest(source, "child", "fixture")),
            )
            assertEquals(listOf(created.rootAgentId), services.global.getSessionCatalog(includeArchived = true).map { it.rootAgentId })
            assertEquals(settings, storage.getSettingsAtOrNull(0))
            assertNull(services.providerStore.resolveLlmExecutionTarget(bound.id))
        }
    }

    test("session creation uses backend defaults despite an intentionally stale frontend snapshot") {
        withServices { services, _ ->
            val global = services.global
            val agent = services.agent
            val staleFrontend = global.getSettings()
            val firstCwd = "/daemon/workspace/旧目录 with spaces"
            val first = global.spawnTestSession(firstCwd)
            val firstHead = agent.getHead(first)
            val original = agent.getLastCommitsIn(
                first,
                BusinessRequests.HistoryPage(firstHead.revertClock.value, 0, 0, AgentCommitType.SettingsTypes, 1),
            ).single().commit as KodexAgentSettings
            val defaults = KodexNewSessionSettings(
                providerConfig = AgentProviderSelection.Responses(
                    providerId = original.runner.providerConfig.let { assertIs<AgentProviderConfig.Responses>(it).providerId },
                    model = OpenAiModelId("gpt-6.2-astra"),
                    reasoningEffort = ReasoningEffort.High,
                    serviceTier = ServiceTier.Ultrafast,
                ),
                requestUserInputMode = RequestUserInputMode.NoQuestion,
            )
            assertTrue(global.compareAndSetSettings(staleFrontend, staleFrontend.copy(newSession = defaults)))
            assertNotEquals(defaults, staleFrontend.newSession)
            val cwd = "/daemon/workspace/新目录 with spaces"
            val second = global.spawnTestSession(cwd)
            val secondHead = agent.getHead(second)
            val current = agent.getLastCommitsIn(
                second,
                BusinessRequests.HistoryPage(secondHead.revertClock.value, 0, 0, AgentCommitType.SettingsTypes, 1),
            ).single().commit as KodexAgentSettings
            val currentRunner = assertIs<AgentRunnerSettings.Responses>(current.runner)
            val originalRunner = assertIs<AgentRunnerSettings.Responses>(original.runner)
            assertEquals(defaults.providerConfig, currentRunner.providerConfig.toSelection())
            assertEquals(defaults.requestUserInputMode, current.requestUserInputMode)
            assertEquals(AgentCwd(FixtureDaemonId, cwd), current.cwd)
            assertEquals("", current.name)
            assertNull(services.agent.getSessionName(second))
            assertNotEquals(original.turnId, current.turnId)
            assertNotEquals(original.windowId, current.windowId)
            assertEquals(0, secondHead.headIndex)
            assertEquals(TurnState.NotActive, agent.observeTurnState(second).first())
            assertEquals(AgentCwd(FixtureDaemonId, firstCwd), original.cwd)
            assertEquals(
                staleFrontend.newSession.providerConfig,
                originalRunner.providerConfig.toSelection().copy(
                    providerId = (staleFrontend.newSession.providerConfig as AgentProviderSelection.Responses).providerId,
                ),
            )
            assertEquals(
                original,
                agent.getLastCommitsIn(
                    first,
                    BusinessRequests.HistoryPage(firstHead.revertClock.value, 0, 0, AgentCommitType.SettingsTypes, 1),
                ).single().commit as KodexAgentSettings,
            )
        }
    }

    test("an existing service handle cannot create or write after business admission closes") {
        var admitted = true
        var rejected = 0
        withServices(checkAdmission = {
            if (!admitted) {
                rejected++
                error("Backend is stopping.")
            }
        }) { services, _ ->
            val global = services.global
            val before = global.getSettings()
            val front = global.getFrontendSettings()
            val index = global.spawnTestSession()
            admitted = false
            assertTrue(coroutineContext[Job]!!.isActive)
            assertTrue(runCatching { global.spawnTestSession() }.isFailure)
            assertTrue(runCatching { services.agent.completeAgent(index, BusinessRequests.CompleteAgent()) }.isFailure)
            assertTrue(
                runCatching {
                    global.compareAndSetSettings(before, before.copy(sessionTitle = SessionTitleSettings(reasoningEffort = ReasoningEffort.High)))
                }.isFailure,
            )
            assertTrue(
                runCatching {
                    global.compareAndSetFrontendSettings(front, front.copy(newLineKey = NewLineKey.Enter))
                }.isFailure,
            )
            assertTrue(runCatching { global.validateDirectory(DirectoryQuery(".", ".")) }.isFailure)
            assertTrue(runCatching { global.listDirectories(DirectoryQuery(".", ".")) }.isFailure)
            assertTrue(runCatching { global.evaluateContextPaths(ContextPathQuery("/", emptyList(), ".")) }.isFailure)
            assertTrue(runCatching { global.startOAuthLogin(OAuthTarget.OpenAi()).first() }.isFailure)
            assertEquals(8, rejected)
            assertEquals(before, services.settings.unified.current.backend)
            assertEquals(front, services.settings.unified.current.frontend)
        }
    }

    test("stateless global and agent services compose cleanly and retain independent views") {
        withServices { services, _ ->
            val global = services.global
            val agent = services.agent
            val settings = global.getSettings()
            assertTrue(global.compareAndSetSettings(settings, settings))
            assertTrue(global.compareAndSetSettings(settings, settings.copy(sessionTitle = SessionTitleSettings(reasoningEffort = ReasoningEffort.High))))
            assertFalse(global.compareAndSetSettings(settings, settings))
            assertEquals(emptyList(), global.getSessionCatalog(false))
            val agentId = global.spawnTestSession()
            val head = agent.getHead(agentId)
            assertEquals(0, head.headIndex)
            assertEquals(head, agent.observeHead(agentId).first())
            for (types in listOf(
                AgentCommitType.IndexTypes,
                AgentCommitType.WorkTypes,
                AgentCommitType.SettingsTypes,
                AgentCommitType.LlmRequestMetaTypes,
                AgentCommitType.UnstableTypes,
            )) {
                agent.getFirstCommitsIn(agentId, BusinessRequests.HistoryPage(head.revertClock.value, 0, 1, types))
            }
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    agent.completeAgent(agentId, BusinessRequests.CompleteAgent())
                }.code,
            )
            assertEquals(listOf(agentId), global.getSessionCatalog(false).map { it.rootAgentId })
            assertTrue(global.archiveSession(agentId).lifecycle.isArchived)
            assertTrue(global.getSessionCatalog(false).isEmpty())
            assertTrue(global.getSessionCatalog(true).single().lifecycle.isArchived)
            assertFalse(global.unarchiveSession(agentId).lifecycle.isArchived)
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    agent.reopenAgent(agentId)
                }.code,
            )
            val copy = global.forkAgent(agentId)
            assertNotEquals(agentId, copy)
            assertTrue(global.deleteSession(copy))
            assertTrue(global.deleteSession(agentId))
            assertFalse(global.deleteSession(agentId))
            assertFailsWith<AgentNotFound> { agent.completeAgent(agentId, BusinessRequests.CompleteAgent()) }
            assertFailsWith<AgentNotFound> { agent.getHead(agentId) }
        }
    }

    test("session mutations persist through BackendPersistence without creating sessions directory while settings stay in settings.yml") {
        withServices { services, _ ->
            val home = services.settings.contextSettings.value.kodexHome
            val fs = SystemCoroutineFileSystem
            val global = services.global
            val agent = services.agent
            val search = services.registerDeepSeekSearchProvider()
            val before = global.getSettings()
            val updatedSettings = before.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = search.id))
            assertTrue(global.compareAndSetSettings(before, updatedSettings))
            val settingsFile = Path(home, "settings.yml")
            assertTrue(fs.readString(settingsFile).contains(search.id))
            val agentId = global.spawnTestSession()
            agent.submit(agentId, TurnControlRequests.Submit("cmd-1", listOf(ContentItem.InputText("Persistence mutation"))))
            assertNull(fs.metadataOrNull(Path(home, "sessions")))
            assertFalse(global.getSessionCatalog(true).single { it.rootAgentId == agentId }.lifecycle.isArchived)
            assertTrue(global.archiveSession(agentId).lifecycle.isArchived)
            assertTrue(global.getSessionCatalog(true).single { it.rootAgentId == agentId }.lifecycle.isArchived)
            assertFalse(global.unarchiveSession(agentId).lifecycle.isArchived)
            assertFalse(global.getSessionCatalog(true).single { it.rootAgentId == agentId }.lifecycle.isArchived)
            val forkAgentId = global.forkAgent(agentId)
            assertEquals(2, global.getSessionCatalog(true).size)
            assertNull(fs.metadataOrNull(Path(home, "sessions")))
            assertTrue(global.deleteSession(forkAgentId))
            assertTrue(global.deleteSession(agentId))
            assertTrue(global.getSessionCatalog(true).isEmpty())
            assertNull(fs.metadataOrNull(Path(home, "sessions")))
            assertEquals(search.id, global.getSettings().toolRouting.webSearchProviderId)
            assertTrue(fs.readString(settingsFile).contains(search.id))
        }
    }

    test("full-service MCP observes value updates") {
        withServices { services, _ ->
            val global = services.global
            val old = global.getSettings()
            val update = old.copy(
                mcpServers = mapOf(
                    "disabled" to McpServerConfiguration.StreamableHttp("https://example.invalid/mcp", enabled = false),
                ),
            )
            assertTrue(global.compareAndSetSettings(old, update))
            val snapshot = global.getMcpServersFlow().first { it.isNotEmpty() }
            assertEquals(1, snapshot.size)
            assertTrue(global.compareAndSetSettings(update, update))
            assertFailsWith<Throwable> { global.reconnectMcpServer("missing") }
            assertFailsWith<Throwable> { global.logoutMcpServer("missing") }
        }
    }

    test("schedule runner fires due schedule through stateless AgentEventBus and cleans one-shot row") {
        withServices { services, _ ->
            val global = services.global
            val index = global.spawnTestSession()
            val now = Clock.System.now()
            val created = services.schedules.create(
                agentId = index,
                trigger = ScheduleTriggerSpec.At(now),
                description = "daily check-in",
            )
            withTimeout(5.seconds) {
                while (services.schedules.list(index).isNotEmpty()) delay(10)
            }
            val queued = services.agent.observeControlsSnapshot(index).first { it.commands.isNotEmpty() }
            val steer = assertIs<TurnControl.Steer>(queued.commands.single())
            val event = assertIs<StableScheduleEvent>(steer.events.single())
            assertEquals(created.scheduleId, event.scheduleId)
            assertEquals("daily check-in", event.description)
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
                if (callsSinceArmed >= 3) {
                    failDeliveryCallsRemaining--
                    injectedFailures++
                    error("Transient delivery failure")
                }
            }
        }) { services, _ ->
            val global = services.global
            val index = global.spawnTestSession()
            val now = Clock.System.now()
            services.schedules.create(
                agentId = AgentId(index.value + 9999),
                trigger = ScheduleTriggerSpec.At(now),
                description = "orphan",
            )
            withTimeout(5.seconds) {
                while (services.schedules.list(AgentId(index.value + 9999)).isNotEmpty()) delay(10)
            }

            val firstDueAt = Clock.System.now() + 80.milliseconds
            val firstCreated = services.schedules.create(
                agentId = index,
                trigger = ScheduleTriggerSpec.At(firstDueAt),
                description = "retained-on-transient-failure",
            )
            val secondCreated = services.schedules.create(
                agentId = index,
                trigger = ScheduleTriggerSpec.At(firstDueAt + 5.milliseconds),
                description = "second-due-without-duplicate",
            )
            callsSinceArmed = 0
            failDeliveryCallsRemaining = 1
            gateArmed = true

            withTimeout(5.seconds) {
                while (services.schedules.list(index).isNotEmpty()) delay(10)
            }
            assertEquals(1, injectedFailures)
            val snapshot = withTimeout(5.seconds) {
                services.agent.observeControlsSnapshot(index).first { it.commands.size >= 2 }
            }
            delay(50)
            val events = snapshot.commands
                .filterIsInstance<TurnControl.Steer>()
                .flatMap { it.events }
                .filterIsInstance<StableScheduleEvent>()
            assertEquals(2, events.size)
            assertEquals(
                setOf(
                    firstCreated.scheduleId to "retained-on-transient-failure",
                    secondCreated.scheduleId to "second-due-without-duplicate",
                ),
                events.map { it.scheduleId to it.description }.toSet(),
            )
        }
    }

    test("global service covers environment rename, schedule update/delete, unified catalog queries, and frontend error admission") {
        withServices { services, _ ->
            val global = services.global
            val renamedEnv = global.renameEnvironment(EnvironmentId(FixtureDaemonId), "Primary Workstation")
            assertEquals("Primary Workstation", renamedEnv.displayName)
            val invalidEnvName = assertFailsWith<IllegalArgumentException> {
                global.renameEnvironment(EnvironmentId(FixtureDaemonId), "   ")
            }
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                generateSequence<Throwable>(invalidEnvName) { it.cause }.filterIsInstance<GlobalOperationRejected>().single().code,
            )

            val root = global.spawnTestSession("/workspace/unified")
            val heads = global.listSessionGroupHeads()
            assertEquals(listOf("/workspace/unified"), heads.map { it.cwd })
            val page = global.listUnifiedSessionsInGroup(UnifiedSessionGroupQuery(FixtureDaemonId, "/workspace/unified"))
            assertEquals(listOf(root), page.entries.map { it.rootAgentId })

            val future = Clock.System.now() + 3600.seconds
            val created = global.createSchedule(root, ScheduleTriggerSpec.At(future), "initial")
            assertEquals(DynamicEventId.Fired(created.scheduleId, 1L).encode(), created.nextFireEventId)
            val updated = global.updateSchedule(created.scheduleId, description = "edited")
            assertEquals("edited", updated.description)
            assertEquals(created.nextFireEventId, updated.nextFireEventId)
            assertEquals(updated, services.getSchedule(created.scheduleId))
            val invalidCron = assertFailsWith<IllegalArgumentException> {
                global.createSchedule(root, ScheduleTriggerSpec.Cron("not a cron"), "bad cron")
            }
            assertEquals(
                BusinessErrorCode.INVALID_SCHEDULE,
                generateSequence<Throwable>(invalidCron) { it.cause }.filterIsInstance<GlobalOperationRejected>().single().code,
            )
            val invalidUpdate = assertFailsWith<IllegalArgumentException> {
                global.updateSchedule(created.scheduleId, trigger = ScheduleTriggerSpec.Cron("bad"))
            }
            assertEquals(
                BusinessErrorCode.INVALID_SCHEDULE,
                generateSequence<Throwable>(invalidUpdate) { it.cause }.filterIsInstance<GlobalOperationRejected>().single().code,
            )
            val missingSchedule = assertFailsWith<IllegalArgumentException> {
                global.updateSchedule(created.scheduleId + 9999L, description = "missing")
            }
            assertEquals(
                BusinessErrorCode.SCHEDULE_NOT_FOUND,
                generateSequence<Throwable>(missingSchedule) { it.cause }.filterIsInstance<GlobalOperationRejected>().single().code,
            )
            assertTrue(global.deleteSchedule(created.scheduleId))
            assertNull(services.getSchedule(created.scheduleId))

            assertEquals(FrontendErrorAdmission.Admitted, global.reportFrontendError("renderer hiccup"))
        }
    }

    test("global ACP client upsert and delete map only AcpClientConfigConflict to 409 while unrelated IllegalStateException propagates") {
        var activeRefs = setOf<String>()
        var injectedUpsertFailure: IllegalStateException? = null
        var injectedDeleteFailure: IllegalStateException? = null
        val backingStore = InMemoryAcpClientConfigStore(hasActiveSessionReference = { it in activeRefs })
        val store = object : AcpClientConfigStore {
            override suspend fun listClientConfigs(): List<AcpClientConfig> = backingStore.listClientConfigs()
            override suspend fun getClientConfig(id: String): AcpClientConfig? = backingStore.getClientConfig(id)
            override suspend fun upsertClientConfig(
                id: String?,
                name: String,
                environmentId: String,
                command: String,
                args: List<String>,
                defaults: Map<String, String>,
            ): AcpClientConfig {
                injectedUpsertFailure?.let { throw it }
                return backingStore.upsertClientConfig(id, name, environmentId, command, args, defaults)
            }

            override suspend fun deleteClientConfig(id: String): Boolean {
                injectedDeleteFailure?.let { throw it }
                return backingStore.deleteClientConfig(id)
            }

            override suspend fun cacheClientConfigOptions(
                observed: AcpClientConfig,
                options: List<AcpConfigOption>,
            ): AcpClientConfig? = backingStore.cacheClientConfigOptions(observed, options)
        }
        val envs = object : AcpEnvironmentBridgeProvider {
            private val items = listOf(
                AcpEnvironmentDescriptor("env-1", "Env One", online = true, generation = 1L),
                AcpEnvironmentDescriptor("env-2", "Env Two", online = true, generation = 1L),
            )
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = items
            override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? = items.firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? = items.firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> = error("Unused transport in RPC mapping test")
        }
        val scope = CoroutineScope(SupervisorJob())
        val configService = AcpClientConfigService(scope, store, envs)
        try {
            withServices(acpClientConfigService = configService) { services, _ ->
                val global = services.global
                val created = global.upsertAcpClientConfig("acp-1", "Codex", "env-1", "codex-acp", listOf("--v1"), emptyMap())
                assertEquals("acp-1", created.id)

                val edited = global.upsertAcpClientConfig("acp-1", "Codex v2", "env-1", "codex-acp", listOf("--v2"), mapOf("model" to "m2"))
                assertEquals(listOf("--v2"), edited.args)

                // Cross-environment move (known or unknown target) maps to ACP_CLIENT_CONFIG_CONFLICT / NotApplied.
                for (targetEnv in listOf("env-2", "unknown-env")) {
                    val failure = assertFailsWith<IllegalArgumentException> {
                        global.upsertAcpClientConfig("acp-1", "Moved", targetEnv, "codex-acp", listOf("--v2"), emptyMap())
                    }
                    val marker = failure.unwrapGlobalMarker()
                    assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, marker.code)
                    assertEquals(BusinessEffect.NotApplied, marker.effect)
                    assertIs<AcpClientConfigConflict>(marker.cause)
                }

                // New profile on unknown environment maps to INVALID_REQUEST / NotApplied.
                val badEnv = assertFailsWith<IllegalArgumentException> {
                    global.upsertAcpClientConfig("brand-new", "Bad", "unknown-env", "codex-acp", emptyList(), emptyMap())
                }
                val badMarker = badEnv.unwrapGlobalMarker()
                assertEquals(BusinessErrorCode.INVALID_REQUEST, badMarker.code)
                assertEquals(BusinessEffect.NotApplied, badMarker.effect)

                // Unrelated IllegalStateException on upsert must propagate unwrapped (never mapped to 409).
                injectedUpsertFailure = IllegalStateException("database pool exhausted")
                val upsertUnexpected = assertFailsWith<IllegalStateException> {
                    global.upsertAcpClientConfig("acp-1", "Codex v3", "env-1", "codex-acp", listOf("--v3"), emptyMap())
                }
                assertEquals("database pool exhausted", upsertUnexpected.message)
                assertTrue(generateSequence<Throwable>(upsertUnexpected) { it.cause }.none { it is GlobalOperationRejected })
                injectedUpsertFailure = null

                // Referenced delete maps AcpClientConfigConflict to ACP_CLIENT_CONFIG_CONFLICT / NotApplied.
                activeRefs = setOf("acp-1")
                val deleteConflict = assertFailsWith<IllegalArgumentException> {
                    global.deleteAcpClientConfig("acp-1")
                }
                val deleteMarker = deleteConflict.unwrapGlobalMarker()
                assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, deleteMarker.code)
                assertEquals(BusinessEffect.NotApplied, deleteMarker.effect)
                assertIs<AcpClientConfigConflict>(deleteMarker.cause)
                activeRefs = emptySet()

                // Unrelated IllegalStateException on delete must propagate unwrapped (never mapped to 409).
                injectedDeleteFailure = IllegalStateException("storage read-only")
                val deleteUnexpected = assertFailsWith<IllegalStateException> {
                    global.deleteAcpClientConfig("acp-1")
                }
                assertEquals("storage read-only", deleteUnexpected.message)
                assertTrue(generateSequence<Throwable>(deleteUnexpected) { it.cause }.none { it is GlobalOperationRejected })
                injectedDeleteFailure = null

                assertFalse(global.deleteAcpClientConfig("missing-id"))
                assertTrue(global.deleteAcpClientConfig("acp-1"))
            }
        } finally {
            scope.cancel()
        }
    }
}

internal fun IllegalArgumentException.unwrapGlobalMarker(): GlobalOperationRejected =
    assertIs(generateSequence(this) { it.cause as? IllegalArgumentException }.last().cause)

internal suspend fun withServices(
    titleGenerator: SessionTitleGenerator? = null,
    checkAdmission: () -> Unit = {},
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener = { _, _, _ ->
        error("OAuth listener not configured in test.")
    },
    seedDefaultProvider: Boolean = true,
    acpClientConfigService: AcpClientConfigService? = null,
    invocationVerifier: AgentInvocationVerifier = AgentInvocationVerifier { _, _ -> true },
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
        fetchModelCatalog {
            OpenAiModelCatalogFetchResult.Success(
                ModelsResponse(
                    BuiltInModelCatalog + listOf(
                        ModelInfo(
                            OpenAiModelId("test-model"),
                            "Test Model",
                            contextWindow = 100_000,
                            maxContextWindow = 100_000,
                        ),
                    ),
                ),
            )
        }
        getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
        listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
        getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
        consumeCodexRateLimitResetCredit { request, _ ->
            assertEquals("specific", request.creditId)
            OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.NoCredit))
        }
        createResponse {
            flow {
                emit(
                    ResponsesStreamEvent.OutputItemDone(
                        0,
                        ResponseItem.Message(
                            id = ResponseItemId("message"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("answer")),
                        ),
                    ),
                )
                emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
            }
        }
    }
    val client = object : OpenAiClient by mock {
        override fun close() {
            clientClosed = true
            mock.close()
        }
    }
    val providerRepo = InMemoryProviderRepository().apply {
        if (seedDefaultProvider) {
            upsertApiKey(
                UpsertApiKeyProviderRequest(
                    label = "Test Fixture Provider",
                    baseUrl = "https://fixture.invalid/v1",
                    apiKey = "sk-fixture-0000",
                    capabilities = setOf(ProviderCapability.Llm),
                ),
                now = Clock.System.now(),
            )
        }
    }
    try {
        withInMemoryBackendServices(
            home = root,
            codexHome = Path(root, "codex"),
            agentsHome = Path(root, "agents"),
            defaults = defaultBackendSettings().copy(
                newSession = KodexNewSessionSettings(providerConfig = FixtureProvider.toSelection().copy(providerId = null)),
                sessionTitle = SessionTitleSettings(providerId = providerRepo.listAll().firstOrNull()?.id.takeIf { titleGenerator != null }),
            ),
            createLoginClient = { login },
            createClient = { client },
            createTitleGenerator = titleGenerator?.let { generator -> { generator } },
            checkAdmission = checkAdmission,
            providerRepository = providerRepo,
            openOAuthListener = openOAuthListener,
            acpClientConfigService = acpClientConfigService,
            invocationVerifier = invocationVerifier,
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

    override fun close() {
        closed = true
    }
}
