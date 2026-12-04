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
        OpenAiLoginState.Ready to "Start sign-in",
        OpenAiLoginState.Preparing to "Preparing secure sign-in…",
        OpenAiLoginState.WaitingForAuthorization(7) to "Waiting for browser sign-in…",
        OpenAiLoginState.BrowserOpenFailed(7) to "Retry browser",
        OpenAiLoginState.Completed to "Sign-in complete",
        OpenAiLoginState.Failed("Safe failure") to "Safe failure",
    )
    for ((state, expected) in cases) {
        test("shared login renders $state without launching or dismissing") { offscreenTest {
            val child = LoginRenderChild(state)
            var dismissals = 0
            val scene = OffscreenScene.create {
                OpenAiLoginContent(child, { dismissals++ }, { error("No effect should be launched") }) { title, _, content ->
                    UiText(title)
                    content()
                }
            }
            try {
                scene.settle { scene.hasText(expected) }
                assertEquals(0, dismissals)
                assertEquals(state != OpenAiLoginState.Completed, scene.hasText("Cancel"))
                when (state) {
                    OpenAiLoginState.Ready -> { scene.click("Start sign-in"); assertEquals(1, child.starts) }
                    is OpenAiLoginState.BrowserOpenFailed -> {
                        scene.click("Retry browser")
                        assertEquals(listOf(7L), child.retries)
                    }
                    is OpenAiLoginState.Failed -> { scene.click("Try again"); assertEquals(1, child.starts) }
                    else -> Unit
                }
                scene.click(if (state == OpenAiLoginState.Completed) "Close" else "Cancel")
                assertEquals(1, child.cancellations)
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
        val launched = mutableListOf<String>()
        val copied = mutableListOf<String>()
        var dismissals = 0
        val scene = OffscreenScene.create {
            OpenAiLoginContent(
                viewModel = child,
                onDismissRequest = { dismissals++ },
                openBrowser = { launched += it; true },
                copyText = { copied += it; true },
            ) { title, _, content ->
                UiText(title)
                content()
            }
        }
        try {
            scene.settle { scene.hasText("WEB-9988") && scene.hasText("Copy code") }
            assertTrue(scene.hasText("https://auth.openai.com/codex/device"))
            scene.click("Open link")
            scene.settle { launched == listOf("https://auth.openai.com/codex/device") }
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
}

internal class LoginRenderChild(initial: OpenAiLoginState) : OpenAiLoginViewModel {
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
    override fun isActive(attemptId: Long): Boolean = !closed && attemptId == 7L
    override fun manualAuthorizationUrl(attemptId: Long): String? =
        if (isActive(attemptId) && state.value is OpenAiLoginState.BrowserOpenFailed) "https://example.invalid/transient" else null
    override fun onBrowserOpened(attemptId: Long) { reports += attemptId to true }
    override fun onBrowserOpenFailed(attemptId: Long) { reports += attemptId to false }
    override fun close() { closed = true; output.close() }
}
