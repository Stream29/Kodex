package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupTarget
import kotlinx.coroutines.flow.first
import kotlin.test.*

val sessionTreeCliSessionDeletionTest by testSuite {
    test("deleting through the catalog removes data tab and target popup exactly once") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            vm.openDeleteSessionPopup(session.rootAgentId)
            vm.withMountedCatalog { catalog ->
                val cwd = session.settings.value.cwd
                val key = SessionGroupKey(environmentId = session.environmentId.value, cwd = cwd)
                val row = catalog.state.first { it.pages[key]?.entries?.size == 1 }.pages.getValue(key).entries.single()
                val delete = assertNotNull(catalog.requestDelete(SessionGroupTarget(key, row)))
                assertTrue(delete.viewModel.delete())
                assertNull(catalog.deleteTarget.value)
                catalog.state.first { it.groups?.isEmpty() == true }
            }
            assertEquals(ApplicationPopupState.Closed, vm.popup.value)
            assertTrue(vm.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertFalse(vm.openDeleteSessionPopup(session.rootAgentId).viewModel.delete())
        }
    }
    test("delete preserves the selected surviving instance then chooses successor and last item") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val preceding = vm.submitTestSession()
            val selected = vm.submitTestSession()
            val successor = vm.submitTestSession()
            val last = vm.submitTestSession()
            vm.selectTab(selected)
            assertTrue(vm.openDeleteSessionPopup(preceding.rootAgentId).viewModel.delete())
            assertSame(selected, vm.navigation.value.selectedSession)
            assertEquals(ApplicationTabSelection.SelectedTab(0), vm.navigation.value.selection)
            assertTrue(vm.openDeleteSessionPopup(selected.rootAgentId).viewModel.delete())
            assertSame(successor, vm.navigation.value.selectedSession)
            vm.selectTab(last)
            assertTrue(vm.openDeleteSessionPopup(last.rootAgentId).viewModel.delete())
            assertSame(successor, vm.navigation.value.selectedSession)
        }
    }
    test("background delete and archive preserve New Session selection and unsent text") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val deleted = vm.submitTestSession()
            val archived = vm.submitTestSession()
            vm.selectNewSession()
            vm.newSession.composer.update("keep on plus")
            val input = vm.newSession.composer.state.value
            assertTrue(vm.openDeleteSessionPopup(deleted.rootAgentId).viewModel.delete())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertTrue(vm.closeAndArchiveSession(archived))
            assertTrue(vm.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertEquals(input, vm.newSession.composer.state.value)
        }
    }
}
