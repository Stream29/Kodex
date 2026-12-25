package io.github.stream29.kodex.cli.sessiontabbar

import androidx.compose.runtime.*
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.terminalDiagnosticText
import io.github.stream29.kodex.cli.settings.LocalClientSignOutAction
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

private fun String.accountLine(): String = terminalDiagnosticText().replace('\n', '␊')
private val SettingsIdentity.userLabel get() = displayName.ifBlank { userId.value }.accountLine()
private val SettingsIdentity.tenantLabel get() = tenantName.ifBlank { tenantId.value }.accountLine()

internal fun SettingsIdentity.accountLabel(columns: Int): String {
    val user = userLabel
    val tenant = tenantLabel
    val roleLabel = "(${role.name})"
    val labelWidth = (columns - buttonWidth(" ▾")).coerceAtLeast(0)
    val namesWidth = labelWidth - roleLabel.terminalCellWidth() - 2
    if (namesWidth < 4) return user.ellipsizeToTerminalWidth(labelWidth)
    val userWidth = maxOf(namesWidth / 2, namesWidth - tenant.terminalCellWidth())
    val shortUser = user.ellipsizeToTerminalWidth(userWidth)
    val shortTenant = tenant.ellipsizeToTerminalWidth(namesWidth - shortUser.terminalCellWidth())
    return "$shortUser $shortTenant $roleLabel"
}

@Composable
public actual fun BoxScope.MosaicAccountMenu(
    identity: SettingsIdentity,
    dropdown: TuiDropdownState,
    onOpenSettings: (SettingsScope) -> Unit,
) {
    val signOut = LocalClientSignOutAction.current
    val confirm = signOut?.confirm
    val state = signOut?.state?.collectAsState()?.value
    val pending = state?.pending == true
    var confirming by remember(dropdown, signOut) { mutableStateOf(false) }
    TuiDropdownMenu(dropdown) {
        TuiPopupMenuItem("identity", {}, enabled = false) {
            Column {
                val user = identity.userLabel
                Text(user)
                if (user != identity.userId.value) Text(identity.userId.value)
                Text("${identity.tenantLabel} (${identity.role.name})")
            }
        }
        TuiPopupMenuItem(SettingsScope.User, { onOpenSettings(SettingsScope.User) }) { Text("User settings") }
        TuiPopupMenuItem(SettingsScope.Tenant, { onOpenSettings(SettingsScope.Tenant) }) { Text("Tenant settings") }
        if (confirm != null) {
            TuiPopupMenuItem("sign-out", { confirming = true }, enabled = !pending) {
                Text(if (pending) "Signing out…" else "Sign out", color = TuiTheme.colorScheme.error)
            }
        } else if (signOut != null) {
            TuiPopupMenuItem("sign-out-notice", {}, enabled = false) { Text(signOut.notice) }
        }
    }
    if (!confirming || confirm == null) return
    val dismiss = { if (!pending) confirming = false }
    SettingsModalDialogFrame(
        title = "Sign out of this device?",
        maximumWidth = 60,
        onDismiss = dismiss,
        footer = {
            UiActions {
                UiAction("Cancel", onClick = dismiss, enabled = !pending, autoFocus = true)
                UiAction(
                    if (pending) "Signing out…" else "Sign out", onClick = confirm,
                    enabled = !pending, role = UiActionRole.Destructive,
                )
            }
        },
    ) {
        UiText(
            "This ends the current TUI workspace and clears its saved local login. " +
                "The CLI also needs to sign in again when using this configuration. " +
                "The daemon, running tasks, other clients, and server access are not affected.",
        )
        state?.error?.let { UiText(it, UiTextRole.Error) }
    }
}
