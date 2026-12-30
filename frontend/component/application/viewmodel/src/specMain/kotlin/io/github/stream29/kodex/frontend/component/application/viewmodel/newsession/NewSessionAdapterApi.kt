@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val emptyDraftLocalOverridesState: StateFlow<NewSessionLocalOverrides?> = MutableStateFlow(null)
/**
 * Captured identity of a retained pending root first submission whose identity still matches
 * the current draft location and source (independent of whether the current catalog can send).
 *
 * @property legacyReference Original legacy shared-default reference when [followProvider] is
 *   `true` for a legacy default; `null` for current or explicitly selected providers.
 */
public data class PendingFirstSubmit(
    public val rootAgentId: AgentId,
    public val cwd: AgentCwd,
    public val capturedProvider: LlmConfig,
    public val followProvider: Boolean,
    public val legacyReference: LegacyRunnerRef? = null,
)

/**
 * Immutable same-frame read snapshot derived once from the draft's shared source, location,
 * provider catalog, ACP client catalog, environments, and matching pending first submission.
 *
 * @property acpClients Loaded ACP client configs for this frame; `null` while not yet loaded.
 * @property pendingFirstSubmit Matching pending root identity for this frame; `null` when none matches.
 */
public data class NewSessionDraftFrame(
    public val settings: NewSessionDraftSettings,
    public val environmentId: String,
    public val environments: List<EnvironmentDescriptor>,
    public val providerCatalog: List<ProviderCatalogEntry>,
    public val acpClients: List<AcpClientConfig>?,
    public val pendingFirstSubmit: PendingFirstSubmit? = null,
)

/** ACP client catalog and probe operations for the New Session provider. */
public interface NewSessionAcpClientsPort {
    public suspend fun listClientConfigs(): List<AcpClientConfig>
    public suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String): AcpClientConfig
    public fun reportFailure(failure: Throwable): Unit
}

/**
 * Optional [NewSessionAcpClientsPort] specialization that publishes settled draft catalog
 * snapshots directly through [clientConfigs], including background refreshes and draft failures.
 */
public interface ObservableNewSessionAcpClientsPort : NewSessionAcpClientsPort {
    public val clientConfigs: StateFlow<List<AcpClientConfig>?>
}

public expect class DefaultNewSessionViewModelFactory(
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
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
    /** Single same-frame snapshot driving settings, submission gating, pending retry, and runtime inputs. */
    public val frame: StateFlow<NewSessionDraftFrame>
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
    /**
     * Replaces only this draft's local provider override with the complete [configuration]
     * (never writing shared settings or sending A61). Distinguishes explicit selection from
     * following shared defaults even when [configuration] equals the current default.
     */
    public fun selectProvider(expectedCwd: AgentCwd?, configuration: LlmConfig)
    public fun updateWorkingDirectory(path: String)
    public fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        updateWorkingDirectory(path)
    }
    public suspend fun selectEnvironment(environmentId: String): Unit = Unit
    /**
     * Creates a new root or retries a matching pending first submission inside the submission lock.
     * When creating a new root, evaluates [canSubmit] against the synchronously captured
     * [NewSessionDraftFrame] snapshot without re-assembling catalogs, and returns `null`
     * without consuming any pending first submission or clearing the draft when [canSubmit] returns `false`.
     * When a matching pending first submission already exists, bypasses draft-preference [canSubmit]
     * and session creation, preserves the root and draft if a followed legacy default does not
     * resolve back to its captured configuration, reopens the original root, and admits A57 only if
     * that root's synced A67 state, actual current [LlmConfig], and catalog qualification match
     * the creation-captured value at the original revert clock.
     */
    public suspend fun <T> submit(
        expectedRevision: Long,
        canSubmit: (NewSessionDraftFrame) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T?
    override fun close()
}
