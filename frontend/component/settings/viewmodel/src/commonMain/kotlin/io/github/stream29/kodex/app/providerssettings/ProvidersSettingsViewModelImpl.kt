@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpUsageEligibility
import io.github.stream29.kodex.acp.contract.canRefresh
import io.github.stream29.kodex.acp.contract.classifyAcpUsageEligibility
import io.github.stream29.kodex.acp.contract.snapshotOrNull
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.canRefreshCatalog
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.snapshotOrNull
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.app.usagereset.createUsageResetViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.settings.contract.displayLabel
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.app.settings.contract.ResourcePageContext
import io.github.stream29.kodex.cli.settings.ResourcesTab
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.MinEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.parseEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateGeminiExtraModelIds
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

public actual fun createProvidersSettingsViewModel(
    dataSource: ProvidersSettingsDataSource,
    ownerScope: CoroutineScope,
): ProvidersSettingsViewModel = DefaultProvidersSettingsViewModel(dataSource, ownerScope)

private class DefaultProvidersSettingsViewModel(
    private val dataSource: ProvidersSettingsDataSource,
    ownerScope: CoroutineScope,
) : ProvidersSettingsViewModel {
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val lifetime = CoroutineScope(ownerScope.coroutineContext + owner)
    private val scope = CoroutineScope(lifetime.coroutineContext + SupervisorJob(owner))
    private var context = ResourcePageContext(SettingsNavState(), null)
    private val providerScope get() = context.writeScope.takeIf { context.tab == ResourcesTab.Providers }
    private val acpScope get() = context.writeScope.takeIf { context.tab == ResourcesTab.Acp }
    private var nextToken: Long = 1L
    private var nextConnectionTestEpoch = 0L
    private val connectionTestTrackers = mutableMapOf<String, ConnectionTestTracker>()
    private var nextCatalogRefreshEpoch = 0L
    private val catalogRefreshTrackers = mutableMapOf<String, CatalogRefreshTracker>()
    private var usageObservationJob: Job? = null
    private var observedOAuthUsage: OAuthUsageObservation? = null
    private var usageObservationToken: Long? = null
    private val observedProviderUsage = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    private var acpRefreshJob: Job? = null
    private var acpCatalogEpoch: Long = 0L
    private var acpUsageObservationJob: Job? = null
    private var acpUsageObservationToken: Long? = null
    private var acpUsageObservedTarget: AcpUsageObservedTarget? = null
    private var acpUsageRequestToken: Long? = null

    private val mutableState = MutableStateFlow(ProvidersSettingsState())
    private val mutableUsageReset = MutableStateFlow<UsageResetViewModel?>(null)

    override val state: StateFlow<ProvidersSettingsState> = mutableState.asStateFlow()
    override val usageReset: StateFlow<UsageResetViewModel?> = mutableUsageReset.asStateFlow()

    private val active: Boolean
        get() = owner.isActive && !mutableState.value.closed

    override fun setContext(nav: SettingsNavState, user: UserContext?) {
        val next = ResourcePageContext(nav, user)
        if (!active || next == context) return
        hidePage()
        scope.coroutineContext.cancelChildren()
        connectionTestTrackers.clear()
        catalogRefreshTrackers.clear()
        context = next
        mutableState.value = ProvidersSettingsState(
            tab = nav.resourcesTab,
            canWrite = providerScope != null || acpScope != null,
            environments = if (next.tab == ResourcesTab.Acp) next.bindingTargets(dataSource.environments.value) else emptyList(),
        )
        if (next.tab == ResourcesTab.Providers) reconcileProviderCatalogs(dataSource.providerCatalogs.value)
    }

    private fun writableAcpScope(id: String?): ResourceScope? = acpScope?.takeIf {
        id == null || mutableState.value.acpClients.any { it.id == id && context.owns(it.owner) && !it.readOnly }
    }

    init {
        lifetime.launch {
            dataSource.providerCatalogs.collect { catalogs ->
                if (!active || context.tab != ResourcesTab.Providers) return@collect
                reconcileProviderCatalogs(catalogs)
            }
        }
        lifetime.launch {
            dataSource.environments.collect { inventory ->
                if (!active || context.tab != ResourcesTab.Acp) return@collect
                val envs = context.bindingTargets(inventory)
                mutableState.value = mutableState.value.copy(
                    environments = envs,
                    acpClients = syncClientOnlineFlags(mutableState.value.acpClients, envs),
                )
                reconcileAcpDetail()
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun reconcileProviderCatalogs(inventory: List<ProviderCatalogEntry>) {
        val catalogs = inventory.filter { context.owns(it.provider.owner) }.map { entry ->
            val provider = entry.provider
            if (providerScope != null && !provider.readOnly) entry else entry.copy(provider = provider.copy(
                readOnly = true, baseUrl = null, apiKeyMasked = null, accountId = null, email = null,
                planType = null, lastError = null, lastRefreshAt = null, generation = 0,
            ))
        }
        val platformLabels = if (context.owner is ResourceOwner.Tenant) {
            inventory.filter { it.provider.owner == ResourceOwner.Platform }.map { it.provider.label }
        } else emptyList()
        val current = mutableState.value
        val validIds = catalogs.mapTo(HashSet(catalogs.size)) { it.provider.id }
        val nextTestStates = reconcileConnectionTests(current, catalogs)
        val nextRefreshStates = reconcileCatalogRefreshes(current, catalogs)
        val route = current.route
        val detailProvider = (route as? ProvidersRoute.ProviderDetail)?.let { detail ->
            catalogs.firstOrNull { it.provider.id == detail.providerId }?.provider
        }
        val detailDeleted = route is ProvidersRoute.ProviderDetail && detailProvider == null
        if (detailDeleted) stopUsageObservation()
        val nextRoute = if (detailDeleted) ProvidersRoute.Overview else route
        val dialogProviderId = current.dialog.targetProviderId()
        val dialogDeleted = dialogProviderId != null && catalogs.none { it.provider.id == dialogProviderId && !it.provider.readOnly }
        if (detailProvider?.readOnly == true) closeUsageResetChild()
        val nextDialog = if (dialogDeleted) ProvidersDialog.Hidden else current.dialog
        val nextReturnFocus = current.returnFocusProviderId?.takeIf { it in validIds }
        val nextState = current.copy(
            providerCatalogs = catalogs,
            platformLabels = platformLabels,
            testStates = nextTestStates,
            catalogRefreshStates = nextRefreshStates,
            route = nextRoute,
            returnFocusProviderId = if (detailDeleted) null else nextReturnFocus,
            detailUsage = if (detailDeleted) SettingsAccountUsageState.Unavailable else current.detailUsage,
            detailUpdating = if (detailDeleted) false else current.detailUpdating,
            detailError = if (detailDeleted) null else current.detailError,
            showAllEffectiveModels = if (detailDeleted) false else current.showAllEffectiveModels,
            dialog = nextDialog,
        )
        val previous = observedOAuthUsage
        if (previous != null && detailProvider != null) {
            val next = detailProvider.toOAuthUsageObservation()
            // A renewal is not a change of account. Only recover a missing refresh action
            // when a conflated catalog update may have skipped RefreshFailed.
            val recoverUnavailable = next?.connection?.health == ProviderHealth.Active &&
                observedProviderUsage.value == SettingsAccountUsageState.Unavailable &&
                usageObservationJob?.isActive != true && previous.lastRefreshAt != next.lastRefreshAt
            if (previous.connection != next?.connection || recoverUnavailable) {
                startUsageObservation(nextState, next)
                return
            }
            observedOAuthUsage = next
        }
        mutableState.value = nextState
    }

    // --- Lifecycle & Navigation ---

    override fun showPage() {
        if (!active) return
        clearExpiredCatalogCooldowns()
        if (context.tab == ResourcesTab.Acp) refreshAcpClients()
        val acpDetail = mutableState.value.route as? ProvidersRoute.AcpClientDetail
        if (acpDetail != null) {
            if (acpUsageObservationToken == null) {
                mutableState.value.acpClients.firstOrNull { it.id == acpDetail.clientId }?.let(::startAcpUsageObservation)
            }
            return
        }
        val detail = mutableState.value.route as? ProvidersRoute.ProviderDetail ?: return
        val provider = visibleProvider(detail.providerId)
        if (provider == null) {
            navigateToOverview()
            return
        }
        if (observedOAuthUsage == null && provider.protocol == ProviderProtocol.ChatGptOAuth) {
            startUsageObservation(mutableState.value, provider.toOAuthUsageObservation())
        }
    }

    override fun hidePage() {
        if (!active) return
        stopUsageObservation()
        stopAcpUsageObservation()
        acpRefreshJob?.cancel()
        acpRefreshJob = null
        acpCatalogEpoch++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.Hidden,
            acpClientsLoading = false,
            detailUsage = SettingsAccountUsageState.Unavailable,
            returnFocusProviderId = null,
            returnFocusAcpClientId = null,
            acpClientUsage = null,
            acpClientProbing = false,
            acpClientProbeError = null,
        )
    }

    override fun openProviderDetail(providerId: String) {
        if (!active) return
        val provider = visibleProvider(providerId) ?: return
        clearExpiredCatalogCooldowns()
        stopAcpUsageObservation()
        val detail = mutableState.value.copy(
            route = ProvidersRoute.ProviderDetail(provider.id),
            returnFocusProviderId = null,
            returnFocusAcpClientId = null,
            acpClientUsage = null,
            acpClientProbing = false,
            acpClientProbeError = null,
            detailUpdating = false,
            detailError = null,
            showAllEffectiveModels = false,
            dialog = ProvidersDialog.Hidden,
        )
        startUsageObservation(detail, provider.toOAuthUsageObservation())
    }

    override fun openAcpClientDetail(clientId: String) {
        if (!active || mutableState.value.route == ProvidersRoute.AcpClientDetail(clientId)) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        stopUsageObservation()
        stopAcpUsageObservation()
        mutableState.value = mutableState.value.copy(
            route = ProvidersRoute.AcpClientDetail(clientId),
            dialog = ProvidersDialog.Hidden,
            returnFocusProviderId = null,
            returnFocusAcpClientId = null,
            detailUsage = SettingsAccountUsageState.Unavailable,
            detailUpdating = false,
            detailError = null,
            showAllEffectiveModels = false,
            acpClientUsage = null,
            acpClientProbing = false,
            acpClientProbeError = null,
        )
        startAcpUsageObservation(client)
    }

    private fun startAcpUsageObservation(client: AcpClientConfig) {
        if (writableAcpScope(client.id) == null) return
        val token = nextToken++
        acpUsageObservationToken = token
        acpUsageObservedTarget = observedAcpUsageTarget(client, mutableState.value.environments)
        val eligibility = classifyAcpUsageEligibility(client.command, client.args)
        mutableState.value = mutableState.value.copy(acpClientUsage = when (eligibility) {
            is AcpUsageEligibility.Unsupported -> AcpAccountUsageState.Unavailable(eligibility.reason)
            AcpUsageEligibility.SupportedAgyCli -> AcpAccountUsageState.Loading()
        })
        if (eligibility == AcpUsageEligibility.SupportedAgyCli) loadAcpUsage(client.id, token, refresh = false)
    }

    override fun refreshAcpClientUsage(clientId: String) {
        val token = acpUsageObservationToken ?: return
        if (isCurrentAcpDetail(clientId, token) && mutableState.value.acpClientUsage?.canRefresh() == true) {
            loadAcpUsage(clientId, token, refresh = true)
        }
    }

    private fun loadAcpUsage(clientId: String, token: Long, refresh: Boolean) {
        val targetScope = writableAcpScope(clientId) ?: return
        val requestToken = nextToken++
        acpUsageRequestToken = requestToken
        acpUsageObservationJob?.cancel()
        if (refresh) mutableState.value = mutableState.value.copy(
            acpClientUsage = AcpAccountUsageState.Loading(mutableState.value.acpClientUsage?.snapshotOrNull()),
        )
        acpUsageObservationJob = scope.launch {
            try {
                val usage = if (refresh) {
                    dataSource.refreshAcpClientAccountUsage(clientId, targetScope)
                } else {
                    dataSource.getAcpClientAccountUsage(clientId)
                }
                ensureActive()
                if (isCurrentAcpDetail(clientId, token) && acpUsageRequestToken == requestToken) {
                    mutableState.value = mutableState.value.copy(acpClientUsage = usage)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                if (isCurrentAcpDetail(clientId, token) && acpUsageRequestToken == requestToken) {
                    setAcpUsageError(failure)
                }
            }
        }
    }

    private fun setAcpUsageError(failure: Throwable) {
        val state = mutableState.value
        mutableState.value = state.copy(
            acpClientUsage = AcpAccountUsageState.Failed(
                failure.diagnosticMessage("Could not load ACP account usage."),
                state.acpClientUsage?.snapshotOrNull(),
            ),
        )
        if (failure is BusinessCallException && failure.reportedError?.code == BusinessErrorCode.ACP_CLIENT_NOT_FOUND) {
            refreshAcpClients()
        }
    }

    private fun isCurrentAcpDetail(clientId: String, token: Long): Boolean =
        active && acpUsageObservationToken == token && mutableState.value.route == ProvidersRoute.AcpClientDetail(clientId)

    private fun stopAcpUsageObservation() {
        acpUsageObservationToken = null
        acpUsageObservedTarget = null
        acpUsageRequestToken = null
        acpUsageObservationJob?.cancel()
        acpUsageObservationJob = null
    }

    override fun navigateToOverview() {
        if (!active) return
        val originId = (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId
            ?.takeIf { visibleProvider(it) != null }
        val acpOriginId = (mutableState.value.route as? ProvidersRoute.AcpClientDetail)?.clientId
            ?.takeIf { id -> mutableState.value.acpClients.any { it.id == id } }
        stopUsageObservation()
        stopAcpUsageObservation()
        val refreshStates = mutableState.value.catalogRefreshStates
        mutableState.value = mutableState.value.copy(
            route = ProvidersRoute.Overview,
            catalogRefreshStates = if (originId != null && refreshStates[originId] !is ProviderModelRefreshState.Refreshing) {
                removeCatalogRefresh(originId)
            } else refreshStates,
            returnFocusProviderId = originId,
            returnFocusAcpClientId = acpOriginId,
            acpClientUsage = null,
            acpClientProbing = false,
            acpClientProbeError = null,
            detailUsage = SettingsAccountUsageState.Unavailable,
            detailUpdating = false,
            detailError = null,
            showAllEffectiveModels = false,
            dialog = ProvidersDialog.Hidden,
        )
    }

    override fun handleEscape(): Boolean {
        if (!active) return false
        if (mutableUsageReset.value != null) {
            dismissUsageReset()
            return true
        }
        val token = currentDialogToken()
        if (token != null) {
            dismissDialog(token)
            return true
        }
        if (mutableState.value.route != ProvidersRoute.Overview) {
            navigateToOverview()
            return true
        }
        return false
    }

    override fun dismissDialog(token: Long) {
        if (admissibleDialogOrNull(token) == null) return
        mutableState.value = mutableState.value.copy(dialog = ProvidersDialog.Hidden)
    }

    private fun ProvidersDialog.isMutationInFlight(): Boolean = when (this) {
        ProvidersDialog.Hidden -> false
        is ProvidersDialog.AddApiKey -> saving
        is ProvidersDialog.EditConnection -> saving
        is ProvidersDialog.EditImageModel -> saving
        is ProvidersDialog.EditRule -> saving
        is ProvidersDialog.AddExtraModel -> saving
        is ProvidersDialog.DeleteProvider -> deleting
        is ProvidersDialog.EditAcpClient -> saving
        is ProvidersDialog.DeleteAcpClient -> deleting
    }

    private fun admissibleDialogOrNull(token: Long): ProvidersDialog? {
        if (!active) return null
        val current = mutableState.value.dialog
        return current.takeIf { currentDialogToken() == token && !current.isMutationInFlight() }
    }

    private inline fun <reified D : ProvidersDialog> admissibleDialog(token: Long): D? =
        admissibleDialogOrNull(token) as? D

    override fun reloadDialog(token: Long) {
        if (!active) return
        when (mutableState.value.dialog) {
            is ProvidersDialog.EditConnection -> {
                val current = admissibleDialog<ProvidersDialog.EditConnection>(token) ?: return
                if (!current.generationConflict) return
                val provider = providerForReload(current.providerId, current.expectedGeneration, current.token) ?: return
                mutableState.value = mutableState.value.copy(
                    dialog = current.copy(
                        expectedGeneration = provider.generation,
                        draft = provider.toConnectionDraft(),
                        saving = false,
                        error = null,
                        generationConflict = false,
                    ),
                )
            }
            is ProvidersDialog.EditImageModel -> {
                val current = admissibleDialog<ProvidersDialog.EditImageModel>(token) ?: return
                if (!current.generationConflict) return
                val provider = providerForReload(current.providerId, current.expectedGeneration, current.token) ?: return
                mutableState.value = mutableState.value.copy(
                    dialog = current.copy(
                        expectedGeneration = provider.generation,
                        imageModel = provider.imageModel.orEmpty(),
                        saving = false,
                        error = null,
                        generationConflict = false,
                    ),
                )
            }
            is ProvidersDialog.EditRule -> {
                val current = admissibleDialog<ProvidersDialog.EditRule>(token) ?: return
                if (!current.generationConflict) return
                val provider = providerForReload(current.providerId, current.expectedGeneration, current.token) ?: return
                val ruleIndex = current.ruleIndex
                if (ruleIndex != null && ruleIndex !in provider.modelOverrides.indices) {
                    mutableState.value = mutableState.value.copy(
                        dialog = ProvidersDialog.Hidden,
                        detailError = "Override rule was removed elsewhere.",
                    )
                    return
                }
                val nextDialog = if (ruleIndex == null) {
                    current.copy(
                        expectedGeneration = provider.generation,
                        baseRules = provider.modelOverrides,
                        saving = false,
                        error = null,
                        generationConflict = false,
                    )
                } else {
                    current.copy(
                        expectedGeneration = provider.generation,
                        baseRules = provider.modelOverrides,
                        draft = provider.modelOverrides[ruleIndex].toRuleDraft(),
                        saving = false,
                        error = null,
                        generationConflict = false,
                    )
                }
                mutableState.value = mutableState.value.copy(dialog = nextDialog)
            }
            is ProvidersDialog.AddExtraModel -> {
                val current = admissibleDialog<ProvidersDialog.AddExtraModel>(token) ?: return
                if (!current.generationConflict) return
                val provider = providerForReload(current.providerId, current.expectedGeneration, current.token) ?: return
                mutableState.value = mutableState.value.copy(
                    dialog = current.copy(
                        expectedGeneration = provider.generation,
                        saving = false,
                        error = null,
                        generationConflict = false,
                    ),
                )
            }
            else -> Unit
        }
    }

    override fun dismissDetailError() {
        if (!active) return
        mutableState.value = mutableState.value.copy(detailError = null)
    }

    override fun setShowAllEffectiveModels(showAll: Boolean) {
        if (!active) return
        mutableState.value = mutableState.value.copy(showAllEffectiveModels = showAll)
    }

    // --- Cloud Providers: OAuth & Add Codex API ---

    override fun requestAddChatGptOAuth(label: String?) {
        if (!active) return
        val targetScope = providerScope ?: return
        val normalizedLabel = label?.trim()?.takeIf(String::isNotEmpty)
        dataSource.openChatGptOAuthLogin(OpenAiOAuthTarget.CreateNew(normalizedLabel), targetScope)
    }

    override fun requestReloginProvider(providerId: String) {
        if (!active || providerId.isBlank()) return
        // Preserve current route (e.g. ProviderDetail(providerId)) across OAuth Re-login round-trip.
        if (findProvider(providerId)?.protocol != ProviderProtocol.ChatGptOAuth) return
        dataSource.openChatGptOAuthLogin(OpenAiOAuthTarget.Relogin(providerId), providerScope ?: return)
    }

    override fun openAddApiKey(protocol: ProviderProtocol) {
        if (!active || !protocol.isApiKey || providerScope == null) return
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            returnFocusProviderId = null,
            dialog = ProvidersDialog.AddApiKey(
                token = token,
                draft = AddApiKeyDraft(protocol),
            ),
        )
    }

    override fun updateAddApiKeyDraft(token: Long, transform: (AddApiKeyDraft) -> AddApiKeyDraft) {
        val current = admissibleDialog<ProvidersDialog.AddApiKey>(token) ?: return
        val protocol = current.draft.protocol
        val allowed = protocol.maxCapabilities()
        val updated = transform(current.draft)
        val bounded = updated.copy(
            protocol = protocol,
            capabilities = updated.capabilities.intersect(allowed),
            imageModel = if (ProviderCapability.Image in allowed) updated.imageModel else "",
            compactionKind = updated.compactionKind.takeIf { it in protocol.compactionKinds() }
                ?: current.draft.compactionKind,
        )
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = bounded, error = null),
        )
    }

    override fun saveAddApiKey(token: Long) {
        val targetScope = providerScope ?: return
        val current = admissibleDialog<ProvidersDialog.AddApiKey>(token) ?: return
        val draft = current.draft
        val label = draft.label.trim()
        if (label.isEmpty()) {
            setAddApiKeyError(token, "Provider label is required.")
            return
        }
        val baseUrl = draft.baseUrl.trim()
        if (baseUrl.isEmpty()) {
            setAddApiKeyError(token, "Base URL is required.")
            return
        }
        val apiKey = draft.apiKey.trim()
        if (apiKey.isEmpty()) {
            setAddApiKeyError(token, "API key is required for a new provider.")
            return
        }
        if (draft.capabilities.isEmpty()) {
            setAddApiKeyError(token, "At least one capability must be enabled.")
            return
        }
        val compactionStrategy = buildCompactionStrategy(draft.compactionKind)
        val imageModel = draft.imageModel.trim().takeIf(String::isNotEmpty)
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null),
        )
        scope.launch {
            try {
                dataSource.upsertApiKeyProvider(
                    UpsertApiKeyProviderRequest(
                        scope = targetScope,
                        protocol = draft.protocol,
                        id = null,
                        expectedGeneration = null,
                        label = label,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        capabilities = draft.capabilities,
                        compactionStrategy = compactionStrategy,
                        imageModel = imageModel,
                        geminiStore = draft.geminiStore.takeIf { draft.protocol == ProviderProtocol.GeminiInteractions },
                    ),
                )
                if (!active) return@launch
                if (currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(dialog = ProvidersDialog.Hidden)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    setAddApiKeyError(token, failure.diagnosticMessage("Could not add ${draft.protocol.displayLabel()} provider."))
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    // --- Cloud Providers: Connection & Image Model Modals ---

    override fun openEditConnection(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.EditConnection(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
                draft = provider.toConnectionDraft(),
            ),
        )
    }

    override fun updateConnectionDraft(token: Long, transform: (ConnectionDraft) -> ConnectionDraft) {
        val current = admissibleDialog<ProvidersDialog.EditConnection>(token) ?: return
        val updated = transform(current.draft).copy(protocol = current.draft.protocol)
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = updated, error = null),
        )
    }

    override fun saveConnectionDraft(token: Long) {
        val current = admissibleDialog<ProvidersDialog.EditConnection>(token) ?: return
        val draft = current.draft
        val label = draft.label.trim()
        if (label.isEmpty()) {
            showProviderUpdateError(token, "Provider label is required.")
            return
        }
        val baseUrl = if (draft.protocol.isApiKey && draft.protocol != ProviderProtocol.GeminiInteractions) {
            val trimmed = draft.baseUrl.trim()
            if (trimmed.isEmpty()) {
                showProviderUpdateError(token, "Base URL is required.")
                return
            }
            trimmed
        } else {
            null
        }
        val apiKey = if (draft.protocol.isApiKey) {
            draft.apiKey.trim().takeIf(String::isNotEmpty)
        } else {
            null
        }
        val providerId = current.providerId
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not update connection settings.",
            buildRequest = {
                UpdateProviderRequest(
                    id = providerId,
                    expectedGeneration = current.expectedGeneration,
                    label = label,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    geminiStore = draft.geminiStore.takeIf { draft.protocol == ProviderProtocol.GeminiInteractions },
                )
            },
            onSuccess = { _ ->
                val nextDialog = if (currentDialogToken() == token) ProvidersDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    dialog = nextDialog,
                    testStates = removeConnectionTest(providerId),
                    catalogRefreshStates = if (draft.protocol.isApiKey) removeCatalogRefresh(providerId)
                    else mutableState.value.catalogRefreshStates,
                )
            },
        )
    }

    override fun openEditImageModel(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (ProviderCapability.Image !in provider.capabilities) return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.EditImageModel(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
                imageModel = provider.imageModel.orEmpty(),
            ),
        )
    }

    override fun updateImageModelDraft(token: Long, imageModel: String) {
        val current = admissibleDialog<ProvidersDialog.EditImageModel>(token) ?: return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(imageModel = imageModel, error = null),
        )
    }

    override fun saveImageModel(token: Long) {
        val current = admissibleDialog<ProvidersDialog.EditImageModel>(token) ?: return
        val normalized = current.imageModel.trim().takeIf(String::isNotEmpty)
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not update image model.",
            buildRequest = {
                UpdateProviderRequest(
                    id = current.providerId,
                    expectedGeneration = current.expectedGeneration,
                    imageModel = ProviderImageModelPatch(normalized),
                )
            },
            onSuccess = { _ -> closeDialogIfCurrent(token) },
        )
    }

    // --- Cloud Providers: Instant CAS Controls ---

    override fun toggleProviderCapability(providerId: String, capability: ProviderCapability, enabled: Boolean) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val allowed = provider.protocol.maxCapabilities()
        if (enabled && capability !in allowed) {
            setDetailError(providerId, "${provider.protocol.displayLabel()} does not support ${capability.name}.")
            return
        }
        val next = if (enabled) provider.capabilities + capability else provider.capabilities - capability
        if (next.isEmpty()) {
            setDetailError(providerId, "At least one capability must remain enabled.")
            return
        }
        if (next == provider.capabilities) return
        submitInlineProviderUpdate(
            providerId = providerId,
            request = UpdateProviderRequest(
                id = providerId,
                expectedGeneration = provider.generation,
                capabilities = next,
            ),
            fallbackError = "Could not update provider capabilities.",
        )
    }

    override fun setProviderCompactionKind(providerId: String, kind: CompactionStrategyKind) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (kind == CompactionStrategyKind.LocalSummary && provider.compactionStrategy is ProviderCompactionStrategy.LocalSummary) return
        setProviderCompactionStrategy(providerId, buildCompactionStrategy(kind))
    }

    override fun setProviderCompactionStrategy(providerId: String, strategy: ProviderCompactionStrategy) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (provider.compactionStrategy == strategy) return
        val kind = when (strategy) {
            ProviderCompactionStrategy.RemoteV2 -> CompactionStrategyKind.RemoteV2
            is ProviderCompactionStrategy.LocalSummary -> CompactionStrategyKind.LocalSummary
            ProviderCompactionStrategy.Disabled -> CompactionStrategyKind.Disabled
        }
        if (ProviderCapability.Llm !in provider.capabilities || kind !in provider.protocol.compactionKinds()) {
            setDetailError(providerId, "${provider.protocol.displayLabel()} does not support this compaction strategy.")
            return
        }
        submitInlineProviderUpdate(
            providerId = providerId,
            request = UpdateProviderRequest(
                id = providerId,
                expectedGeneration = provider.generation,
                compactionStrategy = strategy,
            ),
            fallbackError = "Could not update compaction strategy.",
        )
    }

    // --- Cloud Providers: Extra Models & Override Rules ---

    override fun openAddExtraModel(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.AddExtraModel(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
                modelId = "",
            ),
        )
    }

    override fun updateAddExtraModelDraft(token: Long, modelId: String) {
        val current = admissibleDialog<ProvidersDialog.AddExtraModel>(token) ?: return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(modelId = modelId, error = null),
        )
    }

    override fun saveAddExtraModel(token: Long) {
        val current = admissibleDialog<ProvidersDialog.AddExtraModel>(token) ?: return
        val provider = findProvider(current.providerId) ?: run {
            navigateToOverview()
            return
        }
        val trimmed = current.modelId.trim()
        if (trimmed.isEmpty()) {
            showProviderUpdateError(token, "Model ID is required.")
            return
        }
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not add extra model ID.",
            buildRequest = {
                val nextIds = provider.extraModelIds + OpenAiModelId(trimmed)
                if (provider.protocol == ProviderProtocol.GeminiInteractions) {
                    validateGeminiExtraModelIds(nextIds)
                } else {
                    validateExtraModelIds(nextIds)
                }
                UpdateProviderRequest(
                    id = current.providerId,
                    expectedGeneration = current.expectedGeneration,
                    extraModelIds = nextIds,
                )
            },
            onSuccess = { _ -> closeDialogIfCurrent(token) },
        )
    }

    override fun removeExtraModelId(providerId: String, modelId: OpenAiModelId) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val nextIds = provider.extraModelIds.filterNot { it == modelId }
        if (nextIds.size == provider.extraModelIds.size) return
        submitInlineProviderUpdate(
            providerId = providerId,
            request = UpdateProviderRequest(
                id = providerId,
                expectedGeneration = provider.generation,
                extraModelIds = nextIds,
            ),
            fallbackError = "Could not remove extra model ID.",
        )
    }

    override fun openAddRule(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.EditRule(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
                baseRules = provider.modelOverrides,
                ruleIndex = null,
                draft = RuleDraft(),
            ),
        )
    }

    override fun openEditRule(providerId: String, ruleIndex: Int) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val rules = provider.modelOverrides
        val rule = rules.getOrNull(ruleIndex) ?: return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.EditRule(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
                baseRules = rules,
                ruleIndex = ruleIndex,
                draft = rule.toRuleDraft(),
            ),
        )
    }

    override fun updateRuleDraft(token: Long, transform: (RuleDraft) -> RuleDraft) {
        val current = admissibleDialog<ProvidersDialog.EditRule>(token) ?: return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = transform(current.draft), error = null),
        )
    }

    override fun saveRuleDraft(token: Long) {
        val current = admissibleDialog<ProvidersDialog.EditRule>(token) ?: return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val nextRules = current.editedRules(
            onInvalid = { message -> showProviderUpdateError(token, message) },
        ) { rules, rule ->
            val index = current.ruleIndex
            if (index == null) rules += rule else rules[index] = rule
        } ?: return
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not save override rule.",
            buildRequest = {
                UpdateProviderRequest(
                    id = current.providerId,
                    expectedGeneration = current.expectedGeneration,
                    modelOverrides = nextRules,
                )
            },
            onSuccess = { _ -> closeDialogIfCurrent(token) },
        )
    }

    override fun moveRuleInDialog(token: Long, delta: Int) {
        if (delta == 0) return
        val current = admissibleDialog<ProvidersDialog.EditRule>(token) ?: return
        val index = current.ruleIndex ?: return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val targetIndex = index + delta
        if (targetIndex !in current.baseRules.indices) return
        val nextRules = current.editedRules(
            onInvalid = { message -> showProviderUpdateError(token, message) },
        ) { rules, rule ->
            rules[index] = rule
            val moved = rules.removeAt(index)
            rules.add(targetIndex, moved)
        } ?: return
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not reorder override rule.",
            buildRequest = {
                UpdateProviderRequest(
                    id = current.providerId,
                    expectedGeneration = current.expectedGeneration,
                    modelOverrides = nextRules,
                )
            },
            onSuccess = { updated ->
                val after = mutableState.value.dialog as? ProvidersDialog.EditRule
                if (after != null && after.token == token) {
                    val nextDialog = if (targetIndex in updated.modelOverrides.indices) {
                        after.copy(
                            expectedGeneration = updated.generation,
                            baseRules = updated.modelOverrides,
                            ruleIndex = targetIndex,
                            saving = false,
                            error = null,
                            generationConflict = false,
                        )
                    } else {
                        ProvidersDialog.Hidden
                    }
                    mutableState.value = mutableState.value.copy(dialog = nextDialog)
                }
            },
        )
    }

    override fun removeRuleInDialog(token: Long) {
        val current = admissibleDialog<ProvidersDialog.EditRule>(token) ?: return
        val index = current.ruleIndex ?: return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val nextRules = current.baseRules.toMutableList().apply { removeAt(index) }
        submitProviderUpdate(
            token = token,
            fallbackError = "Could not remove override rule.",
            buildRequest = {
                UpdateProviderRequest(
                    id = current.providerId,
                    expectedGeneration = current.expectedGeneration,
                    modelOverrides = nextRules,
                )
            },
            onSuccess = { _ -> closeDialogIfCurrent(token) },
        )
    }

    // --- Cloud Providers: Diagnostics, Usage & Delete ---

    override fun testProviderConnection(providerId: String) {
        val targetScope = providerScope ?: return
        if (!active || providerId.isBlank()) return
        val provider = findProvider(providerId) ?: return
        val tracker = ConnectionTestTracker(
            epoch = ++nextConnectionTestEpoch,
            generation = provider.generation,
            connection = provider.catalogConnection(),
        )
        connectionTestTrackers[providerId] = tracker
        mutableState.value = mutableState.value.copy(
            testStates = mutableState.value.testStates + (providerId to ProviderConnectionTestState.Testing),
        )
        scope.launch {
            try {
                val result = dataSource.testProviderConnection(providerId, targetScope)
                if (!isCurrentConnectionTest(providerId, tracker)) return@launch
                mutableState.value = mutableState.value.copy(
                    testStates = mutableState.value.testStates + (
                        providerId to ProviderConnectionTestState.Completed(result)
                    ),
                )
            } catch (cancelled: CancellationException) {
                if (isCurrentConnectionTest(providerId, tracker)) {
                    mutableState.value = mutableState.value.copy(
                        testStates = removeConnectionTest(providerId),
                    )
                }
                throw cancelled
            } catch (failure: Throwable) {
                if (!isCurrentConnectionTest(providerId, tracker)) return@launch
                mutableState.value = mutableState.value.copy(
                    testStates = mutableState.value.testStates + (
                        providerId to ProviderConnectionTestState.Failed(
                            failure.diagnosticMessage("Connection test failed."),
                        )
                    ),
                )
                dataSource.reportFailure(failure)
            }
        }
    }

    private fun isCurrentConnectionTest(providerId: String, tracker: ConnectionTestTracker): Boolean {
        if (!active || connectionTestTrackers[providerId] != tracker) return false
        val current = findProvider(providerId) ?: return false
        return current.generation == tracker.generation &&
            current.catalogConnection() == tracker.connection
    }

    private fun removeConnectionTest(
        providerId: String,
        states: Map<String, ProviderConnectionTestState> = mutableState.value.testStates,
    ): Map<String, ProviderConnectionTestState> {
        connectionTestTrackers.remove(providerId)
        return states - providerId
    }

    private fun reconcileConnectionTests(
        current: ProvidersSettingsState,
        catalogs: List<ProviderCatalogEntry>,
    ): Map<String, ProviderConnectionTestState> {
        if (current.testStates.isEmpty() && connectionTestTrackers.isEmpty()) return current.testStates
        val byId = catalogs.associateBy { it.provider.id }
        var retained = current.testStates
        val trackedIds = (current.testStates.keys + connectionTestTrackers.keys).toList()
        for (id in trackedIds) {
            val nextProvider = byId[id]?.provider
            val tracker = connectionTestTrackers[id]
            val valid = nextProvider != null &&
                tracker != null &&
                nextProvider.generation == tracker.generation &&
                nextProvider.catalogConnection() == tracker.connection
            if (!valid) {
                retained = removeConnectionTest(id, retained)
            }
        }
        return retained
    }

    override fun refreshProviderModels(providerId: String) {
        if (!active || findProvider(providerId) == null) return
        val targetScope = providerScope ?: return
        val startEntry = mutableState.value.providerCatalogs.refreshableCatalog(providerId) ?: return
        if (mutableState.value.catalogRefreshStates[providerId] is ProviderModelRefreshState.Refreshing) return
        val tracker = CatalogRefreshTracker(++nextCatalogRefreshEpoch, startEntry.provider.catalogConnection())
        catalogRefreshTrackers.put(providerId, tracker)?.cooldownJob?.cancel()
        setCatalogRefresh(providerId, ProviderModelRefreshState.Refreshing)
        scope.launch {
            if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
            val result = try {
                dataSource.refreshProviderModelCatalog(providerId, targetScope)
            } catch (cancelled: CancellationException) {
                if (isCurrentCatalogRefresh(providerId, tracker.epoch)) setCatalogRefresh(providerId, null)
                throw cancelled
            } catch (failure: Throwable) {
                if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
                val entry = mutableState.value.providerCatalogs.refreshableCatalog(providerId)
                if (entry == null || entry.provider.catalogConnection() != tracker.startedConnection) {
                    setCatalogRefresh(providerId, null)
                    return@launch
                }
                tracker.anchor = entry.catalogStatus.refreshAnchor(entry.provider)
                val message = failure.settingsDiagnostic("Could not refresh model catalog")
                setCatalogRefresh(providerId, ProviderModelRefreshState.Failed(message))
                dataSource.reportFailure(failure)
                return@launch
            }
            if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
            val entry = mutableState.value.providerCatalogs.refreshableCatalog(providerId)
            if (entry == null || entry.provider.catalogConnection() != tracker.startedConnection) {
                setCatalogRefresh(providerId, null)
                return@launch
            }
            val feedback = when (result.outcome) {
                ModelCatalogRefreshOutcome.Succeeded, ModelCatalogRefreshOutcome.Failed -> {
                    setCatalogRefresh(providerId, null)
                    return@launch
                }
                ModelCatalogRefreshOutcome.Cooldown -> ProviderModelRefreshState.Cooldown(result.retryAfterAt)
                ModelCatalogRefreshOutcome.Unavailable -> ProviderModelRefreshState.Unavailable
                ModelCatalogRefreshOutcome.Superseded -> ProviderModelRefreshState.Superseded
            }
            val anchor = result.status.refreshAnchor(entry.provider)
            val now = Clock.System.now()
            if (entry.catalogStatus.hasAdvancedPast(anchor) || feedback.isExpiredAt(now)) {
                setCatalogRefresh(providerId, null)
                return@launch
            }
            tracker.anchor = anchor
            val deadline = (feedback as? ProviderModelRefreshState.Cooldown)?.retryAfterAt
            if (deadline != null) {
                val remaining = (deadline - now).coerceAtLeast(Duration.ZERO)
                tracker.cooldownJob = scope.launch {
                    delay(remaining)
                    if (isCurrentCatalogRefresh(providerId, tracker.epoch)) setCatalogRefresh(providerId, null)
                }
            }
            setCatalogRefresh(providerId, feedback)
        }
    }

    private fun isCurrentCatalogRefresh(providerId: String, epoch: Long): Boolean =
        active && catalogRefreshTrackers[providerId]?.epoch == epoch

    private fun setCatalogRefresh(providerId: String, state: ProviderModelRefreshState?) {
        val current = mutableState.value
        val next = if (state == null) removeCatalogRefresh(providerId) else current.catalogRefreshStates + (providerId to state)
        mutableState.value = current.copy(catalogRefreshStates = next)
    }

    private fun removeCatalogRefresh(
        providerId: String,
        states: Map<String, ProviderModelRefreshState> = mutableState.value.catalogRefreshStates,
    ): Map<String, ProviderModelRefreshState> {
        val tracker = catalogRefreshTrackers.remove(providerId) ?: return states
        tracker.cooldownJob?.cancel()
        return states - providerId
    }

    private fun clearExpiredCatalogCooldowns() {
        val now = Clock.System.now()
        for ((id, state) in mutableState.value.catalogRefreshStates) {
            if (state.isExpiredAt(now)) setCatalogRefresh(id, null)
        }
    }

    private fun reconcileCatalogRefreshes(
        current: ProvidersSettingsState,
        catalogs: List<ProviderCatalogEntry>,
    ): Map<String, ProviderModelRefreshState> {
        var retained = current.catalogRefreshStates
        if (retained.isEmpty()) return retained
        val now = Clock.System.now()
        for ((id, state) in current.catalogRefreshStates) {
            val previous = current.providerCatalogs.refreshableCatalog(id)
            val next = catalogs.refreshableCatalog(id)
            val tracker = catalogRefreshTrackers[id]
            val anchor = tracker?.anchor
            val baselineConnection = anchor?.connection ?: tracker?.startedConnection ?: previous?.provider?.catalogConnection()
            val stale = when {
                previous == null || next == null -> true
                next.provider.catalogConnection() != baselineConnection -> true
                next.catalogStatus.wasResetFrom(previous.catalogStatus) -> true
                anchor == null -> false
                else -> state.isExpiredAt(now) || next.catalogStatus.hasAdvancedPast(anchor)
            }
            if (stale) retained = removeCatalogRefresh(id, retained)
        }
        return retained
    }

    override fun refreshProviderUsage(providerId: String) {
        if (findProvider(providerId) == null) return
        val token = usageObservationToken ?: return
        if (!isCurrentProviderUsage(providerId, token) || usageObservationJob?.isActive == true) return
        usageObservationJob = scope.launch { loadProviderUsage(providerId, token, refresh = true) }
    }

    override fun requestProviderUsageReset(providerId: String) {
        val targetScope = providerScope ?: return
        val token = usageObservationToken ?: return
        if (!isCurrentProviderUsage(providerId, token)) return
        val provider = findProvider(providerId) ?: return
        if (provider.protocol != ProviderProtocol.ChatGptOAuth || provider.health != ProviderHealth.Active) return
        val existing = mutableUsageReset.value
        if (existing != null) {
            existing.show()
            return
        }
        val child = createUsageResetViewModel(
            dependencies = object : UsageResetDependencies {
                override val usage: StateFlow<SettingsAccountUsageState> = observedProviderUsage
                override suspend fun consume(creditId: String): CodexRateLimitResetOutcome {
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentProviderUsage(providerId, token)) throw CancellationException("Provider usage changed.")
                    if (findProvider(providerId) == null) throw CancellationException("Provider is read-only.")
                    val outcome = dataSource.consumeProviderUsageReset(providerId, creditId, targetScope)
                    if (isCurrentProviderUsage(providerId, token)) loadProviderUsage(providerId, token, refresh = false)
                    return outcome
                }

                override suspend fun refreshUsage() {
                    loadProviderUsage(providerId, token, refresh = true, propagate = true)
                }
            },
            ownerScope = scope,
        )
        mutableUsageReset.value = child
        child.show()
    }

    override fun dismissUsageReset() {
        val child = mutableUsageReset.value ?: return
        child.dismiss()
        if (child.state.value == UsageResetState.Hidden) {
            closeUsageResetChild()
        }
    }

    override fun requestDeleteProvider(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.DeleteProvider(token = token, provider = provider),
        )
    }

    override fun confirmDeleteProvider(token: Long) {
        val current = admissibleDialog<ProvidersDialog.DeleteProvider>(token) ?: return
        val deletedId = current.provider.id
        val targetScope = providerScope ?: return
        findProvider(deletedId) ?: return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteProvider(deletedId, targetScope)
                ensureActive()
                if (!active) return@launch
                val wasOnDeletedDetail = (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId == deletedId
                if (wasOnDeletedDetail) stopUsageObservation()
                val nextDialog = if (currentDialogToken() == token) ProvidersDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    dialog = nextDialog,
                    route = if (wasOnDeletedDetail) ProvidersRoute.Overview else mutableState.value.route,
                    returnFocusProviderId = if (mutableState.value.returnFocusProviderId == deletedId) null else mutableState.value.returnFocusProviderId,
                    detailUsage = if (wasOnDeletedDetail) SettingsAccountUsageState.Unavailable else mutableState.value.detailUsage,
                    detailUpdating = if (wasOnDeletedDetail) false else mutableState.value.detailUpdating,
                    detailError = if (wasOnDeletedDetail) null else mutableState.value.detailError,
                    showAllEffectiveModels = if (wasOnDeletedDetail) false else mutableState.value.showAllEffectiveModels,
                    testStates = removeConnectionTest(deletedId),
                    catalogRefreshStates = removeCatalogRefresh(deletedId),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(
                        dialog = current.copy(
                            deleting = false,
                            error = failure.diagnosticMessage("Could not delete provider."),
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    // --- ACP Clients (Unified Single-Dialog Workflow) ---

    override fun refreshAcpClients() {
        if (!active || context.tab != ResourcesTab.Acp || context.owner == null) return
        acpRefreshJob?.cancel()
        val refreshEpoch = ++acpCatalogEpoch
        mutableState.value = mutableState.value.copy(acpClientsLoading = true, acpClientsError = null)
        acpRefreshJob = scope.launch {
            try {
                val clients = dataSource.listAcpClientConfigs().filter { context.owns(it.owner) }.map { client ->
                    if (acpScope != null && !client.readOnly) client else client.copy(
                        readOnly = true, command = "", args = emptyList(), defaults = emptyMap(), cachedConfigOptions = emptyList(),
                    )
                }
                ensureActive()
                if (!active || refreshEpoch != acpCatalogEpoch) return@launch
                mutableState.value = mutableState.value.copy(
                    acpClients = syncClientOnlineFlags(clients, mutableState.value.environments),
                    acpClientsLoading = false,
                    acpClientsError = null,
                )
                reconcileAcpDetail()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && refreshEpoch == acpCatalogEpoch) {
                    mutableState.value = mutableState.value.copy(
                        acpClientsLoading = false,
                        acpClientsError = failure.diagnosticMessage("Could not load ACP clients."),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun openAddAcpClient(defaultEnvironmentId: String?) {
        if (!active || acpScope == null) return
        dismissUsageReset()
        val envs = mutableState.value.environments
        val chosenEnv = defaultEnvironmentId?.takeIf { id -> envs.any { it.environmentId.value == id } }
            ?: envs.firstOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value
            ?: envs.firstOrNull()?.environmentId?.value
            ?: ""
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            returnFocusProviderId = null,
            dialog = ProvidersDialog.EditAcpClient(
                token = token,
                draft = AcpClientEditorDraft(environmentId = chosenEnv),
            ),
        )
    }

    override fun openEditAcpClient(clientId: String) {
        if (!active || writableAcpScope(clientId) == null) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            returnFocusProviderId = null,
            dialog = ProvidersDialog.EditAcpClient(
                token = token,
                draft = AcpClientEditorDraft(
                    clientId = client.id,
                    name = client.name,
                    environmentId = client.environmentId,
                    command = client.command,
                    argsText = formatAcpClientArgs(client.args),
                    defaults = client.defaults,
                    cachedConfigOptions = client.cachedConfigOptions,
                ),
            ),
        )
    }

    override fun updateAcpClientDraft(token: Long, transform: (AcpClientEditorDraft) -> AcpClientEditorDraft) {
        val current = admissibleDialog<ProvidersDialog.EditAcpClient>(token) ?: return
        val updated = transform(current.draft)
        val guarded = if (!current.draft.isNew) {
            updated.copy(
                clientId = current.draft.clientId,
                environmentId = current.draft.environmentId,
            )
        } else {
            updated
        }
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = guarded, error = null),
        )
    }

    override fun saveAcpClientDraft(token: Long) {
        val current = admissibleDialog<ProvidersDialog.EditAcpClient>(token) ?: return
        val targetScope = writableAcpScope(current.draft.clientId) ?: return
        if (current.probing) return
        val draft = current.draft
        val name = draft.name.trim()
        if (name.isEmpty()) {
            setEditAcpError(token, "ACP client name is required.")
            return
        }
        val environmentId = draft.environmentId.trim()
        if (context.bindingTargets(dataSource.environments.value).none { it.environmentId.value == environmentId }) {
            setEditAcpError(token, "Select an available environment for this scope.")
            return
        }
        val command = draft.command
        if (command.isBlank()) {
            setEditAcpError(token, "Command is required.")
            return
        }
        if ('\u0000' in command) {
            setEditAcpError(token, "Command must not contain NUL bytes.")
            return
        }
        val args = when (val parsed = draft.parsedArgsResult) {
            is AcpClientArgsParseResult.Valid -> parsed.args
            is AcpClientArgsParseResult.Invalid -> {
                setEditAcpError(token, parsed.message)
                return
            }
        }
        val defaults = draft.defaults
            .mapKeys { it.key.trim() }
            .mapValues { it.value.trim() }
            .filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }

        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null),
        )
        scope.launch {
            try {
                val saved = dataSource.upsertAcpClientConfig(
                    scope = targetScope,
                    id = draft.clientId,
                    name = name,
                    environmentId = environmentId,
                    command = command,
                    args = args,
                    defaults = defaults,
                )
                ensureActive()
                check(context.owns(saved.owner)) { "ACP client ownership changed." }
                if (!active) return@launch
                acpRefreshJob?.cancel()
                acpRefreshJob = null
                acpCatalogEpoch++
                val synced = syncClientOnlineFlags(
                    upsertClientInList(mutableState.value.acpClients, saved),
                    mutableState.value.environments,
                )
                val nextDialog = if (currentDialogToken() == token) ProvidersDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    acpClients = synced,
                    acpClientsLoading = false,
                    dialog = nextDialog,
                )
                reconcileAcpDetail()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    setEditAcpError(token, failure.diagnosticMessage("Could not save ACP client."))
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun probeAcpClientOptions(clientId: String) {
        val targetScope = writableAcpScope(clientId) ?: return
        if (!active || clientId.isBlank()) return
        val snapshot = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        val expectedLaunchKey = snapshot.acpLaunchIdentity()
        val currentDialog = (mutableState.value.dialog as? ProvidersDialog.EditAcpClient)
            ?.takeIf { it.draft.clientId == clientId }
        if (currentDialog != null &&
            (currentDialog.saving || currentDialog.probing || currentDialog.draft.hasUnsavedLaunchChanges(snapshot))
        ) {
            return
        }
        val detailToken = acpUsageObservationToken?.takeIf { isCurrentAcpDetail(clientId, it) }
        if (detailToken != null && mutableState.value.acpClientProbing) return
        val probeEpoch = acpCatalogEpoch
        val dialogToken = currentDialog?.token
        if (currentDialog != null) {
            mutableState.value = mutableState.value.copy(
                dialog = currentDialog.copy(probing = true, probeError = null),
            )
        }
        if (detailToken != null) {
            mutableState.value = mutableState.value.copy(acpClientProbing = true, acpClientProbeError = null)
        }
        scope.launch {
            try {
                val updated = dataSource.probeAcpClientConfigOptions(clientId, targetScope)
                ensureActive()
                check(context.owns(updated.owner)) { "ACP client ownership changed." }
                if (!active) return@launch
                val stateNow = mutableState.value
                val currentEntry = stateNow.acpClients.firstOrNull { it.id == clientId }
                val sameOperationTarget = probeEpoch == acpCatalogEpoch &&
                    updated.id == clientId &&
                    updated.acpLaunchIdentity() == expectedLaunchKey &&
                    currentEntry != null &&
                    currentEntry.acpLaunchIdentity() == expectedLaunchKey
                val nextClients = if (sameOperationTarget) {
                    syncClientOnlineFlags(
                        stateNow.acpClients.map { existing ->
                            if (existing.id == clientId && existing.acpLaunchIdentity() == expectedLaunchKey) {
                                existing.copy(cachedConfigOptions = updated.cachedConfigOptions)
                            } else existing
                        },
                        stateNow.environments,
                    )
                } else {
                    stateNow.acpClients
                }
                val dlg = stateNow.dialog
                val nextDialog = if (dlg is ProvidersDialog.EditAcpClient && dlg.token == dialogToken) {
                    val mergeIntoDraft = sameOperationTarget &&
                        dlg.draft.clientId == clientId &&
                        !dlg.draft.hasUnsavedLaunchChanges(currentEntry)
                    dlg.copy(
                        draft = if (mergeIntoDraft) dlg.draft.copy(cachedConfigOptions = updated.cachedConfigOptions) else dlg.draft,
                        probing = false,
                        probeError = null,
                    )
                } else {
                    dlg
                }
                val updateDetail = detailToken != null && isCurrentAcpDetail(clientId, detailToken)
                mutableState.value = stateNow.copy(
                    acpClients = nextClients,
                    dialog = nextDialog,
                    acpClientProbing = if (updateDetail) false else stateNow.acpClientProbing,
                    acpClientProbeError = if (updateDetail && sameOperationTarget) null else stateNow.acpClientProbeError,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val stateNow = mutableState.value
                    val currentEntry = stateNow.acpClients.firstOrNull { it.id == clientId }
                    val stillMatching = probeEpoch == acpCatalogEpoch &&
                        currentEntry != null &&
                        currentEntry.acpLaunchIdentity() == expectedLaunchKey
                    val diagnostic = failure.settingsDiagnostic("Could not probe ACP options")
                    val dlg = stateNow.dialog
                    val nextDialog = if (dlg is ProvidersDialog.EditAcpClient && dlg.token == dialogToken) {
                        dlg.copy(
                            probing = false,
                            probeError = if (stillMatching) diagnostic else dlg.probeError,
                        )
                    } else {
                        dlg
                    }
                    val updateDetail = detailToken != null && isCurrentAcpDetail(clientId, detailToken)
                    mutableState.value = stateNow.copy(
                        dialog = nextDialog,
                        acpClientProbing = if (updateDetail) false else stateNow.acpClientProbing,
                        acpClientProbeError = if (updateDetail && stillMatching) diagnostic else stateNow.acpClientProbeError,
                    )
                    if (stillMatching) dataSource.reportFailure(failure)
                }
            }
        }
    }

    override fun requestDeleteAcpClient(clientId: String) {
        if (!active || writableAcpScope(clientId) == null) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.DeleteAcpClient(token = token, client = client),
        )
    }

    override fun confirmDeleteAcpClient(token: Long) {
        val current = admissibleDialog<ProvidersDialog.DeleteAcpClient>(token) ?: return
        val targetScope = writableAcpScope(current.client.id) ?: return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteAcpClientConfig(current.client.id, targetScope)
                ensureActive()
                if (!active) return@launch
                acpRefreshJob?.cancel()
                acpRefreshJob = null
                acpCatalogEpoch++
                val remaining = mutableState.value.acpClients.filterNot { it.id == current.client.id }
                val nextDialog = if (currentDialogToken() == token) ProvidersDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    acpClients = remaining,
                    acpClientsLoading = false,
                    dialog = nextDialog,
                )
                reconcileAcpDetail()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(
                        dialog = current.copy(
                            deleting = false,
                            error = failure.diagnosticMessage("Could not delete ACP client."),
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun close() {
        if (mutableState.value.closed) return
        stopUsageObservation()
        stopAcpUsageObservation()
        acpRefreshJob?.cancel()
        connectionTestTrackers.clear()
        catalogRefreshTrackers.values.forEach { it.cooldownJob?.cancel() }
        catalogRefreshTrackers.clear()
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.Hidden,
            testStates = emptyMap(),
            catalogRefreshStates = emptyMap(),
            detailUsage = SettingsAccountUsageState.Unavailable,
            acpClientUsage = null,
            closed = true,
        )
        owner.cancel()
    }

    // --- Internal Helpers ---

    private fun reconcileAcpDetail() {
        val current = mutableState.value
        val detail = current.route as? ProvidersRoute.AcpClientDetail ?: return
        val client = current.acpClients.firstOrNull { it.id == detail.clientId }
        if (client == null) {
            navigateToOverview()
            return
        }
        val token = acpUsageObservationToken ?: return
        val previous = acpUsageObservedTarget
        val next = observedAcpUsageTarget(client, current.environments)
        if (previous == next) return
        if (previous == null || previous.clientId != next.clientId || previous.launchKey != next.launchKey) {
            stopAcpUsageObservation()
            mutableState.value = mutableState.value.copy(
                acpClientUsage = null,
                acpClientProbing = false,
                acpClientProbeError = null,
            )
            startAcpUsageObservation(client)
            return
        }

        // Only the connection changed. Keep the detail token used by an in-flight options probe.
        acpUsageObservedTarget = next
        if (classifyAcpUsageEligibility(client.command, client.args) != AcpUsageEligibility.SupportedAgyCli) return
        val usage = current.acpClientUsage
        if (next.online && usage is AcpAccountUsageState.Unavailable &&
            usage.reason == AcpAccountUsageUnavailableReason.EnvironmentOffline
        ) {
            mutableState.value = current.copy(acpClientUsage = AcpAccountUsageState.Loading(usage.previous))
        }
        loadAcpUsage(client.id, token, refresh = false)
    }

    private fun submitInlineProviderUpdate(
        providerId: String,
        request: UpdateProviderRequest,
        fallbackError: String,
    ) {
        val targetScope = providerScope ?: return
        val isCurrentDetail = (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId == providerId
        if (isCurrentDetail) {
            mutableState.value = mutableState.value.copy(detailUpdating = true, detailError = null)
        }
        scope.launch {
            try {
                dataSource.updateProvider(request.copy(scope = targetScope))
                ensureActive()
                if (!active) return@launch
                if ((mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId == providerId) {
                    mutableState.value = mutableState.value.copy(detailUpdating = false, detailError = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId == providerId) {
                    val message = if (failure.isProviderGenerationConflict()) {
                        ProviderGenerationConflictMessage
                    } else {
                        failure.diagnosticMessage(fallbackError)
                    }
                    mutableState.value = mutableState.value.copy(
                        detailUpdating = false,
                        detailError = message,
                    )
                }
                if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
    }

    private fun submitProviderUpdate(
        token: Long,
        fallbackError: String,
        buildRequest: () -> UpdateProviderRequest,
        onSuccess: (ProviderSummary) -> Unit,
    ) {
        val request = try {
            buildRequest()
        } catch (invalid: IllegalArgumentException) {
            showProviderUpdateError(token, invalid.message ?: "Invalid provider update.")
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            handleProviderUpdateFailure(token, failure, fallbackError)
            return
        }
        val targetScope = providerScope ?: return
        findProvider(request.id) ?: return
        updateProviderEditDialog(token) { it.copy(saving = true, error = null) }
        scope.launch {
            try {
                val updated = dataSource.updateProvider(request.copy(scope = targetScope))
                ensureActive()
                if (!active) return@launch
                onSuccess(updated)
            } catch (cancelled: CancellationException) {
                if (active) {
                    updateProviderEditDialog(token) { it.copy(saving = false) }
                }
                throw cancelled
            } catch (failure: Throwable) {
                handleProviderUpdateFailure(token, failure, fallbackError)
            }
        }
    }

    private fun handleProviderUpdateFailure(
        token: Long,
        failure: Throwable,
        fallbackError: String,
    ) {
        if (failure.isProviderGenerationConflict()) {
            if (active) {
                updateProviderEditDialog(token) {
                    it.copy(
                        saving = false,
                        error = ProviderGenerationConflictMessage,
                        generationConflict = true,
                    )
                }
            }
            return
        }
        if (active) {
            showProviderUpdateError(token, failure.diagnosticMessage(fallbackError))
        }
        dataSource.reportFailure(failure)
    }

    private fun startUsageObservation(state: ProvidersSettingsState, next: OAuthUsageObservation?) {
        stopUsageObservation()
        observedOAuthUsage = next
        val connection = next?.connection
        if (connection == null || connection.health != ProviderHealth.Active) {
            mutableState.value = state.copy(detailUsage = SettingsAccountUsageState.Unavailable)
            return
        }
        val token = nextToken++
        usageObservationToken = token
        val loading = SettingsAccountUsageState.Loading()
        observedProviderUsage.value = loading
        mutableState.value = state.copy(detailUsage = loading)
        usageObservationJob = scope.launch { loadProviderUsage(connection.providerId, token, refresh = false) }
    }

    private fun isCurrentProviderUsage(providerId: String, token: Long): Boolean {
        val connection = observedOAuthUsage?.connection ?: return false
        return active && usageObservationToken == token && connection.providerId == providerId &&
            connection.health == ProviderHealth.Active && mutableState.value.route == ProvidersRoute.ProviderDetail(providerId)
    }

    private suspend fun loadProviderUsage(providerId: String, token: Long, refresh: Boolean, propagate: Boolean = false) {
        val context = currentCoroutineContext()
        fun current(): Boolean {
            context.ensureActive()
            return isCurrentProviderUsage(providerId, token)
        }
        if (!current()) return
        fun publish(usage: SettingsAccountUsageState) {
            if (!current()) return
            observedProviderUsage.value = usage
            mutableState.value = mutableState.value.copy(detailUsage = usage)
        }
        val previous = observedProviderUsage.value.snapshotOrNull()
        if (refresh) publish(SettingsAccountUsageState.Loading(previous))
        try {
            val targetScope = providerScope?.takeIf { findProvider(providerId) != null }
            if (targetScope == null) {
                publish(dataSource.getProviderAccountUsage(providerId))
                return
            }
            val cached = if (refresh) null else dataSource.getProviderAccountUsage(providerId)
            when (cached) {
                null, is SettingsAccountUsageState.Loading, is SettingsAccountUsageState.Redeeming -> {
                    if (!current()) return
                    publish(dataSource.refreshProviderAccountUsage(providerId, targetScope))
                }
                else -> publish(cached)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (!current()) return
            publish(SettingsAccountUsageState.Failed(failure.diagnosticMessage("Could not load account usage."), previous))
            if (propagate) throw failure
            if (refresh) dataSource.reportFailure(failure)
        }
    }

    private fun stopUsageObservation() {
        usageObservationToken = null
        observedOAuthUsage = null
        usageObservationJob?.cancel()
        usageObservationJob = null
        closeUsageResetChild()
        observedProviderUsage.value = SettingsAccountUsageState.Unavailable
    }

    private fun closeUsageResetChild() {
        mutableUsageReset.value?.close()
        mutableUsageReset.value = null
    }

    private fun visibleProvider(providerId: String): ProviderSummary? =
        mutableState.value.providerCatalogs.firstOrNull { it.provider.id == providerId }?.provider

    private fun findProvider(providerId: String): ProviderSummary? =
        visibleProvider(providerId)?.takeIf { providerScope != null && !it.readOnly && context.owns(it.owner) }

    private fun currentDialogToken(): Long? = when (val dlg = mutableState.value.dialog) {
        ProvidersDialog.Hidden -> null
        is ProvidersDialog.AddApiKey -> dlg.token
        is ProvidersDialog.EditConnection -> dlg.token
        is ProvidersDialog.EditImageModel -> dlg.token
        is ProvidersDialog.EditRule -> dlg.token
        is ProvidersDialog.AddExtraModel -> dlg.token
        is ProvidersDialog.DeleteProvider -> dlg.token
        is ProvidersDialog.EditAcpClient -> dlg.token
        is ProvidersDialog.DeleteAcpClient -> dlg.token
    }

    private fun showProviderUpdateError(token: Long, message: String) {
        updateProviderEditDialog(token) { it.copy(saving = false, error = message) }
    }

    private fun closeDialogIfCurrent(token: Long) {
        if (currentDialogToken() == token) {
            mutableState.value = mutableState.value.copy(dialog = ProvidersDialog.Hidden)
        }
    }

    private fun providerForReload(
        providerId: String,
        expectedGeneration: Long,
        token: Long,
    ): ProviderSummary? {
        val provider = findProvider(providerId) ?: run {
            navigateToOverview()
            return null
        }
        if (provider.generation <= expectedGeneration) {
            updateProviderEditDialog(token) {
                it.copy(error = ProviderReloadWaitingMessage, generationConflict = true)
            }
            return null
        }
        return provider
    }

    private fun updateProviderEditDialog(
        token: Long,
        transform: (ProviderEditDialogState) -> ProviderEditDialogState,
    ) {
        val next = when (val current = mutableState.value.dialog) {
            is ProvidersDialog.EditConnection -> if (current.token == token) {
                val state = transform(ProviderEditDialogState(current.saving, current.error, current.generationConflict))
                current.copy(
                    saving = state.saving,
                    error = state.error,
                    generationConflict = state.generationConflict,
                )
            } else null
            is ProvidersDialog.EditImageModel -> if (current.token == token) {
                val state = transform(ProviderEditDialogState(current.saving, current.error, current.generationConflict))
                current.copy(
                    saving = state.saving,
                    error = state.error,
                    generationConflict = state.generationConflict,
                )
            } else null
            is ProvidersDialog.EditRule -> if (current.token == token) {
                val state = transform(ProviderEditDialogState(current.saving, current.error, current.generationConflict))
                current.copy(
                    saving = state.saving,
                    error = state.error,
                    generationConflict = state.generationConflict,
                )
            } else null
            is ProvidersDialog.AddExtraModel -> if (current.token == token) {
                val state = transform(ProviderEditDialogState(current.saving, current.error, current.generationConflict))
                current.copy(
                    saving = state.saving,
                    error = state.error,
                    generationConflict = state.generationConflict,
                )
            } else null
            else -> null
        } ?: return
        mutableState.value = mutableState.value.copy(dialog = next)
    }

    private fun setAddApiKeyError(token: Long, message: String) {
        val current = mutableState.value.dialog as? ProvidersDialog.AddApiKey ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(dialog = current.copy(saving = false, error = message))
    }

    private fun setEditAcpError(token: Long, message: String) {
        val current = mutableState.value.dialog as? ProvidersDialog.EditAcpClient ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(dialog = current.copy(saving = false, error = message))
    }

    private fun setDetailError(providerId: String, message: String) {
        val detail = mutableState.value.route as? ProvidersRoute.ProviderDetail ?: return
        if (detail.providerId != providerId) return
        mutableState.value = mutableState.value.copy(detailError = message)
    }
}

private data class ProviderEditDialogState(
    val saving: Boolean,
    val error: String?,
    val generationConflict: Boolean,
)

private const val ProviderReloadWaitingMessage: String =
    "Waiting for the latest provider snapshot. Try reloading again."

private fun ProvidersDialog.targetProviderId(): String? = when (this) {
    is ProvidersDialog.EditConnection -> providerId
    is ProvidersDialog.EditImageModel -> providerId
    is ProvidersDialog.EditRule -> providerId
    is ProvidersDialog.AddExtraModel -> providerId
    is ProvidersDialog.DeleteProvider -> provider.id
    ProvidersDialog.Hidden,
    is ProvidersDialog.AddApiKey,
    is ProvidersDialog.EditAcpClient,
    is ProvidersDialog.DeleteAcpClient,
    -> null
}

private fun ProviderSummary.toConnectionDraft(): ConnectionDraft = ConnectionDraft(
    protocol = protocol,
    label = label,
    baseUrl = baseUrl.orEmpty(),
    apiKey = "",
    geminiStore = geminiStore ?: true,
)

private fun ProviderModelOverrideRule.toRuleDraft(): RuleDraft = RuleDraft(
    pattern = pattern,
    contextWindowText = contextWindow?.toString().orEmpty(),
    usablePercentText = effectiveContextWindowPercent?.toString().orEmpty(),
    autoCompactionLimitText = autoCompactionTokenLimit?.toString().orEmpty(),
)

private fun ProvidersDialog.EditRule.editedRules(
    onInvalid: (String) -> Unit,
    edit: (MutableList<ProviderModelOverrideRule>, ProviderModelOverrideRule) -> Unit,
): List<ProviderModelOverrideRule>? {
    val parsed = parseRuleDraft(draft)
    val parsedRule = parsed.rule
    if (parsedRule == null) {
        onInvalid(checkNotNull(parsed.error))
        return null
    }
    return baseRules.toMutableList().also { edit(it, parsedRule) }
}

public actual fun parseRuleDraft(draft: RuleDraft): ParsedRuleDraft {
    val pattern = draft.pattern.trim()
    val contextWindow = parseHumanTokenCount(draft.contextWindowText)
    val contextWindowError = if (contextWindow == null && draft.contextWindowText.isNotBlank()) {
        "Context window must be a positive integer or decimal k/m value (e.g. 256k, 1m)."
    } else null
    val usablePercent = parseEffectiveContextWindowPercent(draft.usablePercentText)
    val usablePercentError = if (usablePercent == null && draft.usablePercentText.isNotBlank()) {
        "Usable % must be an integer between $MinEffectiveContextWindowPercent and $MaxEffectiveContextWindowPercent."
    } else null
    val autoCompactionLimit = parseHumanTokenCount(draft.autoCompactionLimitText)
    val autoCompactionLimitError = if (autoCompactionLimit == null && draft.autoCompactionLimitText.isNotBlank()) {
        "Auto-compaction limit must be a positive integer or decimal k/m value (e.g. 200k)."
    } else null

    val error = when {
        pattern.isEmpty() -> "Pattern is required."
        contextWindowError != null -> contextWindowError
        usablePercentError != null -> usablePercentError
        autoCompactionLimitError != null -> autoCompactionLimitError
        contextWindow == null && usablePercent == null && autoCompactionLimit == null ->
            "Specify at least one override field."
        else -> null
    }
    val result = if (error != null) null else runCatching {
        ProviderModelOverrideRule(
            pattern = pattern,
            contextWindow = contextWindow,
            effectiveContextWindowPercent = usablePercent,
            autoCompactionTokenLimit = autoCompactionLimit,
        )
    }
    return ParsedRuleDraft(
        trimmedPattern = pattern,
        contextWindow = contextWindow,
        contextWindowError = contextWindowError,
        usablePercent = usablePercent,
        usablePercentError = usablePercentError,
        autoCompactionLimit = autoCompactionLimit,
        autoCompactionLimitError = autoCompactionLimitError,
        rule = result?.getOrNull(),
        error = error ?: result?.exceptionOrNull()?.let { it.message ?: "Invalid override rule." },
    )
}

private fun buildCompactionStrategy(
    kind: CompactionStrategyKind,
): ProviderCompactionStrategy = when (kind) {
    CompactionStrategyKind.RemoteV2 -> ProviderCompactionStrategy.RemoteV2
    CompactionStrategyKind.LocalSummary -> ProviderCompactionStrategy.LocalSummary()
    CompactionStrategyKind.Disabled -> ProviderCompactionStrategy.Disabled
}

private fun Throwable.isProviderGenerationConflict(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth++ < 8) {
        if (current is BusinessCallException && current.reportedError?.code == BusinessErrorCode.PROVIDER_GENERATION_CONFLICT) {
            return true
        }
        current = current.cause
    }
    return false
}

private fun Throwable.diagnosticMessage(fallback: String): String = settingsDiagnostic(fallback)

private data class ProviderAccountConnection(
    val providerId: String,
    val accountId: String?,
    val email: String?,
    val health: ProviderHealth,
)

private fun ProviderSummary.accountConnection(): ProviderAccountConnection =
    ProviderAccountConnection(id, accountId, email, health)

private data class ConnectionTestTracker(
    val epoch: Long,
    val generation: Long,
    val connection: CatalogConnectionSignature,
)

private class CatalogRefreshTracker(
    val epoch: Long,
    val startedConnection: CatalogConnectionSignature,
) {
    var anchor: CatalogRefreshAnchor? = null
    var cooldownJob: Job? = null
}

private fun List<ProviderCatalogEntry>.refreshableCatalog(id: String): ProviderCatalogEntry? =
    firstOrNull { it.provider.id == id && it.canRefreshCatalog }

private data class CatalogConnectionSignature(
    val protocol: ProviderProtocol,
    val llmEnabled: Boolean,
    val searchEnabled: Boolean,
    val baseUrl: String?,
    val apiKeyMasked: String?,
    val account: ProviderAccountConnection,
    val apiKeyGeneration: Long?,
)

// A same-account OAuth renewal can itself cause Superseded; keep apiKeyGeneration null for OAuth
// so token renewals never clear cooldown, while any API key generation change prevents stale
// in-flight or settled feedback from crossing a same-mask key rotation.
private fun ProviderSummary.catalogConnection(): CatalogConnectionSignature =
    CatalogConnectionSignature(
        protocol, ProviderCapability.Llm in capabilities, ProviderCapability.WebSearch in capabilities,
        baseUrl, apiKeyMasked, accountConnection(),
        generation.takeIf { protocol.isApiKey },
    )

private data class CatalogRefreshAnchor(
    val attempt: ModelCatalogAttemptDiagnostic?,
    val lastSucceededAt: Instant?,
    val connection: CatalogConnectionSignature,
)

private fun ModelCatalogStatus.refreshAnchor(provider: ProviderSummary): CatalogRefreshAnchor =
    CatalogRefreshAnchor(lastAttempt, lastSucceededAt, provider.catalogConnection())

private fun ModelCatalogStatus.hasAdvancedPast(anchor: CatalogRefreshAnchor): Boolean {
    val attempt = lastAttempt
    if (attempt != null && attempt != anchor.attempt &&
        (anchor.attempt == null || attempt.attemptedAt >= anchor.attempt.attemptedAt)
    ) return true
    val success = lastSucceededAt ?: return false
    return anchor.lastSucceededAt == null || success > anchor.lastSucceededAt
}

// Only adjacent stream snapshots establish a reset: the RPC snapshot may be ahead of both.
private fun ModelCatalogStatus.wasResetFrom(previous: ModelCatalogStatus): Boolean =
    (previous.lastAttempt != null && lastAttempt == null) ||
        (previous.lastSucceededAt != null && lastSucceededAt == null) ||
        (previous.source == ModelCatalogSource.Remote && source == ModelCatalogSource.BuiltIn)

private fun ProviderModelRefreshState.isExpiredAt(now: Instant): Boolean =
    this is ProviderModelRefreshState.Cooldown && retryAfterAt != null && retryAfterAt <= now

private data class OAuthUsageObservation(val connection: ProviderAccountConnection, val lastRefreshAt: Instant?)

private fun ProviderSummary.toOAuthUsageObservation(): OAuthUsageObservation? =
    if (protocol == ProviderProtocol.ChatGptOAuth) OAuthUsageObservation(accountConnection(), lastRefreshAt) else null

private fun syncClientOnlineFlags(
    clients: List<AcpClientConfig>,
    environments: List<EnvironmentDescriptor>,
): List<AcpClientConfig> {
    if (environments.isEmpty()) return clients
    val byId = environments.associateBy { it.environmentId.value }
    return clients.map { client ->
        val env = byId[client.environmentId]
        if (env == null) client
        else client.copy(
            online = env.status == EnvironmentStatus.Online,
            environmentName = env.displayName.ifBlank { client.environmentName.ifBlank { client.environmentId } },
        )
    }
}

private fun upsertClientInList(
    clients: List<AcpClientConfig>,
    saved: AcpClientConfig,
): List<AcpClientConfig> {
    val index = clients.indexOfFirst { it.id == saved.id }
    return if (index >= 0) {
        clients.toMutableList().apply { set(index, saved) }
    } else {
        clients + saved
    }
}

private data class AcpLaunchIdentity(
    val environmentId: String,
    val command: String,
    val args: List<String>,
)

private fun AcpClientConfig.acpLaunchIdentity(): AcpLaunchIdentity =
    AcpLaunchIdentity(environmentId, command, args)

private data class AcpUsageObservedTarget(
    val clientId: String,
    val launchKey: AcpLaunchIdentity,
    val online: Boolean,
    val connectionGeneration: ConnectionGeneration?,
)

private fun observedAcpUsageTarget(
    client: AcpClientConfig,
    environments: List<EnvironmentDescriptor>,
): AcpUsageObservedTarget = AcpUsageObservedTarget(
    clientId = client.id,
    launchKey = client.acpLaunchIdentity(),
    online = client.online,
    connectionGeneration = environments.firstOrNull { it.environmentId.value == client.environmentId }?.connectionGeneration,
)
