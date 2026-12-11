@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.authenticationsettings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsDependencies
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsState
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsViewModel
import io.github.stream29.kodex.app.authenticationsettings.createAuthenticationSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperation
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.settings.MosaicSettingsRenderer
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val authenticationSettingsComponentTest by testSuite {
    val reasons = listOf(
        OpenAiAuthState.Unavailable.NotLoaded to "have not been loaded",
        OpenAiAuthState.Unavailable.NotSelected to "No active OpenAI credential is selected",
        OpenAiAuthState.Unavailable.CredentialsNotFound to "could not be found",
        OpenAiAuthState.Unavailable.UnsupportedAuthMode to "unsupported authentication mode",
        OpenAiAuthState.Unavailable.InvalidCredentials to "malformed or incomplete",
        OpenAiAuthState.Unavailable.CredentialSourceUnavailable to "could not be read",
        OpenAiAuthState.Unavailable.RefreshFailed to "Refreshing the selected credentials failed",
        OpenAiAuthState.Unavailable.UnexpectedFailure to "unexpected internal error",
    )
    for ((reason, text) in reasons) {
        test("safe unavailable renderer $reason") {
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Column(Modifier.width(120)) {
                            RenderAuthBody(
                                AuthenticationSettingsState(
                                    activeCredentialId = null,
                                    credentials = emptyList(),
                                    authentication = SettingsAuthenticationState.Unavailable(reason),
                                ),
                            )
                        }
                    }
                }
                assertTrue(text in snapshot, snapshot)
                assertTrue("[Add credential]" in snapshot, snapshot)
                assertFalse("[Delete]" in snapshot, snapshot)
                assertFalse("Reload" in snapshot, snapshot)
            }
        }
    }

    for ((auth, identity) in listOf(
        SettingsAuthenticationState.Authenticated(
            email = "safe@example.test", accountId = "hidden-account", planType = OpenAiSubscriptionPlan.Pro,
        ) to "Signed in as safe@example.test",
        SettingsAuthenticationState.Authenticated(
            email = "promax@example.test", accountId = "hidden-account", planType = OpenAiSubscriptionPlan.ProMax,
        ) to "Signed in as promax@example.test",
        SettingsAuthenticationState.Authenticated(accountId = "account") to "Signed in as account account",
        SettingsAuthenticationState.Authenticated() to "Signed in",
    )) {
        test("authenticated identity fallback $identity and credential actions") {
            val cred = testCredential("cred-1", "Primary", planType = auth.planType)
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Column(Modifier.width(120)) {
                            RenderAuthBody(
                                AuthenticationSettingsState(
                                    activeCredentialId = cred.id,
                                    credentials = listOf(cred),
                                    authentication = auth,
                                ),
                            )
                        }
                    }
                }
                assertTrue(identity in snapshot, snapshot)
                assertTrue("Primary (Active)" in snapshot, snapshot)
                assertTrue("[Rename]" in snapshot, snapshot)
                assertTrue("[Re-login]" in snapshot, snapshot)
                assertTrue("[Delete]" in snapshot, snapshot)
                assertFalse("hidden-account" in snapshot, snapshot)
                val planType = auth.planType
                if (planType != null) {
                    assertTrue("Plan: ${planType.rawValue}" in snapshot, snapshot)
                } else {
                    assertFalse("Plan:" in snapshot, snapshot)
                }
            }
        }
    }

    test("delete confirmation rerenders and keyboard confirm deletes the captured credential") {
        val ports = RendererAuthPorts()
        val owner = Job()
        val vm = createAuthenticationSettingsViewModel(ports, CoroutineScope(Dispatchers.Unconfined + owner))
        vm.requestLogout("cred-1", "Primary")
        val expected = assertNotNull(vm.state.value.confirmation)
        try {
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(Modifier.width(120).height(28)) {
                                RenderAuthPage(vm)
                            }
                        }
                    }
                }
                assertTrue("Delete OpenAI credential" in initial, initial)
                assertTrue("Primary" in initial, initial)
                assertSame(expected, vm.state.value.confirmation)
                sendKeyEvent(KeyboardEvent(codepoint = 9)) // Cancel -> Delete
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitSnapshot()
                assertEquals(listOf("cred-1"), ports.removed)
                assertNull(vm.state.value.confirmation)
                vm.confirmLogout(expected)
                vm.cancelLogout(expected)
                assertEquals(1, ports.removed.size)
            }
        } finally {
            vm.close()
            owner.cancel()
        }
    }

    test("Cancel inside delete modal preserves credential") {
        val ports = RendererAuthPorts()
        val owner = Job()
        val vm = createAuthenticationSettingsViewModel(ports, CoroutineScope(Dispatchers.Unconfined + owner))
        vm.requestLogout("cred-1", "Primary")
        try {
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(Modifier.width(120).height(28)) {
                                RenderAuthPage(vm)
                            }
                        }
                    }
                }
                assertTrue("Primary" in snapshot, snapshot)
                sendKeyEvent(KeyboardEvent(codepoint = 13)) // Default Cancel
                awaitSnapshot()
                assertNull(vm.state.value.confirmation)
                assertTrue(ports.removed.isEmpty())
            }
        } finally {
            vm.close()
            owner.cancel()
        }
    }

    test("SigningOut renders progress and disabled keyboard controls cannot emit intents") {
        var calls = 0
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(120)) {
                        RenderAuthBody(
                            AuthenticationSettingsState(
                                activeCredentialId = "cred-1",
                                credentials = listOf(testCredential("cred-1", "Primary")),
                                authentication = SettingsAuthenticationState.Authenticated(),
                                operation = SettingsAuthenticationOperationState.SigningOut,
                            ),
                            onAddCredential = { calls++ },
                            onRelogin = { calls++ },
                            onRequestDelete = { _, _ -> calls++ },
                            onDismissFailure = { calls++ },
                        )
                    }
                }
            }
            assertTrue("Deleting credential…" in snapshot, snapshot)
            repeat(4) {
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                sendKeyEvent(KeyboardEvent(codepoint = 13))
            }
            assertEquals(0, calls)
        }
    }

    test("failed operation is safe and dismissible without duplicate host banner") {
        var dismissals = 0
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(120)) {
                        RenderAuthBody(
                            AuthenticationSettingsState(
                                activeCredentialId = "cred-1",
                                credentials = emptyList(),
                                authentication = SettingsAuthenticationState.Authenticated(),
                                operation = SettingsAuthenticationOperationState.Failed(
                                    SettingsAuthenticationOperation.Logout, "Backend credential store is unavailable",
                                ),
                                operationFailure = true,
                            ),
                            onDismissFailure = { dismissals++ },
                        )
                    }
                }
            }
            assertTrue("Backend credential store is unavailable" in snapshot, snapshot)
            assertFalse("A settings operation failed." in snapshot, snapshot)
            repeat(3) {
                sendKeyEvent(KeyboardEvent(codepoint = 9))
                flushAuthenticationInput()
            }
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            flushAuthenticationInput()
            assertEquals(1, dismissals)
        }
    }

    test("component active selector delivers admission and Add credential opens CreateNew login") {
        val ports = RendererAuthPorts()
        val owner = Job()
        val vm = createAuthenticationSettingsViewModel(ports, CoroutineScope(Dispatchers.Unconfined + owner))
        try {
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(Modifier.width(120).height(34)) {
                                RenderAuthPage(vm)
                            }
                        }
                    }
                }
                val lines = initial.lines()
                val addRow = lines.indexOfFirst { "[Add credential]" in it }
                assertTrue(addRow >= 0, initial)
                val addCol = lines[addRow].indexOf("[Add credential]") + 1
                sendMouseEvent(MouseEvent(addCol, addRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                flushAuthenticationInput()
                sendMouseEvent(MouseEvent(addCol, addRow, MouseEvent.Type.Release))
                flushAuthenticationInput()
                assertEquals(listOf<OpenAiOAuthTarget>(OpenAiOAuthTarget.CreateNew(null)), ports.loginTargets)
                assertTrue(ports.removed.isEmpty())
            }
        } finally {
            vm.close()
            owner.cancel()
        }
    }

    test("closed component renders nothing and shared banner is owned by the host") {
        for (closed in listOf(false, true)) {
            runMosaicTest {
                val snapshot = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Column(Modifier.width(120)) {
                            RenderAuthBody(
                                AuthenticationSettingsState(
                                    activeCredentialId = "cred-1",
                                    credentials = emptyList(),
                                    authentication = SettingsAuthenticationState.Authenticated(),
                                    operationFailure = true,
                                    closed = closed,
                                ),
                            )
                        }
                    }
                }
                assertFalse("A settings operation failed." in snapshot, snapshot)
                assertEquals(!closed, "OpenAI account" in snapshot)
            }
        }
    }
}

private fun testCredential(
    id: String,
    label: String,
    planType: OpenAiSubscriptionPlan? = OpenAiSubscriptionPlan.Plus,
): CloudOpenAiCredentialSummary {
    val now = Instant.fromEpochSeconds(1_700_000_000)
    return CloudOpenAiCredentialSummary(
        id = id,
        label = label,
        authMode = "chatgpt",
        email = "$id@example.test",
        planType = planType,
        status = CloudOpenAiCredentialStatus.Active,
        lastRefreshAt = now,
        updatedAt = now,
    )
}

@Composable
private fun RenderAuthBody(
    state: AuthenticationSettingsState,
    onAddCredential: (String?) -> Unit = {},
    onRelogin: (String) -> Unit = {},
    onRenameCredential: (String, String) -> Unit = { _, _ -> },
    onSelectCredential: (String) -> Unit = {},
    onRequestDelete: (String, String) -> Unit = { _, _ -> },
    onDismissFailure: () -> Unit = {},
) {
    val dropdown = rememberTuiDropdownState()
    val renderer = remember { MosaicSettingsRenderer() }
    AuthenticationSettingsBody(
        state = state,
        renderer = renderer,
        onAddCredential = onAddCredential,
        onRelogin = onRelogin,
        onRenameCredential = onRenameCredential,
        onSelectCredential = onSelectCredential,
        onRequestDelete = onRequestDelete,
        onDismissFailure = onDismissFailure,
    ) { enabled ->
        Row {
            Text("Active credential: ")
            TuiDropdownTrigger(dropdown, state.activeCredentialId ?: "None", enabled = enabled, autoFocus = true)
        }
    }
}

@Composable
private fun BoxScope.RenderAuthPage(vm: AuthenticationSettingsViewModel) {
    val dropdown = rememberTuiDropdownState()
    val renderer = remember(dropdown) {
        MosaicSettingsRenderer(
            choices = mapOf("ActiveOpenAiCredential" to dropdown),
            inlineTriggerKeys = setOf("ActiveOpenAiCredential"),
        )
    }
    Column {
        AuthenticationSettingsPage(vm, renderer)
    }
    with(renderer) { Menus() }
    AuthenticationLogoutHost(vm) { title, onDismiss, content ->
        SettingsModalDialogFrame(title, 72, onDismiss, content)
    }
}

private suspend fun TestMosaic<String>.flushAuthenticationInput(): String =
    try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
    }

private class RendererAuthPorts : AuthenticationSettingsDependencies {
    override val activeCredentialId = MutableStateFlow<String?>("cred-1")
    override val credentials = MutableStateFlow(
        listOf(testCredential("cred-1", "Primary"), testCredential("cred-2", "Secondary")),
    )
    override val authentication = MutableStateFlow<SettingsAuthenticationState>(SettingsAuthenticationState.Authenticated())
    override val operationFailure = MutableStateFlow(false)
    val removed = mutableListOf<String>()
    val writes = mutableListOf<String?>()
    val renames = mutableListOf<Pair<String, String>>()
    val loginTargets = mutableListOf<OpenAiOAuthTarget>()

    override fun selectCredential(credentialId: String?): Boolean {
        writes += credentialId
        return true
    }

    override suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary {
        renames += id to label
        return testCredential(id, label)
    }

    override suspend fun remove(credentialId: String) {
        removed += credentialId
    }

    override fun openLogin(target: OpenAiOAuthTarget) {
        loginTargets += target
    }

    override fun reportFailure(failure: Throwable) {
        operationFailure.value = true
    }

    override fun dismissFailure() {
        operationFailure.value = false
    }
}
