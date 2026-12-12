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
    val cases = listOf(
        OpenAiLoginState.Ready to "Preparing secure sign-in…",
        OpenAiLoginState.Preparing to "Preparing secure sign-in…",
        OpenAiLoginState.WaitingForAuthorization(7) to "Waiting for browser sign-in…",
        OpenAiLoginState.BrowserOpenFailed(7) to "Retry browser",
        OpenAiLoginState.Completed to "Sign in to OpenAI",
        OpenAiLoginState.Failed("Safe failure") to "Safe failure",
    )
    for ((state, expected) in cases) {
        test("shared login handles $state and dismisses on completion") { offscreenTest {
            val child = LoginRenderChild(state)
            var dismissals = 0
            val launched = mutableListOf<String>()
            val scene = OffscreenScene.create {
                OpenAiLoginContent(child, { dismissals++ }, { launched += it; true }) { title, _, content ->
                    UiText(title)
                    content()
                }
            }
            try {
                scene.settle { scene.hasText(expected) }
                assertEquals(if (state == OpenAiLoginState.Completed) 1 else 0, dismissals)
                assertTrue(launched.isEmpty())
                assertEquals(state != OpenAiLoginState.Completed, scene.hasText("Cancel"))
                when (state) {
                    OpenAiLoginState.Ready -> assertEquals(1, child.starts)
                    is OpenAiLoginState.BrowserOpenFailed -> {
                        scene.click("Retry browser")
                        assertEquals(listOf(child.manualAuthorizationUrl(7L)), launched)
                        assertEquals(listOf(7L to true), child.reports)
                    }
                    is OpenAiLoginState.Failed -> { scene.click("Try again"); assertEquals(1, child.starts) }
                    else -> Unit
                }
                if (state != OpenAiLoginState.Completed) scene.click("Cancel")
                assertEquals(if (state == OpenAiLoginState.Completed) 0 else 1, child.cancellations)
                assertEquals(1, dismissals)
                scene.frame()
            } finally { scene.close() }
            assertTrue(child.closed)
        } }
    }
    for (accepted in listOf(true, false)) {
        test("shared login reports launcher acceptance $accepted for active effect only") { offscreenTest {
            val child = LoginRenderChild(OpenAiLoginState.WaitingForAuthorization(7))
            val launched = mutableListOf<String>()
            child.output.trySend(OpenAiLoginEffect.OpenExternalUrl(6, "https://example.invalid/stale"))
            child.output.trySend(OpenAiLoginEffect.OpenExternalUrl(7, "https://example.invalid/transient"))
            val scene = OffscreenScene.create {
                OpenAiLoginContent(child, {}, { launched += it; accepted }) { title, _, content ->
                    UiText(title)
                    content()
                }
            }
            try {
                scene.settle { child.reports.size == 1 }
                assertEquals(listOf("https://example.invalid/transient"), launched)
                assertEquals(listOf(7L to accepted), child.reports)
                assertFalse(scene.hasText("Sign-in complete"))
                if (accepted) assertFalse(scene.hasText("https://example.invalid/transient"))
                else {
                    child.state.value = OpenAiLoginState.BrowserOpenFailed(7)
                    scene.settle { scene.hasText("https://example.invalid/transient") }
                    child.state.value = OpenAiLoginState.Completed
                    scene.settle { !scene.hasText("https://example.invalid/transient") }
                }
            } finally { scene.close() }
            assertTrue(child.closed)
        } }
    }

    test("device code waiting state displays verification url, user code, open, copy, and cancel") { offscreenTest {
        val child = LoginRenderChild(
            OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "WEB-9988",
            ),
        )
        val autoLaunched = mutableListOf<String>()
        val deviceLaunched = mutableListOf<String>()
        val copied = mutableListOf<String>()
        var dismissals = 0
        val scene = OffscreenScene.create {
            OpenAiLoginContent(
                viewModel = child,
                onDismissRequest = { dismissals++ },
                openBrowser = { autoLaunched += it; false },
                copyText = { copied += it; true },
                openDeviceLink = { deviceLaunched += it; true },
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
            scene.click("Cancel")
            assertEquals(1, child.cancellations)
            assertEquals(1, dismissals)
        } finally { scene.close() }
        assertTrue(child.closed)
    } }

    test("device code open link failure preserves copy fallback and never echoes url or code") { offscreenTest {
        val child = LoginRenderChild(
            OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device?token=secret",
                userCode = "BLK-4321",
            ),
        )
        val copied = mutableListOf<String>()
        var dismissals = 0
        val scene = OffscreenScene.create {
            OpenAiLoginContent(
                viewModel = child,
                onDismissRequest = { dismissals++ },
                openBrowser = { false },
                copyText = { copied += it; true },
                openDeviceLink = { false },
            ) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { scene.hasText("BLK-4321") }
            scene.click("Open link")
            scene.settle { scene.hasText("Could not open verification link. Use Copy link below.") }
            assertEquals(0, child.cancellations)
            assertEquals(0, child.starts)
            assertEquals(0, dismissals)
            assertTrue(scene.hasText("https://auth.openai.com/codex/device?token=secret"))
            assertTrue(scene.hasText("BLK-4321"))
            scene.click("Copy link")
            scene.settle { copied == listOf("https://auth.openai.com/codex/device?token=secret") && scene.hasText("Link copied.") }
        } finally { scene.close() }
    } }

    test("device code open link rejects non-https urls and inactive or replaced attempts") { offscreenTest {
        val deviceLaunched = mutableListOf<String>()
        var activeAttemptId = 7L
        val child = LoginRenderChild(
            OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "http://insecure.example.test/device",
                userCode = "HTTP-1111",
            ),
            isAttemptActive = { it == activeAttemptId },
        )
        val scene = OffscreenScene.create {
            OpenAiLoginContent(
                viewModel = child,
                onDismissRequest = {},
                openBrowser = { false },
                copyText = { true },
                openDeviceLink = { deviceLaunched += it; true },
            ) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { scene.hasText("HTTP-1111") }
            scene.click("Open link")
            scene.settle { scene.hasText("Could not open verification link. Use Copy link below.") }
            assertTrue(deviceLaunched.isEmpty(), "Non-HTTPS verification URL must not reach external opener")

            child.state.value = OpenAiLoginState.WaitingForDeviceCode(
                attemptId = 7,
                verificationUrl = "https://auth.openai.com/codex/device",
                userCode = "ACT-2222",
            )
            scene.settle { scene.hasText("ACT-2222") }
            activeAttemptId = 8L
            scene.click("Open link")
            scene.frame()
            assertTrue(deviceLaunched.isEmpty(), "Stale or replaced attempt must not launch browser")
        } finally { scene.close() }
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
