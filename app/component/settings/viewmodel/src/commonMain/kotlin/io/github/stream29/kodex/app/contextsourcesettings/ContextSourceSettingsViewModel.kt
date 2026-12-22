package io.github.stream29.kodex.app.contextsourcesettings

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.BuiltInContextSource
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createContextSourceSettingsViewModel(
    dependencies: ContextSourceSettingsDependencies, ownerScope: CoroutineScope,
): ContextSourceSettingsViewModel = DefaultContextSourceSettingsViewModel(dependencies, ownerScope)

private class DefaultContextSourceSettingsViewModel(
    private val dependencies: ContextSourceSettingsDependencies,
    ownerScope: CoroutineScope,
) : ContextSourceSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(ContextSourceSettingsState(
        sources = dependencies.sources.value,
    ))
    override val state: StateFlow<ContextSourceSettingsState> = mutable.asStateFlow()
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    init {
        scope.launch {
            dependencies.sources.collect { if (active) mutable.value = mutable.value.copy(sources = it) }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun add() {
        if (!active) return
        mutable.value = mutable.value.copy(
            dialog = ContextSourceSettingsDialog.Adding(ContextSourceDialogToken()),
        )
    }

    private fun adding(token: ContextSourceDialogToken): ContextSourceSettingsDialog.Adding? =
        (mutable.value.dialog as? ContextSourceSettingsDialog.Adding)
            ?.takeIf { active && it.token === token }

    override fun updateDraft(token: ContextSourceDialogToken, path: String) {
        val current = adding(token) ?: return
        if (current.submitting) return
        mutable.value = mutable.value.copy(dialog = current.copy(draft = path, error = null))
    }

    override fun save(token: ContextSourceDialogToken) {
        val current = adding(token) ?: return
        if (current.submitting) return
        val path = current.draft.trim()
        if (!path.isContextRootSpelling()) {
            error(token, "Enter an absolute path, ~, or ~/path.")
            return
        }
        if (path.trimEnd('/') in setOf("~/.agents", "~/.kodex", "~/.codex")) {
            error(token, "This path is already a built-in context source.")
            return
        }
        val original = dependencies.sources.value.customSources.toList()
        val duplicate = original.indexOfFirst { it.path.trim() == path }
        val updated = if (duplicate < 0) original + AgentContextCustomSource(path)
        else original.mapIndexed { index, source -> if (index == duplicate) source.copy(enabled = true) else source }
        mutable.value = mutable.value.copy(dialog = current.copy(submitting = true, error = null))
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                dependencies.replaceCustomSources(original, updated)
                dismiss(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error(token, failure.settingsDiagnostic("Could not add '$path'"))
            } finally {
                adding(token)?.let { mutable.value = mutable.value.copy(dialog = it.copy(submitting = false)) }
            }
        }
    }

    private fun error(token: ContextSourceDialogToken, message: String) {
        val current = adding(token) ?: return
        mutable.value = mutable.value.copy(dialog = current.copy(error = message))
    }

    override fun setBuiltInEnabled(source: BuiltInContextSource, enabled: Boolean) {
        if (!active) return
        val expected = dependencies.sources.value.enabled(source)
        admit { dependencies.setBuiltInEnabled(source, expected, enabled) }
    }

    override fun setCustomEnabled(path: String, enabled: Boolean) {
        if (!active) return
        val original = dependencies.sources.value.customSources.find { it.path == path } ?: return
        admit { dependencies.setCustomEnabled(original, enabled) }
    }

    override fun removeCustom(path: String) {
        if (!active) return
        val original = dependencies.sources.value.customSources.find { it.path == path } ?: return
        admit { dependencies.removeCustom(original) }
    }

    private fun admit(write: () -> SettingsWriteAdmission) {
        try {
            val admission = write()
            if (admission is SettingsWriteAdmission.Rejected) {
                dependencies.reportFailure(IllegalStateException(admission.message))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun dismiss(token: ContextSourceDialogToken) {
        val current = adding(token) ?: return
        if (current.submitting) return
        mutable.value = mutable.value.copy(dialog = ContextSourceSettingsDialog.Hidden)
    }
    override fun hidePage() {
        if (!active) return
        mutable.value = mutable.value.copy(dialog = ContextSourceSettingsDialog.Hidden)
    }
    override fun dismissFailure() { if (active) dependencies.dismissFailure() }
    override fun close() {
        if (mutable.value.closed) return
        mutable.value = mutable.value.copy(dialog = ContextSourceSettingsDialog.Hidden, closed = true)
        owner.cancel()
    }
}

private fun String.isContextRootSpelling(): Boolean =
    '\u0000' !in this && (this == "~" || startsWith("~/") || startsWith('/') || startsWith("\\\\") ||
        (length >= 3 && this[0].lowercaseChar() in 'a'..'z' && this[1] == ':' && this[2] in "/\\"))

private fun AgentContextSourceSettings.enabled(source: BuiltInContextSource): Boolean = when (source) {
    BuiltInContextSource.AgentsHome -> agentsHomeEnabled
    BuiltInContextSource.KodexHome -> kodexHomeEnabled
    BuiltInContextSource.CodexHome -> codexHomeEnabled
    BuiltInContextSource.GitRoot -> gitRootEnabled
    BuiltInContextSource.WorkingDirectory -> workingDirectoryEnabled
}
