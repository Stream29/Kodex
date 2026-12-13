package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.*
import kotlin.test.*

val offscreenCompactRolesTest by testSuite {
    test("compact action roles preserve compact heights, keyboard activation, and disabled admission") { offscreenTest {
        var enabled by mutableStateOf(true)
        val calls = mutableListOf<UiActionRole>()
        val scene = OffscreenScene.create(width = 320, height = 320) {
            Column {
                for (role in UiActionRole.entries) {
                    UiAction("Command ${role.name}", { calls += role }, enabled, role = role)
                }
            }
        }
        try {
            scene.settle { UiActionRole.entries.all { scene.hasText("Command ${it.name}") } }
            val buttons = UiActionRole.entries.associateWith { role ->
                generateSequence(scene.text("Command ${role.name}")) { it.parent }
                    .first { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
            }
            val retainedClicks = buttons.mapValues { (_, node) -> assertNotNull(node.config[SemanticsActions.OnClick].action) }
            for ((role, button) in buttons) {
                val expected = if (role == UiActionRole.Primary || role == UiActionRole.Secondary) 36f else 32f
                assertEquals(expected, button.boundsInRoot.height, role.name)
                scene.requestFocus(button)
                scene.settle { scene.overlayTextFocused("Command ${role.name}") }
                scene.key(Key.Spacebar)
            }
            scene.settle { calls.size == UiActionRole.entries.size }
            assertEquals(UiActionRole.entries.toList(), calls)

            enabled = false
            scene.settle {
                scene.nodes().count { it.config.getOrNull(SemanticsProperties.Disabled) != null } >= UiActionRole.entries.size
            }
            retainedClicks.values.forEach { it() }
            scene.key(Key.Enter)
            scene.frame()
            assertEquals(UiActionRole.entries.size, calls.size)
        } finally { scene.close() }
    } }

    test("compact action roles retain full wrapping labels at narrow enlarged font") { offscreenTest {
        val scene = OffscreenScene.create(width = 180, height = 600) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                Column {
                    for (role in UiActionRole.entries) {
                        UiAction("A complete action 名称 ${role.name} with a long explanation", {}, role = role)
                    }
                }
            }
        }
        try {
            scene.settle {
                UiActionRole.entries.all { scene.hasText("A complete action 名称 ${it.name} with a long explanation") }
            }
            for (role in UiActionRole.entries) {
                val bounds = scene.text("A complete action 名称 ${role.name} with a long explanation").boundsInWindow
                assertTrue(bounds.width <= 180 && bounds.height > 24 && bounds.bottom <= 600, role.name)
            }
        } finally { scene.close() }
    } }
}
