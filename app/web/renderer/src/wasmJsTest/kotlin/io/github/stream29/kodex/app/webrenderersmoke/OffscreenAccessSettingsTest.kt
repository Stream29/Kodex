@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.rememberComposeAccessSettingsRenderer
import io.github.stream29.kodex.cli.settings.AccessSettingsRenderer
import kotlin.test.*

val offscreenAccessSettingsTest by testSuite {
    test("the password input exposes password semantics and no plaintext rendered text") { offscreenTest {
        val secret = "sensitive-test-password"
        val scene = OffscreenScene.create {
            rememberComposeAccessSettingsRenderer().PasswordField("Current password", secret, autoFocus = true) {}
        }
        try {
            scene.settle { scene.hasText("Current password") }
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.Password) != null })
            assertFalse(scene.hasText(secret))
            assertTrue(scene.nodes().none { it.config.getOrNull(SemanticsProperties.EditableText)?.text == secret })
        } finally { scene.close() }
    } }

    test("registration capability follows the direct-auth DOM bridge and awaits its promise") { offscreenTest {
        lateinit var renderer: AccessSettingsRenderer
        val scene = OffscreenScene.create { renderer = rememberComposeAccessSettingsRenderer() }
        try {
            scene.frame()
            assertFalse(renderer.hasPasskeyRegistration)
            installTestPasskeyBridge()
            assertTrue(renderer.hasPasskeyRegistration)
            renderer.registerPasskey("Test browser")
            assertEquals("Test browser", registeredTestLabel())
            assertEquals(
                "The browser did not confirm passkey registration.",
                assertFailsWith<IllegalStateException> { renderer.registerPasskey("reject") }.message,
            )
            assertEquals(
                "This origin cannot register passkeys.",
                assertFailsWith<IllegalStateException> { renderer.registerPasskey("display-reject") }.message,
            )
        } finally {
            removeTestPasskeyBridge()
            scene.close()
        }
    } }
}

@JsFun(
    """() => {
        class DisplayError extends Error {}
        globalThis.kodexRegisterPasskey = label => {
            if (label === 'reject') return Promise.reject(new Error('Test diagnostic'));
            if (label === 'display-reject') return Promise.reject(new DisplayError('This origin cannot register passkeys.'));
            globalThis.kodexAccessTestLabel = label;
            return Promise.resolve();
        };
    }""",
)
private external fun installTestPasskeyBridge()

@JsFun("() => globalThis.kodexAccessTestLabel")
private external fun registeredTestLabel(): String

@JsFun("() => { delete globalThis.kodexRegisterPasskey; delete globalThis.kodexAccessTestLabel; }")
private external fun removeTestPasskeyBridge()
