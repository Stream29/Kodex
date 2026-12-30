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
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.cli.settings.ResourcesTab
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelOverrideClearableField
import io.github.stream29.kodex.openai.ModelOverrideMemberAction
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

/**
 * Host-owned read sources and backend mutation ports for `Settings > Providers`,
 * unifying OAuth and API key providers, ACP client profiles,
 * and per-provider model catalogs and usage.
 *
 * Closing the child releases its observations and in-flight UI waits only; it never closes
 * these borrowed host sources.
 */
public interface ProvidersSettingsDataSource {
    /** Per-provider summaries paired with their isolated base model catalogs and statuses. */
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>

    /** Execution environment inventory for binding ACP clients and online/offline badges. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /** Request opening the host OAuth / Device Code login overlay for [target]. */
    public fun openChatGptOAuthLogin(target: OpenAiOAuthTarget, resourceScope: ResourceScope): Unit

    /** Create or update an API key provider without changing its protocol. */
    public suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary

    /** Update mutable settings of an existing provider. */
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary

    /** Delete a cloud provider by id. */
    public suspend fun deleteProvider(providerId: String, scope: ResourceScope): Boolean

    /** Test connectivity against a provider's `/models` endpoint. */
    public suspend fun testProviderConnection(providerId: String, scope: ResourceScope): TestProviderConnectionResult

    /** Explicitly refresh one provider's isolated model catalog. */
    public suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope): ModelCatalogRefreshResult

    /** Read cached usage without starting a new provider request. */
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState

    /** Trigger a backend account-usage refresh for one ChatGPT OAuth provider. */
    public suspend fun refreshProviderAccountUsage(providerId: String, scope: ResourceScope): SettingsAccountUsageState

    /** Consume an explicitly selected and confirmed usage reset credit for one OAuth provider. */
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String, scope: ResourceScope): CodexRateLimitResetOutcome

    /** List registered ACP client profiles. */
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState
    public suspend fun refreshAcpClientAccountUsage(clientId: String, scope: ResourceScope, maxAgeSeconds: Long? = null): AcpAccountUsageState

    /** Create or update an ACP client profile. */
    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
        scope: ResourceScope,
    ): AcpClientConfig

    /** Delete an ACP client profile by id. */
    public suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope): Boolean

    /** Probe live config options from an online ACP client profile. */
    public suspend fun probeAcpClientConfigOptions(id: String, scope: ResourceScope): AcpClientConfig

    /** Report a non-cancellation failure to the shared host failure authority. */
    public fun reportFailure(failure: Throwable): Unit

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

/**
 * Draft for creating or editing a single provider model override rule.
 *
 * @property effortsText Comma-separated canonical efforts replacing the list (empty string means
 *   explicit empty list `[]`), or `null` to leave efforts unchanged.
 * @property tiersText Comma-separated canonical special service tiers replacing the list (empty
 *   string means explicit empty list `[]`), or `null` to leave tiers unchanged.
 * @property inputModalitiesText Comma-separated input modalities (`text`/`image`) replacing the
 *   list (empty string means explicit empty list `[]`), or `null` to leave modalities unchanged.
 * @property supportedInApi Explicit API support override (CodexApi only), or `null` to leave unchanged.
 * @property memberAction Explicit member action (`disable`, or `allow` on Gemini only), or `null`
 *   to leave unchanged.
 */
public data class RuleDraft(
    public val pattern: String = "",
    public val contextWindowText: String = "",
    public val usablePercentText: String = "",
    public val autoCompactionLimitText: String = "",
    public val literal: Boolean = false,
    public val maxOutputTokensText: String = "",
    public val effortsText: String? = null,
    public val defaultEffortText: String = "",
    public val tiersText: String? = null,
    public val inputModalitiesText: String? = null,
    public val supportedInApi: Boolean? = null,
    public val memberAction: ModelOverrideMemberAction? = null,
    public val clearFields: List<ModelOverrideClearableField> = emptyList(),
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
 * @property maxOutputTokens Parsed max output tokens, or null if blank or invalid.
 * @property maxOutputTokensError Max output token error, or null if blank or valid.
 * @property efforts Parsed ordered canonical effort list (empty means `[]`), or null if unchanged or invalid.
 * @property effortsError Efforts list error, or null if unchanged or valid.
 * @property defaultEffort Parsed canonical default effort, or null if blank or invalid.
 * @property defaultEffortError Default effort error, or null if blank or valid.
 * @property tiers Parsed ordered canonical special tier list (empty means `[]`), or null if unchanged or invalid.
 * @property tiersError Tiers list error, or null if unchanged or valid.
 * @property inputModalities Parsed ordered input modality list (empty means `[]`), or null if unchanged or invalid.
 * @property inputModalitiesError Input modalities error, or null if unchanged or valid.
 * @property literalError Selector literal-flag error, or null if valid.
 * @property memberError Member action error, or null if unchanged or valid.
 * @property clearError Clear-field validation error, or null if unchanged or valid.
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
    public val maxOutputTokens: Long? = null,
    public val maxOutputTokensError: String? = null,
    public val efforts: List<String>? = null,
    public val effortsError: String? = null,
    public val defaultEffort: String? = null,
    public val defaultEffortError: String? = null,
    public val tiers: List<String>? = null,
    public val tiersError: String? = null,
    public val inputModalities: List<String>? = null,
    public val inputModalitiesError: String? = null,
    public val literalError: String? = null,
    public val memberError: String? = null,
    public val clearError: String? = null,
) {
    init {
        require((rule != null) xor (error != null))
    }
}

/** Parses one draft without protocol-specific checks. Duplicate selectors are checked separately against the complete rule list. */
public expect fun parseRuleDraft(draft: RuleDraft): ParsedRuleDraft

/**
 * Parses one draft against [protocol] (`null` denotes Gemini Interactions).
 * Duplicate selectors are checked separately against the complete rule list.
 *
 * @param protocol Effective [OpenAiResponsesProtocol], or `null` for Gemini Interactions.
 */
public expect fun parseRuleDraft(draft: RuleDraft, protocol: OpenAiResponsesProtocol?): ParsedRuleDraft

/** Independently edited whole-column configuration field on a cloud provider summary. */
public enum class ProviderConfigColumn {
    ExtraModelIds,
    ModelOverrides,
}

/** Identifies one provider configuration column inside the current `(owner, scope)` context. */
public data class ProviderColumnKey(
    public val providerId: String,
    public val column: ProviderConfigColumn,
)

/**
 * Column-level reconciliation notice retained across dialog dismissal until G95 matches or the
 * user explicitly accepts the currently visible column value.
 */
public sealed interface ProviderColumnStatus {
    public val providerId: String
    public val column: ProviderConfigColumn

    /**
     * Last acknowledged write receipt differs from the currently visible G95 column value.
     *
     * @property acknowledgedExtraModelIds Acknowledged `extraModelIds` receipt for
     *   [ProviderConfigColumn.ExtraModelIds], or `null` for other columns.
     * @property acknowledgedModelOverrides Acknowledged `modelOverrides` receipt for
     *   [ProviderConfigColumn.ModelOverrides], or `null` for other columns.
     */
    public data class ReceiptMismatch(
        override val providerId: String,
        override val column: ProviderConfigColumn,
        public val acknowledgedExtraModelIds: List<OpenAiModelId>? = null,
        public val acknowledgedModelOverrides: List<ProviderModelOverrideRule>? = null,
    ) : ProviderColumnStatus

    /** Previous write ended without confirmation; that write was closed and not retried. */
    public data class Unconfirmed(
        override val providerId: String,
        override val column: ProviderConfigColumn,
        public val message: String,
    ) : ProviderColumnStatus
}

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
        if (saved == null || saved.readOnly || hasUnsavedLaunchChanges(saved)) emptyList() else cachedConfigOptions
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
        public val original: ConnectionDraft,
        public val draft: ConnectionDraft = original,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog

    public data class EditImageModel(
        public val token: Long,
        public val providerId: String,
        public val imageModel: String,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog

    public data class EditRule(
        public val token: Long,
        public val providerId: String,
        public val baseRules: List<ProviderModelOverrideRule>,
        public val ruleIndex: Int?,
        public val draft: RuleDraft,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : ProvidersDialog {
        init {
            require(ruleIndex == null || ruleIndex in baseRules.indices) {
                "ruleIndex ($ruleIndex) must be null or in baseRules.indices (${baseRules.indices})"
            }
        }
    }

    /**
     * @property baseExtraModelIds Saved `extraModelIds` snapshot captured when this dialog opened,
     *   or `null` when constructed without a baseline snapshot.
     */
    public data class AddExtraModel(
        public val token: Long,
        public val providerId: String,
        public val modelId: String = "",
        public val saving: Boolean = false,
        public val error: String? = null,
        public val baseExtraModelIds: List<OpenAiModelId>? = null,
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
    public val tab: ResourcesTab = ResourcesTab.Providers,
    public val canWrite: Boolean = false,
    public val platformLabels: List<String> = emptyList(),
    public val providerCatalogs: List<ProviderCatalogEntry> = emptyList(),
    public val acpClients: List<AcpClientConfig> = emptyList(),
    public val acpClientsLoading: Boolean = false,
    public val acpClientsError: String? = null,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val testStates: Map<String, ProviderConnectionTestState> = emptyMap(),
    public val catalogRefreshStates: Map<String, ProviderModelRefreshState> = emptyMap(),
    public val columnStatuses: Map<ProviderColumnKey, ProviderColumnStatus> = emptyMap(),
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
    public val dialog: ProvidersDialog = ProvidersDialog.Hidden,
    public val closed: Boolean = false,
) {
    public val providers: List<ProviderSummary>
        get() = providerCatalogs.map { it.provider }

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
 * and edits stay local to their dialogs without page-level dirty state.
 */
public interface ProvidersSettingsViewModel : AutoCloseable {
    public fun setContext(nav: SettingsNavState, user: UserContext?)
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

    /** Submits only connection fields changed since the dialog opened. */
    public fun saveConnectionDraft(token: Long): Unit

    /** Opens the Edit Image Model modal for [providerId]. */
    public fun openEditImageModel(providerId: String): Unit

    /** Updates the image model text in the modal matching [token]. */
    public fun updateImageModelDraft(token: Long, imageModel: String): Unit

    /** Submits whole-value image model replacement. */
    public fun saveImageModel(token: Long): Unit

    /** Toggles one [capability] by replacing the full set on [providerId]. */
    public fun toggleProviderCapability(providerId: String, capability: ProviderCapability, enabled: Boolean): Unit

    /** Switches compaction strategy kind on [providerId] immediately. */
    public fun setProviderCompactionKind(providerId: String, kind: CompactionStrategyKind): Unit

    /** Updates the full compaction strategy on [providerId] immediately. */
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

    /** Validates and appends the extra model ID. */
    public fun saveAddExtraModel(token: Long): Unit

    /** Removes [modelId] from [providerId]'s extra model IDs immediately. */
    public fun removeExtraModelId(providerId: String, modelId: OpenAiModelId): Unit

    /** Opens the Add Override Rule modal for [providerId]. */
    public fun openAddRule(providerId: String): Unit

    /** Opens the Edit Override Rule modal for [ruleIndex] on [providerId]. */
    public fun openEditRule(providerId: String, ruleIndex: Int): Unit

    /** Updates the active override rule draft matching [token]. */
    public fun updateRuleDraft(token: Long, transform: (RuleDraft) -> RuleDraft): Unit

    /** Validates and saves the full modelOverrides list atomically. */
    public fun saveRuleDraft(token: Long): Unit

    /** Moves the rule currently edited in [token] by [delta] (`-1` up, `+1` down) and saves the list. */
    public fun moveRuleInDialog(token: Long, delta: Int): Unit

    /** Removes the rule currently edited in [token] and saves the list. */
    public fun removeRuleInDialog(token: Long): Unit

    /**
     * Explicitly accepts the currently visible G95 value for ([providerId], [column]), clearing
     * any retained receipt mismatch or unconfirmed-write block so a fresh edit may reopen.
     */
    public fun acceptVisibleProviderColumn(providerId: String, column: ProviderConfigColumn): Unit {}

    /** Opens delete confirmation for [providerId]. */
    public fun requestDeleteProvider(providerId: String): Unit

    /** Confirms provider deletion for the modal matching [token]. */
    public fun confirmDeleteProvider(token: Long): Unit

    /** Reloads registered ACP client profiles from the data source. */
    public fun refreshAcpClients(): Unit

    /**
     * Begins an ACP client refresh cycle for an acknowledged ownership transfer without starting
     * a page-owned request. Immediately returns to Overview without restoring row focus when the
     * active detail matches [clientId] and is no longer owned under [transferredOwner].
     *
     * Returns a single-use receiver bound to the claimed generation, or `null` when inactive,
     * not on the ACP tab, or without an active owner context.
     */
    public fun beginAcpTransferRefresh(
        clientId: String,
        transferredOwner: ResourceOwner,
    ): ((Result<List<AcpClientConfig>>) -> Boolean)?

    /**
     * Captures a one-shot receiver for an automatic ACP client list read matching the current
     * ACP tab, active state, owner context, and catalog generation. Returns `null` when
     * inapplicable.
     *
     * Passing a non-null list reconciles membership against the fetched raw rows without
     * flashing loading or overwriting retained rows; passing `null` signals that the automatic
     * read succeeded behind the global floor and only requests a trailing follow-up when needed.
     * While a foreground ACP refresh is in flight, either outcome stores [requestRefresh] as a
     * single replaceable callback invoked once after the matching foreground refresh settles.
     */
    public fun captureAcpMembershipRefresh(
        requestRefresh: () -> Unit,
    ): ((List<AcpClientConfig>?) -> Unit)?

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

    override fun close(): Unit
}
