package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlin.test.*

val sessionTreeCliViewModelTest by testSuite {
    test("submission appends and selects a persisted tab while retaining the singleton") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val first = vm.submitTestSession()
            val target = vm.newSession
            val before = vm.navigation.value
            val persisted = vm.submitTestSession("second")
            assertEquals(before.tabs.size + 1, vm.navigation.value.tabs.size)
            assertSame(first, vm.navigation.value.builtInTabs[0])
            assertSame(persisted, vm.navigation.value.builtInTabs[1])
            assertSame(persisted, vm.navigation.value.selectedSession)
            assertSame(target, vm.newSession)
        }
    }
    test("opening an archived session is read-only; explicit unarchive keeps the binding and root rejects completion") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            vm.withMountedCatalog { catalog ->
                val cwd = session.settings.value.cwd.path
                val key = SessionGroupKey(environmentId = session.environmentId.value, cwd = cwd)
                val row = catalog.state.first { it.pages[key]?.entries?.size == 1 }.pages.getValue(key).entries.single()
                catalog.setArchived(row.rootAgentId, true)
                catalog.setShowArchived(true)
                val archived = catalog.state.first {
                    it.pages[key]?.entries?.singleOrNull()?.archived == true
                }
                    .pages.getValue(key).entries.single()
                assertTrue(archived.archived)
                assertNull(archived.completionStatus)
                session.sessionLifecycle.first { it?.isArchived == true }
                assertNull(session.completionStatus.value)
                assertFalse(vm.completeAgent(session, AgentCompletionOutcome.Failure))
                assertFalse(vm.reopenAgent(session))
                val binding = assertNotNull(session.agent.value)
                vm.openNewSession()
                catalog.open(archived.rootAgentId)
                assertSame(session, vm.navigation.value.selectedSession)
                assertTrue(session.sessionLifecycle.value?.isArchived == true)
                assertTrue(vm.unarchiveSession(session))
                catalog.state.first { it.pages[key]?.entries?.singleOrNull()?.archived == false }
                session.sessionLifecycle.first { it == SessionLifecycle.Active }
                assertSame(binding, session.agent.value)
                assertSame(catalog, vm.sessionCatalog)
            }
        }
    }
    test("close and archive disposes the exact tab but retains backend state") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            assertTrue(vm.archiveSession(session, closeTab = true))
            assertEquals(PersistedSessionLifecycleState.Closed, session.lifecycle.value)
            vm.withMountedCatalog { catalog ->
                catalog.setShowArchived(true)
                val group = catalog.state.first { it.visibleGroups?.size == 1 }.visibleGroups!!.single()
                val key = SessionGroupKey(environmentId = session.environmentId.value, cwd = group.cwd)
                val row = catalog.state.first { it.pages[key]?.entries?.size == 1 }.pages.getValue(key).entries.single()
                assertTrue(row.archived)
                assertNull(row.completionStatus)
            }
            assertFalse(vm.archiveSession(session, closeTab = true))
            assertFalse(vm.unarchiveSession(session))
            assertFalse(vm.completeAgent(session, AgentCompletionOutcome.Failure))
            assertFalse(vm.reopenAgent(session))
        }
    }
    test("popup dismissal compares the exact handle") {
        applicationFixture { app, _ ->
            val first = assertNotNull(app.viewModel.openDeleteSessionPopup(AgentId(91)))
            val next = assertNotNull(app.viewModel.openDeleteSessionPopup(AgentId(92)))
            assertFalse(app.viewModel.dismissPopup(first))
            assertSame(next, app.viewModel.popup.value)
            assertTrue(app.viewModel.dismissPopup(next))
            assertEquals(ApplicationPopupState.Closed, app.viewModel.popup.value)
        }
    }
    test("catalog navigation retains its stable child and never dismisses an unrelated popup") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            vm.openNewSession()
            val popup = assertNotNull(vm.openDeleteSessionPopup(AgentId(92)))
            vm.withMountedCatalog { catalog ->
                val cwd = session.settings.value.cwd.path
                val key = SessionGroupKey(environmentId = session.environmentId.value, cwd = cwd)
                val row = catalog.state.first { it.pages[key]?.entries?.size == 1 }.pages.getValue(key).entries.single()
                catalog.open(row.rootAgentId)
                assertSame(session, vm.navigation.value.selectedSession)
                assertSame(catalog, vm.sessionCatalog)
                assertSame(popup, vm.popup.value)
            }
            assertNotNull(vm.sessionCatalog?.state?.value?.groups)
        }
    }
    test("login dismissal restores its settings parent and target closure disposes both") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val target = vm.submitTestSession()
            val settings = vm.openSettingsPopup(target, SettingsPage.Providers)
            val login = vm.openLoginPopup(settings)
            assertSame(settings, login.returnTo)
            assertTrue(vm.dismissPopup(login))
            assertSame(settings, vm.popup.value)
            val second = vm.openLoginPopup(settings)
            assertTrue(vm.closeTab(target))
            assertEquals(ApplicationPopupState.Closed, vm.popup.value)
            assertFalse(vm.dismissPopup(second))
        }
    }
    test("working directory popup retains the singleton target while a persisted tab is selected") {
        applicationFixture { app, home ->
            val vm = app.viewModel
            val second = vm.submitTestSession()
            val first = vm.newSession
            vm.openNewSession()
            val popup = vm.openWorkingDirectoryPopup(first)
            vm.selectTab(second)
            val chosenPath = Path(home, "chosen")
            Fs.createDirectories(chosenPath)
            val chosen = Fs.resolve(chosenPath).toString()
            popup.viewModel.select(chosen)
            first.settings.first { it.cwd?.path == chosen }
            assertEquals(chosen, first.settings.value.cwd?.path)
            assertEquals(Fs.resolve(home).toString(), second.settings.value.cwd.path)
            assertTrue(vm.closeTab(second))
            assertSame(popup, vm.popup.value)
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertTrue(vm.dismissPopup(popup))
        }
    }
    test("child updates do not republish navigation and command replies need no optimistic cache") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            val agent = requireNotNull(session.rootAgent.value)
            val snapshot = vm.navigation.value
            var emissions = 0
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { vm.navigation.collect { emissions++ } }
            try {
                repeat(128) { agent.composer.update("draft-$it", 0) }
                session.rename("renamed")
                session.name.first { it == "renamed" }
                assertSame(snapshot, vm.navigation.value)
                assertEquals(1, emissions)
                assertEquals(128, agent.composer.state.value.revision)
            } finally { collector.cancelAndJoin() }
        }
    }
}
