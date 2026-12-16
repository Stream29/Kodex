@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.mcpsettings.McpSettingsDialog
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.test.InMemorySettingsPersistence
import io.github.stream29.kodex.cli.app.createSidebarSettingsViewModel
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.accountusage.*
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.rpc.RpcClient
import kotlinx.rpc.RpcCall
import kotlin.test.*
import kotlin.time.Instant

private fun selectionModels(vararg ids: String): List<ModelInfo> = ids.map { id ->
    ModelInfo(OpenAiModelId(id), id, ReasoningEffort.High, listOf(ReasoningEffortPreset(ReasoningEffort.High, "High")))
}

private suspend fun RpcGlobalSettings.catalogWith(id: String): String =
    providerCatalogs.first { entries -> entries.any { it.availableReasoningEfforts(OpenAiModelId(id)).isNotEmpty() } }
        .first { it.availableReasoningEfforts(OpenAiModelId(id)).isNotEmpty() }.provider.id

private fun queueHook(page: RpcGlobalEditor, hook: NotificationHook, frontend: Boolean = false) {
    val child = if (frontend) page.frontendErrorHooks else page.hookSettings
    child.add()
    val editing = assertIs<io.github.stream29.kodex.app.hooksettings.HookSettingsDialog.Editing>(
        child.state.value.dialog,
    )
    child.updateDraft(editing.token) { io.github.stream29.kodex.app.hooksettings.HookEditorDraft(
        name = hook.name, command = hook.command, types = hook.types, environmentId = hook.environmentId,
    ) }
    child.save(editing.token)
}

val rpcSettingsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("all six startup reads overlap and ACP client configs recover without an environment change") {
        frontend {
            val arrived = MutableStateFlow<Set<String>>(emptySet())
            val release = CompletableDeferred<Unit>()
            val firstAcp = CompletableDeferred<Unit>()
            var acpAttempts = 0
            fun <T> held(name: String, read: () -> Flow<T>) = flow {
                arrived.update { it + name }
                release.await()
                read().collect { emit(it) }
            }
            val delegate = services.global
            val rpc = object : GlobalRpc by delegate {
                override fun getSettingsFlow() = held("settings", delegate::getSettingsFlow)
                override fun getProvidersFlow() = held("providers", delegate::getProvidersFlow)
                override fun getProviderCatalogsFlow() = held("catalogs", delegate::getProviderCatalogsFlow)
                override fun getMcpServersFlow() = held("mcp", delegate::getMcpServersFlow)
                override fun getEnvironmentsFlow() = held("environments", delegate::getEnvironmentsFlow)
                override fun getFrontendSettingsFlow() = held("frontend", delegate::getFrontendSettingsFlow)
                override suspend fun listAcpClientConfigs(): List<io.github.stream29.kodex.acp.contract.AcpClientConfig> {
                    if (++acpAttempts == 1) {
                        firstAcp.complete(Unit)
                        throw io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable("temporary ACP read failure")
                    }
                    return emptyList()
                }
            }
            val owner = this
            val opening = async { RpcGlobalSettings.open(rpc, owner, 80) }
            withTimeout(5_000) { arrived.first { it.size == 6 } }
            release.complete(Unit)
            val global = opening.await()
            try {
                firstAcp.await()
                withTimeout(5_000) { global.acpClientsOrNull.first { it != null } }
                assertEquals(2, acpAttempts)
            } finally {
                global.close()
                global.join()
            }
        }
    }

    for (closing in listOf(true, false)) {
        test("global observation reports live failures without closing the owner, closing=$closing") {
            frontend { supervisorScope {
                val entered = CompletableDeferred<Unit>()
                val proceed = CompletableDeferred<Unit>()
                val ready = CompletableDeferred<RpcGlobalSettings>()
                val error = io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable("controlled transport failure")
                val reported = CompletableDeferred<Throwable>()
                val rpc = object : GlobalRpc by services.global {
                    override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> = flow {
                        emit(emptyList())
                        entered.complete(Unit)
                        try { proceed.await() } finally { throw error }
                    }
                }
                val task = async {
                    coroutineScope {
                        val global = RpcGlobalSettings.open(rpc, this, 80, RpcReconnectNotifications(
                            onFailure = { _, failure -> reported.complete(failure) },
                        ))
                        try {
                            ready.complete(global)
                            awaitCancellation()
                        } finally { global.close(); global.join() }
                    }
                }
                try {
                    val global = ready.await()
                    entered.await()
                    if (!closing) {
                        proceed.complete(Unit)
                        assertSame(error, withTimeout(5_000) { reported.await() })
                        global.ensureActive()
                        assertTrue(task.isActive)
                    }
                    task.cancel()
                    assertFailsWith<CancellationException> { task.await() }
                    assertFailsWith<CancellationException> { global.ensureActive() }
                    if (closing) assertFalse(reported.isCompleted, "Close must not become a late transport failure.")
                } finally {
                    proceed.complete(Unit)
                    task.cancelAndJoin()
                }
            } }
        }
    }
    test("real Hook adapter keeps stale and same-name queued writes unchanged after release") {
        frontend {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val store = global.frontend
            val queue = io.github.stream29.kodex.app.settings.SettingsUpdateQueue(
                this, defaultReportError = global::reportOperationFailure,
            )
            val entered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            var accepting = true
            val dependencies = RpcHookSettingsDependencies(
                global, global.frontend.settings.projectState { it.hooks },
            ) { action ->
                check(accepting)
                queue.write(action)
            }
            val original = NotificationHook(
                "same", setOf(NotificationHookType.StopUnhandledError), "echo original", "env-1",
            )
            val replacement = original.copy(command = "echo replacement")
            val added = original.copy(name = "admitted", command = "echo admitted")
            try {
                store.update { it.copy(hooks = listOf(original)) }
                queue.enqueue({ throw it }) { entered.complete(Unit); proceed.await() }
                entered.await()
                val stale = requireNotNull(dependencies.captureEditor(original.name))
                val conflictingAdd = requireNotNull(dependencies.captureEditor(null))
                val admittedAdd = requireNotNull(dependencies.captureEditor(null))
                val staleWrite = async(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<IllegalStateException> { stale.save(original.copy(command = "echo stale")) }
                }
                val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<IllegalStateException> { conflictingAdd.save(original.copy(command = "echo conflict")) }
                }
                val add = async(start = CoroutineStart.UNDISPATCHED) { admittedAdd.save(added) }
                val remove = async(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<IllegalStateException> { dependencies.delete(original) }
                }
                stale.release()
                conflictingAdd.release()
                admittedAdd.release()
                assertFailsWith<IllegalStateException> { admittedAdd.save(added.copy(command = "echo too late")) }
                // Mutate the backend-managed frontend projection before queued closures execute.
                store.update { it.copy(hooks = listOf(replacement)) }
                accepting = false
                queue.close { drained.complete(Unit) }
                store.settings.first { it.hooks == listOf(replacement) }
                proceed.complete(Unit)
                drained.await()
                assertContains(staleWrite.await().message.orEmpty(), "changed")
                assertContains(duplicate.await().message.orEmpty(), "already exists")
                add.await()
                assertContains(remove.await().message.orEmpty(), "changed")
                store.settings.first { it.hooks == listOf(replacement, added) }
                assertEquals(listOf(replacement, added), services.global.getFrontendSettings().hooks)
                assertEquals(null, global.operationFailure.value)
            } finally {
                proceed.complete(Unit)
                queue.close { drained.complete(Unit) }
                drained.await()
                global.close()
                global.join()
            }
        }
    }
    test("field retries merge unrelated changes and do not publish a successful reply") {
        runTest {
            val source = MutableStateFlow("old" to 1)
            var calls = 0
            var written: Pair<String, Int>? = null
            val state = source.asSuspendMutableStateFlow { _, update ->
                calls++
                if (calls == 1) { source.value = "old" to 2; false }
                else { written = update; true }
            }
            assertTrue(state.editField("old", { it.first }, { "new" to it.second }))
            assertEquals(50, currentTime)
            assertEquals("new" to 2, written)
            assertEquals("old" to 2, state.value)
        }
    }
    test("target conflicts stop retries without resetting the baseline") {
        runTest {
            val source = MutableStateFlow("old")
            var calls = 0
            val state = source.asSuspendMutableStateFlow { _, _ -> calls++; source.value = "other"; false }
            assertFalse(state.editField("old", { it }, { "new" }))
            assertEquals(1, calls)
            assertEquals("other", state.value)
        }
    }
    test("no subscription progress still retries at 50ms and cancellation ends the loop") {
        runTest {
            var calls = 0
            val state = MutableStateFlow(1).asSuspendMutableStateFlow { _, _ -> calls++; false }
            val work = launch { state.editField(1, { it }, { 2 }) }
            runCurrent()
            advanceTimeBy(149)
            assertEquals(3, calls)
            work.cancelAndJoin()
            advanceTimeBy(1000)
            assertEquals(3, calls)
        }
    }
    test("unknown write failure is not compared or retried") {
        runTest {
            var calls = 0
            val state = MutableStateFlow(1).asSuspendMutableStateFlow { _, _ -> calls++; error("lost reply") }
            assertFailsWith<IllegalStateException> { state.editField(1, { it }, { 2 }) }
            assertEquals(1, calls)
        }
    }
    test("backend and frontend preferences share persistence but widths stay local") {
        val persistence = InMemorySettingsPersistence()
        frontend(settingsPersistence = persistence) {
            val global = RpcGlobalSettings.open(services.global, this, 120)
            val store = global.frontend
            try {
                assertEquals(30 to 30, global.sidebarWidths.value)
                global.resizeSidebars(17, 29)
                val environment = global.environments.first { it.isNotEmpty() }.first().environmentId.value
                val hooks = listOf(NotificationHook("notify", setOf(NotificationHookType.StopUnhandledError), "echo local", environment))
                store.update { it.copy(hooks = hooks) }
                val first = assertNotNull(persistence.current)
                assertEquals(hooks, first.frontend.hooks)
                val initial = global.settings.value.sessionTitle
                assertTrue(
                    global.settings.editField(
                        initial,
                        { it.sessionTitle },
                        { it.copy(sessionTitle = initial.copy(model = OpenAiModelId("persisted-title"))) },
                        global::ensureActive,
                    ),
                )
                global.settings.first { it.sessionTitle.model == OpenAiModelId("persisted-title") }
                store.settings.first { it.hooks == hooks }
                val saved = assertNotNull(persistence.current)
                assertTrue(saved.revision > first.revision)
                assertEquals(first.frontend, saved.frontend)
                assertEquals(global.settings.value, saved.backend)
                assertEquals(store.settings.value, services.global.getFrontendSettings())
                assertEquals(17 to 29, global.sidebarWidths.value)
                assertTrue(global.models.value.isNotEmpty())
            } finally { global.close(); global.join() }
            assertFailsWith<CancellationException> {
                global.settings.editField(global.settings.value.toolRouting, { it.toolRouting }, { it }, global::ensureActive)
            }
        }
    }
    test("failed initial snapshot is not replaced with frontend defaults") {
        val persistence = InMemorySettingsPersistence()
        frontend(settingsPersistence = persistence) {
            val before = persistence.current
            val rpc = object : GlobalRpc by services.global {
                override fun getSettingsFlow(): Flow<BackendSettings> = flow { error("unavailable") }
            }
            assertFailsWith<IllegalStateException> { RpcGlobalSettings.open(rpc, this, 120) }
            assertEquals(before, persistence.current)
        }
    }
    test("Session editor uses real CAS and becomes unavailable after its binding closes") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val source = RpcSessionSettingsSource(view, this)
            try {
                val expected = assertIs<SessionSettingsDataState.Available>(source.state.value).snapshot
                assertTrue(source.tryRenameSession(expected.revision, "renamed"))
                source.state.first { it is SessionSettingsDataState.Available && it.snapshot.sessionName == "renamed" }
                assertFalse(source.tryRenameSession(expected.revision, "stale"))
                views.release(view)
                source.state.first { it == SessionSettingsDataState.Unavailable }
                assertFalse(source.tryRenameSession(expected.revision, "closed"))
            } finally { source.close() }
        }
    }
    test("closing the settings popup cancels a paced pending CAS edit") {
        val calls = MutableStateFlow(0)
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings") {
                        calls.value += 1
                        return false as T
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val source = RpcSessionSettingsSource(view, this)
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), this)
            val initial = assertIs<SessionSettingsDataState.Available>(vm.state.value).snapshot
            vm.updateAutoCompactionTokenLimit(initial.revision, 100_000L)
            calls.first { it > 0 }
            vm.close()
            val stopped = calls.value
            delay(150)
            assertEquals(stopped, calls.value)
            assertEquals(SessionSettingsDataState.Unavailable, source.state.value)
        }
    }
    test("defaults editor observes CAS changes and rejects delayed local revisions") {
        frontend(fixtureModels = selectionModels("another-model")) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val vm = RpcNewSessionSettings(global, this)
            try {
                global.catalogWith("another-model")
                val initial = vm.state.value
                vm.updateModel(initial.revision, OpenAiModelId("another-model"))
                vm.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("another-model") }
                vm.updateModel(initial.revision, OpenAiModelId("stale"))
                assertEquals(OpenAiModelId("another-model"), (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model)
                vm.close()
                vm.updateModel(vm.state.value.revision, OpenAiModelId("closed"))
                assertEquals(OpenAiModelId("another-model"), (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model)
            } finally { vm.close(); global.close(); global.join() }
        }
    }
    test("global page uses backend-managed frontend preferences and preserves unrelated concurrent fields") {
        frontend(fixtureModels = selectionModels("title-model")) {
            val global = RpcGlobalSettings.open(services.global, this, 120)
            val page = RpcGlobalEditor(global, services.global, this)
            try {
                val providerId = global.catalogWith("title-model")
                page.sessionTitleSettings.setProviderId(providerId)
                page.applicationPreferences.setNewLineKey(NewLineKey.Enter)
                page.applicationPreferences.setLeftWidth(19)
                page.sessionTitleSettings.state.first {
                    it.effectiveModel == OpenAiModelId("title-model")
                }
                page.applicationPreferences.state.first { it.newLineKey == NewLineKey.Enter && it.leftWidth == 19 }
                val envId = global.environments.first { it.isNotEmpty() }.first().environmentId.value
                val hook = NotificationHook("local", setOf(NotificationHookType.StopUnhandledError), "echo error", envId)
                queueHook(page, hook, frontend = true)
                global.frontend.settings.first { it.hooks == listOf(hook) }
                val loaded = services.global.getFrontendSettings()
                assertEquals(NewLineKey.Enter, loaded.newLineKey)
                assertEquals(listOf(hook), loaded.hooks)
                val expectedTitle = SessionTitleSettings(providerId, OpenAiModelId("title-model"), ReasoningEffort.High)
                assertEquals(expectedTitle, services.global.getSettings().sessionTitle)
                page.close()
                page.sessionTitleSettings.setModel(OpenAiModelId("ignored-after-close"))
                assertEquals(expectedTitle, services.global.getSettings().sessionTitle)
            } finally { page.close(); global.close(); global.join() }
        }
    }
    test("an accepted global settings write survives popup close") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var calls = 0
        frontend(fixtureModels = selectionModels("title-model"), decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings") {
                        calls++
                        entered.complete(Unit)
                        proceed.await()
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcGlobalEditor(global, services.global, this)
            try {
                val providerId = global.catalogWith("title-model")
                page.sessionTitleSettings.setProviderId(providerId)
                entered.await()
                page.close()
                proceed.complete(Unit)
                global.settings.first { it.sessionTitle.model == OpenAiModelId("title-model") }
                assertEquals(1, calls)
                assertEquals(SessionTitleSettings(providerId, OpenAiModelId("title-model"), ReasoningEffort.High), services.global.getSettings().sessionTitle)
            } finally { proceed.complete(Unit); page.close(); global.close(); global.join() }
        }
    }
    test("component width writes preserve nonnegative runtime values without persisting preferences") {
        val persistence = InMemorySettingsPersistence()
        frontend(settingsPersistence = persistence) {
            val before = persistence.current
            val global = RpcGlobalSettings.open(services.global, this, 120)
            val page = RpcGlobalEditor(global, services.global, this)
            try {
                page.applicationPreferences.setLeftWidth(0)
                assertEquals(0 to 30, global.sidebarWidths.value)
                global.resizeSidebars(0, 2)
                page.applicationPreferences.setLeftWidth(1)
                assertEquals(1 to 2, global.sidebarWidths.value)
                page.applicationPreferences.state.first { it.leftWidth == MinimumSidebarWidthColumns }
                assertEquals(before, persistence.current)
                page.close()
                page.applicationPreferences.setLeftWidth(-1) // a closed child is a no-op.
                assertEquals(1 to 2, global.sidebarWidths.value)
            } finally { page.close(); global.close(); global.join() }
        }
    }
    test("fractional requests and whole-column controls share one local owner and edit only their side") {
        val persistence = InMemorySettingsPersistence()
        frontend(settingsPersistence = persistence) {
            val before = persistence.current
            val global = RpcGlobalSettings.open(services.global, this, 120)
            val page = RpcGlobalEditor(global, services.global, this)
            val observations = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val sidebar = createSidebarSettingsViewModel(global, observations, initialized = false)
            try {
                sidebar.initializeViewport(160)
                sidebar.initializeViewport(200)
                assertEquals(SidebarWidthRequests(40.0, 40.0), sidebar.requestedWidths.value)
                sidebar.resizeRequestedWidth(ToolWindowSide.Left, 31.625)
                sidebar.resizeRequestedWidth(ToolWindowSide.Right, 27.25)
                assertEquals(32 to 27, global.sidebarWidths.value)
                assertEquals(27, sidebar.state.first { it.leftWidth == 32 }.rightWidth)
                assertEquals(32, page.applicationPreferences.state.first { it.rightWidth == 27 }.leftWidth)
                page.applicationPreferences.setLeftWidth(33)
                assertEquals(SidebarWidthRequests(33.0, 27.25), sidebar.requestedWidths.value)
                sidebar.resizeRequestedWidth(ToolWindowSide.Left, 32.75)
                sidebar.resizeRight(28)
                assertEquals(SidebarWidthRequests(32.75, 28.0), sidebar.requestedWidths.value)
                assertEquals(33 to 28, global.sidebarWidths.value)
                assertFailsWith<IllegalArgumentException> { sidebar.resizeRequestedWidth(ToolWindowSide.Right, Double.NaN) }
                assertEquals(before, persistence.current)
            } finally { observations.cancel(); page.close(); global.close(); global.join() }
        }
    }
    test("accepted new-session defaults survive popup close") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        frontend(fixtureModels = selectionModels("after-close"), decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings") {
                        entered.complete(Unit)
                        proceed.await()
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcNewSessionSettings(global, this)
            try {
                global.catalogWith("after-close")
                page.updateModel(page.state.value.revision, OpenAiModelId("after-close"))
                entered.await()
                page.close()
                proceed.complete(Unit)
                global.settings.first { (it.newSession.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("after-close") }
                assertEquals(OpenAiModelId("after-close"), (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model)
            } finally { proceed.complete(Unit); page.close(); global.close(); global.join() }
        }
    }
    test("RPC MCP runtime omits the command, while the Operator editor reads and updates it through settings") {
        frontend {
            val initial = McpManagedServerState(
                serverName = "remote",
                transport = McpTransportKind.Stdio,
                enabled = true,
                authentication = McpAuthenticationState.NotConfigured,
                connection = McpClientState.Initializing,
                toolCount = 0,
                description = "Remote workbench",
                stdioEnvironmentId = "test-workstation",
            )
            val states = MutableStateFlow(listOf(initial))
            val command = """ cd 'work bench' && TOKEN='fixture-editor-secret' example --stdio """
            val configuration = McpServerConfiguration.Stdio(command, "test-workstation", description = initial.description)
            val settings = MutableStateFlow(services.global.getSettings().copy(mcpServers = mapOf("remote" to configuration)))
            val rpc = object : GlobalRpc by services.global {
                override suspend fun getMcpServers() = states.value
                override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = states
                override suspend fun getSettings() = settings.value
                override fun getSettingsFlow(): Flow<BackendSettings> = settings
                override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings) =
                    settings.compareAndSet(expect, update)
            }
            val global = RpcGlobalSettings.open(rpc, this, 80)
            val mcp = RpcMcpSettings(global, rpc, this)
            val page = RpcGlobalEditor(global, rpc, this)
            try {
                val server = mcp.servers.value.single()
                assertEquals("Remote workbench", server.description)
                assertEquals("test-workstation", server.stdioEnvironmentId)
                assertEquals(McpServerSettingsStatus.Initializing, server.status)
                assertFalse("fixture-editor-secret" in server.toString())

                val child = page.mcpSettings
                child.details("remote")
                child.edit(assertIs<McpSettingsDialog.Details>(child.state.value.dialog).token)
                val editor = assertIs<McpSettingsDialog.Editing>(child.state.value.dialog)
                assertEquals(command, editor.draft.command)
                assertFalse("fixture-editor-secret" in editor.toString())
                val edited = "TOKEN='new test value' example 'two words'"
                child.updateDraft(editor.token) { it.copy(command = edited) }
                child.save(editor.token, listOf(EnvironmentDescriptor(
                    EnvironmentId("test-workstation"), "Test workstation", OsPlatform.Linux, "test", EnvironmentCapabilities(),
                    EnvironmentStatus.Offline,
                )))
                withTimeout(5_000) {
                    settings.first { it.mcpServers["remote"] == configuration.copy(command = edited) }
                }

                val offline = McpClientFailureReason.EnvironmentOffline
                states.value = listOf(initial.copy(connection = McpClientState.Failed(offline)))
                withTimeout(5_000) {
                    mcp.servers.first { it.single().status == McpServerSettingsStatus.Failed(offline) }
                }
            } finally { page.close(); mcp.close(); global.close(); global.join() }
        }
    }
    test("accepted MCP settings edit keeps its source alive until the write drains") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings") {
                        entered.complete(Unit)
                        proceed.await()
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcGlobalEditor(global, services.global, this)
            try {
                page.mcpSettings.add()
                val editing = assertIs<io.github.stream29.kodex.app.mcpsettings.McpSettingsDialog.Editing>(
                    page.mcpSettings.state.value.dialog,
                )
                page.mcpSettings.updateDraft(editing.token) { it.copy(
                    name = "after-close", enabled = false, httpUrl = "https://example.invalid/mcp",
                ) }
                page.mcpSettings.save(editing.token)
                entered.await()
                page.close()
                proceed.complete(Unit)
                global.settings.first { "after-close" in it.mcpServers }
                assertNotNull(services.global.getSettings().mcpServers["after-close"])
            } finally { proceed.complete(Unit); page.close(); global.close(); global.join() }
        }
    }
    test("MCP and Hook children preserve shared admission order after popup close") {
        frontend {
            val entered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val rpc = object : GlobalRpc by services.global {
                override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                    entered.complete(Unit)
                    proceed.await()
                    return services.global.compareAndSetSettings(expect, update)
                }
            }
            val global = RpcGlobalSettings.open(rpc, this, 80)
            val page = RpcGlobalEditor(global, rpc, this)
            val envId = global.environments.first { it.isNotEmpty() }.first().environmentId.value
            val hook = NotificationHook("queued-after-mcp", setOf(NotificationHookType.StopAssistantMessage), "echo ordered", envId)
            try {
                val child = page.mcpSettings
                child.add()
                val editor = assertIs<io.github.stream29.kodex.app.mcpsettings.McpSettingsDialog.Editing>(
                    child.state.value.dialog,
                )
                child.updateDraft(editor.token) { it.copy(
                    name = "ordered", enabled = false, httpUrl = "https://example.invalid/ordered",
                ) }
                child.save(editor.token)
                entered.await()
                queueHook(page, hook)
                page.close()
                // A per-component queue would write Hook while the earlier MCP CAS is blocked.
                assertTrue(global.settings.value.hooks.isEmpty())
                proceed.complete(Unit)
                global.settings.first { it.hooks == listOf(hook) }
                global.settings.first { "ordered" in it.mcpServers }
                assertEquals(null, global.operationFailure.value)
            } finally { proceed.complete(Unit); page.close(); global.close(); global.join() }
        }
    }
    test("accepted frontend Hook edit drains after popup close") {
        frontend {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcGlobalEditor(global, services.global, this)
            val envId = global.environments.first { it.isNotEmpty() }.first().environmentId.value
            val hook = NotificationHook("after-close", setOf(NotificationHookType.StopUnhandledError), "echo kept", envId)
            try {
                queueHook(page, hook, frontend = true)
                page.close()
                global.frontend.settings.first { it.hooks == listOf(hook) }
                assertEquals(listOf(hook), services.global.getFrontendSettings().hooks)
            } finally { page.close(); global.close(); global.join() }
        }
    }
    test("a global write failure after popup close does not appear on the reopened page") {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var reject = true
        frontend(fixtureModels = selectionModels("title-model"), decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings" && reject) {
                        reject = false
                        entered.complete(Unit)
                        proceed.await()
                        error("private-value-must-not-be-rendered")
                    }
                    return delegate.call(call)
                }
            }
        }) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcGlobalEditor(global, services.global, this)
            try {
                val initialModel = global.settings.value.sessionTitle.model
                val providerId = global.catalogWith("title-model")
                page.sessionTitleSettings.setProviderId(providerId)
                entered.await()
                page.close()
                proceed.complete(Unit)
                assertEquals(initialModel, services.global.getSettings().sessionTitle.model)
                val reopened = RpcGlobalEditor(global, services.global, this)
                try {
                    assertNull(reopened.operationFailure.value)
                    reopened.sessionTitleSettings.setProviderId(providerId)
                    global.settings.first { it.sessionTitle.model == OpenAiModelId("title-model") }
                    global.operationFailure.first { it == null }
                    reopened.dismissOperationFailure()
                    assertEquals(null, global.operationFailure.value)
                } finally { reopened.close() }
            } finally { proceed.complete(Unit); page.close(); global.close(); global.join() }
        }
    }
    test("new-session defaults write failures use the shared visible failure state") {
        frontend(fixtureModels = selectionModels("failed-default"), decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "compareAndSetSettings") error("defaults write rejected")
                    return delegate.call(call)
                }
            }
        }) {
            val global = RpcGlobalSettings.open(services.global, this, 80)
            val page = RpcNewSessionSettings(global, this)
            try {
                global.catalogWith("failed-default")
                val originalModel = (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model
                page.updateModel(page.state.value.revision, OpenAiModelId("failed-default"))
                global.operationFailure.first { it != null }
                assertEquals(originalModel, (services.global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).model)
                global.dismissOperationFailure()
                assertEquals(null, global.operationFailure.value)
            } finally { page.close(); global.close(); global.join() }
        }
    }
    test("settings snapshot revisions ignore backend-only fields while CAS preserves them") {
        frontend {
            val view = views.open(services.global.spawnFixtureSession(home.toString()))
            val source = RpcSessionSettingsSource(view, this)
            try {
                val before = assertIs<SessionSettingsDataState.Available>(source.state.value).snapshot
                val old = view.current().settings.value
                assertTrue(view.current().settings.compareAndSet(old, old.copy(instructions = "external")))
                view.current().settings.first { it.instructions == "external" }
                assertTrue(source.tryRenameSession(before.revision, "edited"))
                view.name.first { it == "edited" }
                assertEquals("external", view.current().settings.value.instructions)
            } finally { source.close() }
        }
    }
    test("draft configuration edits shared defaults and only the persisted Session can be renamed") {
        frontend(fixtureModels = selectionModels("shared")) {
            global.catalogWith("shared")
            val draft = RpcSessionDraft(home.toString(), views, global, this)
            try {
                draft.editResponses({ it.model }, { it.copy(model = OpenAiModelId("shared")) })
                global.settings.first { (it.newSession.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("shared") }
                assertTrue(services.global.getSessionCatalog(true).isEmpty())
                val view = assertNotNull(draft.submit(draft.composer.update("first"), views::open))
                assertEquals("Session ${view.rootAgentId}", view.name.value)
                assertEquals(OpenAiModelId("shared"), (view.current().settings.value.runner as AgentRunnerSettings.Responses).providerConfig.model)
                val source = RpcSessionSettingsSource(view, this)
                try {
                    val expected = assertIs<SessionSettingsDataState.Available>(source.state.value).snapshot
                    assertTrue(source.tryRenameSession(expected.revision, "explicit"))
                    source.state.first { it is SessionSettingsDataState.Available && it.snapshot.sessionName == "explicit" }
                    assertFalse(source.tryRenameSession(expected.revision, "stale"))
                } finally { source.close() }
            } finally { draft.close() }
        }
    }
    test("MCP edit uses values only, with sanitized observations") {
        frontend {
            val existing = McpServerConfiguration.StreamableHttp("https://example.invalid/mcp", enabled = false)
            val before = services.global.getSettings()
            services.global.compareAndSetSettings(before, before.copy(mcpServers = mapOf("remote" to existing)))
            var reconnects = 0
            val rpc = object : GlobalRpc by services.global {
                override suspend fun reconnectMcpServer(serverName: String) { reconnects++ }
            }
            val global = RpcGlobalSettings.open(rpc, this, 80)
            val mcp = RpcMcpSettings(global, rpc, this)
            try {
                assertEquals(existing, services.global.getSettings().mcpServers["remote"])
                mcp.servers.first { it.singleOrNull()?.status == McpServerSettingsStatus.Disabled }
                val captured = mcp.capture()
                assertTrue(mcp.save(captured, "remote", McpServerDraft.StreamableHttp(
                    "renamed", enabled = false, McpStreamableHttpDraft("https://example.invalid/new"),
                )))
                global.settings.first { "renamed" in it.mcpServers }
                assertEquals(0, reconnects)
                assertFalse("remote" in services.global.getSettings().mcpServers)
            } finally { mcp.close(); global.close(); global.join() }
        }
    }
    test("reset with no detailed credits cannot choose or consume") {
        frontend {
            var calls = 0
            val rpc = object : GlobalRpc by services.global {
                override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
                    calls++; return CodexRateLimitResetOutcome.Reset
                }
            }
            val reset = resetForRpc(rpc, MutableStateFlow(usage(null)), this)
            try {
                reset.show()
                assertEquals(UsageResetState.PreparationFailed, reset.state.value)
                reset.select("anything")
                assertEquals(0, calls)
            } finally { reset.close() }
        }
    }
    test("reset requires exact second confirmation and preserves the returned outcome") {
        frontend {
            val called = mutableListOf<String>()
            val rpc = object : GlobalRpc by services.global {
                override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
                    called += creditId; return CodexRateLimitResetOutcome.AlreadyRedeemed
                }
                override suspend fun refreshAccountUsage(): Unit = error("refresh failed")
            }
            val reset = resetForRpc(rpc, MutableStateFlow(usage(listOf(credit))), this)
            try {
                reset.show()
                reset.select("credit")
                val confirmation = assertIs<UsageResetState.Confirming>(reset.state.value)
                assertNull(confirmation.option.expiresAt)
                assertTrue(called.isEmpty())
                reset.confirm(confirmation.copy())
                assertTrue(called.isEmpty())
                reset.confirm(confirmation)
                val result = assertIs<UsageResetState.Completed>(reset.state.first { it is UsageResetState.Completed })
                assertEquals(CodexRateLimitResetOutcome.AlreadyRedeemed, result.outcome)
                reset.confirm(confirmation)
                assertEquals(listOf("credit"), called)
            } finally { reset.close() }
        }
    }
    test("unknown reset outcome refreshes once without repeating consumption") {
        frontend {
            var calls = 0
            val refreshed = CompletableDeferred<Unit>()
            val rpc = object : GlobalRpc by services.global {
                override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
                    calls++; error("reply lost")
                }
                override suspend fun refreshAccountUsage() { refreshed.complete(Unit) }
            }
            val reset = resetForRpc(rpc, MutableStateFlow(usage(listOf(credit))), this)
            try {
                reset.show(); reset.select("credit")
                reset.confirm(assertIs(reset.state.value))
                refreshed.await()
                assertIs<UsageResetState.ConsumeFailed>(reset.state.value)
                assertEquals(1, calls)
            } finally { reset.close() }
        }
    }
}

private val credit = CodexRateLimitResetCredit("credit", null, null)
private fun resetForRpc(
    rpc: GlobalRpc,
    usage: kotlinx.coroutines.flow.StateFlow<SettingsAccountUsageState>,
    scope: CoroutineScope,
): io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel =
    io.github.stream29.kodex.app.usagereset.createUsageResetViewModel(
        object : io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies {
            override val usage = usage
            override suspend fun consume(creditId: String): CodexRateLimitResetOutcome = rpc.consumeUsageReset(creditId)
            override suspend fun refreshUsage() { rpc.refreshAccountUsage() }
        }, scope,
    )

private fun usage(credits: List<CodexRateLimitResetCredit>?): SettingsAccountUsageState =
    SettingsAccountUsageState.Available(CodexAccountUsageSnapshot(
        rateLimits = emptyList(), resetCredits = CodexRateLimitResetCredits(1, credits),
        fetchedAt = Instant.parse("2026-09-27T00:00:00Z"),
    ))
