@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.authenticationsettings.*
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperation
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRootRenderer
import io.github.stream29.kodex.cli.authenticationsettings.*
import io.github.stream29.kodex.cli.settings.SettingsModalFrame
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenAuthenticationTest by testSuite {
    test("delete Modal is strictly shorter than the original frame without changing its body") { offscreenTest {
        val compact = OffscreenScene.create(width = 1024, height = 900) {
            rememberComposeSettingsRootRenderer().Modal(SettingsModalFrame.Providers, "Delete OpenAI credential", {}) {
                AuthenticationLogoutContent("Primary", {}, {})
            }
        }
        val compactHeight = try {
            compact.settle { compact.hasText("Cancel") }
            compact.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Delete OpenAI credential" }.boundsInRoot.height
        } finally { compact.close() }
        val baseline = OffscreenScene.create(width = 1024, height = 900) {
            Dialog({}) {
                Surface(
                    Modifier.semantics { paneTitle = "Original logout frame" },
                    shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(
                        Modifier.widthIn(max = 760.dp).heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        UiText("Delete OpenAI credential", UiTextRole.Title)
                        AuthenticationLogoutContent("Primary", {}, {})
                    }
                }
            }
        }
        try {
            baseline.settle { baseline.hasText("Cancel") }
            val height = baseline.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Original logout frame" }.boundsInRoot.height
            assertTrue(compactHeight < height)
        } finally { baseline.close() }
    } }

    for ((width, height) in listOf(1024 to 768, 360 to 640, 320 to 240)) {
        for (fontScale in listOf(1f, 1.5f)) {
            test("delete keeps Cancel focused and exact confirmation dismissible ${width}x$height font=$fontScale") { authScene { ports, child ->
                child.requestLogout("cred-1", "Primary")
                val expected = assertNotNull(child.state.value.confirmation)
                val scene = OffscreenScene.create(width = width, height = height) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        val renderer = rememberComposeSettingsRootRenderer()
                        AuthenticationLogoutHost(child) { title, dismiss, content ->
                            renderer.Modal(SettingsModalFrame.Providers, title, dismiss, content)
                        }
                    }
                }
                try {
                    scene.settle { scene.hasText("Cancel") && scene.text("Cancel").boundsInWindow.height > 0 && scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.Focused) == true &&
                            it.children.any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Cancel" } == true }
                    } }
                    assertSame(expected, child.state.value.confirmation)
                    val cancelBounds = scene.text("Cancel").boundsInWindow
                    assertTrue(cancelBounds.height > 0 && cancelBounds.bottom <= height,
                        "Focused Cancel must be visible: $cancelBounds in ${width}x$height; scroll=" +
                            scene.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }.map { it.value() to it.maxValue() })
                    scene.key(Key.Enter)
                    scene.settle { child.state.value.confirmation == null && !scene.hasText("Delete OpenAI credential") }
                    assertTrue(ports.removed.isEmpty())
                    child.requestLogout("cred-1", "Primary")
                    scene.settle { scene.hasText("Delete OpenAI credential") }
                    assertNotSame(expected, child.state.value.confirmation)
                    scene.escape()
                    scene.settle { child.state.value.confirmation == null }
                    assertTrue(ports.removed.isEmpty())
                    assertFalse(child.state.value.closed)
                    scene.frame()
                } finally { scene.close() }
            } }
        }
    }

    val reasons = listOf(
        OpenAiAuthState.Unavailable.NotLoaded to "Authentication credentials have not been loaded yet.",
        OpenAiAuthState.Unavailable.NotSelected to "No active OpenAI credential is selected.",
        OpenAiAuthState.Unavailable.CredentialsNotFound to "The selected credential could not be found.",
        OpenAiAuthState.Unavailable.UnsupportedAuthMode to "The selected credentials use an unsupported authentication mode.",
        OpenAiAuthState.Unavailable.InvalidCredentials to "The selected credentials are malformed or incomplete.",
        OpenAiAuthState.Unavailable.CredentialSourceUnavailable to "The selected credential source could not be read.",
        OpenAiAuthState.Unavailable.RefreshFailed to "Refreshing the selected credentials failed; try re-logging in.",
        OpenAiAuthState.Unavailable.UnexpectedFailure to "Authentication failed because of an unexpected internal error.",
    )
    for ((reason, expected) in reasons) {
        test("shared unavailable authentication $reason") { offscreenTest {
            var adds = 0
            val scene = OffscreenScene.create {
                AuthenticationSettingsBody(
                    state = AuthenticationSettingsState(null, emptyList(), SettingsAuthenticationState.Unavailable(reason)),
                    renderer = rememberComposeSettingsRenderer(),
                    onAddCredential = { adds++ },
                    onRelogin = {},
                    onRenameCredential = { _, _ -> },
                    onSelectCredential = {},
                    onRequestDelete = { _, _ -> },
                    onDismissFailure = {},
                ) { UiText("selector") }
            }
            try {
                scene.settle { scene.hasText("Authentication unavailable: $expected") }
                assertFalse(scene.hasText("Delete"))
                scene.click("Add credential")
                assertEquals(1, adds)
                scene.frame()
            } finally { scene.close() }
        } }
    }

    for ((auth, expected) in listOf(
        SettingsAuthenticationState.Authenticated(email = "safe@example.test", accountId = "hidden", planType = OpenAiSubscriptionPlan.Pro)
            to "Signed in as safe@example.test Plan: pro",
        SettingsAuthenticationState.Authenticated(accountId = "safe-account") to "Signed in as account safe-account",
        SettingsAuthenticationState.Authenticated() to "Signed in",
    )) {
        test("shared safe identity $expected") { offscreenTest {
            val relogins = mutableListOf<String>()
            val deletes = mutableListOf<Pair<String, String>>()
            val cred = testWebCredential("cred-1", "Work")
            val scene = OffscreenScene.create {
                AuthenticationSettingsBody(
                    state = AuthenticationSettingsState(cred.id, listOf(cred), auth),
                    renderer = rememberComposeSettingsRenderer(),
                    onAddCredential = {},
                    onRelogin = { relogins += it },
                    onRenameCredential = { _, _ -> },
                    onSelectCredential = {},
                    onRequestDelete = { id, label -> deletes += id to label },
                    onDismissFailure = {},
                ) { UiText("selector") }
            }
            try {
                scene.settle { scene.hasText(expected) }
                assertFalse(scene.hasText("hidden"))
                scene.click("Re-login")
                scene.click("Delete")
                assertEquals(listOf("cred-1"), relogins)
                assertEquals(listOf("cred-1" to "Work"), deletes)
            } finally { scene.close() }
        } }
    }

    test("SigningOut controls are disabled and local failure acknowledges once without duplicate banner") { offscreenTest {
        val cred = testWebCredential("cred-1", "Work")
        val state = MutableStateFlow(AuthenticationSettingsState(
            activeCredentialId = cred.id,
            credentials = listOf(cred),
            authentication = SettingsAuthenticationState.Authenticated(),
            operation = SettingsAuthenticationOperationState.SigningOut,
        ))
        var calls = 0
        var dismissals = 0
        val scene = OffscreenScene.create {
            val value = state.collectAsState().value
            AuthenticationSettingsBody(
                state = value,
                renderer = rememberComposeSettingsRenderer(),
                onAddCredential = { calls++ },
                onRelogin = { calls++ },
                onRenameCredential = { _, _ -> calls++ },
                onSelectCredential = { calls++ },
                onRequestDelete = { _, _ -> calls++ },
                onDismissFailure = { dismissals++ },
            ) { enabled ->
                assertEquals(value.operation != SettingsAuthenticationOperationState.SigningOut, enabled)
            }
        }
        try {
            scene.settle { scene.hasText("Deleting credential…") }
            scene.click("Re-login")
            scene.click("Delete")
            assertEquals(0, calls)
            state.value = state.value.copy(
                operation = SettingsAuthenticationOperationState.Failed(
                    SettingsAuthenticationOperation.Logout, "Backend credential store is unavailable",
                ),
                operationFailure = true,
            )
            scene.settle { scene.hasText("Backend credential store is unavailable") }
            assertFalse(scene.hasText("A settings operation failed."))
            scene.click("Dismiss")
            assertEquals(1, dismissals)
        } finally { scene.close() }
    } }

    test("real authentication page emits select, add, and relogin intents orthogonally") { authScene { ports, child ->
        val scene = OffscreenScene.create { AuthenticationSettingsPage(child, rememberComposeSettingsRenderer()) }
        try {
            scene.settle { scene.hasText("Primary (Active)") }
            scene.click("Use")
            scene.settle { ports.selectedWrites == listOf<String?>("cred-2") }
            assertEquals("cred-1", ports.activeCredentialId.value)
            scene.click("Add credential")
            scene.click("Re-login")
            assertEquals(
                listOf(OpenAiOAuthTarget.CreateNew(null), OpenAiOAuthTarget.Relogin("cred-1")),
                ports.loginTargets,
            )
            assertTrue(ports.removed.isEmpty())
        } finally { scene.close() }
        assertFalse(child.state.value.closed)
    } }

    test("confirmation keeps exact target credential identity then admits captured delete") { authScene { ports, child ->
        child.requestLogout("cred-1", "Primary")
        val expected = assertNotNull(child.state.value.confirmation)
        var staleDismiss: (() -> Unit)? = null
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSettingsRootRenderer()
            AuthenticationLogoutHost(child) { title, dismiss, content ->
                staleDismiss = dismiss
                renderer.Modal(SettingsModalFrame.Providers, title, dismiss, content)
            }
        }
        try {
            scene.settle { scene.hasText("Delete saved OpenAI credential \"Primary\" from Postgres?") }
            val oldDismiss = assertNotNull(staleDismiss)
            ports.activeCredentialId.value = "cred-2"
            assertSame(expected, child.state.value.confirmation)
            scene.click("Delete")
            scene.settle { ports.removed.size == 1 && !scene.hasText("Delete OpenAI credential") }
            assertEquals(listOf("cred-1"), ports.removed)
            assertIs<SettingsAuthenticationState.Authenticated>(ports.authentication.value)
            child.confirmLogout(expected)
            assertEquals(1, ports.removed.size)
            child.requestLogout("cred-2", "Secondary")
            val replacement = assertNotNull(child.state.value.confirmation)
            assertNotSame(expected, replacement)
            scene.settle { scene.hasText("Delete saved OpenAI credential \"Secondary\" from Postgres?") }
            oldDismiss()
            assertSame(replacement, child.state.value.confirmation)
            scene.click("Cancel")
            scene.settle { !scene.hasText("Delete OpenAI credential") }
            assertNull(child.state.value.confirmation)
            assertEquals(1, ports.removed.size)
        } finally { scene.close() }
    } }

    test("multi-action Add and credential items keep wide single-line labels across widths") { authScene { _, child ->
        for (width in listOf(960, 620)) {
            val scene = OffscreenScene.create(width = width, height = 700) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                        AuthenticationSettingsPage(child, rememberComposeSettingsRenderer(), loginAvailable = true)
                    }
                }
            }
            fun textBounds(expected: String) = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.Text)?.any { annotated -> annotated.text == expected } == true
            }.boundsInWindow
            try {
                scene.settle {
                    scene.hasText("Add OpenAI credential") &&
                        scene.hasText("Primary (Active)") &&
                        scene.hasText("Secondary")
                }
                for (label in listOf("Add OpenAI credential", "Primary (Active)", "Secondary")) {
                    val bounds = textBounds(label)
                    assertTrue(bounds.width > 120f, "Expected wide horizontal label for '$label' at width=$width, got $bounds")
                    assertTrue(bounds.height < 40f, "Expected single-line height for '$label' at width=$width, got $bounds")
                }
            } finally { scene.close() }
        }
    } }
}

private fun testWebCredential(id: String, label: String): CloudOpenAiCredentialSummary {
    val now = Instant.fromEpochSeconds(1_700_000_000)
    return CloudOpenAiCredentialSummary(
        id = id,
        label = label,
        authMode = "chatgpt",
        email = "$id@example.test",
        planType = OpenAiSubscriptionPlan.Plus,
        status = CloudOpenAiCredentialStatus.Active,
        lastRefreshAt = now,
        updatedAt = now,
    )
}

private suspend fun authScene(block: suspend (AuthPorts, AuthenticationSettingsViewModel) -> Unit) = offscreenTest {
    val ports = AuthPorts()
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createAuthenticationSettingsViewModel(ports, owner)
    try { block(ports, child) } finally { child.close(); owner.coroutineContext.job.cancelAndJoin() }
}

internal class AuthPorts : AuthenticationSettingsDependencies {
    override val activeCredentialId = MutableStateFlow<String?>("cred-1")
    override val credentials = MutableStateFlow(
        listOf(testWebCredential("cred-1", "Primary"), testWebCredential("cred-2", "Secondary")),
    )
    override val authentication = MutableStateFlow<SettingsAuthenticationState>(SettingsAuthenticationState.Authenticated())
    override val operationFailure = MutableStateFlow(false)
    val selectedWrites = mutableListOf<String?>()
    val renames = mutableListOf<Pair<String, String>>()
    val removed = mutableListOf<String>()
    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    var dismissals = 0

    override fun selectCredential(credentialId: String?): Boolean {
        selectedWrites += credentialId
        return true
    }

    override suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary {
        renames += id to label
        return testWebCredential(id, label)
    }

    override suspend fun remove(credentialId: String) {
        removed += credentialId
    }

    override fun openLogin(target: OpenAiOAuthTarget) {
        loginTargets += target
    }

    override fun reportFailure(failure: Throwable) {
        throw AssertionError("Unexpected command failure", failure)
    }

    override fun dismissFailure() {
        dismissals++
        operationFailure.value = false
    }
}
