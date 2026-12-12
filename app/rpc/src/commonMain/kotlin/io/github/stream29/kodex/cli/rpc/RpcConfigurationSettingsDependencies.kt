package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.cli.settings.ToolWindowSide

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesDependencies
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourcePathPolicy
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceSettingsDependencies
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsDependencies
import io.github.stream29.kodex.app.settings.contract.BuiltInContextSource
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.flow.StateFlow

/** Every admitted field edit uses the original application queue and backend CAS rule. */
internal class RpcConfigurationWrites(
    private val global: RpcGlobalSettings,
    private val accept: (suspend () -> Unit) -> Unit,
) {
    fun <F> edit(
        expected: F,
        select: (BackendSettings) -> F,
        update: (BackendSettings) -> BackendSettings,
    ) = accept {
        check(global.settings.editField(expected, select, update, global::ensureActive)) {
            "The Settings field changed before this edit was applied."
        }
    }
}

internal class RpcContextSourceSettingsDependencies(
    private val global: RpcGlobalSettings,
    override val sources: StateFlow<AgentContextSourceSettings>,
    private val writes: RpcConfigurationWrites,
    override val pathPolicy: ContextSourcePathPolicy,
    private val write: suspend (suspend () -> Unit) -> Unit,
) : ContextSourceSettingsDependencies {

    override fun setBuiltInEnabled(
        source: BuiltInContextSource, expected: Boolean, enabled: Boolean,
    ): SettingsWriteAdmission {
        writes.edit(expected, { it.contextSources.enabled(source) }) {
            it.copy(contextSources = it.contextSources.withEnabled(source, enabled))
        }
        return SettingsWriteAdmission.Accepted
    }

    override suspend fun replaceCustomSources(
        expected: List<AgentContextCustomSource>, updated: List<AgentContextCustomSource>,
    ) {
        val baseline = expected.toList()
        val payload = updated.toList()
        write {
            check(global.settings.editField(baseline, { it.contextSources.customSources }, {
                it.copy(contextSources = it.contextSources.copy(customSources = payload))
            }, global::ensureActive)) { "Context sources changed before the new source was saved." }
        }
    }

    override fun setCustomEnabled(
        original: AgentContextCustomSource, enabled: Boolean,
    ): SettingsWriteAdmission = accepted { writes.edit(original, {
        it.contextSources.customSources.find { item -> item.path == original.path }
    }) { value ->
        value.copy(contextSources = value.contextSources.copy(customSources =
            value.contextSources.customSources.map {
                if (it.path == original.path) it.copy(enabled = enabled) else it
            },
        ))
    } }

    override fun removeCustom(original: AgentContextCustomSource): SettingsWriteAdmission =
        accepted { writes.edit(original, {
            it.contextSources.customSources.find { item -> item.path == original.path }
        }) { value ->
            value.copy(contextSources = value.contextSources.copy(customSources =
                value.contextSources.customSources.filterNot { it.path == original.path },
            ))
        } }

    override fun reportFailure(failure: Throwable) { global.reportOperationFailure("Context source operation failed", failure) }
    override fun dismissFailure() { global.dismissOperationFailure() }

    private inline fun accepted(write: () -> Unit): SettingsWriteAdmission {
        write()
        return SettingsWriteAdmission.Accepted
    }
}

internal class RpcSessionTitleSettingsDependencies(
    private val global: RpcGlobalSettings,
    override val settings: StateFlow<SessionTitleSettings>,
    private val writes: RpcConfigurationWrites,
) : SessionTitleSettingsDependencies {
    override val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
    override fun setProviderId(expected: String?, providerId: String?) =
        writes.edit(expected, { it.sessionTitle.providerId }) {
            it.copy(sessionTitle = it.sessionTitle.copy(providerId = providerId))
        }
    override fun setModel(expected: OpenAiModelId, model: OpenAiModelId) =
        writes.edit(expected, { it.sessionTitle.model }) {
            it.copy(sessionTitle = it.sessionTitle.copy(model = model))
        }
    override fun setReasoningEffort(
        expected: ReasoningEffort, reasoningEffort: ReasoningEffort,
    ) = writes.edit(expected, { it.sessionTitle.reasoningEffort }) {
        it.copy(sessionTitle = it.sessionTitle.copy(reasoningEffort = reasoningEffort))
    }
    override fun reportFailure(failure: Throwable) { global.reportOperationFailure("Session title settings operation failed", failure) }
    override fun dismissFailure() { global.dismissOperationFailure() }
}

internal class RpcApplicationPreferencesDependencies(
    private val global: RpcGlobalSettings,
    override val newLineKey: StateFlow<NewLineKey>,
    private val accept: (suspend () -> Unit) -> Unit,
) : ApplicationPreferencesDependencies {
    override val widths: StateFlow<Pair<Int, Int>> = global.sidebarWidths
    override fun setLeftWidth(columns: Int) { global.resizeSidebar(ToolWindowSide.Left, columns.toDouble()) }
    override fun setRightWidth(columns: Int) { global.resizeSidebar(ToolWindowSide.Right, columns.toDouble()) }
    override fun setNewLineKey(newLineKey: NewLineKey) =
        accept { global.frontend.update { it.copy(newLineKey = newLineKey) } }
    override fun reportFailure(failure: Throwable) { global.reportOperationFailure("Preferences operation failed", failure) }
    override fun dismissFailure() { global.dismissOperationFailure() }
}

private fun AgentContextSourceSettings.enabled(source: BuiltInContextSource): Boolean = when (source) {
    BuiltInContextSource.AgentsHome -> agentsHomeEnabled
    BuiltInContextSource.KodexHome -> kodexHomeEnabled
    BuiltInContextSource.CodexHome -> codexHomeEnabled
    BuiltInContextSource.GitRoot -> gitRootEnabled
    BuiltInContextSource.WorkingDirectory -> workingDirectoryEnabled
}

private fun AgentContextSourceSettings.withEnabled(
    source: BuiltInContextSource, enabled: Boolean,
): AgentContextSourceSettings = when (source) {
    BuiltInContextSource.AgentsHome -> copy(agentsHomeEnabled = enabled)
    BuiltInContextSource.KodexHome -> copy(kodexHomeEnabled = enabled)
    BuiltInContextSource.CodexHome -> copy(codexHomeEnabled = enabled)
    BuiltInContextSource.GitRoot -> copy(gitRootEnabled = enabled)
    BuiltInContextSource.WorkingDirectory -> copy(workingDirectoryEnabled = enabled)
}
