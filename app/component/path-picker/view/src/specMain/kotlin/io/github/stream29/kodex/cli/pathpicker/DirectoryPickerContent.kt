package io.github.stream29.kodex.cli.pathpicker

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel

public enum class DirectoryPickerRowRole { Parent, Directory, Text, Error }

/** Ephemeral rendering parameters, never a second directory/selection authority or a storage cache. */
public data class DirectoryPickerRow(
    public val key: String,
    public val label: String,
    public val role: DirectoryPickerRowRole,
    public val onActivate: (() -> Unit)? = null,
    public val focusForFilter: Boolean = false,
)

public data class DirectoryPickerPresentation(
    public val title: String,
    public val directory: String,
    public val listingIdentity: String?,
    public val filter: String,
    public val rows: List<DirectoryPickerRow>,
    public val selectLabel: String,
    public val cancelLabel: String,
    public val environmentId: String = "",
    public val environmentLabel: String? = null,
    public val environmentChoices: List<DirectoryPickerEnvironmentOption> = emptyList(),
    public val onChooseEnvironment: ((String) -> Unit)? = null,
    public val selectionEnabled: Boolean = true,
    public val onManageAcpClients: (() -> Unit)? = null,
)

public data class DirectoryPickerEnvironmentOption(
    public val id: String,
    public val label: String,
    public val selected: Boolean,
    public val enabled: Boolean,
)

public data class DirectoryPickerWorkspacePresentation(
    public val choices: List<DirectoryPickerEnvironmentOption>,
    public val onChooseEnvironment: ((String) -> Unit)?,
    public val selectionEnabled: Boolean,
    public val error: String?,
    public val onManageAcpClients: (() -> Unit)? = null,
)

/** Owns list geometry, selection/focus, filter input and modal mounting, not the browser capability. */
public interface DirectoryPickerRenderer {
    @Composable
    public fun Dialog(
        presentation: DirectoryPickerPresentation,
        onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit, onNavigateUp: () -> Unit,
        onFilter: (String) -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
    )
}

/** One exact child and effect collector. Keep disposal policy fixed for that child's lifetime. */
@Composable
public expect fun DirectoryPickerContent(
    viewModel: DirectoryPickerViewModel,
    renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit,
    onDirectorySelected: (String) -> Unit,
    closeOnDispose: Boolean = true,
    environmentLabel: String? = viewModel.environmentLabel,
    workspace: DirectoryPickerWorkspacePresentation? = null,
): Unit
