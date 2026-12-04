package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val mutableRevoking = MutableStateFlow<Set<EnvironmentId>>(emptySet())
    private val mutableDialog = MutableStateFlow<EnvironmentSettingsDialog>(EnvironmentSettingsDialog.Hidden)
    private val mutableClosed = MutableStateFlow(false)

    override val environments: StateFlow<List<EnvironmentDescriptor>> = dependencies.environments
        .map(::visibleEnvironments)
        .stateIn(scope, SharingStarted.Eagerly, visibleEnvironments(dependencies.environments.value))

    override val revokingEnvironmentIds: StateFlow<Set<EnvironmentId>> = mutableRevoking.asStateFlow()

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
        if (!owner.isActive) close()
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
    }

    override fun details(environmentId: EnvironmentId) {
        if (!active) return
        val target = environments.value.firstOrNull { it.environmentId == environmentId } ?: return
        mutableDialog.value = EnvironmentSettingsDialog.Details(
            token = issueToken(),
            environment = target,
        )
    }

    override fun edit(token: String) {
        if (!active) return
        val current = mutableDialog.value as? EnvironmentSettingsDialog.Details ?: return
        if (current.token != token) return
        val latest = environments.value.firstOrNull { it.environmentId == current.environment.environmentId } ?: return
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
                dependencies.dismissFailure()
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
                dependencies.reportFailure(failure)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Editing && dialog.token == token) {
                        dialog.copy(saving = false, error = failure.message ?: "Failed to rename environment.")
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
        var admitted = false
        mutableRevoking.update { existing ->
            if (targetId in existing) existing else {
                admitted = true
                existing + targetId
            }
        }
        if (!admitted) return
        mutableDialog.update { dialog ->
            if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                dialog.copy(deleting = true, error = null)
            } else {
                dialog
            }
        }
        scope.launch {
            try {
                dependencies.revoke(targetId)
                dependencies.dismissFailure()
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
                dependencies.reportFailure(failure)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Deleting && dialog.token == token) {
                        dialog.copy(deleting = false, error = failure.message ?: "Failed to remove environment.")
                    } else {
                        dialog
                    }
                }
            } finally {
                mutableRevoking.update { it - targetId }
            }
        }
    }

    override fun connect() {
        if (!active) return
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
                dependencies.dismissFailure()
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
                dependencies.reportFailure(failure)
                mutableDialog.update { dialog ->
                    if (dialog is EnvironmentSettingsDialog.Connecting && dialog.token == token) {
                        dialog.copy(
                            generating = false,
                            error = failure.message ?: "Failed to generate connect command.",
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
        mutableDialog.update { current ->
            when (current) {
                EnvironmentSettingsDialog.Hidden -> current
                is EnvironmentSettingsDialog.Details -> if (current.token == token) EnvironmentSettingsDialog.Hidden else current
                is EnvironmentSettingsDialog.Editing -> if (current.token == token && !current.saving) EnvironmentSettingsDialog.Hidden else current
                is EnvironmentSettingsDialog.Deleting -> if (current.token == token && !current.deleting) EnvironmentSettingsDialog.Hidden else current
                is EnvironmentSettingsDialog.Connecting -> if (current.token == token && !current.generating) EnvironmentSettingsDialog.Hidden else current
            }
        }
    }

    override fun revokeEnvironment(environmentId: EnvironmentId) {
        if (!active) return
        val current = dependencies.environments.value.firstOrNull { it.environmentId == environmentId } ?: return
        if (current.status == EnvironmentStatus.Revoked) return
        var admitted = false
        mutableRevoking.update { existing ->
            if (environmentId in existing) existing else {
                admitted = true
                existing + environmentId
            }
        }
        if (!admitted) return
        scope.launch {
            try {
                dependencies.revoke(environmentId)
                dependencies.dismissFailure()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                dependencies.reportFailure(failure)
            } finally {
                mutableRevoking.update { it - environmentId }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        mutableClosed.value = true
        mutableDialog.value = EnvironmentSettingsDialog.Hidden
        mutableRevoking.value = emptySet()
        owner.cancel()
    }
}
