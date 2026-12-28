package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.settings.contract.SharedDirectoryItem
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceCascadeField
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceField
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceWorkspaceField
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole

/** The host owns the preview preference and its persistence. */
public val LocalDocumentPreviewPreference: ProvidableCompositionLocal<(@Composable (SettingsRenderer) -> Unit)?> =
    staticCompositionLocalOf { null }

public sealed interface SettingsActionPresentation {
    public data object Standard : SettingsActionPresentation
    public data object Outlined : SettingsActionPresentation
    public enum class Icon : SettingsActionPresentation { Reset, Remove }
}

public interface SettingsChrome {
    @Composable public fun PageHeader(title: String, back: (@Composable () -> Unit)?, actions: (@Composable () -> Unit)?)
    @Composable public fun IdentityHero(
        scope: SettingsScope, name: String, details: List<String>, badge: String, actions: @Composable () -> Unit,
    )
    @Composable public fun InfoStrip(message: String, locked: Boolean, actions: (@Composable () -> Unit)?)
    @Composable public fun SharedChoice(
        scope: SettingsScope, field: SharedPreferenceField, enabled: Boolean, onSelect: (String) -> Unit,
    )
    @Composable public fun SharedCascade(
        scope: SettingsScope,
        field: SharedPreferenceCascadeField,
        entries: List<RuntimeMenuEntry>,
        enabled: Boolean,
        onReset: () -> Unit,
    )
    @Composable public fun SharedWorkspace(
        scope: SettingsScope,
        field: SharedPreferenceWorkspaceField,
        enabled: Boolean,
        canBrowse: Boolean,
        onSelectDefault: () -> Unit,
        onSelectUnset: () -> Unit,
        onBrowse: () -> Unit,
        onReset: () -> Unit,
    )
    @Composable public fun DirectoryList(
        items: List<SharedDirectoryItem>, actions: @Composable (SharedDirectoryItem) -> Unit,
    )
    @Composable public fun Action(
        label: String, presentation: SettingsActionPresentation, role: UiActionRole, enabled: Boolean, onClick: () -> Unit,
    )
    @Composable public fun ResourceTabs(state: SettingsNavState, onSelect: (SettingsNavState) -> Unit)
}
