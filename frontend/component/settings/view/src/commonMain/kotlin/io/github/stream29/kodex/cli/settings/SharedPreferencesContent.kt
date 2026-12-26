package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesPage
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesState
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.activeFailureBannerScope
import io.github.stream29.kodex.app.settings.contract.directoryError
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch

@Composable
public actual fun SharedPreferencesContent(
    viewModel: SharedPreferencesViewModel,
    scope: SettingsScope,
    editable: Boolean,
    renderer: SettingsRenderer,
) {
    key(viewModel, scope, editable) {
        val state by viewModel.state.collectAsState()
        val bannerScope = viewModel.activeFailureBannerScope?.collectAsState()?.value
        val page = state.pages[scope] ?: return@key
        val enabled = editable && !state.saving
        UiColumn {
            val showBannerRefresh = bannerScope == scope
            state.error?.let { error ->
                UiProse(error, UiTextRole.Error)
            }
            if (state.error != null || showBannerRefresh) {
                renderer.Action("Refresh", viewModel::refresh, !state.saving, false, UiActionRole.Secondary)
            }
            if (editable && scope == SettingsScope.User && page.layer.patch != SharedSettingsPatch()) {
                UiActions {
                    renderer.Action("Reset all", { viewModel.resetOverrides(page) }, enabled, false, UiActionRole.Secondary)
                }
            }
            for ((title, fields) in page.sections) {
                renderer.Section(title) {
                    for (field in fields) {
                        val dotIndex = field.key.indexOf('.')
                        val parentSelectedKey = if (dotIndex < 0) null else {
                            val parentKey = field.key.substring(0, dotIndex)
                            fields.firstOrNull { it.key == parentKey }?.selectedKey
                        }
                        key(field.key, parentSelectedKey) {
                            renderer.Choice(
                                fieldKey = "shared:${scope.name}:${field.key}",
                                label = field.label,
                                options = field.options.map { UiChoiceOption(it.key, it.label, it.enabled) },
                                selectedKey = field.selectedKey,
                                onSelect = { if (enabled) viewModel.select(page, field.key, it) },
                                enabled = enabled,
                                supportingText = null,
                            )
                        }
                    }
                }
            }
            SharedDirectories(viewModel, page, state, editable, renderer)
        }
    }
}

@Composable
private fun SharedDirectories(
    viewModel: SharedPreferencesViewModel,
    page: SharedPreferencesPage,
    state: SharedPreferencesState,
    editable: Boolean,
    renderer: SettingsRenderer,
) {
    val layer = page.layer
    val personal = layer.scope == SettingsScope.User
    val enabled = editable && !state.saving
    if (personal) renderer.Section("Inherited context directories") {
        if (page.inheritedDirectories.isEmpty()) UiText("None", UiTextRole.Supporting)
        for (path in page.inheritedDirectories) key(path) {
            val accepted = path !in layer.rejected
            renderer.Toggle(
                label = path, checked = accepted, enabled = enabled,
                supportingText = if (accepted) "Accepted" else "Rejected",
                onChange = { if (enabled) viewModel.acceptDirectory(page, path, it) },
            )
        }
    }
    val draft = state.drafts[layer.scope]
    renderer.SectionHeader(if (personal) "Custom context directories" else "Context directories") {
        if (editable && draft == null) renderer.Action(
            "Add directory", { viewModel.editDirectory(layer.scope, "") }, enabled, false, UiActionRole.Secondary,
        )
    }
    if (layer.directories.isEmpty() && draft == null) UiText("None", UiTextRole.Supporting)
    for (path in layer.directories) key(path) {
        if (!editable) UiText(path) else renderer.Item(path, null, enabled) {
            renderer.Action("Remove", { viewModel.removeDirectory(page, path) }, enabled, false, UiActionRole.Destructive)
        }
    }
    if (editable && draft != null) {
        var attemptedDraft by remember(layer.directories) { mutableStateOf<String?>(null) }
        if (attemptedDraft != null && attemptedDraft != draft) {
            SideEffect {
                if (viewModel.state.value.drafts[layer.scope] != attemptedDraft) {
                    attemptedDraft = null
                }
            }
        }
        val localError = if (attemptedDraft == draft) {
            remember(draft, layer.directories) { layer.directoryError(draft) }
        } else null
        val add = {
            if (enabled) {
                val current = viewModel.state.value
                val currentDraft = current.drafts[layer.scope]
                if (!current.closed && !current.saving && current.pages[layer.scope] == page && !currentDraft.isNullOrBlank()) {
                    attemptedDraft = currentDraft
                }
                viewModel.addDirectory(page)
            }
        }
        val updateDraft: (String?) -> Unit = { next ->
            val before = viewModel.state.value.drafts[layer.scope]
            viewModel.editDirectory(layer.scope, next)
            if (viewModel.state.value.drafts[layer.scope] != before) {
                attemptedDraft = null
            }
        }
        renderer.TextField(
            token = layer.scope, label = "Directory path", value = draft, autoFocus = true, enabled = enabled,
            onSubmit = add, onChange = { updateDraft(it) },
        )
        localError?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            renderer.Action("Cancel", { updateDraft(null) }, enabled, false, UiActionRole.Normal)
            renderer.Action("Add", add, enabled && draft.isNotBlank(), false, UiActionRole.Primary)
        }
    }
}
