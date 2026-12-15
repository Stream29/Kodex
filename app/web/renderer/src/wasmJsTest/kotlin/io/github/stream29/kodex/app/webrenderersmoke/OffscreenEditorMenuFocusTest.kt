@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.history.HistoryPlanModel
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import kotlin.test.*

val offscreenEditorMenuFocusTest by testSuite {
    test("a compact control does not reclaim focus when enabled again") { offscreenTest {
        var enabled by mutableStateOf(true)
        val next = FocusRequester()
        val scene = OffscreenScene.create {
            CompactTextButton({}, rememberInitialFocusModifier(true, enabled), enabled) { Text("First") }
            CompactTextButton({}, Modifier.focusRequester(next)) { Text("Next") }
        }
        try {
            scene.settle { scene.overlayTextFocused("First") }
            assertTrue(next.requestFocus())
            enabled = false
            scene.settle { scene.overlayTextFocused("Next") }
            enabled = true
            scene.settle(waitForIdle = false) { scene.overlayTextFocused("Next") }
        } finally { scene.close() }
    } }

    test("an empty catalog menu offers a focused keyboard dismissal") { offscreenTest {
        var open by mutableStateOf(true)
        val scene = OffscreenScene.create {
            if (open) CatalogMenuPopup(Unit, Rect(24f, 24f, 120f, 60f), null, { open = false }, emptyList()) {
                Text("Unavailable")
            }
        }
        try {
            scene.settle { scene.hasText("Unavailable") && scene.overlayTextFocused("Close") }
            scene.key(Key.Spacebar)
            scene.settle { !open && !scene.hasText("Close") }
        } finally { scene.close() }
    } }

    test("a disabled cascade draws its focus ring on the panel and accepts Escape") { offscreenTest {
        var open by mutableStateOf(true)
        var primary = Color.Unspecified
        val rows = listOf(RuntimeMenuEntry.Command(
            "disabled", "Unavailable", selected = false, enabled = false, onSelect = { fail("disabled") },
        ))
        val scene = OffscreenScene.create {
            primary = MaterialTheme.colorScheme.primary
            RuntimeCascadeMenu(Unit, "Options", rows, true, open, { open = false }, {})
        }
        fun panel() = scene.nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Options menu") == true
        }
        try {
            scene.settle { panel()?.config?.getOrNull(SemanticsProperties.Focused) == true }
            val bounds = assertNotNull(panel()).boundsInWindow
            assertTrue(bounds.width in 120f..220f)
            val top = bounds.top.toInt()
            assertTrue(primary in scene.pixels(bounds.center.x.toInt(), top..top + 1))
            scene.key(Key.Escape)
            scene.settle { !open && panel() == null }
        } finally { scene.close() }
    } }

    test("Plan explanation transfers keyboard focus and its outline in both directions") { offscreenTest {
        val note = "A long selectable explanation with several lines of detail. ".repeat(4)
        val plan = HistoryPlanModel(note, emptyList(), pending = false, emptyLabel = null)
        var primary = Color.Unspecified
        val scene = OffscreenScene.create(width = 360) {
            primary = MaterialTheme.colorScheme.primary
            rememberComposeHistoryContentRenderer().Plan(plan)
        }
        try {
            scene.settle { scene.hasText(note) }
            scene.requestFocus(scene.text(note))
            for ((step, operation) in listOf("Expand", "Collapse", "Expand").withIndex()) {
                scene.settle {
                    scene.hasText(note) && scene.text(note).config.getOrNull(SemanticsProperties.Focused) == true &&
                        scene.text(note).config.getOrNull(SemanticsActions.OnClick)?.label == "$operation plan explanation"
                }
                val bounds = scene.text(note).boundsInWindow
                val top = bounds.top.toInt()
                assertTrue(primary in scene.pixels(bounds.center.x.toInt(), top..top + 1))
                if (operation == "Collapse") assertTrue(bounds.height > scene.text("Update Plan").boundsInWindow.height)
                if (step < 2) scene.key(Key.Spacebar)
            }
        } finally { scene.close() }
    } }
}
