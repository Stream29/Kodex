@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

/** Standard message displayed when an optimistic CAS update hits a provider generation conflict. */
public const val ProviderGenerationConflictMessage: String = "Changed elsewhere, reload"

/**
 * Host-owned read sources and backend mutation ports for `Settings > Providers`,
 * unifying OAuth and API key providers, ACP client profiles,
 * per-provider model catalogs/usage, and global cloud tool routing.
 *
 * Closing the child releases its observations and in-flight UI waits only; it never closes
 * these borrowed host sources.
 */
public interface ProvidersSettingsDataSource {
    /** Per-provider summaries paired with their isolated base model catalogs and statuses. */
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>

    /** Global cloud tool routing settings (`BackendSettings.toolRouting`). */
    public val toolRouting: StateFlow<ToolRoutingSettings>

    /** Execution environment inventory for binding ACP clients and online/offline badges. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /** Application-owned shared failure flag. */

    /** Request opening the host OAuth / Device Code login overlay for [target]. */
    public fun openChatGptOAuthLogin(target: OpenAiOAuthTarget): Unit

    /** Create or update an API key provider without changing its protocol. */
    public suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary

    /** Update mutable settings of an existing provider. */
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary

    /** Delete a cloud provider by id. */
    public suspend fun deleteProvider(providerId: String): Boolean

    /** Test connectivity against a provider's `/models` endpoint. */
    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult

    /** Explicitly refresh one provider's isolated model catalog. */
    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult

    /** Read cached usage without starting a new provider request. */
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState

    /** Trigger a backend account-usage refresh for one ChatGPT OAuth provider. */
    public suspend fun refreshProviderAccountUsage(providerId: String): SettingsAccountUsageState

    /** Consume an explicitly selected and confirmed usage reset credit for one OAuth provider. */
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome

    /** List registered ACP client profiles. */
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState
    public suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long? = null): AcpAccountUsageState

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
    public fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings)

    /** Report a non-cancellation failure to the shared host failure authority. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledge the shared failure authority. */
}

/** Transient connectivity-test status for one cloud provider. */
public sealed interface ProviderConnectionTestState {
    public data object Testing : ProviderConnectionTestState
    public data class Completed(public val result: TestProviderConnectionResult) : ProviderConnectionTestState
    public data class Failed(public val message: String) : ProviderConnectionTestState
}

/** Transient manual refresh feedback. Completed catalog attempts belong to [ProviderCatalogEntry.catalogStatus]. */
public sealed interface ProviderModelRefreshState {
    public data object Refreshing : ProviderModelRefreshState
    public data class Cooldown(public val retryAfterAt: Instant?) : ProviderModelRefreshState
    public data object Unavailable : ProviderModelRefreshState
    public data object Superseded : ProviderModelRefreshState
    public data class Failed(public val message: String) : ProviderModelRefreshState
}

/** Selectable compaction strategy variant for provider editors and details views. */
public enum class CompactionStrategyKind {
    RemoteV2,
    LocalSummary,
    Disabled,
}

public fun ProviderProtocol.displayLabel(): String = when (this) {
    ProviderProtocol.ChatGptOAuth -> "ChatGPT OAuth"
    ProviderProtocol.CodexApi -> "Codex API"
    ProviderProtocol.DeepSeekResponses -> "DeepSeek Responses"
    ProviderProtocol.GeminiInteractions -> "Gemini Interactions"
}

public fun ProviderProtocol.compactionKinds(): List<CompactionStrategyKind> =
    when (this) {
        ProviderProtocol.GeminiInteractions -> listOf(CompactionStrategyKind.Disabled)
        ProviderProtocol.DeepSeekResponses -> CompactionStrategyKind.entries - CompactionStrategyKind.RemoteV2
        else -> CompactionStrategyKind.entries
    }

/** The opening action fixes the protocol for the lifetime of the dialog. */
public data class AddApiKeyDraft(
    public val protocol: ProviderProtocol,
    public val label: String = "",
    public val baseUrl: String = protocol.defaultBaseUrl.orEmpty(),
    public val apiKey: String = "",
    public val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    public val compactionKind: CompactionStrategyKind = if (protocol == ProviderProtocol.GeminiInteractions) {
        CompactionStrategyKind.Disabled
    } else CompactionStrategyKind.LocalSummary,
    public val summaryModel: String = "",
    public val imageModel: String = "",
    public val geminiStore: Boolean = true,
) {
    override fun toString(): String = "AddApiKeyDraft(protocol=$protocol)"
}

/** Draft for editing an API key connection or renaming an OAuth provider. */
public data class ConnectionDraft(
    public val protocol: ProviderProtocol,
    public val label: String = "",
    public val baseUrl: String = "",
    public val apiKey: String = "",
    public val geminiStore: Boolean = true,
) {
    override fun toString(): String = "ConnectionDraft(protocol=$protocol)"
}

/** Draft for creating or editing a single provider model override rule. */
public data class RuleDraft(
    public val pattern: String = "",
    public val contextWindowText: String = "",
    public val usablePercentText: String = "",
    public val autoCompactionLimitText: String = "",
)

/**
 * Field feedback is independent of the pattern and other fields. Blank fields have neither a value nor an error.
 *
 * @property contextWindow Parsed window in tokens, or null if blank or invalid.
 * @property contextWindowError Window error, or null if blank or valid.
 * @property usablePercent Parsed integer percentage, or null if blank or invalid.
 * @property usablePercentError Percentage error, or null if blank or valid.
 * @property autoCompactionLimit Parsed limit in tokens, or null if blank or invalid.
 * @property autoCompactionLimitError Limit error, or null if blank or valid.
 * @property rule Rule for preview and submission, or null if the draft is invalid.
 * @property error First submission error, or null if the rule is valid.
 */
public data class ParsedRuleDraft(
    public val trimmedPattern: String,
    public val contextWindow: Long?,
    public val contextWindowError: String?,
    public val usablePercent: Long?,
    public val usablePercentError: String?,
    public val autoCompactionLimit: Long?,
    public val autoCompactionLimitError: String?,
    public val rule: ProviderModelOverrideRule?,
    public val error: String?,
) {
    init {
        require((rule != null) xor (error != null))
    }
}

/** Parses one draft. Duplicate patterns are checked separately against the complete rule list. */
public expect fun parseRuleDraft(draft: RuleDraft): ParsedRuleDraft

/** Result of parsing an ACP client argument string in plain or JSON string-array mode. */
public sealed interface AcpClientArgsParseResult {
    public data class Valid(public val args: List<String>) : AcpClientArgsParseResult
    public data class Invalid(public val message: String) : AcpClientArgsParseResult
}

private val acpArgsListSerializer = ListSerializer(String.serializer())
private val acpArgsWhitespaceRegex = Regex("\\s+")

/**
 * Lossless projection of ACP client launch arguments.
 * Plain space-separated tokens are used when unambiguous; values containing whitespace, control
 * characters, empty strings, or a leading `[` are encoded as a JSON string array.
 */
public fun formatAcpClientArgs(args: List<String>): String {
    if (args.isEmpty()) return ""
    val canUsePlain = !args.first().startsWith('[') &&
        args.all { arg -> arg.isNotEmpty() && arg.none { ch -> ch.isWhitespace() || ch.isISOControl() } }
    return if (canUsePlain) {
        args.joinToString(" ")
    } else {
        AcpContractJson.encodeToString(acpArgsListSerializer, args)
    }
}

/**
 * Parses ACP client launch arguments without shell interpretation.
 * Blank input yields an empty list; input whose first non-whitespace character is `[` enters
 * strict JSON string-array mode; otherwise tokens are split on whitespace verbatim.
 */
public fun parseAcpClientArgs(raw: String): AcpClientArgsParseResult {
    if ('\u0000' in raw) {
        return AcpClientArgsParseResult.Invalid("Arguments must not contain NUL bytes.")
    }
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return AcpClientArgsParseResult.Valid(emptyList())
    if (trimmed.startsWith('[')) {
        val parsed = try {
            val element = AcpContractJson.parseToJsonElement(trimmed)
            val array = element as? JsonArray
                ?: return AcpClientArgsParseResult.Invalid(
                    "Arguments starting with '[' must be a valid JSON array of strings.",
                )
            if (array.any { it !is JsonPrimitive || !it.isString }) {
                return AcpClientArgsParseResult.Invalid(
                    "Arguments JSON array must contain only strings (for example: [\"--flag\", \"hello world\"]).",
                )
            }
            AcpContractJson.decodeFromString(acpArgsListSerializer, trimmed)
        } catch (_: IllegalArgumentException) {
            return AcpClientArgsParseResult.Invalid(
                "Invalid JSON string array for arguments. Use a valid JSON array such as [\"--flag\", \"hello world\"].",
            )
        }
        if (parsed.any { '\u0000' in it }) {
            return AcpClientArgsParseResult.Invalid("Arguments must not contain NUL bytes.")
        }
        return AcpClientArgsParseResult.Valid(parsed)
    }
    return AcpClientArgsParseResult.Valid(trimmed.split(acpArgsWhitespaceRegex).filter(String::isNotEmpty))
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

    public val parsedArgsResult: AcpClientArgsParseResult
        get() = parseAcpClientArgs(argsText)

    public val parsedArgs: List<String>?
        get() = (parsedArgsResult as? AcpClientArgsParseResult.Valid)?.args

    public val argsError: String?
        get() = (parsedArgsResult as? AcpClientArgsParseResult.Invalid)?.message

    public fun hasUnsavedLaunchChanges(saved: AcpClientConfig?): Boolean {
        if (saved == null) return false
        val currentArgs = parsedArgs ?: return true
        return environmentId != saved.environmentId ||
            command != saved.command ||
            currentArgs != saved.args
    }

    public fun visibleCachedConfigOptions(saved: AcpClientConfig?): List<AcpConfigOption> =
        if (saved != null && hasUnsavedLaunchChanges(saved)) emptyList() else cachedConfigOptions
}

/** Primary route axis for `Settings > Providers` (L1 Overview vs L2 in-place ProviderDetail). */
public sealed interface ProvidersRoute {
    public data object Overview : ProvidersRoute
    public data class ProviderDetail(public val providerId: String) : ProvidersRoute
    public data class AcpClientDetail(public val clientId: String) : ProvidersRoute
}

/** Secondary modal axis owned by `ProvidersSettingsViewModel`, orthogonal to [ProvidersRoute]. */
public sealed interface ProvidersDialog {
    public data object Hidden : ProvidersDialog

    public data class AddApiKey(
        public val token: Long,
        public val draft: AddApiKeyDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog

    public data class EditConnection(
        public val token: Long,
        public val providerId: String,
        public val expectedGeneration: Long,
        public val draft: ConnectionDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
        public val generationConflict: Boolean = false,
    ) : ProvidersDialog

    public data class EditImageModel(
        public val token: Long,
        public val providerId: String,
        public val expectedGeneration: Long,
        public val imageModel: String,
        public val saving: Boolean = false,
        public val error: String? = null,
        public val generationConflict: Boolean = false,
    ) : ProvidersDialog

    public data class EditRule(
        public val token: Long,
        public val providerId: String,
        public val expectedGeneration: Long,
        public val baseRules: List<ProviderModelOverrideRule>,
        public val ruleIndex: Int?,
        public val draft: RuleDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
        public val generationConflict: Boolean = false,
    ) : ProvidersDialog {
        init {
            require(ruleIndex == null || ruleIndex in baseRules.indices) {
                "ruleIndex ($ruleIndex) must be null or in baseRules.indices (${baseRules.indices})"
            }
        }
    }

    public data class AddExtraModel(
        public val token: Long,
        public val providerId: String,
        public val expectedGeneration: Long,
        public val modelId: String = "",
        public val saving: Boolean = false,
        public val error: String? = null,
        public val generationConflict: Boolean = false,
    ) : ProvidersDialog

    public data class DeleteProvider(
        public val token: Long,
        public val provider: ProviderSummary,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog

    public data class EditAcpClient(
        public val token: Long,
        public val draft: AcpClientEditorDraft,
        public val saving: Boolean = false,
        public val probing: Boolean = false,
        public val probeError: String? = null,
        public val error: String? = null,
    ) : ProvidersDialog

    public data class DeleteAcpClient(
        public val token: Long,
        public val client: AcpClientConfig,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog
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
    public val route: ProvidersRoute = ProvidersRoute.Overview,
    public val returnFocusProviderId: String? = null,
    public val returnFocusAcpClientId: String? = null,
    public val acpClientUsage: AcpAccountUsageState? = null,
    public val acpClientProbing: Boolean = false,
    public val acpClientProbeError: String? = null,
    public val detailUsage: SettingsAccountUsageState = SettingsAccountUsageState.Unavailable,
    public val detailUpdating: Boolean = false,
    public val detailError: String? = null,
    public val showAllEffectiveModels: Boolean = false,
    public val rememberedSummaryModels: Map<String, OpenAiModelId> = emptyMap(),
    public val dialog: ProvidersDialog = ProvidersDialog.Hidden,
    public val closed: Boolean = false,
) {
    public val providers: List<ProviderSummary>
        get() = providerCatalogs.map { it.provider }

    public val webSearchProviders: List<ProviderSummary>
        get() = providers.filter { ProviderCapability.WebSearch in it.capabilities }

    public val imageProviders: List<ProviderSummary>
        get() = providers.filter { ProviderCapability.Image in it.capabilities }

    public val activeDetailEntry: ProviderCatalogEntry?
        get() = (route as? ProvidersRoute.ProviderDetail)?.let { detail ->
            providerCatalogs.firstOrNull { it.provider.id == detail.providerId }
        }

    public val activeDetailProvider: ProviderSummary?
        get() = activeDetailEntry?.provider
}

/**
 * Dispatcher-confined interaction owner for `Settings > Providers`.
 *
 * Separates primary navigation ([ProvidersRoute]) from modal editing ([ProvidersDialog]) so
 * OAuth re-login retains the current provider detail route, Esc navigates back layer by layer,
 * and every mutation sends optimistic CAS `expectedGeneration` without page-level dirty state.
 */
public interface ProvidersSettingsViewModel : AutoCloseable {
    public val state: StateFlow<ProvidersSettingsState>

    /** Active per-provider usage reset modal child when opened from an OAuth provider detail page. */
    public val usageReset: StateFlow<UsageResetViewModel?>

    /** Activates page-entry refresh for ACP clients and resumes active detail observations. */
    public fun showPage(): Unit

    /** Dismisses transient dialogs and pauses detail observations when leaving `Providers` while preserving route. */
    public fun hidePage(): Unit

    /** Navigates from L1 Overview into L2 ProviderDetail for [providerId]. */
    public fun openProviderDetail(providerId: String): Unit
    public fun openAcpClientDetail(clientId: String): Unit
    public fun refreshAcpClientUsage(clientId: String): Unit

    /** Navigates from L2 ProviderDetail back to L1 Overview, flagging the originating row for focus restoration. */
    public fun navigateToOverview(): Unit

    /**
     * Layered Esc handler: closes usage reset -> closes active modal -> navigates back to Overview.
     * Returns `true` if handled locally, or `false` when already on Overview with no dialog open.
     */
    public fun handleEscape(): Boolean

    /** Dismisses only the modal matching [token]. */
    public fun dismissDialog(token: Long): Unit

    /** Reloads the modal matching [token] from the latest provider summary after a CAS conflict. */
    public fun reloadDialog(token: Long): Unit

    /** Clears the inline detail error banner on L2. */
    public fun dismissDetailError(): Unit

    /** Toggles whether L2 Effective models shows all catalog models or only overridden models. */
    public fun setShowAllEffectiveModels(showAll: Boolean): Unit

    /** Starts ChatGPT OAuth / Device Code login flow for a new provider. */
    public fun requestAddChatGptOAuth(label: String? = null): Unit

    /** Starts ChatGPT OAuth re-login flow for an existing [providerId], preserving [ProvidersRoute]. */
    public fun requestReloginProvider(providerId: String): Unit

    /** Opens the API key provider modal for [protocol], ignoring OAuth. */
    public fun openAddApiKey(protocol: ProviderProtocol): Unit

    /** Updates the matching draft without allowing the selected protocol to change. */
    public fun updateAddApiKeyDraft(token: Long, transform: (AddApiKeyDraft) -> AddApiKeyDraft): Unit

    /** Validates and creates an API key provider for the modal matching [token]. */
    public fun saveAddApiKey(token: Long): Unit

    /** Opens the Edit Connection / Rename modal for [providerId]. */
    public fun openEditConnection(providerId: String): Unit

    /** Updates the active connection edit draft matching [token]. */
    public fun updateConnectionDraft(token: Long, transform: (ConnectionDraft) -> ConnectionDraft): Unit

    /** Validates and atomically submits connection changes with CAS `expectedGeneration`. */
    public fun saveConnectionDraft(token: Long): Unit

    /** Opens the Edit Image Model modal for [providerId]. */
    public fun openEditImageModel(providerId: String): Unit

    /** Updates the image model text in the modal matching [token]. */
    public fun updateImageModelDraft(token: Long, imageModel: String): Unit

    /** Submits whole-value image model replacement with CAS `expectedGeneration`. */
    public fun saveImageModel(token: Long): Unit

    /** Toggles one [capability] on [providerId] immediately with CAS `expectedGeneration`. */
    public fun toggleProviderCapability(providerId: String, capability: ProviderCapability, enabled: Boolean): Unit

    /** Switches compaction strategy kind on [providerId] immediately with CAS, retaining prior LocalSummary model. */
    public fun setProviderCompactionKind(providerId: String, kind: CompactionStrategyKind): Unit

    /** Selects the LocalSummary model (`null` = Session model) on [providerId] immediately with CAS. */
    public fun setProviderSummaryModel(providerId: String, model: OpenAiModelId?): Unit

    /** Updates the full compaction strategy on [providerId] immediately with CAS `expectedGeneration`. */
    public fun setProviderCompactionStrategy(providerId: String, strategy: ProviderCompactionStrategy): Unit

    /** Runs a `/models` connectivity test for saved configuration of [providerId]. */
    public fun testProviderConnection(providerId: String): Unit

    /** Refreshes the isolated model catalog for [providerId]. */
    public fun refreshProviderModels(providerId: String): Unit

    /** Refreshes OAuth account usage for [providerId]. */
    public fun refreshProviderUsage(providerId: String): Unit

    /** Opens the per-provider usage reset modal for an OAuth [providerId]. */
    public fun requestProviderUsageReset(providerId: String): Unit

    /** Dismisses the active per-provider usage reset modal unless consumption is active. */
    public fun dismissUsageReset(): Unit

    /** Opens the Add Extra Model ID modal for [providerId]. */
    public fun openAddExtraModel(providerId: String): Unit

    /** Updates the model ID draft in the Add Extra Model modal matching [token]. */
    public fun updateAddExtraModelDraft(token: Long, modelId: String): Unit

    /** Validates and appends the extra model ID with CAS `expectedGeneration`. */
    public fun saveAddExtraModel(token: Long): Unit

    /** Removes [modelId] from [providerId]'s extra model IDs immediately with CAS `expectedGeneration`. */
    public fun removeExtraModelId(providerId: String, modelId: OpenAiModelId): Unit

    /** Opens the Add Override Rule modal for [providerId]. */
    public fun openAddRule(providerId: String): Unit

    /** Opens the Edit Override Rule modal for [ruleIndex] on [providerId]. */
    public fun openEditRule(providerId: String, ruleIndex: Int): Unit

    /** Updates the active override rule draft matching [token]. */
    public fun updateRuleDraft(token: Long, transform: (RuleDraft) -> RuleDraft): Unit

    /** Validates and saves the full modelOverrides list atomically with CAS `expectedGeneration`. */
    public fun saveRuleDraft(token: Long): Unit

    /** Moves the rule currently edited in [token] by [delta] (`-1` up, `+1` down) and writes atomically with CAS. */
    public fun moveRuleInDialog(token: Long, delta: Int): Unit

    /** Removes the rule currently edited in [token] and writes atomically with CAS `expectedGeneration`. */
    public fun removeRuleInDialog(token: Long): Unit

    /** Opens delete confirmation for [providerId]. */
    public fun requestDeleteProvider(providerId: String): Unit

    /** Confirms provider deletion for the modal matching [token]. */
    public fun confirmDeleteProvider(token: Long): Unit

    /** Reloads registered ACP client profiles from the data source. */
    public fun refreshAcpClients(): Unit

    /** Opens the Add ACP client modal. */
    public fun openAddAcpClient(defaultEnvironmentId: String? = null): Unit

    /** Opens the unified Edit/Probe/Delete ACP client modal for [clientId]. */
    public fun openEditAcpClient(clientId: String): Unit

    /** Updates the active ACP client editor draft matching [token]. */
    public fun updateAcpClientDraft(token: Long, transform: (AcpClientEditorDraft) -> AcpClientEditorDraft): Unit

    /** Validates and persists the ACP client editor draft matching [token]. */
    public fun saveAcpClientDraft(token: Long): Unit

    /** Probes live config options for [clientId] inside the unified Edit ACP client modal. */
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
