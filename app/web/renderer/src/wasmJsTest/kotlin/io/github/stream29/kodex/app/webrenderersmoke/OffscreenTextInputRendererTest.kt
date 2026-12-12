package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.settings.SubmitKey
import kotlin.test.*

val offscreenTextInputRendererTest by testSuite {
    test("a scoped UiRenderer receives single-line UiTextInput callbacks and folds pasted newlines") { offscreenTest {
        var value by mutableStateOf("owner")
        var edit: ((String, Int) -> Long?)? = null
        var submit: ((String, Int) -> Unit)? = null
        var submissions = 0
        val labels = mutableListOf<String>()
        val renderer = object : UiRenderer by RasterUiRenderer {
            @Composable
            override fun UiEditor(
                text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
                onSubmit: (text: String, cursorOffset: Int) -> Unit, label: String, enabled: Boolean,
                readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int,
                submitKey: SubmitKey, revision: Long?,
            ) {
                assertTrue(enabled)
                assertFalse(autoFocus)
                assertFalse(multiline)
                assertEquals(1, maximumLines)
                labels += label
                edit = onChange
                submit = onSubmit
                UiText("Scoped value: $text")
            }
        }
        val scene = OffscreenScene.create {
            WithUiRenderer(renderer) {
                UiTextInput(value, { value = it }, "scoped", onSubmit = { submissions++ })
            }
            UiTextInput("outside", {}, "raster sibling")
        }
        try {
            scene.settle { scene.hasText("Scoped value: owner") && scene.hasDescription("raster sibling") }
            assertTrue(labels.isNotEmpty() && labels.all { it == "scoped" })
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
            assertNotNull(edit)("latest\n中文", 9)
            assertEquals("latest 中文", value)
            assertFalse('\n' in value)
            assertNotNull(submit)(value, value.length)
            assertEquals(1, submissions)
            scene.settle { scene.hasText("Scoped value: latest 中文") }
            scene.frame()
        } finally { scene.close() }
    } }

    test("ComposeSettingsRenderer TextField forwards enabled and onSubmit") { offscreenTest {
        var value by mutableStateOf("draft")
        var enabled by mutableStateOf(false)
        var submits = 0
        var capturedEnabled: Boolean? = null
        var capturedSubmit: ((String, Int) -> Unit)? = null
        val spy = object : UiRenderer by RasterUiRenderer {
            @Composable
            override fun UiEditor(
                text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
                onSubmit: (text: String, cursorOffset: Int) -> Unit, label: String, enabled: Boolean,
                readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int,
                submitKey: SubmitKey, revision: Long?,
            ) {
                capturedEnabled = enabled
                capturedSubmit = onSubmit
                RasterUiRenderer.UiEditor(
                    text, cursorOffset, onChange, onSubmit, label, enabled,
                    readOnly, autoFocus, multiline, maximumLines, submitKey, revision,
                )
            }
        }
        val scene = OffscreenScene.create {
            WithUiRenderer(spy) {
                rememberComposeSettingsRenderer().TextField(
                    token = "name",
                    label = "Name",
                    value = value,
                    autoFocus = false,
                    enabled = enabled,
                    onSubmit = { submits++ },
                    onChange = { value = it },
                )
            }
        }
        try {
            scene.settle { scene.hasDescription("Name") && capturedEnabled == false }
            val disabledNode = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Name") == true
            }
            assertNotNull(disabledNode.config.getOrNull(SemanticsProperties.Disabled))
            enabled = true
            scene.settle { capturedEnabled == true }
            assertNotNull(capturedSubmit)("draft", 5)
            assertEquals(1, submits)
        } finally { scene.close() }
    } }
}
