package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText

@Composable
internal fun WorkspaceAccountMenu(
    identity: SettingsIdentity,
    signOut: BrowserSignOutAction?,
    onOpenSettings: (SettingsScope) -> Unit,
    modifier: Modifier,
) {
    val user = identity.displayName.ifBlank { identity.userId.value }
    val tenant = identity.tenantName.ifBlank { identity.tenantId.value }
    val role = identity.role.name
    var expanded by remember(identity.userId, identity.tenantId, identity.role) { mutableStateOf(false) }
    val restore = LocalSettingsEntryFocus.current
    val entry = remember { SettingsEntryFocus.Entry() }
    DisposableEffect(entry) { onDispose { entry.placed = false } }
    fun open(scope: SettingsScope) {
        expanded = false
        if (restore == null) onOpenSettings(scope) else restore.invokeFrom(entry) { onOpenSettings(scope) }
    }
    val colors = MaterialTheme.colorScheme
    Box(modifier) {
        CompactTextButton(
            onClick = { expanded = true },
            modifier = Modifier.sceneFocusAnchor().focusRequester(entry.requester).onGloballyPositioned {
                entry.placed = it.isAttached && it.size.width > 0 && it.size.height > 0
            }.semantics { contentDescription = "Account menu: $user, $tenant ($role)" },
            colors = ButtonDefaults.textButtonColors(containerColor = colors.surfaceContainerHigh),
        ) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(tenant, color = colors.onSurface, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(user, Modifier.weight(1f, fill = false), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(role, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
            Icon(ToolWindowIcon.ChevronDown.vector, contentDescription = null, modifier = Modifier.size(16.dp))
        }
        EditorDropdownMenu(expanded, { expanded = false }, Modifier.widthIn(max = 320.dp)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(user, style = MaterialTheme.typography.titleSmall)
                if (user != identity.userId.value) Text(identity.userId.value, style = MaterialTheme.typography.bodySmall)
                Text("$tenant ($role)", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            HorizontalDivider()
            val shape = MaterialTheme.shapes.extraSmall
            DropdownMenuItem(
                text = { Text("User settings") }, onClick = { open(SettingsScope.User) },
                modifier = Modifier.sceneFocusAnchor(expanded).kodexFocusRing(shape),
            )
            DropdownMenuItem(
                text = { Text("Tenant settings") }, onClick = { open(SettingsScope.Tenant) },
                modifier = Modifier.kodexFocusRing(shape),
            )
            if (signOut != null) {
                HorizontalDivider()
                signOut.failure?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = colors.error) }
                DropdownMenuItem(
                    text = { Text(if (signOut.pending) "Signing out…" else "Sign out") },
                    modifier = Modifier.kodexFocusRing(shape, !signOut.pending),
                    colors = MenuDefaults.itemColors(textColor = colors.error),
                    enabled = !signOut.pending,
                    onClick = { expanded = false; signOut.request() },
                )
            }
        }
    }
}

@Composable
internal fun BrowserSignOutConfirmation(signOut: BrowserSignOutAction) {
    val message = signOut.confirmationMessage ?: return
    val dismiss: () -> Unit = { if (!signOut.pending) signOut.dismissConfirmation?.invoke() }
    ApplicationDialog("Sign out with unsent drafts?", dismiss) {
        UiText(message)
        UiActions {
            UiAction("Cancel", onClick = dismiss, enabled = !signOut.pending, autoFocus = true)
            UiAction(
                label = if (signOut.pending) "Signing out…" else "Sign out",
                onClick = { signOut.confirm?.invoke() },
                enabled = !signOut.pending && signOut.confirm != null,
                role = UiActionRole.Destructive,
            )
        }
    }
}
