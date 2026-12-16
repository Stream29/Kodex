package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val openAiLoginPopupTest by testSuite {
    test("renders a browser sign-in popup") {
        // The login attempt and the popup timeout must use the same test clock.
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        val openedUrl = CompletableDeferred<String>()
        val viewModel = createOpenAiLoginViewModel(
            dependencies = OpenAiLoginDependencies {
                object : KodexAuthLoginAttempt {
                    override val challenge: OAuthChallenge =
                        OAuthChallenge.BrowserRedirect("https://login.example.invalid")
                    override suspend fun awaitCompletion(): Unit = awaitCancellation()
                    override fun cancel(): Unit = Unit
                    override fun release(): Unit = Unit
                }
            },
            ownerScope = scope,
        )
        try {
            runMosaicTest {
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                                OpenAiLoginPopup(
                                    viewModel = viewModel,
                                    onDismissRequest = {},
                                    openUrl = { url -> openedUrl.complete(url); OpenExternalUrlResult.Started },
                                )
                            }
                        }
                    }
                }

                assertEquals("https://login.example.invalid", withTimeout(2_000) { openedUrl.await() })
                val snapshot = awaitSnapshot()
                assertTrue("Sign in to OpenAI" in snapshot, snapshot)
                assertFalse("Start sign-in" in snapshot, snapshot)
            }
        } finally {
            viewModel.close()
            scope.cancel()
        }
    }

    test("renders a device code sign-in popup with verification link and user code") {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        val viewModel = createOpenAiLoginViewModel(
            dependencies = OpenAiLoginDependencies {
                object : KodexAuthLoginAttempt {
                    override val challenge: OAuthChallenge = OAuthChallenge.DeviceCode(
                        verificationUrl = "https://auth.openai.com/codex/device",
                        userCode = "TUI-4321",
                    )
                    override suspend fun awaitCompletion(): Unit = awaitCancellation()
                    override fun cancel(): Unit = Unit
                    override fun release(): Unit = Unit
                }
            },
            ownerScope = scope,
        )
        try {
            runMosaicTest {
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(100).height(28)) {
                                OpenAiLoginPopup(
                                    viewModel = viewModel,
                                    onDismissRequest = {},
                                )
                            }
                        }
                    }
                }

                val snapshot = awaitSnapshot()
                assertTrue("https://auth.openai.com/codex/device" in snapshot, snapshot)
                assertTrue("TUI-4321" in snapshot, snapshot)
                assertTrue("Open link" in snapshot, snapshot)
                assertTrue("Copy code" in snapshot, snapshot)
            }
        } finally {
            viewModel.close()
            scope.cancel()
        }
    }
}
