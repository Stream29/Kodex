package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind

internal class HookTargets(val options: List<UiChoiceOption>) {
    val labels: Map<String, String> = options.associate { it.key to it.label }
}

@Composable
internal fun rememberHookTargets(
    viewModel: GovernanceViewModel,
    caller: UserContext,
): HookTargets = key(viewModel.environments, caller) {
    val environments = viewModel.environments.collectAsState()
    val options by remember {
        derivedStateOf(structuralEqualityPolicy<List<UiChoiceOption>>()) {
            environments.value.mapNotNull { environment ->
                if (environment.isHookTarget(caller)) {
                    UiChoiceOption(environment.environmentId.value, environment.settingsDisplayLabel())
                } else {
                    null
                }
            }
        }
    }
    remember(options) { HookTargets(options) }
}

@Composable
internal fun NotificationHooksContent(
    viewModel: GovernanceViewModel,
    targets: HookTargets?,
    renderer: SettingsRenderer,
    kind: UserNotificationHookKind,
    state: GovernanceState<List<UserNotificationHook>, HookEdit>,
) {
    val page = viewModel.hooks(kind)
    GovernanceBody(state) {
        val title = when (kind) {
            UserNotificationHookKind.Notification -> "Notification hooks"
            UserNotificationHookKind.TuiLocalError -> "TUI local error hooks"
        }
        val hooks = state.data
        val draft = state.draft
        renderer.SectionHeader(title) {
            UiActions {
                UiAction("Refresh", page::refresh, !state.busy)
                UiAction("Add hook", { page.begin(state.token, HookDraft(kind)) }, hooks != null && !state.busy, role = UiActionRole.Secondary)
            }
        }
        if (kind == UserNotificationHookKind.Notification) {
            UiText("Hooks receive all notifications. Filter events in your script.", UiTextRole.Supporting)
        }
        if (hooks == null) return@GovernanceBody
        val labels = checkNotNull(targets).labels
        if (hooks.isEmpty()) UiText("No hooks configured.", UiTextRole.Supporting)
        val enabled = !state.busy && draft == null
        for (hook in hooks) key(hook.hookId) {
            val environment = labels[hook.environmentId]
            val summary = environment ?: "Environment unavailable"
            renderer.Item(hook.name, "$summary: ${hook.command}", true) {
                UiActions {
                    renderer.InlineToggle(
                        "Enabled", "Enable ${hook.name}", hook.enabled,
                        { page.begin(state.token, HookEdit.Toggle(hook, it), submitImmediately = true) },
                        enabled && environment != null,
                    )
                    UiAction("Edit", { page.begin(state.token, HookDraft(kind, hook)) }, enabled)
                    UiAction("Delete", { page.begin(state.token, HookEdit.Delete(hook)) }, enabled, role = UiActionRole.Destructive)
                }
            }
        }
    }
}

@Composable
internal fun HookDialog(
    root: SettingsRootRenderer, viewModel: GovernanceViewModel, targets: HookTargets?,
    kind: UserNotificationHookKind, state: GovernanceState<List<UserNotificationHook>, HookEdit>,
) {
    val page = viewModel.hooks(kind)
    when (val draft = state.draft) {
        is HookDraft -> page.EditorModal(root, state, if (draft.original == null) "Add hook" else "Edit hook") {
            page.HookEditor(state, draft, root.fields.preferences, checkNotNull(targets))
        }
        is HookEdit.Delete -> page.EditorModal(root, state, "Delete hook") {
            UiText("Delete hook '${draft.hook.name}'?")
            page.EditorActions(state, "Delete", destructive = true)
        }
        is HookEdit.Toggle, null -> Unit
    }
}

@Composable
private fun HookPage.HookEditor(
    state: GovernanceState<List<UserNotificationHook>, HookEdit>,
    draft: HookDraft,
    renderer: SettingsRenderer,
    targets: HookTargets,
) {
    val token = state.token
    fun update(change: (HookDraft) -> HookDraft) = edit(token) { change(it as HookDraft) }
    val options = targets.options
    val bound = targets.labels.containsKey(draft.environmentId)
    val hooks = state.data
    val original = draft.original
    val originalId = original?.hookId
    val name = draft.name
    val check = draft.check
    val duplicate = remember(hooks, originalId, name) {
        val trimmedName = name.trim()
        hooks.orEmpty().any { it.hookId != originalId && it.name == trimmedName }
    }
    val matchedHook = if (check?.refreshed == true) {
        val submittedName = check.submittedName
        remember(hooks, original, submittedName) {
            if (original != null) hooks?.firstOrNull { it.hookId == original.hookId }
            else hooks?.firstOrNull { it.name == submittedName }
        }
    } else null
    val baselineMismatch = check?.refreshed == true && original != null && matchedHook != original
    val valid = bound && !duplicate && !baselineMismatch && draft.name.isNotBlank() && draft.command.isNotBlank()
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
    if (baselineMismatch) {
        UiProse(
            "This hook changed or was removed in the latest snapshot. Close this dialog and reopen it from the list.",
            UiTextRole.Error,
        )
    }
    if (check != null) {
        UiProse(
            "Refresh checks only the latest unconfirmed save. Earlier requests may still apply; saving again sends a new request.",
            UiTextRole.Supporting,
        )
    }
    EditorActions(state, valid = valid)
    if (check != null) {
        UiActions {
            UiAction("Refresh", { refreshDraft(token) }, enabled = !state.busy)
        }
        if (check.refreshed) {
            UiText("Last successful snapshot (not a write receipt):", UiTextRole.Supporting)
            if (matchedHook == null) {
                val missing = if (original != null) {
                    "No hook with ID '${original.hookId}' was found in this snapshot."
                } else {
                    "No hook named '${check.submittedName}' was found in this snapshot."
                }
                UiProse(missing, UiTextRole.Supporting)
            } else {
                val environment = targets.labels[matchedHook.environmentId] ?: "Environment unavailable"
                UiProse("Name: ${matchedHook.name}", UiTextRole.Supporting)
                UiProse("Enabled: ${if (matchedHook.enabled) "Yes" else "No"}", UiTextRole.Supporting)
                UiProse("Environment: $environment", UiTextRole.Supporting)
                UiCodeBlock(matchedHook.command, UiTextRole.Body)
            }
        }
    }
}
