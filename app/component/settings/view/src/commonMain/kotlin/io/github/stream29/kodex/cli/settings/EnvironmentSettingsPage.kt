package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.time.Instant

@Composable
public actual fun EnvironmentSettingsPage(
    viewModel: EnvironmentSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val environments = viewModel.environments.collectAsState().value
    val revokingIds = viewModel.revokingEnvironmentIds.collectAsState().value
    key(viewModel) {
        EnvironmentSettingsContent(
            environments = environments,
            revokingEnvironmentIds = revokingIds,
            renderer = renderer,
            onRevoke = viewModel::revokeEnvironment,
        )
    }
}

@Composable
public actual fun EnvironmentSettingsContent(
    environments: List<EnvironmentDescriptor>,
    revokingEnvironmentIds: Set<EnvironmentId>,
    renderer: SettingsRenderer,
    onRevoke: (EnvironmentId) -> Unit,
) {
    renderer.Section("Execution environments") {
        if (environments.isEmpty()) {
            UiText("No execution environments available", UiTextRole.Supporting)
        } else {
            environments.forEach { env ->
                key(env.environmentId.value) {
                    val isBuiltInLocal = env.environmentId == BuiltInLocalEnvironmentId ||
                        env.environmentId.value.trim() == BuiltInLocalEnvironmentIdValue
                    val isRevoked = env.status == EnvironmentStatus.Revoked
                    val isRevoking = env.environmentId in revokingEnvironmentIds
                    val displayName = env.displayName.ifBlank { env.environmentId.value }
                    val label = if (isBuiltInLocal || displayName == env.environmentId.value) {
                        "$displayName · ${env.status.settingsLabel()}"
                    } else {
                        "$displayName (${env.environmentId.value}) · ${env.status.settingsLabel()}"
                    }
                    val details = buildList {
                        add(env.osPlatform.settingsLabel())
                        if (env.hostname.isNotBlank()) add(env.hostname)
                        env.lastHeartbeatEpochMillis?.let { epochMillis ->
                            add("Heartbeat: ${Instant.fromEpochMilliseconds(epochMillis)}")
                        }
                    }.joinToString(" · ")
                    renderer.Item(
                        label = label,
                        supportingText = details,
                        enabled = !isRevoked,
                    ) {
                        when {
                            !isBuiltInLocal && !isRevoked -> renderer.Action(
                                label = if (isRevoking) "Revoking…" else "Revoke",
                                onClick = { onRevoke(env.environmentId) },
                                enabled = !isRevoking,
                                autoFocus = false,
                                role = UiActionRole.Destructive,
                            )
                            isBuiltInLocal -> UiText("Built-in", UiTextRole.Supporting)
                            else -> UiText("Revoked", UiTextRole.Supporting)
                        }
                    }
                }
            }
        }
    }
}

private fun EnvironmentStatus.settingsLabel(): String = when (this) {
    EnvironmentStatus.Online -> "Online"
    EnvironmentStatus.Offline -> "Offline"
    EnvironmentStatus.Revoked -> "Revoked"
}

private fun OsPlatform.settingsLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}
