package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlin.test.*

val workingDirectoryComponentOwnershipTest by testSuite {
    test("Agent cwd selection stays bound when New Session is selected") {
        applicationFixture { app, home ->
            val application = app.viewModel
            val session = application.submitTestSession()
            val agent = assertNotNull(session.rootAgent.value)
            val popup = application.openWorkingDirectoryPopup(agent)
            application.openNewSession()
            val other = application.newSession
            val otherCwd = other.settings.value.cwd
            val chosenPath = Path(home, "agent-chosen")
            Fs.createDirectories(chosenPath)
            val chosen = Fs.resolve(chosenPath).toString()
            popup.viewModel.select(chosen)
            agent.settings.first { it.cwd.path == chosen }
            assertEquals(otherCwd, other.settings.value.cwd)
            assertFalse(popup.viewModel.isActive)
            assertSame(popup, application.popup.value)
            assertTrue(application.dismissPopup(popup))
        }
    }
    test("popup replacement and target closure reject stale cwd commands") {
        applicationFixture { app, _ ->
            val application = app.viewModel
            val target = application.submitTestSession()
            val old = application.openWorkingDirectoryPopup(target)
            val current = application.openWorkingDirectoryPopup(target)
            assertFalse(old.viewModel.isActive)
            assertTrue(current.viewModel.isActive)
            assertFalse(application.dismissPopup(old))
            assertFailsWith<IllegalStateException> { old.viewModel.select("/late") }
            assertSame(current, application.popup.value)
            assertTrue(application.closeTab(target))
            assertFalse(current.viewModel.isActive)
            assertEquals(ApplicationPopupState.Closed, application.popup.value)
        }
    }
}
