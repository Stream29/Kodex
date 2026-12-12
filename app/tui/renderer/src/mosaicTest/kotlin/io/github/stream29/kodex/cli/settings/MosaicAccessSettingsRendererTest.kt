package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TextInputValue
import kotlin.test.*

val mosaicAccessSettingsRendererTest by testSuite {
    test("the password projection preserves UTF-16 offsets and masks all characters") {
        val value = TextInputValue("x🔒\nz", 3)
        assertEquals(TextInputValue("*****", 3), maskPassword(value))
    }

    test("the TUI paints only the password mask and never offers native registration") {
        runMosaicTest {
            state.size.value = Terminal.Size(70, 16)
            val renderer = MosaicAccessSettingsRenderer(MosaicSettingsRenderer())
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    renderer.PasswordField("New password", "secret-lock🔒", autoFocus = true) {}
                }
            }
            assertContains(snapshot, "New password")
            assertContains(snapshot, "*************")
            assertFalse(snapshot.contains("secret-lock"))
            assertFalse(renderer.hasPasskeyRegistration)
        }
    }
}
