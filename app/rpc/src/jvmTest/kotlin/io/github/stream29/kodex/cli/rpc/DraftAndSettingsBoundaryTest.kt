@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.SystemTemporaryDirectory
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlinx.rpc.registerService
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Real backend/default CAS and draft lifecycle, with no draft Session Settings source. */
val draftAndSettingsBoundaryTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("supplied draft parent cancellation joins Composer and settings observations") {
        frontend {
            val parent = Job(coroutineContext[Job])
            val draft = RpcSessionDraft(home.toString(), views, global, CoroutineScope(coroutineContext + parent))
            draft.composer.update("retained")
            parent.cancelAndJoin()
            assertEquals(ComposerLifecycle.Closed, draft.composer.state.value.lifecycle)
            assertTrue(parent.children.none())
            assertFailsWith<IllegalStateException> { draft.composer.update("late") }
            assertFailsWith<IllegalStateException> { draft.editResponses({ it.model }, { it.copy(model = OpenAiModelId("late")) }) }
            assertTrue(services.global.getSessionCatalog(true).isEmpty())
            global.ensureActive()
        }
    }
    test("explicit draft close leaves borrowed global views sibling and backend turn alive") {
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        frontend(response = {
            running.complete(Unit)
            finish.await()
            emit(ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)))
        }) {
            val parent = Job(coroutineContext[Job])
            val scope = CoroutineScope(coroutineContext + parent)
            val first = RpcSessionDraft(home.toString(), views, global, scope)
            val sibling = RpcSessionDraft(home.toString(), views, global, scope)
            try {
                val index = services.global.spawnFixtureSession(home.toString())
                val persisted = views.open(index)
                persisted.current().submit(listOf(ContentItem.InputText("backend turn")))
                try {
                    running.await()
                    first.close()
                    assertTrue(parent.isActive)
                    assertEquals(ComposerLifecycle.Closed, first.composer.state.value.lifecycle)
                    sibling.composer.update("still editable")
                    sibling.updateWorkingDirectory(SystemTemporaryDirectory.toString())
                    sibling.editResponses({ it.serviceTier }, { it.copy(serviceTier = ServiceTier.Fast) })
                    assertTrue(services.runtime.getRunningTurn(persisted.agentId))
                    global.ensureActive()
                    finish.complete(Unit)
                    services.runtime.getRunningTurnFlow(persisted.agentId).first { !it }
                    assertEquals(1, services.global.getSessionCatalog(true).size)
                } finally { finish.complete(Unit) }
            } finally { finish.complete(Unit); first.close(); sibling.close(); parent.cancelAndJoin() }
        }
    }
    test("no selected Session has a stateless unavailable source instead of a draft editor") {
        frontend {
            val source = UnavailableSessionSettingsDataSource
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, global.providerCatalogs), this)
            try {
                assertEquals(SessionSettingsDataState.Unavailable, source.state.value)
                assertEquals(SessionSettingsDataState.Unavailable, vm.state.value)
                assertFalse(source.tryRenameSession(0, "not a draft name"))
                assertFalse(
                    source.tryUpdateSettings(
                        0,
                        KodexAgentSettings(
                            cwd = AgentCwd("test-daemon", home.toString()),
                            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("unused"))),
                        ),
                    ),
                )
                vm.close()
                assertEquals(SessionSettingsDataState.Unavailable, source.state.value)
                assertTrue(services.global.getSessionCatalog(true).isEmpty())
            } finally { vm.close() }
        }
    }
    for (sameField in listOf(false, true)) {
        test("draft defaults CAS preserves unrelated fields and rejects changed tuple target=$sameField") {
            frontend {
                var attempts = 0
                val rpc = object : GlobalRpc by services.global {
                    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                        attempts++
                        if (attempts == 1) {
                            val competing = expect.copy(
                                newSession = expect.newSession.copy(
                                    providerConfig = if (sameField) (expect.newSession.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("competing")) else expect.newSession.providerConfig,
                                    requestUserInputMode = RequestUserInputMode.NoQuestion,
                                ),
                                sessionTitle = expect.sessionTitle.copy(model = OpenAiModelId("unrelated-title")),
                            )
                            assertTrue(services.global.compareAndSetSettings(expect, competing))
                        }
                        return services.global.compareAndSetSettings(expect, update)
                    }
                }
                val observed = RpcGlobalSettings.open(rpc, this, 80)
                val draft = RpcSessionDraft(home.toString(), views, observed, this)
                try {
                    suspend fun edit() = draft.editDefaults(
                        { (it.providerConfig as AgentProviderSelection.Responses).let { provider -> Triple(provider.model, provider.reasoningEffort, provider.serviceTier) } },
                        { it.copy(providerConfig = (it.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("requested"), reasoningEffort = ReasoningEffort.Max, serviceTier = ServiceTier.Fast)) },
                    )
                    if (sameField) assertFailsWith<IllegalStateException> { edit() } else edit()
                    val result = services.global.getSettings()
                    assertEquals(OpenAiModelId(if (sameField) "competing" else "requested"), (result.newSession.providerConfig as AgentProviderSelection.Responses).model)
                    assertEquals(if (sameField) ReasoningEffort.Medium else ReasoningEffort.Max, (result.newSession.providerConfig as AgentProviderSelection.Responses).reasoningEffort)
                    assertEquals(if (sameField) ServiceTier.Default else ServiceTier.Fast, (result.newSession.providerConfig as AgentProviderSelection.Responses).serviceTier)
                    assertEquals(RequestUserInputMode.NoQuestion, result.newSession.requestUserInputMode)
                    assertEquals(OpenAiModelId("unrelated-title"), result.sessionTitle.model)
                    assertEquals(if (sameField) 1 else 2, attempts)
                    assertTrue(services.global.getSessionCatalog(true).isEmpty())
                } finally { draft.close(); observed.close(); observed.join() }
            }
        }
    }
    for (defaults in listOf(false, true)) {
        test("command-local cancellation ends actual ${if (defaults) "defaults" else "global"} admission with parent alive") {
            frontend(fixtureModels = listOf(io.github.stream29.kodex.openai.ModelInfo(
                OpenAiModelId("cancelled"), "Cancelled", ReasoningEffort.High,
                listOf(io.github.stream29.kodex.openai.ReasoningEffortPreset(ReasoningEffort.High, "High")),
            ))) {
                val entered = CompletableDeferred<Unit>()
                val cancelCommand = CompletableDeferred<Unit>()
                var writes = 0
                val rpc = object : GlobalRpc by services.global {
                    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                        writes++
                        entered.complete(Unit)
                        cancelCommand.await()
                        throw CancellationException("one command cancelled")
                    }
                }
                val observed = RpcGlobalSettings.open(rpc, this, 80)
                val page = if (defaults) null else RpcGlobalEditor(observed, rpc, this)
                val defaultPage = if (defaults) RpcNewSessionSettings(observed, this) else null
                try {
                    val id = observed.providerCatalogs.first { entries ->
                        entries.any { entry -> entry.baseModels.any { it.slug.value == "cancelled" } }
                    }.single().provider.id
                    if (defaults) defaultPage!!.updateModel(defaultPage.state.value.revision, OpenAiModelId("cancelled"))
                    else page!!.sessionTitleSettings.setProviderId(id)
                    entered.await()
                    cancelCommand.complete(Unit)
                    yield(); yield()
                    assertTrue(coroutineContext[Job]!!.isActive)
                    assertNull(observed.operationFailure.value)
                    if (defaults) defaultPage!!.updateModel(defaultPage.state.value.revision, OpenAiModelId("cancelled"))
                    else page!!.sessionTitleSettings.setProviderId(id)
                    observed.operationFailure.first { it != null }
                    assertEquals(1, writes, "Dead consumer must reject, not falsely admit a later write.")
                    assertNotEquals(OpenAiModelId("cancelled"), (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model)
                } finally {
                    cancelCommand.complete(Unit)
                    page?.close(); defaultPage?.close(); observed.close(); observed.join()
                }
            }
        }
    }
    test("zero length and stale revisions never create or open a Session") {
        frontend {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            var opens = 0
            try {
                assertNull(draft.submit(draft.composer.state.value.revision) { opens++; views.openImmediate(it) })
                val old = draft.composer.update("old")
                draft.composer.update("new")
                assertNull(draft.submit(old) { opens++; views.openImmediate(it) })
                assertEquals("new", draft.composer.state.value.text)
                assertEquals(0, opens)
                assertTrue(services.global.getSessionCatalog(true).isEmpty())
            } finally { draft.close() }
        }
    }
    test("cwd-only creation uses backend defaults even while the frontend defaults subscription is paused") {
        frontend {
            val release = CompletableDeferred<Unit>()
            val rpc = object : GlobalRpc by services.global {
                override fun getSettingsFlow(): Flow<BackendSettings> = flow {
                    emit(services.global.getSettings())
                    release.await()
                    emitAll(services.global.getSettingsFlow())
                }
            }
            val observed = RpcGlobalSettings.open(rpc, this, 80)
            val draft = RpcSessionDraft(home.toString(), views, observed, this)
            try {
                val old = services.global.getSettings()
                val actual = old.copy(newSession = old.newSession.copy(
                    providerConfig = (old.newSession.providerConfig as AgentProviderSelection.Responses).copy(
                        model = OpenAiModelId("backend-current"),
                        reasoningEffort = ReasoningEffort.Max,
                        serviceTier = ServiceTier.Fast,
                    ),
                    requestUserInputMode = RequestUserInputMode.NoQuestion,
                ))
                assertTrue(services.global.compareAndSetSettings(old, actual))
                assertEquals(OpenAiModelId("test-model"), (observed.settings.value.newSession.providerConfig as AgentProviderSelection.Responses).model)
                assertEquals(OpenAiModelId("test-model"), (draft.settings.value.providerConfig as AgentProviderSelection.Responses).model)
                val cwd = Fs.resolve(SystemTemporaryDirectory).toString()
                draft.updateWorkingDirectory(cwd)
                val view = assertNotNull(withTimeout(5.seconds) {
                    draft.submit(draft.composer.update("no defaults barrier"), views::openImmediate)
                })
                view.status.first { it == SessionViewStatus.Ready }
                val created = view.current().settings.value
                val createdRunner = assertIs<AgentRunnerSettings.Responses>(created.runner)
                assertEquals(OpenAiModelId("backend-current"), createdRunner.providerConfig.model)
                assertEquals(ReasoningEffort.Max, createdRunner.reasoning.effort)
                assertEquals(ServiceTier.Fast, createdRunner.providerConfig.serviceTier)
                assertEquals(RequestUserInputMode.NoQuestion, created.requestUserInputMode)
                assertEquals(cwd, created.cwd.path)
                assertFalse(release.isCompleted)
                release.complete(Unit)
                draft.settings.first {
                    (it.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("backend-current") &&
                        it.cwd?.path == home.toString()
                }
            } finally { release.complete(Unit); draft.close(); observed.close(); observed.join() }
        }
    }
    for ((label, text) in listOf("spaces" to "   ", "newlines" to "\n\n", "padded" to " \n first message \t\n")) {
        test("first submit rejects blank input and trims outer whitespace: $label") {
            frontend {
                val draft = RpcSessionDraft(home.toString(), views, global, this)
                try {
                    val revision = draft.composer.update(text)
                    val view = draft.submit(revision, views::openImmediate)
                    if (text.isBlank()) {
                        assertNull(view)
                        assertEquals(text, draft.composer.state.value.text)
                    } else {
                        val message = readFirstUserMessage(services, assertNotNull(view).agentId)
                        assertEquals(listOf(ContentItem.InputText("first message")), message.content)
                        assertEquals("", draft.composer.state.value.text)
                    }
                } finally { draft.close() }
            }
        }
    }
    for (boundary in listOf("spawnSession", "submit")) {
        test("in-flight $boundary duplicates do not queue and late completion preserves newer text and ABA directory edit") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var creations = 0
            var opened = false
            frontend(decorate = { original ->
                object : RpcClient by original {
                    override suspend fun <T> call(call: RpcCall): T {
                        if (call.callableName == "spawnSession") creations++
                        if (call.callableName == "submit") assertTrue(opened)
                        if (call.callableName == boundary && creations == 1) {
                            entered.complete(Unit)
                            release.await()
                        }
                        return original.call(call)
                    }
                }
            }) {
                val draft = RpcSessionDraft(home.toString(), views, global, this)
                val capturedCwd = Fs.resolve(SystemTemporaryDirectory).toString()
                draft.updateWorkingDirectory(capturedCwd)
                val revision = draft.composer.update("captured")
                val submitting = async {
                    draft.submit(revision) { index -> views.openImmediate(index).also { opened = true } }
                }
                try {
                    entered.await()
                    assertEquals("captured", draft.composer.state.value.text)
                    draft.settings.first { it.cwd?.path == capturedCwd }
                    assertNull(withTimeout(2.seconds) { draft.submit(revision, views::openImmediate) })
                    val later = draft.composer.update("later")
                    draft.updateWorkingDirectory(home.toString())
                    draft.updateWorkingDirectory(capturedCwd)
                    assertNull(withTimeout(2.seconds) { draft.submit(later, views::openImmediate) })
                    assertEquals(1, creations)
                    release.complete(Unit)
                    val first = assertNotNull(submitting.await())
                    first.status.first { it == SessionViewStatus.Ready }
                    assertEquals(capturedCwd, first.current().settings.value.cwd.path)
                    assertEquals("later", draft.composer.state.value.text)
                    assertEquals(later, draft.composer.state.value.revision)
                    yield()
                    assertEquals(capturedCwd, draft.settings.value.cwd?.path)
                    assertNull(draft.submit(revision, views::openImmediate))
                    val next = assertNotNull(draft.submit(later, views::openImmediate))
                    assertNotEquals(first.agentId, next.agentId)
                    assertEquals(2, creations)
                    assertEquals("", draft.composer.state.value.text)
                    draft.settings.first { it.cwd?.path == home.toString() }
                } finally { release.complete(Unit); submitting.cancelAndJoin(); draft.close() }
            }
        }
    }
    test("normal success resets only after submit admission and does not wait for model completion") {
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        frontend(response = {
            running.complete(Unit)
            finish.await()
            emit(ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)))
        }) {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            try {
                draft.updateWorkingDirectory(Fs.resolve(SystemTemporaryDirectory).toString())
                val revision = draft.composer.update("accepted")
                val view = assertNotNull(withTimeout(5.seconds) { draft.submit(revision, views::openImmediate) })
                running.await()
                assertTrue(services.runtime.getRunningTurn(view.agentId))
                assertFalse(finish.isCompleted)
                assertEquals("", draft.composer.state.value.text)
                draft.settings.first { it.cwd?.path == home.toString() }
            } finally { finish.complete(Unit); draft.close() }
        }
    }
    test("renderer wait cancellation does not cancel submission invoked by a surviving frontend command owner") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        frontend(decorate = { original ->
            object : RpcClient by original {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "submit") {
                        entered.complete(Unit)
                        release.await()
                    }
                    return original.call(call)
                }
            }
        }) {
            val commandOwner = Job(coroutineContext[Job])
            val frontendScope = CoroutineScope(coroutineContext + commandOwner)
            val draft = RpcSessionDraft(home.toString(), views, global, frontendScope)
            val revision = draft.composer.update("surviving command")
            val accepted = frontendScope.async { draft.submit(revision, views::openImmediate) }
            val rendererWait = launch { accepted.await() }
            try {
                entered.await()
                rendererWait.cancelAndJoin()
                assertTrue(accepted.isActive)
                assertEquals("surviving command", draft.composer.state.value.text)
                release.complete(Unit)
                assertNotNull(accepted.await())
                assertEquals("", draft.composer.state.value.text)
                assertEquals(1, services.global.getSessionCatalog(true).size)
            } finally {
                release.complete(Unit)
                rendererWait.cancelAndJoin()
                accepted.cancelAndJoin()
                draft.close()
                commandOwner.cancelAndJoin()
            }
        }
    }
    for (phase in listOf("spawnSession", "open", "submit")) {
        test("$phase failure propagates without reset replay deletion or extra submit") {
            var creates = 0
            var submits = 0
            frontend(decorate = { original ->
                object : RpcClient by original {
                    override suspend fun <T> call(call: RpcCall): T {
                        when (call.callableName) {
                            "spawnSession" -> creates++
                            "submit" -> submits++
                        }
                        val result = original.call<T>(call)
                        if (call.callableName == phase) error("lost $phase reply")
                        return result
                    }
                }
            }) {
                val draft = RpcSessionDraft(home.toString(), views, global, this)
                try {
                    val cwd = Fs.resolve(SystemTemporaryDirectory).toString()
                    draft.updateWorkingDirectory(cwd)
                    val revision = draft.composer.update("keep exact input")
                    assertFailsWith<IllegalStateException> {
                        draft.submit(revision) { index ->
                            if (phase == "open") error("open failed")
                            views.openImmediate(index)
                        }
                    }
                    assertEquals("keep exact input", draft.composer.state.value.text)
                    assertEquals(revision, draft.composer.state.value.revision)
                    draft.settings.first { it.cwd?.path == cwd }
                    assertEquals(1, creates)
                    assertEquals(if (phase == "submit") 1 else 0, submits)
                    assertEquals(1, services.global.getSessionCatalog(true).size)
                    draft.composer.update("still editable")
                    draft.updateWorkingDirectory(home.toString())
                } finally { draft.close() }
            }
        }
    }
    test("command owner cancellation during submit propagates without reset") {
        val entered = CompletableDeferred<Unit>()
        frontend(decorate = { original ->
            object : RpcClient by original {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "submit") {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    return original.call(call)
                }
            }
        }) {
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            val revision = draft.composer.update("retained")
            val command = async { draft.submit(revision, views::openImmediate) }
            try {
                entered.await()
                command.cancelAndJoin()
                assertFailsWith<CancellationException> { command.await() }
                assertEquals("retained", draft.composer.state.value.text)
                assertEquals(1, services.global.getSessionCatalog(true).size)
            } finally { command.cancelAndJoin(); draft.close() }
        }
    }
    test("NewSessionViewModel resolves remote ~ via GlobalRpc tracks live EnvironmentDescriptor and revokes via RpcGlobalEditor") {
        frontend {
            val remoteMac = EnvironmentDescriptor(
                environmentId = EnvironmentId("remote-mac"),
                displayName = "Alice MacBook",
                osPlatform = OsPlatform.Macos,
                hostname = "alice-mbp",
                status = EnvironmentStatus.Online,
            )
            val remoteOffline = EnvironmentDescriptor(
                environmentId = EnvironmentId("remote-offline"),
                displayName = "Offline Linux",
                osPlatform = OsPlatform.Linux,
                hostname = "linux-box",
                status = EnvironmentStatus.Offline,
            )
            val envsFlow = MutableStateFlow(listOf(remoteOffline))
                        val validateQueries = mutableListOf<DirectoryQuery>()
            val createdEnvs = mutableMapOf<AgentId, SessionSpawnRequest>()
            val customGlobal = object : GlobalRpc by services.global {
                override suspend fun getEnvironments(): List<EnvironmentDescriptor> = envsFlow.value
                override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = envsFlow.asStateFlow()
                override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
                    envsFlow.update { list ->
                        list.map { if (it.environmentId == environmentId) it.copy(status = EnvironmentStatus.Revoked) else it }
                    }
                    return true
                }
                override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
                    validateQueries += query
                    return when (query.environmentId) {
                        "remote-mac" -> DirectoryValidationResult.Directory("/Users/alice")
                        "remote-offline" -> DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem)
                        else -> services.global.validateDirectory(query)
                    }
                }
                override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult =
                    services.global.spawnSession(request.copy(cwd = AgentCwd("test-daemon", home.toString()))).also { result ->
                        if (result is SessionSpawnResult.Created) createdEnvs[result.rootAgentId] = request
                    }
            }
            withInMemoryRpc(registerServices = {
                registerService<GlobalRpc> { customGlobal }
                registerService<AgentRuntimeRpc> { services.runtime }
            }) { raw ->
                val customServices = RpcServices(RestoringRpcClient(raw))
                val customSettings = RpcGlobalSettings.open(customServices.global, this, 80)
                val customViews = RpcSessionViews(
                    this, customServices, customSettings.models, {}, environments = customSettings.environments,
                )
                val factory = DefaultNewSessionViewModelFactory(customViews, customViews, customSettings, this)
                val vm = factory.create(NewSessionViewModelArguments(backendUrl = "https://kodex.example"))
                val editor = RpcGlobalEditor(customSettings, customServices.global, this)
                try {
                    assertEquals("", vm.environmentId.value)
                    assertTrue("https://kodex.example" in vm.daemonRegistrationCommand)
                    val rev = vm.composer.update("hello remote mac")
                    assertNull(vm.submit(rev))
                    assertEquals("hello remote mac", vm.composer.state.value.text)
                    assertTrue(createdEnvs.isEmpty())
                    assertTrue(validateQueries.isEmpty())

                    // Connecting the first daemon selects it and queries its own home.
                    envsFlow.value = listOf(remoteOffline, remoteMac)
                    vm.environmentId.first { it == "remote-mac" }
                    vm.settings.first { it.cwd?.path == "/Users/alice" }
                    assertEquals(DirectoryQuery("~", "", "remote-mac"), validateQueries.last())

                    // An exact target is retained, but neither home resolution nor submission uses an offline daemon.
                    vm.selectEnvironment("remote-offline")
                    vm.settings.first { it.cwd == AgentCwd("remote-offline", "~") }
                    assertEquals("remote-offline", vm.environmentId.value)
                    assertNull(vm.submit(rev))
                    assertEquals(listOf(DirectoryQuery("~", "", "remote-mac")), validateQueries)

                    val other = remoteMac.copy(environmentId = EnvironmentId("other-mac"), displayName = "Other Mac")
                    envsFlow.value = listOf(remoteOffline, remoteMac, other)
                    vm.environments.first { other in it }
                    vm.updateEnvironmentAndDirectory("other-mac", "/Users/alice")
                    vm.settings.first { it.cwd == AgentCwd("other-mac", "/Users/alice") }
                    vm.updateEnvironmentAndDirectory("remote-mac", "/Users/alice")
                    vm.settings.first { it.cwd == AgentCwd("remote-mac", "/Users/alice") }
                    assertEquals(listOf(DirectoryQuery("~", "", "remote-mac")), validateQueries)

                    val session = assertNotNull(vm.submit(rev))
                    val request = assertNotNull(createdEnvs[session.agentId])
                    assertEquals(AgentCwd("remote-mac", "/Users/alice"), request.cwd)
                    assertNull(request.providerConfig)
                    assertNull(request.requestUserInputMode)
                    assertNull(request.source)

                    suspend fun removeEnvironment(id: EnvironmentId) {
                        val settings = editor.environmentSettings
                        settings.details(id)
                        val details = settings.state.first {
                            it.dialog is io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog.Details
                        }.dialog as io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog.Details
                        settings.requestDelete(details.token)
                        val deleting = settings.state.first {
                            it.dialog is io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog.Deleting
                        }.dialog as io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog.Deleting
                        settings.confirmDelete(deleting.token)
                    }
                    removeEnvironment(EnvironmentId("remote-mac"))
                    vm.environments.first { envs ->
                        envs.any { it.environmentId == remoteMac.environmentId && it.status == EnvironmentStatus.Revoked }
                    }
                    assertEquals("remote-mac", vm.environmentId.value)
                    removeEnvironment(other.environmentId)
                    vm.environments.first { envs -> envs.none { it.status == EnvironmentStatus.Online } }
                    assertEquals("remote-mac", vm.environmentId.value)

                } finally {
                    editor.close()
                    vm.close()
                    customViews.shutdown()
                    customSettings.close()
                }
            }
        }
    }
}

private suspend fun readFirstUserMessage(services: RpcServices, agentId: AgentId): StableUserMessage =
    withTimeout(5.seconds) {
        while (true) {
            val query = AgentSnapshotQuery.Open(InitialWindow.Latest(HistoryPaging.InitialLoadSize))
            val open = assertIs<AgentSnapshotResult.Open>(services.runtime.snapshot(agentId, query))
            val user = open.window.items.filterIsInstance<UnitRow.Stable>()
                .lastOrNull { it.row.commit is StableUserMessage }
            if (user != null) return@withTimeout assertIs<StableUserMessage>(user.row.commit)
            delay(10)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }
