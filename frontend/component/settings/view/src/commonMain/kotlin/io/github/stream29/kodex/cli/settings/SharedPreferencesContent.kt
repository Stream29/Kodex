package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.SharedDirectoryTarget
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceCascadeField
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceEntry
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceWorkspaceField
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesPage
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesState
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.activeFailureBannerScope
import io.github.stream29.kodex.app.settings.contract.toMenuEntries
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch

private const val DefaultRunnerFieldKey: String = "defaultRunner"
private const val SessionTitleFieldKey: String = "sessionTitle"

@Composable
public actual fun SharedPreferencesContent(
    viewModel: SharedPreferencesViewModel,
    scope: SettingsScope,
    editable: Boolean,
    root: SettingsRootRenderer,
    switchScope: () -> Unit,
    caller: UserContext,
    directoryBrowsing: Boolean,
) {
    val renderer = root.fields.preferences
    val personal = scope == SettingsScope.User
    key(viewModel, scope, editable, caller) {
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
            for ((title, entries) in page.sections) {
                renderer.Section(title) {
                    if (title == "Sessions & input") {
                        page.workspaceRunnerConflict?.let { conflict ->
                            UiProse(
                                "Conflict: Default workspace ${conflict.workspaceLabel} (${conflict.workspaceSource}) " +
                                    "does not match default ACP model ${conflict.runnerLabel} on ${conflict.runnerEnvironmentLabel} " +
                                    "(${conflict.runnerSource}). Update either setting to match.",
                                UiTextRole.Error,
                            )
                        }
                    }
                    for (entry in entries) {
                        key(entry.key) {
                            when (entry) {
                                is SharedPreferenceEntry.Choice -> {
                                    val field = entry.field
                                    root.chrome.SharedChoice(scope, field, enabled) {
                                        if (enabled) viewModel.select(page, field.key, it)
                                    }
                                }
                                is SharedPreferenceEntry.Cascade -> {
                                    SharedCascadeEntry(viewModel, page, scope, entry.field, enabled, root.chrome)
                                }
                                is SharedPreferenceEntry.Workspace -> {
                                    SharedWorkspaceEntry(
                                        viewModel = viewModel,
                                        page = page,
                                        scope = scope,
                                        caller = caller,
                                        field = entry.field,
                                        enabled = enabled,
                                        canBrowse = enabled && directoryBrowsing,
                                        chrome = root.chrome,
                                    )
                                }
                            }
                        }
                    }
                    if (title == "Context") {
                        SharedDirectories(viewModel, page, state, editable, directoryBrowsing, caller, root)
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedWorkspaceEntry(
    viewModel: SharedPreferencesViewModel,
    page: SharedPreferencesPage,
    scope: SettingsScope,
    caller: UserContext,
    field: SharedPreferenceWorkspaceField,
    enabled: Boolean,
    canBrowse: Boolean,
    chrome: SettingsChrome,
) {
    val currentEnabled by rememberUpdatedState(enabled)
    val currentCanBrowse by rememberUpdatedState(canBrowse)
    val onSelectDefault = remember(viewModel, page) {
        {
            if (currentEnabled) viewModel.selectDefaultWorkspace(page, SettingChoice.Default)
        }
    }
    val onSelectUnset = remember(viewModel, page) {
        {
            if (currentEnabled) viewModel.selectDefaultWorkspace(page, SettingChoice.Unset)
        }
    }
    val onBrowse = remember(viewModel, page, caller) {
        {
            if (currentCanBrowse) {
                viewModel.openDirectoryPicker(page, SharedDirectoryTarget.DefaultWorkspace, caller)
            }
        }
    }
    chrome.SharedWorkspace(
        scope = scope,
        field = field,
        enabled = enabled,
        canBrowse = canBrowse,
        onSelectDefault = onSelectDefault,
        onSelectUnset = onSelectUnset,
        onBrowse = onBrowse,
        onReset = onSelectDefault,
    )
}

@Composable
private fun SharedCascadeEntry(
    viewModel: SharedPreferencesViewModel,
    page: SharedPreferencesPage,
    scope: SettingsScope,
    field: SharedPreferenceCascadeField,
    enabled: Boolean,
    chrome: SettingsChrome,
) {
    if (field.key != DefaultRunnerFieldKey && field.key != SessionTitleFieldKey) return
    val currentEnabled by rememberUpdatedState(enabled)
    val entries = remember(viewModel, page, field) {
        field.toMenuEntries(
            onSelectDefault = {
                if (currentEnabled) submitCascadeChoice(viewModel, page, field.key, SettingChoice.Default)
            },
            onSelectUnset = {
                if (currentEnabled) submitCascadeChoice(viewModel, page, field.key, SettingChoice.Unset)
            },
            onSelectConfig = { config ->
                if (currentEnabled) submitCascadeChoice(viewModel, page, field.key, SettingChoice.Set(config))
            },
        )
    }
    val onReset = remember(viewModel, page, field.key) {
        {
            if (currentEnabled) submitCascadeChoice(viewModel, page, field.key, SettingChoice.Default)
        }
    }
    chrome.SharedCascade(scope, field, entries, enabled, onReset)
}

private fun submitCascadeChoice(
    viewModel: SharedPreferencesViewModel,
    page: SharedPreferencesPage,
    fieldKey: String,
    choice: SettingChoice<LlmConfig>,
) {
    when (fieldKey) {
        DefaultRunnerFieldKey -> viewModel.selectDefaultRunner(page, choice)
        SessionTitleFieldKey -> when (choice) {
            SettingChoice.Default -> viewModel.selectSessionTitle(page, SettingChoice.Default)
            SettingChoice.Unset -> viewModel.selectSessionTitle(page, SettingChoice.Unset)
            is SettingChoice.Set -> {
                val config = choice.value as? LlmConfig.Structured ?: return
                viewModel.selectSessionTitle(page, SettingChoice.Set(config))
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
    directoryBrowsing: Boolean,
    caller: UserContext,
    root: SettingsRootRenderer,
) {
    val renderer = root.fields.preferences
    val layer = page.layer
    val personal = layer.scope == SettingsScope.User
    val enabled = editable && !state.saving
    if (personal) {
        renderer.SectionHeader("Inherited context directories") {}
        if (page.inheritedDirectoryItems.isEmpty()) UiText("None", UiTextRole.Supporting)
        root.chrome.DirectoryList(page.inheritedDirectoryItems) { item ->
            val accepted = !item.rejected
            renderer.Action(
                if (accepted) "Reject" else "Accept",
                { viewModel.acceptDirectory(page, item.value, !accepted) },
                enabled,
                false,
                UiActionRole.Normal,
            )
        }
    }
    renderer.SectionHeader(if (personal) "Custom context directories" else "Context directories") {
        if (editable) renderer.Action(
            "Add directory",
            { viewModel.openDirectoryPicker(page, SharedDirectoryTarget.ContextDirectory, caller) },
            enabled && directoryBrowsing,
            false,
            UiActionRole.Secondary,
        )
    }
    if (page.directoryItems.isEmpty()) UiText("None", UiTextRole.Supporting)
    root.chrome.DirectoryList(page.directoryItems) { item ->
        if (editable) root.chrome.Action(
            "Remove ${item.displayLabel}",
            SettingsActionPresentation.Icon.Remove,
            UiActionRole.Destructive,
            enabled,
        ) {
            viewModel.removeDirectory(page, item.value)
        }
    }
}
