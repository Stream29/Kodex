package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

public actual fun createEnvironmentSettingsViewModel(
    dependencies: EnvironmentSettingsDependencies,
    ownerScope: CoroutineScope,
): EnvironmentSettingsViewModel = DefaultEnvironmentSettingsViewModel(dependencies, ownerScope)

private fun visibleEnvironments(list: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> =
    list.filter { it.status != EnvironmentStatus.Revoked }
        .sortedWith(compareBy<EnvironmentDescriptor>({ it.displayName.lowercase() }, { it.environmentId.value }))

private class DefaultEnvironmentSettingsViewModel(
    private val dependencies: EnvironmentSettingsDependencies,
    ownerScope: CoroutineScope,
) : EnvironmentSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private var nextToken = 0L
    private var shellLoadJob: Job? = null
    private var observedDetailsGeneration: Pair<EnvironmentId, ConnectionGeneration?>? = null
    private val mutableDialog = MutableStateFlow<EnvironmentSettingsDialog>(EnvironmentSettingsDialog.Hidden)
    private val mutableClosed = MutableStateFlow(false)

    override val environments: StateFlow<List<EnvironmentDescriptor>> = dependencies.environments
        .map(::visibleEnvironments)
        .stateIn(scope, SharingStarted.Eagerly, visibleEnvironments(dependencies.environments.value))

    override val state: StateFlow<EnvironmentSettingsState> = combine(
        environments,
        mutableDialog,
        mutableClosed,
    ) { visible, dialog, isClosed ->
        if (isClosed) {
            EnvironmentSettingsState(closed = true)
        } else {
            val reconciledDialog = reconcileDialog(dialog, visible)
            EnvironmentSettingsState(
                environments = visible,
                dialog = reconciledDialog,
                closed = false,
            )
        }
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        EnvironmentSettingsState(
            environments = visibleEnvironments(dependencies.environments.value),
            dialog = EnvironmentSettingsDialog.Hidden,
            closed = false,
        ),
    )

    private val active: Boolean
        get() = !closed && owner.isActive

    init {
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) {
            close()
        } else {
            scope.launch {
                environments.collect { visible ->
                    val dialog = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return@collect
                    val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId } ?: return@collect
                    val nextObserved = latest.environmentId to latest.connectionGeneration
                    val previous = observedDetailsGeneration
                    observedDetailsGeneration = nextObserved
                    if (previous != null && previous.first == nextObserved.first && previous.second != nextObserved.second) {
                        if (!dialog.refreshingShells) {
                            loadShellCatalog(dialog.token, latest.environmentId, showLoading = dialog.shellCatalog == null)
                        }
                    }
                }
            }
        }
    }

    private fun issueToken(): String = "env-${++nextToken}"

    private fun reconcileDialog(
        dialog: EnvironmentSettingsDialog,
        visible: List<EnvironmentDescriptor>,
    ): EnvironmentSettingsDialog = when (dialog) {
        EnvironmentSettingsDialog.Hidden -> EnvironmentSettingsDialog.Hidden
        is EnvironmentSettingsDialog.Details -> {
            val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId }
            if (latest == null) EnvironmentSettingsDialog.Hidden else dialog.copy(environment = latest)
        }
        is EnvironmentSettingsDialog.Editing -> {
            val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId }
            if (latest == null) EnvironmentSettingsDialog.Hidden else dialog.copy(environment = latest)
        }
        is EnvironmentSettingsDialog.Deleting -> {
            val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId }
            if (latest == null) EnvironmentSettingsDialog.Hidden else dialog.copy(environment = latest)
        }
        is EnvironmentSettingsDialog.Connecting -> dialog
        is EnvironmentSettingsDialog.EditingShell -> {
            val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId }
            if (latest == null) EnvironmentSettingsDialog.Hidden else dialog.copy(environment = latest)
        }
        is EnvironmentSettingsDialog.DeletingShell -> {
            val latest = visible.firstOrNull { it.environmentId == dialog.environment.environmentId }
            if (latest == null) EnvironmentSettingsDialog.Hidden else dialog.copy(environment = latest)
        }
    }

    private fun openDetailsDialog(
        target: EnvironmentDescriptor,
        catalog: EnvironmentShellCatalog? = null,
    ) {
        shellLoadJob?.cancel()
        val token = issueToken()
        observedDetailsGeneration = target.environmentId to target.connectionGeneration
        mutableDialog.value = EnvironmentSettingsDialog.Details(
            token = token,
            environment = target,
            shellCatalog = catalog,
            loadingShells = catalog == null,
        )
        if (catalog == null) {
            loadShellCatalog(token, target.environmentId, showLoading = true)
        }
    }

    private fun loadShellCatalog(
        token: String,
        environmentId: EnvironmentId,
        showLoading: Boolean,
    ) {
        shellLoadJob?.cancel()
        if (showLoading) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                    dialog.copy(loadingShells = true, shellError = null)
                } else {
                    dialog
                }
            }
        }
        shellLoadJob = scope.launch {
            try {
                val catalog = dependencies.listShells(environmentId)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                        dialog.copy(shellCatalog = catalog, loadingShells = false, shellError = null)
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                        dialog.copy(
                            loadingShells = false,
                            shellError = failure.settingsDiagnostic("Could not load shells"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun details(environmentId: EnvironmentId) {
        if (!active) return
        val target = environments.value.firstOrNull { it.environmentId == environmentId } ?: return
        openDetailsDialog(target, catalog = null)
    }

    override fun edit(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.Editing(
            token = issueToken(),
            environment = latest,
            displayName = latest.displayName,
        )
    }

    override fun updateDisplayName(token: String, displayName: String) {
        if (!active) return
        mutableDialog.update { current ->
            if (current is EnvironmentSettingsDialog.Editing && current.token == token && !current.saving) {
                current.copy(displayName = displayName, error = null)
            } else {
                current
            }
        }
    }

    override fun save(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Editing ?: return
        if (current.token != token || current.saving) return
        val trimmed = current.displayName.trim()
        val validationError = when {
            trimmed.isEmpty() -> "Display name cannot be blank."
            trimmed.length > 128 -> "Display name must be 128 characters or fewer."
            else -> null
        }
        if (validationError != null) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                    dialog.copy(error = validationError)
                } else {
                    dialog
                }
            }
            return
        }
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                dialog.copy(saving = true, error = null)
            } else {
                dialog
            }
        }
        val targetId = current.environment.environmentId
        scope.launch {
            try {
                dependencies.rename(targetId, trimmed)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                        EnvironmentSettingsDialog.Hidden
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                        dialog.copy(saving = false, error = failure.settingsDiagnostic("Could not rename environment"))
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun requestDelete(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.Deleting(
            token = issueToken(),
            environment = latest,
        )
    }

    override fun confirmDelete(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Deleting ?: return
        if (current.token != token || current.deleting) return
        val targetId = current.environment.environmentId
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                dialog.copy(deleting = true, error = null)
            } else {
                dialog
            }
        }
        scope.launch {
            try {
                check(dependencies.revoke(targetId)) { "Environment '${targetId.value}' was not revoked." }
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                        EnvironmentSettingsDialog.Hidden
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                        dialog.copy(deleting = false, error = failure.settingsDiagnostic("Could not remove environment"))
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun connect() {
        if (!active) return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.Connecting(
            token = issueToken(),
        )
    }

    override fun updateConnectDisplayName(token: String, displayName: String) {
        if (!active) return
        mutableDialog.update { current ->
            if (current is EnvironmentSettingsDialog.Connecting && current.token == token && !current.generating) {
                current.copy(displayName = displayName, error = null)
            } else {
                current
            }
        }
    }

    override fun setConnectForeground(token: String, foreground: Boolean) {
        if (!active) return
        mutableDialog.update { current ->
            if (current is EnvironmentSettingsDialog.Connecting && current.token == token && !current.generating) {
                current.copy(foreground = foreground, error = null)
            } else {
                current
            }
        }
    }

    override fun generateConnectCommand(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Connecting ?: return
        if (current.token != token || current.generating) return
        val trimmed = current.displayName.trim()
        if (trimmed.length > 128) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.Connecting && dialog.token == token) {
                    dialog.copy(error = "Display name must be 128 characters or fewer.")
                } else {
                    dialog
                }
            }
            return
        }
        val normalizedDisplayName = trimmed.ifEmpty { null }
        val foreground = current.foreground
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Connecting && dialog.token == token) {
                dialog.copy(generating = true, error = null)
            } else {
                dialog
            }
        }
        scope.launch {
            try {
                val issued = dependencies.createConnectCommand(
                    displayName = normalizedDisplayName,
                    foreground = foreground,
                )
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Connecting && dialog.token == token) {
                        dialog.copy(generating = false, command = issued, error = null)
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Connecting && dialog.token == token) {
                        dialog.copy(
                            generating = false,
                            error = failure.settingsDiagnostic("Could not generate connect command"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun refreshShells(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.refreshingShells || current.loadingShells) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        if (latest.status != EnvironmentStatus.Online) return
        shellLoadJob?.cancel()
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                dialog.copy(refreshingShells = true, shellError = null)
            } else {
                dialog
            }
        }
        scope.launch {
            try {
                val catalog = dependencies.refreshShells(latest.environmentId)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                        dialog.copy(
                            shellCatalog = catalog,
                            loadingShells = false,
                            refreshingShells = false,
                            shellError = null,
                        )
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                        dialog.copy(
                            refreshingShells = false,
                            shellError = failure.settingsDiagnostic("Could not refresh shells"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun addShell(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.loadingShells || current.refreshingShells) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: return
        val bases = catalog.baseShellNames
        val base = catalog.defaultShell?.takeIf { it in bases } ?: bases.firstOrNull() ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.EditingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            draft = EnvironmentShellDraft(base = base),
        )
    }

    override fun editShell(token: String, shellName: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.loadingShells || current.refreshingShells) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull { it.name == shellName } ?: return
        val spec = shell.spec as? EnvironmentShellSpec.Derived ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.EditingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            originalName = shell.name,
            draft = EnvironmentShellDraft(
                name = shell.name,
                base = spec.base,
                script = spec.script,
                description = shell.description,
            ),
        )
    }

    override fun updateShellDraft(token: String, transform: (EnvironmentShellDraft) -> EnvironmentShellDraft) {
        if (!active) return
        mutableDialog.update { current ->
            if (current is EnvironmentSettingsDialog.EditingShell && current.token == token && !current.saving) {
                val draft = transform(current.draft)
                current.copy(draft = current.originalName?.let { draft.copy(name = it) } ?: draft, error = null)
            } else {
                current
            }
        }
    }

    override fun saveShell(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.EditingShell ?: return
        if (current.token != token || current.saving) return
        val draft = current.draft
        val name = draft.name.trim()
        val validationError = when {
            name.isEmpty() -> "Shell name cannot be blank."
            current.originalName == null && current.catalog.shells.any { it.name == name } ->
                "Shell '$name' already exists."
            draft.base.isBlank() -> "Select a base shell."
            draft.base !in current.catalog.baseShellNames -> "Select a detected shell as the base."
            draft.script.isBlank() -> "Script cannot be blank."
            else -> try {
                ShellName(name)
                null
            } catch (failure: IllegalArgumentException) {
                failure.message ?: "Invalid shell name."
            }
        }
        if (validationError != null) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                    dialog.copy(error = validationError)
                } else {
                    dialog
                }
            }
            return
        }
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                dialog.copy(saving = true, error = null)
            } else {
                dialog
            }
        }
        val request = UpsertEnvironmentShellRequest(
            environmentId = current.environment.environmentId,
            name = name,
            base = draft.base,
            script = draft.script,
            description = draft.description.trim(),
            mode = if (current.originalName == null) {
                UpsertEnvironmentShellMode.CreateOnly
            } else {
                UpsertEnvironmentShellMode.UpdateOnly
            },
        )
        scope.launch {
            try {
                val updatedCatalog = dependencies.upsertShell(request)
                val latestDialog = mutableDialog.value
                if (latestDialog is EnvironmentSettingsDialog.EditingShell && latestDialog.token == token) {
                    val latestEnv = environments.value.firstOrNull {
                        it.environmentId == latestDialog.environment.environmentId
                    } ?: latestDialog.environment
                    openDetailsDialog(latestEnv, catalog = updatedCatalog)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                        dialog.copy(
                            saving = false,
                            error = failure.settingsDiagnostic("Could not save shell"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun requestDeleteShell(token: String, shellName: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.loadingShells || current.refreshingShells) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull {
            it.name == shellName && it.spec is EnvironmentShellSpec.Derived
        } ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.DeletingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            shell = shell,
        )
    }

    override fun confirmDeleteShell(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.DeletingShell ?: return
        if (current.token != token || current.deleting) return
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.DeletingShell && dialog.token == token) {
                dialog.copy(deleting = true, error = null)
            } else {
                dialog
            }
        }
        val request = DeleteEnvironmentShellRequest(
            environmentId = current.environment.environmentId,
            name = current.shell.name,
        )
        scope.launch {
            try {
                val updatedCatalog = dependencies.deleteShell(request)
                val latestDialog = mutableDialog.value
                if (latestDialog is EnvironmentSettingsDialog.DeletingShell && latestDialog.token == token) {
                    val latestEnv = environments.value.firstOrNull {
                        it.environmentId == latestDialog.environment.environmentId
                    } ?: latestDialog.environment
                    openDetailsDialog(latestEnv, catalog = updatedCatalog)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.DeletingShell && dialog.token == token) {
                        dialog.copy(
                            deleting = false,
                            error = failure.settingsDiagnostic("Could not delete shell"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun dismiss(token: String) {
        if (!active) return
        val current = mutableDialog.value
        when (current) {
            EnvironmentSettingsDialog.Hidden -> Unit
            is EnvironmentSettingsDialog.Details -> {
                if (current.token == token && !current.refreshingShells) {
                    shellLoadJob?.cancel()
                    observedDetailsGeneration = null
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.Editing -> {
                if (current.token == token && !current.saving) {
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.Deleting -> {
                if (current.token == token && !current.deleting) {
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.Connecting -> {
                if (current.token == token && !current.generating) {
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.EditingShell -> {
                if (current.token == token && !current.saving) {
                    val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId }
                    if (latest != null) openDetailsDialog(latest, catalog = current.catalog)
                    else mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.DeletingShell -> {
                if (current.token == token && !current.deleting) {
                    val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId }
                    if (latest != null) openDetailsDialog(latest, catalog = current.catalog)
                    else mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
        }
    }

    override fun hidePage() {
        if (active) {
            shellLoadJob?.cancel()
            observedDetailsGeneration = null
            mutableDialog.value = EnvironmentSettingsDialog.Hidden
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        shellLoadJob?.cancel()
        observedDetailsGeneration = null
        mutableClosed.value = true
        mutableDialog.value = EnvironmentSettingsDialog.Hidden
        owner.cancel()
    }
}
