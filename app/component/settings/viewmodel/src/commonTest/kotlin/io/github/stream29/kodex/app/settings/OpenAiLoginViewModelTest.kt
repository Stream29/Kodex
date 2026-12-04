package io.github.stream29.kodex.app.settings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginEffect
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginState
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

val openAiLoginViewModelTest by testSuite {
    test("authorization URL is emitted as an effect instead of popup state") {
        coroutineScope {
            val secretUrl = "https://auth.example.test/authorize?state=secret-state"
            val attempt = TestLoginAttempt(OAuthChallenge.BrowserRedirect(secretUrl))
            val viewModel = createOpenAiLoginViewModel(OpenAiLoginDependencies { attempt }, this)
            try {
                viewModel.start()

                val effect = withTimeout(1_000) {
                    assertIs<OpenAiLoginEffect.OpenExternalUrl>(viewModel.effects.first())
                }
                assertEquals(secretUrl, effect.url)
                assertEquals(
                    OpenAiLoginState.WaitingForAuthorization(effect.attemptId),
                    viewModel.state.value,
                )
                assertFalse(viewModel.state.value.toString().contains("secret-state"))

                attempt.complete()
                assertEquals(
                    OpenAiLoginState.Completed,
                    withTimeout(1_000) {
                        viewModel.state.first { state -> state == OpenAiLoginState.Completed }
                    },
                )
            } finally {
                viewModel.close()
            }
        }
    }

    test("device code challenge enters WaitingForDeviceCode without external URL effect and redacts userCode") {
        coroutineScope {
            val attempt = TestLoginAttempt(
                OAuthChallenge.DeviceCode(
                    verificationUrl = "https://auth.openai.com/codex/device",
                    userCode = "ABCD-9876",
                ),
            )
            val viewModel = createOpenAiLoginViewModel(OpenAiLoginDependencies { attempt }, this)
            try {
                viewModel.start()

                val waiting = withTimeout(1_000) {
                    assertIs<OpenAiLoginState.WaitingForDeviceCode>(
                        viewModel.state.first { it is OpenAiLoginState.WaitingForDeviceCode },
                    )
                }
                assertEquals("https://auth.openai.com/codex/device", waiting.verificationUrl)
                assertEquals("ABCD-9876", waiting.userCode)
                assertFalse(waiting.toString().contains("ABCD-9876"))

                attempt.complete()
                assertEquals(
                    OpenAiLoginState.Completed,
                    withTimeout(1_000) {
                        viewModel.state.first { state -> state == OpenAiLoginState.Completed }
                    },
                )
            } finally {
                viewModel.close()
            }
        }
    }

    test("retry reuses the active callback attempt") {
        coroutineScope {
            val secretUrl = "https://auth.example.test/authorize?state=secret-state"
            val attempt = TestLoginAttempt(OAuthChallenge.BrowserRedirect(secretUrl))
            val viewModel = createOpenAiLoginViewModel(OpenAiLoginDependencies { attempt }, this)
            try {
                viewModel.start()
                val first = withTimeout(1_000) {
                    assertIs<OpenAiLoginEffect.OpenExternalUrl>(viewModel.effects.first())
                }
                viewModel.onBrowserOpenFailed(first.attemptId)
                assertEquals(first.url, viewModel.manualAuthorizationUrl(first.attemptId))
                assertEquals(null, viewModel.manualAuthorizationUrl(first.attemptId + 1))

                assertEquals(
                    OpenAiLoginState.BrowserOpenFailed(first.attemptId),
                    viewModel.state.value,
                )
                viewModel.retryBrowser(first.attemptId)
                assertEquals(null, viewModel.manualAuthorizationUrl(first.attemptId))

                val retry = withTimeout(1_000) {
                    assertIs<OpenAiLoginEffect.OpenExternalUrl>(viewModel.effects.first())
                }
                assertEquals(first.attemptId, retry.attemptId)
                assertEquals(first.url, retry.url)
                assertEquals(
                    OpenAiLoginState.WaitingForAuthorization(first.attemptId),
                    viewModel.state.value,
                )
            } finally {
                viewModel.close()
            }
        }
    }
}

private class TestLoginAttempt(
    override val challenge: OAuthChallenge,
) : KodexAuthLoginAttempt {
    private val completion = CompletableDeferred<Unit>()

    override suspend fun awaitCompletion() {
        completion.await()
    }

    override fun cancel() {
        completion.cancel()
    }

    override fun release() {
        completion.cancel()
    }

    fun complete() {
        completion.complete(Unit)
    }
}
