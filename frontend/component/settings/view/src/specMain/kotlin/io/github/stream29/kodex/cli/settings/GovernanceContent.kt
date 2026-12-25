package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.GovernanceViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind

@Composable
public expect fun ProfileIdentityContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
): Unit

@Composable
public expect fun TenantMembersContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
    access: AccessSettingsRenderer,
    backendUrl: String?,
): Unit

@Composable
public expect fun NotificationHooksContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
    kind: UserNotificationHookKind,
): Unit
