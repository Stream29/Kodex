@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpUsageEligibility
import io.github.stream29.kodex.acp.contract.canRefresh
import io.github.stream29.kodex.acp.contract.classifyAcpUsageEligibility
import io.github.stream29.kodex.acp.contract.snapshotOrNull
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.app.usagereset.createUsageResetViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private var usageObservationJob: Job? = null
    private var usageObservationProviderId: String? = null
    private val observedProviderUsage = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    private var acpRefreshJob: Job? = null
    private var acpCatalogEpoch: Long = 0L
    private var acpUsageObservationJob: Job? = null
    private var acpUsageRefreshJob: Job? = null
    private var acpUsageObservationToken: Long? = null
    private var acpUsageObservedKey: Pair<String, AcpLaunchIdentity>? = null
    private var consecutiveSameKeyEofs: Int = 0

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
        val nextRefreshStates = current.catalogRefreshStates.filterKeys { it in validIds }
        val route = current.route
        val detailDeleted = route is ProvidersRoute.ProviderDetail && route.providerId !in validIds
        if (detailDeleted) {
            stopUsageObservation()
            closeUsageResetChild()
        }
        val nextRoute = if (detailDeleted) ProvidersRoute.Overview else route
        val dialogProviderId = current.dialog.targetProviderId()
        val dialogDeleted = dialogProviderId != null && dialogProviderId !in validIds
        val nextDialog = if (dialogDeleted) ProvidersDialog.Hidden else current.dialog
        val nextReturnFocus = current.returnFocusProviderId?.takeIf { it in validIds }
        mutableState.value = current.copy(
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
    }

    // --- Lifecycle & Navigation ---

    override fun showPage() {
        if (!active) return
        consecutiveSameKeyEofs = 0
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
        if (provider.protocol == ProviderProtocol.ChatGptOAuth && usageObservationProviderId != provider.id) {
            startUsageObservation(provider.id)
        }
    }

    override fun hidePage() {
        if (!active) return
        stopUsageObservation()
        stopAcpUsageObservation()
        closeUsageResetChild()
        acpRefreshJob?.cancel()
        acpRefreshJob = null
        acpCatalogEpoch++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.Hidden,
            acpClientsLoading = false,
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
        stopUsageObservation()
        stopAcpUsageObservation()
        closeUsageResetChild()
        mutableState.value = mutableState.value.copy(
            route = ProvidersRoute.ProviderDetail(provider.id),
            returnFocusProviderId = null,
            returnFocusAcpClientId = null,
            acpClientUsage = null,
            acpClientProbing = false,
            acpClientProbeError = null,
            detailUsage = if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
                SettingsAccountUsageState.Loading()
            } else {
                SettingsAccountUsageState.Unavailable
            },
            detailUpdating = false,
            detailError = null,
            showAllEffectiveModels = false,
            dialog = ProvidersDialog.Hidden,
        )
        if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
            startUsageObservation(provider.id)
            refreshProviderUsage(provider.id)
        }
    }

    override fun openAcpClientDetail(clientId: String) {
        if (!active || mutableState.value.route == ProvidersRoute.AcpClientDetail(clientId)) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        stopUsageObservation()
        stopAcpUsageObservation()
        closeUsageResetChild()
        consecutiveSameKeyEofs = 0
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
        val clientId = client.id
        val launchKey = client.acpLaunchIdentity()
        val token = nextToken++
        acpUsageObservationToken = token
        acpUsageObservedKey = clientId to launchKey
        val eligibility = classifyAcpUsageEligibility(client.command, client.args)
        mutableState.value = mutableState.value.copy(acpClientUsage = when (eligibility) {
            is AcpUsageEligibility.Unsupported -> AcpAccountUsageState.Unavailable(eligibility.reason)
            AcpUsageEligibility.SupportedAgyCli -> AcpAccountUsageState.Loading()
        })
        acpUsageObservationJob = scope.launch {
            try {
                dataSource.observeAcpClientAccountUsage(clientId).collect { usage ->
                    if (isCurrentAcpDetail(clientId, token)) {
                        mutableState.value = mutableState.value.copy(acpClientUsage = usage)
                    }
                }
                // A completed server stream indicates deletion or launch-key retirement.
                if (isCurrentAcpDetail(clientId, token)) {
                    acpUsageObservationJob = null
                    stopAcpUsageObservation()
                    refreshAcpClientsInternal(eofOrigin = clientId to launchKey)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                setAcpUsageError(clientId, token, failure)
            }
        }
        if (eligibility == AcpUsageEligibility.SupportedAgyCli) refreshAcpUsage(clientId, token, 60L)
    }

    override fun refreshAcpClientUsage(clientId: String) {
        val token = acpUsageObservationToken ?: return
        if (isCurrentAcpDetail(clientId, token) && mutableState.value.acpClientUsage?.canRefresh() == true) {
            consecutiveSameKeyEofs = 0
            refreshAcpUsage(clientId, token, null)
        }
    }

    private fun refreshAcpUsage(clientId: String, token: Long, maxAgeSeconds: Long?) {
        if (acpUsageRefreshJob?.isActive == true) return
        acpUsageRefreshJob = scope.launch {
            try {
                dataSource.refreshAcpClientAccountUsage(clientId, maxAgeSeconds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                setAcpUsageError(clientId, token, failure)
            }
        }
    }

    private fun setAcpUsageError(clientId: String, token: Long, failure: Throwable) {
        if (!isCurrentAcpDetail(clientId, token)) return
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
        acpUsageObservedKey = null
        acpUsageObservationJob?.cancel()
        acpUsageObservationJob = null
        acpUsageRefreshJob?.cancel()
        acpUsageRefreshJob = null
    }

    override fun navigateToOverview() {
        if (!active) return
        val originId = (mutableState.value.route as? ProvidersRoute.ProviderDetail)?.providerId
            ?.takeIf { findProvider(it) != null }
        val acpOriginId = (mutableState.value.route as? ProvidersRoute.AcpClientDetail)?.clientId
            ?.takeIf { id -> mutableState.value.acpClients.any { it.id == id } }
        stopUsageObservation()
        stopAcpUsageObservation()
        closeUsageResetChild()
        mutableState.value = mutableState.value.copy(
            route = ProvidersRoute.Overview,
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
        if (currentDialogToken() != token) return
        mutableState.value = mutableState.value.copy(dialog = ProvidersDialog.Hidden)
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
                if (dlg.token != token) return
                val provider = findProvider(dlg.providerId) ?: run {
                    navigateToOverview()
                    return
                }
                val ruleIndex = dlg.ruleIndex
                if (ruleIndex == null) {
                    mutableState.value = mutableState.value.copy(
                        dialog = dlg.copy(
                            expectedGeneration = provider.generation,
                            saving = false,
                            error = null,
                            generationConflict = false,
                        ),
                    )
                } else if (ruleIndex in provider.modelOverrides.indices) {
                    mutableState.value = mutableState.value.copy(
                        dialog = dlg.copy(
                            expectedGeneration = provider.generation,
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
                    catalogRefreshStates = mutableState.value.catalogRefreshStates - current.providerId,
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
                ruleIndex = null,
                draft = RuleDraft(),
            ),
        )
    }

    override fun openEditRule(providerId: String, ruleIndex: Int) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        val rule = provider.modelOverrides.getOrNull(ruleIndex) ?: return
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            detailError = null,
            dialog = ProvidersDialog.EditRule(
                token = token,
                providerId = provider.id,
                expectedGeneration = provider.generation,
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
        val provider = findProvider(current.providerId) ?: run {
            navigateToOverview()
            return
        }
        val parsedRule = parseRuleDraft(current.draft).getOrElse { invalid ->
            setEditRuleError(token, invalid.message ?: "Invalid override rule.", generationConflict = false)
            return
        }
        val nextRules = provider.modelOverrides.toMutableList()
        val index = current.ruleIndex
        if (index == null) {
            nextRules += parsedRule
        } else if (index in nextRules.indices) {
            nextRules[index] = parsedRule
        } else {
            setEditRuleError(token, ProviderGenerationConflictMessage, generationConflict = true)
            return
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
        val provider = findProvider(current.providerId) ?: run {
            navigateToOverview()
            return
        }
        val existing = provider.modelOverrides
        val targetIndex = index + delta
        if (index !in existing.indices || targetIndex !in existing.indices) return
        val parsedRule = parseRuleDraft(current.draft).getOrElse { invalid ->
            setEditRuleError(token, invalid.message ?: "Invalid override rule.", generationConflict = false)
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
                    mutableState.value = mutableState.value.copy(
                        dialog = after.copy(
                            expectedGeneration = updated.generation,
                            ruleIndex = targetIndex,
                            saving = false,
                            error = null,
                            generationConflict = false,
                        ),
                    )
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
        val provider = findProvider(current.providerId) ?: run {
            navigateToOverview()
            return
        }
        if (index !in provider.modelOverrides.indices) {
            setEditRuleError(token, ProviderGenerationConflictMessage, generationConflict = true)
            return
        }
        val nextRules = provider.modelOverrides.toMutableList().apply { removeAt(index) }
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
        if (!active || providerId.isBlank()) return
        val existing = mutableState.value.catalogRefreshStates[providerId]
        if (existing?.refreshing == true) return
        mutableState.value = mutableState.value.copy(
            catalogRefreshStates = mutableState.value.catalogRefreshStates + (
                providerId to ProviderModelRefreshState(refreshing = true)
            ),
        )
        scope.launch {
            try {
                val result = dataSource.refreshProviderModelCatalog(providerId)
                if (!active || findProvider(providerId) == null) return@launch
                mutableState.value = mutableState.value.copy(
                    catalogRefreshStates = mutableState.value.catalogRefreshStates + (
                        providerId to ProviderModelRefreshState(
                            refreshing = false,
                            lastOutcome = result.outcome,
                            retryAfterAt = result.retryAfterAt,
                            error = null,
                        )
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && findProvider(providerId) != null) {
                    mutableState.value = mutableState.value.copy(
                        catalogRefreshStates = mutableState.value.catalogRefreshStates + (
                            providerId to ProviderModelRefreshState(
                                refreshing = false,
                                error = failure.settingsDiagnostic("Could not refresh model catalog"),
                            )
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun refreshProviderUsage(providerId: String) {
        if (!active || providerId.isBlank()) return
        scope.launch {
            try {
                dataSource.refreshProviderAccountUsage(providerId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun requestProviderUsageReset(providerId: String) {
        if (!active || providerId.isBlank()) return
        val provider = findProvider(providerId) ?: return
        if (provider.protocol != ProviderProtocol.ChatGptOAuth) return
        val existing = mutableUsageReset.value
        if (existing != null && usageObservationProviderId == providerId) {
            existing.show()
            return
        }
        closeUsageResetChild()
        val usageSource = if (usageObservationProviderId == providerId) {
            observedProviderUsage
        } else {
            MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
        }
        val child = createUsageResetViewModel(
            dependencies = object : UsageResetDependencies {
                override val usage: StateFlow<SettingsAccountUsageState> = usageSource
                override suspend fun consume(creditId: String) =
                    dataSource.consumeProviderUsageReset(providerId, creditId)
                override suspend fun refreshUsage() =
                    dataSource.refreshProviderAccountUsage(providerId)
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
                if (wasOnDeletedDetail) {
                    stopUsageObservation()
                    closeUsageResetChild()
                }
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
                    catalogRefreshStates = mutableState.value.catalogRefreshStates - deletedId,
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
        consecutiveSameKeyEofs = 0
        refreshAcpClientsInternal(eofOrigin = null)
    }

    private fun refreshAcpClientsInternal(eofOrigin: Pair<String, AcpLaunchIdentity>?) {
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
                reconcileAcpDetail(eofOrigin)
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
                reconcileAcpDetail(eofOrigin = null)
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
                reconcileAcpDetail(eofOrigin = null)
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
        closeUsageResetChild()
        acpRefreshJob?.cancel()
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersDialog.Hidden,
            acpClientUsage = null,
            closed = true,
        )
        owner.cancel()
    }

    // --- Internal Helpers ---

    private fun reconcileAcpDetail(eofOrigin: Pair<String, AcpLaunchIdentity>?) {
        val current = mutableState.value
        val detail = current.route as? ProvidersRoute.AcpClientDetail ?: return
        val client = current.acpClients.firstOrNull { it.id == detail.clientId }
        if (client == null) {
            navigateToOverview()
            return
        }
        val nextKey = client.id to client.acpLaunchIdentity()
        if (acpUsageObservationToken != null) {
            if (acpUsageObservedKey != nextKey) {
                consecutiveSameKeyEofs = 0
                stopAcpUsageObservation()
                mutableState.value = mutableState.value.copy(
                    acpClientUsage = null,
                    acpClientProbing = false,
                    acpClientProbeError = null,
                )
                startAcpUsageObservation(client)
            }
            return
        }
        if (eofOrigin != null && eofOrigin.first == client.id) {
            val sameKey = eofOrigin.second == client.acpLaunchIdentity()
            if (sameKey) {
                if (consecutiveSameKeyEofs >= 1) return
                consecutiveSameKeyEofs++
            } else {
                consecutiveSameKeyEofs = 0
            }
            mutableState.value = mutableState.value.copy(
                acpClientUsage = null,
                acpClientProbing = false,
                acpClientProbeError = null,
            )
            startAcpUsageObservation(client)
        } else if (eofOrigin == null && consecutiveSameKeyEofs == 0) {
            startAcpUsageObservation(client)
        }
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

    private fun startUsageObservation(providerId: String) {
        usageObservationJob?.cancel()
        usageObservationProviderId = providerId
        observedProviderUsage.value = SettingsAccountUsageState.Loading()
        usageObservationJob = scope.launch {
            try {
                dataSource.observeProviderAccountUsage(providerId).collect { usage ->
                    if (!active) return@collect
                    observedProviderUsage.value = usage
                    val detail = mutableState.value.route as? ProvidersRoute.ProviderDetail
                    if (detail != null && detail.providerId == providerId) {
                        mutableState.value = mutableState.value.copy(detailUsage = usage)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val failed = SettingsAccountUsageState.Failed(
                        failure.diagnosticMessage("Could not load account usage."),
                    )
                    observedProviderUsage.value = failed
                    val detail = mutableState.value.route as? ProvidersRoute.ProviderDetail
                    if (detail != null && detail.providerId == providerId) {
                        mutableState.value = mutableState.value.copy(detailUsage = failed)
                    }
                }
            }
        }
    }

    private fun stopUsageObservation() {
        usageObservationJob?.cancel()
        usageObservationJob = null
        usageObservationProviderId = null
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

private fun parseRuleDraft(draft: RuleDraft): Result<ProviderModelOverrideRule> {
    val pattern = draft.pattern.trim()
    if (pattern.isEmpty()) {
        return Result.failure(IllegalArgumentException("Pattern is required."))
    }
    val contextWindow = if (draft.contextWindowText.isBlank()) {
        null
    } else {
        parseHumanTokenCount(draft.contextWindowText)
            ?: return Result.failure(
                IllegalArgumentException("Context window must be a positive integer or decimal k/m value (e.g. 256k, 1m)."),
            )
    }
    val usablePercent = if (draft.usablePercentText.isBlank()) {
        null
    } else {
        val parsed = draft.usablePercentText.trim().toLongOrNull()
        if (parsed == null || parsed !in 1L..100L) {
            return Result.failure(IllegalArgumentException("Usable % must be an integer between 1 and 100."))
        }
        parsed
    }
    val autoCompactionLimit = if (draft.autoCompactionLimitText.isBlank()) {
        null
    } else {
        parseHumanTokenCount(draft.autoCompactionLimitText)
            ?: return Result.failure(
                IllegalArgumentException("Auto-compaction limit must be a positive integer or decimal k/m value (e.g. 200k)."),
            )
    }
    if (contextWindow == null && usablePercent == null && autoCompactionLimit == null) {
        return Result.failure(IllegalArgumentException("Specify at least one override field."))
    }
    return runCatching {
        ProviderModelOverrideRule(
            pattern = pattern,
            contextWindow = contextWindow,
            effectiveContextWindowPercent = usablePercent,
            autoCompactionTokenLimit = autoCompactionLimit,
        )
    }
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
