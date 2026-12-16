package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentturn.contract.TurnState

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.test.withRpcFrontend
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.io.files.Path
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlin.test.*

/** Exercises the actual production Application.kt factories over the isolated RPC host. */
val applicationNewSessionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("production startup and selecting plus keep a backend-free stable singleton") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val singleton = vm.newSession
            assertTrue(vm.navigation.value.tabs.isEmpty())
            assertNull(vm.navigation.value.selectedSession)
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertNotNull(vm.tasksCatalog)
            assertIs<AgentProviderSelection.Responses>(singleton.settings.value.providerConfig)
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            repeat(3) { vm.openNewSession() }
            assertNull(vm.submitNewSession(singleton.composer.state.value.revision))
            vm.withMountedCatalog { catalog -> assertTrue(catalog.state.value.groups.orEmpty().isEmpty()) }
            assertSame(singleton, vm.newSession)
            assertEquals(ComposerLifecycle.Open, singleton.composer.state.value.lifecycle)
        }
    }
    test("switching away and back retains text cwd and children then success resets the same singleton") {
        applicationFixture { app, home ->
            val vm = app.viewModel
            val tab = vm.submitTestSession()
            val singleton = vm.newSession
            val composer = singleton.composer
            val configuration = singleton.runtimeConfiguration
            val cwdPath = Path(home, "draft-cwd")
            Fs.createDirectories(cwdPath)
            val cwd = Fs.resolve(cwdPath).toString()
            singleton.updateWorkingDirectory(cwd)
            singleton.settings.first { it.cwd?.path == cwd }
            composer.update(" \n unsent draft \n ", 4)
            val input = composer.state.value
            vm.selectTab(tab)
            vm.openNewSession()
            assertSame(singleton, vm.newSession)
            assertSame(composer, singleton.composer)
            assertSame(configuration, singleton.runtimeConfiguration)
            assertEquals(input, composer.state.value)
            assertEquals(cwd, singleton.settings.value.cwd?.path)
            val created = assertNotNull(vm.submitNewSession(input.revision)).builtInSession()
            assertSame(created, vm.navigation.value.selectedTab)
            assertEquals(listOf(tab, created), vm.navigation.value.builtInTabs)
            assertEquals(cwd, created.agent.filterNotNull().first().settings.value.cwd.path)
            assertEquals("", composer.state.value.text)
            singleton.settings.first { it.cwd?.path == Fs.resolve(home).toString() }
            assertEquals(ComposerLifecycle.Open, composer.state.value.lifecycle)
            assertFalse(configuration.state.value.closed)
        }
    }
    test("selecting a directory prefills only the existing draft without opening or changing any tab") {
        applicationFixture { app, home ->
            val vm = app.viewModel
            val root = vm.submitTestSession()
            val draft = vm.newSession
            draft.composer.update("still being drafted")
            val input = draft.composer.state.value
            val targetPath = Path(home, "another-directory")
            Fs.createDirectories(targetPath)
            val target = Fs.resolve(targetPath).toString()
            val originalCwd = root.settings.value.cwd
            vm.openNewSession(cwd = target)
            draft.settings.first { it.cwd?.path == target }
            assertSame(draft, vm.newSession)
            assertEquals(input, draft.composer.state.value)
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertEquals(listOf(root), vm.navigation.value.builtInTabs)
            assertEquals(originalCwd, root.settings.value.cwd)
            val created = assertNotNull(vm.submitNewSession(input.revision)).builtInSession()
            assertEquals(target, created.agent.filterNotNull().first().settings.value.cwd.path)
            // The same draft resets to the launch directory, not the selected group's directory.
            draft.settings.first { it.cwd?.path == Fs.resolve(home).toString() }
        }
    }
    test("selecting a sidebar group prefills both environment and cwd, then resets to the last daemon's home") {
        withRpcFrontend(additionalDaemons = listOf("remote-linux", "remote-mac")) {
            val pickedEnvs = mutableListOf<Pair<String, String>>()
            val noopBrowser = object : io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser {
                override suspend fun validate(directory: String) = DirectoryValidationResult.Directory(directory)
                override suspend fun load(directory: String) = DirectoryListResult.Failure(
                    DirectoryQueryFailure.HomeDirectoryUnavailable,
                )
            }
            val vm = createApplicationViewModel(
                sessions = sessions,
                newSessionFactory = drafts,
                settingsFactory = SettingsViewModelFactory { error("Unused") },
                loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
                createDirectoryPicker = { dir, envId ->
                    pickedEnvs += dir to envId
                    createDirectoryPickerViewModel(
                        dir,
                        object : DirectoryPickerDependencies { override val browser = noopBrowser },
                        this,
                        environmentId = envId,
                    )
                },
                newSessionArguments = NewSessionViewModelArguments(root.toString()),
                ownerScope = this,
            )
            try {
                val draft = vm.newSession
                val target = "/remote/workspace/repo"
                draft.composer.update("remote group prompt")
                val input = draft.composer.state.value

                vm.openNewSession("remote-linux", target)
                assertEquals("remote-linux", draft.environmentId.value)
                draft.settings.first { it.cwd?.path == target }
                assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)

                // Opening directory picker for the draft forwards the draft's selected remote environmentId!
                val pickerPopup = vm.openWorkingDirectoryPopup(draft)
                assertEquals(listOf(target to "remote-linux"), pickedEnvs)
                assertEquals("remote-linux", pickerPopup.viewModel.picker.environmentId)
                assertTrue(vm.dismissPopup(pickerPopup))

                val created = assertNotNull(vm.submitNewSession(input.revision)).builtInSession()
                created.agent.filterNotNull().first()
                assertEquals("remote-linux", created.environmentId.value)
                assertEquals(target, created.settings.value.cwd.path)

                assertEquals("remote-linux", draft.environmentId.value)
                draft.settings.first { it.cwd?.path == "/home/remote-linux" }

                vm.openNewSession("remote-mac")
                assertEquals("remote-mac", draft.environmentId.value)
                draft.settings.first { it.cwd?.path == "/home/remote-mac" }
            } finally {
                vm.shutdown()
            }
        }
    }
    test("no-target Settings stays unavailable through later selection close and Login returnTo") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val settings = vm.openSettingsPopup(null, SettingsPage.NewSession)
            assertNull(settings.target)
            assertEquals(SettingsPage.NewSession, settings.viewModel.selectedPage.value)
            settings.viewModel.selectPage(SettingsPage.CurrentSession)
            assertEquals(SessionSettingsDataState.Unavailable, settings.viewModel.session.state.value)
            val tab = vm.submitTestSession()
            assertSame(settings, vm.popup.value)
            assertNull(settings.target)
            assertEquals(SessionSettingsDataState.Unavailable, settings.viewModel.session.state.value)
            val login = vm.openLoginPopup(settings)
            assertSame(settings, login.returnTo)
            assertNull(login.returnTo.target)
            val loginEffects = async(start = CoroutineStart.UNDISPATCHED) { login.viewModel.effects.firstOrNull() }
            try {
                assertFalse(loginEffects.isCompleted)
                assertTrue(vm.closeTab(tab))
                assertSame(login, vm.popup.value)
                assertFalse(loginEffects.isCompleted, "Closing an unrelated tab must not close Login's effects.")
                assertTrue(vm.dismissPopup(login))
                assertNull(loginEffects.await(), "Dismissing Login closes its effect channel without starting OAuth.")
            } finally { loginEffects.cancelAndJoin() }
            assertSame(settings, vm.popup.value)
            assertNull(settings.target)
            settings.viewModel.selectPage(SettingsPage.NewSession)
            assertTrue(settings.viewModel.newSession.state.value.active)
            assertTrue(vm.dismissPopup(settings))
            assertFalse(settings.viewModel.newSession.state.value.active)
        }
    }
    test("production defaults and singleton edit the same four fields without mutating persisted Session") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val tab = vm.submitTestSession()
            val original = tab.settings.value
            val settings = vm.openSettingsPopup(null, SettingsPage.NewSession)
            val page = settings.viewModel.newSession
            val singleton = vm.newSession
            page.state.first { it.modelOptions.any { it.value == "from-singleton" } }
            singleton.updateModelConfiguration(OpenAiModelId("from-singleton"), ReasoningEffort.Max, ServiceTier.Fast)
            singleton.updateRequestUserInputMode(RequestUserInputMode.NoQuestion)
            val projected = page.state.first {
                (it.settings.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("from-singleton") &&
                    it.settings.requestUserInputMode == RequestUserInputMode.NoQuestion
            }
            assertEquals(ReasoningEffort.Max, (projected.settings.providerConfig as AgentProviderSelection.Responses).reasoningEffort)
            assertEquals(ServiceTier.Fast, (projected.settings.providerConfig as AgentProviderSelection.Responses).serviceTier)
            page.updateModel(projected.revision, OpenAiModelId("from-settings"))
            val model = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("from-settings") }
            page.updateReasoningEffort(model.revision, ReasoningEffort.High)
            val effort = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).reasoningEffort == ReasoningEffort.High }
            page.updateServiceTier(effort.revision, ServiceTier.Ultrafast)
            val tier = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).serviceTier == ServiceTier.Ultrafast }
            page.updateRequestUserInputMode(tier.revision, RequestUserInputMode.AskUser)
            singleton.settings.first {
                val runner = it.providerConfig as? AgentProviderSelection.Responses
                runner?.model == OpenAiModelId("from-settings") && runner.reasoningEffort == ReasoningEffort.High &&
                    runner.serviceTier == ServiceTier.Ultrafast && it.requestUserInputMode == RequestUserInputMode.AskUser
            }
            assertEquals(original, tab.settings.value)
            assertEquals(SessionSettingsDataState.Unavailable, settings.viewModel.session.state.value)
        }
    }
    test("shutdown releases singleton and no-target Login and Settings without stopping backend turn") {
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        applicationFixture(response = {
            running.complete(Unit)
            try {
                finish.await()
                emit(ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)))
            } finally { ended.complete(Unit) }
        }) { app, _ ->
            val vm = app.viewModel
            val singleton = vm.newSession
            singleton.composer.update("accepted")
            try {
                val tab = assertNotNull(vm.submitNewSession(singleton.composer.state.value.revision)).builtInSession()
                running.await()
                val settings = vm.openSettingsPopup(null, SettingsPage.NewSession)
                val login = vm.openLoginPopup(settings)
                val loginEffects = async(start = CoroutineStart.UNDISPATCHED) { login.viewModel.effects.firstOrNull() }
                try {
                    assertFalse(loginEffects.isCompleted)
                    tab.agent.filterNotNull().first().turnState.first { it != TurnState.NotActive }
                    vm.shutdown()
                    assertEquals(ComposerLifecycle.Closed, singleton.composer.state.value.lifecycle)
                    assertTrue(singleton.runtimeConfiguration.state.value.closed)
                    assertNull(loginEffects.await(), "Application shutdown closes Login's effect channel.")
                    assertFalse(settings.viewModel.newSession.state.value.active)
                    assertEquals(ApplicationPopupState.Closed, vm.popup.value)
                    assertNull(tab.agent.value)
                    assertFalse(ended.isCompleted, "Frontend shutdown must not Stop the backend model turn.")
                    assertFailsWith<IllegalStateException> { singleton.composer.update("late") }
                } finally { loginEffects.cancelAndJoin() }
            } finally { finish.complete(Unit) }
        }
    }
}
