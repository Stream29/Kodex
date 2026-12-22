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
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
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
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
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
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var nextToken: Long = 1L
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

    private val mutableState = MutableStateFlow(
        ProvidersSettingsState(
            providerCatalogs = dataSource.providerCatalogs.value,
            environments = dataSource.environments.value,
            toolRouting = dataSource.toolRouting.value,
            rememberedSummaryModels = extractRememberedSummaryModels(dataSource.providerCatalogs.value, emptyMap()),
        ),
    )
    private val mutableUsageReset = MutableStateFlow<UsageResetViewModel?>(null)

    override val state: StateFlow<ProvidersSettingsState> = mutableState.asStateFlow()
    override val usageReset: StateFlow<UsageResetViewModel?> = mutableUsageReset.asStateFlow()

    private val active: Boolean
        get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            dataSource.providerCatalogs.collect { catalogs ->
                if (!active) return@collect
                reconcileProviderCatalogs(catalogs)
            }
        }
        scope.launch {
            dataSource.environments.collect { envs ->
                if (!active) return@collect
                mutableState.value = mutableState.value.copy(
                    environments = envs,
                    acpClients = syncClientOnlineFlags(mutableState.value.acpClients, envs),
                )
                reconcileAcpDetail()
            }
        }
        scope.launch {
            dataSource.toolRouting.collect { routing ->
                if (!active) return@collect
                mutableState.value = mutableState.value.copy(toolRouting = routing)
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun reconcileProviderCatalogs(catalogs: List<ProviderCatalogEntry>) {
        val current = mutableState.value
        val validIds = catalogs.mapTo(HashSet(catalogs.size)) { it.provider.id }
        val nextRemembered = extractRememberedSummaryModels(catalogs, current.rememberedSummaryModels)
            .filterKeys { it in validIds }
        val nextTestStates = current.testStates.filterKeys { it in validIds }
        val nextRefreshStates = reconcileCatalogRefreshes(current, catalogs)
        val route = current.route
        val detailProvider = (route as? ProvidersRoute.ProviderDetail)?.let { detail ->
            catalogs.firstOrNull { it.provider.id == detail.providerId }?.provider
        }
        val detailDeleted = route is ProvidersRoute.ProviderDetail && detailProvider == null
        if (detailDeleted) stopUsageObservation()
        val nextRoute = if (detailDeleted) ProvidersRoute.Overview else route
        val dialogProviderId = current.dialog.targetProviderId()
        val dialogDeleted = dialogProviderId != null && dialogProviderId !in validIds
        val nextDialog = if (dialogDeleted) ProvidersDialog.Hidden else current.dialog
        val nextReturnFocus = current.returnFocusProviderId?.takeIf { it in validIds }
        val nextState = current.copy(
            providerCatalogs = catalogs,
            testStates = nextTestStates,
            catalogRefreshStates = nextRefreshStates,
            route = nextRoute,
            returnFocusProviderId = if (detailDeleted) null else nextReturnFocus,
            detailUsage = if (detailDeleted) SettingsAccountUsageState.Unavailable else current.detailUsage,
            detailUpdating = if (detailDeleted) false else current.detailUpdating,
            detailError = if (detailDeleted) null else current.detailError,
            showAllEffectiveModels = if (detailDeleted) false else current.showAllEffectiveModels,
            rememberedSummaryModels = nextRemembered,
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
        refreshAcpClients()
        val acpDetail = mutableState.value.route as? ProvidersRoute.AcpClientDetail
        if (acpDetail != null) {
            if (acpUsageObservationToken == null) {
                mutableState.value.acpClients.firstOrNull { it.id == acpDetail.clientId }?.let(::startAcpUsageObservation)
            }
            return
        }
        val detail = mutableState.value.route as? ProvidersRoute.ProviderDetail ?: return
        val provider = findProvider(detail.providerId)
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
        val provider = findProvider(providerId) ?: return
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
        val requestToken = nextToken++
        acpUsageRequestToken = requestToken
        acpUsageObservationJob?.cancel()
        if (refresh) mutableState.value = mutableState.value.copy(
            acpClientUsage = AcpAccountUsageState.Loading(mutableState.value.acpClientUsage?.snapshotOrNull()),
        )
        acpUsageObservationJob = scope.launch {
            try {
                val usage = if (refresh) {
                    dataSource.refreshAcpClientAccountUsage(clientId)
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
            ?.takeIf { findProvider(it) != null }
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
        if (!active) return
        val current = mutableState.value.dialog
        if (currentDialogToken() != token || current.isMutationInFlight()) return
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

    override fun reloadDialog(token: Long) {
        if (!active) return
        when (val dlg = mutableState.value.dialog) {
            is ProvidersDialog.EditConnection -> {
                if (dlg.token != token) return
                val provider = findProvider(dlg.providerId) ?: run {
                    navigateToOverview()
                    return
                }
                mutableState.value = mutableState.value.copy(
                    dialog = dlg.copy(
                        expectedGeneration = provider.generation,
                        draft = provider.toConnectionDraft(),
                        saving = false,
                        error = null,
                        generationConflict = false,
                    ),
                )
            }
            is ProvidersDialog.EditImageModel -> {
                if (dlg.token != token) return
                val provider = findProvider(dlg.providerId) ?: run {
                    navigateToOverview()
                    return
                }
                mutableState.value = mutableState.value.copy(
                    dialog = dlg.copy(
                        expectedGeneration = provider.generation,
                        imageModel = provider.imageModel.orEmpty(),
                        saving = false,
                        error = null,
                        generationConflict = false,
                    ),
                )
            }
            is ProvidersDialog.EditRule -> {
                if (dlg.token != token || dlg.saving) return
                val provider = findProvider(dlg.providerId) ?: run {
                    navigateToOverview()
                    return
                }
                val staleSnapshot = provider.generation < dlg.expectedGeneration ||
                    (dlg.generationConflict && provider.generation == dlg.expectedGeneration)
                if (staleSnapshot) {
                    if (dlg.generationConflict) {
                        mutableState.value = mutableState.value.copy(
                            dialog = dlg.copy(
                                error = ProviderReloadWaitingMessage,
                                generationConflict = true,
                            ),
                        )
                    }
                    return
                }
                val ruleIndex = dlg.ruleIndex
                if (ruleIndex == null) {
                    mutableState.value = mutableState.value.copy(
                        dialog = dlg.copy(
                            expectedGeneration = provider.generation,
                            baseRules = provider.modelOverrides,
                            saving = false,
                            error = null,
                            generationConflict = false,
                        ),
                    )
                } else if (ruleIndex in provider.modelOverrides.indices) {
                    mutableState.value = mutableState.value.copy(
                        dialog = dlg.copy(
                            expectedGeneration = provider.generation,
                            baseRules = provider.modelOverrides,
                            draft = provider.modelOverrides[ruleIndex].toRuleDraft(),
                            saving = false,
                            error = null,
                            generationConflict = false,
                        ),
                    )
                } else {
                    mutableState.value = mutableState.value.copy(
                        dialog = ProvidersDialog.Hidden,
                        detailError = "Override rule was removed elsewhere.",
                    )
                }
            }
            is ProvidersDialog.AddExtraModel -> {
                if (dlg.token != token) return
                val provider = findProvider(dlg.providerId) ?: run {
                    navigateToOverview()
                    return
                }
                mutableState.value = mutableState.value.copy(
                    dialog = dlg.copy(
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
        val normalizedLabel = label?.trim()?.takeIf(String::isNotEmpty)
        dataSource.openChatGptOAuthLogin(OpenAiOAuthTarget.CreateNew(normalizedLabel))
    }

    override fun requestReloginProvider(providerId: String) {
        if (!active || providerId.isBlank()) return
        // Preserve current route (e.g. ProviderDetail(providerId)) across OAuth Re-login round-trip.
        dataSource.openChatGptOAuthLogin(OpenAiOAuthTarget.Relogin(providerId))
    }

    override fun openAddApiKey(protocol: ProviderProtocol) {
        if (!active || !protocol.isApiKey) return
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.AddApiKey ?: return
        if (current.token != token || current.saving) return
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.AddApiKey ?: return
        if (current.token != token || current.saving) return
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
        val compactionStrategy = buildCompactionStrategy(draft.compactionKind, draft.summaryModel)
        val imageModel = draft.imageModel.trim().takeIf(String::isNotEmpty)
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null),
        )
        scope.launch {
            try {
                dataSource.upsertApiKeyProvider(
                    UpsertApiKeyProviderRequest(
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditConnection ?: return
        if (current.token != token || current.saving) return
        val updated = transform(current.draft).copy(protocol = current.draft.protocol)
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = updated, error = null),
        )
    }

    override fun saveConnectionDraft(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditConnection ?: return
        if (current.token != token || current.saving) return
        val draft = current.draft
        val label = draft.label.trim()
        if (label.isEmpty()) {
            setEditConnectionError(token, "Provider label is required.", generationConflict = false)
            return
        }
        val baseUrl = if (draft.protocol.isApiKey && draft.protocol != ProviderProtocol.GeminiInteractions) {
            val trimmed = draft.baseUrl.trim()
            if (trimmed.isEmpty()) {
                setEditConnectionError(token, "Base URL is required.", generationConflict = false)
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
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        label = label,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        geminiStore = draft.geminiStore.takeIf { draft.protocol == ProviderProtocol.GeminiInteractions },
                    ),
                )
                if (!active) return@launch
                val nextDialog = if (currentDialogToken() == token) ProvidersDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    dialog = nextDialog,
                    testStates = mutableState.value.testStates - current.providerId,
                    catalogRefreshStates = removeCatalogRefresh(current.providerId),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    if (failure.isProviderGenerationConflict()) {
                        setEditConnectionError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setEditConnectionError(
                            token,
                            failure.diagnosticMessage("Could not update connection settings."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditImageModel ?: return
        if (current.token != token || current.saving) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(imageModel = imageModel, error = null),
        )
    }

    override fun saveImageModel(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditImageModel ?: return
        if (current.token != token || current.saving) return
        val normalized = current.imageModel.trim().takeIf(String::isNotEmpty)
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        imageModel = ProviderImageModelPatch(normalized),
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
                    if (failure.isProviderGenerationConflict()) {
                        setEditImageModelError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setEditImageModelError(
                            token,
                            failure.diagnosticMessage("Could not update image model."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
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
        val strategy = when (kind) {
            CompactionStrategyKind.RemoteV2 -> ProviderCompactionStrategy.RemoteV2
            CompactionStrategyKind.LocalSummary -> {
                val remembered = mutableState.value.rememberedSummaryModels[providerId]
                    ?: (provider.compactionStrategy as? ProviderCompactionStrategy.LocalSummary)?.summaryModel
                ProviderCompactionStrategy.LocalSummary(summaryModel = remembered)
            }
            CompactionStrategyKind.Disabled -> ProviderCompactionStrategy.Disabled
        }
        setProviderCompactionStrategy(providerId, strategy)
    }

    override fun setProviderSummaryModel(providerId: String, model: OpenAiModelId?) {
        if (!active) return
        val normalized = model?.value?.trim()?.takeIf(String::isNotEmpty)?.let(::OpenAiModelId)
        val nextRemembered = if (normalized != null) {
            mutableState.value.rememberedSummaryModels + (providerId to normalized)
        } else {
            mutableState.value.rememberedSummaryModels - providerId
        }
        mutableState.value = mutableState.value.copy(rememberedSummaryModels = nextRemembered)
        setProviderCompactionStrategy(providerId, ProviderCompactionStrategy.LocalSummary(summaryModel = normalized))
    }

    override fun setProviderCompactionStrategy(providerId: String, strategy: ProviderCompactionStrategy) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (provider.compactionStrategy == strategy) return
        if (strategy == ProviderCompactionStrategy.RemoteV2 && CompactionStrategyKind.RemoteV2 !in provider.protocol.compactionKinds()) {
            setDetailError(providerId, "${provider.protocol.displayLabel()} does not support remote compaction.")
            return
        }
        if (strategy is ProviderCompactionStrategy.LocalSummary && strategy.summaryModel != null) {
            mutableState.value = mutableState.value.copy(
                rememberedSummaryModels = mutableState.value.rememberedSummaryModels + (providerId to strategy.summaryModel!!),
            )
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.AddExtraModel ?: return
        if (current.token != token || current.saving) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(modelId = modelId, error = null),
        )
    }

    override fun saveAddExtraModel(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.AddExtraModel ?: return
        if (current.token != token || current.saving) return
        val provider = findProvider(current.providerId) ?: run {
            navigateToOverview()
            return
        }
        val trimmed = current.modelId.trim()
        if (trimmed.isEmpty()) {
            setAddExtraModelError(token, "Model ID is required.", generationConflict = false)
            return
        }
        val nextIds = provider.extraModelIds + OpenAiModelId(trimmed)
        try {
            validateExtraModelIds(nextIds)
        } catch (invalid: IllegalArgumentException) {
            setAddExtraModelError(token, invalid.message ?: "Invalid extra model ID.", generationConflict = false)
            return
        }
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        extraModelIds = nextIds,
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
                    if (failure.isProviderGenerationConflict()) {
                        setAddExtraModelError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setAddExtraModelError(
                            token,
                            failure.diagnosticMessage("Could not add extra model ID."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditRule ?: return
        if (current.token != token || current.saving) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = transform(current.draft), error = null),
        )
    }

    override fun saveRuleDraft(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditRule ?: return
        if (current.token != token || current.saving) return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val parsed = parseRuleDraft(current.draft)
        val parsedRule = parsed.rule
        if (parsedRule == null) {
            setEditRuleError(token, checkNotNull(parsed.error), generationConflict = false)
            return
        }
        val nextRules = current.baseRules.toMutableList()
        val index = current.ruleIndex
        if (index == null) {
            nextRules += parsedRule
        } else {
            nextRules[index] = parsedRule
        }
        try {
            validateModelOverrideRules(nextRules)
        } catch (invalid: IllegalArgumentException) {
            setEditRuleError(token, invalid.message ?: "Invalid override rules.", generationConflict = false)
            return
        }
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        modelOverrides = nextRules,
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
                    if (failure.isProviderGenerationConflict()) {
                        setEditRuleError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setEditRuleError(
                            token,
                            failure.diagnosticMessage("Could not save override rule."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
    }

    override fun moveRuleInDialog(token: Long, delta: Int) {
        if (!active || delta == 0) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditRule ?: return
        if (current.token != token || current.saving) return
        val index = current.ruleIndex ?: return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val existing = current.baseRules
        val targetIndex = index + delta
        if (targetIndex !in existing.indices) return
        val parsed = parseRuleDraft(current.draft)
        val parsedRule = parsed.rule
        if (parsedRule == null) {
            setEditRuleError(token, checkNotNull(parsed.error), generationConflict = false)
            return
        }
        val nextRules = existing.toMutableList()
        nextRules[index] = parsedRule
        val moved = nextRules.removeAt(index)
        nextRules.add(targetIndex, moved)
        try {
            validateModelOverrideRules(nextRules)
        } catch (invalid: IllegalArgumentException) {
            setEditRuleError(token, invalid.message ?: "Invalid override rules.", generationConflict = false)
            return
        }
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                val updated = dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        modelOverrides = nextRules,
                    ),
                )
                if (!active) return@launch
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    if (failure.isProviderGenerationConflict()) {
                        setEditRuleError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setEditRuleError(
                            token,
                            failure.diagnosticMessage("Could not reorder override rule."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
    }

    override fun removeRuleInDialog(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditRule ?: return
        if (current.token != token || current.saving) return
        val index = current.ruleIndex ?: return
        if (findProvider(current.providerId) == null) {
            navigateToOverview()
            return
        }
        val nextRules = current.baseRules.toMutableList().apply { removeAt(index) }
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null, generationConflict = false),
        )
        scope.launch {
            try {
                dataSource.updateProvider(
                    UpdateProviderRequest(
                        id = current.providerId,
                        expectedGeneration = current.expectedGeneration,
                        modelOverrides = nextRules,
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
                    if (failure.isProviderGenerationConflict()) {
                        setEditRuleError(token, ProviderGenerationConflictMessage, generationConflict = true)
                    } else {
                        setEditRuleError(
                            token,
                            failure.diagnosticMessage("Could not remove override rule."),
                            generationConflict = false,
                        )
                        dataSource.reportFailure(failure)
                    }
                } else if (!failure.isProviderGenerationConflict()) {
                    dataSource.reportFailure(failure)
                }
            }
        }
    }

    // --- Cloud Providers: Diagnostics, Usage & Delete ---

    override fun testProviderConnection(providerId: String) {
        if (!active || providerId.isBlank()) return
        mutableState.value = mutableState.value.copy(
            testStates = mutableState.value.testStates + (providerId to ProviderConnectionTestState.Testing),
        )
        scope.launch {
            try {
                val result = dataSource.testProviderConnection(providerId)
                if (!active || findProvider(providerId) == null) return@launch
                mutableState.value = mutableState.value.copy(
                    testStates = mutableState.value.testStates + (
                        providerId to ProviderConnectionTestState.Completed(result)
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && findProvider(providerId) != null) {
                    mutableState.value = mutableState.value.copy(
                        testStates = mutableState.value.testStates + (
                            providerId to ProviderConnectionTestState.Failed(
                                failure.diagnosticMessage("Connection test failed."),
                            )
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun refreshProviderModels(providerId: String) {
        if (!active || mutableState.value.providerCatalogs.llmProviderFor(providerId) == null) return
        if (mutableState.value.catalogRefreshStates[providerId] is ProviderModelRefreshState.Refreshing) return
        val tracker = CatalogRefreshTracker(++nextCatalogRefreshEpoch)
        catalogRefreshTrackers.put(providerId, tracker)?.cooldownJob?.cancel()
        setCatalogRefresh(providerId, ProviderModelRefreshState.Refreshing)
        scope.launch {
            if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
            val result = try {
                dataSource.refreshProviderModelCatalog(providerId)
            } catch (cancelled: CancellationException) {
                if (isCurrentCatalogRefresh(providerId, tracker.epoch)) setCatalogRefresh(providerId, null)
                throw cancelled
            } catch (failure: Throwable) {
                if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
                val entry = mutableState.value.providerCatalogs.llmProviderFor(providerId) ?: return@launch
                tracker.anchor = entry.catalogStatus.refreshAnchor(entry.provider)
                val message = failure.settingsDiagnostic("Could not refresh model catalog")
                setCatalogRefresh(providerId, ProviderModelRefreshState.Failed(message))
                dataSource.reportFailure(failure)
                return@launch
            }
            if (!isCurrentCatalogRefresh(providerId, tracker.epoch)) return@launch
            val entry = mutableState.value.providerCatalogs.llmProviderFor(providerId) ?: return@launch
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
            val previous = current.providerCatalogs.llmProviderFor(id)
            val next = catalogs.llmProviderFor(id)
            val anchor = catalogRefreshTrackers[id]?.anchor
            val stale = when {
                previous == null || next == null -> true
                next.provider.catalogConnection() != (anchor?.connection ?: previous.provider.catalogConnection()) -> true
                anchor == null -> false // Still in flight: only a connection change can invalidate this request.
                else -> state.isExpiredAt(now) || next.catalogStatus.hasAdvancedPast(anchor) ||
                    next.catalogStatus.wasResetFrom(previous.catalogStatus)
            }
            if (stale) retained = removeCatalogRefresh(id, retained)
        }
        return retained
    }

    override fun refreshProviderUsage(providerId: String) {
        val token = usageObservationToken ?: return
        if (!isCurrentProviderUsage(providerId, token) || usageObservationJob?.isActive == true) return
        usageObservationJob = scope.launch { loadProviderUsage(providerId, token, refresh = true) }
    }

    override fun requestProviderUsageReset(providerId: String) {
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
                    val outcome = dataSource.consumeProviderUsageReset(providerId, creditId)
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.DeleteProvider ?: return
        if (current.token != token || current.deleting) return
        val deletedId = current.provider.id
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteProvider(deletedId)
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
                    testStates = mutableState.value.testStates - deletedId,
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
        if (!active) return
        acpRefreshJob?.cancel()
        val refreshEpoch = ++acpCatalogEpoch
        mutableState.value = mutableState.value.copy(acpClientsLoading = true, acpClientsError = null)
        acpRefreshJob = scope.launch {
            try {
                val clients = dataSource.listAcpClientConfigs()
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
        if (!active) return
        dismissUsageReset()
        val envs = mutableState.value.environments
        val chosenEnv = defaultEnvironmentId?.takeIf(String::isNotBlank)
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
        if (!active) return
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditAcpClient ?: return
        if (current.token != token || current.saving) return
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
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.EditAcpClient ?: return
        if (current.token != token || current.saving || current.probing) return
        val draft = current.draft
        val name = draft.name.trim()
        if (name.isEmpty()) {
            setEditAcpError(token, "ACP client name is required.")
            return
        }
        val environmentId = draft.environmentId.trim()
        if (environmentId.isEmpty()) {
            setEditAcpError(token, "Target environment is required.")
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
                    id = draft.clientId,
                    name = name,
                    environmentId = environmentId,
                    command = command,
                    args = args,
                    defaults = defaults,
                )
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
                val updated = dataSource.probeAcpClientConfigOptions(clientId)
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
        if (!active) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.DeleteAcpClient(token = token, client = client),
        )
    }

    override fun confirmDeleteAcpClient(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersDialog.DeleteAcpClient ?: return
        if (current.token != token || current.deleting) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteAcpClientConfig(current.client.id)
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

    // --- Tool Routing ---

    override fun setWebSearchProvider(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        if (normalized != null && mutableState.value.webSearchProviders.none { it.id == normalized }) return
        val expected = dataSource.toolRouting.value
        val requested = expected.copy(webSearchProviderId = normalized)
        dataSource.admitToolRouting(expected, requested)
    }

    override fun setImageProvider(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        if (normalized != null && mutableState.value.imageProviders.none { it.id == normalized }) return
        val expected = dataSource.toolRouting.value
        val requested = expected.copy(imageProviderId = normalized)
        dataSource.admitToolRouting(expected, requested)
    }

    override fun close() {
        if (mutableState.value.closed) return
        stopUsageObservation()
        stopAcpUsageObservation()
        acpRefreshJob?.cancel()
        catalogRefreshTrackers.values.forEach { it.cooldownJob?.cancel() }
        catalogRefreshTrackers.clear()
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.Hidden,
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
        val isCurrentDetail = (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId == providerId
        if (isCurrentDetail) {
            mutableState.value = mutableState.value.copy(detailUpdating = true, detailError = null)
        }
        scope.launch {
            try {
                dataSource.updateProvider(request)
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
            val cached = if (refresh) null else dataSource.getProviderAccountUsage(providerId)
            when (cached) {
                null, is SettingsAccountUsageState.Loading, is SettingsAccountUsageState.Redeeming -> {
                    if (!current()) return
                    publish(dataSource.refreshProviderAccountUsage(providerId))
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

    private fun findProvider(providerId: String): ProviderSummary? =
        mutableState.value.providerCatalogs.firstOrNull { it.provider.id == providerId }?.provider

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

    private fun setAddApiKeyError(token: Long, message: String) {
        val current = mutableState.value.dialog as? ProvidersDialog.AddApiKey ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(dialog = current.copy(saving = false, error = message))
    }

    private fun setEditConnectionError(token: Long, message: String, generationConflict: Boolean) {
        val current = mutableState.value.dialog as? ProvidersDialog.EditConnection ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = false, error = message, generationConflict = generationConflict),
        )
    }

    private fun setEditImageModelError(token: Long, message: String, generationConflict: Boolean) {
        val current = mutableState.value.dialog as? ProvidersDialog.EditImageModel ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = false, error = message, generationConflict = generationConflict),
        )
    }

    private fun setEditRuleError(token: Long, message: String, generationConflict: Boolean) {
        val current = mutableState.value.dialog as? ProvidersDialog.EditRule ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = false, error = message, generationConflict = generationConflict),
        )
    }

    private fun setAddExtraModelError(token: Long, message: String, generationConflict: Boolean) {
        val current = mutableState.value.dialog as? ProvidersDialog.AddExtraModel ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = false, error = message, generationConflict = generationConflict),
        )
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

private fun extractRememberedSummaryModels(
    catalogs: List<ProviderCatalogEntry>,
    existing: Map<String, OpenAiModelId>,
): Map<String, OpenAiModelId> {
    val result = LinkedHashMap<String, OpenAiModelId>(existing)
    for (entry in catalogs) {
        val strategy = entry.provider.compactionStrategy
        if (strategy is ProviderCompactionStrategy.LocalSummary && strategy.summaryModel != null) {
            result[entry.provider.id] = strategy.summaryModel!!
        }
    }
    return result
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
    summaryModel: String,
): ProviderCompactionStrategy = when (kind) {
    CompactionStrategyKind.RemoteV2 -> ProviderCompactionStrategy.RemoteV2
    CompactionStrategyKind.LocalSummary -> ProviderCompactionStrategy.LocalSummary(
        summaryModel = summaryModel.trim().takeIf(String::isNotEmpty)?.let(::OpenAiModelId),
    )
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

private class CatalogRefreshTracker(val epoch: Long) {
    var anchor: CatalogRefreshAnchor? = null
    var cooldownJob: Job? = null
}

private data class CatalogConnectionSignature(
    val llmEnabled: Boolean,
    val baseUrl: String?,
    val apiKeyMasked: String?,
    val account: ProviderAccountConnection,
)

// A same-account renewal can itself cause Superseded. lastRefreshAt must not dismiss that feedback.
private fun ProviderSummary.catalogConnection(): CatalogConnectionSignature =
    CatalogConnectionSignature(ProviderCapability.Llm in capabilities, baseUrl, apiKeyMasked, accountConnection())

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
