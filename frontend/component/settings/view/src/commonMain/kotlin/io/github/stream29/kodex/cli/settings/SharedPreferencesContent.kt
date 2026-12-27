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
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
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
    root: SettingsRootRenderer,
    switchScope: () -> Unit,
) {
    val renderer = root.fields.preferences
    val personal = scope == SettingsScope.User
    key(viewModel, scope, editable) {
        val state by viewModel.state.collectAsState()
        val bannerScope = viewModel.activeFailureBannerScope?.collectAsState()?.value
        val page = state.pages[scope]
        val enabled = editable && !state.saving
        root.chrome.PageHeader(SettingsSectionId.SharedSettings.settingsLabel(), null) {
            root.chrome.Action(if (personal) "Tenant defaults" else "User overrides", SettingsActionPresentation.Standard,
                UiActionRole.Normal, true, switchScope)
            if (personal && editable && page != null && (page.layer.patch != SharedSettingsPatch() || page.layer.rejected.isNotEmpty())) {
                root.chrome.Action("Reset all", SettingsActionPresentation.Outlined, UiActionRole.Normal, enabled) {
                    viewModel.resetOverrides(page)
                }
            }
        }
        if (!editable) root.chrome.InfoStrip("Only tenant owners or admins can change tenant defaults.", true, null)
        UiColumn {
            val showBannerRefresh = bannerScope == scope
            state.error?.let { error ->
                UiProse(error, UiTextRole.Error)
            }
            if (state.error != null || showBannerRefresh) {
                renderer.Action("Refresh", viewModel::refresh, !state.saving, false, UiActionRole.Secondary)
            }
            if (page == null) return@UiColumn
            for ((title, fields) in page.sections) {
                renderer.Section(title) {
                    for (field in fields) {
                        val dotIndex = field.key.indexOf('.')
                        val parentSelectedKey = if (dotIndex < 0) null else {
                            val parentKey = field.key.substring(0, dotIndex)
                            fields.firstOrNull { it.key == parentKey }?.selectedKey
                        }
                        key(field.key, parentSelectedKey) {
                            root.chrome.SharedChoice(scope, field, enabled) { if (enabled) viewModel.select(page, field.key, it) }
                        }
                    }
                    if (title == "Context") SharedDirectories(viewModel, page, state, editable, root)
                }
            }
        }
    }
}

@Composable
private fun SharedDirectories(
    viewModel: SharedPreferencesViewModel,
    page: SharedPreferencesPage,
    state: SharedPreferencesState,
    editable: Boolean,
    root: SettingsRootRenderer,
) {
    val renderer = root.fields.preferences
    val layer = page.layer
    val personal = layer.scope == SettingsScope.User
    val enabled = editable && !state.saving
    if (personal) {
        renderer.SectionHeader("Inherited context directories") {}
        if (page.inheritedDirectories.isEmpty()) UiText("None", UiTextRole.Supporting)
        root.chrome.DirectoryList(page.inheritedDirectories, layer.rejected) { path ->
            val accepted = path !in layer.rejected
            renderer.Action(if (accepted) "Reject" else "Accept", { viewModel.acceptDirectory(page, path, !accepted) },
                enabled, false, UiActionRole.Normal)
        }
    }
    val draft = state.drafts[layer.scope]
    renderer.SectionHeader(if (personal) "Custom context directories" else "Context directories") {
        if (editable && draft == null) renderer.Action(
            "Add directory", { viewModel.editDirectory(layer.scope, "") }, enabled, false, UiActionRole.Secondary,
        )
    }
    if (layer.directories.isEmpty() && draft == null) UiText("None", UiTextRole.Supporting)
    root.chrome.DirectoryList(layer.directories, emptyList()) { path ->
        if (editable) root.chrome.Action("Remove $path", SettingsActionPresentation.Icon.Remove, UiActionRole.Destructive, enabled) {
            viewModel.removeDirectory(page, path)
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
