@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.NewSessionWorkspace
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Minimal ACP client catalog/probe port for New Session workspace targets. */
public interface NewSessionAcpClientsPort {
    public suspend fun listClientConfigs(): List<AcpClientConfig>
    public suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String): AcpClientConfig
}

public expect class DefaultNewSessionViewModelFactory(
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    models: StateFlow<List<ModelInfo>>,
    sessions: PersistedSessionViewModelRegistry,
    createRuntimeConfiguration: (NewSessionViewModel, CoroutineScope) -> RuntimeConfigurationViewModel,
    scope: CoroutineScope,
    acpClients: NewSessionAcpClientsPort? = null,
) : NewSessionViewModelFactory {
    override fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel
}

/**
 * Exact owner-bound draft operations. Submission admits only the captured Composer revision;
 * it must not replay accepted writes or consume a later cwd/edit after cancellation or recovery.
 */
public interface NewSessionDraftPort : AutoCloseable {
    public val settings: StateFlow<NewSessionDraftSettings>
    public val composer: ComposerViewModel
    public val providerCatalog: StateFlow<List<ProviderCatalogEntry>>
        get() = defaultAgentProviderCatalogState()
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
    public val workspace: StateFlow<NewSessionWorkspace>?
        get() = null
    public val environments: StateFlow<List<EnvironmentDescriptor>>
        get() = defaultSessionCatalogEnvironmentsState()
    public suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    )
    public suspend fun <F> editResponses(
        select: (AgentProviderSelection.Responses) -> F,
        replace: (AgentProviderSelection.Responses) -> AgentProviderSelection.Responses,
    ): Unit = editDefaults(
        { value -> (value.providerConfig as? AgentProviderSelection.Responses)?.let { true to select(it) } },
        { value ->
            val provider = value.providerConfig as? AgentProviderSelection.Responses
            checkNotNull(provider) { "The default runner is no longer Responses." }
            value.copy(providerConfig = replace(provider))
        },
    )
    public fun updateWorkingDirectory(path: String)
    public fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        updateWorkingDirectory(path)
    }
    public suspend fun selectEnvironment(environmentId: String): Unit = Unit
    public suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?) {
        require(target is WorkspaceTarget.BuiltIn)
        if (directory == null) selectEnvironment(target.environmentId)
        else updateEnvironmentAndDirectory(target.environmentId, directory)
    }
    public suspend fun <T> submit(expectedRevision: Long, open: suspend (AgentId) -> T): T?
    public suspend fun <T> submitAcp(
        expectedRevision: Long,
        clientConfigId: String,
        configOverrides: Map<String, String>,
        open: suspend (AgentId) -> T,
    ): T? = null
    override fun close()
}
