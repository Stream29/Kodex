package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import kotlinx.coroutines.flow.first
import kotlin.test.*

val sessionTreeCliSessionDeletionTest by testSuite {
    test("an active open grandchild blocks both delete entrances and confirmation for its idle root") {
        withOpenedFixtureGrandchild { vm, root, grandchild ->
            assertEquals(TurnState.NotActive, assertNotNull(root.agent.value).turnState.value)
            val admitted = assertNotNull(vm.openDeleteSessionPopup(root))
            grandchild.startTurn()
            assertFalse(vm.canDeleteOpenRoot(root.rootAgentId))
            assertNull(vm.openDeleteSessionPopup(root))
            assertNull(vm.openDeleteSessionPopup(root.rootAgentId))
            assertSame(admitted, vm.popup.value)
            assertFalse(admitted.viewModel.delete())
            assertSame(grandchild, vm.navigation.value.selectedTab)
            assertTrue(vm.closeTab(root))
            assertFalse(vm.canDeleteOpenRoot(root.rootAgentId))
            assertNull(vm.openDeleteSessionPopup(root.rootAgentId))

            grandchild.turn.value = TurnState.NotActive
            assertTrue(vm.canDeleteOpenRoot(root.rootAgentId))
            assertTrue(assertNotNull(vm.openDeleteSessionPopup(root.rootAgentId)).viewModel.delete())
            assertTrue(vm.navigation.value.builtInTabs.isEmpty())
        }
    }
    test("deleting through the catalog removes data tab and target popup exactly once") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val session = vm.submitTestSession()
            vm.openDeleteSessionPopup(session.rootAgentId)
            vm.withMountedCatalog { catalog ->
                val cwd = session.settings.value.cwd.path
                val key = SessionGroupKey(environmentId = session.environmentId.value, cwd = cwd)
                val row = catalog.state.first { it.pages[key]?.entries?.size == 1 }.pages.getValue(key).entries.single()
                catalog.requestDelete(row.rootAgentId)
                val delete = assertIs<ApplicationPopupState.DeleteSession>(vm.popup.value)
                assertTrue(delete.viewModel.delete())
                assertFalse(delete.viewModel.isActive)
                catalog.state.first { it.groups?.isEmpty() == true }
            }
            assertEquals(ApplicationPopupState.Closed, vm.popup.value)
            assertTrue(vm.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertFalse(assertNotNull(vm.openDeleteSessionPopup(session.rootAgentId)).viewModel.delete())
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
            assertTrue(assertNotNull(vm.openDeleteSessionPopup(preceding.rootAgentId)).viewModel.delete())
            assertSame(selected, vm.navigation.value.selectedSession)
            assertEquals(ApplicationTabSelection.SelectedTab(0), vm.navigation.value.selection)
            assertTrue(assertNotNull(vm.openDeleteSessionPopup(selected.rootAgentId)).viewModel.delete())
            assertSame(successor, vm.navigation.value.selectedSession)
            vm.selectTab(last)
            assertTrue(assertNotNull(vm.openDeleteSessionPopup(last.rootAgentId)).viewModel.delete())
            assertSame(successor, vm.navigation.value.selectedSession)
        }
    }
    test("background delete and archive preserve New Session selection and unsent text") {
        applicationFixture { app, _ ->
            val vm = app.viewModel
            val deleted = vm.submitTestSession()
            val archived = vm.submitTestSession()
            vm.openNewSession()
            vm.newSession.composer.update("keep on plus")
            val input = vm.newSession.composer.state.value
            assertTrue(assertNotNull(vm.openDeleteSessionPopup(deleted.rootAgentId)).viewModel.delete())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertTrue(vm.completeAndCloseAgent(archived, AgentCompletionOutcome.Success))
            assertTrue(vm.navigation.value.tabs.isEmpty())
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertEquals(input, vm.newSession.composer.state.value)
        }
    }
}
