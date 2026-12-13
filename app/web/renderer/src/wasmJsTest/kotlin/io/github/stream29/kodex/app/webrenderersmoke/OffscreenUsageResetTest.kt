package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.UsageResetOption
import io.github.stream29.kodex.app.settings.contract.UsageResetRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRootRenderer
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.settings.SettingsModalFrame
import io.github.stream29.kodex.cli.usagereset.UsageResetContent
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Instant

val offscreenUsageResetTest by testSuite {
    val option = UsageResetOption("credit-995", "Specific credit", "Captured credit details.", null)

    test("reset Modal keeps safe Back focus and exact long option at tight viewport and enlarged font") { offscreenTest {
        val expected = UsageResetState.Confirming(option.copy(
            title = "完整 captured credit ".repeat(20), description = "Complete credit details. ".repeat(35),
        ))
        val calls = ResetCalls()
        val scene = OffscreenScene.create(width = 320, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) { ResetContent(expected, calls) }
        }
        try {
            scene.settle {
                scene.hasText("Go back") && scene.text("Go back").boundsInWindow.height > 0 && scene.overlayTextFocused("Go back")
            }
            val backBounds = scene.text("Go back").boundsInWindow
            assertTrue(backBounds.height > 0 && backBounds.bottom <= 240, "Focused Go back must be visible: $backBounds")
            scene.key(Key.Enter)
            assertEquals(1, calls.backs)
            assertTrue(calls.confirmed.isEmpty(), "Safe Back focus must not invoke Use reset.")
            for (scroll in scene.nodes().mapNotNull { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }) {
                scroll(0f, 10_000f)
            }
            scene.settle { scene.text("Use reset").boundsInWindow.height > 0 }
            assertTrue(scene.text("Use reset").boundsInWindow.bottom <= 240)
            scene.click("Use reset")
            assertSame(expected, calls.confirmed.single())
            assertEquals(0, calls.retries + calls.refreshes)
            scene.frame()
        } finally { scene.close() }
    } }

    test("UsageResetContent wires Hidden, Choosing, Confirming, Consuming, failure recovery, and outcomes") { offscreenTest {
        var state by mutableStateOf<UsageResetState>(UsageResetState.Hidden)
        val calls = ResetCalls()
        val scene = OffscreenScene.create { ResetContent(state, calls) }
        try {
            scene.advance()
            assertEquals(0, calls.frames)

            state = UsageResetState.Choosing(UsageResetRequest(2, listOf(option, option.copy(
                creditId = "credit-996", title = "Second credit",
            ))))
            scene.settle { scene.hasText("2 usage limit resets available.") }
            scene.click("Specific credit")
            scene.click("Second credit")
            assertEquals(listOf("credit-995", "credit-996"), calls.selected)
            assertTrue(calls.confirmed.isEmpty())
            scene.click("Cancel")
            assertEquals(1, calls.dismissals)

            val expiry = Instant.parse("2026-11-01T01:02:03Z")
            val confirming = UsageResetState.Confirming(option.copy(expiresAt = expiry))
            state = confirming
            scene.settle { scene.hasText("Use this reset?") }
            assertTrue(scene.hasText("Expires ${formatPopupTimestamp(expiry, TimeZone.currentSystemDefault())}"))
            scene.click("Use reset")
            assertSame(confirming, calls.confirmed.single())
            scene.click("Go back")
            assertEquals(1, calls.backs)

            state = UsageResetState.Consuming(option)
            scene.settle { scene.hasText("Resetting your usage…") }
            assertFalse(scene.hasText("Close") || scene.hasText("Cancel") || scene.hasText("Use reset"))
            assertNotNull(calls.dismiss).invoke()
            assertEquals(1, calls.dismissals)

            state = UsageResetState.ConsumeFailed(option)
            scene.settle { scene.hasText("Try again") }
            scene.click("Try again")
            assertEquals(1, calls.retries)
            scene.escape()
            assertEquals(2, calls.dismissals)

            state = UsageResetState.PreparationFailed
            scene.settle { scene.hasText("Refresh") }
            scene.click("Refresh")
            assertEquals(1, calls.refreshes)

            val outcomes = listOf(
                UsageResetState.Completed(CodexRateLimitResetOutcome.Reset) to "Usage reset.",
                UsageResetState.Completed(CodexRateLimitResetOutcome.NothingToReset) to
                    "Your usage does not need a reset right now.",
                UsageResetState.Completed(CodexRateLimitResetOutcome.AlreadyRedeemed) to
                    "This reset was already used successfully.",
                UsageResetState.Completed(CodexRateLimitResetOutcome.NoCredit) to "That reset is no longer available.",
            )
            var expectedDismissals = calls.dismissals
            for ((outcomeState, message) in outcomes) {
                state = outcomeState
                scene.settle { scene.hasText(message) }
                scene.click("Close")
                expectedDismissals++
                assertEquals(expectedDismissals, calls.dismissals)
            }
            assertEquals(1, calls.confirmed.size)
            assertEquals(1, calls.retries)
            assertEquals(1, calls.refreshes)
        } finally { scene.close() }
    } }
}

@Composable
private fun ResetContent(state: UsageResetState, calls: ResetCalls) {
    val renderer = rememberComposeSettingsRootRenderer()
    UsageResetContent(
        state, onSelect = { calls.selected += it }, onConfirm = { calls.confirmed += it },
        onBack = { calls.backs++ }, onRetry = { calls.retries++ }, onRefresh = { calls.refreshes++ },
        onDismiss = { calls.dismissals++ },
    ) { title, dismiss, content ->
        calls.frames++
        calls.dismiss = dismiss
        renderer.Modal(SettingsModalFrame.UsageReset, title, dismiss, content)
    }
}

private class ResetCalls {
    val selected = mutableListOf<String>()
    val confirmed = mutableListOf<UsageResetState.Confirming>()
    var backs = 0
    var retries = 0
    var refreshes = 0
    var dismissals = 0
    var frames = 0
    var dismiss: (() -> Unit)? = null
}
