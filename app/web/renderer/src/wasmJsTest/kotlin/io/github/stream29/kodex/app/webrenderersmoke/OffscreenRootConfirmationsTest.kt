package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessiondelete.createSessionDeleteViewModel
import io.github.stream29.kodex.app.ui.compose.rememberComposeApplicationMenuRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeApplicationPopupRenderer
import io.github.stream29.kodex.cli.app.ApplicationPopupContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenRootConfirmationsTest by testSuite {
    test("root Delete safe focus and exact child at tight viewport and enlarged font") { offscreenTest {
        val deletions = mutableListOf<AgentId>()
        val child = createSessionDeleteViewModel(
            AgentId(72), "A very long session 名称 ".repeat(15),
            SessionDeleteDependencies { deletions += it; true },
        )
        var closes = 0
        val scene = OffscreenScene.create(width = 320, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                rememberComposeApplicationPopupRenderer { false }.Delete(child, onFailure = { throw it }) { closes++ }
            }
        }
        try {
            scene.settle {
                scene.hasText("Cancel") && scene.text("Cancel").boundsInWindow.height > 0 && scene.overlayTextFocused("Cancel")
            }
            assertTrue(scene.text("Cancel").boundsInWindow.bottom <= 240)
            scene.key(Key.Enter)
            scene.settle { closes == 1 }
            assertTrue(deletions.isEmpty())
            assertTrue(child.isActive)
        } finally { scene.close() }
        assertFalse(child.isActive)
    } }

    test("Revert safe focus and reachable danger at tight viewport and enlarged font") { offscreenTest {
        var cancels = 0
        var confirms = 0
        val scene = OffscreenScene.create(width = 320, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                rememberComposeApplicationMenuRenderer().RevertConfirmation(
                    "Revert history", listOf("Full history consequences 内容 ".repeat(50)),
                    "Cancel", "Revert", { cancels++ }, { confirms++ },
                )
            }
        }
        try {
            scene.settle {
                scene.hasText("Cancel") && scene.text("Cancel").boundsInWindow.height > 0 && scene.overlayTextFocused("Cancel")
            }
            scene.key(Key.Enter)
            assertEquals(1, cancels)
            assertEquals(0, confirms)
            val revert = scene.nodes().first { n ->
                n.children.any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Revert" } == true
                } && n.config.getOrNull(SemanticsActions.RequestFocus) != null
            }
            assertTrue(revert.config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.settle { scene.text("Revert").boundsInWindow.height > 0 }
            scene.key(Key.Enter)
            assertEquals(1, confirms)
        } finally { scene.close() }
    } }

    test("root Delete preserves exact confirmation ownership across false and true results") { offscreenTest {
        val ref = AgentId(91)
        val deleted = mutableListOf<AgentId>()
        var result = false
        val child = createSessionDeleteViewModel(ref, "Original target", SessionDeleteDependencies { deleted += it; result })
        val opening = ApplicationPopupState.DeleteSession(child)
        val app = RootDeleteApplication(opening)
        val scene = OffscreenScene.create {
            ApplicationPopupContent(
                app, app.popup.collectAsState().value,
                rememberComposeApplicationPopupRenderer { false }, { throw it }, { false },
            )
        }
        try {
            scene.settle { scene.hasText("Delete") }
            scene.click("Delete")
            scene.settle { deleted == listOf(ref) }
            assertSame(opening, app.popup.value)
            assertTrue(app.dismissed.isEmpty())
            assertTrue(child.isActive)

            result = true
            scene.click("Delete")
            scene.settle { app.popup.value === ApplicationPopupState.Closed }
            assertEquals(listOf(ref, ref), deleted)
            assertSame(opening, app.dismissed.single())
            assertFalse(child.isActive)
        } finally { scene.close() }
    } }
}

private class RootDeleteApplication(initial: ApplicationPopupState) :
    ApplicationViewModel by NavigationApplication(emptyList()) {
    override val popup = MutableStateFlow(initial)
    val dismissed = mutableListOf<ApplicationPopupState.Open>()
    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean {
        dismissed += expected
        if (popup.value !== expected) return false
        popup.value = ApplicationPopupState.Closed
        return true
    }
}
