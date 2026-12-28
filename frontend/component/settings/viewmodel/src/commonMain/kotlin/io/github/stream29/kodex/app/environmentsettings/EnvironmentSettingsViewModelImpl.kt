package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.app.settings.contract.ResourcePageContext
import io.github.stream29.kodex.cli.settings.ResourcesTab
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
    private var shellRefreshJob: Job? = null
    private var observedDetailsGeneration: Pair<EnvironmentId, ConnectionGeneration?>? = null
    private val mutableRoute = MutableStateFlow<EnvironmentSettingsRoute>(EnvironmentSettingsRoute.Overview)
    private val mutableReturnFocus = MutableStateFlow<EnvironmentId?>(null)
    private val mutableDialog = MutableStateFlow<EnvironmentSettingsDialog>(EnvironmentSettingsDialog.Hidden)
    private var context = ResourcePageContext(SettingsNavState(), null)
    private val operations = Job(owner)
    private val operationScope = CoroutineScope(scope.coroutineContext + operations)
    private val writeScope get() = context.writeScope.takeIf { context.tab == ResourcesTab.Environments }
    private val visible = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    private val published = MutableStateFlow(EnvironmentSettingsState())
    override val state: StateFlow<EnvironmentSettingsState> = published

    override val allEnvironments: StateFlow<List<EnvironmentDescriptor>> = dependencies.environments

    override val environments: StateFlow<List<EnvironmentDescriptor>> = visible

    override fun setContext(nav: SettingsNavState, user: UserContext?) {
        val next = ResourcePageContext(nav, user)
        if (!active || context == next) return
        hidePage()
        operations.cancelChildren()
        context = next
        updateEnvironments()
        publish()
    }

    private fun updateEnvironments() {
        visible.value = visibleEnvironments(allEnvironments.value.filter { context.owns(it.owner) })
    }

    private fun writable(id: EnvironmentId): EnvironmentDescriptor? = allEnvironments.value.firstOrNull {
        writeScope != null && it.environmentId == id && context.owns(it.owner) && !it.readOnly &&
            it.status != EnvironmentStatus.Revoked
    }

    private fun publish() {
        if (!active) return
        val rows = visible.value
        published.value = EnvironmentSettingsState(
            canWrite = writeScope != null,
            environments = rows,
            route = reconcileRoute(mutableRoute.value, rows),
            returnFocusEnvironmentId = mutableReturnFocus.value?.takeIf { id -> rows.any { it.environmentId == id } },
            dialog = reconcileDialog(mutableDialog.value, rows.filterNot { it.readOnly }),
        )
    }

    private val active: Boolean
        get() = !closed && owner.isActive

    init {
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) {
            close()
        } else {
            scope.launch { allEnvironments.collect { updateEnvironments() } }
            scope.launch {
                combine(environments, mutableRoute, mutableReturnFocus, mutableDialog) { _, _, _, _ -> Unit }
                    .collect { publish() }
            }
            scope.launch {
                environments.collect { visible ->
                    val detail = mutableRoute.value as? EnvironmentSettingsRoute.Detail ?: return@collect
                    val latest = visible.firstOrNull { it.environmentId == detail.environmentId }
                    if (latest == null) {
                        shellLoadJob?.cancel()
                        shellRefreshJob?.cancel()
                        observedDetailsGeneration = null
                        mutableRoute.value = EnvironmentSettingsRoute.Overview
                        return@collect
                    }
                    val nextObserved = latest.environmentId to latest.connectionGeneration
                    val previous = observedDetailsGeneration
                    observedDetailsGeneration = nextObserved
                    if (previous != null && previous.first == nextObserved.first && previous.second != nextObserved.second) {
                        if (!detail.refreshingShells) {
                            loadShellCatalog(latest.environmentId, showLoading = detail.shellCatalog == null)
                        }
                    }
                }
            }
        }
    }

    private fun issueToken(): String = "env-${++nextToken}"

    private fun reconcileRoute(
        route: EnvironmentSettingsRoute,
        visible: List<EnvironmentDescriptor>,
    ): EnvironmentSettingsRoute = when (route) {
        EnvironmentSettingsRoute.Overview -> EnvironmentSettingsRoute.Overview
        is EnvironmentSettingsRoute.Detail ->
            if (visible.any { it.environmentId == route.environmentId }) route else EnvironmentSettingsRoute.Overview
    }

    private fun reconcileDialog(
        dialog: EnvironmentSettingsDialog,
        visible: List<EnvironmentDescriptor>,
    ): EnvironmentSettingsDialog = when (dialog) {
        EnvironmentSettingsDialog.Hidden -> EnvironmentSettingsDialog.Hidden
        is EnvironmentSettingsDialog.Editing ->
            if (visible.any { it.environmentId == dialog.environmentId }) dialog else EnvironmentSettingsDialog.Hidden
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

    private fun loadShellCatalog(
        environmentId: EnvironmentId,
        showLoading: Boolean,
    ) {
        shellLoadJob?.cancel()
        if (showLoading) {
            mutableRoute.update { route ->
                if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                    route.copy(loadingShells = true, shellError = null)
                } else {
                    route
                }
            }
        }
        shellLoadJob = operationScope.launch {
            try {
                val catalog = dependencies.listShells(environmentId)
                ensureActive()
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                        route.copy(shellCatalog = catalog, loadingShells = false, shellError = null)
                    } else {
                        route
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                        route.copy(
                            loadingShells = false,
                            shellError = failure.settingsDiagnostic("Could not load scripts"),
                        )
                    } else {
                        route
                    }
                }
            }
        }
    }

    override fun openDetail(environmentId: EnvironmentId) {
        if (!active || context.tab != ResourcesTab.Environments) return
        val target = environments.value.firstOrNull { it.environmentId == environmentId } ?: return
        shellLoadJob?.cancel()
        shellRefreshJob?.cancel()
        mutableDialog.value = EnvironmentSettingsDialog.Hidden
        mutableReturnFocus.value = null
        observedDetailsGeneration = target.environmentId to target.connectionGeneration
        mutableRoute.value = EnvironmentSettingsRoute.Detail(
            environmentId = target.environmentId,
            shellCatalog = null,
            loadingShells = true,
        )
        loadShellCatalog(target.environmentId, showLoading = true)
    }

    override fun navigateToOverview() {
        if (!active) return
        val currentDialog = mutableDialog.value
        if (currentDialog.isBusy()) return
        val previous = (mutableRoute.value as? EnvironmentSettingsRoute.Detail)?.environmentId
        shellLoadJob?.cancel()
        shellRefreshJob?.cancel()
        observedDetailsGeneration = null
        mutableDialog.value = EnvironmentSettingsDialog.Hidden
        mutableReturnFocus.value = previous
        mutableRoute.value = EnvironmentSettingsRoute.Overview
    }

    override fun handleEscape(): Boolean {
        if (!active) return false
        val currentDialog = mutableDialog.value
        if (currentDialog != EnvironmentSettingsDialog.Hidden) {
            dismiss(currentDialog.tokenOrNull() ?: return true)
            return true
        }
        if (mutableRoute.value is EnvironmentSettingsRoute.Detail) {
            navigateToOverview()
            return true
        }
        return false
    }

    override fun edit(environmentId: EnvironmentId) {
        if (!active) return
        if (mutableDialog.value.isBusy()) return
        val latest = writable(environmentId) ?: return
        mutableDialog.value = EnvironmentSettingsDialog.Editing(
            token = issueToken(),
            environmentId = latest.environmentId,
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
        val targetScope = writeScope ?: return
        writable(current.environmentId) ?: return
        if (current.token != token || current.saving) return
        val normalized = try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(current.displayName))
        } catch (invalid: IllegalArgumentException) {
            mutableDialog.update { dialog ->
                if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                    dialog.copy(error = invalid.message ?: invalid.toString())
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
        val targetId = current.environmentId
        operationScope.launch {
            try {
                dependencies.rename(targetId, normalized, targetScope)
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

    override fun requestDelete(environmentId: EnvironmentId) {
        if (!active) return
        if (mutableDialog.value.isBusy()) return
        val latest = writable(environmentId) ?: return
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
        val targetScope = writeScope ?: return
        writable(targetId) ?: return
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                dialog.copy(deleting = true, error = null)
            } else {
                dialog
            }
        }
        operationScope.launch {
            try {
                check(dependencies.revoke(targetId, targetScope)) { "Environment '${targetId.value}' was not revoked." }
                ensureActive()
                if ((mutableRoute.value as? EnvironmentSettingsRoute.Detail)?.environmentId == targetId) {
                    shellLoadJob?.cancel()
                    shellRefreshJob?.cancel()
                    observedDetailsGeneration = null
                    mutableRoute.value = EnvironmentSettingsRoute.Overview
                }
                if (mutableReturnFocus.value == targetId) mutableReturnFocus.value = null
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
        if (!active || writeScope == null) return
        if (mutableDialog.value.isBusy()) return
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
        val targetScope = writeScope ?: return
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
        operationScope.launch {
            try {
                val issued = dependencies.createConnectCommand(
                    displayName = normalizedDisplayName,
                    foreground = foreground,
                    scope = targetScope,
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

    override fun refreshShells(environmentId: EnvironmentId) {
        if (!active) return
        val current = mutableRoute.value as? EnvironmentSettingsRoute.Detail ?: return
        if (current.environmentId != environmentId || current.refreshingShells || current.loadingShells) return
        val latest = writable(environmentId) ?: return
        val targetScope = writeScope ?: return
        if (latest.status != EnvironmentStatus.Online) return
        shellLoadJob?.cancel()
        shellRefreshJob?.cancel()
        mutableRoute.update { route ->
            if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                route.copy(refreshingShells = true, shellError = null)
            } else {
                route
            }
        }
        shellRefreshJob = operationScope.launch {
            try {
                val catalog = dependencies.refreshShells(latest.environmentId, targetScope)
                ensureActive()
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                        route.copy(
                            shellCatalog = catalog,
                            loadingShells = false,
                            refreshingShells = false,
                            shellError = null,
                        )
                    } else {
                        route
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == environmentId) {
                        route.copy(
                            refreshingShells = false,
                            shellError = failure.settingsDiagnostic("Could not refresh scripts"),
                        )
                    } else {
                        route
                    }
                }
            }
        }
    }

    override fun addShell(environmentId: EnvironmentId) {
        if (!active) return
        if (mutableDialog.value.isBusy()) return
        val current = mutableRoute.value as? EnvironmentSettingsRoute.Detail ?: return
        if (current.environmentId != environmentId || current.loadingShells || current.refreshingShells) return
        val latest = writable(environmentId) ?: return
        val catalog = current.shellCatalog ?: return
        val bases = catalog.baseShellNames
        val base = catalog.defaultShell?.takeIf { it in bases } ?: bases.firstOrNull() ?: return
        mutableDialog.value = EnvironmentSettingsDialog.EditingShell(
            token = issueToken(),
            environment = latest,
            catalog = catalog,
            draft = EnvironmentShellDraft(base = base),
        )
    }

    override fun editShell(environmentId: EnvironmentId, shellName: String) {
        if (!active) return
        if (mutableDialog.value.isBusy()) return
        val current = mutableRoute.value as? EnvironmentSettingsRoute.Detail ?: return
        if (current.environmentId != environmentId || current.loadingShells || current.refreshingShells) return
        val latest = writable(environmentId) ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull { it.name == shellName } ?: return
        val spec = shell.spec as? EnvironmentShellSpec.Derived ?: return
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
        val targetScope = writeScope ?: return
        writable(current.environment.environmentId) ?: return
        if (current.token != token || current.saving) return
        val draft = current.draft
        val name = draft.name.trim()
        val validationError = when {
            name.isEmpty() -> "Script name cannot be blank."
            current.originalName == null && current.catalog.shells.any { it.name == name } ->
                "Script '$name' already exists."
            draft.base.isBlank() -> "Select a base interpreter."
            draft.base !in current.catalog.baseShellNames -> "Select a detected built-in interpreter as the base."
            draft.script.isBlank() -> "Script cannot be blank."
            else -> try {
                ShellName(name)
                null
            } catch (failure: IllegalArgumentException) {
                failure.message ?: "Invalid script name."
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
        val envId = current.environment.environmentId
        val request = UpsertEnvironmentShellRequest(
            scope = targetScope,
            environmentId = envId,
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
        operationScope.launch {
            try {
                val updatedCatalog = dependencies.upsertShell(request)
                ensureActive()
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == envId) {
                        route.copy(shellCatalog = updatedCatalog, loadingShells = false, shellError = null)
                    } else {
                        route
                    }
                }
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                        EnvironmentSettingsDialog.Hidden
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.EditingShell && dialog.token == token) {
                        dialog.copy(
                            saving = false,
                            error = failure.settingsDiagnostic("Could not save script"),
                        )
                    } else {
                        dialog
                    }
                }
            }
        }
    }

    override fun requestDeleteShell(environmentId: EnvironmentId, shellName: String) {
        if (!active) return
        if (mutableDialog.value.isBusy()) return
        val current = mutableRoute.value as? EnvironmentSettingsRoute.Detail ?: return
        if (current.environmentId != environmentId || current.loadingShells || current.refreshingShells) return
        val latest = writable(environmentId) ?: return
        val catalog = current.shellCatalog ?: return
        val shell = catalog.shells.firstOrNull {
            it.name == shellName && it.spec is EnvironmentShellSpec.Derived
        } ?: return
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
        val targetScope = writeScope ?: return
        writable(current.environment.environmentId) ?: return
        if (current.token != token || current.deleting) return
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.DeletingShell && dialog.token == token) {
                dialog.copy(deleting = true, error = null)
            } else {
                dialog
            }
        }
        val envId = current.environment.environmentId
        val request = DeleteEnvironmentShellRequest(
            scope = targetScope,
            environmentId = envId,
            name = current.shell.name,
        )
        operationScope.launch {
            try {
                val updatedCatalog = dependencies.deleteShell(request)
                ensureActive()
                mutableRoute.update { route ->
                    if (route is EnvironmentSettingsRoute.Detail && route.environmentId == envId) {
                        route.copy(shellCatalog = updatedCatalog, loadingShells = false, shellError = null)
                    } else {
                        route
                    }
                }
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.DeletingShell && dialog.token == token) {
                        EnvironmentSettingsDialog.Hidden
                    } else {
                        dialog
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.DeletingShell && dialog.token == token) {
                        dialog.copy(
                            deleting = false,
                            error = failure.settingsDiagnostic("Could not delete script"),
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
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
            is EnvironmentSettingsDialog.DeletingShell -> {
                if (current.token == token && !current.deleting) {
                    mutableDialog.value = EnvironmentSettingsDialog.Hidden
                }
            }
        }
    }

    override fun hidePage() {
        if (active) {
            shellLoadJob?.cancel()
            shellRefreshJob?.cancel()
            observedDetailsGeneration = null
            mutableDialog.value = EnvironmentSettingsDialog.Hidden
            mutableRoute.value = EnvironmentSettingsRoute.Overview
            mutableReturnFocus.value = null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        shellLoadJob?.cancel()
        shellRefreshJob?.cancel()
        observedDetailsGeneration = null
        visible.value = emptyList()
        published.value = EnvironmentSettingsState(closed = true)
        mutableDialog.value = EnvironmentSettingsDialog.Hidden
        mutableRoute.value = EnvironmentSettingsRoute.Overview
        mutableReturnFocus.value = null
        owner.cancel()
    }
}

private fun EnvironmentSettingsDialog.isBusy(): Boolean = when (this) {
    EnvironmentSettingsDialog.Hidden -> false
    is EnvironmentSettingsDialog.Editing -> saving
    is EnvironmentSettingsDialog.Deleting -> deleting
    is EnvironmentSettingsDialog.Connecting -> generating
    is EnvironmentSettingsDialog.EditingShell -> saving
    is EnvironmentSettingsDialog.DeletingShell -> deleting
}

private fun EnvironmentSettingsDialog.tokenOrNull(): String? = when (this) {
    EnvironmentSettingsDialog.Hidden -> null
    is EnvironmentSettingsDialog.Editing -> token
    is EnvironmentSettingsDialog.Deleting -> token
    is EnvironmentSettingsDialog.Connecting -> token
    is EnvironmentSettingsDialog.EditingShell -> token
    is EnvironmentSettingsDialog.DeletingShell -> token
}
