package io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

public enum class DirectoryPickerRowRole { Parent, Directory, Text, Error, Action }

/**
 * [label] is display text, including any unreadable prefix. Only [onActivate] grants an action.
 * With an enabled, loaded, nonempty filter, exactly one row has [focusForFilter]: the first
 * actionable Directory or a non-actionable Text hint. Count all Directory rows, even disabled ones.
 */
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
    /** Opaque navigation identity within this mount, stable across loading and its result. */
    public val requestKey: Any,
    public val filter: String,
    public val rows: List<DirectoryPickerRow>,
    public val selectLabel: String,
    public val cancelLabel: String,
    public val environmentLabel: String? = null,
    public val environmentChoices: List<DirectoryPickerEnvironmentOption> = emptyList(),
    public val onChooseEnvironment: ((String) -> Unit)? = null,
    public val selectionEnabled: Boolean = true,
    public val currentEnvironmentUnavailable: Boolean = false,
    public val currentEnvironmentStatusLabel: String? = null,
)

public val DirectoryPickerPresentation.onlineEnvironmentChoices: List<DirectoryPickerEnvironmentOption>
    get() = environmentChoices.filter { it.status == EnvironmentStatus.Online }

public data class DirectoryPickerEnvironmentOption(
    public val id: String,
    public val label: String,
    public val selected: Boolean,
    public val enabled: Boolean,
    public val supportingLabel: String? = null,
    public val status: EnvironmentStatus? = null,
)

/** Prefer the abnormal status to platform metadata; healthy entries need no status text. */
public val DirectoryPickerEnvironmentOption.detailLabel: String?
    get() = when (status) {
        EnvironmentStatus.Offline -> "Offline"
        EnvironmentStatus.Revoked -> "Revoked"
        else -> supportingLabel
    }

public data class DirectoryPickerWorkspacePresentation(
    public val choices: List<DirectoryPickerEnvironmentOption>,
    public val onChooseEnvironment: ((String) -> Unit)?,
    public val selectionEnabled: Boolean,
    public val error: String?,
    public val currentEnvironmentUnavailable: Boolean = false,
    public val currentEnvironmentStatusLabel: String? = null,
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
