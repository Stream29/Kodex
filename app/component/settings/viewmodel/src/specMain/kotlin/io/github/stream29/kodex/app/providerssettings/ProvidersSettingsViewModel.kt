@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * Host-owned read sources and backend mutation ports for `Settings > Providers`,
 * unifying cloud providers (ChatGPT OAuth and Codex API Relay), ACP client profiles,
 * per-provider model catalogs/usage, and global cloud tool routing.
 *
 * Closing the child releases its observations and in-flight UI waits only; it never closes
 * these borrowed host sources.
 */
public interface ProvidersSettingsDataSource {
    /** Per-provider summaries paired with their isolated model catalogs and statuses. */
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>

    /** Global cloud tool routing settings (`BackendSettings.toolRouting`). */
    public val toolRouting: StateFlow<ToolRoutingSettings>

    /** Execution environment inventory for binding ACP clients and online/offline badges. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /** Application-owned shared failure flag. */
    public val operationFailure: StateFlow<Boolean>

    /** Request opening the host OAuth / Device Code login overlay for [target]. */
    public fun openChatGptOAuthLogin(target: OpenAiOAuthTarget): Unit

    /** Create or update a `CodexApi` relay provider. */
    public suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary

    /** Update mutable settings of an existing provider (OAuth or CodexApi). */
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary

    /** Delete a cloud provider by id. */
    public suspend fun deleteProvider(providerId: String): Boolean

    /** Test connectivity against a provider's `/models` endpoint. */
    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult

    /** Explicitly refresh one provider's isolated model catalog. */
    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult

    /** Observe per-provider ChatGPT OAuth account usage without leaking tokens. */
    public fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState>

    /** Trigger a backend account-usage refresh for one ChatGPT OAuth provider. */
    public suspend fun refreshProviderAccountUsage(providerId: String): Unit

    /** Consume an explicitly selected and confirmed usage reset credit for one OAuth provider. */
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome

    /** List registered ACP client profiles. */
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>

    /** Create or update an ACP client profile. */
    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig

    /** Delete an ACP client profile by id. */
    public suspend fun deleteAcpClientConfig(id: String): Boolean

    /** Probe live config options from an online ACP client profile. */
    public suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig

    /** Admit a CAS update to `BackendSettings.toolRouting`. */
    public fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings): Boolean

    /** Report a non-cancellation failure to the shared host failure authority. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledge the shared failure authority. */
    public fun dismissFailure(): Unit
}

/** Transient connectivity-test status for one cloud provider. */
public sealed interface ProviderConnectionTestState {
    public data object Testing : ProviderConnectionTestState
    public data class Completed(public val result: TestProviderConnectionResult) : ProviderConnectionTestState
    public data class Failed(public val message: String) : ProviderConnectionTestState
}

/** Per-provider manual model catalog refresh state. */
public data class ProviderModelRefreshState(
    public val refreshing: Boolean = false,
    public val lastOutcome: ModelCatalogRefreshOutcome? = null,
    public val retryAfterAt: Instant? = null,
    public val error: String? = null,
)

/** Selectable compaction strategy variant for provider editors and details modals. */
public enum class CompactionStrategyKind {
    RemoteV2,
    LocalSummary,
    Disabled,
}

/** Mutable modal draft for adding a Codex API provider or editing an existing provider. */
public data class ProviderEditorDraft(
    public val providerId: String? = null,
    public val protocol: ProviderProtocol = ProviderProtocol.CodexApi,
    public val label: String = "",
    public val baseUrl: String = "",
    public val apiKey: String = "",
    public val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    public val compactionKind: CompactionStrategyKind = CompactionStrategyKind.LocalSummary,
    public val summaryModel: String = "",
    public val imageModel: String = "",
    public val customModelsText: String = "",
) {
    public val isNew: Boolean get() = providerId == null
}

/** Mutable modal draft for adding or editing an ACP client profile. */
public data class AcpClientEditorDraft(
    public val clientId: String? = null,
    public val name: String = "",
    public val environmentId: String = "",
    public val command: String = "",
    public val argsText: String = "",
    public val defaults: Map<String, String> = emptyMap(),
    public val cachedConfigOptions: List<AcpConfigOption> = emptyList(),
) {
    public val isNew: Boolean get() = clientId == null
}

/** Active modal surface owned by `ProvidersSettingsViewModel`. */
public sealed interface ProvidersSettingsDialog {
    public data object Hidden : ProvidersSettingsDialog

    public data class ProviderDetails(
        public val token: Long,
        public val providerId: String,
        public val usage: SettingsAccountUsageState = SettingsAccountUsageState.Unavailable,
        public val updating: Boolean = false,
        public val error: String? = null,
    ) : ProvidersSettingsDialog

    public data class EditProvider(
        public val token: Long,
        public val draft: ProviderEditorDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersSettingsDialog

    public data class DeleteProvider(
        public val token: Long,
        public val provider: ProviderSummary,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : ProvidersSettingsDialog

    public data class AcpClientDetails(
        public val token: Long,
        public val clientId: String,
        public val probing: Boolean = false,
        public val probeError: String? = null,
        public val probedOptionNames: List<String>? = null,
    ) : ProvidersSettingsDialog

    public data class EditAcpClient(
        public val token: Long,
        public val draft: AcpClientEditorDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersSettingsDialog

    public data class DeleteAcpClient(
        public val token: Long,
        public val client: AcpClientConfig,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : ProvidersSettingsDialog
}

/** Complete read-only UI projection for `Settings > Providers`. */
public data class ProvidersSettingsState(
    public val providerCatalogs: List<ProviderCatalogEntry> = emptyList(),
    public val acpClients: List<AcpClientConfig> = emptyList(),
    public val acpClientsLoading: Boolean = false,
    public val acpClientsError: String? = null,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val toolRouting: ToolRoutingSettings = ToolRoutingSettings(),
    public val testStates: Map<String, ProviderConnectionTestState> = emptyMap(),
    public val catalogRefreshStates: Map<String, ProviderModelRefreshState> = emptyMap(),
    public val dialog: ProvidersSettingsDialog = ProvidersSettingsDialog.Hidden,
    public val operationFailure: Boolean = false,
    public val closed: Boolean = false,
) {
    public val providers: List<ProviderSummary>
        get() = providerCatalogs.map { it.provider }

    public val webSearchProviders: List<ProviderSummary>
        get() = providers.filter { ProviderCapability.WebSearch in it.capabilities }

    public val imageProviders: List<ProviderSummary>
        get() = providers.filter { ProviderCapability.Image in it.capabilities }
}

/**
 * Dispatcher-confined interaction owner for `Settings > Providers`.
 *
 * Manages three sections:
 * 1. Cloud Providers (ChatGPT OAuth & Codex API Relay), including details, capabilities,
 *    compaction strategy, model catalog refresh, connection test, OAuth relogin/usage/reset,
 *    create/edit, and delete.
 * 2. ACP clients, including add/edit/probe/delete.
 * 3. Tool routing (Web search & Image generation providers persisted via `BackendSettings.toolRouting`).
 */
public interface ProvidersSettingsViewModel : AutoCloseable {
    public val state: StateFlow<ProvidersSettingsState>

    /** Active per-provider usage reset modal child when opened from an OAuth provider's details. */
    public val usageReset: StateFlow<UsageResetViewModel?>

    /** Activates page-entry refresh for ACP clients. */
    public fun showPage(): Unit

    /** Dismisses unaccepted modal interactions when navigating away from `Providers`. */
    public fun hidePage(): Unit

    /** Dismisses only the modal matching [token]. */
    public fun dismissDialog(token: Long): Unit

    /** Acknowledges the shared failure authority. */
    public fun dismissFailure(): Unit

    /** Starts ChatGPT OAuth / Device Code login flow for a new provider. */
    public fun requestAddChatGptOAuth(label: String? = null): Unit

    /** Starts ChatGPT OAuth re-login flow for an existing [providerId]. */
    public fun requestReloginProvider(providerId: String): Unit

    /** Opens the Add Codex API provider modal. */
    public fun openAddCodexApi(): Unit

    /** Opens the Provider Details modal for [providerId]. */
    public fun openProviderDetails(providerId: String): Unit

    /** Opens the Edit Provider modal for [providerId]. */
    public fun openEditProvider(providerId: String): Unit

    /** Updates the active provider editor draft matching [token]. */
    public fun updateProviderDraft(token: Long, transform: (ProviderEditorDraft) -> ProviderEditorDraft): Unit

    /** Validates and persists the provider editor draft matching [token]. */
    public fun saveProviderDraft(token: Long): Unit

    /** Toggles one [capability] on [providerId] while enforcing protocol bounds and non-empty set. */
    public fun toggleProviderCapability(providerId: String, capability: ProviderCapability, enabled: Boolean): Unit

    /** Updates the compaction strategy cohesive to [providerId]. */
    public fun setProviderCompactionStrategy(providerId: String, strategy: ProviderCompactionStrategy): Unit

    /** Runs a `/models` connectivity test for [providerId]. */
    public fun testProviderConnection(providerId: String): Unit

    /** Refreshes the isolated model catalog for [providerId]. */
    public fun refreshProviderModels(providerId: String): Unit

    /** Refreshes OAuth account usage for [providerId]. */
    public fun refreshProviderUsage(providerId: String): Unit

    /** Opens the per-provider usage reset modal for an OAuth [providerId]. */
    public fun requestProviderUsageReset(providerId: String): Unit

    /** Dismisses the active per-provider usage reset modal unless consumption is active. */
    public fun dismissUsageReset(): Unit

    /** Opens delete confirmation for [providerId]. */
    public fun requestDeleteProvider(providerId: String): Unit

    /** Confirms provider deletion for the modal matching [token]. */
    public fun confirmDeleteProvider(token: Long): Unit

    /** Reloads registered ACP client profiles from the data source. */
    public fun refreshAcpClients(): Unit

    /** Opens the Add ACP client modal. */
    public fun openAddAcpClient(defaultEnvironmentId: String? = null): Unit

    /** Opens the ACP client details modal for [clientId]. */
    public fun openAcpClientDetails(clientId: String): Unit

    /** Opens the Edit ACP client modal for [clientId]. */
    public fun openEditAcpClient(clientId: String): Unit

    /** Updates the active ACP client editor draft matching [token]. */
    public fun updateAcpClientDraft(token: Long, transform: (AcpClientEditorDraft) -> AcpClientEditorDraft): Unit

    /** Validates and persists the ACP client editor draft matching [token]. */
    public fun saveAcpClientDraft(token: Long): Unit

    /** Probes live config options for [clientId]. */
    public fun probeAcpClientOptions(clientId: String): Unit

    /** Opens delete confirmation for ACP client [clientId]. */
    public fun requestDeleteAcpClient(clientId: String): Unit

    /** Confirms ACP client deletion for the modal matching [token]. */
    public fun confirmDeleteAcpClient(token: Long): Unit

    /** Sets the global Web Search provider id (`null` disables web search). */
    public fun setWebSearchProvider(providerId: String?): Unit

    /** Sets the global Image Generation provider id (`null` disables image generation). */
    public fun setImageProvider(providerId: String?): Unit

    override fun close(): Unit
}
