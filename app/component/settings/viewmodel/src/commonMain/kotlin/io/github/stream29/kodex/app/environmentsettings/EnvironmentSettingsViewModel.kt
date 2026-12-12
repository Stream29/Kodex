package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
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
                        if (!dialog.refreshingShells && !dialog.updatingDefaultShell) {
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
        if (current.token != token || current.refreshingShells || current.loadingShells || current.updatingDefaultShell) return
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

    override fun setDefaultShell(token: String, shellName: String?) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.updatingDefaultShell || current.refreshingShells) return
        val targetId = current.environment.environmentId
        shellLoadJob?.cancel()
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                dialog.copy(updatingDefaultShell = true, shellError = null)
            } else {
                dialog
            }
        }
        scope.launch {
            try {
                val catalog = dependencies.setDefaultShell(
                    SetEnvironmentDefaultShellRequest(
                        environmentId = targetId,
                        name = shellName,
                    ),
                )
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Details && dialog.token == token) {
                        dialog.copy(
                            shellCatalog = catalog,
                            loadingShells = false,
                            updatingDefaultShell = false,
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
                            updatingDefaultShell = false,
                            shellError = failure.settingsDiagnostic("Could not update default shell"),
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
        if (current.token != token || current.loadingShells || current.refreshingShells || current.updatingDefaultShell) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: EnvironmentShellCatalog(
            environmentId = latest.environmentId,
            osPlatform = latest.osPlatform,
        )
        val defaultBase = defaultBaseName(catalog, excludeName = null)
        val draft = EnvironmentShellDraft(
            mode = EnvironmentShellFormMode.Direct,
            kind = defaultKindForPlatform(latest.osPlatform),
            base = defaultBase,
        )
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.EditingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            originalName = null,
            draft = draft,
        )
    }

    override fun editShell(token: String, shellName: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token || current.loadingShells || current.refreshingShells || current.updatingDefaultShell) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull {
            it.name == shellName && it.source == EnvironmentShellSource.Registered
        } ?: return
        shellLoadJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.EditingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            originalName = shell.name,
            draft = shell.toDraft(catalog),
        )
    }

    override fun updateShellDraft(token: String, transform: (EnvironmentShellDraft) -> EnvironmentShellDraft) {
        if (!active) return
        mutableDialog.update { current ->
            if (current is EnvironmentSettingsDialog.EditingShell && current.token == token && !current.saving) {
                val updated = normalizeShellDraft(
                    previous = current.draft,
                    candidate = transform(current.draft),
                    catalog = current.catalog,
                    originalName = current.originalName,
                )
                current.copy(draft = updated, error = null)
            } else {
                current
            }
        }
    }

    override fun saveShell(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.EditingShell ?: return
        if (current.token != token || current.saving) return
        val built = buildUpsertShellRequest(current)
        if (built.error != null || built.request == null) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                    dialog.copy(error = built.error ?: "Invalid shell configuration.")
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
        val request = built.request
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
        if (current.token != token || current.loadingShells || current.refreshingShells || current.updatingDefaultShell) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull {
            it.name == shellName && it.source == EnvironmentShellSource.Registered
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
                            error = failure.settingsDiagnostic("Could not remove shell"),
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
                if (current.token == token && !current.refreshingShells && !current.updatingDefaultShell) {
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

private data class BuiltUpsertShellRequest(
    val request: UpsertEnvironmentShellRequest? = null,
    val error: String? = null,
)

private fun defaultKindForPlatform(osPlatform: OsPlatform): ShellKind = when (osPlatform) {
    OsPlatform.Windows -> ShellKind.PowerShell
    OsPlatform.Macos -> ShellKind.Zsh
    OsPlatform.Linux -> ShellKind.Bash
}

private fun defaultBaseName(catalog: EnvironmentShellCatalog, excludeName: String?): String {
    val candidates = catalog.shells.filter { it.name != excludeName }
    val preferred = catalog.defaultShell?.takeIf { def -> candidates.any { it.name == def } }
    return preferred ?: candidates.firstOrNull()?.name.orEmpty()
}

private fun EnvironmentShellDescriptor.toDraft(catalog: EnvironmentShellCatalog): EnvironmentShellDraft =
    when (val currentSpec = spec) {
        is ShellLaunchSpec.Direct -> EnvironmentShellDraft(
            name = name,
            mode = EnvironmentShellFormMode.Direct,
            kind = kind,
            executable = currentSpec.executable,
            argsText = currentSpec.args.joinToString("\n"),
            envText = currentSpec.env.entries.joinToString("\n") { "${it.key}=${it.value}" },
            login = when (currentSpec.login) {
                null -> EnvironmentShellLoginChoice.Default
                true -> EnvironmentShellLoginChoice.Login
                false -> EnvironmentShellLoginChoice.NonLogin
            },
            base = defaultBaseName(catalog, excludeName = name),
            script = "",
            description = description,
        )
        is ShellLaunchSpec.Derived -> EnvironmentShellDraft(
            name = name,
            mode = EnvironmentShellFormMode.Derived,
            kind = kind,
            base = currentSpec.base,
            script = currentSpec.script,
            description = description,
        )
    }

private fun normalizeShellDraft(
    previous: EnvironmentShellDraft,
    candidate: EnvironmentShellDraft,
    catalog: EnvironmentShellCatalog,
    originalName: String?,
): EnvironmentShellDraft {
    var draft = if (originalName != null) candidate.copy(name = originalName) else candidate
    if (draft.mode == EnvironmentShellFormMode.Derived) {
        val baseName = draft.base.ifBlank { defaultBaseName(catalog, excludeName = originalName) }
        val baseShell = catalog.shells.firstOrNull { it.name == baseName }
        var effectiveKind = draft.kind
        if (baseShell != null && (previous.mode != EnvironmentShellFormMode.Derived || baseName != previous.base)) {
            effectiveKind = baseShell.kind
        }
        if (baseShell?.kind == ShellKind.Python) {
            effectiveKind = ShellKind.Python
        }
        draft = draft.copy(base = baseName, kind = effectiveKind)
    }
    return draft
}

private fun buildUpsertShellRequest(editor: EnvironmentSettingsDialog.EditingShell): BuiltUpsertShellRequest {
    val draft = editor.draft
    val trimmedName = (editor.originalName ?: draft.name).trim()
    if (trimmedName.isEmpty()) {
        return BuiltUpsertShellRequest(error = "Shell name cannot be blank.")
    }
    try {
        ShellName(trimmedName)
    } catch (_: IllegalArgumentException) {
        return BuiltUpsertShellRequest(
            error = "Shell name '$trimmedName' is invalid; expected [A-Za-z0-9][A-Za-z0-9._-]{0,63}.",
        )
    }
    if (editor.originalName == null) {
        val existing = editor.catalog.shells.firstOrNull { it.name == trimmedName }
        if (existing != null) {
            return if (existing.source == EnvironmentShellSource.AutoDetected) {
                BuiltUpsertShellRequest(error = "Shell '$trimmedName' is auto-detected and cannot be shadowed.")
            } else {
                BuiltUpsertShellRequest(error = "Shell '$trimmedName' already exists.")
            }
        }
    }
    val mode = if (editor.originalName == null) {
        UpsertEnvironmentShellMode.CreateOnly
    } else {
        UpsertEnvironmentShellMode.UpdateOnly
    }
    val description = draft.description.trim()
    return when (draft.mode) {
        EnvironmentShellFormMode.Direct -> {
            val executable = draft.executable.trim()
            if (executable.isEmpty()) {
                return BuiltUpsertShellRequest(error = "Executable cannot be blank.")
            }
            val args = draft.argsText.lines().filter { it.isNotBlank() }
            val env = linkedMapOf<String, String>()
            for (rawLine in draft.envText.lines()) {
                if (rawLine.isBlank()) continue
                val separator = rawLine.indexOf('=')
                if (separator <= 0) {
                    return BuiltUpsertShellRequest(
                        error = "Invalid environment variable entry '$rawLine'; expected KEY=VALUE.",
                    )
                }
                val key = rawLine.substring(0, separator).trim()
                val value = rawLine.substring(separator + 1)
                if (key.isEmpty()) {
                    return BuiltUpsertShellRequest(
                        error = "Invalid environment variable entry '$rawLine'; key cannot be blank.",
                    )
                }
                if (key.startsWith("KODEX_", ignoreCase = true) || key.startsWith("_KODEX_", ignoreCase = true)) {
                    return BuiltUpsertShellRequest(
                        error = "Shell definitions cannot override KODEX_ or _KODEX_ environment variables: '$key'.",
                    )
                }
                env[key] = value
            }
            val login = when (draft.login) {
                EnvironmentShellLoginChoice.Default -> null
                EnvironmentShellLoginChoice.Login -> true
                EnvironmentShellLoginChoice.NonLogin -> false
            }
            BuiltUpsertShellRequest(
                request = UpsertEnvironmentShellRequest(
                    environmentId = editor.environment.environmentId,
                    name = trimmedName,
                    kind = draft.kind,
                    spec = ShellLaunchSpec.Direct(
                        executable = executable,
                        args = args,
                        env = env,
                        login = login,
                    ),
                    description = description,
                    mode = mode,
                ),
            )
        }
        EnvironmentShellFormMode.Derived -> {
            val base = draft.base.trim()
            if (base.isEmpty()) {
                return BuiltUpsertShellRequest(error = "Select a base shell.")
            }
            if (base == trimmedName) {
                return BuiltUpsertShellRequest(error = "Shell '$trimmedName' cannot derive from itself.")
            }
            val baseShell = editor.catalog.shells.firstOrNull { it.name == base }
                ?: return BuiltUpsertShellRequest(error = "Base shell '$base' is not in this environment's catalog.")
            val effectiveKind = if (baseShell.kind == ShellKind.Python) ShellKind.Python else draft.kind
            if (draft.script.isBlank()) {
                return BuiltUpsertShellRequest(error = "Init script cannot be blank.")
            }
            BuiltUpsertShellRequest(
                request = UpsertEnvironmentShellRequest(
                    environmentId = editor.environment.environmentId,
                    name = trimmedName,
                    kind = effectiveKind,
                    spec = ShellLaunchSpec.Derived(
                        base = base,
                        script = draft.script,
                    ),
                    description = description,
                    mode = mode,
                ),
            )
        }
    }
}
