package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind

@Composable
public actual fun NotificationHooksContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
    kind: UserNotificationHookKind,
) {
    val page = viewModel.hooks(kind)
    page.Mounted(identity) { state ->
        val environments by viewModel.environments.collectAsState()
        val options = remember(environments, identity) {
            val caller = UserContext(identity.userId, identity.tenantId, identity.role)
            environments.filter { it.isHookTarget(caller) }
                .map { UiChoiceOption(it.environmentId.value, it.settingsDisplayLabel()) }
        }
        val title = when (kind) {
            UserNotificationHookKind.Notification -> "Notification hooks"
            UserNotificationHookKind.TuiLocalError -> "TUI local error hooks"
        }
        val hooks = state.data
        val draft = state.draft
        renderer.SectionHeader(title) {
            if (draft == null) UiActions {
                UiAction("Refresh", page::refresh, !state.busy)
                UiAction("Add hook", { page.begin(state.token, HookDraft(kind)) }, hooks != null && !state.busy, role = UiActionRole.Secondary)
            }
        }
        if (kind == UserNotificationHookKind.Notification) {
            UiText("Hooks receive all notifications. Filter events in your script.", UiTextRole.Supporting)
        }
        when (draft) {
            is HookDraft -> key(state.token) { page.HookEditor(state, draft, renderer, options) }
            is HookEdit.Delete -> {
                UiText("Delete hook '${draft.hook.name}'?")
                page.EditorActions(state, "Delete", destructive = true)
            }
            null -> {
                if (hooks == null) return@Mounted
                if (hooks.isEmpty()) UiText("No hooks configured.", UiTextRole.Supporting)
                val labels = remember(options) { options.associate { it.key to it.label } }
                hooks.forEach { hook ->
                    key(hook.hookId) {
                        val environment = labels[hook.environmentId]
                        val summary = environment ?: "Environment unavailable"
                        renderer.Item(hook.name, "$summary: ${hook.command}", true) {
                            UiActions {
                                renderer.InlineToggle(
                                    "Enabled", "Enable ${hook.name}", hook.enabled,
                                    { enabled ->
                                        page.begin(state.token, HookDraft(kind, hook, enabled = enabled), submitImmediately = true)
                                    },
                                    !state.busy && environment != null,
                                )
                                UiAction("Edit", { page.begin(state.token, HookDraft(kind, hook)) }, !state.busy)
                                UiAction(
                                    "Delete", { page.begin(state.token, HookEdit.Delete(hook)) },
                                    !state.busy, role = UiActionRole.Destructive,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GovernancePage<List<UserNotificationHook>, HookEdit>.HookEditor(
    state: GovernanceState<List<UserNotificationHook>, HookEdit>,
    draft: HookDraft,
    renderer: SettingsRenderer,
    options: List<UiChoiceOption>,
) {
    val token = state.token
    fun update(change: (HookDraft) -> HookDraft) = edit(token) { change(it as HookDraft) }
    val bound = options.any { it.key == draft.environmentId }
    val duplicate = state.data.orEmpty().any { it.hookId != draft.original?.hookId && it.name == draft.name.trim() }
    val valid = bound && !duplicate && draft.name.isNotBlank() && draft.command.isNotBlank()
    renderer.TextField(token, "Name", draft.name, true, !state.busy, {}) { name -> update { it.copy(name = name) } }
    if (duplicate) UiText("A hook with this name already exists.", UiTextRole.Error)
    renderer.Choice(
        fieldKey = "hook-environment:${draft.kind}", label = "Target environment", options = options,
        selectedKey = when {
            bound -> draft.environmentId
            draft.environmentId.isEmpty() -> "Select an environment"
            else -> "Environment unavailable"
        },
        onSelect = { id -> update { it.copy(environmentId = id) } },
        enabled = !state.busy && options.isNotEmpty(),
        supportingText = if (options.isEmpty()) "Connect an environment in Resources first." else null,
    )
    renderer.TextField(token, "Command", draft.command, false, !state.busy, { if (valid) submit(token) }) { command ->
        update { it.copy(command = command) }
    }
    renderer.Toggle("Enabled", draft.enabled, { enabled -> update { it.copy(enabled = enabled) } }, !state.busy, null)
    EditorActions(state, valid = valid)
}
