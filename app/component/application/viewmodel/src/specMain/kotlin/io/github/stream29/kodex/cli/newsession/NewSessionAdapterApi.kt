@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val emptyDraftLocalOverridesState: StateFlow<NewSessionLocalOverrides?> = MutableStateFlow(null)

/** ACP client catalog and probe operations for the New Session provider. */
public interface NewSessionAcpClientsPort {
    public suspend fun listClientConfigs(): List<AcpClientConfig>
    public suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String): AcpClientConfig
    public fun reportFailure(failure: Throwable): Unit
}

public expect class DefaultNewSessionViewModelFactory(
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    models: StateFlow<List<ModelInfo>>,
    sessions: AgentTabRegistry,
    scope: CoroutineScope,
    acpClients: NewSessionAcpClientsPort? = null,
) : NewSessionViewModelFactory {
    override fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel
}

/**
 * Exact owner-bound draft operations. Submission admits only the captured Composer revision;
 * it must not replay accepted writes or consume a later cwd/edit after cancellation or recovery.
 * Call the supplied open callback with the definitive creation receipt before admitting the
 * first Turn. After 202, consume the captured draft without waiting for Turn execution.
 */
public interface NewSessionDraftPort : AutoCloseable {
    /** Forget a pending first submission to this root when its tab closes. Keep the editable draft. */
    public fun detachFirstSubmit(rootAgentId: AgentId): Unit = Unit
    public val localOverrides: StateFlow<NewSessionLocalOverrides?>
        get() = emptyDraftLocalOverridesState
    public fun restoreLocalOverrides(
        overrides: NewSessionLocalOverrides,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit
    public val settings: StateFlow<NewSessionDraftSettings>
    public val composer: ComposerViewModel
    public val providerCatalog: StateFlow<List<ProviderCatalogEntry>>
        get() = defaultAgentProviderCatalogState()
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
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
    public fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig)
    public fun updateWorkingDirectory(path: String)
    public fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        updateWorkingDirectory(path)
    }
    public suspend fun selectEnvironment(environmentId: String): Unit = Unit
    /**
     * Evaluates [canSubmit] inside the submission lock against the synchronously captured
     * [NewSessionDraftSettings] snapshot; returns `null` without consuming any pending first
     * submission or clearing the draft when [canSubmit] returns `false`.
     */
    public suspend fun <T> submit(
        expectedRevision: Long,
        canSubmit: (NewSessionDraftSettings) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T?
    override fun close()
}
