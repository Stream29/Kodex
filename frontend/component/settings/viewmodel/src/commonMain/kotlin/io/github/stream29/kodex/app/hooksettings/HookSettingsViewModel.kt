package io.github.stream29.kodex.app.hooksettings

import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.NotificationHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createHookSettingsViewModel(
    dependencies: HookSettingsDependencies,
    ownerScope: CoroutineScope,
): HookSettingsViewModel = DefaultHookSettingsViewModel(dependencies, ownerScope)

private class DefaultHookSettingsViewModel(
    private val dependencies: HookSettingsDependencies,
    ownerScope: CoroutineScope,
) : HookSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(HookSettingsState(
        hooks = dependencies.hooks.value,
        supportedTypes = dependencies.supportedTypes,
        environments = dependencies.environments.value,
    ))
    override val state: StateFlow<HookSettingsState> = mutable.asStateFlow()
    private var editor: HookEditHandle? = null

    init {
        scope.launch {
            dependencies.hooks.collect { hooks ->
                val dialog = mutable.value.dialog
                mutable.value = mutable.value.copy(hooks = hooks, dialog =
                    if (dialog is HookSettingsDialog.Details) {
                        hooks.find { it.name == dialog.hook.name }?.let { dialog.copy(hook = it) }
                            ?: HookSettingsDialog.Hidden
                    } else dialog,
                )
            }
        }
        scope.launch {
            dependencies.environments.collect { environments ->
                mutable.value = mutable.value.copy(environments = environments)
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private val active: Boolean get() = owner.isActive && !mutable.value.closed
    override fun add() { if (active) openEditor(null) }
    override fun details(name: String) {
        if (!active) return
        val hook = mutable.value.hooks.find { it.name == name } ?: return
        clearDialog()
        mutable.value = mutable.value.copy(dialog = HookSettingsDialog.Details(HookDialogToken(), hook))
    }
    override fun edit(token: HookDialogToken) {
        val current = mutable.value.dialog as? HookSettingsDialog.Details ?: return
        if (active && current.token === token) openEditor(current.hook.name, token)
    }
    private fun openEditor(name: String?, token: HookDialogToken? = null) {
        val handle = try {
            checkNotNull(dependencies.captureEditor(name)) { "Hook '$name' is no longer available." }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (!active) return
            if (token == null) dependencies.reportFailure(failure)
            else {
                val current = mutable.value.dialog as? HookSettingsDialog.Details
                if (current?.token === token) {
                    mutable.value = mutable.value.copy(dialog = current.copy(error = failure.settingsDiagnostic("Edit Hook")))
                }
            }
            return
        }
        if (!active) { handle.release(); return }
        clearDialog()
        editor = handle
        val original = handle.original
        val defaultEnvId = mutable.value.environments
            .firstOrNull { it.status != EnvironmentStatus.Revoked }
            ?.environmentId?.value
            .orEmpty()
        mutable.value = mutable.value.copy(dialog = HookSettingsDialog.Editing(
            HookDialogToken(), original?.name,
            original?.let { HookEditorDraft(it.name, it.command, it.types, it.environmentId) }
                ?: HookEditorDraft(types = dependencies.supportedTypes, environmentId = defaultEnvId),
        ))
    }
    override fun requestDelete(token: HookDialogToken) {
        val current = mutable.value.dialog as? HookSettingsDialog.Details ?: return
        if (!active || current.token !== token) return
        mutable.value = mutable.value.copy(dialog = HookSettingsDialog.Deleting(HookDialogToken(), current.hook))
    }
    override fun updateDraft(token: HookDialogToken, update: (HookEditorDraft) -> HookEditorDraft) {
        val current = mutable.value.dialog as? HookSettingsDialog.Editing ?: return
        if (active && current.token === token && !current.saving) {
            mutable.value = mutable.value.copy(dialog = current.copy(draft = update(current.draft), error = null))
        }
    }
    override fun save(token: HookDialogToken) {
        val current = mutable.value.dialog as? HookSettingsDialog.Editing ?: return
        if (!active || current.token !== token || current.saving) return
        val handle = editor ?: return
        val draft = current.draft
        val updated = try {
            val name = draft.name.trim()
            val environmentId = draft.environmentId.trim()
            val original = handle.original
            require(name.isNotEmpty()) { "Hook name is required." }
            require(name == original?.name || dependencies.hooks.value.none { it.name == name }) {
                "A Hook named '$name' already exists."
            }
            require(environmentId.isNotEmpty()) { "Target environment is required." }
            if (original == null || environmentId != original.environmentId) {
                val available = mutable.value.environments.any {
                    it.environmentId.value == environmentId && it.status != EnvironmentStatus.Revoked
                }
                require(available) { "Target environment is unavailable." }
            }
            require(draft.command.isNotBlank()) { "Command is required." }
            require(draft.types.all { it in dependencies.supportedTypes }) { "Unsupported Hook type for this owner." }
            NotificationHook(name, draft.types, draft.command, environmentId)
        } catch (failure: IllegalArgumentException) {
            mutable.value = mutable.value.copy(dialog = current.copy(error = failure.message))
            return
        }
        mutable.value = mutable.value.copy(dialog = current.copy(saving = true, error = null))
        write(token, "Save Hook", { error -> current.copy(error = error) }) {
            handle.save(updated)
        }
    }
    override fun confirmDelete(token: HookDialogToken) {
        val current = mutable.value.dialog as? HookSettingsDialog.Deleting ?: return
        if (!active || current.token !== token || current.deleting) return
        mutable.value = mutable.value.copy(dialog = current.copy(deleting = true, error = null))
        write(token, "Delete Hook", { error -> current.copy(error = error) }) {
            dependencies.delete(current.original)
        }
    }
    private fun write(
        token: HookDialogToken,
        operation: String,
        restore: (String?) -> HookSettingsDialog,
        action: suspend () -> Unit,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var error: String? = null
            try {
                action()
                ensureActive()
                if (active && mutable.value.dialog.tokenOrNull() === token) clearDialog()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                error = failure.settingsDiagnostic(operation)
            } finally {
                if (active && mutable.value.dialog.tokenOrNull() === token) {
                    mutable.value = mutable.value.copy(dialog = restore(error))
                }
            }
        }
    }
    override fun dismiss(token: HookDialogToken) {
        val current = mutable.value.dialog
        if (!active || token !== current.tokenOrNull()) return
        if ((current as? HookSettingsDialog.Editing)?.saving == true) return
        if ((current as? HookSettingsDialog.Deleting)?.deleting == true) return
        clearDialog()
    }
    override fun hidePage() { if (active) clearDialog() }
    private fun clearDialog() {
        editor?.release()
        editor = null
        mutable.value = mutable.value.copy(dialog = HookSettingsDialog.Hidden)
    }
    override fun close() {
        if (mutable.value.closed) return
        clearDialog()
        mutable.value = mutable.value.copy(closed = true)
        owner.cancel()
    }
}

private fun HookSettingsDialog.tokenOrNull(): HookDialogToken? = when (this) {
    HookSettingsDialog.Hidden -> null
    is HookSettingsDialog.Details -> token
    is HookSettingsDialog.Editing -> token
    is HookSettingsDialog.Deleting -> token
}
