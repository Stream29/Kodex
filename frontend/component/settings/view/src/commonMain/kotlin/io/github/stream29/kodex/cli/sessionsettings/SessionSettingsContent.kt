package io.github.stream29.kodex.cli.sessionsettings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.accountusage.groupedDecimal
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.openai.CompactionBudget
import io.github.stream29.kodex.openai.CompactionConstraint
import io.github.stream29.kodex.openai.CompactionRequestSource
import io.github.stream29.kodex.openai.ModelFieldSource

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun SessionSettingsContent(
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
    directoryBrowsingAvailable: Boolean,
) {
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    key(viewModel) {
        val state = viewModel.state.collectAsState().value
        when (state) {
            SessionSettingsDataState.Unavailable -> UiText("No selected session")
            SessionSettingsDataState.Loading -> renderer.Section("Current session") {
                UiProse("Loading session settings…", UiTextRole.Supporting)
            }
            SessionSettingsDataState.Expired -> renderer.Section("Current session") {
                UiProse(
                    "This session is no longer available. It may have been closed or deleted.",
                    UiTextRole.Supporting,
                )
            }
            is SessionSettingsDataState.Available -> UiColumn {
                val snapshot = state.snapshot
                if (!snapshot.hasConfigurableSettings()) {
                    renderer.Section("Current session") {
                        UiProse(
                            "This session has no configurable session-level settings here. Manage runtime and workspace options from the session panel.",
                            UiTextRole.Supporting,
                        )
                    }
                }
                if (snapshot.canRenameSession) {
                    renderer.Section("Identity") {
                        renderer.Item("Session name", snapshot.sessionName, enabled = true) {
                            renderer.Action(
                                label = "Rename",
                                onClick = { viewModel.requestRename(snapshot.revision) },
                                enabled = true,
                                autoFocus = false,
                                role = UiActionRole.Normal,
                            )
                        }
                    }
                }
                if (snapshot.settings.runner.supportsSessionLimit()) {
                    renderer.Section("Auto-compaction") {
                        key(snapshot.revision) { AutoCompactionTokenLimit(state, viewModel, renderer) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoCompactionTokenLimit(
    state: SessionSettingsDataState.Available,
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val snapshot = state.snapshot
    val stored = snapshot.settings.autoCompactionTokenLimit
    val budget = state.compaction
    when (budget) {
        is SessionCompaction.Ready -> {
            if (budget.automaticCompactionDisabled) UiProse("Automatic compaction is disabled by the provider.")
            if (stored != null) UiProse("Session override: ${budget.current.summary()}")
            UiProse(
                "Provider default: ${budget.providerDefault.summary()}",
                if (stored == null) UiTextRole.Body else UiTextRole.Supporting,
            )
        }
        SessionCompaction.CatalogNotReady -> UiProse("The model catalog is not ready yet.", UiTextRole.Supporting)
        SessionCompaction.Ineligible -> UiProse("The selected provider or model is unavailable.", UiTextRole.Supporting)
        null -> return
    }
    if (budget !is SessionCompaction.Ready && stored != null) {
        UiProse("Saved override: ${stored.groupedDecimal()} tokens", UiTextRole.Supporting)
    }

    val updateState = state.limitUpdate
    val saving = updateState is SessionLimitUpdateState.Saving
    val editable = snapshot.editable && !saving
    val storedLimitText = stored?.toString().orEmpty()
    var editedLimit by remember { mutableStateOf<String?>(null) }
    var limitError by remember { mutableStateOf<String?>(null) }
    var editedSinceSubmit by remember { mutableStateOf(false) }
    fun submit(value: Long?) {
        limitError = null
        editedSinceSubmit = false
        viewModel.updateAutoCompactionTokenLimit(snapshot.revision, value)
    }
    val draft = editedLimit
    if (draft == null) {
        UiActions {
            UiAction(
                label = if (stored == null) "Override" else "Edit override",
                enabled = editable,
                onClick = {
                    editedLimit = storedLimitText
                    editedSinceSubmit = true
                },
            )
            if (stored != null) {
                UiAction("Use provider default", enabled = editable, onClick = { submit(null) })
            }
        }
    } else {
        val trimmed = draft.trim()
        val canApply = editable && trimmed != storedLimitText
        val applyLimit: () -> Unit = {
            if (canApply) {
                val parsed = trimmed.toLongOrNull()
                when {
                    trimmed.isNotEmpty() && (parsed == null || parsed <= 0L) ->
                        limitError = "Auto-compaction token limit must be a positive integer."
                    parsed == stored -> editedLimit = null
                    else -> submit(parsed)
                }
            }
        }
        renderer.TextField(
            token = "auto-compaction-limit",
            label = "Session override (tokens)",
            value = draft,
            autoFocus = true,
            enabled = editable,
            onSubmit = applyLimit,
            onChange = { next ->
                editedLimit = next
                limitError = null
                editedSinceSubmit = true
            },
        )
        UiProse("The usable window and 90% context cap still apply.", UiTextRole.Supporting)
        UiActions {
            UiAction(
                label = if (trimmed.isEmpty() && stored != null) "Use provider default" else "Apply limit",
                enabled = canApply,
                onClick = applyLimit,
                role = UiActionRole.Primary,
            )
            UiAction("Cancel", enabled = !saving, onClick = {
                editedLimit = null
                limitError = null
                editedSinceSubmit = true
            })
        }
    }
    limitError?.let { UiText(it, UiTextRole.Error) }
    if (limitError == null) {
        when (val status = updateState) {
            SessionLimitUpdateState.Idle -> Unit
            is SessionLimitUpdateState.Saving -> UiText(
                if (status.requestedLimit == null) "Clearing auto-compaction limit…" else "Applying auto-compaction limit…",
                UiTextRole.Supporting,
            )
            is SessionLimitUpdateState.Applied -> if (!editedSinceSubmit) {
                UiText(
                    if (status.limit == null) "No session override is set." else "Session override is set.",
                    UiTextRole.Supporting,
                )
            }
            is SessionLimitUpdateState.Failed -> if (!editedSinceSubmit) {
                UiProse(status.message, UiTextRole.Error)
            }
        }
    }
}

private fun CompactionBudget.summary(): String {
    val value = threshold ?: return "unknown"
    val origin = when (val request = source) {
        is ModelFieldSource.Rule -> "rule #${request.index + 1}"
        CompactionRequestSource.Model -> "model limit"
        CompactionRequestSource.Session -> "session request"
        CompactionRequestSource.Window, CompactionRequestSource.Unknown -> null
    }
    val requested = requestedLimit
    val details = buildList<String> {
        if (origin != null && requested != null && CompactionConstraint.RequestedLimit !in constraints) {
            add("$origin: ${requested.groupedDecimal()}")
        }
        for (constraint in constraints) when (constraint) {
            CompactionConstraint.RequestedLimit -> {
                if (origin != null && (source != CompactionRequestSource.Session || constraints.size > 1)) add(origin)
            }
            CompactionConstraint.NinetyPercentOfContext -> add("90% of context")
            CompactionConstraint.EffectiveWindow -> add("usable window")
        }
    }
    val explanation = if (details.isEmpty()) "" else details.joinToString(prefix = " (", postfix = ")")
    return "${value.groupedDecimal()} tokens$explanation"
}

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun SessionSettingsChildren(
    viewModel: SessionSettingsViewModel,
    rename: @Composable (handle: SessionSettingsRename, onDismiss: () -> Unit) -> Unit,
    directory: @Composable (handle: SessionWorkingDirectoryPicker, onDismiss: () -> Unit) -> Unit,
) {
    val renameHandle by viewModel.rename.collectAsState()
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    renameHandle?.let { handle ->
        key(viewModel, handle) { rename(handle) { viewModel.dismissRename(handle) } }
    }
}
