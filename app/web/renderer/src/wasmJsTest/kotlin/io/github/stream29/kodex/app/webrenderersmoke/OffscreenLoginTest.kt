package io.github.stream29.kodex.app.webrenderersmoke

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.cli.settings.OpenAiLoginContent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.test.*

val offscreenLoginTest by testSuite {
    test("shared login handles state transitions, retry actions, cancellation, and auto-dismiss on completion") { offscreenTest {
        val child = LoginRenderChild(OpenAiLoginState.Ready)
        var dismissals = 0
        val launched = mutableListOf<String>()
        val scene = OffscreenScene.create {
            OpenAiLoginContent(child, { dismissals++ }, { launched += it; true }) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { scene.hasText("Preparing secure sign-in…") }
            assertEquals(1, child.starts)
            assertEquals(0, dismissals)
            assertTrue(scene.hasText("Cancel"))

            child.state.value = OpenAiLoginState.Preparing
            scene.settle { scene.hasText("Preparing secure sign-in…") }

            child.state.value = OpenAiLoginState.WaitingForAuthorization(7)
            scene.settle { scene.hasText("Waiting for browser sign-in…") }

            child.state.value = OpenAiLoginState.BrowserOpenFailed(7)
            scene.settle { scene.hasText("Retry browser") }
            scene.click("Retry browser")
            assertEquals(listOf(child.manualAuthorizationUrl(7L)), launched)
            assertEquals(listOf(7L to true), child.reports)

            child.state.value = OpenAiLoginState.Failed("Safe failure")
            scene.settle { scene.hasText("Safe failure") && scene.hasText("Try again") }
            scene.click("Try again")
            assertEquals(2, child.starts)
            scene.click("Cancel")
            assertEquals(1, child.cancellations)
            assertEquals(1, dismissals)

            child.state.value = OpenAiLoginState.Completed
            scene.settle { !scene.hasText("Cancel") && dismissals == 2 }
            assertTrue(scene.hasText("Sign in to OpenAI"))
        } finally { scene.close() }
        assertTrue(child.closed)
    } }

    test("shared login reports launcher acceptance for active effects and clears manual URL on completion") { offscreenTest {
        val child = LoginRenderChild(OpenAiLoginState.WaitingForAuthorization(7))
        val launched = mutableListOf<String>()
        var acceptLaunch = true
        child.output.trySend(OpenAiLoginEffect.OpenExternalUrl(6, "https://example.invalid/stale"))
        child.output.trySend(OpenAiLoginEffect.OpenExternalUrl(7, "https://example.invalid/transient"))
        val scene = OffscreenScene.create {
            OpenAiLoginContent(child, {}, { launched += it; acceptLaunch }) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { child.reports.size == 1 }
            assertEquals(listOf("https://example.invalid/transient"), launched)
            assertEquals(listOf(7L to true), child.reports)
            assertFalse(scene.hasText("Sign-in complete"))
            assertFalse(scene.hasText("https://example.invalid/transient"))

            acceptLaunch = false
            child.output.trySend(OpenAiLoginEffect.OpenExternalUrl(7, "https://example.invalid/transient"))
            scene.settle { child.reports.size == 2 }
            assertEquals(7L to false, child.reports.last())
            child.state.value = OpenAiLoginState.BrowserOpenFailed(7)
            scene.settle { scene.hasText("https://example.invalid/transient") }
            child.state.value = OpenAiLoginState.Completed
            scene.settle { !scene.hasText("https://example.invalid/transient") }
        } finally { scene.close() }
        assertTrue(child.closed)
    } }

    test("device code supports open, copy, fallback failure, non-https rejection, and stale attempt guards") { offscreenTest {
        val autoLaunched = mutableListOf<String>()
        val deviceLaunched = mutableListOf<String>()
        val copied = mutableListOf<String>()
        var allowDeviceOpen = true
        var activeAttemptId = 7L
        var dismissals = 0
        val child = LoginRenderChild(
            OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "WEB-9988",
            ),
            isAttemptActive = { it == activeAttemptId },
        )
        val scene = OffscreenScene.create {
            OpenAiLoginContent(
                viewModel = child,
                onDismissRequest = { dismissals++ },
                openBrowser = { autoLaunched += it; false },
                copyText = { copied += it; true },
                openDeviceLink = {
                    if (allowDeviceOpen) { deviceLaunched += it; true } else false
                },
            ) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { scene.hasText("WEB-9988") && scene.hasText("Copy code") }
            assertTrue(scene.hasText("https://auth.openai.com/codex/device"))
            scene.click("Open link")
            scene.settle { deviceLaunched == listOf("https://auth.openai.com/codex/device") }
            assertTrue(autoLaunched.isEmpty(), "Automatic openBrowser must not be invoked by explicit device link clicks")
            scene.click("Copy link")
            scene.settle { copied == listOf("https://auth.openai.com/codex/device") }
            scene.click("Copy code")
            scene.settle { copied == listOf("https://auth.openai.com/codex/device", "WEB-9988") && scene.hasText("Code copied.") }

            allowDeviceOpen = false
            child.state.value = OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device?token=secret",
                userCode = "BLK-4321",
            )
            scene.settle { scene.hasText("BLK-4321") }
            scene.click("Open link")
            scene.settle { scene.hasText("Could not open verification link. Use Copy link below.") }
            assertEquals(0, child.cancellations)
            assertEquals(0, dismissals)
            scene.click("Copy link")
            scene.settle { copied.last() == "https://auth.openai.com/codex/device?token=secret" && scene.hasText("Link copied.") }

            allowDeviceOpen = true
            child.state.value = OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "http://insecure.example.test/device",
                userCode = "HTTP-1111",
            )
            scene.settle { scene.hasText("HTTP-1111") }
            scene.click("Open link")
            scene.settle { scene.hasText("Could not open verification link. Use Copy link below.") }
            assertEquals(1, deviceLaunched.size, "Non-HTTPS verification URL must not reach external opener")

            child.state.value = OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "ACT-2222",
            )
            scene.settle { scene.hasText("ACT-2222") }
            activeAttemptId = 8L
            scene.click("Open link")
            scene.frame()
            assertEquals(1, deviceLaunched.size, "Stale or replaced attempt must not launch browser")

            scene.click("Cancel")
            assertEquals(1, child.cancellations)
            assertEquals(1, dismissals)
        } finally { scene.close() }
        assertTrue(child.closed)
    } }
}

internal class LoginRenderChild(
    initial: OpenAiLoginState,
    private val isAttemptActive: (Long) -> Boolean = { it == 7L },
) : OpenAiLoginViewModel {
    override val state = MutableStateFlow(initial)
    val output = Channel<OpenAiLoginEffect>(Channel.BUFFERED)
    override val effects = output.receiveAsFlow()
    var starts = 0
    var cancellations = 0
    var closed = false
    val retries = mutableListOf<Long>()
    val reports = mutableListOf<Pair<Long, Boolean>>()
    override fun start() { starts++ }
    override fun retryBrowser(attemptId: Long) { retries += attemptId }
    override fun cancel() { cancellations++ }
    override fun isActive(attemptId: Long): Boolean = !closed && isAttemptActive(attemptId)
    override fun manualAuthorizationUrl(attemptId: Long): String? =
        if (isActive(attemptId) && state.value is OpenAiLoginState.BrowserOpenFailed) "https://example.invalid/transient" else null
    override fun onBrowserOpened(attemptId: Long) { reports += attemptId to true }
    override fun onBrowserOpenFailed(attemptId: Long) { reports += attemptId to false }
    override fun close() { closed = true; output.close() }
}
