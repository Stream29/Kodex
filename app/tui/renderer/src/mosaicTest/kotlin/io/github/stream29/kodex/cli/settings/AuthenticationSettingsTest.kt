@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsState
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.authenticationsettings.AuthenticationSettingsBody
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val authenticationSettingsTest by testSuite {
    val now = Instant.fromEpochSeconds(1_700_000_000)

    test("authenticatedAccountRendersSafeSummary") {
        val creds = listOf(
            CloudOpenAiCredentialSummary(
                id = "cred-1",
                label = "Work",
                authMode = "chatgpt",
                accountId = "account-id",
                email = "person@example.com",
                planType = OpenAiSubscriptionPlan.Pro,
                status = CloudOpenAiCredentialStatus.Active,
                lastRefreshAt = now,
                updatedAt = now,
            ),
        )
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(100)) {
                        RenderAuthenticationBody(
                            AuthenticationSettingsState(
                                activeCredentialId = "cred-1",
                                credentials = creds,
                                authentication = SettingsAuthenticationState.Authenticated(
                                    accountId = "account-id",
                                    planType = OpenAiSubscriptionPlan.Pro,
                                    email = "person@example.com",
                                ),
                            ),
                        )
                    }
                }
            }

            assertTrue("Signed in as person@example.com" in snapshot, snapshot)
            assertTrue("Plan: pro" in snapshot, snapshot)
            assertFalse("account-id" in snapshot, snapshot)
            assertTrue("Work (Active)" in snapshot, snapshot)
            assertTrue("[Add credential]" in snapshot, snapshot)
            assertTrue("[Rename]" in snapshot, snapshot)
            assertTrue("[Re-login]" in snapshot, snapshot)
            assertTrue("[Delete]" in snapshot, snapshot)
        }
    }

    test("unavailableAuthenticationRendersTypedReason") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(100)) {
                        RenderAuthenticationBody(
                            AuthenticationSettingsState(
                                activeCredentialId = null,
                                credentials = emptyList(),
                                authentication = SettingsAuthenticationState.Unavailable(
                                    OpenAiAuthState.Unavailable.CredentialsNotFound,
                                ),
                            ),
                        )
                    }
                }
            }

            assertTrue("Authentication unavailable" in snapshot, snapshot)
            assertTrue("could not be found" in snapshot, snapshot)
            assertTrue("[Add credential]" in snapshot, snapshot)
            assertFalse("[Delete]" in snapshot, snapshot)
        }
    }

    test("notSelectedAndRefreshFailedRenderDistinctMessages") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(100)) {
                        RenderAuthenticationBody(
                            AuthenticationSettingsState(
                                activeCredentialId = null,
                                credentials = listOf(
                                    CloudOpenAiCredentialSummary(
                                        id = "cred-failed",
                                        label = "Expired",
                                        authMode = "chatgpt",
                                        email = "expired@example.com",
                                        status = CloudOpenAiCredentialStatus.RefreshFailed,
                                        lastError = "token revoked",
                                        lastRefreshAt = now,
                                        updatedAt = now,
                                    ),
                                ),
                                authentication = SettingsAuthenticationState.Unavailable(
                                    OpenAiAuthState.Unavailable.RefreshFailed,
                                ),
                            ),
                        )
                    }
                }
            }

            assertTrue("Refreshing the selected credentials failed" in snapshot, snapshot)
            assertTrue("Expired" in snapshot, snapshot)
            assertTrue("Refresh failed: token revoked" in snapshot, snapshot)
            assertTrue("[Use]" in snapshot, snapshot)
            assertTrue("[Re-login]" in snapshot, snapshot)
        }
    }
}

@Composable
private fun RenderAuthenticationBody(state: AuthenticationSettingsState) {
    val dropdown = rememberTuiDropdownState()
    val renderer = remember { MosaicSettingsRenderer() }
    AuthenticationSettingsBody(
        state = state,
        renderer = renderer,
        onAddCredential = {},
        onRelogin = {},
        onRenameCredential = { _, _ -> },
        onSelectCredential = {},
        onRequestDelete = { _, _ -> },
        onDismissFailure = {},
    ) { enabled ->
        Row {
            Text("Active credential: ")
            TuiDropdownTrigger(dropdown, state.activeCredentialId ?: "None", enabled = enabled, autoFocus = true)
        }
    }
}
